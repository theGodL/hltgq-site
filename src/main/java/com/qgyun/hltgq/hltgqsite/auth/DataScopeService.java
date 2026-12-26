package com.qgyun.hltgq.hltgqsite.auth;

import com.qgyun.hltgq.hltgqsite.mapper.StStinfoMapper;
import com.qgyun.hltgq.hltgqsite.mapper.UserScopeMapper;
import com.qgyun.hltgq.hltgqsite.service.IrrigationScopeService;
import com.qgyun.hltgq.hltgqsite.vo.SiteScopeFilter;
import com.qgyun.hltgq.hltgqsite.vo.StationSiteVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据范围服务（按当前登录人的部门 / 角色判定可见数据范围）。
 * <p>业务口径：部门编码 {@code mthsksnglzx}（麻塘湖水库枢纽管理中心）或角色编码 {@code MTH}（麻塘湖业主）
 * 的登录人，数据范围限定为麻塘湖灌区（{@code zone=mth}），其余登录人不受影响。
 * <p>部门/角色编码从平台 UC/角色关系表只读查询（与 h5 消息规则同一口径），本地缓存 5 分钟；
 * 麻塘湖站点集合按 {@link IrrigationScopeService} 的 zone=mth 口径（麻塘湖渠系子树 + 兜底站）计算并缓存 5 分钟。
 */
@Service
public class DataScopeService {

    private static final Logger log = LoggerFactory.getLogger(DataScopeService.class);

    /** 数据范围：麻塘湖灌区 */
    public static final String SCOPE_MTH = "mth";

    /** 部门 / 角色 / 麻塘湖站点集合缓存 TTL（毫秒） */
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;

    /** 命中即限定麻塘湖数据范围的部门编码（逗号分隔，可配置） */
    @Value("${auth.data-scope.mth-dept-code:mthsksnglzx}")
    private String mthDeptCode;

    /** 命中即限定麻塘湖数据范围的角色编码（逗号分隔，可配置） */
    @Value("${auth.data-scope.mth-role-code:MTH}")
    private String mthRoleCode;

    @Autowired
    private UserScopeMapper userScopeMapper;

    @Autowired
    private StStinfoMapper stStinfoMapper;

    @Autowired
    private IrrigationScopeService irrigationScopeService;

    /** userId → (scope, expireAt) */
    private final ConcurrentHashMap<String, CachedScope> scopeCache = new ConcurrentHashMap<>();

    /** 麻塘湖站点集合缓存（全局，与登录人无关） */
    private final Object mthSitesLock = new Object();
    private volatile MthSites cachedMthSites;
    private volatile long cachedMthSitesAt;

    /**
     * 当前登录人的数据范围：命中麻塘湖部门/角色返回 {@link #SCOPE_MTH}，其余返回 null。
     */
    public String currentScope() {
        UserContext user = UserContextHolder.currentUser();
        if (user == null || !StringUtils.hasText(user.getUserId())) {
            return null;
        }
        return resolveScope(user.getUserId().trim());
    }

    /** 当前登录人是否限定麻塘湖数据范围 */
    public boolean isMthScoped() {
        return SCOPE_MTH.equals(currentScope());
    }

    /**
     * 范围参数收口：麻塘湖范围登录人调用带 zone 参数的接口时一律强制为 mth（忽略前端传参），
     * 其他登录人原样返回。
     */
    public String enforceZone(String requestedZone) {
        return isMthScoped() ? SCOPE_MTH : requestedZone;
    }

    /** 麻塘湖范围站点管理主键集合（档案 id，去重保序）；非麻塘湖范围登录人返回 null */
    public List<String> mthSiteIds() {
        if (!isMthScoped()) {
            return null;
        }
        return loadMthSites().siteIds;
    }

    /** 麻塘湖范围站点键集合（档案主键 id + 站点编号 iofhpi，供告警/设备等双键字段过滤） */
    public Set<String> mthSiteKeys() {
        if (!isMthScoped()) {
            return null;
        }
        return loadMthSites().siteKeys;
    }

    /** 给定站点标识（档案主键 id 或站点编号 iofhpi）是否属于麻塘湖范围 */
    public boolean isMthSiteKey(String key) {
        if (!StringUtils.hasText(key)) {
            return false;
        }
        return loadMthSites().siteKeys.contains(key.trim());
    }

    /**
     * 单站点接口数据范围校验：非麻塘湖范围登录人直接放行；
     * 麻塘湖范围登录人访问非麻塘湖站点（档案主键 id / 站点编号 iofhpi）时抛 400。
     */
    public void assertStationVisible(String stationKey) {
        if (!isMthScoped()) {
            return;
        }
        if (!isMthSiteKey(stationKey)) {
            throw new IllegalArgumentException("无权访问该站点数据");
        }
    }

    /** 仅花凉亭范围可见的接口校验：麻塘湖范围登录人访问时抛 400 */
    public void assertNotMthScoped(String message) {
        if (isMthScoped()) {
            throw new IllegalArgumentException(message);
        }
    }

