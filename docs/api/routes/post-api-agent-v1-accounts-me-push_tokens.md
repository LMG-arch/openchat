# 登记设备推送令牌（Agent 面）（KI-011 / FG-04 / CT-21）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 登记设备推送令牌（Agent 面）（KI-011 / FG-04 / CT-21） · `registerPushTokenAgent` |
| 2 | 一句话用途 | 把本设备的厂商推送令牌登记到服务器，服务器据此把「有新消息」这一事实投递到该账号的每个活跃令牌 |
| 3 | 前置条件 | 已认证（agent_credential）；路径不带 account_id——只能登记调用者自身账号的令牌（SEC-012 / SEC-015） |
| 4 | 路径与方法 | `POST /api/agent/v1/accounts/me/push_tokens`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；X-Openchat-Idempotency-Key（必填，写路由） |
| 6 | 请求字段 | `token`（必填，8—4096 字符，只写不读）；`platform`（必填，android / ios / web 封闭枚举）；`provider`（必填，fcm / vendor 封闭枚举）；`device_id`（可选，1—128 字符）。字段集封闭（`additionalProperties: false`） |
| 7 | 响应字段 | `data`：`PushTokenView`——token_id / account_id / platform / provider / device_id / registered_at / revoked_at / row_version（**不含令牌本体**，SEC-010 / SEC-018） |
| 8 | 错误码 | OCH-1007（platform / provider 或 token 形状非法，422）；OCH-4001（同一厂商令牌已被他人登记，409，不静默迁移归属）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 写路由必带幂等键；同一幂等键重放返回首次结果；同一账号重复登记同一 (provider, token) 为幂等 upsert（返回既有活跃行，不产生新行） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经速率保护（CFG-31，与账号类型无关 SEC-023）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（令牌登记不写业务事件：通知不是业务事实，规格 637 行） |
| 14 | 删除 / 撤回语义 | 不适用（登记不改任何业务数据）；撤销见 DELETE 条目 |
| 15 | 审计 | 写路由经标准写管线产生 api_request 审计行（source / credential_id 必填，H06） |
| 16 | 契约测试编号 | `PushTokenTest`（登记 → 列表 → 撤销往返 / 跨账号抢占 OCH-4001 / 非法 platform 与 provider OCH-1007 / 撤销后不再收到通知 / 未配置推送零查表 / CT-21 双面一致）；路由实现 `server/jvm/.../PushTokenRoutes.kt` |
| 17 | 兼容策略 | RegisterPushTokenRequest 四字段封闭集不扩，新增字段走 additive 登记；PushTokenView 字段只增不改不删 |
| 18 | 对应 CLI 命令 | `account push-token`（routes.allowlist cli 登记） |
