package com.qgyun.hltgq.hltgqsite.perm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qgyun.hltgq.hltgqsite.auth.RolePermissionService;
import com.qgyun.hltgq.hltgqsite.auth.UserContext;
import com.qgyun.hltgq.hltgqsite.auth.UserContextHolder;
import com.qgyun.hltgq.hltgqsite.mapper.AuthPagePermMapper;
import com.qgyun.hltgq.hltgqsite.mapper.PermPointMapper;
import com.qgyun.hltgq.hltgqsite.mapper.UserScopeMapper;
import com.qgyun.hltgq.hltgqsite.perm.entity.AuthPagePerm;
import com.qgyun.hltgq.hltgqsite.perm.entity.PermPoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 权限授予服务（site 侧，与 hltgq-system 同口径）：当前登录人的按钮权限点集合。
 * <p>数据口径：t_apaas_auth_page.config_json.comps 中 key 含冒号（模块:动作）且 allow=true 的并集；
 * 管理员豁免返回全部启用权限点。缓存与 system 共用（qx.auth.page.version 版本号 + 相同 key 结构）。
 */
@Service
public class PermGrantService {

    private static final Logger log = LoggerFactory.getLogger(PermGrantService.class);

    /** 页面授权缓存版本号 key（与 system 共用，保存权限后 INCR） */
    public static final String PAGE_VERSION_KEY = "qx.auth.page.version";

    private static final Duration CACHE_TTL = Duration.ofMinutes(5);

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private UserScopeMapper userScopeMapper;

    @Autowired
    private AuthPagePermMapper authPagePermMapper;

    @Autowired
    private PermPointMapper permPointMapper;

    @Autowired
    private RolePermissionService rolePermissionService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 当前登录人的按钮权限点编码集合（管理员豁免：返回全部启用权限点定义）。
     */
    public Set<String> pointsOfUser(String userId) {
        if (rolePermissionService.isSystemAdmin(userId)) {
            return allEnabledPoints();
        }
        String ver = currentVersion();
        String key = "qx.auth.hltgq.perm:" + ver + ":" + userId;
        try {
            String cached = redisTemplate.opsForValue().get(key);
            if (cached != null) {
                return parseCodes(cached);
            }
        } catch (Exception e) {
            log.warn("权限点缓存读取失败 userId={}：{}", userId, e.getMessage());
        }
        Set<String> points = loadPointsFromDb(userId);
        try {
            redisTemplate.opsForValue().set(key, toJson(points), CACHE_TTL);
        } catch (Exception ignore) {
            // 缓存写失败不影响判定
        }
        return points;
    }

