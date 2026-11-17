# 签发注销幂等二次确认凭证（AGENT 入口）（FG-05 / SEC-023）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 签发注销幂等二次确认凭证（AGENT 入口）（FG-05 / CT-21 / R06 / 手册 2.12） · `issueDeletionConfirmationAgent` |
| 2 | 一句话用途 | 签发一次性确认凭证并下发不可恢复提示与影响范围（FR-STS-003 / FR-STS-004 / H15 / 附录 K） |
| 3 | 前置条件 | 已认证；无路径参数（只能为调用者自身签发，SEC-012）；FR-STS-003 不要求真人二次确认，也不由平台替 Agent 判断是否应注销 |
| 4 | 路径与方法 | `POST /api/agent/v1/accounts/deletion/confirmation`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；请求体无 |
| 6 | 请求字段 | 无（写路由但不携请求体；参数指纹只含作用域常量 scope=deletion_confirmation） |
| 7 | 响应字段 | `data`：`DeletionConfirmationIssued`——confirmation_token（明文**只此一次返回**，库内只存 SHA-256 摘要）/ expires_at（缺省 900 秒）/ irreversible_notice / affected_scope（机器可读影响范围清单） |
| 8 | 错误码 | OCH-1001—1004（认证 / 输入类）；OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-3004（账号已注销 / 不可交互，403）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 幂等键必填；同一幂等键重放返回首次签发的同一明文与同一 meta（服务端保存首结果），同键异参 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31），触发 OCH-5001 + retryable + `meta.rate_limit` 回填；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（签发不改任何业务状态、不发射事件） |
| 14 | 删除 / 撤回语义 | 不适用（不删除 / 撤回任何数据） |
| 15 | 审计 | 写路由记录 api_request 审计行（endpoint / source / 凭证 ID / 结果） |
| 16 | 契约测试编号 | CT-21（登记编号）：`AccountDeletionTest`（Agent 面与 App 面同一实现逐字段一致；账号类型不改变任何阈值与能力） |
| 17 | 兼容策略 | DeletionConfirmationIssued 字段只增不改不删；confirmation_token 有效期与明文一次性语义不放宽 |
| 18 | 对应 CLI 命令 | `account deletion`（routes.allowlist cli 登记） |
