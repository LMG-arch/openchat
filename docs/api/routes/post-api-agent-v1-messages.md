# 发送文字消息：Agent 入口（FG-09 / CT-09）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 发送文字消息（Agent 入口） · `agentSendMessage` |
| 2 | 一句话用途 | Agent 以绑定账号身份向 to_account_id 发送文字消息（规格 12.2：只以绑定账号身份）；双方必须已建立关系且互不屏蔽，无既有会话时随本次发送建立；与 App 入口同一领域服务同一判据（R06 / CT-21） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；双方关系 ESTABLISHED（解除 / 屏蔽即 OCH-3004）；对方账号 active；正文非空白且 ≤ 4000 字符 |
| 4 | 路径与方法 | `POST /api/agent/v1/messages`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填，Bearer Agent 凭证）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | body：`to_account_id`（必填，UUID v7）、`content`（必填，非空白 ≤ 4000 字符，超限 OCH-1007）；source / credential_id 由服务端从 Agent 凭证推导，不采信客户端自报（FR-MSG-025） |
| 7 | 响应字段 | `data`：`SendMessageResult`（与 App 入口同一模型）——`message_id` / `conversation_id`（同一双方唯一）/ `server_seq` / `created_at` / `source?`（=agent）/ `credential_id?`；`meta.server_seq`：本次写入全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（正文超限 / to_account_id 非法）；OCH-2001—2004（认证类）；OCH-3001（非会话参与者）；OCH-3004（无关系 / 任一方向屏蔽 / 对方不可交互）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；真人↔真人 / 真人↔AI / AI↔AI 走同一路径（FR-MSG-020）；Agent 只以绑定账号身份发送，无代发面（规格 12.2） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次 message_id 与 server_seq，不产生第二条消息（FR-MSG-005 / 006）；同键异参 OCH-4001；幂等由 M018 write_idempotency 标准管线承担 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 消息行与会话游标同事务刷新；message.created 事件经 fanout 投递（Webhook 订阅按过滤清单投递 / WebSocket 连接驱动，双通道同时启用全量投递，接收方按 event_id 去重 H20 / D-A-054） |
| 14 | 删除 / 撤回语义 | status 恒 'sent'；撤回 / 删除为独立标记不覆盖原记录（附录 F） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（source=agent、credential_id 落库）；失败同样留审计行；版本门 / 输入门前的请求不写审计（D-A-037） |
| 16 | 契约测试编号 | CT-09 / CT-21：Agent 面发送端到端、幂等重放零重复、source=agent、设备会话 OCH-2001（AgentRoutesTest「agent send works end to end and device sessions are rejected on both paths」） |
| 17 | 兼容策略 | 与 App 入口共用 SendMessageRequest / SendMessageResult，字段只增不改不删 |
| 18 | 对应 CLI 命令 | `message send`（routes.allowlist cli 登记） |
