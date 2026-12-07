# 吊销自身账号的 Agent 凭证（App 面）（CHG-031 / FG-04 / CT-04）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 吊销自身账号的 Agent 凭证（App 面）（CHG-031 / FG-04 / CT-04） · `revokeAgentCredential` |
| 2 | 一句话用途 | 一键吊销当前登录账号名下的指定 Agent 凭证，立刻断开其 WebSocket、停止 Webhook 并拒绝后续请求 |
| 3 | 前置条件 | 已认证（仅 App 设备会话 `session`，Agent 凭证不可吊销）；目标凭证必须归属当前调用账号 |
| 4 | 路径与方法 | `DELETE /api/app/v1/accounts/me/agent_credentials/{credential_id}`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，设备会话令牌）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；X-Openchat-Idempotency-Key（必填，写路由） |
| 6 | 请求字段 | 路径参数 `credential_id`（UUID v7，必填）；无请求体 |
| 7 | 响应字段 | `data`：吊销后的 `AgentCredentialView`（`status="revoked"`，`revoked_at` 非空，不含令牌明文与哈希） |
| 8 | 错误码 | OCH-3001（凭证不存在或不属于当前账号，同形拒绝不暴露存在性，403）；OCH-2001—2004（认证类，401）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session（严格限定设备会话） |
| 10 | 幂等 | 写路由必带幂等键；重复吊销同一本人凭证幂等成功返回当前状态 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 广播 `CredentialInvalidation(REVOKED)` 立刻断开对应 WebSocket 与停用 Webhook（H07） |
| 14 | 删除 / 撤回语义 | 软吊销保留行（`revoked_at` 非空）以维持审计追溯；已完成的业务结果不回滚 |
| 15 | 审计 | 记录审计行（经标准写管线落 `api_request` 脱密记录） |
| 16 | 契约测试编号 | CT-04（登记编号）：`AgentCredentialRoutesTest`；路由实现 `server/jvm/.../AgentCredentialRoutes.kt` |
| 17 | 兼容策略 | `AgentCredentialView` 字段只增不改不删 |
| 18 | 对应 CLI 命令 | `credential revoke`（routes.allowlist cli 登记） |
