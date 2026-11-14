# 本人事件订阅列表（FG-15 / CT-15）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 本人事件订阅列表 · `agentListWebhookSubscriptions` |
| 2 | 一句话用途 | 当前账号的全部事件订阅（附录 F：订阅绑定账号；规格 12.2 第 11 项「管理 Webhook 或 WebSocket 事件订阅」）；只含本人订阅，无跨账号枚举面 |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001） |
| 4 | 路径与方法 | `GET /api/agent/v1/webhooks/subscriptions`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Bearer Agent 凭证，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 无查询参数（订阅量以每账号配置上限为界，本面不分页）；携带未登记查询参数一律 OCH-1005（手册 2.6） |
| 7 | 响应字段 | `data.items`：`WebhookSubscriptionView`——`subscription_id` / `channel`（webhook / websocket）/ `status`（含 paused / removed 等登记状态）/ `target_config`（对象，webhook 为 `{url}`）/ `event_types?`（过滤清单，缺省 = 全部登记类型）/ `created_at` / `updated_at` |
| 8 | 错误码 | OCH-1005（过滤参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；只返回调用账号本人订阅（服务端过滤）；target_config 只回显本人配置，不含任何他人目标 |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | 不分页（按创建时间升序，subscription_id 为同刻稳定决胜）；`meta.has_more` 恒 false |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（读路由不产生审计行） |
| 14 | 删除 / 撤回语义 | 不涉及（订阅 paused / removed 由状态字段反映，列表仍如实返回而非隐藏） |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-15：订阅列表只返回本人行、含全部状态行、他人订阅不可见；守卫失效用例（AgentRoutesTest「webhook subscription create enforces https and registered event types and lists own rows」列表段） |
| 17 | 兼容策略 | WebhookSubscriptionView 字段只增不改不删；channel 枚举随新通道 additive 扩展 |
| 18 | 对应 CLI 命令 | `event subscribe`（routes.allowlist cli 登记） |
