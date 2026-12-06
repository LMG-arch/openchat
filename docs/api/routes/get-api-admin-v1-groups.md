# 管理员群组全景分页列表（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 管理员群组全景分页列表（Admin 面）（FG-18 / CT-18） · `adminListGroups` |
| 2 | 一句话用途 | 分页查询全站群聊元信息、群主显示名、有效成员数与最后消息序号，不读取聊天正文 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；无路径参数 |
| 4 | 路径与方法 | `GET /api/admin/v1/groups`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；查询参数白名单：`q`（可选，匹配群名 / 群 ID / 群主名）/ `status`（可选，active·dissolved，越界 OCH-1007）/ `cursor`（可选）/ `limit`（可选，缺省 CFG-39、上限 CFG-40，越界 OCH-1004）；其它查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminGroupPage`——items[]（`AdminGroupSummary`：conversation_id / name / status / created_by / created_by_display_name / active_member_count / total_member_count / last_seq / last_message_at / created_at / updated_at）+ next_cursor + total_count |
| 8 | 错误码 | OCH-1004（limit 越界，400）；OCH-1005（查询参数未登记，400）；OCH-1007（过滤取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-4004（游标非法或过期，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（按 created_at DESC, conversation_id DESC） |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用（仅只读查询群资料与成员计数） |
| 15 | 审计 | 读路由不产生 api_request 审计行；不返回群聊天消息内容 |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（关键词筛选 / 状态过滤 / 成员计数 / keyset 游标不重不漏） |
| 17 | 兼容策略 | AdminGroupPage / AdminGroupSummary 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin groups`（routes.allowlist cli 登记） |
