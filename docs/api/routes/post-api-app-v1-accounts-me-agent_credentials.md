# 签发自身账号的 Agent 凭证（App 面）（CHG-031 / FG-04 / CT-04）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 签发自身账号的 Agent 凭证（App 面）（CHG-031 / FG-04 / CT-04） · `issueAgentCredential` |
| 2 | 一句话用途 | 由已登录账号本人签发一份独立的 Agent 凭证供外部 AI Agent 通过 `/api/agent/v1/*` 接入协作 |
| 3 | 前置条件 | 已认证（仅 App 设备会话 `session`，Agent 凭证不可自我签发）；账号未封禁且未处于注销冷却期；当前活跃凭证数未达 CFG-30 上限 |
| 4 | 路径与方法 | `POST /api/app/v1/accounts/me/agent_credentials`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，设备会话令牌）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；X-Openchat-Idempotency-Key（必填，写路由） |
| 6 | 请求字段 | `ttl_seconds`（必填，整数 60—31536000，规格 11 禁止永不过期凭证）；`permission_set`（可选，权限名列表，缺省授予默认开放权限集，严禁管理员能力 H08）。字段集封闭（`additionalProperties: false`） |
| 7 | 响应字段 | `data`：`IssuedAgentCredentialView`——`credential`（`AgentCredentialView`）与 `credential_token`（**一次性明文 Bearer Token**，服务端只存 SHA-256 哈希，后续不可再查，H23） |
| 8 | 错误码 | OCH-1007（ttl_seconds 越界或超过 CFG-30 凭证上限，422）；OCH-3005（请求管理员权限或未登记权限，403）；OCH-2001—2004（认证/账号停用，401）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session（严格限定设备会话） |
| 10 | 幂等 | 写路由必带幂等键；同键重放返回首次响应，异参重放返回 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无业务事件（凭证元数据落 `agent_credential` 表） |
| 14 | 删除 / 撤回语义 | 吊销见 DELETE 条目；吊销后已产生业务结果不回滚 |
| 15 | 审计 | 记录审计行（经标准写管线落 `api_request` 脱密记录，不记录明文 token） |
| 16 | 契约测试编号 | CT-04（登记编号）：`AgentCredentialRoutesTest`；路由实现 `server/jvm/.../AgentCredentialRoutes.kt` |
| 17 | 兼容策略 | `IssueAgentCredentialRequest` 新增可选字段走 additive 登记；`IssuedAgentCredentialView` 字段只增不改不删 |
| 18 | 对应 CLI 命令 | `credential issue`（routes.allowlist cli 登记） |
