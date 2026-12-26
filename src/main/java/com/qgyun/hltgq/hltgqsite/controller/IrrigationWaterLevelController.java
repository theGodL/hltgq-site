package com.qgyun.hltgq.hltgqsite.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.service.IrrigationWaterLevelService;
import com.qgyun.hltgq.hltgqsite.vo.IrrigationWaterLevelChartVO;
import com.qgyun.hltgq.hltgqsite.vo.IrrigationWaterLevelHistoryVO;
import com.qgyun.hltgq.hltgqsite.vo.IrrigationWaterLevelVO;
import com.qgyun.hltgq.hltgqsite.vo.WaterLevelTrendVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/**
 * 水位监测-灌区接口
 * <p>
 * 返回所有站点的最新一条水位数据，每个站点只有一条。
 * 返回字段：站点名称、站点ID、站点编号、监测日期、水位值(m)、1h水位涨幅(cm)。
 * 支持根据站点和监测日期查询，支持自定义分页。
 */
@RestController
@RequestMapping("/irrigation-water-level")
public class IrrigationWaterLevelController {

    @Autowired
    private IrrigationWaterLevelService irrigationWaterLevelService;

    @Autowired
    private DataScopeService dataScopeService;

    /**
     * 分页查询灌区水位数据
     *
     * @param page      页码（默认1）
     * @param size      每页条数（默认20）
     * @param stcd      站点编号（可选）
     * @param startTime 监测开始时间（可选，格式：yyyy-MM-dd HH:mm:ss）
     * @param endTime   监测结束时间（可选，格式：yyyy-MM-dd HH:mm:ss）
     * @param zone      灌区范围（可选）：hlt=花凉亭灌区 / mth=麻塘湖灌区；不传=全部
     * @param canalId   渠系 id（可选，站点表 ywvyds → 渠系管理表 id；传入时按渠系树过滤，
     *                  与 zone 叠加取交集）；不传=全部
     * @return 分页结果
     */
    @GetMapping("/page")
    public Page<IrrigationWaterLevelVO> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false) String zone,
            @RequestParam(required = false) String canalId) {
        return irrigationWaterLevelService.page(
                new Page<>(page, size), stcd, startTime, endTime,
                dataScopeService.enforceZone(zone), canalId);
    }

    /**
     * 水位变化图表：单站点小时级水位值 + 水位变化（用于水位统计曲线图）
     * stcd 必填；startTime/endTime 非必填，默认近 7 天
     */
    @GetMapping("/chart")
    public IrrigationWaterLevelChartVO waterLevelChart(
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        LocalDateTime now = LocalDateTime.now().withMinute(0).withSecond(0).withNano(0);
        if (endTime == null) endTime = now;
        if (startTime == null) startTime = now.minusDays(7);
        dataScopeService.assertStationVisible(stcd);
        return irrigationWaterLevelService.waterLevelChart(stcd, startTime, endTime);
    }

    /**
     * 水位趋势图表：单站点水位曲线（用于水位监测-详情趋势图、大屏）
     * stcd 必填；startTime/endTime 非必填，默认近 7 天
     * <p>默认小时级（整点补齐，适合看整体走势）；granularity=raw 时按实际采集时刻逐条出点
     * （x 轴为真实时间，保留曲线细节，画水位/库容细节曲线用这个）；minute 为 raw 的历史别名，两者等价。
     */
    @GetMapping("/trend")
    public WaterLevelTrendVO trend(
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false, defaultValue = "hour") String granularity) {
        // 默认近 7 天：小时级截止到整点，原始采集粒度（raw/minute）截止到当前分钟
        boolean raw = isRawGranularity(granularity);
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        if (!raw) {
            now = now.withMinute(0);
        }
        if (endTime == null) endTime = now;
        if (startTime == null) startTime = endTime.minusDays(7);
        dataScopeService.assertStationVisible(stcd);
        return irrigationWaterLevelService.waterLevelTrend(stcd, startTime, endTime, granularity);
    }

    /** 原始采集粒度判断：raw 为语义别名，minute 为历史命名，两者等价 */
    private static boolean isRawGranularity(String granularity) {
        return "raw".equalsIgnoreCase(granularity) || "minute".equalsIgnoreCase(granularity);
    }

    /**
     * 水位历史数据（分页）：单站点小时级水位值 + 1h涨幅
     * stcd 必填；startTime/endTime 非必填，默认近 7 天
     */
    @GetMapping("/history")
    public Page<IrrigationWaterLevelHistoryVO> history(
            @RequestParam String stcd,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        LocalDateTime now = LocalDateTime.now().withMinute(0).withSecond(0).withNano(0);
        if (endTime == null) endTime = now;
        if (startTime == null) startTime = now.minusDays(7);
        dataScopeService.assertStationVisible(stcd);
        return irrigationWaterLevelService.waterLevelHistory(stcd, startTime, endTime, page, size);
    }
}
