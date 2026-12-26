package com.qgyun.hltgq.hltgqsite.h5.controller;

import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.auth.UnauthorizedException;
import com.qgyun.hltgq.hltgqsite.auth.UserContext;
import com.qgyun.hltgq.hltgqsite.auth.UserContextHolder;
import com.qgyun.hltgq.hltgqsite.h5.service.H5PatrolScheduleService;
import com.qgyun.hltgq.hltgqsite.h5.service.H5StatService;
import com.qgyun.hltgq.hltgqsite.h5.service.H5WaterResourceService;
import com.qgyun.hltgq.hltgqsite.h5.service.MessageService;
import com.qgyun.hltgq.hltgqsite.h5.vo.H5PatrolSchedulePageVO;
import com.qgyun.hltgq.hltgqsite.h5.vo.H5PatrolStartRequest;
import com.qgyun.hltgq.hltgqsite.h5.vo.H5PatrolStartVO;
import com.qgyun.hltgq.hltgqsite.h5.vo.H5PatrolStationVO;
import com.qgyun.hltgq.hltgqsite.h5.vo.InspectionResultStatsVO;
import com.qgyun.hltgq.hltgqsite.h5.vo.MessagePageVO;
import com.qgyun.hltgq.hltgqsite.h5.vo.MessageReadRequest;
import com.qgyun.hltgq.hltgqsite.h5.vo.MessageSummaryVO;
import com.qgyun.hltgq.hltgqsite.h5.vo.PatrolIssueMonthlyVO;
import com.qgyun.hltgq.hltgqsite.h5.vo.WaterResourceOverviewVO;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * H5 移动端接口：巡查及问题统计 / 维修养护统计 / 消息中心 / 巡检计划列表、关联点位与开始巡检 / 水资源概览。
 * <p>全部接口需登录态（拦截器校验），当前登录人取自 {@link UserContextHolder}，
 * 消息中心未读与已读均为当前登录人视角。
 */
@RestController
@RequestMapping("/h5")
public class H5Controller {

    private final H5StatService statService;
    private final MessageService messageService;
    private final H5PatrolScheduleService patrolScheduleService;
    private final H5WaterResourceService waterResourceService;

    @org.springframework.beans.factory.annotation.Autowired
    private DataScopeService dataScopeService;

    public H5Controller(H5StatService statService, MessageService messageService,
                        H5PatrolScheduleService patrolScheduleService,
                        H5WaterResourceService waterResourceService) {
        this.statService = statService;
        this.messageService = messageService;
        this.patrolScheduleService = patrolScheduleService;
        this.waterResourceService = waterResourceService;
    }

    /**
     * 巡查及问题统计（柱状图）：近 12 个月每月巡查任务数（巡检计划口径，含已取消）与问题数（按风险等级拆三档）。
     *
     * @param endMonth 统计基准月 yyyy-MM（默认当前月），返回该月及往前 11 个月
     */
    @GetMapping("/patrol-issue-monthly")
    public PatrolIssueMonthlyVO patrolIssueMonthly(
            @RequestParam(required = false) String endMonth) {
        return statService.patrolIssueMonthly(endMonth);
    }

    /**
     * 维修养护统计（饼状图）：已提交巡检记录按巡检结果 result 分组，固定 6 档。
     *
     * @param startTime 巡检时间起（含）yyyy-MM-dd HH:mm:ss，可选
     * @param endTime   巡检时间止（含）yyyy-MM-dd HH:mm:ss，可选
     */
    @GetMapping("/inspection-result-stats")
    public InspectionResultStatsVO inspectionResultStats(
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return statService.inspectionResultStats(startTime, endTime);
    }

