# 服务器管理全景仪表盘（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 服务器管理全景仪表盘（Admin 面）（FG-18 / CT-18） · `adminGetServerDashboard` |
| 2 | 一句话用途 | 汇总服务器元信息、宿主机与 JVM 运行态、数据目录占用、全站业务统计、运行阈值及当前前端展示控制配置 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；无路径参数 |
| 4 | 路径与方法 | `GET /api/admin/v1/server/dashboard`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；无已登记查询参数；任何未登记查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminServerDashboard`——generated_at / metadata（含 client_config）/ runtime（AdminRuntimeInfo）/ stats（AdminDomainStats）/ limits（AdminRuntimeLimits）/ client_config（ClientDisplayConfig）/ daily_trends[]（可选，近7天 UTC 按日统计 AdminDailyTrendPoint） |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-1007（输入格式不合法，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08：设备会话与 Agent 凭证在此前缀下 401） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不适用（单对象仪表盘快照） |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用 |
| 15 | 审计 | 读路由不产生 api_request 审计行；绝不暴露任何凭证、私钥或口令原值 |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（H08 非管理员 401 隔离 / 运行指标与全站统计准确性） |
| 17 | 兼容策略 | AdminServerDashboard 子对象字段只增不改不删 |
| 18 | 对应CLI命令 | `admin dashboard`（routes.allowlist cli 登记） |
