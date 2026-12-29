package com.qgyun.hltgq.hltgqsite.controller;

import com.qgyun.hltgq.hltgqsite.auth.UnauthorizedException;
import com.qgyun.hltgq.hltgqsite.service.RainOpsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/**
 * 雨量数据运维接口（供无 VPN 环境下的查询核验与假数据修复调用）。
 *
 * <p>鉴权：请求头 {@code X-Rain-Ops-Token}（或 {@code Authorization: Bearer <token>}），
 * 令牌配置在 {@code rain-ops.token}（可用环境变量 {@code RAIN_OPS_TOKEN} 覆盖）。
 * 该路径已加入 {@code auth.white-list}，不走平台会话；未携带正确令牌一律 401。
 *
 * <p>接口说明见 {@code src/main/resources/rain-ops-api.md}。
 */
@RestController
@RequestMapping("/rain-ops")
public class RainOpsController {

    @Autowired
    private RainOpsService rainOpsService;

    @Value("${rain-ops.token:}")
    private String opsToken;

    @Value("${rain-ops.enabled:true}")
    private boolean opsEnabled;

    @GetMapping("/ping")
    public Map<String, Object> ping(HttpServletRequest request) {
        requireAuth(request);
        return rainOpsService.ping();
    }

    /** 雨量站列表（含设备、指标、补偿配置） */
    @GetMapping("/stations")
    public List<Map<String, Object>> stations(HttpServletRequest request,
                                              @RequestParam(required = false) String keyword,
                                              @RequestParam(required = false, defaultValue = "false") boolean reservoirOnly) {
        requireAuth(request);
        return rainOpsService.stations(keyword, reservoirOnly);
    }

    /** 雨量明细（默认包含已软删行，按 tm 升序） */
    @GetMapping("/rain-info")
    public Map<String, Object> rainInfo(HttpServletRequest request,
                                        @RequestParam(required = false) String stcd,
                                        @RequestParam(required = false) String station,
                                        @RequestParam(required = false) String siteId,
                                        @RequestParam(required = false) String startTime,
                                        @RequestParam(required = false) String endTime,
                                        @RequestParam(required = false) Boolean includeDeleted,
                                        @RequestParam(required = false) Integer limit) {
        requireAuth(request);
        return rainOpsService.rainInfo(stcd, station, siteId, startTime, endTime, includeDeleted, limit);
    }

    /** 原始报文（默认 rainInfo） */
    @GetMapping("/messages")
    public Map<String, Object> messages(HttpServletRequest request,
                                        @RequestParam(required = false) String stcd,
                                        @RequestParam(required = false) String station,
                                        @RequestParam(required = false) String siteId,
                                        @RequestParam(required = false) String startTime,
                                        @RequestParam(required = false) String endTime,
                                        @RequestParam(required = false) String msg,
                                        @RequestParam(required = false) Integer limit) {
        requireAuth(request);
        return rainOpsService.messages(stcd, station, siteId, startTime, endTime, msg, limit);
    }

    /** 各雨量站最新一条未删记录 + 指标 + 补偿配置 */
    @GetMapping("/latest")
    public List<Map<String, Object>> latest(HttpServletRequest request,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false, defaultValue = "false") boolean reservoirOnly) {
        requireAuth(request);
        return rainOpsService.latest(keyword, reservoirOnly);
    }

    /** 补偿配置列表 */
    @GetMapping("/adjusts")
    public List<Map<String, Object>> adjusts(HttpServletRequest request,
                                             @RequestParam(required = false) String stcd,
                                             @RequestParam(required = false) String station,
                                             @RequestParam(required = false) String siteId) {
        requireAuth(request);
        return rainOpsService.adjusts(stcd, station, siteId);
    }

    /** 软删时间窗口内假雨量，可选配置补偿与修正后续已入库行（支持 dryRun/confirm） */
    @PostMapping("/delete-window")
    public Map<String, Object> deleteWindow(HttpServletRequest request,
                                            @RequestBody(required = false) Map<String, Object> body) {
        requireAuth(request);
        return rainOpsService.deleteWindow(body);
    }

    /** 修正历史已入库 DYP 偏移并重算 rainfall1h/3h/6h（支持 dryRun/confirm） */
    @PostMapping("/fix-dyp")
    public Map<String, Object> fixDyp(HttpServletRequest request,
                                      @RequestBody(required = false) Map<String, Object> body) {
        requireAuth(request);
        return rainOpsService.fixDyp(body);
    }

    /** 仅新增/更新/停用补偿配置（支持 dryRun/confirm） */
    @PostMapping("/adjust")
    public Map<String, Object> adjust(HttpServletRequest request,
                                      @RequestBody(required = false) Map<String, Object> body) {
        requireAuth(request);
        return rainOpsService.adjustConfig(body);
    }

    /** 恢复单行软删数据（支持 dryRun/confirm） */
    @PostMapping("/restore")
    public Map<String, Object> restore(HttpServletRequest request,
                                       @RequestBody(required = false) Map<String, Object> body) {
        requireAuth(request);
        return rainOpsService.restore(body);
    }

    private void requireAuth(HttpServletRequest request) {
        if (!opsEnabled || opsToken == null || opsToken.trim().isEmpty()) {
            throw new UnauthorizedException("雨量运维接口未启用");
        }
        String provided = request.getHeader("X-Rain-Ops-Token");
        if (provided == null || provided.trim().isEmpty()) {
            String auth = request.getHeader("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                provided = auth.substring(7).trim();
            }
        }
        if (provided == null || provided.trim().isEmpty()) {
            throw new UnauthorizedException("缺少 X-Rain-Ops-Token 请求头");
        }
        byte[] expected = opsToken.trim().getBytes(StandardCharsets.UTF_8);
        byte[] actual = provided.trim().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new UnauthorizedException("雨量运维接口令牌无效");
        }
    }
}
