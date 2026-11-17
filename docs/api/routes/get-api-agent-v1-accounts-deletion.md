# 读取自身注销状态（AGENT 入口）（FG-05 / SEC-023）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 读取自身注销状态（AGENT 入口）（FG-05 / CT-21 / R06 / 手册 2.12） · `getAccountDeletionAgent` |
| 2 | 一句话用途 | 读取调用者自身的注销状态、冷却剩余秒数与不可恢复提示（FR-STS-004 / 13.7） |
| 3 | 前置条件 | 已认证；无路径参数（不存在读取他人注销状态的入口，SEC-012） |
| 4 | 路径与方法 | `GET /api/agent/v1/accounts/deletion`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无（读路由；查询参数白名单为空，携带任何查询参数 OCH-1005） |
| 7 | 响应字段 | `data`：`AccountDeletionView`——status（none·cooling·completed）/ started_at / cooldown_ends_at / cooldown_seconds / remaining_seconds / completed_at / irreversible_notice |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（读幂等） |
| 14 | 删除 / 撤回语义 | 不适用（读取不改数据） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-21（登记编号）：`AccountDeletionTest`（Agent 面与 App 面同一实现逐字段一致；账号类型不改变任何阈值与能力） |
| 17 | 兼容策略 | AccountDeletionView 字段只增不改不删；status 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `account deletion`（routes.allowlist cli 登记） |
