# 手工补投死信（FG-15 / CT-15）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 手工补投死信 · `agentReplayWebhookDelivery` |
| 2 | 一句话用途 | 对指定事件的本人在死信态投递行执行手工补投（规格 12.2 第 11 项「重放事件」/ 附录 E / D-A-048）：重置尝试预算并回到 requeued，同一事件 ID 重发不产生新投递行（H20） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；该事件存在本人订阅的投递行（否则 OCH-3001）；该行当前处于 dead 态（否则 OCH-1007，D-A-048 只对死信适用） |
| 4 | 路径与方法 | `POST /api/agent/v1/webhooks/deliveries/{event_id}/replay`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填，Bearer Agent 凭证）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径参数：`event_id`（必填，UUID v7，非法 OCH-1007）；无请求体（补投范围按事件 + 本人订阅服务端推导） |
| 7 | 响应字段 | `data.items`：`WebhookReplayResult`——本次由 dead 重置为 requeued 的 `WebhookDeliveryView` 数组（同一事件跨本人多个订阅时各订阅一行） |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（event_id 非 UUID v7；本人投递行非死信态 `DeliveryNotDeadException`，契约口径同码）；OCH-2001—2004（认证类）；OCH-3001（该事件无本人投递行）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；只作用于调用账号名下订阅的投递行（服务端经订阅表过滤，无跨账号补投面） |
| 10 | 幂等 | 幂等键必填（标准写管线）：同键同参重放返回首次补投结果；补投后行离开 dead 态，再次补投同一事件按非死信态 OCH-1007 明确拒绝；同一事件 ID 不产生新投递行（H20 接收方按 event_id 去重） |
| 11 | 分页 | 不分页（单对象，items 为本次受影响的本人投递行全集） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable）；接口超时 CFG-15 |
| 13 | 事件副作用 | 每次 dead → requeued 转换在与状态推进同一事务内发射 `agent.webhook_status_changed`（D-A-055：载荷 subscription_id / delivery_state / delivered_event_id / detail，actor 与接收账号 = 订阅所属账号，source=agent）；该状态事件同源豁免不经 Webhook 通道投递（自指死信循环由构造不可达），仍落 event 表由 WebSocket 通道与断线补拉可达 |
| 14 | 删除 / 撤回语义 | 不涉及（补投不复制投递行、不改变事件行） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（source=agent、credential_id 落库；参数只记字段名清单）；失败（含 OCH-3001 / 非死信态）同样留审计行 |
| 16 | 契约测试编号 | CT-15 / H20：本人死信补投返回 requeued 且 attempts 归零、同一事件不新增投递行、非死信态 OCH-1007、他人事件 OCH-3001（AgentRoutesTest「deliveries query and replay are scoped to caller and only dead rows replay」补投段；状态机与事件发射由 WebhookDeliveryServiceTest / CrossChannelDeliveryPolicyTest 覆盖） |
| 17 | 兼容策略 | WebhookReplayResult 字段只增不改不删；「只对 dead 适用 + 不产生新行」语义只紧不松 |
| 18 | 对应 CLI 命令 | `event replay`（routes.allowlist cli 登记） |
