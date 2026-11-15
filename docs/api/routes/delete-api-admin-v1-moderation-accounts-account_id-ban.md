# 解封账号（Admin 面）（FG-17 / CT-17）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 解封账号（Admin 面）（FG-17 / CT-17） · `liftAccountBan` |
| 2 | 一句话用途 | 解除对指定账号的封禁：在既有封禁行上置 lifted_at（不删除行），账号恢复可交互 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；目标账号当前处于封禁中（未封禁 OCH-4002）；目标账号存在（不存在 OCH-3001） |
| 4 | 路径与方法 | `DELETE /api/admin/v1/moderation/accounts/{account_id}/ban`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径参数：`account_id`（必填，UUID v7）；body：`reason`（必填，解封理由） |
| 7 | 响应字段 | `data`：`AccountBanView`——account_id / banned（false）/ banned_at（原封禁时间）/ lifted_at（本次解封时间）/ reason |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-1007（字段值越界 / 非法 UUID / 状态过滤取值越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401，同形不区分原因）；OCH-3001（举报或账号不存在，403）；OCH-4002（举报已处置 / 未封禁账号重复解封，409）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；解封不恢复已吊销的凭证与会话（凭证需账号侧重新签发，属安全保守口径） |
| 10 | 幂等 | 幂等键必填；未封禁账号重复解封返回 OCH-4002（状态机不允许空转） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无新增事件（`account.unbanned` 未登记，不发明） |
| 14 | 删除/撤回语义 | 解封为**状态行更新**（`governance_account_ban.lifted_at`）而非删除行——M031 处置流水「只追加」口径不被破坏，封禁 / 解封全过程可审计 |
| 15 | 审计 | 写路由记录恰好一行 api_request 审计（source=admin） |
| 16 | 契约测试编号 | CT-17 / AC-37：`GovernanceTest`（解封后账号可重新交互 / 未封禁解封 OCH-4002 / 封禁行保留 lifted_at / 重复解封不产生第二行） |
| 17 | 兼容策略 | AccountBanLiftRequest / AccountBanView 字段只增不改不删；解封语义不放宽为「批量解封」 |
| 18 | 对应CLI命令 | `moderation unban`（routes.allowlist cli 登记） |
