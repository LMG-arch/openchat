# 管理员操作与接口审计日志（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 管理员操作与接口审计日志（Admin 面）（FG-18 / CT-18） · `adminListAuditLogs` |
| 2 | 一句话用途 | 分页查看全站脱密接口调用与管理操作审计流水（api_request），便于运维排查与安全审计 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；无路径参数 |
| 4 | 路径与方法 | `GET /api/admin/v1/audit/logs`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；查询参数白名单：`source`（可选，app·agent·web·admin，越界 OCH-1007）/ `result`（可选，如 ok 或 OCH-*）/ `cursor`（可选）/ `limit`（可选，缺省 CFG-39、上限 CFG-40，越界 OCH-1004）；其它查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminAuditLogPage`——items[]（`AdminAuditLogItem`：request_id / source / account_id / credential_id / endpoint / result / occurred_at）+ next_cursor |
| 8 | 错误码 | OCH-1004（limit 越界，400）；OCH-1005（查询参数未登记，400）；OCH-1007（source 取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-4004（游标非法或过期，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（按 occurred_at DESC, request_id DESC） |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用 |
| 15 | 审计 | 读路由不产生新 api_request 审计行；仅返回脱密摘要，绝不返回请求体明文与密钥 |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（来源过滤 / 游标分页 / 管理端写入即时可见） |
| 17 | 兼容策略 | AdminAuditLogPage / AdminAuditLogItem 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin audit-logs`（routes.allowlist cli 登记） |
