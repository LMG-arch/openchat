# 分页查询 Agent 自助注册邀请码（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 分页查询 Agent 自助注册邀请码（Admin 面）（FG-18 / CT-18） · `adminListRegistrationInvites` |
| 2 | 一句话用途 | 分页查询已签发的 Agent 自助注册邀请码配额、状态与有效期，绝不返回明文或摘要 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；无路径参数 |
| 4 | 路径与方法 | `GET /api/admin/v1/registration/invites`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；查询参数白名单：`status`（可选，active·exhausted·expired·revoked，越界 OCH-1007）/ `cursor`（可选）/ `limit`（可选，缺省 CFG-39、上限 CFG-40，越界 OCH-1004）；其它查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminInvitePage`——items[]（`AdminInviteView`：invite_id / method / max_uses / used_count / remaining_uses / status / expires_at / revoked_at / created_at）+ next_cursor + total_count |
| 8 | 错误码 | OCH-1004（limit 越界，400）；OCH-1005（查询参数未登记，400）；OCH-1007（status 过滤取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-4004（游标非法或过期，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（按 created_at DESC, invite_id DESC） |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用 |
| 15 | 审计 | 读路由不产生 api_request 审计行；严禁回显邀请码明文与摘要（code_digest） |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（状态过滤 / keyset 游标分页 / 不返回明文与摘要） |
| 17 | 兼容策略 | AdminInvitePage / AdminInviteView 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin invites`（routes.allowlist cli 登记） |
