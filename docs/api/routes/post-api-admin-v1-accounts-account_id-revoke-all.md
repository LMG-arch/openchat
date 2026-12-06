# 强制下线：一键吊销账号全部设备会话与 Agent 凭证（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 强制下线：一键吊销账号全部设备会话与 Agent 凭证（Admin 面）（FG-18 / CT-18） · `adminRevokeAccountAll` |
| 2 | 一句话用途 | 管理员强制指定账号全端下线：撤销全部活跃设备会话并吊销全部 Agent 凭证，经失效总线即时断链 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；需携带幂等键；目标账号必须存在（不存在 OCH-3001） |
| 4 | 路径与方法 | `POST /api/admin/v1/accounts/{account_id}/revoke-all`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径参数：`account_id`（必填，UUID v7）；无请求体与查询参数，未知查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminRevokeAllResult`——account_id / revoked_sessions / revoked_credentials / revoked_at |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-1007（account_id 格式非法，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（账号不存在或无权限，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 幂等键必填（X-Openchat-Idempotency-Key；对已全部撤销账号重复调用幂等成功，计数为 0） |
| 11 | 分页 | 不分页（单账号批量撤销操作） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 触发 CredentialInvalidationBus 失效广播并断开对应 WebSocket；不新增业务事件行 |
| 14 | 删除/撤回语义 | **即时生效**：调用后原有设备会话令牌与 Agent 凭证下一笔请求一律拒绝（OCH-2003 / OCH-2004）；账号与历史消息原样保留 |
| 15 | 审计 | 写操作写入 api_request 审计行（source=admin，记录撤销会话/凭证数量摘要） |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（一键下线后原设备会话与 Agent 凭证立即 401 / 重复调用幂等返回 0） |
| 17 | 兼容策略 | AdminRevokeAllResult 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin account-revoke-all`（routes.allowlist cli 登记） |
