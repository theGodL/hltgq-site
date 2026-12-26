package com.qgyun.hltgq.hltgqsite.controller;

import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.entity.StRiverR;
import com.qgyun.hltgq.hltgqsite.entity.StStinfo;
import com.qgyun.hltgq.hltgqsite.mapper.StPptnRMapper;
import com.qgyun.hltgq.hltgqsite.service.StPptnRService;
import com.qgyun.hltgq.hltgqsite.service.StRiverRService;
import com.qgyun.hltgq.hltgqsite.service.StStinfoService;
import com.qgyun.hltgq.hltgqsite.service.StationSiteService;
import com.qgyun.hltgq.hltgqsite.service.StationSortService;
import com.qgyun.hltgq.hltgqsite.vo.StationMetricsVO;
import com.qgyun.hltgq.hltgqsite.vo.StationSiteVO;
import com.qgyun.hltgq.hltgqsite.vo.StationSitesVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/station-metrics")
public class StationMetricsController {

    @Autowired
    private StStinfoService stStinfoService;

    @Autowired
    private StRiverRService stRiverRService;

    @Autowired
    private StPptnRService stPptnRService;

    @Autowired
    private StPptnRMapper stPptnRMapper;

    @Autowired
    private StationSiteService stationSiteService;

    @Autowired
    private StationSortService stationSortService;

    @Autowired
    private DataScopeService dataScopeService;

    /**
     * 全量站点分类查询
     *
     * @param type 可选筛选：rainfall(雨量) / waterLevel(水位) / gate(闸门) / flow(流量)
     *             / gq-rainfall(灌区雨量，排除水库13站) / moisture(墒情)。
     *             不传则返回全部分类，按 JSON key 分组。
     *             <p>展示顺序 = 「站点排序」配置（监测类型维度）优先：已配置站点按配置序号，
     *             未配置站点保持该类型默认顺序并排在其后。
     * @param zone 灌区范围（可选）：hlt=花凉亭灌区（含空渠系站点，排除麻塘湖站点）、
     *             mth=麻塘湖灌区（只含麻塘湖子树与兜底站）；不传=不过滤（大屏等既有调用）
     */
    @GetMapping("/sites")
    public Object sites(@RequestParam(required = false) String type,
                        @RequestParam(required = false) String zone) {
        // 数据范围收口：麻塘湖部门/角色登录人一律限定 zone=mth（忽略前端传入）
        String effectiveZone = dataScopeService.enforceZone(zone);
        // 指定类型 → 返回单一列表
        if (type != null && !type.isEmpty()) {
            return applyOrder(type, stationSiteService.sitesOfType(type, effectiveZone));
        }

        // 不传 type → 返回全量分组
        StationSitesVO vo = stationSiteService.allSites();
        vo.setRainfall(applyOrder("rainfall", stationSiteService.filterByZone(vo.getRainfall(), effectiveZone)));
        vo.setWaterLevel(applyOrder("waterLevel", stationSiteService.filterByZone(vo.getWaterLevel(), effectiveZone)));
        vo.setGate(applyOrder("gate", stationSiteService.filterByZone(vo.getGate(), effectiveZone)));
        vo.setFlow(applyOrder("flow", stationSiteService.filterByZone(vo.getFlow(), effectiveZone)));
        vo.setMoisture(applyOrder("moisture", stationSiteService.filterByZone(vo.getMoisture(), effectiveZone)));
        return vo;
    }

    /**
     * 按「站点排序」配置调整展示顺序（站点标识 = 站点管理主键；该类型未配置过排序时保持默认顺序）
     * <p>gq-rainfall（灌区雨量）与 rainfall（雨量）共用同一排序序列（灌区站是雨量站子集）。
     */
    private List<StationSiteVO> applyOrder(String metricType, List<StationSiteVO> sites) {
        return stationSortService.applyOrder(metricType, sites, StationSiteVO::getSiteId);
    }

    @GetMapping
    public List<StationMetricsVO> list() {
        List<StStinfo> stations = stStinfoService.list();

        Map<String, StRiverR> riverMap = stRiverRService.latestPerStation()
                .stream()
                .filter(r -> r.getStcd() != null)
                .collect(Collectors.toMap(r -> r.getStcd().trim(), r -> r));

        // 有雨量数据的站点集合（只要 rain_info 表中有记录即为雨量站）
        // 刻意不过滤软删行（监测数据删除方案 §5.4，勿改）：站点资格＝存在性判定而非数值口径，
        // 删除问题数据行不改变站点资格；数值口径（本水文日累计降雨量）走已过滤的取数通道
        Set<String> pptnStcds = stPptnRMapper.selectDistinctRainfallStcds()
                .stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());

        // 水文日口径：08:00 左闭，8 点整归新的一天（水文日区间 [D 08:00:00, D+1 07:59:59]）
        LocalDateTime now = LocalDateTime.now();
        // 雨量所属水文日日期：08:00 及以后为当日，之前为前一日
        LocalDate hydroDate = now.getHour() >= 8 ? now.toLocalDate() : now.toLocalDate().minusDays(1);

        // 本水文日各站累计降雨量（DYP 正向增量，花凉亭 DRP 恒 0 亦能正确反映）
        Map<String, BigDecimal> todayRainMap = stPptnRService.currentHydroDayRainfall();

        return stations.stream()
                .filter(s -> s.getStcd() != null)
                .filter(s -> !dataScopeService.isMthScoped() || dataScopeService.isMthSiteKey(s.getStcd().trim()))
                .map(s -> {
            String stcd = s.getStcd().trim();
            StationMetricsVO vo = new StationMetricsVO();
            vo.setStcd(stcd);
            vo.setStnm(s.getStnm());

            StRiverR river = riverMap.get(stcd);
            if (river != null) {
                vo.setZ(river.getZ() != null ? river.getZ().setScale(2, RoundingMode.DOWN) : null);
                vo.setRiverTm(river.getTm());
            }

            if (pptnStcds.contains(stcd)) {
                BigDecimal rain = todayRainMap.get(stcd);
                // 雨量不可能为负：哨兵值（-9991 设备异常 / -999 设备不存在）与缺失一律按 0 展示
                if (rain != null && rain.signum() < 0) rain = null;
                vo.setDrp(rain != null ? rain.setScale(1, RoundingMode.HALF_UP) : BigDecimal.ZERO.setScale(1));
                vo.setPptnTm(hydroDate);
            }

            if (river != null && pptnStcds.contains(stcd)) vo.setType("all");
            else if (river != null)                         vo.setType("water");
            else if (pptnStcds.contains(stcd))              vo.setType("rain");

            return vo;
        }).collect(Collectors.toList());
    }
}
