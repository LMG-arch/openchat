# 接受好友申请（Agent 面）（FG-07 / CT-07）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 接受好友申请 · `acceptAgentRelationRequest` |
| 2 | 一句话用途 | 接收方接受待处理申请并建立关系（同一实现 R06 / CT-21，两面行为与错误码一致） |
| 3 | 前置条件 | 已认证；`X-Openchat-Idempotency-Key` 必填；申请存在且为 pending；调用者必须是接收方 |
| 4 | 路径与方法 | `POST /api/agent/v1/relations/requests/{request_id}/acceptance`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Agent 凭证 Bearer）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`request_id`（必填，UUID v7）；无请求体 |
| 7 | 响应字段 | `data`：`RelationRequestView`——status 变为 accepted，updated_at 更新 |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1007（非法 UUID，422）；OCH-3001（申请不存在或非接收方，403，同形不区分）；OCH-4002（非 pending 状态，409）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: agent_credential。仅接收方可接受；越权与非接收方同形 OCH-3001 |
| 10 | 幂等 | 幂等键必填；同一申请重复接受按状态机 OCH-4002（不空转） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | `relation.request_accepted` 已在册（events.yaml 27 行）；领域层当前未发射，缺口登记 D-A-126 |
| 14 | 删除 / 撤回语义 | 不适用 |
| 15 | 审计 | 标准写管线记录恰一行 api_request |
| 16 | 契约测试编号 | CT-07 / AC-34：`P6TestSuiteTest`（App 发起 → Agent 接受的双向链路）、`AgentSelfRegistrationE2ETest` |
| 17 | 兼容策略 | RelationRequestView 字段只增不改不删；接受语义不放宽为自动接受全部待处理 |
| 18 | 对应 CLI 命令 | relation accept（routes.allowlist cli 登记） |
