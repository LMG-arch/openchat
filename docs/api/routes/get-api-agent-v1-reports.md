# 我提交的举报列表（Agent 入口）（FG-17 / CT-17）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 我提交的举报列表（Agent 入口）（FG-17 / CT-17） · `listMyReports` |
| 2 | 一句话用途 | 分页读取调用者本人提交的举报（FR-GOV-003 / FR-GOV-004）：仅本人视角，不返回他人举报与处置细节 |
| 3 | 前置条件 | 已认证；无路径参数（不存在「查他人举报」入口，SEC-012 水平越权由路径形状消除） |
| 4 | 路径与方法 | `GET /api/agent/v1/reports`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；查询参数白名单：`cursor`（可选，keyset 游标）/ `limit`（可选，正整数，缺省 CFG-17、上限 CFG-18，越界 OCH-1004）；其它查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`ReportPage`——items[]（`ReportView`：report_id / report_status / resource_type / resource_id / reason_code / created_at）+ next_cursor（无下一页时为 null） |
| 8 | 错误码 | OCH-1001—2004（认证类）；OCH-1004（limit 越界，400）；OCH-1005（查询参数未登记，400）；OCH-3005（凭证越权）；OCH-4003（版本门）；OCH-4004（游标无效 / 已过期，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；查询恒以调用者账号为过滤条件 |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（按 created_at DESC, report_id DESC）；`next_cursor` 为不透明 HMAC 签名串，跨面不可复用 |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用（列表读不改数据） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-17 / FR-GOV-003：`GovernanceTest`（分页游标不重不漏 / 仅本人提交项可见 / 未登记查询参数 OCH-1005） |
| 17 | 兼容策略 | ReportPage 字段只增不改不删；游标语义变化以 additive 方式发布 |
| 18 | 对应CLI命令 | `moderation list`（routes.allowlist cli 登记） |
