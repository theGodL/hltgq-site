package com.qgyun.hltgq.hltgqsite.perm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.qgyun.hltgq.hltgqsite.mapper.DataScopeRuleMapper;
import com.qgyun.hltgq.hltgqsite.mapper.UserScopeMapper;
import com.qgyun.hltgq.hltgqsite.perm.entity.DataScopeRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 数据范围规则服务（site 侧，与 hltgq-system 同口径）：按部门 / 角色规则判定数据范围。
 * <p>判定优先级：规则表有启用规则 → 部门规则优先于角色规则、同类取最受限（mth &gt; hlt &gt; all）；
 * 规则表无启用规则 / 不可用 → 回退旧硬编码判定（部门 mthsksnglzx / 角色 MTH → mth）。
 * <p>缓存：Redis 版本号模式（qx.auth.scope.version，与 system 共用版本 key），TTL 5 分钟。
 */
@Service
public class ScopeRuleService {

    private static final Logger log = LoggerFactory.getLogger(ScopeRuleService.class);

    /** 数据范围：全部数据（不限制） */
    public static final String SCOPE_ALL = "all";

    /** 数据范围：麻塘湖灌区 */
    public static final String SCOPE_MTH = "mth";

    /** 数据范围：花凉亭灌区 */
    public static final String SCOPE_HLT = "hlt";

    /** 规则缓存版本号 key（与 system 共用，规则保存后 INCR 全集群失效） */
    public static final String SCOPE_VERSION_KEY = "qx.auth.scope.version";

    /** 受限程度排序：越靠前越受限 */
    private static final List<String> RESTRICT_ORDER = Arrays.asList(SCOPE_MTH, SCOPE_HLT, SCOPE_ALL);

    private static final Duration CACHE_TTL = Duration.ofMinutes(5);

    @Value("${auth.data-scope.mth-dept-code:mthsksnglzx}")
    private String mthDeptCode;

    @Value("${auth.data-scope.mth-role-code:MTH}")
    private String mthRoleCode;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private DataScopeRuleMapper dataScopeRuleMapper;

    @Autowired
    private UserScopeMapper userScopeMapper;

    /**
     * 解析登录人数据范围：命中受限规则返回 mth / hlt / custom:{规则id}，未命中或不限制返回 null。
     * <p>custom:{规则id} 形式供 DataScopeService / IrrigationScopeService 按规则 config_json 的
     * 自定义点位集合构造站点过滤。
     */
    public String resolveScope(String userId) {
        if (!StringUtils.hasText(userId)) {
            return null;
        }
        String ver = currentVersion();
        String key = "qx.auth.scope:" + ver + ":" + userId;
        try {
            String cached = redisTemplate.opsForValue().get(key);
            if (cached != null) {
                return "none".equals(cached) ? null : cached;
            }
        } catch (Exception e) {
            log.warn("数据范围缓存读取失败 userId={}：{}", userId, e.getMessage());
        }
        String scope = doResolve(userId);
        try {
            redisTemplate.opsForValue().set(key, scope == null ? "none" : scope, CACHE_TTL);
        } catch (Exception ignore) {
            // 缓存写失败不影响判定
        }
        log.info("数据范围判定 userId={}, dataScope={}", userId, scope);
        return scope;
    }

    // ==================== 内部实现 ====================

    private String doResolve(String userId) {
        List<DataScopeRule> rules = loadEnabledRules();
        if (rules == null || rules.isEmpty()) {
            return legacyResolve(userId);
        }
        try {
            List<String> deptCodes = userScopeMapper.selectDeptCodesByUserId(userId);
            DataScopeRule byDept = matchRules(rules, "ORG", deptCodes);
            if (byDept != null) {
                return scopeString(byDept);
            }
            List<String> roleCodes = userScopeMapper.selectRoleCodesByUserId(userId);
            DataScopeRule byRole = matchRules(rules, "ROLE", roleCodes);
            return byRole != null ? scopeString(byRole) : null;
        } catch (Exception e) {
            log.warn("数据范围规则判定失败 userId={}，回退旧逻辑：{}", userId, e.getMessage());
            return legacyResolve(userId);
        }
    }

    /** 规则 → 对外范围字符串：custom 拼规则 id（供站点集合解析），all 返回 null（不限制） */
    private String scopeString(DataScopeRule rule) {
        if (rule == null) {
            return null;
        }
        if ("custom".equals(rule.getScopeCode())) {
            return "custom:" + rule.getId();
        }
        return SCOPE_ALL.equals(rule.getScopeCode()) ? null : rule.getScopeCode();
    }

    /** 启用规则列表；查询异常返回 null（触发回退），无规则返回空列表 */
    private List<DataScopeRule> loadEnabledRules() {
        try {
            LambdaQueryWrapper<DataScopeRule> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(DataScopeRule::getCorpCode, "hltgq").eq(DataScopeRule::getEnabled, 1);
            return dataScopeRuleMapper.selectList(wrapper);
        } catch (Exception e) {
            log.warn("数据范围规则表不可用（是否未执行 role_admin_schema.sql？），回退旧硬编码判定: {}", e.getMessage());
            return null;
        }
    }

    /** 规则匹配：任一编码命中启用规则即返回规则；同类多条命中取最受限（mth > hlt > all/custom 并列按定义序） */
    private DataScopeRule matchRules(List<DataScopeRule> rules, String subjectType, List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return null;
        }
        Set<String> codeSet = new HashSet<>();
        for (String c : codes) {
            if (StringUtils.hasText(c)) {
                codeSet.add(c.trim());
            }
        }
        DataScopeRule best = null;
        int bestRank = Integer.MAX_VALUE;
        for (DataScopeRule rule : rules) {
            if (rule == null || !subjectType.equals(rule.getSubjectType())) {
                continue;
            }
            if (!codeSet.contains(rule.getSubjectCode())) {
                continue;
            }
            String scope = rule.getScopeCode();
            if (scope == null) {
                continue;
            }
            int rank = "custom".equals(scope) ? 1 : RESTRICT_ORDER.indexOf(scope);
            if (rank < 0 || rank >= bestRank) {
                continue;
            }
            best = rule;
            bestRank = rank;
        }
        return best;
    }

    /** 旧硬编码判定（部门 mthsksnglzx / 角色 MTH → mth），作为回退兜底保留 */
    private String legacyResolve(String userId) {
        try {
            List<String> deptCodes = userScopeMapper.selectDeptCodesByUserId(userId);
            if (containsCode(deptCodes, mthDeptCode)) {
                return SCOPE_MTH;
            }
            List<String> roleCodes = userScopeMapper.selectRoleCodesByUserId(userId);
            if (containsCode(roleCodes, mthRoleCode)) {
                return SCOPE_MTH;
            }
        } catch (Exception e) {
            log.warn("数据范围判定失败 userId={}，按未限定处理：{}", userId, e.getMessage());
        }
        return null;
    }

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

    /**
     * 规则缓存版本号 key（与 system 共用，规则保存后 INCR 全集群失效）。
     * 供 DataScopeService 缓存 key 组装。
     */
    public String currentVersion() {
        try {
            String ver = redisTemplate.opsForValue().get(SCOPE_VERSION_KEY);
            return ver == null ? "0" : ver;
        } catch (Exception e) {
            return "0";
        }
    }
}
