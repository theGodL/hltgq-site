package com.qgyun.hltgq.hltgqsite.controller;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.metadata.OrderItem;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.auth.RequireAdmin;
import com.qgyun.hltgq.hltgqsite.auth.RequirePerm;
import com.qgyun.hltgq.hltgqsite.entity.StPptnR;
import com.qgyun.hltgq.hltgqsite.model.util.ApiResultUtils;
import com.qgyun.hltgq.hltgqsite.service.StPptnRService;
import com.qgyun.hltgq.hltgqsite.vo.GqDailyRainfallVO;
import com.qgyun.hltgq.hltgqsite.vo.GqRainfallChartVO;
import com.qgyun.hltgq.hltgqsite.vo.GqRainfallVO;
import com.qgyun.hltgq.hltgqsite.vo.ReservoirExtremeRainfallVO;
import com.qgyun.hltgq.hltgqsite.vo.ReservoirPeriodRainfallVO;
import com.qgyun.hltgq.hltgqsite.vo.ReservoirRainfallBriefVO;
import com.qgyun.hltgq.hltgqsite.vo.ReservoirRainfallVO;
import com.qgyun.hltgq.hltgqsite.vo.ReservoirTenDayRainfallVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/st-pptn-r")
public class StPptnRController {

    @Autowired
    private StPptnRService stPptnRService;

    @Autowired
    private DataScopeService dataScopeService;

    /**
     * 每站最新水文日聚合（原始 DRP 直接聚合，非业务雨量口径）
     * 注意：花凉亭水库报文 DRP 恒为 0，该接口返回 0 属真实入库值；
     * 业务雨量请用 /reservoir-rainfall 等 reservoir 系列接口（基于 DYP 增量）。
     */
    @GetMapping("/latest")
    public List<StPptnR> latest() {
        List<StPptnR> list = stPptnRService.latestPerStation();
        if (!dataScopeService.isMthScoped()) {
            return list;
        }
        // 数据范围收口：麻塘湖范围登录人只返回麻塘湖站点
        List<StPptnR> scoped = new ArrayList<>();
        if (list != null) {
            for (StPptnR row : list) {
                if (row != null && dataScopeService.isMthSiteKey(row.getStcd())) {
                    scoped.add(row);
                }
            }
        }
        return scoped;
    }

    @GetMapping("/list")
    public List<StPptnR> list(@RequestParam(required = false) String stcd) {
        QueryWrapper<StPptnR> wrapper = new QueryWrapper<StPptnR>().orderByAsc("TM");
        if (stcd != null) {
            dataScopeService.assertStationVisible(stcd);
            wrapper.eq("STCD", stcd);
        } else if (dataScopeService.isMthScoped()) {
            // 数据范围收口：麻塘湖范围登录人不传站码时仅返回麻塘湖站点
            Set<String> keys = dataScopeService.mthSiteKeys();
            if (keys == null || keys.isEmpty()) {
                wrapper.apply("1=0");
            } else {
                wrapper.in("STCD", keys);
            }
        } else {
            // 全站模式仅保留监测类型含雨量 #2# 的站点
            wrapper.inSql("STCD", "SELECT iofhpi FROM \"qixiao-apaas\".t_auto_hltgq_5nw74_vnqqef WHERE epjutj LIKE '%#2#%'");
        }
        // 软删过滤（监测数据删除方案 §5.4）：已删行不展示
        wrapper.apply("deleted IS NOT TRUE");
        return stPptnRService.list(wrapper);
    }

    /**
     * 雨量原始数据每日聚合分页（原始 DRP 直接聚合，非业务雨量口径）
     * 注意：花凉亭水库报文 DRP 恒为 0，业务雨量请用 /reservoir-rainfall（基于 DYP 增量）。
     */
    @GetMapping("/page-daily")
    public IPage<StPptnR> pageDaily(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        QueryWrapper<StPptnR> wrapper = new QueryWrapper<>();
        applyRainStcdScope(wrapper, stcd);
        if (startTime != null) wrapper.ge("TM", Timestamp.valueOf(startTime));
        if (endTime != null) wrapper.le("TM", Timestamp.valueOf(endTime));
        // 软删过滤（监测数据删除方案 §5.4）：已删行不展示
        wrapper.apply("deleted IS NOT TRUE");
        return stPptnRService.dailyPage(new Page<>(page, size), wrapper);
    }

