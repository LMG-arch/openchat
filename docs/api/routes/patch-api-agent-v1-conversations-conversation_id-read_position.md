# 推进已读位置：Agent 入口（FG-08 / CT-08）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 推进已读位置（Agent 入口） · `agentMarkConversationRead` |
| 2 | 一句话用途 | 把绑定账号在本会话的已读位置单调推进到 last_read_seq；服务端为唯一事实源（FR-MSG-019）；与 App 入口同一领域服务同一判据（R06 / CT-21），经标准写管线 |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；调用账号必须是该会话参与者（OCH-3001）；last_read_seq 不超过会话最新消息序号（OCH-1007） |
| 4 | 路径与方法 | `PATCH /api/agent/v1/conversations/{conversation_id}/read_position`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填，Bearer Agent 凭证）；`X-Openchat-Idempotency-Key`（必填，写接口，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径 `conversation_id`（UUID v7）；body：`last_read_seq`（必填，服务端序号，> 0）；幂等指纹含 conversation_id 与 last_read_seq |
| 7 | 响应字段 | `data`：`ReadPosition`（与 App 入口同一模型）——`conversation_id` / `account_id` / `last_read_seq` / `server_seq` / `source?`（=agent）/ `credential_id?` / `updated_at`；`meta.server_seq`：本次写入的全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（conversation_id / last_read_seq 非法或超过最新序号）；OCH-2001—2004（认证类）；OCH-3001（非参与者 / 不存在）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（请求速率过高，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；只写绑定账号自己的已读位置（按（会话, 账号）一行定位，无跨账号写面） |
| 10 | 幂等 | 幂等键必填；同键同参重放返回首次结果不重复推进；单调不回退——回退值被忽略并返回当前状态、不改行、不推进同步游标（FG-08） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 经 WritePipeline 产出写结果事实（server_seq 同源）；read_position 变更对绑定账号其他入口的可见性经 GET /api/agent/v1/sync 补拉 |
| 14 | 删除 / 撤回语义 | 不涉及 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（source=agent、credential_id 落库留痕）；失败同样留审计行；版本门 / 输入门前的请求不写审计（D-A-037） |
| 16 | 契约测试编号 | CT-08：单调不回退、推进后未读归零、另一入口立即可见、超最新序号 OCH-1007；守卫失效用例（AgentRoutesTest「agent recall self delete search and read position work on agent surface」已读段） |
| 17 | 兼容策略 | 与 App 入口共用 ReadPosition，字段只增不改不删；单调不回退语义永不放宽 |
| 18 | 对应 CLI 命令 | `conversation read`（routes.allowlist cli 登记） |