    /** 按站点档案行（id / iofhpi / ywvyds）判断是否属于麻塘湖范围 */
    public boolean matchesArchive(String canalId, String... stationKeys) {
        SiteScopeFilter filter = loadMthSites().filter;
        return filter != null && irrigationScopeService.matches(filter, canalId, stationKeys);
    }

    /** 过滤站点档案行（Map 需含 ywvyds / iofhpi / id），保序返回麻塘湖范围行 */
    public List<Map<String, Object>> filterArchiveRows(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return rows;
        }
        SiteScopeFilter filter = loadMthSites().filter;
        if (filter == null) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (row == null) {
                continue;
            }
            String canalId = text(row.get("ywvyds"));
            String stcd = text(row.get("iofhpi"));
            if (stcd == null) {
                stcd = text(row.get("stcd"));
            }
            String id = text(row.get("id"));
            if (irrigationScopeService.matches(filter, canalId, stcd, id)) {
                result.add(row);
            }
        }
        return result;
    }

    // ==================== 内部实现 ====================

    private String resolveScope(String userId) {
        CachedScope cached = scopeCache.get(userId);
        long now = System.currentTimeMillis();
        if (cached != null && cached.expireAt > now) {
            return cached.scope;
        }
        String scope = null;
        boolean cacheable = true;
        try {
            List<String> deptCodes = userScopeMapper.selectDeptCodesByUserId(userId);
            if (containsCode(deptCodes, mthDeptCode)) {
                scope = SCOPE_MTH;
            }
            if (scope == null) {
                List<String> roleCodes = userScopeMapper.selectRoleCodesByUserId(userId);
                if (containsCode(roleCodes, mthRoleCode)) {
                    scope = SCOPE_MTH;
                }
            }
        } catch (Exception e) {
            // 查询失败不写缓存，避免瞬时异常把数据范围判定错误固化 5 分钟
            cacheable = false;
            log.warn("数据范围判定失败 userId={}，按未限定处理：{}", userId, e.getMessage());
        }
        if (cacheable) {
            scopeCache.put(userId, new CachedScope(scope, now + CACHE_TTL_MS));
        }
        log.info("数据范围判定 userId={}, dataScope={}", userId, scope);
        return scope;
    }

    /** 编码集合是否命中配置（配置支持逗号分隔多个编码，忽略首尾空白） */
    private boolean containsCode(List<String> codes, String configured) {
        if (codes == null || codes.isEmpty() || !StringUtils.hasText(configured)) {
            return false;
        }
        Set<String> targets = new LinkedHashSet<>();
        for (String part : configured.split(",")) {
            String v = part.trim();
            if (!v.isEmpty()) {
                targets.add(v);
            }
        }
        for (String code : codes) {
            if (code != null && targets.contains(code.trim())) {
                return true;
            }
        }
        return false;
    }

    private MthSites loadMthSites() {
        long now = System.currentTimeMillis();
        MthSites cs = cachedMthSites;
        if (cs != null && cachedMthSitesAt + CACHE_TTL_MS > now) {
            return cs;
        }
        synchronized (mthSitesLock) {
            now = System.currentTimeMillis();
            cs = cachedMthSites;
            if (cs != null && cachedMthSitesAt + CACHE_TTL_MS > now) {
                return cs;
            }
            SiteScopeFilter filter = irrigationScopeService.resolve(SCOPE_MTH);
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            LinkedHashSet<String> keys = new LinkedHashSet<>();
            if (filter != null) {
                List<StationSiteVO> refs = stStinfoMapper.selectAllArchiveCanalRefs();
                if (refs != null) {
                    for (StationSiteVO ref : refs) {
                        if (ref == null) {
                            continue;
                        }
                        String stcd = trim(ref.getStcd());
                        String id = trim(ref.getSiteId());
                        if (irrigationScopeService.matches(filter, ref.getCanalId(), stcd, id, trim(ref.getCode()))) {
                            if (id != null) {
                                ids.add(id);
                                keys.add(id);
                            }
                            if (stcd != null) {
                                keys.add(stcd);
                            }
                        }
                    }
                }
            } else {
                log.warn("麻塘湖数据范围解析失败（渠系未匹配到麻塘湖灌区），麻塘湖范围站点集合为空");
            }
            MthSites sites = new MthSites(filter, new ArrayList<>(ids), keys);
            cachedMthSites = sites;
            cachedMthSitesAt = now;
            log.info("麻塘湖数据范围站点集合已刷新：站点数={}", sites.siteIds.size());
            return sites;
        }
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        return s.isEmpty() ? null : s;
    }

    private static final class CachedScope {
        final String scope;
        final long expireAt;

        CachedScope(String scope, long expireAt) {
            this.scope = scope;
            this.expireAt = expireAt;
        }
    }

    private static final class MthSites {
        final SiteScopeFilter filter;
        final List<String> siteIds;
        final Set<String> siteKeys;

        MthSites(SiteScopeFilter filter, List<String> siteIds, Set<String> siteKeys) {
            this.filter = filter;
            this.siteIds = siteIds;
            this.siteKeys = siteKeys;
        }
    }
}