    /**
     * 我的巡检计划分页列表：仅当前登录人被指派且「已发布 #2#（展示态细分 未开始/进行中）/ 已完成 #3#」
     * 的计划（草稿/已取消、他人计划不入列）；未开始/进行中按该计划下是否存在巡检记录判定。
     * <p>每行带 draftRecordId（当前空白占位草稿 id，无则 null）：提交巡检记录时优先用它更新+提交，
     * 不再另建记录，避免「草稿 + 正式」两条。
     *
     * @param name   任务名称模糊（title），可选
     * @param status 状态：未开始/进行中/已完成 或编码 #5#/#2#/#3#，可选（不传返回全部；URL 中 # 转义 %23）
     * @param page   页码，默认 1（越界返回空页）
     * @param size   每页条数，默认 10，上限 100
     */
    @GetMapping("/patrol-schedule/list")
    public H5PatrolSchedulePageVO patrolScheduleList(
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "10") long size) {
        return patrolScheduleService.list(name, status, currentUserId(), page, size);
    }

    /**
     * 计划关联点位查询（添加巡检记录页点位选择）：入参巡检计划 id，返回该计划「巡查范围」内
     * 设置的站点（id/名称/经纬度，按设置顺序）。替代低代码关系查询接口
     * （{@code /ar/ZzrirqCf7oZ4cudrUOY/oiwlwRelQuery}，后者不按计划过滤、返回全部站点）。
     * <p>归属校验：计划未指派给当前登录人返回 400（禁止越权取范围点位）。
     *
     * @param scheduleId 巡检计划 id（必填；空 → 400，计划不存在/未指派给本人 → 400，无范围关系返回空数组）
     */
    @GetMapping("/patrol-schedule/stations")
    public List<H5PatrolStationVO> patrolScheduleStations(
            @RequestParam(required = false) String scheduleId) {
        return patrolScheduleService.stations(scheduleId, currentUserId());
    }

    /**
     * 开始巡检：校验计划归属（仅巡检人员本人）与状态（仅已发布）后落一条草稿占位记录，
     * 计划随即在列表展示为「进行中」。重复调用幂等（已开始返回原记录 id，不重复写入）；
     * 返回的 recordId 即空白草稿 id，前端后续优先用它更新+提交。
     *
     * @param request 请求体，scheduleId 必填；巡检人由服务端取当前登录人
     */
    @PostMapping("/patrol-schedule/start")
    public H5PatrolStartVO patrolScheduleStart(@RequestBody H5PatrolStartRequest request) {
        return patrolScheduleService.start(request == null ? null : request.getScheduleId(), currentUserId());
    }

    /**
     * 水资源概览：聚合返回页面三块组件——列表（水资源分配方案及执行，行 = 用水户）、
     * 两卡片（灌溉总面积 + 已完成供水）、四卡片（各区域灌溉详情：面积 / 供水 / 总需水）。
     * <p>年度区间（yyyy-MM-dd HH:mm:ss，前端 date.min/date.max 直传）可选，缺省=本年度；
     * 年份作用于用水户年度计划/用水申请选取。原「水资源量分布」饼图已下线（响应无 distribution）。
     */
    @GetMapping("/water-resource/overview")
    public WaterResourceOverviewVO waterResourceOverview(
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        // 数据范围收口：麻塘湖部门/角色登录人不返回四县水资源分配/灌溉统计（属花凉亭灌区全口径）
        if (dataScopeService.isMthScoped()) {
            WaterResourceOverviewVO empty = new WaterResourceOverviewVO();
            empty.setAllocationList(java.util.Collections.emptyList());
            empty.setCountyDetails(java.util.Collections.emptyList());
            empty.setIrrigationStats(null);
            return empty;
        }
        return waterResourceService.overview(startDate, endDate);
    }

    /**
     * 未读消息数汇总（角标）：四类未读数基于当前登录人接收记录。
     */
    @GetMapping("/message/summary")
    public MessageSummaryVO messageSummary() {
        return messageService.summary(currentUserId());
    }

    /**
     * 消息分页列表：按类型返回对应结构行。
     *
     * @param messageType 消息类型：#1# 告警 / #2# 举报投诉 / #3# 意见征集 / #4# 值班提醒（URL 中 # 转义 %23）
     * @param page        页码，默认 1
     * @param size        每页条数，默认 10
     */
    @GetMapping("/message/page")
    public MessagePageVO messagePage(
            @RequestParam String messageType,
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "10") long size) {
        return messageService.page(currentUserId(), messageType, page, size);
    }

    /**
     * 标记已读（支持批量，幂等）。
     */
    @PostMapping("/message/read")
    public Map<String, Object> messageRead(@RequestBody MessageReadRequest request) {
        messageService.read(currentUserId(), request.getMessageType(), request.getMessageIds());
        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        return result;
    }

    /**
     * 该类型全部标记已读。
     */
    @PostMapping("/message/read-all")
    public Map<String, Object> messageReadAll(@RequestBody MessageReadRequest request) {
        messageService.readAll(currentUserId(), request.getMessageType());
        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        return result;
    }

    /** 当前登录人主键（auth 开关关闭或未经过拦截器时为 null → 401） */
    private String currentUserId() {
        UserContext user = UserContextHolder.currentUser();
        if (user == null || user.getUserId() == null) {
            throw new UnauthorizedException("未登录");
        }
        return user.getUserId();
    }
}
