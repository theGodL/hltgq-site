package com.qgyun.hltgq.hltgqsite.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 登录验证拦截器：白名单放行 → 提取会话（Authorization/Cookie）→ 会话有效性校验 → 用户上下文写入 ThreadLocal。
 * <p>登录判定：authorization 头或 sessionId Cookie 携带 sessionId（形如 dev_hltgq_session:xxxx）
 * 且 Redis 中存在有效会话才算登录；无效/过期会话按未登录处理。
 * <p>未登录：浏览器导航（Accept 含 text/html）302 跳转平台登录页；AJAX/API 返回 401 JSON。
 * <p>会话服务不可用（Redis 故障）：503 JSON，禁止降级放行（安全取舍，区别于天气缓存降级）。
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(AuthInterceptor.class);

    /** 平台登录页相对路径（跟随浏览器实际访问域名拼接） */
    private static final String DEFAULT_LOGIN_PATH = "/login/user/login";

    /**
     * 平台登录页地址（未登录跳转）：可配置完整地址或以 / 开头的相对路径，
     * 留空 = 跟随浏览器实际访问域名 + 默认登录路径（不写死部署域名，换域名无需改配置）
     */
    @Value("${auth.login-page-url:}")
    private String loginPageUrl;

    /** 可配置白名单（逗号分隔），与代码固定白名单合并 */
    @Value("${auth.white-list:}")
    private String whiteListConfig;

    @Autowired
    private SessionContextService sessionContextService;

    @Autowired
    private RolePermissionService rolePermissionService;

    @Autowired
    private com.qgyun.hltgq.hltgqsite.perm.PermGrantService permGrantService;

    /** 代码固定白名单（不受配置影响） */
    private static final Set<String> FIXED_WHITE_LIST = new HashSet<>(Arrays.asList(
            "/auth/login",
            "/error"
    ));

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        String relativePath = path.substring(contextPath.length());
        if (isWhiteListed(relativePath)) {
            return true;
        }

        // 登录判定：authorization 头或 sessionId Cookie 携带 sessionId 且 Redis 会话有效才算登录
        String sessionId = sessionContextService.extractSessionId(request);
        if (sessionId == null) {
            log.warn("未登录：{} {} 未携带会话 ID（Authorization/Cookie 均缺失）", request.getMethod(), relativePath);
            handleUnauthorized(request, response);
            return false;
        }
        try {
            // 严格校验会话有效性：Redis 中无该会话（无效/过期）抛 UnauthorizedException
            UserContext user = sessionContextService.resolveUser(sessionId);
            // 静态资源（*.html、/lib、/templates 等无处理器方法）仅需会话有效，无需用户上下文
            if (!(handler instanceof HandlerMethod)) {
                return true;
            }
            UserContextHolder.set(user);
            boolean ok = checkAdminPermission(request, response, handler, relativePath, user);
            if (ok) {
                ok = checkPermPermission(request, response, handler, relativePath, user);
            }
            return ok;
        } catch (UnauthorizedException e) {
            log.warn("未登录或会话无效：{} {} - {}", request.getMethod(), relativePath, e.getMessage());
            handleUnauthorized(request, response);
            return false;
        } catch (SessionUnavailableException e) {
            log.error("会话服务不可用：{} {} - {}", request.getMethod(), relativePath, e.getMessage());
            writeJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "{\"code\":503,\"message\":\"会话服务不可用，请稍后重试\"}");
            return false;
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserContextHolder.clear();
    }

    /**
     * 系统管理员权限校验：方法/类标注 @RequireAdmin 的敏感写接口，
     * 校验当前登录人是否拥有系统管理员角色，非管理员返回 403。
     * <p>权限判定服务异常（Redis/库均不可用）时不降级放行，返回 503（与登录鉴权同策略）。
     */
    private boolean checkAdminPermission(HttpServletRequest request, HttpServletResponse response,
                                         Object handler, String relativePath, UserContext user) throws Exception {
        // 前置条件：preHandle 已保证 handler 为 HandlerMethod（静态资源仅校验凭证）
        HandlerMethod handlerMethod = (HandlerMethod) handler;
        RequireAdmin requireAdmin = handlerMethod.getMethodAnnotation(RequireAdmin.class);
        if (requireAdmin == null) {
            requireAdmin = handlerMethod.getBeanType().getAnnotation(RequireAdmin.class);
        }
        if (requireAdmin == null) {
            return true;
        }
        String userId = user == null ? null : user.getUserId();
        try {
            if (rolePermissionService.isAdmin(user)) {
                return true;
            }
            log.warn("无操作权限：{} {} userId={}", request.getMethod(), relativePath, userId);
            writeJson(response, HttpServletResponse.SC_FORBIDDEN,
                    "{\"code\":403,\"message\":\"无操作权限，仅系统管理员可操作\"}");
            return false;
        } catch (Exception e) {
            log.error("权限判定服务不可用：{} {} - {}", request.getMethod(), relativePath, e.getMessage());
            writeJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "{\"code\":503,\"message\":\"权限服务不可用，请稍后重试\"}");
            return false;
        }
    }

    /**
     * 按钮权限点校验：方法/类标注 @RequirePerm 的接口，校验当前登录人是否拥有对应权限点
     * （t_apaas_auth_page.comps 中 key=权限点编码且 allow=true），非管理员缺少权限点返回 403。
     * <p>权限判定服务异常时不降级放行，返回 503（与登录鉴权同策略）。
     */
    private boolean checkPermPermission(HttpServletRequest request, HttpServletResponse response,
                                        Object handler, String relativePath, UserContext user) throws Exception {
        HandlerMethod handlerMethod = (HandlerMethod) handler;
        RequirePerm requirePerm = handlerMethod.getMethodAnnotation(RequirePerm.class);
        if (requirePerm == null) {
            requirePerm = handlerMethod.getBeanType().getAnnotation(RequirePerm.class);
        }
        if (requirePerm == null || user == null) {
            return true;
        }
        try {
            if (rolePermissionService.isAdmin(user)) {
                return true;
            }
            java.util.Set<String> points = permGrantService.pointsOfUser(user.getUserId());
            if (points != null && points.contains(requirePerm.value())) {
                return true;
            }
            log.warn("缺少权限点：{} {} userId={} require={}", request.getMethod(), relativePath,
                    user.getUserId(), requirePerm.value());
            writeJson(response, HttpServletResponse.SC_FORBIDDEN,
                    "{\"code\":403,\"message\":\"无操作权限（缺少权限点 " + requirePerm.value() + "）\"}");
            return false;
        } catch (Exception e) {
            log.error("权限点判定服务不可用：{} {} - {}", request.getMethod(), relativePath, e.getMessage());
            writeJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "{\"code\":503,\"message\":\"权限服务不可用，请稍后重试\"}");
            return false;
        }
    }

    /**
     * 白名单判定：配置白名单 + 代码固定白名单，均按前缀匹配（支持 /static/** 类写法简化为 /static）。
     */
    private boolean isWhiteListed(String path) {
        for (String item : FIXED_WHITE_LIST) {
            if (path.startsWith(item)) {
                return true;
            }
        }
        if (StringUtils.hasText(whiteListConfig)) {
            for (String item : whiteListConfig.split(",")) {
                String trimmed = item.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (path.startsWith(trimmed)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 未登录处理：页面导航 302 跳转登录页；AJAX/API 返回 401 JSON（携带 redirectUrl 供前端跳转）。
     * <p>登录页地址按当前请求动态解析（支持反向代理头），配置 auth.login-page-url 可覆盖。
     */
    private void handleUnauthorized(HttpServletRequest request, HttpServletResponse response) throws Exception {
        String loginUrl = RequestOriginResolver.resolveUrl(request, loginPageUrl, DEFAULT_LOGIN_PATH);
        String accept = request.getHeader("Accept");
        if (accept != null && accept.contains("text/html")) {
            response.sendRedirect(loginUrl);
            return;
        }
        writeJson(response, HttpServletResponse.SC_UNAUTHORIZED,
                "{\"code\":401,\"message\":\"未登录\",\"redirectUrl\":\"" + escapeJson(loginUrl) + "\"}");
    }

    /** JSON 字符串转义（URL 通常不含引号/反斜杠，防御性处理） */
    private String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 输出 JSON 响应
     */
    private void writeJson(HttpServletResponse response, int status, String body) throws Exception {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(body);
    }
}
