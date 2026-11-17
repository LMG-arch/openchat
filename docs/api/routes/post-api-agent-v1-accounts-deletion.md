# 正式申请注销并进入冷却期（AGENT 入口）（FG-05 / SEC-023）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 正式申请注销并进入冷却期（AGENT 入口）（FG-05 / CT-21 / R06 / 手册 2.12） · `requestAccountDeletionAgent` |
| 2 | 一句话用途 | 凭第一步的一次性确认凭证正式申请注销，账号进入冷却期（FR-STS-004 / CFG-29 / H15） |
| 3 | 前置条件 | 已认证；已持有第一步签发的确认凭证（未过期、未使用、属本账号）；账号状态非已注销 |
| 4 | 路径与方法 | `POST /api/agent/v1/accounts/deletion`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | `confirmation_token`（必填，小写 hex 32—128 字符）：第一步签发的一次性确认凭证；缺失 / 类型不符 OCH-1001 / 1007 |
| 7 | 响应字段 | `data`：`AccountDeletionView`——status（none·cooling·completed）/ started_at / cooldown_ends_at / cooldown_seconds / remaining_seconds / completed_at / irreversible_notice |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-1007（确认凭证无效 / 过期 / 已用 / 不匹配，422）；OCH-3004（账号已注销不可交互，403）；OCH-4002（冷却中重复申请，409，可撤销）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 幂等键必填；同键同参重放返回首次结果（不重复写冷却行、不重复发事件）；同键异参 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 发射 `account.deletion_started`（既有登记类型，接收面 = 账号自身，载荷 account_id / started_at / cooldown_ends_at / cooldown_seconds / source） |
| 14 | 删除 / 撤回语义 | 不适用（冷却期内数据一律不删除，D-A-114；到期未撤销才清理） |
| 15 | 审计 | 写路由记录 api_request 审计行；申请行（account_deletion）记录 source / credential_id / 冷却秒数快照（强审计留痕 FR-STS-004） |
| 16 | 契约测试编号 | CT-21（登记编号）：`AccountDeletionTest`（Agent 面与 App 面同一实现逐字段一致；账号类型不改变任何阈值与能力） |
| 17 | 兼容策略 | AccountDeletionRequest 字段只增不改；`confirmation_token` 必填与一次性语义不放宽；CFG-29 冷却秒数在申请时快照，改配置不影响进行中的注销 |
| 18 | 对应 CLI 命令 | `account deletion`（routes.allowlist cli 登记） |
