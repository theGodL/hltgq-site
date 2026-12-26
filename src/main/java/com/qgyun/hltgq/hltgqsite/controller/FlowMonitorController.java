package com.qgyun.hltgq.hltgqsite.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.service.FlowMonitorService;
import com.qgyun.hltgq.hltgqsite.vo.FlowMonitoringVO;
import com.qgyun.hltgq.hltgqsite.vo.FlowStationVO;
import com.qgyun.hltgq.hltgqsite.vo.FlowTrendVO;
import com.qgyun.hltgq.hltgqsite.vo.PeriodRegimeVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import com.qgyun.hltgq.hltgqsite.model.util.ValueConvertUtils;

/**
 * 流量监测接口
 */
@RestController
@RequestMapping("/flow-monitor")
public class FlowMonitorController {

    @Autowired
    private FlowMonitorService flowMonitorService;

    @Autowired
    private DataScopeService dataScopeService;

    /**
     * 流量监测-最新数据
     * <p>每个站点返回一条最新记录，包含站点名称、监测时间、流量。
     * 支持根据站点编号（多选，逗号分隔）、渠系和日期区间筛选。
     * <p>监测时间 tm 默认取流量表最新记录时间；同时在闸门监测页展示的站点（档案监测类型含闸门 #4#，
     * 且最新开度未被 -999 整孔剔除）改用闸门页同一口径的最新采集时刻，保证两个页面显示一致（闸门页取数
     * 60 秒缓存）；此时若流量表已断联（MQTT 站 30 分钟 / RabbitMQ 站 70 分钟无更新），同时返回 flowTm
     * （累计水量的统计截止时刻）。纯流量站（闸门页不显示）与传 startTime/endTime 的查询不做该替换。
     * <p>isOnline 始终表示流量数据在线状态（按流量表时间判定，不受 tm 替换影响）。
     *
     * @param stcds     站点标识列表，逗号分隔（可选，不传=全部）：站点编号，或站点管理主键
     *                  （站点档案表 id，MQTT 站无站点编号时取其档案主键），任一命中即可取数
     * @param canalId   渠系 id（可选，站点表 ywvyds → 渠系管理表 t_auto_hltgq_knc3g_egvnhw.id；
     *                  传入时按渠系树过滤，返回该渠系及其所有子孙渠系下的站点）
     * @param startTime 起始时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param endTime   截止时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param zone      灌区范围（可选）：hlt=花凉亭灌区（含空渠系站点，排除麻塘湖站点）、
     *                  mth=麻塘湖灌区（只含麻塘湖子树与兜底站）；不传=不过滤
     */
    @GetMapping("/monitoring")
    public List<FlowMonitoringVO> monitoring(
            @RequestParam(required = false) String stcds,
            @RequestParam(required = false) String canalId,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false) String zone) {
        List<String> stcdList = ValueConvertUtils.split(stcds, ",");
        // 数据范围收口：麻塘湖部门/角色登录人一律限定 zone=mth（忽略前端传入）
        return flowMonitorService.monitoring(stcdList, canalId, startTime, endTime,
                dataScopeService.enforceZone(zone));
    }

    /**
     * 流量趋势图表
     * <p>默认小时级流量曲线（每小时平均，整点补齐），默认近七天数据，支持根据日期区间查询；
     * granularity=minute 时按实际采集时刻逐条出点（分钟级精度，x 轴为真实时间）。
     *
     * @param stcd        站点编号（必填）
     * @param startTime   起始时间，格式 yyyy-MM-dd HH:mm:ss，可选（默认 7 天前整点）
     * @param endTime     截止时间，格式 yyyy-MM-dd HH:mm:ss，可选（默认当前时间）
     * @param granularity 统计粒度：hour（默认）/ minute（按实际采集时刻）
     */
    @GetMapping("/trend")
    public FlowTrendVO trend(
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false, defaultValue = "hour") String granularity) {
        dataScopeService.assertStationVisible(stcd);
        return flowMonitorService.trend(stcd, startTime, endTime, granularity);
    }

    /**
     * 流量历史数据
     * <p>分页返回指定站点的历史流量记录（按监测时间倒序），支持根据日期区间查询。
     *
     * @param stcd      站点编号（必填）
     * @param startTime 起始时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param endTime   截止时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param page      页码，默认 1
     * @param size      每页条数，默认 10
     */
    @GetMapping("/history")
    public Page<FlowMonitoringVO> history(
            @RequestParam String stcd,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "10") long size) {
        dataScopeService.assertStationVisible(stcd);
        return flowMonitorService.history(stcd, startTime, endTime, page, size);
    }

    /**
     * 流量图表-固定八站瞬时流量（按日期时间点查询）
     * <p>返回固定顺序八站（渠首进水闸、双庙湖节制闸、南山寺节制闸、太怀干渠进水闸、
     * 毕岭节制闸、汪元渡槽、南干渠进水闸、北干渠进水闸），每站取距选中时间点最近
     * （±20 分钟内）的流量入库数据；20 分钟内无入库数据则该站流量为 null（该时间点无报文）。
     *
     * @param time 选中时间点，格式 yyyy-MM-dd HH:mm（20 分钟粒度，如 2026-09-16 17:40）
     */
    @GetMapping("/station-flow")
    public List<FlowStationVO> stationFlow(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm") LocalDateTime time) {
        // 固定八站均为花凉亭灌区站，麻塘湖范围登录人不可见
        if (dataScopeService.isMthScoped()) {
            return Collections.emptyList();
        }
        return flowMonitorService.stationFlow(time);
    }

    /**
     * 日时段水情表（水位站点多选，按日期+时段生成时间槽位，匹配实测数据）
     *
     * @param date     选中日期，格式 yyyy-MM-dd
     * @param interval 时段间隔（小时），1/2/3/6/12，默认 1
     * @param stcds    站点编号，逗号分隔，必填
     */
    @GetMapping("/period-regime")
    public List<PeriodRegimeVO> periodRegime(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate date,
            @RequestParam(defaultValue = "1") int interval,
            @RequestParam String stcds) {
        for (String stcd : stcds.split(",")) {
            dataScopeService.assertStationVisible(stcd);
        }
        return flowMonitorService.periodRegime(date, interval,
                Arrays.asList(stcds.split(",")));
    }
}
