# 会话列表：最近消息摘要、未读与已读位置（FG-08 / CT-08）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 会话列表 · `listConversations` |
| 2 | 一句话用途 | 当前账号拉取自己的一对一会话列表：最近消息摘要、未读数与已读位置（FR-MSG-010 / 019） |
| 3 | 前置条件 | 已认证（设备会话或 Agent 凭证）；只可见自己参与的会话（FR-CON-004 同口径） |
| 4 | 路径与方法 | `GET /api/app/v1/conversations`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，OCH-2001—2004）；`X-Openchat-Request-Id`（可选，缺失服务端生成回填）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`cursor`（可选，不透明游标，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-42 回落 CFG-39，超 CFG-40 返回 OCH-1004 不静默截断）；未登记查询参数一律 OCH-1005（手册 2.6） |
| 7 | 响应字段 | `data.items`：`ConversationSummary`——`conversation_id` / `type` / `counterpart_account_id` / `last_seq?` / `last_message_at?` / `last_message_sender_account_id?` / `last_message_content?` / `unread_count` / `read_position?` / `created_at`；`meta`：`request_id` / `api_version` / `cursor`（回显）/ `has_more` / `next_cursor`（has_more=true 时必在）。无消息会话摘要字段省略而不是填假值 |
| 8 | 错误码 | OCH-1004（limit 超限，400）；OCH-1005（过滤参数未登记，400）；OCH-2001—2004（认证类）；OCH-4003（版本门，409）；OCH-4004（游标无效 / 伪造，409）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: session；返回集合同一时刻只含调用账号自身会话（服务端过滤，无跨账号枚举面） |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标分页（手册 2.6，禁止 offset）：排序键 = COALESCE(last_message_at, created_at) 倒序、conversation_id 倒序；next_cursor 绑定本页末项排序边界，HMAC 签名防伪造 |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（读限流随 T-P5-03 资源保护批次评估）；接口超时 OCH_API_REQUEST_TIMEOUT_MS（CFG-15） |
| 13 | 事件副作用 | 无（`conversation.direct_created` / `message.created` 事件的推送投递随 T-P2-05+ 接线） |
| 14 | 删除 / 撤回语义 | 不涉及（撤回 / 删除标记随 T-P2-03 additive 扩展摘要形态） |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象；未读数与已读位置由服务端推导 / 存储，不经客户端上报 |
| 16 | 契约测试编号 | CT-08：会话列表含摘要 / 未读 / 已读位置且只含自身会话；守卫失效用例：limit 超限 OCH-1004、未登记参数 OCH-1005、伪造游标 OCH-4004（AppRoutesTest） |
| 17 | 兼容策略 | 响应字段只增不改不删；group 类型会话随 T-P6-01 additive 扩展，排序键不变 |
| 18 | 对应 CLI 命令 | `conversation list`（routes.allowlist cli 登记；CLI 子命令随对应任务接线） |
