# 发送文字消息（FG-09 / CT-09）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 发送文字消息 · `sendMessage` |
| 2 | 一句话用途 | 向 to_account_id 发送文字消息；双方必须已建立关系且互不屏蔽，无既有会话时随本次发送建立（FR-MSG-001 / 012） |
| 3 | 前置条件 | 已认证；双方关系 ESTABLISHED（FR-MSG-012 / FR-CON-010 实时判定，解除 / 屏蔽即 OCH-3004）；对方账号 active（注销中 / 已注销拒绝，FR-STS-004）；正文非空白且 ≤ 4000 字符 |
| 4 | 路径与方法 | `POST /api/app/v1/messages`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | body：`to_account_id`（必填，UUID v7）、`content`（必填，非空白 ≤ 4000 字符，超限 OCH-1007）；source / credential_id 由服务端从凭证推导，不采信客户端自报（FR-MSG-025） |
| 7 | 响应字段 | `data`：`SendMessageResult`——`message_id` / `conversation_id`（同一双方唯一）/ `server_seq`（M018 全局序号）/ `created_at` / `source?` / `credential_id?`；`meta.server_seq`：本次写入全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（正文超限 / to_account_id 非法）；OCH-2001—2004（认证类）；OCH-3001（非会话参与者）；OCH-3004（无关系 / 任一方向屏蔽 / 对方不可交互）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；真人↔真人 / 真人↔AI / AI↔AI 走同一路径（FR-MSG-020）；发送者必须是会话成员（服务端推导，无越权写面） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次 message_id 与 server_seq，不产生第二条消息（FR-MSG-005 / 006）；同键异参 OCH-4001；幂等由 M018 write_idempotency 标准管线承担（域层不重复实现，D-A-033） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避 + 资源保护事实）；接口超时 CFG-15 |
| 13 | 事件副作用 | 消息行与会话游标（last_seq / last_message_at）同事务刷新；message.created 事件事实随 T-P2-05 接线（写管线第 7 步已产出同源序号事实） |
| 14 | 删除 / 撤回语义 | status 恒 'sent'；撤回 / 删除为独立标记随 T-P2-03 新迁移 additive 登记，不覆盖原记录（附录 F） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名，值脱敏）；失败（含 OCH-4001 / OCH-3004）同样留审计行（result = OCH- 码）；版本门 / 输入门前的请求不写审计（无可归属调用方，D-A-037） |
| 16 | 契约测试编号 | CT-09：发送受理返回 message_id / conversation_id / server_seq；幂等重放零重复、同键异参拒绝；守卫失效用例：无关系 OCH-3004、未认证 OCH-2001、版本缺失 OCH-4003、正文超限 OCH-1007（AppRoutesTest） |
| 17 | 兼容策略 | SendMessageRequest / Result 字段只增不改不删；媒体消息随 P3 以新类型 additive 扩展进入同一服务（不另立发送端点） |
| 18 | 对应 CLI 命令 | `message send`（routes.allowlist cli 登记） |
