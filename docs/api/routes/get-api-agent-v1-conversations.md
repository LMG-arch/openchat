# 会话列表：Agent 入口（FG-08 / CT-08）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 会话列表（Agent 入口） · `agentListConversations` |
| 2 | 一句话用途 | Agent 绑定账号的一对一会话列表：最近消息摘要、未读数与已读位置（FR-MSG-010 / 019）；与 GET /api/app/v1/conversations 同一领域服务同一判据（R06 / CT-21），差异只在认证适配层 |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（auth: agent_credential）；设备会话与入口类别不匹配 OCH-2001（agentOnly 解析器不回退设备会话库）；只可见绑定账号参与的会话 |
| 4 | 路径与方法 | `GET /api/agent/v1/conversations`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Bearer Agent 凭证，OCH-2001—2004）；`X-Openchat-Request-Id`（可选，缺失服务端生成回填）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`cursor`（可选，不透明游标，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-42 回落 CFG-39，超 CFG-40 返回 OCH-1004 不静默截断）；未登记查询参数一律 OCH-1005（手册 2.6） |
| 7 | 响应字段 | `data.items`：`ConversationSummary`（与 App 入口同一模型）——`conversation_id` / `type` / `counterpart_account_id` / `last_seq?` / `last_message_at?` / `last_message_sender_account_id?` / `last_message_content?` / `unread_count` / `read_position?` / `created_at`；`meta`：`request_id` / `api_version` / `cursor`（回显）/ `has_more` / `next_cursor`（has_more=true 时必在） |
| 8 | 错误码 | OCH-1004（limit 超限，400）；OCH-1005（过滤参数未登记，400）；OCH-2001—2004（认证类）；OCH-4003（版本门，409）；OCH-4004（游标无效 / 伪造，409）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: agent_credential；返回集合同一时刻只含绑定账号自身会话（服务端过滤，无跨账号枚举面）；source 由服务端推导为 agent |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标分页（手册 2.6，禁止 offset）：排序键 = COALESCE(last_message_at, created_at) 倒序、conversation_id 倒序；next_cursor 绑定本页末项排序边界，HMAC 签名防伪造 |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（读限流随 T-P5-03 资源保护批次评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（读路由不经标准写管线，不产生 api_request 审计行） |
| 14 | 删除 / 撤回语义 | 不涉及（撤回 / 删除标记已 additive 进入摘要形态） |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象；本调用不计入自身用量查询面 |
| 16 | 契约测试编号 | CT-08 / CT-21：Agent 面与 App 面同一 ConversationListPage 同构返回；设备会话 OCH-2001；守卫失效用例（AgentRoutesTest「agent send works end to end and device sessions are rejected on both paths」） |
| 17 | 兼容策略 | 与 App 入口共用 ConversationListPage，字段只增不改不删（手册 2.12 双入口一个字节不允许各写一套） |
| 18 | 对应 CLI 命令 | `conversation list`（routes.allowlist cli 登记） |
