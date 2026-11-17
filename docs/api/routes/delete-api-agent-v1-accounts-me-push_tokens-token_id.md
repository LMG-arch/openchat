# 撤销自身账号的一个推送令牌（Agent 面）（KI-011 / FG-04 / CT-21）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 撤销自身账号的一个推送令牌（Agent 面）（KI-011 / FG-04 / CT-21） · `revokePushTokenAgent` |
| 2 | 一句话用途 | 撤销一个推送令牌，使该设备不再收到系统通知（消息入库与事件投递完全不受影响） |
| 3 | 前置条件 | 已认证（agent_credential）；路径不带 account_id，只能撤销调用者自身账号的令牌（SEC-012 / SEC-015） |
| 4 | 路径与方法 | `DELETE /api/agent/v1/accounts/me/push_tokens/{token_id}`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；X-Openchat-Idempotency-Key（必填，写路由） |
| 6 | 请求字段 | 路径参数 `token_id`（UUID v7，令牌登记行 ID，不是厂商令牌本体）；非法 UUID 形状 OCH-1007 |
| 7 | 响应字段 | `data`：撤销后的 `PushTokenView`（`revoked_at` 非空，`row_version` 自增；不含令牌本体） |
| 8 | 错误码 | OCH-1007（token_id 形状非法，422）；OCH-3001（他人令牌与不存在同形，403，不暴露资源存在性）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 写路由必带幂等键；重复撤销幂等成功（返回已撤销的同一行，不报 404） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经速率保护（CFG-31，与账号类型无关 SEC-023）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（撤销令牌不写业务事件） |
| 14 | 删除 / 撤回语义 | 撤销保留行可追溯（`revoked_at` 非空，行永久保留、不删除，与 M030 / M031 / M033 同口径）；撤销令牌不改变任何业务事实：消息、事件投递、会话与授权判定一律照常（规格 637 行） |
| 15 | 审计 | 写路由经标准写管线产生 api_request 审计行（source / credential_id 必填，H06） |
| 16 | 契约测试编号 | CT-21（登记编号）：`PushTokenTest`（撤销后推送不再投递 / 重复撤销幂等 / 他人令牌同形 OCH-3001） |
| 17 | 兼容策略 | 撤销语义与 PushTokenView 的 revoked_at 字段只增不改不删 |
| 18 | 对应 CLI 命令 | `account push-token`（routes.allowlist cli 登记） |
