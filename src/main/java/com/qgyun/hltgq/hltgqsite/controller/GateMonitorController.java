package com.qgyun.hltgq.hltgqsite.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.qgyun.hltgq.hltgqsite.auth.RequirePerm;
import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.entity.GateMonitor;
import com.qgyun.hltgq.hltgqsite.mapper.GateMonitorMapper;
import com.qgyun.hltgq.hltgqsite.service.GateMonitorService;
import com.qgyun.hltgq.hltgqsite.vo.GateCumulativeFlowVO;
import com.qgyun.hltgq.hltgqsite.vo.GateDeviceVO;
import com.qgyun.hltgq.hltgqsite.vo.GateMonitoringVO;
import com.qgyun.hltgq.hltgqsite.vo.GateMonthCumulativeFlowVO;
import com.qgyun.hltgq.hltgqsite.vo.GateStationWaterLevelVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/gate-monitor")
public class GateMonitorController {

    private static final Logger log = LoggerFactory.getLogger(GateMonitorController.class);

    @Autowired
    private GateMonitorMapper gateMonitorMapper;

    @Autowired
    private GateMonitorService gateMonitorService;

    @Autowired
    private DataScopeService dataScopeService;

    /**
     * 有闸门数据的站点列表（返回 site + siteName）
     */
    @GetMapping("/sites")
    public List<GateMonitor> sites() {
        List<GateMonitor> sites = gateMonitorMapper.selectGateSites();
        if (!dataScopeService.isMthScoped()) {
            return sites;
        }
        // 数据范围收口：麻塘湖范围登录人只返回麻塘湖站点
        List<GateMonitor> scoped = new ArrayList<>();
        if (sites != null) {
            for (GateMonitor site : sites) {
                if (site != null && (dataScopeService.isMthSiteKey(site.getSite())
                        || dataScopeService.isMthSiteKey(site.getStcd()))) {
                    scoped.add(site);
                }
            }
        }
        return scoped;
    }

    /**
     * 指定站点下的闸孔列表
     */
    @GetMapping("/gates")
    public List<String> gates(@RequestParam String siteId) {
        dataScopeService.assertStationVisible(siteId);
        return gateMonitorMapper.selectGatesBySite(siteId);
    }

    /**
     * 指定站点下的闸孔设备列表（设备名称、ID、闸孔编号）
     */
    @GetMapping("/devices")
    public List<GateDeviceVO> devices(@RequestParam String siteId) {
        dataScopeService.assertStationVisible(siteId);
        return gateMonitorMapper.selectDevicesBySite(siteId);
    }

    /**
     * 闸门历史数据（按站点 + 可选多闸孔，小时级聚合）
     *
     * @param siteId    站点 UUID
     * @param gateNos   闸孔编号列表（逗号分隔），空=全部
     * @param startTime 开始时间 yyyy-MM-dd HH:mm:ss
     * @param endTime   结束时间 yyyy-MM-dd HH:mm:ss
     */
    @GetMapping("/export")
    public List<GateMonitor> export(@RequestParam String siteId,
                                    @RequestParam(defaultValue = "") List<String> gateNos,
                                    @RequestParam String startTime,
                                    @RequestParam String endTime) {
        dataScopeService.assertStationVisible(siteId);
        List<String> filtered = (gateNos.size() == 1 && gateNos.get(0).isEmpty())
                ? Collections.emptyList() : gateNos;
        return gateMonitorMapper.selectHourlyAggregated(siteId, filtered, startTime, endTime);
    }

