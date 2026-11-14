# 撤回消息（FG-09 / CT-09 / FR-MSG-013 / H19）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 撤回消息 · `recallMessage` |
| 2 | 一句话用途 | 发送者本人在 CFG-38 窗口内撤回自己发送的消息，对双方生效——双方历史 / 搜索 / 会话摘要均降级为「已撤回」占位，原文不再经接口下发（FR-MSG-013） |
| 3 | 前置条件 | 已认证；调用者是该消息所属会话成员；调用者是消息发送者本人（非发送者 OCH-3001）；消息发送后未超过 OCH_MESSAGE_RECALL_WINDOW_SECONDS（CFG-38，规格 19.2 冻结值 120 秒）窗口 |
| 4 | 路径与方法 | `DELETE /api/app/v1/messages/{message_id}`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，OCH-2001—2004）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径参数：`message_id`（必填，UUID v7，非法 OCH-1007）；无请求体 |
| 7 | 响应字段 | `data`：`MessageRecallInfo`——`message_id` / `conversation_id` / `recalled_by` / `server_seq`（撤回标记的全局写入序号，即 /sync 游标锚点）/ `recalled_at` / `source?` / `credential_id?`；`meta.server_seq`：本次写入全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（message_id 非 UUID v7）；OCH-2001—2004（认证类）；OCH-3001（消息不存在 / 非会话成员 / 非发送者本人，同一语义不泄露存在性）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-4007（撤回窗口已过，明确拒绝不假装撤回成功）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；仅发送者本人可撤回（真人发送者与 Agent 发送者同一判定，AC-07 对等）；撤回窗口判定只用服务端时间与消息行服务端记录，禁止客户端时钟（R28） |
| 10 | 幂等 | 幂等键必填（标准写管线）：同键同参重放返回首次撤回标记；已撤回消息重复撤回幂等返回既有标记（FR-MSG-005 / 006 口径）；同键异参 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 撤回标记行与全局序号同事务落库；recall 变更进入 /sync 变更流（对双方设备生效）；message.recalled 事件事实随 T-P2-05 接线 |
| 14 | 删除 / 撤回语义 | 撤回写 message_recall 独立标记，不覆盖 message 原记录（附录 F）；message.status 保持受理语义 'sent'，撤回状态在读取视角合成（status=recalled、content 恒「已撤回」）；与仅自己删除（DELETE /messages/{id}/self_view）是两个语义两个接口，禁止合并（H19，规格反模式 21） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名，值脱敏）；失败（含 OCH-4007 超窗）同样留审计行；版本门 / 输入门前的请求不写审计（D-A-037） |
| 16 | 契约测试编号 | CT-09：窗口内撤回成功且双方读取视角降级；超窗 OCH-4007 明确拒绝；非发送者 OCH-3001；重复撤回幂等；撤回后引用 / 转发来源不可读（AppRoutesTest / MessageLifecycleDomainServiceTest） |
| 17 | 兼容策略 | MessageRecallInfo 字段只增不改不删；delete_type / 窗口配置语义只紧不松 |
| 18 | 对应 CLI 命令 | `message recall`（routes.allowlist cli 登记） |
