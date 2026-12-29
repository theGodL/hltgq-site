package com.qgyun.hltgq.hltgqsite.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 雨量数据运维接口服务（无 VPN 场景下的查询 / 假数据软删 / DYP 补偿配置 / 历史行修正）。
 *
 * <p>所有写操作均沿用既有业务口径：
 * <ul>
 *   <li>假数据软删：deleted=true、deleted_at=now()、deleted_by=操作人，原始报文 msg_info 保留；</li>
 *   <li>设备偏差 deviceBias（正数=设备 DYP 虚增），补偿配置 offset_value = -deviceBias；</li>
 *   <li>补偿配置写 t_auto_hltgq_water_rain_adjust（device 唯一键），mq 5 分钟 TTL 自动生效；</li>
 *   <li>历史已入库且未删除的后续行按 -deviceBias 修正 DYP，并重算 rainfall1h/3h/6h；</li>
 *   <li>站点核心指标 ijzsby1 按 mq 同口径（最新 DYP - 当前水文日 08:00 基线 DYP）同步刷新。</li>
 * </ul>
 *
 * <p>写操作均支持 dryRun=true 预演；正式执行需 confirm=true。所有写操作在同一事务内完成。
 */
@Service
public class RainOpsService {

    private static final String RAIN_TABLE = "\"qixiao-apaas\".t_auto_hltgq_water_rain_info";
    private static final String MSG_TABLE = "\"qixiao-apaas\".t_auto_hltgq_water_msg_info";
    private static final String ADJUST_TABLE = "\"qixiao-apaas\".t_auto_hltgq_water_rain_adjust";
    private static final String DEVICE_TABLE = "\"qixiao-apaas\".t_auto_hltgq_water_device";
    private static final String SITE_TABLE = "\"qixiao-apaas\".\"t_auto_hltgq_5nw74_vnqqef\"";

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final BigDecimal OFFSET_LIMIT = new BigDecimal("99999999.99");
    private static final int REMARK_MAX = 255;
    private static final int RAIN_INFO_LIMIT_DEFAULT = 1000;
    private static final int RAIN_INFO_LIMIT_MAX = 5000;
    private static final int MSG_LIMIT_DEFAULT = 200;
    private static final int MSG_LIMIT_MAX = 2000;
    private static final double SENSOR_COMM_ERR = 4294967295d;

    private final JdbcTemplate jdbc;

    @Value("${hltgq.corp-code:hltgq}")
    private String corpCode;

    @Autowired
    public RainOpsService(@Qualifier("primaryDataSource") DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    // ======================== 查询接口 ========================

    public Map<String, Object> ping() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("service", "hltgq-site-rain-ops");
        out.put("serverTime", LocalDateTime.now().format(TS_FMT));
        return out;
    }

