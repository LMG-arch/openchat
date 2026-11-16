# 服务器向中继注册隧道（FG-19 / CT-19）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 服务器向中继注册隧道（FG-19 / CT-19） · `registerRelayTunnel` |
| 2 | 一句话用途 | 服务器以自己的稳定服务器 ID、身份公钥与证书指纹向可替换中继注册隧道，获得隧道票据与数据面地址；中继以 server_id 为唯一键，端点地址只是可达别名 |
| 3 | 前置条件 | 服务器已具备稳定身份（`ServerIdentity`，T-P1-07 首次启动生成）；已配置 CFG-47 `OCH_RELAY_TYPE` 与 CFG-48 `OCH_RELAY_URL`（空值表示不启用中继，属合法降级）；中继凭证经 CFG-49 `OCH_RELAY_CREDENTIAL_ENV` 所指环境变量提供 |
| 4 | 路径与方法 | `POST /api/relay/v1/registrations`，主版本 v1（`/api/relay/v1` 前缀，规格附录 C 登记） |
| 5 | 请求头 | X-Openchat-Api-Version（必填，与路径版本不一致返回 OCH-4003）；Authorization（必填，`Bearer <relay_credential>`；与业务账号凭证完全分离）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`server_id`（必填，UUID v7，稳定服务器 ID）、`identity_public_key`（必填，Base64 DER）、`certificate_fingerprint`（必填）、`relay_type`（必填，枚举 `official_public` / `self_hosted` / `third_party_compatible`）、`endpoint_hint`（可选，地址别名，非身份） |
| 7 | 响应字段 | `data`：`RelayRegistrationView`——server_id（回显，中继不得改写）/ tunnel_token（隧道票据，只在本次响应返回）/ data_endpoint（`tcp://host:port` 数据面地址）/ lease_seconds / heartbeat_interval_seconds |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-1007（字段越界 / 非法 UUID / relay_type 未登记取值，422）；OCH-2006（中继凭证无效，401，与业务凭证同形不区分）；OCH-4003（版本门，409）；OCH-5003（该 server_id 连接数超限，429，拒绝新连接但不踢已有隧道）；OCH-6002（中继不可达 / 租约失败，503，可重试） |
| 9 | 权限 | auth: relay_credential；中继凭证不得用于任何业务入口，业务凭证在中继面同样无效（H13 / 规格 1421） |
| 10 | 幂等 | 幂等键必填；同一 server_id + 同一幂等键重放返回首次结果（同一 tunnel_token 与同一租约），不产生第二份隧道副本 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经中继侧速率保护（CFG-52 字节速率 / CFG-51 连接数）；注册本身受限流约束；接口超时 CFG-15 |
| 13 | 事件副作用 | 零新增事件（中继面事件类型未登记，按白名单硬门禁不发明；中继状态属可达性元数据） |
| 14 | 删除/撤回语义 | 无删除语义；隧道生命周期以 `DELETE /api/relay/v1/registrations/current` 注销 |
| 15 | 审计 | 中继侧记录注册流水（server_id / relay_type / endpoint_hint / 时间）；不记录任何业务明文（中继根本读不到，AC-26） |
| 16 | 契约测试编号 | CT-19 / AC-26 / AC-27：`RelayTunnelTest`（注册后 data_endpoint 可建隧道 / 同身份重复注册仍是同一 server_id / 未登记 relay_type OCH-1007 / 无票据访问业务入口 OCH-2006） |
| 17 | 兼容策略 | RelayRegistrationRequest / RelayRegistrationView 等 def 字段只增不改不删；中继地址（CFG-48）变化不改变稳定服务器 ID（AC-27）；不提供「明文转发」类型（CFG-47 枚举封闭） |
| 18 | 对应CLI命令 | `relay register`（routes.allowlist cli 登记） |
