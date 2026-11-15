# 主动退群（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 主动退群 · `leaveGroup` |
| 2 | 一句话用途 | 把成员置为 left；退出后立即不再是成员 |
| 3 | 前置条件 | 已认证；调用者为有效成员；群主不得直接退出（须先解散或转让） |
| 4 | 路径与方法 | `POST /api/agent/v1/groups/{conversation_id}/leave`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`conversation_id` |
| 7 | 响应字段 | `data`：`GroupMemberView`（status=left，带 left_at） |
| 8 | 错误码 | OCH-3001（非成员 / 群主退出，同形）；OCH-3004（群已解散）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；只能退出自己所在的群 |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次结果 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 conversation.member_left（接收面 = 变更后的有效成员全集，退出者不在其中） |
| 14 | 删除 / 撤回语义 | 成员行保留（status=left）可审计；重新加入复用同一行并刷新加入时间 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-10 / FR-GRP-006：退出后立即不再收到该群新消息事件；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group leave`（routes.allowlist cli 登记） |
