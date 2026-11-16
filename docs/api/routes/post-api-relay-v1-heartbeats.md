# 隧道心跳续租（FG-19 / CT-19）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 隧道心跳续租（FG-19 / CT-19） · `sendRelayHeartbeat` |
| 2 | 一句话用途 | 按稳定服务器 ID 续租隧道；超时未续租时中继明确判定 `expired`，不静默假装在线 |
| 3 | 前置条件 | 该 server_id 已成功注册（未注册 OCH-4002）；隧道票据有效 |
| 4 | 路径与方法 | `POST /api/relay/v1/heartbeats`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <relay_credential>`）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`server_id`（必填，UUID v7） |
| 7 | 响应字段 | `data`：`RelayHeartbeatView`——server_id / state（`online` / `expired`）/ lease_expires_at（RFC 3339 UTC） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1007（非法 UUID，422）；OCH-2006（中继凭证无效，401）；OCH-4002（该 server_id 未注册或已注销，409）；OCH-4003（版本门，409）；OCH-5001（心跳速率过高，429，带 retry_after_seconds） |
| 9 | 权限 | auth: relay_credential；中继凭证与业务账号凭证完全分离（H13 / 规格 1421） |
| 10 | 幂等 | 幂等键必填；同一幂等键重放返回同一 `lease_expires_at`，不重复延长租约 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 严格小于 `lease_seconds` 的间隔发送；速率保护按 server_id 计（CFG-52），超限 OCH-5001 带退避建议 |
| 13 | 事件副作用 | 零新增事件（中继面事件类型未登记，按白名单硬门禁不发明） |
| 14 | 删除/撤回语义 | 无删除语义 |
| 15 | 审计 | 中继侧记录续租流水（server_id / 新到期时刻）；不涉业务数据 |
| 16 | 契约测试编号 | CT-19 / AC-27：`RelayTunnelTest`（续租后 state=online 且到期时刻前移 / 超过 lease_seconds 未续租 state=expired / 未注册身份 OCH-4002 / 心跳不改 server_id） |
| 17 | 兼容策略 | RelayHeartbeatRequest / View 字段只增不改不删；租约与心跳间隔以注册响应下发为准，客户端不硬编码 |
| 18 | 对应CLI命令 | `relay heartbeat`（routes.allowlist cli 登记） |
