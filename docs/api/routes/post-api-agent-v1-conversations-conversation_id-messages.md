# 会话内发送消息（Agent 入口）（FG-08 / CT-08 / CT-21）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 会话内发送消息（Agent 入口）· `agentSendConversationMessage` |
| 2 | 一句话用途 | Agent 凭证在路径指定的会话内发送文字 / 媒体 / 引用 / 转发消息（FR-GRP-005「群消息 Agent 对等接口」/ T-P6-04 / R06）；与 App 入口**同一实现同一判据**，作者归属恒取凭证绑定账号 |
| 3 | 前置条件 | 已认证（仅 Agent 凭证，设备会话不适用 OCH-2001）；凭证绑定账号必须是该会话参与者（OCH-3001 同形）；群会话必须是 `group_member.status='active'` 成员且群未解散（FR-GRP-006 / AC-20）；一对一会话逐字沿用 App 面同一关系与屏蔽守卫（FR-MSG-012 / FR-CON-010，OCH-3004）；引用 / 转发的原消息必须在本会话内可读、未撤回（OCH-3001 / OCH-1007） |
| 4 | 路径与方法 | `POST /api/agent/v1/conversations/{conversation_id}/messages`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Agent 凭证，OCH-2001—2004）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径 `conversation_id`（UUID v7，非法 OCH-1007）；body 与 App 面逐字相同：`content` / `media_id` / `forward_from_message_id` 三选一，`quoted_message_id` 可选；引用与转发不得并用；媒体与 content / 引用 / 转发互斥；转发不得携带 content；三选一缺失 OCH-1001 |
| 7 | 响应字段 | `data`：`SendMessageResult`——`message_id` / `conversation_id` / `server_seq` / `created_at` / `source?` / `credential_id?`（CFG-34 门控）；Agent 面 source 恒为 `agent`（同 CFG-34 门控口径，关闭时不回显但审计仍留痕） |
| 8 | 错误码 | OCH-1001（三选一缺失）；OCH-1002（幂等键缺失）；OCH-1007（正文超限 / 字段互斥 / 非法 UUID）；OCH-2001—2004（认证类）；OCH-2005（入口类别不匹配：设备会话不得调用 Agent 面）；OCH-3001（非参与者 / 群不存在 / 群已解散，同形）；OCH-3004（一对一关系解除 / 屏蔽 / 对方不可交互）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；作者归属恒取凭证绑定账号（AC-09 口径，不接受客户端自报账号）；成员资格逐次实时判定，与真人入口同一判据（R06 / 手册 2.12 能力对等，无分档） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次 message_id 与 server_seq（FR-MSG-005 / 006）；同键异参 OCH-4001；幂等指纹口径与 App 面逐字一致（同一实现），仅 `apiPath` 使端点记录不同、幂等作用域同源 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（Agent 面同一 `RateLimiter` 实例，CFG-31 / CFG-35）；接口超时 CFG-15 |
| 13 | 事件副作用 | 发射 `message.created`（既有登记，零新增）：接收面与 App 面同一领域层口径（一对一 = 双方；群 = 当前有效成员全集）；事件信封除接收账号外与 App 面发起时逐字段一致（真人与 AI 成员收到语义一致事件，T-P6-04 DoD）；提交后按同一接收面（去掉发送者）触发推送 |
| 14 | 删除 / 撤回语义 | 不涉及；撤回 / 仅自己删除为独立接口（Agent 面同一实现），本接口不覆盖原记录（附录 F） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（endpoint 记录 Agent 面真实前缀）；失败同样留审计行；版本门 / 输入门前的请求不写审计（D-A-037） |
| 16 | 契约测试编号 | CT-08（登记编号）：CT-21 能力对等：GroupEventParityTest 第 3 项（App 面发送 → Agent 面读取；Agent 面发送 → 真人可读；两条消息事件在真人与 AI 接收面语义一致）；守卫失效用例同上 |
| 17 | 兼容策略 | 与 App 面共用同一 `ConversationSendMessageRequest` / `SendMessageResult`（一处定义全平台引用，手册 3.1）；字段只增不改不删 |
| 18 | 对应 CLI 命令 | `conversation send`（routes.allowlist cli 登记，App / Agent 面同一命令族） |
