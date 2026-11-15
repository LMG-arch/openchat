# 群成员列表（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 群成员列表 · `listGroupMembers` |
| 2 | 一句话用途 | 读取群成员记录；默认只返回有效成员，可选附带退出 / 移除历史行供审计 |
| 3 | 前置条件 | 已认证；调用者必须是当前有效成员；conversation_id 为 UUID v7 |
| 4 | 路径与方法 | `GET /api/agent/v1/groups/{conversation_id}/members`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`conversation_id`；query：`include_inactive`（可选，true 时含 left / removed 行） |
| 7 | 响应字段 | `data`：`GroupMemberList`——items（GroupMemberView 数组）/ active_member_count |
| 8 | 错误码 | OCH-1005（查询参数未登记）；OCH-1007（路径参数非法）；OCH-3001（非成员同形）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；仅当前有效成员（不暴露成员构成） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（成员上限 100，单页返回） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 被移除 / 已退出成员默认不出现；include_inactive=true 时以审计行出现（FR-GRP-003） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-10 / AC-20：移除后立即从有效成员列表消失 / 审计行可查；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group members`（routes.allowlist cli 登记） |
