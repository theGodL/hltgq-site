package com.qgyun.hltgq.hltgqsite.external.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.external.mapper.ExternalMapper;
import com.qgyun.hltgq.hltgqsite.external.vo.ExternalVO;
import com.qgyun.hltgq.hltgqsite.service.FlowMonitorService;
import com.qgyun.hltgq.hltgqsite.service.GateMonitorService;
import com.qgyun.hltgq.hltgqsite.service.IrrigationWaterLevelService;
import com.qgyun.hltgq.hltgqsite.service.SoilMoistureService;
import com.qgyun.hltgq.hltgqsite.service.StPptnRService;
import com.qgyun.hltgq.hltgqsite.service.StationSortService;
import com.qgyun.hltgq.hltgqsite.service.WaterQualityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.PreDestroy;
import com.qgyun.hltgq.hltgqsite.model.util.CheckUtils;
import com.qgyun.hltgq.hltgqsite.model.util.ValueConvertUtils;

/**
 * 三维系统对接（/external）聚合逻辑。
 * <p>契约见 src/main/resources/三维系统对接接口.md。全部为实时查询（无异步任务、无跨请求缓存），
 * 单次聚合 SQL + 内存整理，数据量小无需缓存（仅 station-monitor 的全部点位模式会并发装载各类型实时值）。
 * <p>监测值清洗：-999（设备不存在）、-9991（设备异常）视为无数据 → null（契约：null=无数据）。
 */
@Service
public class ExternalService {

    private static final Logger log = LoggerFactory.getLogger(ExternalService.class);

    /** 数据时间格式 */
    private static final DateTimeFormatter TM_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 无效监测值：-999 设备不存在、-9991 设备异常 */
    private static final double INVALID_LEVEL = -999.0;
    private static final double INVALID_LEVEL_1 = -9991.0;

    /** 逐日趋势区间上限（天） */
    private static final long MAX_TREND_DAYS = 366;

    /** 默认趋势天数（不传区间时取近 30 天） */
    private static final long DEFAULT_TREND_DAYS = 30;

    /** 监测站点列表全量上限（档案口径站点数量级为百以内，一次性返回不分页） */
    private static final int MAX_MONITOR_SITES = 1000;

    /** 监测行站点键字段（档案主键 id/siteId、站点编号 stcd/site；各监测表口径不一，取到即用） */
    private static final String[] STATION_KEYS = {"id", "siteId", "stcd", "site"};

    /**
     * 全部点位模式（type 不传）需要装载实时值的监测类型编码。
     * <p>顺序即平铺取值优先级：#1# 水位（z）→ #2# 雨量（drp/p）→ #3# 流量（q/tf）→
     * #4# 闸门（upZ/downZ）→ #7# 墒情 → #8# 水质；#5# 视频无实时值、#6# 模型无实时接口，不在其内。
     */
    private static final String[] ALL_MONITOR_TYPE_CODES = {"#1#", "#2#", "#3#", "#4#", "#7#", "#8#"};

    /**
     * 全部点位模式线程池大小：单请求 6 个任务取 2 倍，避免第二个并发请求整体排队
     * （池容量 = 任务数时，后到的请求全部等待，健康库也会被总超时预算判成超时）。
     * 数据库连接池默认上限 10，多出的任务等连接的时间由单次查询耗时决定（百毫秒级），远小于总预算。
     */
    private static final int ALL_MONITOR_POOL_SIZE = ALL_MONITOR_TYPE_CODES.length * 2;

    /** 全部点位模式等待队列上限：满后拒绝并把该类降级为空（不阻塞请求、不堆积内存） */
    private static final int ALL_MONITOR_QUEUE_SIZE = ALL_MONITOR_POOL_SIZE * 4;

    /**
     * 全部点位模式实时值装载的**总**超时预算（秒）：6 类并发装载共用同一个 deadline，不按类型累加
     * （逐类型各给 30s 会累加成分钟级，把整个请求拖死）。正常单类批量查询 &lt;300ms，5s 足够宽松；
     * 超出预算的类型直接降级为空并记 WARN，不影响其它类型与整单返回。
     */
    private static final long ALL_MONITOR_TOTAL_TIMEOUT_SECONDS = 5L;

    @Autowired
    private ExternalMapper mapper;

    @Autowired
    private DataScopeService dataScopeService;

    @Autowired
    private StationSortService stationSortService;

    @Autowired
    private IrrigationWaterLevelService irrigationWaterLevelService;

    @Autowired
    private StPptnRService stPptnRService;

    @Autowired
    private FlowMonitorService flowMonitorService;

    @Autowired
    private GateMonitorService gateMonitorService;

    @Autowired
    private SoilMoistureService soilMoistureService;

    @Autowired
    private WaterQualityService waterQualityService;

    /** VO → Map 转换用（复用 Web 层 ObjectMapper，字段名/时间格式与业务接口 HTTP 输出一致） */
    @Autowired
    private ObjectMapper objectMapper;

    /**
     * 全部点位模式实时值并发装载池：核心线程 = 类型数 × 2（daemon，随容器关闭），
     * 有界队列 + 默认 AbortPolicy：池满 / 停机后 submit 抛 RejectedExecutionException，
     * 由 {@link #loadAllMonitorData()} 捕获并把该类型降级为空，不冒泡成 500。
     */
    private final ExecutorService allMonitorPool = new ThreadPoolExecutor(
            ALL_MONITOR_POOL_SIZE, ALL_MONITOR_POOL_SIZE, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(ALL_MONITOR_QUEUE_SIZE),
            namedFactory("external-station-monitor"));

    /** 渠首进水闸站点 ID = 档案表 id（不传 stcd 时的默认站，与页面闸门监测口径一致） */
    @Value("${external.intake-gate-site:CAYQ739MiBWMg9gQvyi}")
    private String intakeGateSite;

    /** 管理单位（固定：花凉亭灌区，配置可调） */
    @Value("${external.intake-gate-unit:花凉亭灌区}")
    private String intakeGateUnit;

    /** 闸门类型数量：固定 4 类（节制闸/分水口/退水闸/渡槽），数量为三方收集台账实数（2026-09-18 定稿） */
    public ExternalVO.GateTypeCount gateTypeCount() {
        ExternalVO.GateTypeCount vo = new ExternalVO.GateTypeCount();
        List<ExternalVO.GateTypeItem> items = new ArrayList<>(4);
        items.add(item("节制闸", 27));
        items.add(item("分水口", 36));
        items.add(item("退水闸", 10));
        items.add(item("渡槽", 6));
        vo.setItems(items);
        return vo;
    }

    private ExternalVO.GateTypeItem item(String type, int count) {
        ExternalVO.GateTypeItem item = new ExternalVO.GateTypeItem();
        item.setType(type);
        item.setCount(count);
        return item;
    }

    /**
     * 闸站实时数据：stcd 缺省/空时返回渠首进水闸（默认站 intakeGateSite，兼容原无参调用）；
     * 传 stcd 时按站点键查档案（stcd=iofhpi 或兼容 site UUID=id）取 site/站名，
     * 水位取 gate 表、流量取 wt_nfo 表（均按 site 关联），时间取两者较新；管理单位固定。
     * stcd 对应站点不存在抛 IllegalArgumentException → 全局 400。
     */
    public ExternalVO.IntakeGate intakeGate(String stcd) {
        String key = (stcd == null || stcd.trim().isEmpty()) ? intakeGateSite : stcd.trim();
        Map<String, Object> station = mapper.selectStationByKey(key);
        if (station == null) {
            throw new IllegalArgumentException("站点不存在: " + key);
        }
        String siteId = ValueConvertUtils.str(station.get("id"));

        ExternalVO.IntakeGate vo = new ExternalVO.IntakeGate();
        vo.setSite(siteId);
        vo.setStcd(ValueConvertUtils.str(station.get("iofhpi")));
        vo.setStnm(ValueConvertUtils.str(station.get("zzkaec")));
        vo.setManagementUnit(intakeGateUnit);

        Map<String, Object> gate = mapper.selectLatestGateLevel(siteId);
        LocalDateTime gateTm = null;
        if (gate != null) {
            gateTm = timeOf(gate.get("tm"));
            vo.setUpZ(cleanLevel(gate.get("up_z")));
            vo.setDownZ(cleanLevel(gate.get("down_z")));
        }

        Map<String, Object> flow = mapper.selectLatestFlow(siteId);
        LocalDateTime flowTm = null;
        if (flow != null) {
            flowTm = timeOf(flow.get("tm"));
            vo.setQ(truncate3(flow.get("q")));
        }

        LocalDateTime latest = laterOf(gateTm, flowTm);
        vo.setTm(latest == null ? null : TM_FORMAT.format(latest));
        return vo;
    }

