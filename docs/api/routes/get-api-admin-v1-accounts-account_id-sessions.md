# 查看指定账号设备会话与 Agent 凭证清单（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 查看指定账号设备会话与 Agent 凭证清单（Admin 面）（FG-18 / CT-18） · `adminGetAccountSessions` |
| 2 | 一句话用途 | 查看指定账号的全部脱密设备会话与 Agent 凭证清单，绝不返回令牌原值或哈希 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；目标账号必须存在（不存在 OCH-3001） |
| 4 | 路径与方法 | `GET /api/admin/v1/accounts/{account_id}/sessions`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径参数：`account_id`（必填，UUID v7）；无请求体与查询参数，未知查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminAccountAuthDetail`——account_id / display_name / actor_type / status / banned / device_sessions[]（`AdminDeviceSessionView`）/ agent_credentials[]（`AdminAgentCredentialView`） |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-1007（account_id 格式非法，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（账号不存在或无权限，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单账号脱密认证详情清单） |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用 |
| 15 | 审计 | 读路由不产生 api_request 审计行；严禁输出访问/刷新令牌或摘要 |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（设备会话与凭证脱密展示 / 不含令牌明文与哈希 / 不存在账号 OCH-3001） |
| 17 | 兼容策略 | AdminAccountAuthDetail / AdminDeviceSessionView / AdminAgentCredentialView 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin account-sessions`（routes.allowlist cli 登记） |
