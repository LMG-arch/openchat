# 建群（FG-10 / CT-10）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 建群 · `createGroup` |
| 2 | 一句话用途 | 创建群会话并把创建者登记为 owner，可选携带首批成员；返回 GroupView |
| 3 | 前置条件 | 已认证；name 非空白且 ≤ 64 字（OCH-1007）；首批成员均为本实例 active 账号（他服标识 OCH-1003）；每账号群数上限与群成员上限由服务端注入（19.2 基线 50 / 100，超限 OCH-1007） |
| 4 | 路径与方法 | `POST /api/agent/v1/groups`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`name`（必填）、`member_account_ids`（可选，首批成员，去重幂等） |
| 7 | 响应字段 | `data`：`GroupView`——conversation_id / type=group / name / created_by / status / active_member_count / last_seq / created_at |
| 8 | 错误码 | OCH-1003（跨服成员标识）；OCH-1007（名称非法 / 群数或成员数超限）；OCH-3004（创建者账号不可交互）；OCH-4001（幂等键同键异参）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；创建者归属取凭证绑定账号，请求体不接受作者字段 |
| 10 | 幂等 | 幂等键必填：同键同参重放返回同一 conversation_id，不产生第二个群、不重复计数 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 conversation.group_created（接收面 = 建群后有效成员全集）；首批成员逐条复用邀请路径，另发 member_invited + member_joined |
| 14 | 删除 / 撤回语义 | 建群失败整体回滚不留半成品群；删除走 DELETE /groups/{conversation_id}（解散） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-10：建群返回 owner 群视图 / 幂等重放不重复计数 / 50 群上限 OCH-1007 / 跨服 OCH-1003；路由实现 `server/jvm/.../GroupRoutes.kt`，测试 `GroupRoutesTest` |
| 17 | 兼容策略 | GroupView / GroupMemberView / GroupListPage 字段只增不改不删；GroupRole 三态与 GroupMemberStatus 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `group create`（routes.allowlist cli 登记） |
