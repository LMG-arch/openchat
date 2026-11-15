# 群资料变更（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 群资料变更 · `renameGroup` |
| 2 | 一句话用途 | 修改群名称（FR-GRP-003 群资料变更） |
| 3 | 前置条件 | 已认证；调用者为 owner 或 admin；群未解散；名称非空白且 ≤ 64 字 |
| 4 | 路径与方法 | `PATCH /api/agent/v1/groups/{conversation_id}`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`conversation_id`；body：`name`（必填） |
| 7 | 响应字段 | `data`：`GroupView`（改名后的视图） |
| 8 | 错误码 | OCH-1007（名称非法）；OCH-3001（非成员 / 非 owner·admin 越权同形）；OCH-3004（群已解散）；OCH-4001（幂等键同键异参）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；仅群主或管理员（越权同形 OCH-3001） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回首次改名结果，不产生第二个版本 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 conversation.group_updated（接收面 = 当前有效成员全集） |
| 14 | 删除 / 撤回语义 | 不适用（群资料随群行保留审计） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-10：owner·admin 可改 / 普通成员与解散后拒绝；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group rename`（routes.allowlist cli 登记） |
