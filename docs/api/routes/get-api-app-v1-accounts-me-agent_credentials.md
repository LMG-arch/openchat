# 列出自身账号的 Agent 凭证（App 面）（CHG-031 / FG-04 / CT-04）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 列出自身账号的 Agent 凭证（App 面）（CHG-031 / FG-04 / CT-04） · `listAgentCredentials` |
| 2 | 一句话用途 | 查看当前登录账号名下的全部 Agent 凭证脱密元数据清单（含状态、权限集合、过期时间与最近使用时间） |
| 3 | 前置条件 | 已认证（仅 App 设备会话 `session`，Agent 凭证不可访问）；路径不带 account_id，禁止水平越权（SEC-012） |
| 4 | 路径与方法 | `GET /api/app/v1/accounts/me/agent_credentials`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，设备会话令牌）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体、无查询参数 |
| 7 | 响应字段 | `data`：`AgentCredentialList`——`items` 为 `AgentCredentialView` 列表（credential_id / account_id / status / permission_set / source / expires_at / last_used_at / disabled_at / revoked_at / created_at / updated_at，**永不含明文令牌与哈希摘要**，H23 / SEC-019） |
| 8 | 错误码 | OCH-2001—2004（认证类，401；Agent 凭证直调返回 OCH-2001）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session（严格限定设备会话） |
| 10 | 幂等 | 不适用（读路由） |
| 11 | 分页 | 不分页（受 CFG-30 单号凭证上限约束，直接返回当前账号全量清单） |
| 12 | 限流与超时 | 接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 不适用（只读） |
| 15 | 审计 | 不产生审计行（经访问日志脱密记录，不输出任何令牌） |
| 16 | 契约测试编号 | CT-04（登记编号）：`AgentCredentialRoutesTest`（签发 → 列表脱密 → 用签发令牌调 Agent 面 → 吊销即失效 → 越权同形 OCH-3001 → Agent 凭证不可调 App 签发面）；路由实现 `server/jvm/.../AgentCredentialRoutes.kt` |
| 17 | 兼容策略 | `AgentCredentialView` 字段只增不改不删 |
| 18 | 对应 CLI 命令 | `credential list`（routes.allowlist cli 登记） |
