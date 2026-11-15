# 处置举报（Admin 面）（FG-17 / CT-17）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 处置举报（Admin 面）（FG-17 / CT-17） · `resolveModerationReport` |
| 2 | 一句话用途 | 管理员对举报作出处置决定：resolved（须给 action，追加 moderation_action 流水）或 dismissed（不得带 action）；**处置不冒充账号**（SEC-021 / DoD） |
| 3 | 前置条件 | 已认证（管理员令牌有效）；举报存在（不存在 OCH-3001）；举报状态为 open（重复处置 OCH-4002）；decision=resolved 时 action 必填、decision=dismissed 时 action 必须为空（越界 OCH-1007） |
| 4 | 路径与方法 | `POST /api/admin/v1/moderation/reports/{report_id}/resolution`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径参数：`report_id`（必填，UUID v7）；body：`decision`（必填，resolved·dismissed）/ `action`（resolved 时必填，warn·remove_content·mute·suspend·ban）/ `reason`（必填，处置理由） |
| 7 | 响应字段 | `data`：`ModerationActionView`——action_id / report_id / action / target_account_id / reason / occurred_at |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-1007（字段值越界 / 非法 UUID / 状态过滤取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401，同形不区分原因）；OCH-3001（举报或账号不存在，403）；OCH-4002（举报已处置 / 未封禁账号重复解封，409）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；acted_by 记录管理员身份，**绝不冒充任何账号**（moderation_action.acted_by 不引用 account 表） |
| 10 | 幂等 | 幂等键必填；同一举报重复处置返回 OCH-4002（状态机单向前进），不产生第二条处置流水 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 事件清单零新增：仅承接既有登记项（动态类举报处置经 `moment.report_moderated` 语义）；**不新造** report.created / account.banned 类事件 |
| 14 | 删除/撤回语义 | 不适用（处置流水只追加，永不删除不可改写） |
| 15 | 审计 | 写路由记录恰好一行 api_request 审计（source=admin，credential_id=管理员令牌标识），与处置流水同事务 |
| 16 | 契约测试编号 | CT-17 / SEC-021 / AC-37：`GovernanceTest`（处置不冒充——被处置账号的消息 / 动态作者与内容逐字节不变、无新业务行 / 重复处置 OCH-4002 / dismissed 不带 action） |
| 17 | 兼容策略 | ModerationResolutionRequest / ModerationActionView 字段只增不改不删；ModerationDecision 两态与 ModerationActionType 五态为封闭清单 |
| 18 | 对应CLI命令 | `moderation resolve`（routes.allowlist cli 登记） |
