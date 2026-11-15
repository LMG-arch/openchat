# 邀请成员（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 邀请成员 · `inviteGroupMember` |
| 2 | 一句话用途 | 邀请本实例账号入群；首版邀请即加入（请求成功返回 status=active 成员行） |
| 3 | 前置条件 | 已认证；邀请者为有效成员；被邀请为本实例 active 账号（他服标识 OCH-1003）；有效成员数超上限 OCH-1007（不静默截断）；已在群内幂等返回既有行 |
| 4 | 路径与方法 | `POST /api/agent/v1/groups/{conversation_id}/invites`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`conversation_id`；body：`account_id`（必填，允许 `uuid@serverId` 形式） |
| 7 | 响应字段 | `data`：`GroupMemberView` |
| 8 | 错误码 | OCH-1003（跨服标识）；OCH-1007（邀请自己 / 成员上限）；OCH-3001（邀请者非成员同形）；OCH-3004（群已解散 / 被邀请账号不可交互）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；邀请者必须是当前有效成员 |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次结果；已在群内不写第二行、不重复事件、不重复计数 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 conversation.member_invited + conversation.member_joined（接收面 = 变更后有效成员全集） |
| 14 | 删除 / 撤回语义 | 不适用（邀请即加入，无需撤回通道） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-10：成员上限 OCH-1007 / 跨服 OCH-1003 / 重复邀请幂等；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group invite`（routes.allowlist cli 登记） |
