# 管理员举报队列（Admin 面）（FG-17 / CT-17）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 管理员举报队列（Admin 面）（FG-17 / CT-17） · `listModerationReports` |
| 2 | 一句话用途 | 分页读取待办与已处置举报队列，供人工处置（FR-GOV-002：不做自动处置，处置由管理员发起） |
| 3 | 前置条件 | 已认证（管理员令牌有效）；无路径参数 |
| 4 | 路径与方法 | `GET /api/admin/v1/moderation/reports`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；查询参数白名单：`status`（可选，open·resolved·dismissed·withdrawn；越界 OCH-1007）/ `cursor`（可选）/ `limit`（可选，缺省 CFG-17、上限 CFG-18，越界 OCH-1004）；其它查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`AdminReportPage`——items[]（`AdminReportView`：report_id / report_status / resource_type / resource_id / conversation_id / reporter_account_id / target_account_id / reason_code / reason_detail / created_at / resolved_at）+ next_cursor |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-1007（字段值越界 / 非法 UUID / 状态过滤取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401，同形不区分原因）；OCH-3001（举报或账号不存在，403）；OCH-4002（举报已处置 / 未封禁账号重复解封，409）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（账号凭证与 Agent 凭证在此前缀下 401） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（按 created_at DESC, report_id DESC） |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用（列表读不改数据） |
| 15 | 审计 | 读路由不产生 api_request 审计行（管理面写操作必留 api_request 审计行，见第 15 项） |
| 16 | 契约测试编号 | CT-17 / FR-GOV-002：`GovernanceTest`（状态过滤 / 游标分页不重不漏 / 非管理员令牌 401 / 未登记查询参数 OCH-1005） |
| 17 | 兼容策略 | AdminReportPage / AdminReportView 字段只增不改不删；最小必要原则——不额外暴露被举报内容正文 |
| 18 | 对应CLI命令 | `moderation list`（routes.allowlist cli 登记） |
