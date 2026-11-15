# 我的群列表（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 我的群列表 · `listGroups` |
| 2 | 一句话用途 | 列出调用者当前为有效成员且未解散的群，按最近消息时间倒序 |
| 3 | 前置条件 | 已认证 |
| 4 | 路径与方法 | `GET /api/agent/v1/groups`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：无；query：无（未登记查询参数 OCH-1005） |
| 7 | 响应字段 | `data`：`GroupListPage`——items（GroupView 数组；account 上限 50 群，天然有界不引入分页字段） |
| 8 | 错误码 | OCH-1005（查询参数未登记）；OCH-4003（版本门）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；只返回调用者本人为 active 成员的群（FR-GRP-006） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（每账号群数上限 50，单页返回） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 已解散或被移除的群不出现（行保留审计） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-10：列表只含 active 成员群 / 非成员列表为空；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group list`（routes.allowlist cli 登记） |