    /** 雨量站列表：站点、雨量设备、实时雨量指标、补偿配置 */
    public List<Map<String, Object>> stations(String keyword, boolean reservoirOnly) {
        String sql = "SELECT s.id AS site_id, s.zzkaec AS site_name, s.iofhpi AS stcd, s.epjutj AS site_type, "
                + "s.ijzsby1 AS indicator, s.ccnhtm1 AS water_indicator, s.zebpsu AS online_status, "
                + "d.id AS rain_device_id, d.name AS rain_device_name, d.code AS rain_device_code, "
                + "a.id AS adjust_id, a.offset_value AS adjust_offset_value, a.enabled AS adjust_enabled, "
                + "a.remark AS adjust_remark, a.updated_at AS adjust_updated_at, a.updated_by AS adjust_updated_by "
                + "FROM " + SITE_TABLE + " s "
                + "LEFT JOIN LATERAL (SELECT id, name, code FROM " + DEVICE_TABLE + " "
                + "  WHERE site = s.id AND type LIKE '%#2#%' "
                + "  ORDER BY CASE WHEN name LIKE '%雨量%' THEN 0 ELSE 1 END, name LIMIT 1) d ON TRUE "
                + "LEFT JOIN " + ADJUST_TABLE + " a ON a.device = d.id "
                + "WHERE (s.epjutj LIKE '%#2#%' OR EXISTS (SELECT 1 FROM " + RAIN_TABLE + " r WHERE r.stcd = s.iofhpi)) "
                + "ORDER BY s.iofhpi";
        List<Map<String, Object>> rows = jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("siteId", rs.getString("site_id"));
            m.put("siteName", rs.getString("site_name"));
            m.put("stcd", rs.getString("stcd"));
            m.put("siteType", rs.getString("site_type"));
            m.put("indicator", rs.getString("indicator"));
            m.put("waterIndicator", rs.getString("water_indicator"));
            m.put("onlineStatus", rs.getString("online_status"));
            m.put("rainDeviceId", rs.getString("rain_device_id"));
            m.put("rainDeviceName", rs.getString("rain_device_name"));
            m.put("rainDeviceCode", rs.getString("rain_device_code"));
            m.put("adjustId", rs.getString("adjust_id"));
            m.put("adjustOffsetValue", rs.getObject("adjust_offset_value"));
            m.put("adjustEnabled", rs.getObject("adjust_enabled"));
            m.put("adjustRemark", rs.getString("adjust_remark"));
            m.put("adjustUpdatedAt", fmtTimeObj(rs.getObject("adjust_updated_at")));
            m.put("adjustUpdatedBy", rs.getString("adjust_updated_by"));
            return m;
        });
        return filterStations(rows, keyword, reservoirOnly);
    }

    /** 雨量明细：默认含已软删行，便于核验；开始/结束时间均含边界 */
    public Map<String, Object> rainInfo(String stcd, String station, String siteId,
                                        String startTime, String endTime, Boolean includeDeleted, Integer limit) {
        Station st = resolveStation(stcd, station, siteId);
        LocalDateTime from = parseTimeOpt(startTime, "startTime");
        LocalDateTime to = parseTimeOpt(endTime, "endTime");
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("startTime 不能晚于 endTime");
        }
        int lim = normalizeLimit(limit, RAIN_INFO_LIMIT_DEFAULT, RAIN_INFO_LIMIT_MAX);
        boolean withDeleted = includeDeleted == null || includeDeleted;
        StringBuilder sql = new StringBuilder("SELECT id, tm, dyp, drp, pdr, intv, rainfall1h, rainfall3h, rainfall6h, "
                + "deleted, deleted_at, deleted_by, created_at, updated_at, updated_by, site, device, stcd "
                + "FROM " + RAIN_TABLE + " WHERE stcd = ? ");
        List<Object> args = new ArrayList<>();
        args.add(st.stcd);
        if (from != null) {
            sql.append("AND tm >= ? ");
            args.add(Timestamp.valueOf(from));
        }
        if (to != null) {
            sql.append("AND tm <= ? ");
            args.add(Timestamp.valueOf(to));
        }
        if (!withDeleted) {
            sql.append("AND deleted IS NOT TRUE ");
        }
        sql.append("ORDER BY tm ASC, id ASC LIMIT ?");
        args.add(lim);
        List<Map<String, Object>> rows = jdbc.query(sql.toString(), args.toArray(), (rs, i) -> mapRainRow(rs));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("station", stationInfo(st));
        out.put("startTime", fmtTimeObj(from));
        out.put("endTime", fmtTimeObj(to));
        out.put("includeDeleted", withDeleted);
        out.put("limit", lim);
        out.put("count", rows.size());
        out.put("rows", rows);
        return out;
    }

    /** 原始报文（默认 rainInfo），用于核对设备真实上报 DYP/TM */
    public Map<String, Object> messages(String stcd, String station, String siteId,
                                        String startTime, String endTime, String msg, Integer limit) {
        Station st = resolveStation(stcd, station, siteId);
        LocalDateTime from = parseTimeOpt(startTime, "startTime");
        LocalDateTime to = parseTimeOpt(endTime, "endTime");
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("startTime 不能晚于 endTime");
        }
        int lim = normalizeLimit(limit, MSG_LIMIT_DEFAULT, MSG_LIMIT_MAX);
        String msgType = trim(msg);
        if (msgType == null) {
            msgType = "rainInfo";
        }
        boolean allMsg = "*".equals(msgType) || "all".equalsIgnoreCase(msgType);
        StringBuilder sql = new StringBuilder("SELECT id, device, stcd, tm, sendtm, msg, msg_text, created_at "
                + "FROM " + MSG_TABLE + " WHERE stcd = ? ");
        List<Object> args = new ArrayList<>();
        args.add(st.stcd);
        if (!allMsg) {
            sql.append("AND msg = ? ");
            args.add(msgType);
        }
        if (from != null) {
            sql.append("AND tm >= ? ");
            args.add(Timestamp.valueOf(from));
        }
        if (to != null) {
            sql.append("AND tm <= ? ");
            args.add(Timestamp.valueOf(to));
        }
        boolean latestMode = from == null && to == null;
        sql.append("ORDER BY tm ").append(latestMode ? "DESC" : "ASC").append(", id ASC LIMIT ?");
        args.add(lim);
        List<Map<String, Object>> rows = jdbc.query(sql.toString(), args.toArray(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("device", rs.getString("device"));
            m.put("stcd", rs.getString("stcd"));
            m.put("tm", fmtTimeObj(rs.getObject("tm")));
            m.put("sendtm", fmtTimeObj(rs.getObject("sendtm")));
            m.put("msg", rs.getString("msg"));
            m.put("msgText", rs.getString("msg_text"));
            m.put("createdAt", fmtTimeObj(rs.getObject("created_at")));
            return m;
        });
        if (latestMode) {
            List<Map<String, Object>> asc = new ArrayList<>(rows);
            java.util.Collections.reverse(asc);
            rows = asc;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("station", stationInfo(st));
        out.put("msgType", allMsg ? "*" : msgType);
        out.put("startTime", fmtTimeObj(from));
        out.put("endTime", fmtTimeObj(to));
        out.put("count", rows.size());
        out.put("rows", rows);
        return out;
    }

    /** 所有雨量站最新一条未删记录 + 指标 + 补偿配置，便于一次核验全网 */
    public List<Map<String, Object>> latest(String keyword, boolean reservoirOnly) {
        String sql = "SELECT s.id AS site_id, s.zzkaec AS site_name, s.iofhpi AS stcd, s.epjutj AS site_type, "
                + "s.ijzsby1 AS indicator, s.zebpsu AS online_status, "
                + "r.tm AS latest_tm, r.dyp AS latest_dyp, r.rainfall1h, r.rainfall3h, r.rainfall6h, "
                + "d.id AS rain_device_id, d.name AS rain_device_name, "
                + "a.id AS adjust_id, a.offset_value AS adjust_offset_value, a.enabled AS adjust_enabled, "
                + "a.remark AS adjust_remark "
                + "FROM " + SITE_TABLE + " s "
                + "LEFT JOIN LATERAL (SELECT tm, dyp, rainfall1h, rainfall3h, rainfall6h FROM " + RAIN_TABLE + " "
                + "  WHERE stcd = s.iofhpi AND deleted IS NOT TRUE ORDER BY tm DESC, id DESC LIMIT 1) r ON TRUE "
                + "LEFT JOIN LATERAL (SELECT id, name FROM " + DEVICE_TABLE + " "
                + "  WHERE site = s.id AND type LIKE '%#2#%' "
                + "  ORDER BY CASE WHEN name LIKE '%雨量%' THEN 0 ELSE 1 END, name LIMIT 1) d ON TRUE "
                + "LEFT JOIN " + ADJUST_TABLE + " a ON a.device = d.id "
                + "WHERE (s.epjutj LIKE '%#2#%' OR EXISTS (SELECT 1 FROM " + RAIN_TABLE + " x WHERE x.stcd = s.iofhpi)) "
                + "ORDER BY s.iofhpi";
        List<Map<String, Object>> rows = jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("siteId", rs.getString("site_id"));
            m.put("siteName", rs.getString("site_name"));
            m.put("stcd", rs.getString("stcd"));
            m.put("siteType", rs.getString("site_type"));
            m.put("indicator", rs.getString("indicator"));
            m.put("onlineStatus", rs.getString("online_status"));
            m.put("latestTm", fmtTimeObj(rs.getObject("latest_tm")));
            m.put("latestDyp", rs.getObject("latest_dyp"));
            m.put("rainfall1h", rs.getObject("rainfall1h"));
            m.put("rainfall3h", rs.getObject("rainfall3h"));
            m.put("rainfall6h", rs.getObject("rainfall6h"));
            m.put("rainDeviceId", rs.getString("rain_device_id"));
            m.put("rainDeviceName", rs.getString("rain_device_name"));
            m.put("adjustId", rs.getString("adjust_id"));
            m.put("adjustOffsetValue", rs.getObject("adjust_offset_value"));
            m.put("adjustEnabled", rs.getObject("adjust_enabled"));
            m.put("adjustRemark", rs.getString("adjust_remark"));
            return m;
        });
        return filterStations(rows, keyword, reservoirOnly);
    }

    /** 补偿配置列表（可按站点过滤） */
    public List<Map<String, Object>> adjusts(String stcd, String station, String siteId) {
        Station st = null;
        if (trim(stcd) != null || trim(station) != null || trim(siteId) != null) {
            st = resolveStation(stcd, station, siteId);
        }
        String sql = "SELECT a.id, a.site, s.zzkaec AS site_name, COALESCE(s.iofhpi, a.stcd) AS stcd, "
                + "a.device, d.name AS device_name, a.stcd AS adjust_stcd, a.offset_value, a.enabled, a.remark, "
                + "a.created_at, a.created_by, a.updated_at, a.updated_by "
                + "FROM " + ADJUST_TABLE + " a "
                + "LEFT JOIN " + SITE_TABLE + " s ON s.id = a.site "
                + "LEFT JOIN " + DEVICE_TABLE + " d ON d.id = a.device ";
        List<Map<String, Object>> rows;
        if (st != null) {
            rows = jdbc.query(sql + "WHERE a.site = ? OR a.stcd = ? OR s.iofhpi = ? "
                            + "ORDER BY a.updated_at DESC NULLS LAST, a.id",
                    new Object[]{st.id, st.stcd, st.stcd}, (rs, i) -> mapAdjustRow(rs));
        } else {
            rows = jdbc.query(sql + "ORDER BY a.updated_at DESC NULLS LAST, a.id", (rs, i) -> mapAdjustRow(rs));
        }
        return rows;
    }

    // ======================== 写操作接口 ========================

    /**
     * 删除窗口内假雨量（软删），可选配置/更新补偿并修正窗口后的已入库行。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> deleteWindow(Map<String, Object> body) {
        if (body == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        Station st = resolveStation(str(body, "stcd"), str(body, "station"),
                firstNonBlank(str(body, "siteId"), str(body, "site")));
        LocalDateTime start = parseTimeReq(body.get("startTime"), "startTime");
        LocalDateTime end = parseTimeReq(body.get("endTime"), "endTime");
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("startTime 不能晚于 endTime");
        }
        if (java.time.Duration.between(start, end).compareTo(java.time.Duration.ofDays(31)) > 0) {
            throw new IllegalArgumentException("单次删除窗口不得超过 31 天");
        }
        BigDecimal bias = parseBias(body.get("deviceBias"), false);
        if (bias == null && body.containsKey("adjustValue")) {
            bias = parseBias(body.get("adjustValue"), false);
        }
        boolean fixAfter = boolVal(body.get("fixAfter"), false);
        if (fixAfter && (bias == null || bias.signum() == 0)) {
            throw new IllegalArgumentException("fixAfter=true 时需要提供非 0 的 deviceBias");
        }
        boolean dryRun = boolVal(body.get("dryRun"), false);
        if (!dryRun && !boolVal(body.get("confirm"), false)) {
            throw new IllegalArgumentException("正式执行需传 confirm=true（建议先传 dryRun=true 预演）");
        }
        String operator = normalizeOperator(body.get("operator"));
        String remark = normalizeRemark(str(body, "remark"));
        String deviceBiasReason = trim(str(body, "remark"));

        List<Map<String, Object>> windowRows = queryRainRows(st.stcd, start, end, null, null, true);
        List<Map<String, Object>> activeRows = new ArrayList<>();
        List<Map<String, Object>> alreadyDeletedRows = new ArrayList<>();
        for (Map<String, Object> row : windowRows) {
            if (Boolean.TRUE.equals(row.get("deleted"))) {
                alreadyDeletedRows.add(row);
            } else {
                activeRows.add(row);
            }
        }
        String indicatorBefore = readIndicator(st.id);
        Map<String, Object> adjustBefore = findAdjustByStation(st);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("stcd", st.stcd);
        out.put("stationName", st.name);
        out.put("siteId", st.id);
        out.put("startTime", fmtTimeObj(start));
        out.put("endTime", fmtTimeObj(end));
        out.put("windowRowsCount", windowRows.size());
        out.put("activeCount", activeRows.size());
        out.put("alreadyDeletedCount", alreadyDeletedRows.size());
        out.put("activeRows", activeRows);
        out.put("alreadyDeletedRows", alreadyDeletedRows);
        out.put("adjustBefore", adjustBefore == null ? null : adjustInfo(adjustBefore));
        out.put("indicatorBefore", indicatorBefore);

        if (dryRun) {
            Map<String, Object> preview = new LinkedHashMap<>();
            preview.put("action", "preview");
            preview.put("message", "预演模式未做任何修改");
            if (bias != null) {
                preview.put("proposedDeviceBias", bias);
                preview.put("proposedOffsetValue", bias.negate());
                preview.put("proposedEnabled", bias.signum() != 0);
            }
            if (fixAfter) {
                preview.put("fixAfterRows", countLaterValidRows(st.stcd, end));
            }
            out.put("preview", preview);
            return out;
        }

        // 1. 软删窗口内未删除行
        Timestamp startTs = Timestamp.valueOf(start);
        Timestamp endTs = Timestamp.valueOf(end);
        int deletedCount = jdbc.update("UPDATE " + RAIN_TABLE
                        + " SET deleted = TRUE, deleted_at = now(), deleted_by = ? "
                        + "WHERE stcd = ? AND tm >= ? AND tm <= ? AND deleted IS NOT TRUE",
                operator, st.stcd, startTs, endTs);
        out.put("deletedCount", deletedCount);

        // 2. 补偿配置（可选）
        Map<String, Object> adjustResult = null;
        if (bias != null) {
            adjustResult = applyAdjustInternal(st, bias, null, remark, deviceBiasReason,
                    "TM=" + fmtMinTime(start) + "~" + fmtMinTime(end), operator);
        }
        out.put("adjust", adjustResult);

        // 3. 修正窗口后已入库行（可选）
        if (fixAfter) {
            Map<String, Object> fixResult = fixDypInternal(st, end, null, bias, true,
                    operator, "delete-window:" + fmtMinTime(start) + "~" + fmtMinTime(end), false);
            out.put("fixAfter", fixResult);
        }

        // 4. 站点实时雨量指标刷新
        String indicatorAfter = refreshIndicator(st, operator);
        out.put("indicatorAfter", indicatorAfter);

        // 5. 操作后窗口行状态（供直接核验）
        out.put("windowRowsAfter", queryRainRows(st.stcd, start, end, null, null, true));
        return out;
    }

    /**
     * 修正历史已入库 DYP 偏移：dyp = dyp - deviceBias，并重算 rainfall1h/3h/6h、站点指标。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> fixDyp(Map<String, Object> body) {
        if (body == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        Station st = resolveStation(str(body, "stcd"), str(body, "station"),
                firstNonBlank(str(body, "siteId"), str(body, "site")));
        LocalDateTime from = parseTimeReq(body.get("fromTime"), "fromTime");
        LocalDateTime to = parseTimeOpt(str(body, "toTime"), "toTime");
        if (to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("fromTime 不能晚于 toTime");
        }
        BigDecimal bias = parseBias(body.get("deviceBias"), true);
        if (bias.signum() == 0) {
            throw new IllegalArgumentException("deviceBias 不能为 0");
        }
        boolean recalc = boolVal(body.get("recalc"), true);
        boolean dryRun = boolVal(body.get("dryRun"), false);
        if (!dryRun && !boolVal(body.get("confirm"), false)) {
            throw new IllegalArgumentException("正式执行需传 confirm=true（建议先传 dryRun=true 预演）");
        }
        String operator = normalizeOperator(body.get("operator"));
        String reason = trim(str(body, "remark"));

        Map<String, Object> result = fixDypInternal(st, from, to, bias, recalc, operator, reason, dryRun);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("stcd", st.stcd);
        out.put("stationName", st.name);
        out.put("siteId", st.id);
        out.put("fromTime", fmtTimeObj(from));
        out.put("toTime", fmtTimeObj(to));
        out.put("deviceBias", bias);
        out.put("recalc", recalc);
        out.putAll(result);
        return out;
    }

    /**
     * 仅维护补偿配置（设备复位时传 deviceBias=0 停用；调整偏移值传新的 deviceBias）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> adjustConfig(Map<String, Object> body) {
        if (body == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        Station st = resolveStation(str(body, "stcd"), str(body, "station"),
                firstNonBlank(str(body, "siteId"), str(body, "site")));
        BigDecimal bias = parseBias(body.get("deviceBias"), false);
        if (bias == null && body.containsKey("adjustValue")) {
            bias = parseBias(body.get("adjustValue"), false);
        }
        Boolean enabledReq = parseBoolObj(body.get("enabled"));
        if (bias == null && enabledReq == null) {
            throw new IllegalArgumentException("至少提供 deviceBias 或 enabled 之一");
        }
        boolean dryRun = boolVal(body.get("dryRun"), false);
        if (!dryRun && !boolVal(body.get("confirm"), false)) {
            throw new IllegalArgumentException("正式执行需传 confirm=true（建议先传 dryRun=true 预演）");
        }
        String operator = normalizeOperator(body.get("operator"));
        String remark = normalizeRemark(str(body, "remark"));
        String reason = trim(str(body, "remark"));

        Map<String, Object> before = findAdjustByStation(st);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("stcd", st.stcd);
        out.put("stationName", st.name);
        out.put("adjustBefore", before == null ? null : adjustInfo(before));
        if (dryRun) {
            Map<String, Object> preview = new LinkedHashMap<>();
            if (bias != null) {
                preview.put("proposedOffsetValue", bias.negate());
                preview.put("proposedEnabled", bias.signum() != 0 || (enabledReq != null && enabledReq));
            }
            if (enabledReq != null) {
                preview.put("proposedEnabled", enabledReq);
            }
            out.put("preview", preview);
            return out;
        }
        Map<String, Object> result = applyAdjustInternal(st, bias, enabledReq, remark, reason, null, operator);
        out.put("adjust", result);
        out.put("indicatorAfter", readIndicator(st.id));
        return out;
    }

    /** 恢复一行被软删的雨量数据（按 tm 精确匹配），并刷新站点指标 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> restore(Map<String, Object> body) {
        if (body == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        Station st = resolveStation(str(body, "stcd"), str(body, "station"),
                firstNonBlank(str(body, "siteId"), str(body, "site")));
        LocalDateTime tm = parseTimeReq(body.get("tm"), "tm");
        boolean dryRun = boolVal(body.get("dryRun"), false);
        if (!dryRun && !boolVal(body.get("confirm"), false)) {
            throw new IllegalArgumentException("正式执行需传 confirm=true（建议先传 dryRun=true 预演）");
        }
        String operator = normalizeOperator(body.get("operator"));
        List<Map<String, Object>> rows = queryRainRows(st.stcd, tm, tm, null, null, true);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("未找到对应雨量行：stcd=" + st.stcd + ", tm=" + fmtTimeObj(tm));
        }
        Map<String, Object> row = rows.get(0);
        if (!Boolean.TRUE.equals(row.get("deleted"))) {
            throw new IllegalArgumentException("该行当前未处于软删状态，无需恢复：tm=" + fmtTimeObj(tm));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("stcd", st.stcd);
        out.put("stationName", st.name);
        out.put("rowBefore", row);
        if (dryRun) {
            out.put("message", "预演模式未做任何修改");
            return out;
        }
        int n = jdbc.update("UPDATE " + RAIN_TABLE
                        + " SET deleted = FALSE, deleted_at = now(), deleted_by = ? "
                        + "WHERE stcd = ? AND tm = ? AND deleted IS TRUE",
                operator, st.stcd, Timestamp.valueOf(tm));
        out.put("restoredCount", n);
        out.put("indicatorAfter", refreshIndicator(st, operator));
        out.put("rowAfter", queryRainRows(st.stcd, tm, tm, null, null, true).stream().findFirst().orElse(null));
        return out;
    }

    // ======================== 内部实现 ========================

    private Map<String, Object> fixDypInternal(Station st, LocalDateTime from, LocalDateTime to,
                                               BigDecimal bias, boolean recalc, String operator,
                                               String reason, boolean dryRun) {
        LocalDateTime effectiveTo = to != null ? to : LocalDateTime.now();
        List<Map<String, Object>> rangeRows = queryRainRows(st.stcd, from, effectiveTo, null, null, false);
        List<Map<String, Object>> validRows = new ArrayList<>();
        int skipped = 0;
        for (Map<String, Object> row : rangeRows) {
            Double dyp = toDouble(row.get("dyp"));
            if (dyp == null || dyp <= 0 || dyp == SENSOR_COMM_ERR) {
                skipped++;
                continue;
            }
            validRows.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rangeRowsCount", rangeRows.size());
        result.put("skippedRowsCount", skipped);
        result.put("affectedCount", validRows.size());
        if (dryRun) {
            List<Map<String, Object>> sample = new ArrayList<>();
            for (int i = 0; i < validRows.size() && i < 200; i++) {
                Map<String, Object> r = validRows.get(i);
                Double dyp = toDouble(r.get("dyp"));
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("tm", r.get("tm"));
                s.put("dypBefore", dyp);
                s.put("dypAfter", roundDouble(dyp - bias.doubleValue()));
                sample.add(s);
            }
            result.put("sample", sample);
            return result;
        }
        // 防御：调减后不得 <=0（设备可能已复位/偏差值填错）
        for (Map<String, Object> row : validRows) {
            Double dyp = toDouble(row.get("dyp"));
            double after = dyp - bias.doubleValue();
            if (bias.signum() > 0 && after <= 0) {
                throw new IllegalArgumentException("DYP 调减后≤0（疑似设备已复位或 deviceBias 过大），已中止：tm="
                        + row.get("tm") + ", dyp=" + dyp + ", deviceBias=" + bias.toPlainString());
            }
        }
        int updated;
        if (to != null) {
            updated = jdbc.update("UPDATE " + RAIN_TABLE
                            + " SET dyp = dyp - ?, updated_at = now(), updated_by = ? "
                            + "WHERE stcd = ? AND deleted IS NOT TRUE AND dyp IS NOT NULL AND dyp > 0 AND dyp <> ? "
                            + "AND tm >= ? AND tm <= ?",
                    bias.doubleValue(), operator, st.stcd, SENSOR_COMM_ERR,
                    Timestamp.valueOf(from), Timestamp.valueOf(to));
        } else {
            updated = jdbc.update("UPDATE " + RAIN_TABLE
                            + " SET dyp = dyp - ?, updated_at = now(), updated_by = ? "
                            + "WHERE stcd = ? AND deleted IS NOT TRUE AND dyp IS NOT NULL AND dyp > 0 AND dyp <> ? "
                            + "AND tm >= ?",
                    bias.doubleValue(), operator, st.stcd, SENSOR_COMM_ERR, Timestamp.valueOf(from));
        }
        result.put("updatedCount", updated);
        if (recalc) {
            LocalDateTime recalcTo = effectiveTo.plusHours(12);
            int recalcCount = recalcRainfall(st.stcd, from, recalcTo, operator);
            result.put("recalcFrom", fmtTimeObj(from));
            result.put("recalcTo", fmtTimeObj(recalcTo));
            result.put("recalcCount", recalcCount);
        }
        result.put("indicatorAfter", refreshIndicator(st, operator));
        result.put("reason", reason);
        // 返回受影响范围前 200 行修正后快照
        List<Map<String, Object>> afterRows = queryRainRows(st.stcd, from, effectiveTo, null, 200, false);
        result.put("rowsAfter", afterRows);
        return result;
    }

    private int countLaterValidRows(String stcd, LocalDateTime afterExclusive) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + RAIN_TABLE
                        + " WHERE stcd = ? AND tm > ? AND deleted IS NOT TRUE "
                        + "AND dyp IS NOT NULL AND dyp > 0 AND dyp <> ?",
                Integer.class, stcd, Timestamp.valueOf(afterExclusive), SENSOR_COMM_ERR);
        return n == null ? 0 : n;
    }

    private Map<String, Object> applyAdjustInternal(Station st, BigDecimal bias, Boolean enabledReq,
                                                    String remark, String reasonText, String tmSuffix, String operator) {
        Map<String, Object> existing = findAdjustByStation(st);
        Map<String, Object> rainDevice = findRainDevice(st.id);
        if (existing == null && rainDevice == null) {
            throw new IllegalArgumentException("站点未登记雨量设备，无法配置补偿：stcd=" + st.stcd);
        }
        String deviceId = existing != null ? (String) existing.get("device") : (String) rainDevice.get("id");
        String siteId = existing != null ? (String) existing.get("site") : st.id;
        String deviceName = rainDevice != null ? (String) rainDevice.get("name") : deviceId;

        Map<String, Object> out = new LinkedHashMap<>();
        boolean disableOnly = bias != null && bias.signum() == 0;
        if (disableOnly && Boolean.TRUE.equals(enabledReq)) {
            throw new IllegalArgumentException("deviceBias=0 表示停用补偿，不能同时 enabled=true");
        }
        if (disableOnly) {
            if (existing == null || !Boolean.TRUE.equals(existing.get("enabled"))) {
                out.put("action", "none");
                out.put("offsetValue", existing == null ? null : existing.get("offset_value"));
                out.put("enabled", existing == null ? null : existing.get("enabled"));
                out.put("deviceName", deviceName);
                out.put("message", "该设备无启用中的补偿配置，未变更");
                return out;
            }
            String newRemark = remark != null ? remark
                    : appendRemark(strVal(existing.get("remark")), "随数据删除停用补偿" + (tmSuffix == null ? "" : "（" + tmSuffix + "）"));
            jdbc.update("UPDATE " + ADJUST_TABLE
                            + " SET enabled = FALSE, remark = ?, updated_at = now(), updated_by = ? WHERE id = ?",
                    newRemark, operator, existing.get("id"));
            Map<String, Object> after = findAdjustByStation(st);
            out.put("action", "disabled");
            out.put("offsetValue", after == null ? null : after.get("offset_value"));
            out.put("enabled", false);
            out.put("deviceName", deviceName);
            out.put("message", "设备补偿已停用（设备复位场景）");
            return out;
        }

        BigDecimal targetOffset;
        boolean targetEnabled;
        if (bias != null) {
            targetOffset = bias.negate();
            targetEnabled = enabledReq != null ? enabledReq : true;
            if (bias.signum() == 0 && Boolean.TRUE.equals(enabledReq)) {
                throw new IllegalArgumentException("deviceBias=0 表示停用补偿，不能同时 enabled=true");
            }
        } else {
            if (existing == null) {
                throw new IllegalArgumentException("该设备暂无补偿配置，需提供 deviceBias 新建");
            }
            targetOffset = (BigDecimal) existing.get("offset_value");
            if (targetOffset == null) {
                throw new IllegalArgumentException("现有补偿配置 offset_value 为空，需提供 deviceBias");
            }
            targetEnabled = enabledReq != null ? enabledReq : Boolean.TRUE.equals(existing.get("enabled"));
        }
        targetOffset = targetOffset.setScale(2, RoundingMode.HALF_UP);
        if (targetOffset.abs().compareTo(OFFSET_LIMIT) > 0) {
            throw new IllegalArgumentException("补偿值超出范围：±" + OFFSET_LIMIT);
        }

        if (existing == null) {
            String id = "ra" + st.stcd;
            Integer idCount = jdbc.queryForObject("SELECT COUNT(*) FROM " + ADJUST_TABLE + " WHERE id = ?",
                    Integer.class, id);
            if (idCount != null && idCount > 0) {
                id = id + "-" + Long.toString(System.currentTimeMillis(), 36);
            }
            String newRemark = remark != null ? remark : buildDefaultRemark(bias, tmSuffix);
            jdbc.update("INSERT INTO " + ADJUST_TABLE
                            + " (id, corp_code, site, device, stcd, offset_value, enabled, remark, "
                            + "  created_at, created_by, updated_at, updated_by) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), ?, now(), ?)",
                    id, corpCode, siteId, deviceId, st.stcd, targetOffset, targetEnabled,
                    newRemark, operator, operator);
            out.put("action", "created");
            out.put("id", id);
            out.put("message", "已新建补偿配置，mq 5 分钟内自动生效");
        } else {
            String newRemark;
            if (remark != null) {
                newRemark = remark;
            } else if (strVal(existing.get("remark")) != null) {
                newRemark = strVal(existing.get("remark"));
            } else {
                newRemark = buildDefaultRemark(bias, tmSuffix);
            }
            jdbc.update("UPDATE " + ADJUST_TABLE
                            + " SET offset_value = ?, enabled = ?, remark = ?, updated_at = now(), updated_by = ? "
                            + "WHERE id = ?",
                    targetOffset, targetEnabled, newRemark, operator, existing.get("id"));
            out.put("action", "updated");
            out.put("id", existing.get("id"));
            out.put("message", "已更新补偿配置，mq 5 分钟内自动生效");
        }
        out.put("offsetValue", targetOffset);
        out.put("enabled", targetEnabled);
        out.put("deviceName", deviceName);
        Map<String, Object> afterRow = findAdjustByStation(st);
        out.put("remark", afterRow != null ? afterRow.get("remark") : (remark != null ? remark : buildDefaultRemark(bias, tmSuffix)));
        return out;
    }

    private String buildDefaultRemark(BigDecimal bias, String tmSuffix) {
        String biasText = bias == null ? "0" : bias.setScale(2, RoundingMode.HALF_UP).toPlainString();
        String base = "站端调试偏移 " + (bias != null && bias.signum() > 0 ? "+" : "") + biasText + "mm"
                + (tmSuffix == null ? "" : "（" + tmSuffix + "）")
                + "；删除该时段调试行后，对后续入库 DYP 调减 " + biasText + "mm；设备复位后需停用或调整本补偿";
        return truncateRemark(base);
    }

    /**
     * 按 mq computeRainfall / queryPreviousDyp 同口径重算 rainfall1h/3h/6h。
     * 前值窗口：[tm-2h, tm-1h]、[tm-6h, tm-3h]、[tm-12h, tm-6h]，未删且 dyp 有效，取最近一条。
     */
    private int recalcRainfall(String stcd, LocalDateTime fromInclusive, LocalDateTime toInclusive, String operator) {
        String prev1 = prevDypSubquery("2 hours", "1 hour");
        String prev3 = prevDypSubquery("6 hours", "3 hours");
        String prev6 = prevDypSubquery("12 hours", "6 hours");
        String sql = "UPDATE " + RAIN_TABLE + " r SET "
                + "rainfall1h = CASE WHEN s.d1 IS NOT NULL AND s.d1 >= 0 AND s.d1 <= 500 THEN s.d1 ELSE NULL END, "
                + "rainfall3h = CASE WHEN s.d3 IS NOT NULL AND s.d3 >= 0 AND s.d3 <= 1500 THEN s.d3 ELSE NULL END, "
                + "rainfall6h = CASE WHEN s.d6 IS NOT NULL AND s.d6 >= 0 AND s.d6 <= 3000 THEN s.d6 ELSE NULL END, "
                + "updated_at = now(), updated_by = ? "
                + "FROM (SELECT r2.id, "
                + "  r2.dyp - (" + prev1 + ") AS d1, "
                + "  r2.dyp - (" + prev3 + ") AS d3, "
                + "  r2.dyp - (" + prev6 + ") AS d6 "
                + "  FROM " + RAIN_TABLE + " r2 "
                + "  WHERE r2.stcd = ? AND r2.deleted IS NOT TRUE AND r2.tm >= ? AND r2.tm <= ? "
                + "    AND r2.dyp IS NOT NULL AND r2.dyp > 0 AND r2.dyp <> " + (long) SENSOR_COMM_ERR + ") s "
                + "WHERE r.id = s.id AND r.stcd = ? AND r.deleted IS NOT TRUE";
        return jdbc.update(sql, operator, stcd, Timestamp.valueOf(fromInclusive), Timestamp.valueOf(toInclusive), stcd);
    }

    private String prevDypSubquery(String lookback, String offset) {
        return "SELECT p.dyp FROM " + RAIN_TABLE + " p "
                + "WHERE p.stcd = r2.stcd AND (r2.device IS NULL OR p.device = r2.device) "
                + "AND p.deleted IS NOT TRUE AND p.dyp IS NOT NULL AND p.dyp > 0 AND p.dyp <> " + (long) SENSOR_COMM_ERR + " "
                + "AND p.tm >= r2.tm - interval '" + lookback + "' AND p.tm <= r2.tm - interval '" + offset + "' "
                + "ORDER BY p.tm DESC LIMIT 1";
    }

    /** 与 mq updateSiteCoreIndicator/computeCurrentRainfall 同口径刷新站点 ijzsby1 */
    private String refreshIndicator(Station st, String operator) {
        String value = computeIndicatorValue(st.stcd);
        if (value == null) {
            return readIndicator(st.id);
        }
        jdbc.update("UPDATE " + SITE_TABLE + " SET ijzsby1 = ? WHERE id = ?", value, st.id);
        return value;
    }

    private String computeIndicatorValue(String stcd) {
        LocalDateTime now = LocalDateTime.now();
        List<Double> latestRows = jdbc.query("SELECT dyp FROM " + RAIN_TABLE
                        + " WHERE stcd = ? AND deleted IS NOT TRUE ORDER BY tm DESC, id DESC LIMIT 1",
                (rs, i) -> {
                    double v = rs.getDouble("dyp");
                    return rs.wasNull() ? null : v;
                }, stcd);
        if (latestRows.isEmpty() || latestRows.get(0) == null) {
            return null;
        }
        double dyp = latestRows.get(0);
        if (dyp <= 0 || dyp == SENSOR_COMM_ERR) {
            return null;
        }
        LocalDateTime today8 = now.toLocalDate().atTime(8, 0);
        LocalDateTime hydroBase = now.isBefore(today8) ? today8.minusDays(1) : today8;
        List<Double> baseRows = jdbc.query("SELECT dyp FROM " + RAIN_TABLE
                        + " WHERE stcd = ? AND tm <= ? AND deleted IS NOT TRUE ORDER BY tm DESC, id DESC LIMIT 1",
                (rs, i) -> {
                    double v = rs.getDouble("dyp");
                    return rs.wasNull() ? null : v;
                }, stcd, Timestamp.valueOf(hydroBase));
        if (baseRows.isEmpty() || baseRows.get(0) == null) {
            return null;
        }
        double base = baseRows.get(0);
        if (base <= 0 || base == SENSOR_COMM_ERR) {
            return null;
        }
        double cur = dyp - base;
        if (cur < 0) {
            cur = 0;
        }
        if (cur > 5000) {
            return null;
        }
        return String.format(Locale.US, "%.2f", cur);
    }

    private String readIndicator(String siteId) {
        List<String> vals = jdbc.query("SELECT ijzsby1 FROM " + SITE_TABLE + " WHERE id = ?",
                (rs, i) -> rs.getString("ijzsby1"), siteId);
        return vals.isEmpty() ? null : vals.get(0);
    }

    private List<Map<String, Object>> queryRainRows(String stcd, LocalDateTime from, LocalDateTime to,
                                                    String order, Integer limit, boolean includeDeleted) {
        StringBuilder sql = new StringBuilder("SELECT id, tm, dyp, drp, pdr, intv, rainfall1h, rainfall3h, rainfall6h, "
                + "deleted, deleted_at, deleted_by, created_at, updated_at, updated_by, site, device, stcd "
                + "FROM " + RAIN_TABLE + " WHERE stcd = ? ");
        List<Object> args = new ArrayList<>();
        args.add(stcd);
        if (from != null) {
            sql.append("AND tm >= ? ");
            args.add(Timestamp.valueOf(from));
        }
        if (to != null) {
            sql.append("AND tm <= ? ");
            args.add(Timestamp.valueOf(to));
        }
        if (!includeDeleted) {
            sql.append("AND deleted IS NOT TRUE ");
        }
        sql.append("ORDER BY tm ").append("DESC".equalsIgnoreCase(order) ? "DESC" : "ASC").append(", id ASC ");
        if (limit != null) {
            sql.append("LIMIT ?");
            args.add(limit);
        }
        return jdbc.query(sql.toString(), args.toArray(), (rs, i) -> mapRainRow(rs));
    }

    private Map<String, Object> mapRainRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("tm", fmtTimeObj(rs.getObject("tm")));
        m.put("dyp", rs.getObject("dyp"));
        m.put("drp", rs.getObject("drp"));
        m.put("pdr", rs.getObject("pdr"));
        m.put("intv", rs.getObject("intv"));
        m.put("rainfall1h", rs.getObject("rainfall1h"));
        m.put("rainfall3h", rs.getObject("rainfall3h"));
        m.put("rainfall6h", rs.getObject("rainfall6h"));
        m.put("deleted", rs.getObject("deleted"));
        m.put("deletedAt", fmtTimeObj(rs.getObject("deleted_at")));
        m.put("deletedBy", rs.getString("deleted_by"));
        m.put("createdAt", fmtTimeObj(rs.getObject("created_at")));
        m.put("updatedAt", fmtTimeObj(rs.getObject("updated_at")));
        m.put("updatedBy", rs.getString("updated_by"));
        m.put("site", rs.getString("site"));
        m.put("device", rs.getString("device"));
        m.put("stcd", rs.getString("stcd"));
        return m;
    }

    private Map<String, Object> mapAdjustRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("site", rs.getString("site"));
        m.put("siteName", rs.getString("site_name"));
        m.put("stcd", rs.getString("stcd"));
        m.put("device", rs.getString("device"));
        m.put("deviceName", rs.getString("device_name"));
        m.put("offsetValue", rs.getObject("offset_value"));
        m.put("enabled", rs.getObject("enabled"));
        m.put("remark", rs.getString("remark"));
        m.put("createdAt", fmtTimeObj(rs.getObject("created_at")));
        m.put("createdBy", rs.getString("created_by"));
        m.put("updatedAt", fmtTimeObj(rs.getObject("updated_at")));
        m.put("updatedBy", rs.getString("updated_by"));
        return m;
    }

    private Map<String, Object> adjustInfo(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("site", row.get("site"));
        m.put("device", row.get("device"));
        m.put("stcd", row.get("stcd"));
        m.put("offsetValue", row.get("offset_value"));
        m.put("enabled", row.get("enabled"));
        m.put("remark", row.get("remark"));
        m.put("updatedAt", fmtTimeObj(row.get("updated_at")));
        m.put("updatedBy", row.get("updated_by"));
        return m;
    }

    private Map<String, Object> findAdjustByStation(Station st) {
        Map<String, Object> dev = findRainDevice(st.id);
        List<Map<String, Object>> rows;
        if (dev != null) {
            rows = jdbc.query("SELECT id, site, device, stcd, offset_value, enabled, remark, created_at, created_by, updated_at, updated_by "
                    + "FROM " + ADJUST_TABLE + " WHERE device = ? LIMIT 1", (rs, i) -> rawAdjust(rs), dev.get("id"));
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
        }
        rows = jdbc.query("SELECT id, site, device, stcd, offset_value, enabled, remark, created_at, created_by, updated_at, updated_by "
                + "FROM " + ADJUST_TABLE + " WHERE site = ? ORDER BY updated_at DESC NULLS LAST LIMIT 1",
                (rs, i) -> rawAdjust(rs), st.id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> rawAdjust(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("site", rs.getString("site"));
        m.put("device", rs.getString("device"));
        m.put("stcd", rs.getString("stcd"));
        m.put("offset_value", rs.getObject("offset_value"));
        m.put("enabled", rs.getObject("enabled"));
        m.put("remark", rs.getString("remark"));
        m.put("created_at", rs.getObject("created_at"));
        m.put("created_by", rs.getString("created_by"));
        m.put("updated_at", rs.getObject("updated_at"));
        m.put("updated_by", rs.getString("updated_by"));
        return m;
    }

    private Map<String, Object> findRainDevice(String siteId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT id, name, code, status FROM " + DEVICE_TABLE
                        + " WHERE site = ? AND type LIKE '%#2#%' "
                        + "ORDER BY CASE WHEN name LIKE '%雨量%' THEN 0 ELSE 1 END, name LIMIT 1",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("name", rs.getString("name"));
                    m.put("code", rs.getString("code"));
                    m.put("status", rs.getString("status"));
                    return m;
                }, siteId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Station resolveStation(String stcd, String stationName, String siteId) {
        String sid = trim(siteId);
        String code = trim(stcd);
        String name = trim(stationName);
        List<Map<String, Object>> rows;
        if (sid != null) {
            rows = queryStations("WHERE id = ?", sid);
        } else if (code != null) {
            rows = queryStations("WHERE iofhpi = ?", code);
        } else if (name != null) {
            rows = queryStations("WHERE zzkaec = ?", name);
            if (rows.isEmpty()) {
                rows = queryStations("WHERE zzkaec LIKE ?", "%" + name + "%");
                if (rows.size() > 1) {
                    StringBuilder names = new StringBuilder();
                    for (Map<String, Object> r : rows) {
                        if (names.length() > 0) {
                            names.append("、");
                        }
                        names.append(r.get("name")).append("(").append(r.get("stcd")).append(")");
                    }
                    throw new IllegalArgumentException("站名匹配到多个站点，请用 stcd 指定：" + names);
                }
            }
        } else {
            throw new IllegalArgumentException("需提供 stcd、station（站名）或 siteId 之一");
        }
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("站点不存在：" + (sid != null ? sid : (code != null ? code : name)));
        }
        Map<String, Object> r = rows.get(0);
        return new Station((String) r.get("id"), (String) r.get("name"), (String) r.get("stcd"),
                (String) r.get("siteType"), (String) r.get("indicator"));
    }

    private List<Map<String, Object>> queryStations(String where, Object arg) {
        String sql = "SELECT id, zzkaec, iofhpi, epjutj, ijzsby1 FROM " + SITE_TABLE + " " + where + " LIMIT 10";
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("zzkaec"));
            m.put("stcd", rs.getString("iofhpi"));
            m.put("siteType", rs.getString("epjutj"));
            m.put("indicator", rs.getString("ijzsby1"));
            return m;
        }, arg);
    }

    private Map<String, Object> stationInfo(Station st) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("siteId", st.id);
        m.put("stationName", st.name);
        m.put("stcd", st.stcd);
        m.put("siteType", st.siteType);
        m.put("indicator", st.indicator);
        return m;
    }

    private List<Map<String, Object>> filterStations(List<Map<String, Object>> rows, String keyword, boolean reservoirOnly) {
        String kw = trim(keyword);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String stcd = str(row, "stcd");
            if (reservoirOnly && (stcd == null || !stcd.startsWith("32064000"))) {
                continue;
            }
            if (kw != null) {
                String siteName = str(row, "siteName");
                String devName = str(row, "rainDeviceName");
                boolean hit = (stcd != null && stcd.contains(kw))
                        || (siteName != null && siteName.contains(kw))
                        || (devName != null && devName.contains(kw));
                if (!hit) {
                    continue;
                }
            }
            out.add(row);
        }
        return out;
    }

    // ======================== 解析 / 格式化工具 ========================

    private static final class Station {
        final String id;
        final String name;
        final String stcd;
        final String siteType;
        final String indicator;

        Station(String id, String name, String stcd, String siteType, String indicator) {
            this.id = id;
            this.name = name;
            this.stcd = stcd;
            this.siteType = siteType;
            this.indicator = indicator;
        }
    }

    private LocalDateTime parseTimeReq(Object value, String field) {
        if (value == null || String.valueOf(value).trim().isEmpty()) {
            throw new IllegalArgumentException(field + " 必填");
        }
        return parseTime(String.valueOf(value), field);
    }

    private LocalDateTime parseTimeOpt(String value, String field) {
        String s = trim(value);
        return s == null ? null : parseTime(s, field);
    }

    private LocalDateTime parseTime(String raw, String field) {
        String s = raw == null ? "" : raw.trim().replace('T', ' ');
        if (s.endsWith("Z")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.length() > 19) {
            s = s.substring(0, 19);
        }
        String[] patterns = {"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd"};
        for (String p : patterns) {
            try {
                if ("yyyy-MM-dd".equals(p)) {
                    return LocalDate.parse(s, DateTimeFormatter.ofPattern(p)).atStartOfDay();
                }
                return LocalDateTime.parse(s, DateTimeFormatter.ofPattern(p));
            } catch (DateTimeParseException ignore) {
                // try next
            }
        }
        throw new IllegalArgumentException(field + " 时间格式不正确（需 yyyy-MM-dd HH:mm:ss）：" + raw);
    }

    private BigDecimal parseBias(Object value, boolean required) {
        String s = value == null ? null : String.valueOf(value).trim();
        if (s == null || s.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("deviceBias 必填（正数=设备 DYP 虚增；补偿 offset_value=-deviceBias）");
            }
            return null;
        }
        BigDecimal v;
        try {
            v = new BigDecimal(s).setScale(2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            throw new IllegalArgumentException("deviceBias 数值格式不正确：" + value);
        }
        if (v.abs().compareTo(OFFSET_LIMIT) > 0) {
            throw new IllegalArgumentException("deviceBias 超出范围：±" + OFFSET_LIMIT);
        }
        return v;
    }

    private Boolean parseBoolObj(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return null;
        }
        if ("true".equalsIgnoreCase(s) || "1".equals(s) || "yes".equalsIgnoreCase(s)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(s) || "0".equals(s) || "no".equalsIgnoreCase(s)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("布尔参数格式不正确：" + value);
    }

    private boolean boolVal(Object value, boolean defaultValue) {
        Boolean b = parseBoolObj(value);
        return b == null ? defaultValue : b;
    }

    private String normalizeOperator(Object value) {
        String op = value == null ? null : String.valueOf(value).trim();
        if (op == null || op.isEmpty()) {
            return "DATA_FIX";
        }
        if (op.length() > 64) {
            throw new IllegalArgumentException("operator 过长（最多 64 字符）");
        }
        return op;
    }

    private String normalizeRemark(String value) {
        String s = trim(value);
        if (s == null) {
            return null;
        }
        if (s.length() > REMARK_MAX) {
            throw new IllegalArgumentException("remark 最长 " + REMARK_MAX + " 字符");
        }
        return s;
    }

    private static String appendRemark(String old, String suffix) {
        String base = trim(old);
        String text = base == null ? suffix : base + "；" + suffix;
        return truncateRemark(text);
    }

    private static String truncateRemark(String text) {
        if (text == null) {
            return null;
        }
        return text.length() > REMARK_MAX ? text.substring(0, REMARK_MAX) : text;
    }

    private static String str(Map<String, Object> m, String key) {
        if (m == null) {
            return null;
        }
        Object v = m.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static String firstNonBlank(String a, String b) {
        return trim(a) != null ? trim(a) : trim(b);
    }

    private static String strVal(Object v) {
        if (v == null) {
            return null;
        }
        return trim(String.valueOf(v));
    }

    private static String trim(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static int normalizeLimit(Integer limit, int def, int max) {
        if (limit == null || limit < 1) {
            return def;
        }
        return Math.min(limit, max);
    }

    private static Double toDouble(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (Exception e) {
            return null;
        }
    }

    private static double roundDouble(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static String fmtTimeObj(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp) {
            return ((Timestamp) v).toLocalDateTime().format(TS_FMT);
        }
        if (v instanceof LocalDateTime) {
            return ((LocalDateTime) v).format(TS_FMT);
        }
        if (v instanceof OffsetDateTime) {
            return ((OffsetDateTime) v).toLocalDateTime().format(TS_FMT);
        }
        String s = String.valueOf(v).replace('T', ' ').trim();
        if (s.endsWith("Z")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.length() > 19) {
            s = s.substring(0, 19);
        }
        return s;
    }

    private static String fmtMinTime(LocalDateTime t) {
        return t == null ? null : DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(t);
    }
}
