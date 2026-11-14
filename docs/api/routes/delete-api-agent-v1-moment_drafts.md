# 草稿清除（Agent 入口）（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 草稿清除（Agent 入口） · `agentDeleteMomentDraft` |
| 2 | 一句话用途 | 删除绑定账号的 moment 草稿（发布成功后清除）；与 DELETE /api/app/v1/moment_drafts 同一实现（R06） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；无草稿时幂等返回成功 |
| 4 | 路径与方法 | `DELETE /api/agent/v1/moment_drafts`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无 |
| 7 | 响应字段 | `data`：JSON null |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1005（查询参数未登记）；OCH-1007（字段超限 / 类型不符）；OCH-2001—2004（认证类）；OCH-4001（幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；仅本人草稿，无越权面 |
| 10 | 幂等 | 幂等键必填：重复清除幂等返回成功；经标准写管线（agentPipeline） |
| 11 | 分页 | 不分页 |
| 12 | 限流与超时 | 经标准写管线速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 草稿行物理删除（草稿非业务事实，无审计保留要求） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计 |
| 16 | 契约测试编号 | CT-13 / CT-21：清除幂等双入口同构；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 响应 data 恒 null |
| 18 | 对应 CLI 命令 | `moment draft`（routes.allowlist cli 登记） |
