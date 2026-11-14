# 会话历史游标分页与已读位置（FG-08 / CT-08）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 会话历史 · `listConversationMessages` |
| 2 | 一句话用途 | 按服务端序号倒序游标拉取会话历史消息，同场返回调用账号已读位置与未读数（FR-MSG-001 / 010 / 019） |
| 3 | 前置条件 | 已认证；调用账号必须是该会话参与者（OCH-3001，附录 F 成员资格授权底线） |
| 4 | 路径与方法 | `GET /api/app/v1/conversations/{conversation_id}/messages`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径 `conversation_id`（UUID v7，非法 OCH-1007）；查询参数：`cursor`（可选，绑定 server_seq 的 before 位点，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-42 回落 CFG-39，超 CFG-40 返回 OCH-1004）；未登记查询参数一律 OCH-1005 |
| 7 | 响应字段 | `data.items`：`MessageView`（message_id / conversation_id / sender_account_id / type / content / server_seq / status / source? / credential_id? / created_at，按 server_seq 倒序）；`data.read_position?`：调用账号已读位置（从未标记已读时省略）；`data.unread_count`：已读位置之后非本人消息数（服务端推导）；`meta`：`has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-1007（conversation_id 非法）；OCH-2001—2004（认证类）；OCH-3001（非参与者 / 不存在，不泄露存在性）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；成员资格是读取授权底线（附录 F）——非参与者与非存在会话统一 OCH-3001 |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标分页（手册 2.6）：cursor 绑定 server_seq（before），保证不漏项、不重复；next_cursor 为本页最后一条（最旧）消息的 server_seq |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（实时推送随 T-P2-05 / 07 接线） |
| 14 | 删除 / 撤回语义 | status 恒 'sent'（平台只存已受理消息）；撤回 / 删除为独立标记随 T-P2-03 additive 登记，不覆盖原记录 |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-08：三页游标拼接 = 全量、倒序无重复；守卫失效用例：非参与者 OCH-3001、伪造游标 OCH-4004、limit 超限 OCH-1004、未登记参数 OCH-1005（AppRoutesTest） |
| 17 | 兼容策略 | MessageView 字段只增不改不删；图片 / 语音类型随 P3 媒体任务 additive 扩展 |
| 18 | 对应 CLI 命令 | `conversation history`（routes.allowlist cli 登记） |
