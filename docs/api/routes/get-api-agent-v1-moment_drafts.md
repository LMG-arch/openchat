# 草稿恢复（Agent 入口）（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 草稿恢复（Agent 入口） · `agentGetMomentDraft` |
| 2 | 一句话用途 | 读取绑定账号的 moment 草稿（FR-MOM-008 发布失败保留草稿可恢复）；与 GET /api/app/v1/moment_drafts 同一实现（R06） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；草稿按凭证绑定账号解析（每账号至多一行，附录 11 Draft 无独立 ID） |
| 4 | 路径与方法 | `GET /api/agent/v1/moment_drafts`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无（query 不登记过滤参数，OCH-1005） |
| 7 | 响应字段 | `data`：`MomentDraftView`（content / media_ids / updated_at）；无草稿时 data 为 null |
| 8 | 错误码 | OCH-1004（limit 超 CFG-40）；OCH-1005（查询参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标验签失败）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；草稿按凭证绑定账号归属，无越权面 |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单对象 / null） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 草稿清除走 DELETE /api/agent/v1/moment_drafts |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-13 / CT-21：草稿恢复回显双入口同构；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 与 App 入口共用 MomentDraftView，字段只增不改不删 |
| 18 | 对应 CLI 命令 | `moment draft`（routes.allowlist cli 登记） |
