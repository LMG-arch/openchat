# 群详情（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 群详情 · `getGroup` |
| 2 | 一句话用途 | 按会话 ID 读取群视图；逐次校验调用者当前成员资格 |
| 3 | 前置条件 | 已认证；conversation_id 为 UUID v7（非法 OCH-1007）；调用者必须是当前有效成员 |
| 4 | 路径与方法 | `GET /api/agent/v1/groups/{conversation_id}`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`conversation_id`（必填，UUID v7） |
| 7 | 响应字段 | `data`：`GroupView` |
| 8 | 错误码 | OCH-1007（路径参数非法）；OCH-3001（非成员 / 群不存在同形，不暴露存在性）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；非成员同形 OCH-3001（FR-GRP-006 / AC-20） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 已解散群按状态 OCH-3004 拒绝（不返回已解散群视图） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-10：成员可读 / 非成员与不存在同形 OCH-3001；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group get`（routes.allowlist cli 登记） |
