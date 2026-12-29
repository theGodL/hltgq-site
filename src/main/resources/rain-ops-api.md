# 雨量数据运维接口（Rain Ops API）

用途：不依赖 iNode VPN，直接通过公网 HTTP 接口查询雨量数据并执行假雨量修复。
服务：`hltgq-site`；公网入口：`http://220.179.1.110:8081/hltgq-site/rain-ops/...`（与页面 `/hltgq-site/...` 同一网关前缀）。

## 鉴权

- 请求头：`X-Rain-Ops-Token: <token>`（也支持 `Authorization: Bearer <token>`）。
- 令牌配置在 `hltgq-site/src/main/resources/application.properties` 的 `rain-ops.token`（可用环境变量 `RAIN_OPS_TOKEN` 覆盖）。
- `/rain-ops/` 已加入 `auth.white-list`，不走平台登录会话；令牌错误/缺失返回 401。

## 通用约定

- 时间格式：`yyyy-MM-dd HH:mm:ss`（也接受 `yyyy-MM-dd HH:mm`、`yyyy-MM-dd`）。
- 站点定位三选一：`stcd`（测站编码，如 `320640000D`）、`station`（站名，如 `白帽`）、`siteId`。
- `deviceBias`：设备 DYP 偏差（正数 = 设备累计值虚增，例如调试注入 +11.5mm 就传 `11.5`）；
  补偿值 `offset_value = -deviceBias`（上例写 `-11.50`）。
- 写接口默认拒绝执行，需显式 `confirm: true`；建议先 `dryRun: true` 预演。
- 写接口均在单事务内执行；`operator` 默认 `DATA_FIX`。
- 删除口径：软删 `deleted=true, deleted_at=now(), deleted_by=operator`，原始报文 `msg_info` 保留。
- 补偿生效：写入 `t_auto_hltgq_water_rain_adjust`（按 `device` 唯一），`hltgq-mq` 缓存 5 分钟内自动加载，无需重启。
- 站点指标 `ijzsby1`：按 mq 同口径（最新未删 DYP − 当前水文日 08:00 基线 DYP）自动刷新。

## 查询接口

### 1. 连通性

`GET /rain-ops/ping`

### 2. 雨量站列表

`GET /rain-ops/stations?keyword=白帽&reservoirOnly=false`

返回站点、雨量设备、`ijzsby1`、补偿配置（`adjustOffsetValue`/`adjustEnabled`/`adjustRemark`）。

### 3. 雨量明细（含已删行）

`GET /rain-ops/rain-info?stcd=320640000D&startTime=2026-12-29 00:00:00&endTime=2026-12-29 23:59:59&includeDeleted=true&limit=1000`

- 时间范围含边界（闭区间），按 `tm` 升序。
- `includeDeleted` 默认 `true`（运维核验用）；`limit` 默认 1000、最大 5000。
- 返回字段：`id, tm, dyp, drp, rainfall1h/3h/6h, deleted, deletedAt, deletedBy, createdAt, updatedAt, updatedBy, site, device, stcd`。

### 4. 原始报文

`GET /rain-ops/messages?stcd=320640000D&startTime=2026-12-29 08:00:00&endTime=2026-12-29 12:00:00&msg=rainInfo&limit=200`

- `msg` 默认 `rainInfo`；传 `*`/`all` 查全部报文。
- 无时间范围时取最近 `limit` 条（返回仍按时间升序）。

### 5. 全站最新概览

`GET /rain-ops/latest?reservoirOnly=true`

每站最新一条未删记录 + 指标 + 补偿配置，用于一次核验全部水库站。

### 6. 补偿配置列表

`GET /rain-ops/adjusts?stcd=320640000D`（不传参数返回全部）

## 写接口

### 1. 删除时间窗口内假雨量（可联动补偿/修正后续行）

`POST /rain-ops/delete-window`

```json
{
  "stcd": "320640000D",
  "startTime": "2026-12-29 09:00:00",
  "endTime": "2026-12-29 09:30:00",
  "deviceBias": 11.5,
  "remark": "站端调试注入+11.5mm",
  "fixAfter": false,
  "dryRun": false,
  "confirm": true,
  "operator": "DATA_FIX"
}
```

字段：
- `startTime/endTime`：删除窗口（闭区间），单次最长 31 天。
- `deviceBias`：可选。传给则联动补偿配置：非 0 时写入/更新 `offset_value=-deviceBias` 且启用；`0` 时停用现有补偿；不传则不改补偿配置。
- `fixAfter`：默认 `false`。`true` 时需非 0 `deviceBias`，会把窗口之后已入库未删行的 `dyp` 统一减去 `deviceBias`，并重算 `rainfall1h/3h/6h`（防误改：调减后 ≤0 会整单回滚）。
- `remark`：可选，写入/更新补偿配置备注（≤255 字符）。

返回：窗口内原行/已删行、`deletedCount`、`adjust` 结果、`indicatorBefore/After`、操作后窗口行。

### 2. 修正历史已入库 DYP 偏移

`POST /rain-ops/fix-dyp`

```json
{
  "stcd": "320640000C",
  "fromTime": "2026-12-28 11:00:00",
  "toTime": "2026-12-28 23:59:59",
  "deviceBias": 2.0,
  "recalc": true,
  "dryRun": false,
  "confirm": true,
  "operator": "DATA_FIX"
}
```

- 对 `[fromTime, toTime]` 内未删且 DYP 有效的行执行 `dyp = dyp - deviceBias`。
- `toTime` 可省略（默认到当前时刻）。
- `recalc=true`（默认）重算 `[fromTime, toTime+12h]` 内未删行的 `rainfall1h/3h/6h`（与 mq 前值窗口口径一致），并刷新 `ijzsby1`。

### 3. 仅维护补偿配置

`POST /rain-ops/adjust`

```json
{
  "stcd": "320640000D",
  "deviceBias": 11.5,
  "enabled": true,
  "remark": "调试注入+11.5mm",
  "dryRun": false,
  "confirm": true
}
```

- 设备复位：`{"stcd":"320640000D","deviceBias":0,"confirm":true}` → 停用现有补偿。
- 仅停用/启用：`{"stcd":"...","enabled":false,"confirm":true}`。

### 4. 恢复单行软删数据

`POST /rain-ops/restore`

```json
{
  "stcd": "320640000D",
  "tm": "2026-12-29 09:20:00",
  "dryRun": false,
  "confirm": true
}
```

## 典型排障流程

1. `GET /rain-ops/stations?keyword=<站名>` 确认站点/设备/补偿现状。
2. `GET /rain-ops/messages?...` 与 `GET /rain-ops/rain-info?...` 对照原始 DYP 与入库 DYP，确认假数据窗口和真实偏差 `deviceBias`。
3. `POST /rain-ops/delete-window` 带 `dryRun:true` 预演，再带 `confirm:true` 执行；如果窗口后已有入库行且仍带偏差，传 `fixAfter:true`（或执行后单独调用 `/fix-dyp`）。
4. 再查询 `/rain-info`、`/latest`、`/adjusts` 复核：窗口行 `deleted=true/deletedBy=DATA_FIX`，后续行 DYP 已校正，`ijzsby1` 正常，补偿配置启用。
5. 关注 `hltgq-mq` 下一条 `rainInfo` 报文日志（5 分钟内加载新配置并应用补偿）；设备复位后及时用 `/adjust` 停用/调整补偿。
