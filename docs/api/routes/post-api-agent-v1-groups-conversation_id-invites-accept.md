# 接受入群（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 接受入群 · `acceptGroupInvite` |
| 2 | 一句话用途 | 首版邀请即加入，本操作按幂等确认实现：已是有效成员返回该成员行 |
| 3 | 前置条件 | 已认证；`account_id` 必须是调用者本人；调用者须已是该群有效成员（否则同形 OCH-3001，不提供凭群 ID 自助入群通道） |
| 4 | 路径与方法 | `POST /api/agent/v1/groups/{conversation_id}/invites/accept`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`conversation_id`；body：`account_id`（必填，必须是本人） |
| 7 | 响应字段 | `data`：`GroupMemberView` |
| 8 | 错误码 | OCH-3001（非本人代接受越权 / 非成员 / 群不存在同形）；OCH-3004（群已解散）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；只能接受发给本账号的邀请 |
| 10 | 幂等 | 幂等键必填：重复接受返回同一成员行，不写第二行、不重复发射事件 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无新增事件（邀请时已发 member_joined；接受为确认语义，不重复发射） |
| 14 | 删除 / 撤回语义 | 不适用 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-10：接受幂等 / 代他人接受 OCH-3001；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group accept`（routes.allowlist cli 登记） |
