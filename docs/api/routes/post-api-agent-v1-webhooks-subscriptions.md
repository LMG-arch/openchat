# 创建 Webhook 事件订阅（FG-15 / CT-15）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 创建 Webhook 事件订阅 · `agentCreateWebhookSubscription` |
| 2 | 一句话用途 | 为调用账号创建 webhook 通道事件订阅（规格 12.2 第 11 项 / 7.8）：目标地址与事件过滤清单登记在本人名下，后续事件按过滤清单投递（D-A-054） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；url 必须 `https://` 开头（D-A-050，规格 7.8）；event_types 每项必须是 contracts/events.yaml 登记的事件 id（CK-04 封闭清单）；每账号订阅数受配置上限约束 |
| 4 | 路径与方法 | `POST /api/agent/v1/webhooks/subscriptions`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填，Bearer Agent 凭证）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | body：`url`（必填，≤ 2048，必须 https，非 https 或缺失 OCH-1007）、`event_types`（可选，≤ 128 项，缺省或空数组 = 全部登记类型；含未登记 id OCH-1007）；通道由本路由固定为 webhook，不接受客户端指定 |
| 7 | 响应字段 | `data`：`WebhookSubscriptionView`——`subscription_id` / `channel`（=webhook）/ `status` / `target_config`（`{url}`）/ `event_types?` / `created_at` / `updated_at` |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（url 缺失 / 非 https / 超长，event_types 含未登记事件 id）；OCH-2001—2004（认证类）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；订阅记录绑定调用账号（account_id 由服务端从凭证推导），无代建他人订阅面 |
| 10 | 幂等 | 幂等键必填（标准写管线 M018）：同键同参重放返回首次创建的订阅，不重复建行；同键异参 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable）；接口超时 CFG-15 |
| 13 | 事件副作用 | 订阅行落库后参与后续事件 fanout（投递行只服务 Webhook 通道，D-A-054；同源豁免事件 agent.webhook_status_changed 不经本通道投递，D-A-055）；本次创建本身不发射事件 |
| 14 | 删除 / 撤回语义 | 不涉及（订阅停用 / 移除为状态推进，不删行） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（source=agent、credential_id 落库；参数只记字段名清单与摘要，附录 F）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-15：https 强制、封闭事件清单、创建成功后订阅视图只含本人 url；守卫失效用例（AgentRoutesTest「webhook subscription create enforces https and registered event types and lists own rows」前三段：http 目标 / 缺 url / 未登记事件 id 均 OCH-1007） |
| 17 | 兼容策略 | WebhookSubscribeRequest 字段只增不改不删；https 强制与封闭事件清单只紧不松（不放宽为 http 或任意字符串） |
| 18 | 对应 CLI 命令 | `event subscribe`（routes.allowlist cli 登记） |
