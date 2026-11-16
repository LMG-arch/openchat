# 当前端点与流量状态（FG-19 / CT-19）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 当前端点与流量状态（FG-19 / CT-19） · `getRelayEndpoint` |
| 2 | 一句话用途 | 返回该服务器身份在中继侧的当前端点、隧道状态与流量计数；只含连接元数据、流量与时间，不含任何业务明文 |
| 3 | 前置条件 | 已认证（中继凭证有效）；身份未注册时返回 `state=unregistered` 的同形回执，不泄漏是否存在 |
| 4 | 路径与方法 | `GET /api/relay/v1/endpoints/current`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <relay_credential>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无 body；无查询参数（未登记查询参数一律 OCH-1005） |
| 7 | 响应字段 | `data`：`RelayEndpointView`——server_id / relay_type / endpoint_hint（可选）/ state（`online` / `expired` / `unregistered`）/ connections / bytes_in / bytes_out |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-2006（中继凭证无效，401）；OCH-4003（版本门，409） |
| 9 | 权限 | auth: relay_credential；中继凭证与业务账号凭证完全分离（H13） |
| 10 | 幂等 | 读接口，不适用幂等键 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 读路由经读面速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 零新增事件 |
| 14 | 删除/撤回语义 | 无删除语义 |
| 15 | 审计 | 读接口不写审计行（与既有读面口径一致） |
| 16 | 契约测试编号 | CT-19 / AC-26：`RelayTunnelTest`（流量计数随隧道实际字节单调增且只计密文字节 / state 与租约一致 / 响应体内不含任何业务字段） |
| 17 | 兼容策略 | RelayEndpointView 字段只增不改不删；新增状态取值属 additive，旧读取面按未知值安全降级（规格 10.4） |
| 18 | 对应CLI命令 | `relay endpoint show`（routes.allowlist cli 登记） |
