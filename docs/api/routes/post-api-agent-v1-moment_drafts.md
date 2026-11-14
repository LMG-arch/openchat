# 草稿保存（Agent 入口）（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 草稿保存（Agent 入口） · `agentSaveMomentDraft` |
| 2 | 一句话用途 | 覆盖式保存绑定账号的 moment 草稿（发布失败保留草稿，重启后可恢复 FR-MOM-008）；与 POST /api/app/v1/moment_drafts 同一实现（R06） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；content 与 media_ids 至少其一非空（空草稿 OCH-1007 与发布同口径早期反馈）；正文字数 ≤ CFG-36；media_ids 仅守 UUID 形态（可含未受理媒体，发布时逐个按媒体引用守卫重新校验 D-A-072） |
| 4 | 路径与方法 | `POST /api/agent/v1/moment_drafts`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`content`（可选）/ `media_ids`（可选） |
| 7 | 响应字段 | `data`：`MomentDraftView` |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1005（查询参数未登记）；OCH-1007（字段超限 / 类型不符）；OCH-2001—2004（认证类）；OCH-4001（幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；草稿归属凭证绑定账号（覆盖式 upsert 单行，附录 11 Draft 无独立 ID） |
| 10 | 幂等 | 幂等键必填：同键重放返回首次保存结果；经标准写管线（agentPipeline） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（草稿不发事件） |
| 14 | 删除 / 撤回语义 | 保存即覆盖既有草稿；发布成功后由客户端清除 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；失败同样留审计行 |
| 16 | 契约测试编号 | CT-13 / CT-21：草稿 upsert / 空草稿 OCH-1007 双入口同构；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 与 App 入口共用 MomentDraftSaveRequest / MomentDraftView，字段只增不改不删 |
| 18 | 对应 CLI 命令 | `moment draft`（routes.allowlist cli 登记） |
