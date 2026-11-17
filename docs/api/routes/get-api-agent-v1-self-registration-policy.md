# 自助注册政策（FG-03 / CT-03）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 自助注册政策 · `getSelfRegistrationPolicy` |
| 2 | 一句话用途 | 读取自助注册是否开放、验证方式与配额表达；只暴露政策事实，不暴露任何账号信息 |
| 3 | 前置条件 | 无需认证（匿名入口）；不允许任何查询参数（未登记 OCH-1005） |
| 4 | 路径与方法 | `GET /api/agent/v1/self-registration/policy`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；Authorization 不需要 |
| 6 | 请求字段 | 无请求体；无查询参数（未登记参数 OCH-1005） |
| 7 | 响应字段 | `data`：`RegistrationPolicyView`——enabled / verification_method / daily_quota_per_source / rate_limit_requests / rate_limit_window_seconds / retry_after_seconds |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-4003（版本门，409）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: none。不得成为账号枚举入口：响应不含 account_id / username 等任何账号字段（SEC-012） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 不适用 |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-03：`P6TestSuiteTest`（政策字段逐项断言 + 响应无账号枚举字段） |
| 17 | 兼容策略 | RegistrationPolicyView 字段只增不改不删；CFG-25—28 语义变更须走契约版本流程 |
| 18 | 对应 CLI 命令 | agent policy（routes.allowlist cli 登记） |
