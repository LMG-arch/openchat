# 吊销 Agent 自助注册邀请码（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 吊销 Agent 自助注册邀请码（Admin 面）（FG-18 / CT-18） · `adminRevokeRegistrationInvite` |
| 2 | 一句话用途 | 幂等吊销指定 Agent 自助注册邀请码，吊销后即时失效（OCH-2005） |
| 3 | 前置条件 | 已认证（管理员令牌有效）；需携带幂等键；目标邀请码必须存在（不存在 OCH-3001） |
| 4 | 路径与方法 | `DELETE /api/admin/v1/registration/invites/{invite_id}`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径参数：`invite_id`（必填，UUID v7）；无请求体与查询参数，未知查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminInviteView`——invite_id / method / max_uses / used_count / remaining_uses（0）/ status（revoked）/ expires_at / revoked_at / created_at |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（未知查询参数，400）；OCH-1007（invite_id 格式非法，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（邀请码不存在或无权限，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 幂等键必填（X-Openchat-Idempotency-Key；对已吊销邀请码重复 DELETE 幂等返回现状） |
| 11 | 分页 | 不分页（单对象状态置位） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无业务事件 |
| 14 | 删除/撤回语义 | 软吊销（设置 `revoked_at`），历史记录保留供审计追溯；吊销后立即拒绝消费 |
| 15 | 审计 | 写操作写入 api_request 审计行（source=admin） |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（吊销后状态变 revoked / 重复吊销幂等 / 不存在 OCH-3001） |
| 17 | 兼容策略 | AdminInviteView 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin invites`（routes.allowlist cli 登记） |
