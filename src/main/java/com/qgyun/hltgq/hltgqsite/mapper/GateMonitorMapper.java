package com.qgyun.hltgq.hltgqsite.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qgyun.hltgq.hltgqsite.entity.GateMonitor;
import com.qgyun.hltgq.hltgqsite.vo.GateDeviceVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface GateMonitorMapper extends BaseMapper<GateMonitor> {

    /**
     * 有闸门数据的站点列表（关联站点表获取名称、站点编号与经纬度，仅保留监测类型含闸门 #4# 的站点）
     * <p>站点编号取站点档案 iofhpi（闸门表自身 stcd 列仅部分站点有值，不作为站码来源）；
     * 经纬度取站点档案 bviiio_x / bviiio_y（坐标与站名、编号同为站点级字段，
     * 不参与 DISTINCT 去重，不改变返回行数）。
     */
    @Select("SELECT DISTINCT g.site, s.zzkaec AS site_name, s.iofhpi AS stcd, " +
            "s.bviiio_x AS lon, s.bviiio_y AS lat " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "INNER JOIN \"qixiao-apaas\".\"t_auto_hltgq_5nw74_vnqqef\" s ON g.site = s.id " +
            "WHERE s.epjutj LIKE '%#4#%' " +
            "ORDER BY s.zzkaec")
    @Results({
            @Result(column = "site", property = "site"),
            @Result(column = "site_name", property = "siteName"),
            @Result(column = "stcd", property = "stcd"),
            @Result(column = "lon", property = "lon"),
            @Result(column = "lat", property = "lat")
    })
    List<GateMonitor> selectGateSites();

    /**
     * 指定站点的闸孔列表
     */
    @Select("SELECT DISTINCT CASE WHEN gate_no = '0' THEN '1' ELSE gate_no END AS gate_no " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" " +
            "WHERE site = #{siteId} ORDER BY gate_no")
    List<String> selectGatesBySite(@Param("siteId") String siteId);

    /**
     * 指定站点的闸孔设备列表（设备名称、ID、闸孔编号）
     */
    @Select("SELECT DISTINCT ON (g.gate_no) g.id, " +
            "CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END AS gate_no, " +
            "CONCAT(s.zzkaec, CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END, '#') AS device_name " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "INNER JOIN \"qixiao-apaas\".\"t_auto_hltgq_5nw74_vnqqef\" s ON g.site = s.id " +
            "WHERE g.site = #{siteId} " +
            "ORDER BY g.gate_no, g.tm DESC")
    @Results({
            @Result(column = "id", property = "id"),
            @Result(column = "gate_no", property = "gateNo"),
            @Result(column = "device_name", property = "deviceName")
    })
    List<GateDeviceVO> selectDevicesBySite(@Param("siteId") String siteId);

    /**
     * 按站点 + 可选多闸孔查询，按小时聚合（AVG）
     *
     * @param siteId    站点 UUID
     * @param gateNos   闸孔编号列表，null/空 → 全部
     * @param startTime 开始时间 yyyy-MM-dd HH:mm:ss
     * @param endTime   结束时间 yyyy-MM-dd HH:mm:ss
     */
    @Select("<script>" +
            "SELECT " +
            "date_trunc('hour', g.tm) AS tm, " +
            "g.site, " +
            "CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END AS gate_no, " +
            "TRUNC(AVG(g.open_degree) FILTER (WHERE g.open_degree NOT IN (-999, -9991)), 2) AS open_degree, " +
            "TRUNC(AVG(g.up_z) FILTER (WHERE g.up_z NOT IN (-999, -9991)), 2) AS up_z, " +
            "TRUNC(AVG(g.down_z) FILTER (WHERE g.down_z NOT IN (-999, -9991)), 2) AS down_z, " +
            "TRUNC(fq.q, 3) AS q " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "LEFT JOIN (" +
            "  SELECT f.site, date_trunc('hour', f.tm) AS hour, AVG(f.q) FILTER (WHERE f.q NOT IN (-999, -9991)) AS q " +
            "  FROM \"qixiao-apaas\".\"t_auto_hltgq_water_wt_nfo\" f " +
            "  WHERE f.tm &gt;= #{startTime}::timestamp AND f.tm &lt;= #{endTime}::timestamp " +
            "  GROUP BY f.site, date_trunc('hour', f.tm)" +
            ") fq ON fq.site = g.site AND fq.hour = date_trunc('hour', g.tm) " +
            "WHERE g.site = #{siteId} " +
            "AND g.tm &gt;= #{startTime}::timestamp " +
            "AND g.tm &lt;= #{endTime}::timestamp " +
            "<if test='gateNos != null and gateNos.size() > 0'>" +
            "AND CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END IN " +
            "<foreach collection='gateNos' item='g2' open='(' separator=',' close=')'>#{g2}</foreach>" +
            "</if>" +
            "GROUP BY date_trunc('hour', g.tm), g.site, CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END, fq.q " +
            "ORDER BY date_trunc('hour', g.tm)" +
            "</script>")
    @Results({
            @Result(column = "tm", property = "tm"),
            @Result(column = "site", property = "site"),
            @Result(column = "gate_no", property = "gateNo"),
            @Result(column = "open_degree", property = "openDegree"),
            @Result(column = "up_z", property = "upZ"),
            @Result(column = "down_z", property = "downZ"),
            @Result(column = "q", property = "q")
    })
    List<GateMonitor> selectHourlyAggregated(@Param("siteId") String siteId,
                                              @Param("gateNos") List<String> gateNos,
                                              @Param("startTime") String startTime,
                                              @Param("endTime") String endTime);

    /**
     * 各闸孔最新一条数据（按站点 + 闸孔分组，取最新 TM）
     * <p>site 为空（全站模式）时仅返回监测类型含闸门 #4# 的站点。
     * <p>取数结构：老系统数据导入后 gate 表放大至 140 万+ 行，原 m 子查询按 (site, gate_no)
     * GROUP BY 求 MAX(tm) 需全表扫描聚合（整条 SQL ≈1.9s）；改为递归 CTE skip-scan——
     * grp 沿 (site, gate_no, tm DESC) 索引逐组枚举 (site, gate_no) 组合，mx 再按组点查
     * MAX(tm)（全站 70 余组，毫秒级），再按 (site, gate_no, tm) 关联回闸门表取整行；
     * 最外层 DISTINCT ON (site, gate_no) 兜底去重。
     * site/时间窗条件同时出现在 grp 枚举与 mx 点查两处，保证"窗口内无行的孔自然消失"
     * 与 GROUP BY 语义一致；canalIds 是站点级过滤，与每孔取 MAX(tm) 可交换，
     * 放在外层 WHERE（s.ywvyds IN）即可，避免 IN 子查询拖慢递归枚举。
     * <p>性能注意：流量取值不在本查询——Service 层按闸门表最新时刻 ±20 分钟窗口
     * 批量查询流量表（WaterFlowMapper.selectLatestInWindowBatch，VALUES + LATERAL 一次取多站）。
     * 电压 vol 用 LATERAL 按站点索引点查电压表 t_auto_hltgq_water_vol_info（电压表 site = 站点 UUID，
     * 走 (site, tm DESC) 索引取窗口内最新一条）。电压取值不能用聚合子查询再 JOIN：
     * 原写法 DISTINCT ON 子查询会被 Nested Loop 按行重复执行（全站模式 65 行 × 电压表全表扫描 ≈4s），
     * 改为每行一次索引点查后整条 SQL 降至 ≈0.4s。
     * <p>累计流量取数：fq_prev（仅指定起始时间时拼接）用 LATERAL 点查返回起始时间前最近一条
     * ttf 非空行的 ttf（走 (site, tm) 索引 LIMIT 1），供 Service 层相减计算范围累计流量。
     * <p>数据清洗：库中存在 gate_no='0' 且开度为 NULL 的采集占位行，
     * 直接映射为 '1' 会与真实闸孔 1 撞号（holes 中出现重复编号），
     * 因此先过滤该类脏行，再将 gate_no 归一化（'0'→'1'）后在子查询输出列上分组，
     * 同一站点同一归一化编号仅保留最新一条。
     *
     * @param startTime 起始时间（含），null 表示不限制
     * @param endTime   截止时间（含），null 表示不限制
     */
    @Select("<script>" +
            "WITH RECURSIVE grp AS ( " +
            "  (SELECT g.site, g.gate_no FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "   WHERE NOT (g.gate_no = '0' AND g.open_degree IS NULL) " +
            "   <if test='site != null and site != \"\"'>AND g.site = #{site} </if>" +
            "   <if test='startTime != null'>AND g.tm &gt;= #{startTime} </if>" +
            "   <if test='endTime != null'>AND g.tm &lt;= #{endTime} </if>" +
            "   ORDER BY g.site, g.gate_no LIMIT 1) " +
            "  UNION ALL " +
            "  SELECT nxt.site, nxt.gate_no FROM grp p CROSS JOIN LATERAL ( " +
            "    SELECT g.site, g.gate_no FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "    WHERE NOT (g.gate_no = '0' AND g.open_degree IS NULL) " +
            "    <if test='site != null and site != \"\"'>AND g.site = #{site} </if>" +
            "    <if test='startTime != null'>AND g.tm &gt;= #{startTime} </if>" +
            "    <if test='endTime != null'>AND g.tm &lt;= #{endTime} </if>" +
            "    AND (g.site, g.gate_no) &gt; (p.site, p.gate_no) " +
            "    ORDER BY g.site, g.gate_no LIMIT 1 " +
            "  ) nxt WHERE p.site IS NOT NULL " +
            "), mx AS ( " +
            "  SELECT p.site, p.gate_no, g2.tm FROM grp p " +
            "  JOIN LATERAL ( " +
            "    SELECT g.tm FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "    WHERE NOT (g.gate_no = '0' AND g.open_degree IS NULL) " +
            "    <if test='site != null and site != \"\"'>AND g.site = #{site} </if>" +
            "    <if test='startTime != null'>AND g.tm &gt;= #{startTime} </if>" +
            "    <if test='endTime != null'>AND g.tm &lt;= #{endTime} </if>" +
            "    AND g.site = p.site AND g.gate_no = p.gate_no " +
            "    ORDER BY g.tm DESC NULLS LAST LIMIT 1 " +
            "  ) g2 ON true " +
            "  WHERE p.site IS NOT NULL " +
            ") " +
            "SELECT x.site, x.site_name, x.lon, x.lat, x.gate_no, x.tm, " +
            "x.open_degree, x.up_z, x.down_z, x.status, x.vol, x.canal_id, x.canal_name" +
            "<if test='startTime != null'>, x.prev_ttf</if> " +
            "FROM ( " +
            "  SELECT DISTINCT ON (t.site, t.gn) " +
            "  t.site, t.site_name, t.lon, t.lat, t.gn AS gate_no, t.tm, " +
            "  t.open_degree, t.up_z, t.down_z, t.status, t.vol, t.canal_id, t.canal_name" +
            "<if test='startTime != null'>, t.prev_ttf</if> " +
            "  FROM ( " +
            "    SELECT g.site, s.zzkaec AS site_name, s.bviiio_x AS lon, s.bviiio_y AS lat, " +
            "    CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END AS gn, g.tm, " +
            "    TRUNC(g.open_degree, 2) AS open_degree, TRUNC(g.up_z, 2) AS up_z, TRUNC(g.down_z, 2) AS down_z, g.status, " +
            "    fv.vol, s.ywvyds AS canal_id, c.gfaegg AS canal_name" +
            "<if test='startTime != null'>, fq_prev.prev_ttf</if> " +
            "    FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "    JOIN mx ON g.site = mx.site AND g.gate_no = mx.gate_no AND g.tm = mx.tm " +
            "    INNER JOIN \"qixiao-apaas\".\"t_auto_hltgq_5nw74_vnqqef\" s ON g.site = s.id " +
            "    LEFT JOIN \"qixiao-apaas\".\"t_auto_hltgq_knc3g_egvnhw\" c ON s.ywvyds = c.id " +
            "    LEFT JOIN LATERAL ( " +
            "      SELECT v.vol " +
            "      FROM \"qixiao-apaas\".t_auto_hltgq_water_vol_info v " +
            "      WHERE v.site = g.site " +
            "      <if test='startTime != null'>AND v.tm &gt;= #{startTime} </if>" +
            "      <if test='endTime != null'>AND v.tm &lt;= #{endTime} </if>" +
            "      ORDER BY v.tm DESC LIMIT 1 " +
            "    ) fv ON true " +
            "    <if test='startTime != null'>" +
            "    LEFT JOIN LATERAL ( " +
            "      SELECT f.ttf AS prev_ttf " +
            "      FROM \"qixiao-apaas\".\"t_auto_hltgq_water_wt_nfo\" f " +
            "      WHERE f.site = g.site AND f.tm &lt; #{startTime} AND f.ttf IS NOT NULL " +
            "      ORDER BY f.tm DESC NULLS LAST LIMIT 1 " +
            "    ) fq_prev ON true " +
            "    </if>" +
            "    WHERE NOT (g.gate_no = '0' AND g.open_degree IS NULL) " +
            "    <if test='site == null or site == \"\"'>AND s.epjutj LIKE '%#4#%' </if>" +
            "    <if test='site != null and site != \"\"'>AND g.site = #{site} </if>" +
            "    <if test='canalIds != null and canalIds.size() > 0'>" +
            "AND s.ywvyds IN " +
            "<foreach collection='canalIds' item='cid' open='(' separator=',' close=')'>#{cid}</foreach> " +
            "    </if>" +
            "  ) t " +
            "  ORDER BY t.site, t.gn, t.tm DESC " +
            ") x " +
            "ORDER BY x.site, x.gate_no, x.tm DESC" +
            "</script>")
    @Results({
            @Result(column = "site", property = "site"),
            @Result(column = "site_name", property = "siteName"),
            @Result(column = "lon", property = "lon"),
            @Result(column = "lat", property = "lat"),
            @Result(column = "gate_no", property = "gateNo"),
            @Result(column = "tm", property = "tm"),
            @Result(column = "open_degree", property = "openDegree"),
            @Result(column = "up_z", property = "upZ"),
            @Result(column = "down_z", property = "downZ"),
            @Result(column = "status", property = "status"),
            @Result(column = "vol", property = "vol"),
            @Result(column = "canal_id", property = "canalId"),
            @Result(column = "canal_name", property = "canalName"),
            @Result(column = "prev_ttf", property = "prevTtf")
    })
    List<GateMonitor> selectLatestPerHole(@Param("site") String site,
                                           @Param("canalIds") List<String> canalIds,
                                           @Param("startTime") LocalDateTime startTime,
                                           @Param("endTime") LocalDateTime endTime);

    /**
     * 闸门历史数据 — 按监测时间（tm）去重计数（分页用）
     */
    @Select("<script>" +
            "SELECT COUNT(DISTINCT g.tm) " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "WHERE 1=1 " +
            "<if test='siteId != null and siteId != \"\"'>AND g.site = #{siteId} </if>" +
            "<if test='startTime != null'>AND g.tm &gt;= #{startTime} </if>" +
            "<if test='endTime != null'>AND g.tm &lt;= #{endTime} </if>" +
            "</script>")
    long selectHistoryTmCount(@Param("siteId") String siteId,
                               @Param("startTime") LocalDateTime startTime,
                               @Param("endTime") LocalDateTime endTime);

    /**
     * 闸门历史数据 — 按监测时间（tm）去重分页，倒序
     */
    @Select("<script>" +
            "SELECT DISTINCT g.tm " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "WHERE 1=1 " +
            "<if test='siteId != null and siteId != \"\"'>AND g.site = #{siteId} </if>" +
            "<if test='startTime != null'>AND g.tm &gt;= #{startTime} </if>" +
            "<if test='endTime != null'>AND g.tm &lt;= #{endTime} </if>" +
            "ORDER BY g.tm DESC " +
            "LIMIT #{limit} OFFSET #{offset}" +
            "</script>")
    List<LocalDateTime> selectHistoryTmPage(@Param("siteId") String siteId,
                                             @Param("startTime") LocalDateTime startTime,
                                             @Param("endTime") LocalDateTime endTime,
                                             @Param("limit") int limit,
                                             @Param("offset") int offset);

    /**
     * 闸门历史数据 — 根据监测时间列表查询所有闸孔明细（开度、水位）
     */
    @Select("<script>" +
            "SELECT " +
            "CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END AS gate_no, " +
            "g.tm, TRUNC(g.open_degree, 2) AS open_degree, TRUNC(g.up_z, 2) AS up_z, TRUNC(g.down_z, 2) AS down_z, " +
            "TRUNC((SELECT f.q FROM \"qixiao-apaas\".\"t_auto_hltgq_water_wt_nfo\" f " +
            "  WHERE f.site = g.site AND f.tm &lt;= g.tm ORDER BY f.tm DESC LIMIT 1), 3) AS q " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "WHERE 1=1 " +
            "<if test='siteId != null and siteId != \"\"'>AND g.site = #{siteId} </if>" +
            "<if test='tms != null and tms.size() > 0'>" +
            "AND g.tm IN " +
            "<foreach collection='tms' item='t' open='(' separator=',' close=')'>#{t}</foreach>" +
            "</if>" +
            "ORDER BY g.tm DESC, g.gate_no" +
            "</script>")
    @Results({
            @Result(column = "gate_no", property = "gateNo"),
            @Result(column = "tm", property = "tm"),
            @Result(column = "open_degree", property = "openDegree"),
            @Result(column = "up_z", property = "upZ"),
            @Result(column = "down_z", property = "downZ"),
            @Result(column = "q", property = "q")
    })
    List<GateMonitor> selectHistoryDetail(@Param("siteId") String siteId,
                                           @Param("tms") List<LocalDateTime> tms);

    /**
     * 闸站图表：各站在选中时间点 ±30 分钟内距时间点最近的入库水位（每站一条）
     * <p>DISTINCT ON (g.site) + ORDER BY g.site, 时间距离 保证每站取距 time 最近的一条；
     * 至少有一个有效水位值（-9991 设备异常、-999 设备不存在视为无效）的记录才视为命中，
     * 否则取窗口中次近的有效记录；半小时内无有效入库数据则该站不返回行（前端水位展示 '-'）。
     *
     * @param siteIds   站点 UUID 列表（固定七站）
     * @param time      选中时间点（半小时粒度）
     * @param startTime 命中窗口起点 = time - 30 分钟
     * @param endTime   命中窗口终点 = time + 30 分钟
     */
    @Select("<script>" +
            "SELECT DISTINCT ON (g.site) g.site, " +
            "TRUNC(g.up_z, 2) AS up_z, TRUNC(g.down_z, 2) AS down_z " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "WHERE g.site IN " +
            "<foreach collection='siteIds' item='s' open='(' separator=',' close=')'>#{s}</foreach> " +
            "AND g.tm &gt;= #{startTime} " +
            "AND g.tm &lt;= #{endTime} " +
            "AND ((g.up_z IS NOT NULL AND g.up_z NOT IN (-999, -9991)) " +
            "  OR (g.down_z IS NOT NULL AND g.down_z NOT IN (-999, -9991))) " +
            "ORDER BY g.site, ABS(EXTRACT(EPOCH FROM CAST(g.tm AS TIMESTAMP)) - EXTRACT(EPOCH FROM #{time}::timestamp))" +
            "</script>")
    List<Map<String, Object>> selectClosestWaterLevelBySites(
            @Param("siteIds") List<String> siteIds,
            @Param("time") LocalDateTime time,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 闸站报文：按站点 + 入库时间窗口查询原始报文（t_auto_hltgq_water_msg_info）
     * <p>关联口径：报文入库时间 tm 与监测数据时间存在固定偏差——RabbitMQ 站闸门 tm = 报文 sendtm
     * （入库 tm 约晚 20 秒），MQTT 站闸门 tm = 报文 tm；因此统一按 site + tm 窗口捞取该时刻全部报文
     * （走 idx_water_msg_info_site_tm / idx_msg_info_site_tm）。
     * <p>msg 列为报文标签（gateInfo/rainInfo/wtInfo...）；RabbitMQ 站另有原始十六进制帧行
     * （msg 以 7E 开头），此类行 msg 即完整帧、msg_text 为 msgInfo 包装的 JSON。
     *
     * @param siteId    站点 UUID（报文表 site 与闸门/流量表同源）
     * @param startTime 窗口起点（含）
     * @param endTime   窗口终点（含）
     * @param limit     最大返回条数
     */
    @Select("SELECT CASE WHEN m.msg LIKE '7E%' THEN 'frame' ELSE 'json' END AS type, " +
            "CASE WHEN m.msg LIKE '7E%' THEN 'rawHex' ELSE m.msg END AS tag, " +
            "CASE WHEN m.msg LIKE '7E%' THEN m.msg ELSE NULL END AS frame, " +
            "to_char(m.tm::timestamp, 'YYYY-MM-DD HH24:MI:SS') AS tm, " +
            "to_char(m.sendtm::timestamp, 'YYYY-MM-DD HH24:MI:SS') AS sendtm, " +
            "m.afn, m.msg_text AS msg_text " +
            "FROM \"qixiao-apaas\".\"t_auto_hltgq_water_msg_info\" m " +
            "WHERE m.site = #{siteId} " +
            "AND m.tm::timestamp >= #{startTime}::timestamp " +
            "AND m.tm::timestamp <= #{endTime}::timestamp " +
            "ORDER BY m.tm, m.sendtm " +
            "LIMIT #{limit}")
    List<Map<String, Object>> selectMessagesBySiteWindow(@Param("siteId") String siteId,
                                                         @Param("startTime") LocalDateTime startTime,
                                                         @Param("endTime") LocalDateTime endTime,
                                                         @Param("limit") int limit);

    /**
     * 闸门监测页各闸孔最新一条记录（流量监测「采集时间」对齐用）
     * <p>取数结构与 {@link #selectLatestPerHole} 的全站分支逐层一致：m 子查询按 (site, gate_no) 求 MAX(tm)
     * 取各闸孔最新时刻（过滤 gate_no='0' 且开度为空的采集占位行），回表取整行后 DISTINCT ON (site, 归一化闸孔号)
     * 兜底去重；站点范围同样限定为监测类型含闸门 #4# 的站点。仅少取坐标、电压、流量、渠系等展示列。
     * <p>开度 -999（闸孔不存在）整孔剔除、按站取最大 tm 两步由 Service 用与闸门监测列表相同的
     * DeviceValueUtils 判定完成——不能压成「按站 MAX(tm)」：多孔站若最新时刻恰好落在 -999 孔上，
     * 闸门页取的是该孔被剔除后其余孔的最新时刻，压平后会比闸门页更晚。
     * <p>开度同样 TRUNC 到两位后再交给 Service 判定，与 {@link #selectLatestPerHole} 的输出列保持一致。
     */
    @Select("SELECT DISTINCT ON (t.site, t.gn) t.site, t.gn AS gate_no, t.tm, t.open_degree " +
            "FROM ( " +
            "  SELECT g.site, CASE WHEN g.gate_no = '0' THEN '1' ELSE g.gate_no END AS gn, g.tm, " +
            "  TRUNC(g.open_degree, 2) AS open_degree " +
            "  FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g " +
            "  JOIN ( " +
            "    SELECT g2.site, g2.gate_no, MAX(g2.tm) AS tm " +
            "    FROM \"qixiao-apaas\".\"t_auto_hltgq_water_gate\" g2 " +
            "    WHERE NOT (g2.gate_no = '0' AND g2.open_degree IS NULL) " +
            "    GROUP BY g2.site, g2.gate_no " +
            "  ) m ON g.site = m.site AND g.gate_no = m.gate_no AND g.tm = m.tm " +
            "  INNER JOIN \"qixiao-apaas\".\"t_auto_hltgq_5nw74_vnqqef\" s ON g.site = s.id " +
            "  WHERE NOT (g.gate_no = '0' AND g.open_degree IS NULL) AND s.epjutj LIKE '%#4#%' " +
            ") t ORDER BY t.site, t.gn, t.tm DESC")
    @Results({
            @Result(column = "site", property = "site"),
            @Result(column = "gate_no", property = "gateNo"),
            @Result(column = "tm", property = "tm"),
            @Result(column = "open_degree", property = "openDegree")
    })
    List<GateMonitor> selectLatestHoleTm();
}
