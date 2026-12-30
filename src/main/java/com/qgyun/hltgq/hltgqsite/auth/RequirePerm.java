package com.qgyun.hltgq.hltgqsite.auth;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 按钮权限点注解：标注在敏感写接口（方法或类）上，AuthInterceptor 校验当前登录人
 * 是否拥有对应权限点（t_apaas_auth_page.comps 中 key=权限点编码且 allow=true）。
 * <p>权限点编码约定 {@code 模块:动作}（含冒号，如 rain:adjust），定义清单见
 * t_auto_hltgq_perm_point；管理员角色豁免校验。
 * <p>前端配套：页面按钮 data-perm 属性隐藏（perm.js），本注解做后端兜底。
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RequirePerm {

    /** 所需权限点编码（模块:动作） */
    String value();
}
