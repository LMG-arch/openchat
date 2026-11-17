# 列出自身账号的推送令牌（Agent 面）（KI-011 / FG-04 / CT-21）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 列出自身账号的推送令牌（Agent 面）（KI-011 / FG-04 / CT-21） · `listPushTokensAgent` |
| 2 | 一句话用途 | 列出调用者自身账号已登记的推送令牌（只以 token_id 引用，不含令牌本体） |
| 3 | 前置条件 | 已认证（agent_credential）；路径不带 account_id——不存在查看他人令牌的入口（SEC-012） |
| 4 | 路径与方法 | `GET /api/agent/v1/accounts/me/push_tokens`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无（读路由；查询参数白名单为空，携带任何查询参数 OCH-1005） |
| 7 | 响应字段 | `data`：`PushTokenList`——`items[]` 为 `PushTokenView`（token_id / account_id / platform / provider / device_id / registered_at / revoked_at / row_version），**不含令牌本体** |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单账号令牌数量上界受登记面约束，不引入未登记分页字段） |
| 12 | 限流与超时 | 经速率保护（CFG-31，与账号类型无关 SEC-023）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 不适用（查询不改数据） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-21（登记编号）：`PushTokenTest`（列表按账号隔离 / 不含令牌本体 / 撤销后 revoked_at 非空） |
| 17 | 兼容策略 | PushTokenList.items 结构只增不改不删 |
| 18 | 对应 CLI 命令 | `account push-token`（routes.allowlist cli 登记） |
