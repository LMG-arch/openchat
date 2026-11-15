# 会话内发送消息（FG-08 / CT-08 / CT-21）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 会话内发送消息 · `sendConversationMessage` |
| 2 | 一句话用途 | 在路径指定的会话内发送文字 / 媒体 / 引用 / 转发消息（FR-MSG-001 / 016 / 017 / FR-MED-006）；一对一会话、AI↔AI 会话与混合群会话共用同一消息逻辑（H09 / FR-MSG-020），群消息因此获得与一对一同一的对等入口（FR-GRP-005 / T-P6-04） |
| 3 | 前置条件 | 已认证；调用账号必须是该会话参与者（OCH-3001 同形，不暴露会话存在性）；群会话必须是 `group_member.status='active'` 的成员且群未解散（退出 / 被移除后立即失去写权限，FR-GRP-006 / AC-20）；一对一会话逐字沿用 `POST /messages` 同一关系与屏蔽守卫（FR-MSG-012 / FR-CON-010，无关系 / 屏蔽 OCH-3004；对方账号非 active OCH-3004）；引用 / 转发的原消息必须在本会话内且调用者可读、未撤回（不可读 OCH-3001 / 已撤回 OCH-1007） |
| 4 | 路径与方法 | `POST /api/app/v1/conversations/{conversation_id}/messages`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，OCH-2001—2004）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径 `conversation_id`（UUID v7，非法 OCH-1007）；body：`content`（文字正文，非空白 ≤ 4000 字符）/ `media_id`（媒体引用，UUID v7）/ `forward_from_message_id`（转发来源，UUID v7）三选一；`quoted_message_id`（引用原消息，UUID v7，与新正文同发）。引用与转发不得并用；媒体与 content / 引用 / 转发互斥；转发不得携带 content；三选一缺失 OCH-1001 |
| 7 | 响应字段 | `data`：`SendMessageResult`——`message_id` / `conversation_id`（路径会话）/ `server_seq`（M018 全局序号）/ `created_at` / `source?` / `credential_id?`（CFG-34 门控）；`meta.server_seq`：本次写入全局序号 |
| 8 | 错误码 | OCH-1001（三选一缺失）；OCH-1002（幂等键缺失）；OCH-1007（正文超限 / 字段互斥 / 非法 UUID）；OCH-2001—2004（认证类）；OCH-2005（入口类别不匹配）；OCH-3001（非参与者 / 群不存在 / 群已解散，同形不泄露存在性）；OCH-3004（一对一关系解除 / 屏蔽 / 对方不可交互）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；成员资格逐次实时判定（群面 = `group_member.status='active'` + 群未解散，T-P3 单点 `GroupAccessGuard` 同口径）；发送者身份由凭证推导，不接受客户端自报（FR-MSG-025） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次 message_id 与 server_seq，不产生第二条消息（FR-MSG-005 / 006）；同键异参 OCH-4001；幂等指纹覆盖 `conversation_id` + 全部请求字段；由 M018 write_idempotency 标准管线承担（域层不重复实现，D-A-033） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避 + 资源保护事实）；接口超时 CFG-15 |
| 13 | 事件副作用 | 发射 `message.created`（既有登记，零新增）：接收面由领域层按会话形态给出——一对一 = 发送方 + 对方；群 = **当前有效成员全集**（含发送方，被移出 / 已退出成员不在集合内，FR-GRP-006 / AC-20）；事件与消息行、会话游标同事务写入，共享本写全局序号。提交后按同一接收面（去掉发送者）逐账号触发推送（CFG-45，未配置时零开销；幂等重放不重复通知） |
| 14 | 删除 / 撤回语义 | 不涉及；撤回 / 仅自己删除为独立接口（`DELETE /messages/{message_id}` 与 `DELETE /messages/{message_id}/self_view`），本接口不覆盖原记录（附录 F） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名，值脱敏）；失败（含 OCH-4001 / OCH-3001 / OCH-3004）同样留审计行（result = OCH- 码）；版本门 / 输入门前的请求不写审计（无可归属调用方，D-A-037） |
| 16 | 契约测试编号 | CT-08 / CT-21：GroupEventParityTest 4 项（真人与 AI 成员事件逐字段一致 / Agent 面群操作同类事件 / 群消息双入口等价 / 邀请—加入—退出链路事件面）；AppRoutesTest 既有发送面回归；守卫失效用例：非成员 OCH-3001、群解散 OCH-3001、字段互斥 OCH-1007、缺幂等键 OCH-1002 |
| 17 | 兼容策略 | `ConversationSendMessageRequest` 与 `SendMessageResult` 字段只增不改不删；既有 `POST /messages`（携带 `to_account_id`、无既有会话时建立）语义零变化——本接口为 additive 新增，不改其必填集 |
| 18 | 对应 CLI 命令 | `conversation send`（routes.allowlist cli 登记） |
