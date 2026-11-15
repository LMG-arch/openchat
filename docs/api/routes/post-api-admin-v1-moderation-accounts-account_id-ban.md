# 封禁账号（Admin 面）（FG-17 / CT-17）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 封禁账号（Admin 面）（FG-17 / CT-17） · `banAccount` |
| 2 | 一句话用途 | 封禁指定账号：追加 ban 处置流水 + 吊销该账号全部 Agent 凭证与设备会话（即时生效，AC-13 / H17） |
| 3 | 前置条件 | 已认证（管理员令牌有效）；目标账号存在（不存在 OCH-3001）；关联举报存在（M031 report_id 必填 UNIQUE）；账号当前未封禁（重复封禁 OCH-4002） |
| 4 | 路径与方法 | `POST /api/admin/v1/moderation/accounts/{account_id}/ban`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径参数：`account_id`（必填，UUID v7）；body：`report_id`（必填，关联举报，UUID v7）/ `reason`（必填，封禁理由） |
| 7 | 响应字段 | `data`：`AccountBanView`——account_id / banned（true）/ banned_at / lifted_at（null）/ reason |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-1007（字段值越界 / 非法 UUID / 状态过滤取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401，同形不区分原因）；OCH-3001（举报或账号不存在，403）；OCH-4002（举报已处置 / 未封禁账号重复解封，409）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；封禁状态由 `governance_account_ban` 单行承载（M033），处置流水追加至 M031，两者同事务 |
| 10 | 幂等 | 幂等键必填；对已封禁账号重复封禁返回 OCH-4002（不重复追加处置流水） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无新增事件（`account.banned` 未登记，不发明）：封禁即时生效靠凭证 / 会话吊销，不依赖事件投递 |
| 14 | 删除/撤回语义 | **即时生效**：同事务内 `AgentCredentialService.revokeAllForAccount` + `DeviceSessionService.revokeAllForAccount`；封禁不删除任何业务数据（资料 / 关系 / 消息 / 动态原样保留） |
| 15 | 审计 | 写路由记录恰好一行 api_request 审计（source=admin），与封禁行、处置流水、凭证吊销同事务 |
| 16 | 契约测试编号 | CT-17 / AC-13 / AC-37：`GovernanceTest`（封禁后 Agent 下一笔写 OCH-2004 / 设备会话立即失效 / 已封禁重复封禁 OCH-4002 / 四种主体组合双向可封禁） |
| 17 | 兼容策略 | AccountBanRequest / AccountBanView 字段只增不改不删；封禁为独立单行状态表，不向 account 表新增列（避免破坏性迁移） |
| 18 | 对应CLI命令 | `moderation ban`（routes.allowlist cli 登记） |
