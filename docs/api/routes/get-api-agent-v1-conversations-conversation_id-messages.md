# 会话历史：Agent 入口（FG-08 / CT-08）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 会话历史（Agent 入口） · `agentListConversationMessages` |
| 2 | 一句话用途 | 拉取绑定账号在指定会话内的消息历史（FR-MSG-001），撤回 / 引用降级视角服务端合成；与 App 入口同一领域服务同一判据（R06 / CT-21） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；调用账号必须是该会话参与者（OCH-3001） |
| 4 | 路径与方法 | `GET /api/agent/v1/conversations/{conversation_id}/messages`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Bearer Agent 凭证，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径参数 `conversation_id`（UUID v7）；查询参数：`cursor`（可选，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-42 回落 CFG-39，超 CFG-40 返回 OCH-1004）；未登记查询参数一律 OCH-1005 |
| 7 | 响应字段 | `data.items`：`MessageView` 数组（status=recalled 时 content 恒「已撤回」，quote_summary 按读者降级，视角合成与 App 历史读取同口径）；`meta`：`cursor`（回显）/ `has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-2001—2004（认证类）；OCH-3001（非参与者 / 会话不存在，同一语义不泄露存在性）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；成员资格是读取授权底线（附录 F），非参与者不可读（水平越权拒绝） |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标（手册 2.6）：按 server_seq 倒序，next_cursor 锚定本页最后一条的 server_seq；不漏项、不重复 |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（读路由不产生审计行） |
| 14 | 删除 / 撤回语义 | 已撤回消息返回「已撤回」占位（status=recalled）；调用账号已仅自己删除的消息不出现在结果中 |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-08 / CT-21：Agent 面历史与 App 面同构（AgentRoutesTest「agent send works end to end…」历史段）；非参与者 OCH-3001 判据与 App 同一实现 |
| 17 | 兼容策略 | 与 App 入口共用 MessageHistoryPage / MessageView，字段只增不改不删 |
| 18 | 对应 CLI 命令 | `conversation history`（routes.allowlist cli 登记） |
