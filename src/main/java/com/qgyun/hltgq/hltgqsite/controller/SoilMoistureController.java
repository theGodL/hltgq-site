package com.qgyun.hltgq.hltgqsite.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.service.SoilMoistureService;
import com.qgyun.hltgq.hltgqsite.service.StationSiteService;
import com.qgyun.hltgq.hltgqsite.vo.SoilMoistureTrendVO;
import com.qgyun.hltgq.hltgqsite.vo.SoilMoistureVO;
import com.qgyun.hltgq.hltgqsite.vo.StationSiteVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import com.qgyun.hltgq.hltgqsite.model.util.ValueConvertUtils;

/**
 * 墒情监测接口
 */
@RestController
@RequestMapping("/soil-moisture")
public class SoilMoistureController {

    @Autowired
    private SoilMoistureService soilMoistureService;

    @Autowired
    private DataScopeService dataScopeService;

    @Autowired
    private StationSiteService stationSiteService;

    /**
     * 墒情监测-首页（每站点最新一条）
     * <p>包含站点名称、站点编号、时间、10/20/30/40/50/60/80/100 厘米含水量。
     * 支持根据站点（多选，逗号分隔）、渠系和监测日期筛选。
     *
     * @param stcds   站点编号列表，逗号分隔（可选，不传=全部）
     * @param canalId 渠系 id（可选，站点表 ywvyds → 渠系管理表 t_auto_hltgq_knc3g_egvnhw.id；
     *                传入时按渠系树过滤，返回该渠系及其所有子孙渠系下的站点）
     * @param date    监测日期，格式 yyyy-MM-dd（可选）
     * @param zone    灌区范围（可选）：hlt=花凉亭灌区（含空渠系站点，排除麻塘湖站点）、
     *                mth=麻塘湖灌区（只含麻塘湖子树与兜底站）；不传=不过滤
     */
    @GetMapping("/monitoring")
    public List<SoilMoistureVO> monitoring(
            @RequestParam(required = false) String stcds,
            @RequestParam(required = false) String canalId,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate date,
            @RequestParam(required = false) String zone) {
        return soilMoistureService.monitoring(ValueConvertUtils.split(stcds, ","), canalId, date,
                dataScopeService.enforceZone(zone));
    }

    /**
     * 墒情趋势图表
     * <p>默认小时级含水量曲线（8 个深度各一条线，每小时平均、整点补齐），默认近七天数据；
     * granularity=minute 时按实际采集时刻逐条出点（分钟级精度，x 轴为真实时间）。
     *
     * @param stcd        站点编号（必填）
     * @param startTime   起始时间，格式 yyyy-MM-dd HH:mm:ss，可选（默认 7 天前）
     * @param endTime     截止时间，格式 yyyy-MM-dd HH:mm:ss，可选（默认当前时间）
     * @param granularity 统计粒度：hour（默认）/ minute（按实际采集时刻）
     */
    @GetMapping("/trend")
    public SoilMoistureTrendVO trend(
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false, defaultValue = "hour") String granularity) {
        dataScopeService.assertStationVisible(stcd);
        return soilMoistureService.trend(stcd, startTime, endTime, granularity);
    }

    /**
     * 墒情历史数据
     * <p>分页返回指定站点的历史墒情记录（按监测时间倒序），支持根据日期区间查询。
     *
     * @param stcd      站点编号（必填）
     * @param startTime 起始时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param endTime   截止时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param page      页码，默认 1
     * @param size      每页条数，默认 10
     */
    @GetMapping("/history")
    public Page<SoilMoistureVO> history(
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "10") long size) {
        dataScopeService.assertStationVisible(stcd);
        return soilMoistureService.history(stcd, startTime, endTime, page, size);
    }

    /**
     * 墒情监测站点列表（表中有墒情数据的站点，供下拉选择）
     */
    @GetMapping("/sites")
    public List<StationSiteVO> sites() {
        List<StationSiteVO> sites = soilMoistureService.sites();
        // 数据范围收口：麻塘湖部门/角色登录人只返回麻塘湖站点
        return dataScopeService.isMthScoped()
                ? stationSiteService.filterByZone(sites, DataScopeService.SCOPE_MTH) : sites;
    }
}
