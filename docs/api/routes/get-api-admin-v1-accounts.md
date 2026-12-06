# 管理员账号总览分页列表（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 管理员账号总览分页列表（Admin 面）（FG-18 / CT-18） · `adminListAccounts` |
| 2 | 一句话用途 | 分页查询全站账号及在线状态、封禁标识、活跃会话数与活跃凭证数概览 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；无路径参数 |
| 4 | 路径与方法 | `GET /api/admin/v1/accounts`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；查询参数白名单：`q`（可选，匹配 username / display_name / account_id）/ `actor_type`（可选，human·ai，越界 OCH-1007）/ `status`（可选，active·deactivating·deactivated，越界 OCH-1007）/ `cursor`（可选）/ `limit`（可选，缺省 CFG-39、上限 CFG-40，越界 OCH-1004）；其它查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminAccountPage`——items[]（`AdminAccountSummary`：account_id / username / display_name / actor_type / status / register_channel / presence_state / banned / active_session_count / active_credential_count / created_at / updated_at）+ next_cursor + total_count |
| 8 | 错误码 | OCH-1004（limit 越界，400）；OCH-1005（查询参数未登记，400）；OCH-1007（过滤取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-4004（游标非法或过期，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（按 created_at DESC, account_id DESC） |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用 |
| 15 | 审计 | 读路由不产生 api_request 审计行；严格脱密，不返回口令哈希或会话/凭证令牌明文 |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（关键词筛选 / 类型与状态过滤 / keyset 游标不重不漏 / 脱密边界） |
| 17 | 兼容策略 | AdminAccountPage / AdminAccountSummary 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin accounts`（routes.allowlist cli 登记） |