    /**
     * 页面访问权判定（perm.js 无权遮罩）——通用机制：path 匹配平台菜单 url，
     * 按登录人**全部角色**页面授权的**交集（最严格）**判定。管理员 / 无角色兜底 / 菜单未登记的页面 → 可访问。
     * <p>未配置授权的角色贡献空集 → 持有者访问任何已登记菜单页面均被遮罩（需先配置权限）。
     */
    public boolean pageAccessible(String userId, String path) {
        if (rolePermissionService.isSystemAdmin(userId)) {
            return true;
        }
        // 平台超管豁免（superAdmin 标记不经角色判定）
        UserContext user = UserContextHolder.currentUser();
        if (user != null) {
            String superAdmin = user.getSuperAdmin();
            if ("true".equalsIgnoreCase(superAdmin) || "1".equals(superAdmin)) {
                return true;
            }
        }
        try {
            List<UserScopeMapper.UserRoleRow> roles = userScopeMapper.selectUserRoleRows(userId);
            if (roles == null || roles.isEmpty()) {
                return true;
            }
            Set<String> intersection = null;
            for (UserScopeMapper.UserRoleRow role : roles) {
                Set<String> allow = allowPageIdsOfRole(role.getRoleId());
                if (intersection == null) {
                    intersection = new HashSet<>(allow);
                } else {
                    intersection.retainAll(allow);
                }
            }
            if (intersection == null || intersection.isEmpty()) {
                return false;
            }
            String trimmed = path == null ? "" : path.trim();
            List<String> menuIds = userScopeMapper.selectMenuIdsByUrlLike(trimmed);
            if (menuIds == null || menuIds.isEmpty()) {
                // 页面未登记为平台菜单（如弹页 / H5 详情页）不做页面级限制
                return true;
            }
            for (String menuId : menuIds) {
                if (intersection.contains(menuId)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            log.error("页面访问权判定失败 userId={}, path={}：{}", userId, path, e.getMessage());
            return true;
        }
    }

    /**
     * 角色的页面授权集合（allow=true 的 page_id，即菜单 id），Redis 缓存与 system 同构。
     */
    public Set<String> allowPageIdsOfRole(String roleId) {
        String ver = currentVersion();
        String key = "qx.auth.hltgq.page.allow:" + ver + ":" + roleId;
        try {
            String cached = redisTemplate.opsForValue().get(key);
            if (cached != null) {
                return parseCodes(cached);
            }
        } catch (Exception e) {
            log.warn("页面授权缓存读取失败 roleId={}：{}", roleId, e.getMessage());
        }
        Set<String> ids = new LinkedHashSet<>();
        try {
            LambdaQueryWrapper<AuthPagePerm> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(AuthPagePerm::getCorpCode, "hltgq").eq(AuthPagePerm::getRoleId, roleId);
            for (AuthPagePerm row : authPagePermMapper.selectList(wrapper)) {
                if (row != null && row.getPageId() != null && !row.getPageId().trim().isEmpty()) {
                    if (isAllowTrue(row.getConfigJson())) {
                        ids.add(row.getPageId().trim());
                    }
                }
            }
        } catch (Exception e) {
            log.error("页面授权查询失败 roleId={}：{}", roleId, e.getMessage());
        }
        try {
            redisTemplate.opsForValue().set(key, toJson(ids), CACHE_TTL);
        } catch (Exception ignore) {
            // 缓存写失败不影响判定
        }
        return ids;
    }

    /** config_json.allow 是否为 true */
    private boolean isAllowTrue(String configJson) {
        if (configJson == null || configJson.isEmpty()) {
            return false;
        }
        try {
            return objectMapper.readTree(configJson).path("allow").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== 内部实现 ====================

    /** 全部启用的权限点定义编码 */
    private Set<String> allEnabledPoints() {
        Set<String> out = new LinkedHashSet<>();
        try {
            LambdaQueryWrapper<PermPoint> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(PermPoint::getCorpCode, "hltgq").eq(PermPoint::getEnabled, 1);
            for (PermPoint point : permPointMapper.selectList(wrapper)) {
                if (point != null && point.getPointCode() != null) {
                    out.add(point.getPointCode());
                }
            }
        } catch (Exception e) {
            log.warn("权限点定义读取失败（是否未执行 role_admin_schema.sql？）：{}", e.getMessage());
        }
        return out;
    }

    /** 用户各角色的页面权限 comps 中含冒号且 allow=true 的权限点并集 */
    private Set<String> loadPointsFromDb(String userId) {
        Set<String> result = new HashSet<>();
        try {
            List<UserScopeMapper.UserRoleRow> roles = userScopeMapper.selectUserRoleRows(userId);
            for (UserScopeMapper.UserRoleRow role : roles) {
                LambdaQueryWrapper<AuthPagePerm> wrapper = new LambdaQueryWrapper<>();
                wrapper.eq(AuthPagePerm::getCorpCode, "hltgq").eq(AuthPagePerm::getRoleId, role.getRoleId());
                for (AuthPagePerm row : authPagePermMapper.selectList(wrapper)) {
                    collectPermPoints(row == null ? null : row.getConfigJson(), result);
                }
            }
        } catch (Exception e) {
            log.error("用户权限点汇总失败 userId={}：{}", userId, e.getMessage());
        }
        return result;
    }

    /** 解析 config_json.comps：收集 key 含冒号且 allow=true 的编码（平台组件权限 key 含点号自动跳过） */
    private void collectPermPoints(String configJson, Set<String> out) {
        if (configJson == null || configJson.isEmpty()) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(configJson);
            JsonNode comps = root.path("comps");
            if (!comps.isArray()) {
                return;
            }
            for (JsonNode comp : comps) {
                if (comp == null || !comp.isObject()) {
                    continue;
                }
                JsonNode keyNode = comp.path("key");
                boolean allow = comp.path("allow").asBoolean(false);
                String key = keyNode.isValueNode() ? keyNode.asText().trim() : "";
                if (!key.isEmpty() && allow && key.contains(":")) {
                    out.add(key);
                }
            }
        } catch (Exception ignore) {
            // 非法 JSON 跳过
        }
    }

    private String currentVersion() {
        try {
            String ver = redisTemplate.opsForValue().get(PAGE_VERSION_KEY);
            return ver == null ? "0" : ver;
        } catch (Exception e) {
            return "0";
        }
    }

    private Set<String> parseCodes(String json) {
        Set<String> out = new LinkedHashSet<>();
        try {
            JsonNode arr = objectMapper.readTree(json);
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    if (n != null && n.isValueNode()) {
                        String v = n.asText().trim();
                        if (!v.isEmpty()) {
                            out.add(v);
                        }
                    }
                }
            }
        } catch (Exception ignore) {
            // 非法缓存按未命中处理
        }
        return out;
    }

    private String toJson(Set<String> codes) {
        try {
            return objectMapper.writeValueAsString(new ArrayList<>(codes));
        } catch (Exception e) {
            return "[]";
        }
    }
}
