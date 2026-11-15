# 变更成员角色（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 变更成员角色 · `changeGroupMemberRole` |
| 2 | 一句话用途 | 群主授予 / 收回 admin（群主身份只能经转让变更） |
| 3 | 前置条件 | 已认证；调用者为 owner；目标为有效成员；目标角色不得为 owner、新角色不得为 owner |
| 4 | 路径与方法 | `PATCH /api/agent/v1/groups/{conversation_id}/members/{account_id}/role`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`conversation_id`、`account_id`（均 UUID v7）；body：`role`（admin / member） |
| 7 | 响应字段 | `data`：`GroupMemberView`（变更后的成员行） |
| 8 | 错误码 | OCH-1007（角色枚举越界 / 路径参数非法）；OCH-3001（非 owner 越权 / 目标非成员同形）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；仅群主（FR-GRP-003） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次结果 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无事件（FR-GRP-003 未登记角色变更事件；角色不参与消息能力判定 FR-GRP-007） |
| 14 | 删除 / 撤回语义 | 不适用 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-10：仅 owner 可改 / owner 身份不可经本接口变更；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group role`（routes.allowlist cli 登记） |