    /**
     * 闸门监测-最新数据
     * <p>每个闸站返回一条记录，包含该站所有闸孔的最新开度、闸前/闸后水位、状态、流量 q 及站点经纬度。
     * 支持按站点、渠系、日期区间筛选（仅查询该时间范围内的最新数据）。
     *
     * @param site      站点 UUID（可选，不传=全部站点）
     * @param canalId   渠系 id（可选，站点表 ywvyds → 渠系管理表 t_auto_hltgq_knc3g_egvnhw.id；
     *                  传入时按渠系树过滤，返回该渠系及其所有子孙渠系下的站点）
     * @param startTime 起始时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param endTime   截止时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param zone      灌区范围（可选）：hlt=花凉亭灌区（含空渠系站点，排除麻塘湖站点）、
     *                  mth=麻塘湖灌区（只含麻塘湖子树与兜底站）；不传=不过滤
     * @return 各闸站最新监测数据列表（每条携带 canalId/canalName 渠系字段）
     */
    @GetMapping("/monitoring")
    public List<GateMonitoringVO> monitoring(
            @RequestParam(required = false) String site,
            @RequestParam(required = false) String canalId,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false) String zone) {
        return gateMonitorService.monitoring(site, canalId, startTime, endTime,
                dataScopeService.enforceZone(zone));
    }

    /**
     * 闸门历史数据
     * <p>按监测时间分页，根据 type 返回不同结构的数据。
     * <ul>
     *   <li>开度：每行包含 tm + 各闸孔开度（open1, open2...）；开度>0 的孔附带动作区间
     *       action{N}Start / action{N}End（End 为空 = 尚未关闸）与原始报文 action{N}Raw（开闸/关闸各一段）</li>
     *   <li>水位：每行包含 tm + 闸前水位（upZ）、闸后水位（downZ）</li>
     *   <li>流量：每行包含 tm + 瞬时流量（q，单位 m³/s）+ 累计流量（tf，单位 万m³，3 位小数截断），数据来自流量表 t_auto_hltgq_water_wt_nfo</li>
     * </ul>
     * <p>流量（type=flow）查询区间无数据时，响应额外携带 latestFlowTm（该站最近一条流量数据时间，
     * 该站从未有流量数据时为 null）：流量表由平台侧计算写入，停更期内按当天查询必然为空，
     * 页面据此提示“之后未再更新”，避免误判为系统故障。该值为站点全量最新时间、与查询区间无关，
     * 展示提示前须与 endTime 比较（早于有数据时段时并非停更）。
     *
     * @param siteId    站点 UUID（可选，不传=全部站点）
     * @param type      数据类型："opening"（开度）、"waterLevel"（水位）或 "flow"（流量）
     * @param startTime 起始时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param endTime   截止时间（含），格式 yyyy-MM-dd HH:mm:ss，可选
     * @param page      页码，默认 1
     * @param size      每页条数，默认 10
     */
    @GetMapping("/history")
    public Page<Map<String, Object>> history(
            @RequestParam(required = false) String siteId,
            @RequestParam String type,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "10") long size) {
        dataScopeService.assertStationVisible(siteId);
        return gateMonitorService.history(siteId, type, startTime, endTime, page, size);
    }

    /**
     * 闸站报文：按站点 + 监测时间查询该时刻入库的原始报文（供设备厂家核对数据口径）
     * <p>查询窗口：监测时间前 1 分钟 ~ 后 2 分钟（报文入库 tm 相对监测时间有固定偏差：
     * RabbitMQ 站闸门 tm = 报文 sendtm，MQTT 站闸门 tm = 报文 tm）。
     *
     * @param siteId 站点 UUID（必填，与历史统计接口同一取值）
     * @param tm     监测时间（历史统计行的监测日期），格式 yyyy-MM-dd HH:mm:ss
     * @return 报文列表（type=frame 原始十六进制帧 / json 解析报文，含 tag/tm/sendtm/afn/msgText）
     */
    @GetMapping("/messages")
    public List<Map<String, Object>> messages(
            @RequestParam String siteId,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime tm) {
        dataScopeService.assertStationVisible(siteId);
        return gateMonitorService.messages(siteId, tm);
    }

    /**
     * 闸站图表-固定七站闸前/闸后水位（按日期时间点查询）
     * <p>返回固定顺序七站（渠首进水闸、双庙湖节制闸、南山寺节制闸、毕岭节制闸、
     * 汪元节制闸、北干渠进水闸、南干渠进水闸），每站取距选中时间点最近（±30 分钟内）
     * 的闸门入库数据的水位；半小时内无入库数据则该站水位为 null（该时间点无报文）。
     *
     * @param time 选中时间点，格式 yyyy-MM-dd HH:mm（半小时粒度，如 2026-08-16 17:30）
     */
    @GetMapping("/station-water-level")
    public List<GateStationWaterLevelVO> stationWaterLevel(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm") LocalDateTime time) {
        // 固定七站均为花凉亭灌区站，麻塘湖范围登录人不可见
        if (dataScopeService.isMthScoped()) {
            return Collections.emptyList();
        }
        return gateMonitorService.stationWaterLevel(time);
    }

    /**
     * 闸站累计流量（月累计 + 年累计）
     * <p>月累计 = 当月 1日 0点起至最新数据时间 = ttf(最新) − ttf(monthStart 前最近行)；
     * 年累计 = 当年 1月1日 0点起至最新数据时间（流量表 ytf）。
     * 两个值单位均为万m³（3 位小数截断，= 库中 m³ 原值 ÷ 10000 不四舍五入）。
     *
     * @param siteId     站点 UUID（必填），如渠首进水闸 CAYQ739MiBWMg9gQvyi
     * @param monthStart 月累计起点（可选，默认当月 1日 0点），格式 yyyy-MM-dd HH:mm:ss
     */
    @GetMapping("/cumulative-flow")
    public GateCumulativeFlowVO cumulativeFlow(
            @RequestParam String siteId,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime monthStart) {
        dataScopeService.assertStationVisible(siteId);
        return gateMonitorService.cumulativeFlow(siteId, monthStart);
    }

    /**
     * 闸站月度累计取水量趋势（近 months 个月，含当月，供月度趋势图表）
     * <p>月累计口径同 cumulativeFlow：当月 1日 0点 ≤ tm < 下月 1日 0点
     * = ttf(月内最新) − ttf(月初前最近)，当月累计截至最新数据时间；单位万m³（3 位小数截断）。
     *
     * @param siteId 站点 UUID（必填），如渠首进水闸 CAYQ739MiBWMg9gQvyi
     * @param months 月数（默认 12，上限 24），当前月为最后一个月
     * @return 每月一个数据点（时间升序，最早在前），月内无 ttf 数据时累计为 null
     */
    @GetMapping("/monthly-cumulative-flow")
    public List<GateMonthCumulativeFlowVO> monthlyCumulativeFlow(
            @RequestParam String siteId,
            @RequestParam(defaultValue = "12") int months) {
        dataScopeService.assertStationVisible(siteId);
        return gateMonitorService.monthlyCumulativeFlow(siteId, months);
    }

    /**
     * 闸站召测：对四站（北干渠进水闸、南干渠进水闸、毕岭节制闸、汪元节制闸）下发召测指令
     * <p>异步触发模式：本接口立即返回，召测转发在后台线程执行（服务端 /api/recall 同步挂起
     * 等待 RTU 应答入库，窗口 5 分钟 + 1 分钟余量）；前端随后轮询 /recall-status 直至收敛
     * （判定时间在服务端：CONFIRMED = 数据已入库 / IDLE = 超时）。
     *
     * @param stcds 待召测站码列表（JSON 数组，null/空 = 四站全部；重试仅传上次失败的站）
     * @return success=true + msg（指令已下发）
     */
    @RequirePerm("gate:control")
    @PostMapping("/recall")
    public Map<String, Object> recall(@RequestBody(required = false) List<String> stcds) {
        dataScopeService.assertNotMthScoped("无权操作花凉亭闸站召测");
        log.info("收到闸站召测请求：stcds={}", stcds);
        return gateMonitorService.recallStations(stcds);
    }

    /**
     * 闸站召测状态：聚合查询四站状态（页面加载/刷新后恢复按钮状态用）
     * <p>转发至召测服务 /api/recall/status，聚合规则：任一 RECALLING → 召测中；
     * 全部 CONFIRMED → 数据确认；否则空闲（IDLE）。
     *
     * @return status（聚合态：RECALLING/CONFIRMED/IDLE）+ stations（每站 stcd/siteName/status/msg）
     */
    @GetMapping("/recall-status")
    public Map<String, Object> recallStatus() {
        dataScopeService.assertNotMthScoped("无权操作花凉亭闸站召测");
        log.info("收到闸站召测状态查询（刷新恢复）");
        return gateMonitorService.recallStatus();
    }

    /**
     * 闸站召测确认复位：对四站全调 /api/recall/confirm（幂等），清除服务端确认状态
     * <p>用户点击绿色"数据确认"后调用（先调本接口，再刷新图表数据，按钮复位为召测样式）。
     *
     * @return success + results（每站 stcd/siteName/code/msg）
     */
    @RequirePerm("gate:control")
    @PostMapping("/recall-confirm")
    public Map<String, Object> recallConfirm() {
        dataScopeService.assertNotMthScoped("无权操作花凉亭闸站召测");
        log.info("收到闸站召测确认复位");
        return gateMonitorService.recallConfirm();
    }
}
