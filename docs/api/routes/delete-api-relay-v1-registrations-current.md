# 注销当前隧道（FG-19 / CT-19）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 注销当前隧道（FG-19 / CT-19） · `deregisterRelayTunnel` |
| 2 | 一句话用途 | 注销该服务器身份在中继侧的隧道与租约；只影响可达性，不改变本地服务器身份与数据 |
| 3 | 前置条件 | 已认证（中继凭证有效）；该 server_id 未注册时也幂等返回 `deregistered=true`，不泄漏存在性 |
| 4 | 路径与方法 | `DELETE /api/relay/v1/registrations/current`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <relay_credential>`）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选） |
| 6 | 请求字段 | 无 body；身份取自中继凭证绑定关系（**路径不带 server_id**，杜绝水平越权） |
| 7 | 响应字段 | `data`：`RelayDeregistrationView`——server_id / deregistered（重复注销仍 true） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-2006（中继凭证无效，401）；OCH-4003（版本门，409）；OCH-5001（限流，429） |
| 9 | 权限 | auth: relay_credential；中继凭证与业务账号凭证完全分离（H13） |
| 10 | 幂等 | 幂等键必填；重复注销返回同一 true，不产生第二次副作用（既有隧道与租约状态不变） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-52）；接口超时 CFG-15 |
| 13 | 事件副作用 | 零新增事件 |
| 14 | 删除/撤回语义 | 注销 = 隧道与租约失效；**服务器身份、账号、消息、动态、媒体一律不动**（AC-27「中继不可用局域网仍可用」的结构保证：本地身份与数据是本地事实） |
| 15 | 审计 | 中继侧记录注销流水（server_id / 时间） |
| 16 | 契约测试编号 | CT-19 / AC-27：`RelayTunnelTest`（注销后 state=unregistered / 重复注销幂等 / 注销不改变 server_id 与身份公钥 / 注销后同机与局域网通路不受影响） |
| 17 | 兼容策略 | RelayDeregistrationView 字段只增不改不删；注销语义不放宽为「批量注销」 |
| 18 | 对应CLI命令 | `relay deregister`（routes.allowlist cli 登记） |
