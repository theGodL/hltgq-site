package com.qgyun.hltgq.hltgqsite.auth;

import com.qgyun.hltgq.hltgqsite.mapper.StStinfoMapper;
import com.qgyun.hltgq.hltgqsite.perm.ScopeRuleService;
import com.qgyun.hltgq.hltgqsite.service.IrrigationScopeService;
import com.qgyun.hltgq.hltgqsite.vo.SiteScopeFilter;
import com.qgyun.hltgq.hltgqsite.vo.StationSiteVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
 * 数据范围服务（按当前登录人的部门 / 角色规则判定可见数据范围并过滤站点）。
 * <p>范围口径（规则表 t_auto_hltgq_data_scope_rule，判定逻辑在 {@link ScopeRuleService}）：
 * <ul>
 *   <li>scope=mth（麻塘湖灌区）：仅可见麻塘湖站点（麻塘湖渠系子树 + 兜底站）；</li>
 *   <li>scope=hlt（花凉亭灌区）：仅可见花凉亭站点（排除麻塘湖站点，空渠系归花凉亭）；</li>
 *   <li>无规则命中（scope=null）：不受限，全量可见。</li>
 * </ul>
 * <p>对外方法保持既有签名（85 处调用点零改动）：
 * {@code isMthScoped()} 语义升级为"当前登录人处于受限数据范围（mth 或 hlt）"，
 * 调用点据此走站点过滤分支；站点集合按当前 scope 分派（mth → 麻塘湖集合，hlt → 花凉亭集合）。
 * {@code assertNotMthScoped()} 仍按"仅麻塘湖范围禁用"语义（hlt 用户放行）。
 */
@Service
public class DataScopeService {

    private static final Logger log = LoggerFactory.getLogger(DataScopeService.class);

    /** 数据范围：麻塘湖灌区 */
    public static final String SCOPE_MTH = ScopeRuleService.SCOPE_MTH;

    /** 数据范围：花凉亭灌区 */
    public static final String SCOPE_HLT = ScopeRuleService.SCOPE_HLT;

    /** 站点集合缓存 TTL（毫秒） */
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;

    @Autowired
    private ScopeRuleService scopeRuleService;

    @Autowired
    private RolePermissionService rolePermissionService;

    @Autowired
    private StStinfoMapper stStinfoMapper;

    @Autowired
    private IrrigationScopeService irrigationScopeService;

    /** scope → (站点集合, expireAt) */
    private final ConcurrentHashMap<String, CachedSites> sitesCache = new ConcurrentHashMap<>();

    /**
     * 当前登录人的数据范围：命中受限规则返回 mth / hlt，其余返回 null（不受限）。
     * 系统管理员豁免（恒返回 null）。
     */
    public String currentScope() {
        UserContext user = UserContextHolder.currentUser();
        if (user == null || !StringUtils.hasText(user.getUserId())) {
            return null;
        }
        try {
            if (rolePermissionService.isAdmin(user)) {
                return null;
            }
        } catch (Exception e) {
            // 管理员判定异常不阻断数据范围判定（继续走规则），由权限体系自身兜底
            log.warn("管理员判定异常，数据范围按规则继续: {}", e.getMessage());
        }
        return scopeRuleService.resolveScope(user.getUserId().trim());
    }

    /**
     * 当前登录人是否处于受限数据范围（mth / hlt）。
     * <p>调用点语义：受限登录人的列表 / 详情接口走站点集合过滤分支。
     */
    public boolean isMthScoped() {
        return currentScope() != null;
    }

    /**
     * 范围参数收口：受限登录人调用带 zone 参数的接口时强制为本范围（忽略前端传参），
     * 防止麻塘湖登录人切到花凉亭 Tab、花凉亭登录人切到麻塘湖 Tab；自定义点位登录人
     * 强制为 custom:{规则id}（接口侧按规则点位集合过滤）；其他登录人原样返回。
     */
    public String enforceZone(String requestedZone) {
        String scope = currentScope();
        if (SCOPE_MTH.equals(scope)) {
            return SCOPE_MTH;
        }
        if (SCOPE_HLT.equals(scope)) {
            return SCOPE_HLT;
        }
        if (scope != null && scope.startsWith(com.qgyun.hltgq.hltgqsite.service.impl.IrrigationScopeServiceImpl.CUSTOM_PREFIX)) {
            return scope;
        }
        return requestedZone;
    }

