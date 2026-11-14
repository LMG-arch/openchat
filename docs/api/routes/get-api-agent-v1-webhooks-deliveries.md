# 本人投递记录查询（FG-15 / CT-15）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 本人投递记录查询 · `agentListWebhookDeliveries` |
| 2 | 一句话用途 | 当前账号全部 webhook 订阅的投递记录（规格 12.2 第 11 项「查询投递」/ 7.9 审计行「投递失败」）：按事件 server_seq 升序 keyset 分页，反映附录 E 投递状态机当前态 |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001） |
| 4 | 路径与方法 | `GET /api/agent/v1/webhooks/deliveries`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Bearer Agent 凭证，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`cursor`（可选，不透明游标，绑定事件 server_seq 的 after 位点，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 100，超 CFG-40 返回 OCH-1004 不静默截断）；未登记查询参数一律 OCH-1005 |
| 7 | 响应字段 | `data.items`：`WebhookDeliveryView`——`event_id` / `subscription_id` / `event_type` / `server_seq`（所属事件全局序号，排序键）/ `status`（pending / delivering / retrying / dead / requeued / confirmed）/ `attempts` / `next_retry_at?` / `error?`（失败原因）/ `created_at` / `updated_at`；`meta`：`cursor`（回显）/ `has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；只含本人订阅的投递行（服务端经订阅表过滤，无跨账号投递枚举面）；投递行只服务 Webhook 通道（D-A-054：WebSocket 订阅无投递行，其事件消费由连接驱动） |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标（手册 2.6）：按所属事件 server_seq 升序，next_cursor 锚定本页最后一行的 server_seq；不漏项、不重复 |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（只读；投递状态推进由后台投递循环与服务端状态机承担） |
| 14 | 删除 / 撤回语义 | 不涉及（投递行不因业务消息撤回 / 删除而移除，状态如实反映投递事实） |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-15：只返回本人投递行、按事件 server_seq 升序、keyset 续页不漏不重（AgentRoutesTest「deliveries query and replay are scoped to caller and only dead rows replay」查询与续页段） |
| 17 | 兼容策略 | WebhookDeliveryView 字段只增不改不删；status 枚举随附录 E 状态机演进而 additive 扩展 |
| 18 | 对应 CLI 命令 | `event deliveries`（routes.allowlist cli 登记） |
