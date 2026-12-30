package com.qgyun.hltgq.hltgqsite.controller;

import com.qgyun.hltgq.hltgqsite.auth.UserContext;
import com.qgyun.hltgq.hltgqsite.auth.UserContextHolder;
import com.qgyun.hltgq.hltgqsite.perm.PermGrantService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 按钮权限点接口（perm.js 调用）：返回当前登录人的权限点编码集合，
 * 页面据此控制按钮显隐（data-perm / HltPerm.has）。
 * <p>登录会话即可访问（不做管理员限制）；无权限点返回空集合。
 */
@RestController
public class PermController {

    @Autowired
    private PermGrantService permGrantService;

    /**
     * 当前登录人权限点集合：{code:0, message:"ok", data:["rain:adjust", ...]}。
     */
    @GetMapping("/auth/perm/points")
    public Map<String, Object> permPoints() {
        UserContext user = UserContextHolder.currentUser();
        Set<String> points = user == null || user.getUserId() == null
                ? new HashSet<>()
                : permGrantService.pointsOfUser(user.getUserId().trim());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("code", 0);
        resp.put("message", "ok");
        resp.put("data", new ArrayList<>(points));
        return resp;
    }

    /**
     * 页面访问权（perm.js 无权遮罩）：path 与平台菜单 url 匹配，按登录人角色页面授权判定。
     * 管理员 / 角色未启用授权过滤 / 菜单未登记的页面 → 可访问。
     */
    @GetMapping("/auth/perm/page-access")
    public Map<String, Object> pageAccess(@RequestParam String path) {
        UserContext user = UserContextHolder.currentUser();
        boolean accessible = user != null && user.getUserId() != null
                && permGrantService.pageAccessible(user.getUserId().trim(), path);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("code", 0);
        resp.put("message", "ok");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("accessible", accessible);
        resp.put("data", data);
        return resp;
    }
}