    /** 雨量原始数据查询站码范围收口：指定 stcd 校验归属；不传时麻塘湖范围登录人只查麻塘湖站点 */
    private void applyRainStcdScope(QueryWrapper<StPptnR> wrapper, String stcd) {
        if (stcd != null) {
            dataScopeService.assertStationVisible(stcd);
            wrapper.eq("STCD", stcd);
            return;
        }
        if (dataScopeService.isMthScoped()) {
            Set<String> keys = dataScopeService.mthSiteKeys();
            if (keys == null || keys.isEmpty()) {
                wrapper.apply("1=0");
            } else {
                wrapper.in("STCD", keys);
            }
            return;
        }
        // 全站模式仅保留监测类型含雨量 #2# 的站点
        wrapper.inSql("STCD", "SELECT iofhpi FROM \"qixiao-apaas\".t_auto_hltgq_5nw74_vnqqef WHERE epjutj LIKE '%#2#%'");
    }

    @GetMapping("/page")
    public Page<StPptnR> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        QueryWrapper<StPptnR> wrapper = new QueryWrapper<>();
        applyRainStcdScope(wrapper, stcd);
        if (startTime != null) wrapper.ge("TM", Timestamp.valueOf(startTime));
        if (endTime != null) wrapper.le("TM", Timestamp.valueOf(endTime));
        // 软删过滤（监测数据删除方案 §5.4）：已删行不展示
        wrapper.apply("deleted IS NOT TRUE");
        return (Page<StPptnR>) stPptnRService.page(new Page<StPptnR>(page, size).addOrder(OrderItem.asc("TM")), wrapper);
    }

    @GetMapping("/export")
    public List<StPptnR> export(
            @RequestParam(required = false) String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        QueryWrapper<StPptnR> wrapper = new QueryWrapper<StPptnR>().orderByAsc("TM");
        applyRainStcdScope(wrapper, stcd);
        if (startTime != null) wrapper.ge("TM", Timestamp.valueOf(startTime));
        if (endTime != null) wrapper.le("TM", Timestamp.valueOf(endTime));
        // 软删过滤（监测数据删除方案 §5.4）：已删行不展示
        wrapper.apply("deleted IS NOT TRUE");
        return stPptnRService.list(wrapper);
    }

    @GetMapping
    public StPptnR getOne(
            @RequestParam String stcd,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime tm) {
        dataScopeService.assertStationVisible(stcd);
        // 软删过滤（监测数据删除方案 §5.4）：已删行不可见（恢复请走历史数据管理接口）
        return stPptnRService.getOne(new QueryWrapper<StPptnR>()
                .eq("STCD", stcd)
                .eq("TM", Timestamp.valueOf(tm))
                .apply("deleted IS NOT TRUE"));
    }

    @PostMapping
    public boolean save(@RequestBody StPptnR stPptnR) {
        return stPptnRService.saveOrUpdateByKey(stPptnR);
    }

    @PutMapping
    public boolean update(@RequestBody StPptnR stPptnR) {
        return stPptnRService.update(stPptnR, new UpdateWrapper<StPptnR>()
                .eq("STCD", stPptnR.getStcd())
                .eq("TM", Timestamp.valueOf(stPptnR.getTm())));
    }

    /**
     * 删除（兼容保留）：物理删除已废弃——统一转为软删（写 deleted 标记 + 审计列，监测数据删除方案 §5.2），
     * 数据行保留占位防重投复活；删除的生效方式＝入库前值/基线过滤（见 mq）。
     * <p>管理表单删除请走 /st-pptn-r/manage/delete（含三级护栏确认交互）；本通道为兼容入口，不做级别确认。
     */
    @RequirePerm("stppn:manage")
    @DeleteMapping
    public boolean delete(
            @RequestParam String stcd,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime tm) {
        return stPptnRService.softDeleteDirect(stcd, tm);
    }

    /**
     * 灌区雨量监测：每站点最新一条，含1h/3h/6h时段降雨增量
     * 支持按站点编号、渠系、监测日期范围筛选，自定义分页
     * 站点口径：未传 stcd 时返回灌区站点（排除水库 13 站）；
     *          显式传 stcd 时返回该站数据（含水库站点，支持单独查询库上站点）
     *
     * @param canalId 渠系 id（可选，站点表 ywvyds → 渠系管理表 id；传入时按渠系树过滤，
     *                返回该渠系及其所有子孙渠系下的站点）
     * @param zone    灌区范围（可选）：hlt=花凉亭灌区（含空渠系站点，排除麻塘湖站点）、
     *                mth=麻塘湖灌区（只含麻塘湖子树与兜底站）；不传=不过滤
     */
    @GetMapping("/gq-rainfall")
    public IPage<GqRainfallVO> gqRainfall(
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "20") long size,
            @RequestParam(required = false) String stcd,
            @RequestParam(required = false) String canalId,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false) String zone) {
        return stPptnRService.gqRainfallPage(page, size, stcd, canalId, startTime, endTime,
                dataScopeService.enforceZone(zone));
    }

    /**
     * 灌区雨量变化图表：单站点增量+累计雨量
     * stcd 必填；startTime/endTime 非必填，默认近 7 天
     * 默认小时级（序列起点对齐查询起始日当天 8:00，早8点开始而非0点）；
     * granularity=minute 时按实际采集时刻逐条出点（分钟级精度，x 轴为真实时间）
     */
    @GetMapping("/gq-rainfall-chart")
    public GqRainfallChartVO gqRainfallChart(
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false, defaultValue = "hour") String granularity) {
        dataScopeService.assertStationVisible(stcd);
        // 默认近 7 天：小时级截止到整点，分钟级截止到当前分钟
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        if (!"minute".equalsIgnoreCase(granularity)) {
            now = now.withMinute(0);
        }
        if (endTime == null) endTime = now;
        if (startTime == null) startTime = now.minusDays(7);
        return stPptnRService.gqRainfallChart(stcd, startTime, endTime, granularity);
    }

    /**
     * 灌区雨量历史：单站点全部记录（含1h/3h/6h时段增量），支持时间范围筛选
     * stcd 必填（显式指定站点即返回该站数据，含水库站点）
     */
    @GetMapping("/gq-rainfall-history")
    public IPage<GqRainfallVO> gqRainfallHistory(
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "20") long size,
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        dataScopeService.assertStationVisible(stcd);
        return stPptnRService.gqRainfallHistoryPage(page, size, stcd, startTime, endTime);
    }

    /**
     * 灌区日雨情（非水库站点，双视角）
     * stations[]: 实时雨情 — 各站点最新观测快照（latestTm = 实际观测时间，
     *             latestDrp = 当前降雨量 = 最新观测所在水文日的 DYP 正向增量）
     * days[]:    日雨情 — 按水文日（8:00 切分）聚合的逐日雨量透视表
     * 站点集合 = 雨量表全部 STCD 排除水库 13 站（STCD + 名称双重排除）
     * startDate/endDate 非必填，默认当天
     * canalId 可选：传入时只统计该渠系及其子孙渠系下的站点（与灌区实时雨情 /gq-rainfall 同口径）
     * zone 可选：hlt 排除麻塘湖站点、mth 仅含麻塘湖站点（灌区 Tab 分区展示）；空值不过滤
     */
    @GetMapping("/gq-daily-rainfall")
    public GqDailyRainfallVO gqDailyRainfall(
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate endDate,
            @RequestParam(required = false) String canalId,
            @RequestParam(required = false) String zone) {
        LocalDate now = LocalDate.now();
        if (startDate == null) startDate = now;
        if (endDate == null) endDate = now;
        return stPptnRService.gqDailyRainfall(startDate, endDate, canalId,
                dataScopeService.enforceZone(zone));
    }

    /**
     * 水库实时雨情 / 水库日雨情（双视角）
     * stations[]: 实时雨情 — 各站点最新观测快照（latestTm = 实际观测时间，
     *             latestDrp = 当前降雨量 = 最新观测所在水文日的 DYP 正向增量）
     * days[]:    日雨情 — 按水文日（8:00 切分，8 点整归当日标签）聚合的逐日雨量透视表
     * startDate/endDate 非必填，默认当天
     */
    @GetMapping("/reservoir-rainfall")
    public ReservoirRainfallVO reservoirRainfall(
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate endDate) {
        dataScopeService.assertNotMthScoped("无权访问花凉亭水库数据");
        LocalDate now = LocalDate.now();
        if (startDate == null) startDate = now;
        if (endDate == null) endDate = now;
        return stPptnRService.reservoirRainfall(startDate, endDate);
    }

    /**
     * 水库时段雨情：12 个固定站点，按可配时间间隔聚合时段雨量
     * startDate/endDate 非必填默认当天，interval 默认 60（可选 15/30/45/60/120/180/240/360/480/720/1440）
     */
    private static final Set<Integer> VALID_INTERVALS = new HashSet<>(Arrays.asList(
            15, 30, 45, 60, 120, 180, 240, 360, 480, 720, 1440));

    @GetMapping("/reservoir-period-rainfall")
    public ReservoirPeriodRainfallVO reservoirPeriodRainfall(
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate endDate,
            @RequestParam(defaultValue = "60") int interval) {
        dataScopeService.assertNotMthScoped("无权访问花凉亭水库数据");
        if (!VALID_INTERVALS.contains(interval)) {
            throw new IllegalArgumentException("interval 不合法: " + interval
                    + "（可选 15/30/45/60/120/180/240/360/480/720/1440 分钟）");
        }
        LocalDate now = LocalDate.now();
        if (startDate == null) startDate = now;
        if (endDate == null) endDate = now;
        return stPptnRService.reservoirPeriodRainfall(startDate, endDate, interval);
    }

    /**
     * 水库旬月雨情：12 个固定站点，按旬（上/中/下旬）聚合雨量 + 平均值
     * 支持年份 + 月份区间（如 year=2026&startMonth=8&endMonth=8 单月或跨月区间）
     * 兼容旧参数 yearMonth（yyyy-MM，单月），year 默认当年
     */
    @GetMapping("/reservoir-ten-day-rainfall")
    public ReservoirTenDayRainfallVO reservoirTenDayRainfall(
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) String yearMonth,
            @RequestParam(defaultValue = "1") int startMonth,
            @RequestParam(defaultValue = "12") int endMonth) {
        dataScopeService.assertNotMthScoped("无权访问花凉亭水库数据");
        int y = (year != null) ? year : LocalDate.now().getYear();
        if (yearMonth != null && !yearMonth.isEmpty()) {
            // 旧参数兼容：yearMonth=yyyy-MM 视为单月区间
            y = Integer.parseInt(yearMonth.substring(0, 4));
            int month = Integer.parseInt(yearMonth.substring(5, 7));
            startMonth = month;
            endMonth = month;
        }
        if (startMonth < 1 || startMonth > 12 || endMonth < 1 || endMonth > 12) {
            throw new IllegalArgumentException("月份区间不合法: startMonth=" + startMonth + ", endMonth=" + endMonth);
        }
        return stPptnRService.reservoirTenDayRainfall(y, startMonth, endMonth);
    }

    /**
     * 水库极值雨情：12 个站点在各时间窗口内的最大雨量
     * startDate/endDate 非必填，默认当月
     */
    @GetMapping("/reservoir-extreme-rainfall")
    public List<ReservoirExtremeRainfallVO> reservoirExtremeRainfall(
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate endDate) {
        dataScopeService.assertNotMthScoped("无权访问花凉亭水库数据");
        LocalDate now = LocalDate.now();
        if (startDate == null) startDate = now.withDayOfMonth(1);
        if (endDate == null) endDate = now;
        return stPptnRService.reservoirExtremeRainfall(startDate, endDate);
    }

    /**
     * 水库雨情简报：指定日期各站点日/旬/月三级雨量
     * date 非必填，默认当天
     */
    @GetMapping("/reservoir-rainfall-brief")
    public List<ReservoirRainfallBriefVO> reservoirRainfallBrief(
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate date) {
        dataScopeService.assertNotMthScoped("无权访问花凉亭水库数据");
        if (date == null) date = LocalDate.now();
        return stPptnRService.reservoirRainfallBrief(date);
    }

    // ======================== 历史数据管理（监测数据删除方案 §5.2；仅系统管理员） ========================

    /**
     * 历史数据管理分页：展示 tm/dyp 等数据列 + deleted 状态与审计列（含已删除视图——方案 §5.2 唯一例外）。
     *
     * @param includeDeleted 含已删行（兼容旧交互），默认仅未删行
     * @param deletedOnly    「已删除数据」视图：仅已删行（供恢复/回滚）
     */
    @RequirePerm("stppn:manage")
    @GetMapping("/manage/page")
    public IPage<StPptnR> managePage(
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "20") long size,
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(defaultValue = "false") boolean includeDeleted,
            @RequestParam(defaultValue = "false") boolean deletedOnly) {
        return stPptnRService.managePage(page, size, stcd, startTime, endTime, includeDeleted, deletedOnly);
    }

    /**
     * 删除预检（护栏级别判定，不改数据）：返回 needConfirm/levels/warning，
     * 级别：baseline=命中当前基线行（强化提示）、recent=最近 24h 内、normal=常规（方案 §5.3）。
     */
    @RequirePerm("stppn:manage")
    @PostMapping("/manage/delete-precheck")
    public Map<String, Object> deletePrecheck(
            @RequestParam String stcd,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime tm) {
        return stPptnRService.deletePrecheck(stcd, tm);
    }

    /**
     * 软删（两段式确认）：重判护栏级别并与 confirm 比对，一致才执行；
     * 首次调用（不携 confirm）或级别已变化时返回 needConfirm + warning，由前端展示确认后再调。
     * <p>adjustValue=随删配补偿的设备偏差（可选；正=多灌、负=少灌、0=设备复位停用补偿），
     * 数据维护页必填提交；与软删同事务，结果在返回体 adjust 键。
     */
    @RequirePerm("stppn:manage")
    @PostMapping("/manage/delete")
    public Map<String, Object> manageDelete(
            @RequestParam String stcd,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime tm,
            @RequestParam(required = false) String confirm,
            @RequestParam(required = false) BigDecimal adjustValue) {
        return stPptnRService.softDelete(stcd, tm, confirm, adjustValue);
    }

    /** 恢复一行（deleted 翻转 + 审计列刷新；恢复的生效方式同为入库过滤） */
    @RequirePerm("stppn:manage")
    @PostMapping("/manage/restore")
    public Map<String, Object> manageRestore(
            @RequestParam String stcd,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime tm) {
        stPptnRService.restore(stcd, tm);
        return ApiResultUtils.ok();
    }
}