    /** 受限范围站点管理主键集合（档案 id，去重保序）；非受限登录人返回 null */
    public List<String> mthSiteIds() {
        if (!isMthScoped()) {
            return null;
        }
        return loadScopeSites().siteIds;
    }

    /** 受限范围站点键集合（档案主键 id + 站点编号 iofhpi，供告警/设备等双键字段过滤）；非受限返回 null */
    public Set<String> mthSiteKeys() {
        if (!isMthScoped()) {
            return null;
        }
        return loadScopeSites().siteKeys;
    }

    /** 给定站点标识（档案主键 id 或站点编号 iofhpi）是否属于当前受限范围 */
    public boolean isMthSiteKey(String key) {
        if (!StringUtils.hasText(key)) {
            return false;
        }
        return loadScopeSites().siteKeys.contains(key.trim());
    }

    /**
     * 单站点接口数据范围校验：非受限登录人直接放行；
     * 受限登录人访问范围外站点（档案主键 id / 站点编号 iofhpi）时抛 400。
     */
    public void assertStationVisible(String stationKey) {
        if (!isMthScoped()) {
            return;
        }
        if (!isMthSiteKey(stationKey)) {
            throw new IllegalArgumentException("无权访问该站点数据");
        }
    }

    /** 仅花凉亭范围可见的接口校验：麻塘湖（mth）范围登录人访问时抛 400；hlt 用户放行 */
    public void assertNotMthScoped(String message) {
        if (SCOPE_MTH.equals(currentScope())) {
            throw new IllegalArgumentException(message);
        }
    }

    /** 按站点档案行（id / iofhpi / ywvyds）判断是否属于当前受限范围 */
    public boolean matchesArchive(String canalId, String... stationKeys) {
        SiteScopeFilter filter = loadScopeSites().filter;
        return filter != null && irrigationScopeService.matches(filter, canalId, stationKeys);
    }

    /** 过滤站点档案行（Map 需含 ywvyds / iofhpi / id），保序返回当前受限范围行 */
    public List<Map<String, Object>> filterArchiveRows(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return rows;
        }
        SiteScopeFilter filter = loadScopeSites().filter;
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

    /**
     * 当前受限范围的站点集合（按 scope 分派解析并缓存）。
     */
    private ScopeSites loadScopeSites() {
        String scope = currentScope();
        // 缓存 key 带规则版本号：规则保存（bumpScopeVersion）后站点集合缓存立即失效
        String cacheKey = scopeRuleService.currentVersion() + ":" + (scope == null ? SCOPE_MTH : scope);
        CachedSites cached = sitesCache.get(cacheKey);
        long now = System.currentTimeMillis();
        if (cached != null && cached.expireAt > now) {
            return cached.sites;
        }
        synchronized (this) {
            now = System.currentTimeMillis();
            cached = sitesCache.get(cacheKey);
            if (cached != null && cached.expireAt > now) {
                return cached.sites;
            }
            ScopeSites sites = resolveScopeSites(scope == null ? SCOPE_MTH : scope);
            sitesCache.put(cacheKey, new CachedSites(sites, now + CACHE_TTL_MS));
            return sites;
        }
    }

    /** 按范围解析站点集合：mth → 麻塘湖渠系子树 + 兜底站；hlt → 花凉亭（排除麻塘湖） */
    private ScopeSites resolveScopeSites(String scope) {
        SiteScopeFilter filter = irrigationScopeService.resolve(scope);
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
            log.warn("数据范围 {} 站点集合解析失败（渠系未匹配到对应灌区），按空集合处理", scope);
        }
        log.info("数据范围 {} 站点集合已刷新：站点数={}", scope, ids.size());
        return new ScopeSites(filter, new ArrayList<>(ids), keys);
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

    private static final class CachedSites {
        final ScopeSites sites;
        final long expireAt;

        CachedSites(ScopeSites sites, long expireAt) {
            this.sites = sites;
            this.expireAt = expireAt;
        }
    }

    private static final class ScopeSites {
        final SiteScopeFilter filter;
        final List<String> siteIds;
        final Set<String> siteKeys;

        ScopeSites(SiteScopeFilter filter, List<String> siteIds, Set<String> siteKeys) {
            this.filter = filter;
            this.siteIds = siteIds;
            this.siteKeys = siteKeys;
        }
    }
}