    /** 巡检汇总：三项计数 + 维养预算/成本暂恒 0（数据源待确认） */
    public ExternalVO.PatrolSummary patrolSummary() {
        Map<String, Object> row = mapper.selectPatrolSummary();
        ExternalVO.PatrolSummary vo = new ExternalVO.PatrolSummary();
        vo.setPatrolCount(longOf(row.get("patrol_count")));
        vo.setScheduleCount(longOf(row.get("schedule_count")));
        vo.setFinishedCount(longOf(row.get("finished_count")));
        vo.setMaintenanceBudget(0);
        vo.setMaintenanceCost(0);
        return vo;
    }

    /** 巡检/突发事件逐日趋势：区间默认近 30 天，上限 366 天，逐日补 0 */
    public ExternalVO.DailyTrend dailyTrend(LocalDate startDate, LocalDate endDate) {
        LocalDate end = endDate == null ? LocalDate.now() : endDate;
        LocalDate start = startDate == null ? end.minusDays(DEFAULT_TREND_DAYS - 1) : startDate;
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("startDate 晚于 endDate: " + start + " > " + end);
        }
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days > MAX_TREND_DAYS) {
            throw new IllegalArgumentException("区间超过 " + MAX_TREND_DAYS + " 天上限: " + days);
        }

        LocalDateTime startTime = start.atStartOfDay();
        LocalDateTime endTime = end.atTime(LocalTime.MAX);
        Map<String, Long> patrolMap = toDayCountMap(mapper.selectDailyPatrol(startTime, endTime));
        Map<String, Long> emergencyMap = toDayCountMap(mapper.selectDailyEmergency(startTime, endTime));

        ExternalVO.DailyTrend vo = new ExternalVO.DailyTrend();
        List<String> dates = new ArrayList<>();
        List<Long> patrol = new ArrayList<>();
        List<Long> emergency = new ArrayList<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            String key = d.toString();
            dates.add(key);
            patrol.add(patrolMap.getOrDefault(key, 0L));
            emergency.add(emergencyMap.getOrDefault(key, 0L));
        }
        vo.setDates(dates);
        vo.setPatrol(patrol);
        vo.setEmergency(emergency);
        return vo;
    }

    /**
     * 问题处理统计（问题表）+ 应急响应统计（告警表 type=#3# 智能分析）：
     * 已处理=已关闭、未整改=处理中+已转工单；突发事件=AI 告警总数、
     * 已解除响应=AI 告警已关闭数、未解除响应=AI 告警未关闭数。
     */
    public ExternalVO.IssueStats issueStats() {
        long handled = 0;
        long unrectified = 0;
        for (Map<String, Object> row : mapper.selectIssueStatus()) {
            String status = (String) row.get("name");
            long cnt = longOf(row.get("value"));
            if ("#4#".equals(status)) {
                handled += cnt;
            } else if ("#2#".equals(status) || "#3#".equals(status)) {
                unrectified += cnt;
            }
        }
        Map<String, Object> em = mapper.selectEmergencyStats();
        long emergencyTotal = longOf(em.get("total"));
        long resolved = longOf(em.get("closed"));
        ExternalVO.IssueStats vo = new ExternalVO.IssueStats();
        vo.setHandled(handled);
        vo.setUnrectified(unrectified);
        vo.setEmergencyTotal(emergencyTotal);
        vo.setResolved(resolved);
        vo.setUnresolved(emergencyTotal - resolved);
        return vo;
    }

    /** 视频按管理所聚合：总数/在线/离线 */
    public List<ExternalVO.VideoItem> videoSummary() {
        List<ExternalVO.VideoItem> list = new ArrayList<>();
        for (Map<String, Object> row : mapper.selectVideoSummary()) {
            ExternalVO.VideoItem item = new ExternalVO.VideoItem();
            String org = (String) row.get("org");
            item.setOrg(org == null || org.trim().isEmpty() ? "未知" : org);
            long total = longOf(row.get("total"));
            long online = longOf(row.get("online"));
            item.setTotal(total);
            item.setOnline(online);
            item.setOffline(total - online);
            list.add(item);
        }
        return list;
    }

    /**
     * 视频通道清单（设备级，全量）：一台视频设备一行，含通道号/名称/设备状态/管理所/
     * 安装位置/所属站点档案（主键/站名/编号/站点状态/站点经纬度/管理单位）/设备经纬度。
     * <p>siteName 非空时按站点名称模糊过滤（null/空白 = 全量，向后兼容）。
     * 口径与视频聚合接口一致：设备表 type 含 #5#；org = 安装位置首段（空归「未知」）；
     * isOnline = status #1#（status 原值同步返回）；站点状态取档案 zebpsu 原值（#1# 在线 / #2# 离线）；
     * 站点经纬度取所属站点档案 bviiio_x/y（未配置为 null）；
     * 设备经纬度取设备表 hkkwwa_x/y（预留坐标列、当前未登记为 null）。
     *
     * @param siteName 站点名称模糊词，null/空白表示不筛选
     */
    public List<ExternalVO.VideoDeviceItem> videoDevices(String siteName) {
        List<ExternalVO.VideoDeviceItem> list = new ArrayList<>();
        for (Map<String, Object> row : mapper.selectVideoDevices(CheckUtils.trim(siteName))) {
            ExternalVO.VideoDeviceItem item = new ExternalVO.VideoDeviceItem();
            item.setCode(ValueConvertUtils.str(row.get("code")));
            item.setName(ValueConvertUtils.str(row.get("name")));
            item.setIsOnline("#1#".equals(ValueConvertUtils.str(row.get("status"))));
            item.setStatus(ValueConvertUtils.str(row.get("status")));
            item.setLon(numberOrNull(row.get("lon")));
            item.setLat(numberOrNull(row.get("lat")));
            item.setDeviceLon(numberOrNull(row.get("device_lon")));
            item.setDeviceLat(numberOrNull(row.get("device_lat")));
            String org = ValueConvertUtils.str(row.get("org"));
            item.setOrg(org == null || org.trim().isEmpty() ? "未知" : org);
            item.setLocation(ValueConvertUtils.str(row.get("wlcvig")));
            item.setSiteId(ValueConvertUtils.str(row.get("site_id")));
            item.setSiteName(ValueConvertUtils.str(row.get("site_name")));
            item.setStcd(ValueConvertUtils.str(row.get("stcd")));
            item.setSiteStatus(ValueConvertUtils.str(row.get("site_status")));
            item.setManagementUnit(ValueConvertUtils.str(row.get("unit_name")));
            list.add(item);
        }
        return list;
    }

    /**
     * 监测站点列表（按监测类型合并）：type 与站点档案监测类型编码同口径
     * （1 水位 / 2 雨量 / 3 流量 / 4 闸门 / 5 视频 / 7 墒情 / 8 水质，另兼容 #N# 编码与语义串便于联调）。
     * <p>站点集合取站点档案（含当前无数据的站点，与原 qx-api 列表一致）；水位类型（type=1）只取通用水位站，
     * 排除闸站（epjutj 含 #4#）——闸站水位是闸前 / 闸后实测值，统一由 type=4 闸门列表提供，
     * 同一个站不在两个页面重复展示。name 非空时按站名模糊过滤
     * （先筛档案再查实时值，未命中站点时不触发实时值查询）；实时值按类型批量查一次（无逐站 N+1）；
     * 站点顺序按「站点排序」配置输出（已配置站点以配置序号为准，不按在线状态调整）；未配置排序的站点
     * 水位类型（type=1）有实时水位值（z 非空）优先，其余保持档案默认顺序；再按在线优先
     * （在线/未设置在前、离线站在后），组内保持默认顺序。
     * <p>isOnline 与 hasData 每行必有：有实时值站点按实时值字段输出；无实时值站点按档案状态兜底
     * （zebpsu 1=在线 / 2=离线 / 未设置按在线），保证人工设为离线的站点不会因字段缺失被误当作在线。
     * <p>coreIndicator（核心指标）每行必有，只有水位站与雨量站有：水位类型（#1#）取档案「核心指标-水位」列 ccnhtm，
     * 雨量类型（#2#）取档案「核心指标-雨量」列 ijzsby（两列分列存储，互不混用；列名以平台字段元数据为准）；
     * 统一输出两位小数文本，没有该指标时返回 null（由前端决定不展示）；其余类型无核心指标固定为 null。
     * 闸门站（epjutj 含 #4#）恒为 null——闸门水位是闸前 / 闸后实测值（见 type=4 的 upZ / downZ），
     * 不属于通用水位指标，不要拿实测值顶替。
     * 行上同时保留 ccnhtm / ijzsby 两个原始列名（档案原值），供核对。
     * <p>视频类型（#5#）为站点档案清单、无实时监测值：不查各业务实时接口，行上 isOnline 按档案状态兜底；
     * 关联对象按原 qx-api 补齐 ahieto.zzkaec 与 ywvyds.gfaegg（仅视频类型输出，其余类型结构不变）。
     * <p>视频类型额外排序（仅 #5# 生效，其余类型排序不变）：在线优先 → 有站点编号 → 有经纬度
     * → 花凉亭水库站点（上游）在前 → 站点编号升序；缺编号/缺经纬度的站点整体靠后。
     * <p>非法 type 抛 IllegalArgumentException → 全局 400；type 不传/空白 = 全部点位模式
     * （大屏「全部」页签）：站点集合为档案 epjutj 非空的全量（含仅 #6# 模型 / 编码为空的档案行，
     * 不含管理所等 epjutj 为空的记录），并逐站装载该站各监测类型的实时值——与分别调
     * type=1/2/3/4/7/8 拿到的实时值完全一致，只是合成到一行：行上平铺各类型实时值
     * （同名键按 #1#→#2#→#3#→#4#→#7#→#8# 顺序先到先得，tm 取各类型最新），
     * data 为该站实时值并集（无任何实时值时为 null），dataByType 为按类型的实时值对象
     * （键为去 # 的类型码 1/2/3/4/7/8，只含该站有数据的类型，每项与单独 type 查询的 data 完全一致）；
     * isOnline 任一类型实时值在线即 true（同一站多类型共用一套采集时以任一类上报为准），
     * 全无实时值时按档案状态兜底；hasData = 任一类型有实时值；
     * 全部模式不使用站点排序配置，保持档案默认顺序（ORDER BY iofhpi）+ 在线优先。
     * <p>totalCount / onlineCount 为设备台数 / 在线台数（统计对象是设备台账、一台算一台，不是 data 行数）：
     * 不传 name 时统计全量台账（设备类型以设备表 type 为准，站点未登记该类型但确实挂了的设备也计入），
     * 传 name 时只统计命中站点下的设备；同一站可能挂多台设备、也可能一台都没有，
     * 故 totalCount 与 data.size() 不相等属预期；空结果或站点下无设备时为 0/0。
     *
     * @param type 监测类型：1/2/3/4/5/7/8（另兼容 #N# 编码与语义串）；null/空白 = 全部点位（含实时值）
     * @param name 站点名称模糊词，null/空白表示不筛选
     */
    public ExternalVO.StationMonitor stationMonitor(String type, String name) {
        String trimmedType = type == null ? "" : type.trim();
        String typeCode = trimmedType.isEmpty() ? null : monitorTypeCode(trimmedType);
        String keyword = CheckUtils.trim(name);
        List<Map<String, Object>> archives = mapper.selectArchiveByType(typeCode, keyword);
        // 数据范围收口：麻塘湖部门/角色登录人只返回麻塘湖灌区站点档案（渠系子树 + 兜底站）
        if (dataScopeService.isMthScoped()) {
            archives = dataScopeService.filterArchiveRows(archives);
        }
        ExternalVO.StationMonitor vo = new ExternalVO.StationMonitor();
        if (archives.isEmpty()) {
            // 站名筛选无命中（或该类型下无档案站点）：不查实时值，直接返回空列表（设备计数也收敛为 0）
            vo.setData(new ArrayList<>());
            applyCounts(vo, typeCode, keyword);
            return vo;
        }
        // 实时值按类型批量装载：单类型只查该类；全部点位模式（type 不传）并发查 6 类后逐站合并
        boolean allType = typeCode == null;
        Map<String, Map<String, Map<String, Object>>> allIndex = allType ? loadAllMonitorData() : null;
        Map<String, Map<String, Object>> dataIndex = allType ? null : loadMonitorData(typeCode);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> archive : archives) {
            Map<String, Object> row = toArchiveRow(archive);
            // 核心指标：按当前监测类型取档案对应实时列；无该指标（含 *1 列的 '0.00'）输出 null，与档案字段一起随行返回
            row.put("coreIndicator", allType ? coreIndicatorOfAll(archive) : coreIndicatorOf(archive, typeCode));
            if ("#5#".equals(typeCode)) {
                // 视频站点对齐原 qx-api：关联对象附带简称列（ahieto.zzkaec / ywvyds.gfaegg，与 dataTitle 同值）
                putRefExtra(row, "ahieto", "zzkaec", archive.get("ahieto_title"));
                putRefExtra(row, "ywvyds", "gfaegg", archive.get("ywvyds_title"));
            }
            // 实时值平铺（null 不覆盖档案列）+ data 子对象（原业务接口字段结构）+ hasData 标记
            if (allType) {
                attachAllMonitorData(row, allIndex);
            } else {
                attachMonitorData(row, matchMonitorData(dataIndex, row));
            }
            rows.add(row);
        }
        if ("#5#".equals(typeCode)) {
            // 视频站点专用排序：直接返回，不进入下方各监测类型的「站点排序配置 + 在线优先」分支，
            // 保证既有类型顺序完全不受影响（视频无实时值、无排序配置）
            sortVideoSites(rows);
            vo.setData(rows);
            applyCounts(vo, typeCode, keyword);
            return vo;
        }
        String sortType = monitorSortType(typeCode);
        List<Map<String, Object>> ordered = sortType == null ? rows
                : stationSortService.applyOrder(sortType, rows, item -> (String) item.get("id"));
        // 已配置排序的站点以配置为准，不参与下面的调整；其余站点分两级稳定排序：
        // 水位（#1#）有实时值（z 非空）优先，其次在线（含未设置）优先，组内保持默认顺序
        Set<String> configuredIds = sortType == null ? new HashSet<>()
                : new HashSet<>(stationSortService.configuredSiteIds(sortType));
        List<Map<String, Object>> result = new ArrayList<>(ordered.size());
        List<Map<String, Object>> unconfigured = new ArrayList<>();
        for (Map<String, Object> row : ordered) {
            if (configuredIds.contains(row.get("id"))) {
                result.add(row);
            } else {
                unconfigured.add(row);
            }
        }
        // 「有水位值优先」仅对水位类型生效：其他类型行上无 z 字段，该级恒为 0，排序结果与原来一致
        boolean levelType = "#1#".equals(typeCode);
        unconfigured.sort(Comparator
                .comparingInt((Map<String, Object> r) -> levelType && r.get("z") == null ? 1 : 0)
                .thenComparingInt(r -> Boolean.FALSE.equals(r.get("isOnline")) ? 1 : 0));
        result.addAll(unconfigured);
        vo.setData(result);
        // 计数与全部模式的 typeCounts 统一在 applyCounts 内按设备台账统计（左侧图例「总设备数 / 在线设备数」）
        applyCounts(vo, typeCode, keyword);
        return vo;
    }

    /**
     * 信封计数（所有返回分支统一在此汇总）：totalCount / onlineCount = 设备台数 / 在线台数，
     * typeCode 为 null（全部模式）时同时填入 typeCounts（键 1..8）。
     * <p>无 name 筛选时统计全量设备台账（设备类型以设备表 type 为准，不受站点档案监测类型限制）；
     * name 非空时只统计命中站点下的设备。站点集合为空、或站点下一台设备都没有时为 0/0。
     */
    private void applyCounts(ExternalVO.StationMonitor vo, String typeCode, String name) {
        List<String> mthSiteIds = dataScopeService.isMthScoped() ? dataScopeService.mthSiteIds() : null;
        DeviceCounts counts = deviceCounts(vo.getData(), name, mthSiteIds);
        if (typeCode == null) {
            vo.setTotalCount(counts.total);
            vo.setOnlineCount(counts.online);
            vo.setTypeCounts(counts.byType);
            return;
        }
        ExternalVO.TypeCount single = counts.byType.get(codeOf(typeCode));
        vo.setTotalCount(single == null ? 0 : single.getTotalCount());
        vo.setOnlineCount(single == null ? 0 : single.getOnlineCount());
    }

    /**
     * 设备统计：按设备台账（t_auto_hltgq_water_device）汇总，一台设备算一台。
     * <p>统计对象是设备而非站点行：同一站可能挂多台设备（闸站多闸孔、视频站多摄像头），
     * 也可能一台设备都没有，因此设备数与本接口 data 行数（站点数）天然不相等。
     * <p>设备类型取设备表 type：台账里有 10 台设备挂在未登记该类型的站点下（如闸站内挂的
     * 流量计），它们只在自己的类型键里计，不在该站点的 epjutj 里——所以不能按站点类型反推设备数。
     * <p>在线 = 设备 status 优先（#1# 在线），为空回退所属站点 zebpsu，
     * 与 /dashboard/overview、/network-device/summary 的设备在线口径同源。
     * <p>未登记类型的设备只计入合计（total/online），不进入 1..8 任何键，
     * 故 typeCounts 各项之和可能小于 totalCount。
     */
    private DeviceCounts deviceCounts(List<Map<String, Object>> rows, String name, List<String> scopeSiteIds) {
        DeviceCounts counts = new DeviceCounts();
        for (int i = 1; i <= 8; i++) {
            counts.byType.put(String.valueOf(i), new ExternalVO.TypeCount());
        }
        // 无 name 筛选 = 全量台账（siteIds 传 null）；有 name 筛选 = 命中站点子集；
        // 数据范围限定（scopeSiteIds 非 null）= 只统计该范围站点下的设备
        List<String> siteIds = null;
        if (name != null && !name.isEmpty()) {
            siteIds = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String id = ValueConvertUtils.str(row.get("id"));
                if (id != null && !id.trim().isEmpty()) {
                    siteIds.add(id.trim());
                }
            }
            if (siteIds.isEmpty()) {
                return counts;
            }
        } else if (scopeSiteIds != null) {
            siteIds = scopeSiteIds;
            if (siteIds.isEmpty()) {
                return counts;
            }
        }
        for (Map<String, Object> item : mapper.selectDeviceCountByType(siteIds)) {
            long total = longOf(item.get("total"));
            long online = longOf(item.get("online"));
            counts.total += total;
            counts.online += online;
            ExternalVO.TypeCount typeCount = counts.byType.get(deviceTypeCode(item.get("type")));
            if (typeCount != null) {
                typeCount.setTotalCount(typeCount.getTotalCount() + total);
                typeCount.setOnlineCount(typeCount.getOnlineCount() + online);
            }
        }
        return counts;
    }

    /** 设备表 type 原值 → 类型码（#3# → 3；多值取首个 1..8；空/未知返回 null，由调用方只计入合计） */
    private String deviceTypeCode(Object type) {
        for (String code : codeArray(type)) {
            if (code.length() == 1 && code.charAt(0) >= '1' && code.charAt(0) <= '8') {
                return code;
            }
        }
        return null;
    }

    /** 设备统计中间结果：按类型分组 + 全部设备合计（含未登记类型的设备） */
    private static class DeviceCounts {
        private final Map<String, ExternalVO.TypeCount> byType = new LinkedHashMap<>();
        private long total;
        private long online;
    }

    /** 线程工厂：命名 + daemon（大屏轮询线程不应阻止容器关闭） */
    private static ThreadFactory namedFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + seq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    @PreDestroy
    public void shutdown() {
        allMonitorPool.shutdown();
        try {
            if (!allMonitorPool.awaitTermination(5, TimeUnit.SECONDS)) {
                allMonitorPool.shutdownNow();
            }
        } catch (InterruptedException e) {
            allMonitorPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 全部点位模式：6 类实时值并发装载（每类仍是一次批量查询，无逐站 N+1），
     * 避免 6 次查询串行累加（实测串行约 2s，并发约 0.5s）。
     * <p>全部类型共用**一个总 deadline**（{@link #ALL_MONITOR_TOTAL_TIMEOUT_SECONDS} 秒）：
     * 逐类型串行 get(30s) 会累加成分钟级请求，故按剩余时间等待，预算耗尽即降级剩余类型。
     * <p>降级边界：单类查询异常、等待超时、线程池拒绝（并发请求过多 / 容器停机）都只把该类
     * 降级为空索引（记 WARN），档案清单与其他类型实时值照常返回，不因一个监测接口异常导致列表 500。
     * <p>取消用 cancel(false) 而非 cancel(true)：JDBC 阻塞读一般不响应中断，中断标志反而会
     * 污染池线程上的后续任务；真正的查询超时交由数据库驱动侧处理。
     *
     * @return 监测类型编码（#N#）→ 该类实时值索引（站点键 → 实时值 Map）
     */
    private Map<String, Map<String, Map<String, Object>>> loadAllMonitorData() {
        Map<String, Future<Map<String, Map<String, Object>>>> futures = new LinkedHashMap<>();
        for (String code : ALL_MONITOR_TYPE_CODES) {
            if (allMonitorPool.isShutdown()) {
                // 容器停机窗口（@PreDestroy 之后仍有请求进来）：不再提交，直接降级
                futures.put(code, null);
                continue;
            }
            try {
                futures.put(code, allMonitorPool.submit(() -> loadMonitorData(code)));
            } catch (RejectedExecutionException e) {
                // 队列已满（同一时刻全部模式请求过多）：该类降级为空，不冒泡成 500
                futures.put(code, null);
                log.warn("全部点位模式提交 {} 实时值任务被拒绝（线程池繁忙），该类型降级为空", code);
            }
        }
        Map<String, Map<String, Map<String, Object>>> byType = new LinkedHashMap<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ALL_MONITOR_TOTAL_TIMEOUT_SECONDS);
        boolean interrupted = false;
        for (Map.Entry<String, Future<Map<String, Map<String, Object>>>> entry : futures.entrySet()) {
            String code = entry.getKey();
            Future<Map<String, Map<String, Object>>> future = entry.getValue();
            if (future == null) {
                byType.put(code, new HashMap<>());
                continue;
            }
            if (interrupted) {
                // 线程已被中断：后续 get 会立即抛 InterruptedException，直接降级剩余类型（不重复记日志）
                future.cancel(false);
                byType.put(code, new HashMap<>());
                continue;
            }
            long remain = deadline - System.nanoTime();
            if (remain <= 0) {
                future.cancel(false);
                byType.put(code, new HashMap<>());
                log.warn("全部点位模式装载 {} 实时值超出总预算 {}s，该类型降级为空",
                        code, ALL_MONITOR_TOTAL_TIMEOUT_SECONDS);
                continue;
            }
            try {
                byType.put(code, future.get(remain, TimeUnit.NANOSECONDS));
            } catch (InterruptedException e) {
                interrupted = true;
                Thread.currentThread().interrupt();
                future.cancel(false);
                byType.put(code, new HashMap<>());
                log.warn("全部点位模式装载 {} 实时值被中断，该类型及其后类型降级为空", code);
            } catch (Exception e) {
                // 等待超时（TimeoutException）或查询异常
                future.cancel(false);
                byType.put(code, new HashMap<>());
                log.warn("全部点位模式装载 {} 实时值失败，该类型降级为空: {}", code, e.toString());
            }
        }
        return byType;
    }

    /**
     * 单类型实时值装配：平铺（null 不覆盖档案列）+ data 子对象 + hasData 标记 + isOnline 兜底。
     * <p>isOnline 每行必有：有实时值时取实时值字段（个别来源缺该字段时防御性按档案兜底），
     * 无实时值时按档案状态兜底（zebpsu 1=在线 / 2=离线 / 未设置按在线），
     * 保证人工设为离线的站点不会因字段缺失被误当作在线。
     */
    private void attachMonitorData(Map<String, Object> row, Map<String, Object> data) {
        if (data != null) {
            for (Map.Entry<String, Object> entry : data.entrySet()) {
                if (entry.getValue() != null) {
                    row.put(entry.getKey(), entry.getValue());
                }
            }
            // isOnline 每行必有：个别实时值来源缺该字段时按档案状态兜底（防御，正常不应触发）
            if (!row.containsKey("isOnline")) {
                row.put("isOnline", !"2".equals(ValueConvertUtils.str(row.get("zebpsu"))));
            }
        } else {
            // 无实时值（hasData=false）的站点：isOnline 按档案状态兜底，1=在线 / 2=离线 / 未设置按在线
            // （isOnline 每行必有：字段缺失时前端无法与人工离线站区分；未设置按在线，与水位接口档案口径一致）
            row.put("isOnline", !"2".equals(ValueConvertUtils.str(row.get("zebpsu"))));
        }
        row.put("data", data);
        row.put("hasData", data != null);
    }

    /**
     * 全部点位模式实时值装配：逐类型匹配该站实时值（与单独 type 查询同一份索引、同一结果），
     * 按类型码（去 #）收进 dataByType，并合并出一份并集作为 data / 行上平铺值。
     * <p>并集取值规则：同名键按 {@link #ALL_MONITOR_TYPE_CODES} 声明顺序先到先得（null 不占位，
     * 由后续类型补），tm 取各类型中最新的一个（同格式文本直接比较即时间顺序）；
     * isOnline 任一类型为 true 即 true（多类型共用采集设备时以任一类上报为准），
     * 各类型均无该字段时按档案状态兜底；hasData = 至少一个类型有实时值。
     */
    private void attachAllMonitorData(Map<String, Object> row,
                                      Map<String, Map<String, Map<String, Object>>> allIndex) {
        Map<String, Object> byType = new LinkedHashMap<>();
        Map<String, Object> merged = new LinkedHashMap<>();
        String latestTm = null;
        boolean online = false;
        boolean onlineKnown = false;
        for (String code : ALL_MONITOR_TYPE_CODES) {
            Map<String, Object> data = matchMonitorData(allIndex.get(code), row);
            if (data == null) {
                continue;
            }
            byType.put(code.replace("#", ""), data);
            for (Map.Entry<String, Object> entry : data.entrySet()) {
                if (entry.getValue() != null) {
                    merged.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
            Object isOnline = data.get("isOnline");
            if (isOnline instanceof Boolean) {
                onlineKnown = true;
                online = online || (Boolean) isOnline;
            }
            Object tm = data.get("tm");
            if (tm != null) {
                String text = String.valueOf(tm);
                if (latestTm == null || text.compareTo(latestTm) > 0) {
                    latestTm = text;
                }
            }
        }
        if (latestTm != null) {
            merged.put("tm", latestTm);
        }
        if (onlineKnown) {
            merged.put("isOnline", online);
        }
        attachMonitorData(row, merged.isEmpty() ? null : merged);
        // 按类型的实时值：只含该站有数据的类型，每项与单独 type 查询的 data 完全一致（同一对象）
        row.put("dataByType", byType);
    }

    /**
     * 全部点位模式的核心指标：按站点自身监测类型取——登记了水位类型（#1#）取水位核心指标，
     * 否则登记了雨量类型（#2#）取雨量核心指标；两者均无（或无指标值、或闸站）返回 null。
     */
    private String coreIndicatorOfAll(Map<String, Object> archive) {
        List<String> types = codeArray(archive.get("epjutj"));
        if (types.contains("1")) {
            String level = coreIndicatorOf(archive, "#1#");
            if (level != null) {
                return level;
            }
        }
        if (types.contains("2")) {
            return coreIndicatorOf(archive, "#2#");
        }
        return null;
    }

    /**
     * 站点数量统计（大屏「站点数」卡片）：纯统计不返回明细，一条聚合 SQL。
     * <p>total = 档案表全部行数（**含 epjutj 为空的管理所/单位记录**，比 station-monitor 全部模式行数多，
     * 不要拿它当「全部」页签的点位数）；
     * typedTotal = 可进入 station-monitor 列表的站点并集（#1#/#2#/#3#/#4#/#5#/#7#/#8# 任一，按站去重），
     * 与「7 个类型分别调 station-monitor 后按 id 去重」完全一致；
     * #6#（模型类型，10 行，其中 8 行只带 #6#）不在 station-monitor 类型清单内，不计入 typedTotal，
     * 但仍出现在 byType 与 station-monitor 全部模式中供核对（byType 固定 1..8 八项，多类型站重复计）。
     * <p>与 station-monitor 的口径差（三者互不相等属预期）：total 含 epjutj 为空的管理所/单位记录；
     * station-monitor 全部模式 = epjutj 非空（含仅 #6# 模型 / 编码为空的档案行）；
     * typedTotal 只计 7 类并集。前端图例「全部」格子请用 station-monitor 的 totalCount，不要用 total。
     * <p>byType["1"]（水位站数）与 station-monitor?type=1 同口径，不含闸站（#4#）——闸站单计于
     * byType["4"]，避免卡片数字比水位列表行数多。
     * <p>传 type 时只统计该类型：total/typedTotal 均为该类型站数、byType 仅含该类型一项；
     * 非法 type 抛 IllegalArgumentException → 全局 400。
     *
     * @param type 监测类型，可选：1..8 / #N# / 语义串；null/空白 = 全量统计
     */
    public ExternalVO.StationCount stationCount(String type) {
        Map<String, Object> row;
        if (dataScopeService.isMthScoped()) {
            // 数据范围收口：麻塘湖部门/角色登录人按麻塘湖站点档案复算各口径计数
            row = countArchiveTypes(dataScopeService.filterArchiveRows(mapper.selectArchiveTypes()));
        } else {
            row = mapper.selectStationCount();
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        for (int i = 1; i <= 8; i++) {
            counts.put(String.valueOf(i), longOf(row.get("type_" + i)));
        }
        String typeKey = countTypeKey(type);
        ExternalVO.StationCountData data = new ExternalVO.StationCountData();
        if (typeKey == null) {
            data.setTotal(longOf(row.get("total")));
            data.setTypedTotal(longOf(row.get("typed_total")));
            data.setByType(counts);
        } else {
            long cnt = counts.get(typeKey);
            data.setTotal(cnt);
            data.setTypedTotal(cnt);
            Map<String, Long> single = new LinkedHashMap<>();
            single.put(typeKey, cnt);
            data.setByType(single);
        }
        ExternalVO.StationCount vo = new ExternalVO.StationCount();
        vo.setData(data);
        return vo;
    }

    /**
     * 站点下拉选项（轻量：id/名称/编号）：供告警筛选等下拉框一次拉取，前端无需按类型并发多次。
     * <p>站点集合与 {@link #stationCount(String)} 的 typedTotal 同口径（#1#/#2#/#3#/#4#/#5#/#7#/#8# 任一，
     * 按站去重）；传 type 时只返回该类型站点（type=1 与列表同口径排除闸站 #4#）；
     * 非法 type 抛 IllegalArgumentException → 全局 400。
     *
     * @param type 监测类型，可选：1..8 / #N# / 语义串；null/空白 = 全类型并集
     */
    public ExternalVO.StationOptions stationOptions(String type) {
        String typeKey = countTypeKey(type);
        List<Map<String, Object>> rows = mapper.selectStationOptions(typeKey == null ? null : "#" + typeKey + "#");
        if (dataScopeService.isMthScoped()) {
            rows = dataScopeService.filterArchiveRows(rows);
        }
        List<ExternalVO.StationOption> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            ExternalVO.StationOption item = new ExternalVO.StationOption();
            item.setId(ValueConvertUtils.str(row.get("id")));
            item.setName(ValueConvertUtils.str(row.get("name")));
            item.setStcd(ValueConvertUtils.str(row.get("stcd")));
            items.add(item);
        }
        ExternalVO.StationOptions vo = new ExternalVO.StationOptions();
        vo.setData(items);
        return vo;
    }

    /**
     * 按站点档案监测类型行（epjutj 原值）复算 station-count 各计数口径，
     * 与 selectStationCount 的 SQL 筛选条件一一对应（用于数据范围限定场景）。
     */
    private Map<String, Object> countArchiveTypes(List<Map<String, Object>> rows) {
        long total = rows == null ? 0 : rows.size();
        long typedTotal = 0;
        long[] byType = new long[9];
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                String epjutj = ValueConvertUtils.str(row.get("epjutj"));
                if (epjutj == null) {
                    continue;
                }
                boolean t1 = epjutj.contains("#1#");
                boolean t2 = epjutj.contains("#2#");
                boolean t3 = epjutj.contains("#3#");
                boolean t4 = epjutj.contains("#4#");
                boolean t5 = epjutj.contains("#5#");
                boolean t6 = epjutj.contains("#6#");
                boolean t7 = epjutj.contains("#7#");
                boolean t8 = epjutj.contains("#8#");
                if (t1 || t2 || t3 || t4 || t5 || t7 || t8) {
                    typedTotal++;
                }
                if (t1 && !t4) byType[1]++;
                if (t2) byType[2]++;
                if (t3) byType[3]++;
                if (t4) byType[4]++;
                if (t5) byType[5]++;
                if (t6) byType[6]++;
                if (t7) byType[7]++;
                if (t8) byType[8]++;
            }
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("total", total);
        row.put("typed_total", typedTotal);
        for (int i = 1; i <= 8; i++) {
            row.put("type_" + i, byType[i]);
        }
        return row;
    }

    /**
     * 统计入参 → byType 键（"1".."8"）；null/空白 = 不筛选；非法值 400。
     * <p>兼容数字、#N# 编码与 station-monitor 同套语义串；#6# 无语义串（模型类型，仅编码可用）。
     */
    private String countTypeKey(String type) {
        String key = type == null ? "" : type.trim();
        if (key.isEmpty()) {
            return null;
        }
        switch (key) {
            case "1":
            case "#1#":
            case "waterLevel":
                return "1";
            case "2":
            case "#2#":
            case "rainfall":
                return "2";
            case "3":
            case "#3#":
            case "flow":
                return "3";
            case "4":
            case "#4#":
            case "gate":
                return "4";
            case "5":
            case "#5#":
            case "video":
                return "5";
            case "6":
            case "#6#":
                return "6";
            case "7":
            case "#7#":
            case "moisture":
                return "7";
            case "8":
            case "#8#":
            case "waterQuality":
                return "8";
            default:
                throw new IllegalArgumentException("监测类型无效: " + type);
        }
    }

    /**
     * 视频站点排序（仅 type=5 使用，不影响其他监测类型）：调用方按固定顺序展示视频点位。
     * <p>键序（从左到右，全部为稳定排序，同键保持档案默认顺序 ORDER BY iofhpi）：
     * <ol>
     *   <li>在线优先：isOnline=true 在前（离线按档案 zebpsu 判定后回填的值）；</li>
     *   <li>有站点编号优先：iofhpi 为空的站点整体排在有编号站点之后；</li>
     *   <li>有经纬度优先：bviiio 为 null（经纬度均空）的站点整体排在有坐标站点之后；</li>
     *   <li>上下游：花凉亭水库站点（上游）整体在前、灌区站点（下游）在后
     *       （判定与灌区雨量排除同源：编号/站名双重识别）；</li>
     *   <li>站点编号升序：同组内按 iofhpi 升序（等长数字编号即数值升序，字母后缀编号保持稳定相对次序）。</li>
     * </ol>
     * 缺编号/缺经纬度的站点由第 2、3 键在进入序号/上下游比较前先分到同在线组的后面，
     * 即「没经纬度、没站点编号的排后面」。
     */
    private void sortVideoSites(List<Map<String, Object>> rows) {
        rows.sort((a, b) -> {
            int cmp = Boolean.compare(Boolean.TRUE.equals(b.get("isOnline")),
                    Boolean.TRUE.equals(a.get("isOnline")));
            if (cmp != 0) {
                return cmp;
            }
            String stcdA = trimOrNull(a.get("iofhpi"));
            String stcdB = trimOrNull(b.get("iofhpi"));
            if ((stcdA == null) != (stcdB == null)) {
                return stcdA == null ? 1 : -1;
            }
            boolean geoA = a.get("bviiio") != null;
            boolean geoB = b.get("bviiio") != null;
            if (geoA != geoB) {
                return geoA ? -1 : 1;
            }
            boolean reservoirA = isVideoReservoirSite(a);
            boolean reservoirB = isVideoReservoirSite(b);
            if (reservoirA != reservoirB) {
                return reservoirA ? -1 : 1;
            }
            if (stcdA != null) {
                cmp = stcdA.compareTo(stcdB);
                if (cmp != 0) {
                    return cmp;
                }
            }
            return 0;
        });
    }

    /** 视频站点是否花凉亭水库站点（上游）：与灌区雨量排除口径同源（编号/站名双重判定） */
    private boolean isVideoReservoirSite(Map<String, Object> row) {
        return stPptnRService.isReservoirSite(trimOrNull(row.get("iofhpi")), trimOrNull(row.get("zzkaec")));
    }

    /** 值 → 去首尾空白字符串；null/空白返回 null */
    private static String trimOrNull(Object value) {
        String text = ValueConvertUtils.str(value);
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 入参监测类型 → 站点档案监测类型编码（数字沿用原 qx-api/页面口径，兼容 #N# 编码与语义串） */
    private String monitorTypeCode(String type) {
        String key = type == null ? "" : type.trim();
        switch (key) {
            case "1":
            case "#1#":
            case "waterLevel":
                return "#1#";
            case "2":
            case "#2#":
            case "rainfall":
                return "#2#";
            case "3":
            case "#3#":
            case "flow":
                return "#3#";
            case "4":
            case "#4#":
            case "gate":
                return "#4#";
            case "5":
            case "#5#":
            case "video":
                return "#5#";
            case "7":
            case "#7#":
            case "moisture":
                return "#7#";
            case "8":
            case "#8#":
            case "waterQuality":
                return "#8#";
            default:
                throw new IllegalArgumentException("监测类型无效: " + type);
        }
    }

    /**
     * 站点档案监测类型编码 → 站点排序类型（站点排序表 metric_type 语义串）。
     * <p>两套编码不同需区分：档案 #7# 墒情对应排序表 #5#（语义串 moisture）；
     * 档案 #8# 水质在排序表中无该类型，返回 null 表示保持档案默认顺序；
     * 视频 #5# 无站点排序配置，同样返回 null（保持档案默认顺序 + 在线优先）。
     */
    private String monitorSortType(String typeCode) {
        // 全量档案模式（type 不传）无对应排序类型，保持档案默认顺序 ORDER BY iofhpi
        if (typeCode == null) {
            return null;
        }
        switch (typeCode) {
            case "#1#":
                return "waterLevel";
            case "#2#":
                return "rainfall";
            case "#3#":
                return "flow";
            case "#4#":
                return "gate";
            case "#7#":
                return "moisture";
            default:
                return null;
        }
    }

    /**
     * 按类型批量查实时值并按站点键建索引：每类型只查一次（无逐站 N+1），
     * 复用各监测接口的服务方法（空参 = 全量最新值；站点排序由本接口统一在档案行上应用）。
     * <p>注意：本方法可能在线程池线程（allMonitorPool）中执行，<b>不得依赖请求级 ThreadLocal</b>
     * （登录态 / 用户数据权限等）；新增监测类型时须确认被复用的 service 方法无此依赖。
     */
    private Map<String, Map<String, Object>> loadMonitorData(String typeCode) {
        // 防御：全部点位模式由 loadAllMonitorData 逐类型并发装载，不会以 null 调用
        if (typeCode == null) {
            return new HashMap<>();
        }
        List<?> rows;
        switch (typeCode) {
            case "#1#":
                // 只要列表不要总数：searchCount=false 跳过 count 查询（水位列表的 count 需全量统计，约 0.4s）
                rows = irrigationWaterLevelService.page(new Page<>(1, MAX_MONITOR_SITES, false), null, null, null, null, null).getRecords();
                break;
            case "#2#":
                rows = stPptnRService.gqRainfallMonitoringAll();
                break;
            case "#3#":
                rows = flowMonitorService.monitoring(null, null, null, null, null);
                break;
            case "#4#":
                rows = gateMonitorService.monitoring(null, null, null, null, null);
                break;
            case "#5#":
                // 视频类型是站点档案清单，无实时监测值：不查任何业务实时接口，返回空索引（行上 isOnline 按档案兜底）
                return new HashMap<>();
            case "#7#":
                rows = soilMoistureService.monitoring(null, null, null, null);
                break;
            default:
                rows = waterQualityService.monitoring(null, null, null, null);
                break;
        }
        Map<String, Map<String, Object>> index = new HashMap<>();
        for (Object row : rows) {
            indexMonitorData(index, toMap(row));
        }
        return index;
    }

    /** 实时值行按站点键建索引（先登记 id 后 stcd，档案行匹配时优先档案主键命中） */
    private void indexMonitorData(Map<String, Map<String, Object>> index, Map<String, Object> data) {
        for (String key : STATION_KEYS) {
            Object value = data.get(key);
            if (value != null && !String.valueOf(value).trim().isEmpty()) {
                index.putIfAbsent(String.valueOf(value).trim(), data);
            }
        }
    }

    /** 档案行匹配实时值：先按档案主键（id）匹配，再按站点编号（iofhpi）匹配，无数据返回 null */
    private Map<String, Object> matchMonitorData(Map<String, Map<String, Object>> index, Map<String, Object> row) {
        Map<String, Object> data = index.get(ValueConvertUtils.str(row.get("id")));
        return data != null ? data : index.get(ValueConvertUtils.str(row.get("iofhpi")));
    }

    /**
     * 档案行 → 站点行：字段名与结构对齐原 qx-api 列表（监测类型编码拆为数组、单选枚举去 # 包装、
     * 经纬度包成 bviiio、关联行包成 {dataTitle, id} 并保留 xxxId 平铺字段、时间空格格式）。
     */
    private Map<String, Object> toArchiveRow(Map<String, Object> archive) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ywvyds", refOf(archive.get("ywvyds"), archive.get("ywvyds_title")));
        row.put("ywvydsId", ValueConvertUtils.str(archive.get("ywvyds")));
        row.put("zzkaec", ValueConvertUtils.str(archive.get("zzkaec")));
        row.put("iofhpi", ValueConvertUtils.str(archive.get("iofhpi")));
        row.put("devicecode", ValueConvertUtils.str(archive.get("devicecode")));
        row.put("cadcode", ValueConvertUtils.str(archive.get("cadcode")));
        row.put("mivbcz", ValueConvertUtils.str(archive.get("mivbcz")));
        row.put("epjutj", codeArray(archive.get("epjutj")));
        row.put("bviiio", geoOf(archive));
        row.put("zebpsu", codeOf(archive.get("zebpsu")));
        row.put("ahieto", refOf(archive.get("ahieto"), archive.get("ahieto_title")));
        row.put("ahietoId", ValueConvertUtils.str(archive.get("ahieto")));
        row.put("ccnhtm", ValueConvertUtils.str(archive.get("ccnhtm")));
        row.put("ijzsby", ValueConvertUtils.str(archive.get("ijzsby")));
        row.put("waljdn", codeOf(archive.get("waljdn")));
        row.put("nxtggq", codeOf(archive.get("nxtggq")));
        row.put("bhsqxd", ValueConvertUtils.str(archive.get("bhsqxd")));
        row.put("lhwhuc", ValueConvertUtils.str(archive.get("lhwhuc")));
        row.put("cbitue", ValueConvertUtils.str(archive.get("cbitue")));
        row.put("viwmmc", richTextOf(archive.get("viwmmc")));
        row.put("dischargeType", ValueConvertUtils.str(archive.get("discharge_type")));
        row.put("badfhe", richTextOf(archive.get("badfhe")));
        // 闸门图片文件名需经文件服务换取，本期不做（结构保留，dataTitle 恒 null）
        row.put("nwbzla", refOf(archive.get("nwbzla"), null));
        row.put("nwbzlaId", ValueConvertUtils.str(archive.get("nwbzla")));
        row.put("id", ValueConvertUtils.str(archive.get("id")));
        row.put("corpCode", ValueConvertUtils.str(archive.get("corp_code")));
        row.put("createdBy", refOf(archive.get("created_by"), archive.get("created_by_title")));
        row.put("updatedBy", refOf(archive.get("updated_by"), archive.get("updated_by_title")));
        row.put("createdAt", timeText(archive.get("created_at")));
        row.put("updatedAt", timeText(archive.get("updated_at")));
        return row;
    }

    /** 监测类型编码串（#N#|#N#）→ 去 # 包装的编码数组，如 "#1#|#2#" → ["1","2"]；空值返回空数组 */
    private List<String> codeArray(Object codes) {
        List<String> list = new ArrayList<>();
        String text = ValueConvertUtils.str(codes);
        if (text == null) {
            return list;
        }
        for (String part : text.split("\\|")) {
            String code = part.trim().replace("#", "");
            if (!code.isEmpty()) {
                list.add(code);
            }
        }
        return list;
    }

    /** 单选枚举编码去 # 包装（#1# → 1）；空值返回 null */
    private String codeOf(Object code) {
        String text = ValueConvertUtils.str(code);
        return text == null ? null : text.trim().replace("#", "");
    }

    /**
     * 核心指标：站点档案的核心指标由平台侧（mq）实时写入，水位与雨量分列存放，按当前监测类型取对应列。
     * <p>物理列为 ccnhtm1 / ijzsby1（varchar，两位小数字符串）：ccnhtm1 = 最新 riverInfo 水位（基准高程修正后）、
     * ijzsby1 = 当前降雨量（最新 DYP − 水文日 8:00 基线 DYP）。ExternalMapper 已把两列别名成 ccnhtm / ijzsby。
     * <p>同表的 ccnhtm / ijzsby（double）是 2026-09-11 前旧程序写入的历史快照（如坝上 79.08、坝下 42.48），
     * 此后不再更新，不得读取。
     * <p>输出为两位小数文本；没有该指标时返回 null，由前端决定不展示。*1 列写 '0.00' 表示「当前无新数据」
     * （超过实测上报周期 + 5 分钟、24h 断连或从未上报），不是 0 读数，与空值同样按无指标处理，不再输出 0.00——
     * 否则前端会把「没数据」展示成 0。
     * <p>闸门站恒为 null：本字段业务上表示站点的「通用水位 / 雨量」核心指标；闸门虽然在分类上登记了水位类型
     * （#1#），但其水位是闸前 / 闸后实测值（另由 type=4 的 upZ / downZ 提供），不属于通用水位指标，
     * 故 epjutj 含 #4# 一律返回 null，不要拿实测值顶替（该判断属防御：type=1 列表已在档案层排除闸站）。
     * <p>核心指标只属于水位站与雨量站：其余监测类型（流量 #3# / 视频 #5# / 墒情 #7# / 水质 #8#）
     * 档案无对应列，返回 null。
     *
     * @param archive  站点档案行（selectArchiveByType 结果）
     * @param typeCode 监测类型编码（#1# 水位 / #2# 雨量 …）
     */
    private String coreIndicatorOf(Map<String, Object> archive, String typeCode) {
        // 闸门站恒无通用核心指标（闸前/闸后实测水位另由 type=4 的 upZ/downZ 提供）
        String types = ValueConvertUtils.str(archive.get("epjutj"));
        if (types != null && types.contains("#4#")) {
            return null;
        }
        Object raw;
        // archive 的 ccnhtm / ijzsby 由 ExternalMapper 映射自物理列 ccnhtm1 / ijzsby1（mq 实时写入）
        if ("#1#".equals(typeCode)) {
            raw = archive.get("ccnhtm");
        } else if ("#2#".equals(typeCode)) {
            raw = archive.get("ijzsby");
        } else {
            return null;
        }
        BigDecimal value = ValueConvertUtils.decimal(raw);
        // 无值或 '0.00'（当前无新数据）都属「没有该指标」，返回 null 让前端不展示
        if (value == null || value.compareTo(BigDecimal.ZERO) == 0) {
            return null;
        }
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** 经纬度 → bviiio 对象（x/y/geohash，与原 qx-api 一致）；经纬度均空返回 null */
    private Map<String, Object> geoOf(Map<String, Object> archive) {
        Object x = archive.get("bviiio_x");
        Object y = archive.get("bviiio_y");
        if (x == null && y == null) {
            return null;
        }
        Map<String, Object> geo = new LinkedHashMap<>();
        geo.put("x", numberOrNull(x));
        geo.put("y", numberOrNull(y));
        geo.put("geohash", ValueConvertUtils.str(archive.get("bviiio_geohash")));
        return geo;
    }

    /** 关联行 → {dataTitle, id}；两值均空返回 null */
    private Map<String, Object> refOf(Object id, Object title) {
        String idText = ValueConvertUtils.str(id);
        String titleText = ValueConvertUtils.str(title);
        if (idText == null && titleText == null) {
            return null;
        }
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("dataTitle", titleText);
        ref.put("id", idText);
        return ref;
    }

    /**
     * 给关联对象补一个附加属性（仅视频类型使用）：对象不存在或值为空时保持不变，
     * 用于对齐原 qx-api 的 ahieto.zzkaec / ywvyds.gfaegg（与 dataTitle 同源同值）。
     */
    @SuppressWarnings("unchecked")
    private void putRefExtra(Map<String, Object> row, String key, String extraKey, Object extraVal) {
        Object ref = row.get(key);
        if (!(ref instanceof Map)) {
            return;
        }
        String text = ValueConvertUtils.str(extraVal);
        if (text != null) {
            ((Map<String, Object>) ref).put(extraKey, text);
        }
    }

    /**
     * 富文本包装列（viwmmc/badfhe）：档案存平台富文本 JSON 文本（如 {"value":"&lt;div&gt;..."}），
     * 解析为对象输出（与原 qx-api 一致）；空值、非 JSON 文本原样返回。
     */
    private Object richTextOf(Object value) {
        String text = ValueConvertUtils.str(value);
        if (text == null || !text.trim().startsWith("{")) {
            return text;
        }
        try {
            return objectMapper.readValue(text, Map.class);
        } catch (Exception e) {
            return text;
        }
    }

    /** 数值原样返回（BigDecimal 交给全局序列化保留 scale）；非数值返回 null */
    private BigDecimal numberOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        return value instanceof Number ? new BigDecimal(value.toString()) : null;
    }

    /** 时间文本 yyyy-MM-dd HH:mm:ss（档案审计列与原 qx-api 同为空格格式） */
    private String timeText(Object value) {
        LocalDateTime tm = timeOf(value);
        return tm == null ? null : TM_FORMAT.format(tm);
    }

    /** VO → Map（字段名与时间格式同业务接口 HTTP 输出：复用 Web 层 ObjectMapper 转换） */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(Object value) {
        return objectMapper.convertValue(value, LinkedHashMap.class);
    }

    /** 聚合行 → {日期: 计数} */
    private Map<String, Long> toDayCountMap(List<Map<String, Object>> rows) {
        Map<String, Long> map = new HashMap<>();
        for (Map<String, Object> row : rows) {
            String day = (String) row.get("day");
            if (day != null) {
                map.put(day, longOf(row.get("cnt")));
            }
        }
        return map;
    }

    /** 水位清洗：-999/-9991 → null；2 位小数截断补零（业主口径：水位 2 位，不四舍五入） */
    private BigDecimal cleanLevel(Object value) {
        if (value == null) {
            return null;
        }
        double d = ((Number) value).doubleValue();
        if (d == INVALID_LEVEL || d == INVALID_LEVEL_1) {
            return null;
        }
        return BigDecimal.valueOf(d).setScale(2, RoundingMode.DOWN);
    }

    /** 瞬时流量：3 位小数截断（业主口径：瞬时流量 3 位，不四舍五入；SQL 层已过滤无效值） */
    private BigDecimal truncate3(Object value) {
        if (value == null) {
            return null;
        }
        double d = ((Number) value).doubleValue();
        return BigDecimal.valueOf(d).setScale(3, RoundingMode.DOWN);
    }

    private Long longOf(Object value) {
        if (value == null) {
            return 0L;
        }
        return value instanceof Long ? (Long) value : ((Number) value).longValue();
    }

    private LocalDateTime timeOf(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof LocalDateTime) {
            return (LocalDateTime) value;
        }
        if (value instanceof java.sql.Timestamp) {
            return ((java.sql.Timestamp) value).toLocalDateTime();
        }
        String text = String.valueOf(value);
        if (text.length() >= 19) {
            text = text.substring(0, 19);
        }
        return LocalDateTime.parse(text, TM_FORMAT);
    }

    private LocalDateTime laterOf(LocalDateTime a, LocalDateTime b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isAfter(b) ? a : b;
    }
}
