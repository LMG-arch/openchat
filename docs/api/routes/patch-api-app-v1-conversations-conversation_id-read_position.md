# 推进已读位置（FG-08 / CT-08 / FR-MSG-019）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 推进已读位置 · `markConversationRead` |
| 2 | 一句话用途 | 把调用账号在本会话的已读位置单调推进到 last_read_seq；服务端为唯一事实源，任何设备提交的推进对全部设备立即生效（FR-MSG-019） |
| 3 | 前置条件 | 已认证；调用账号必须是该会话参与者（OCH-3001）；last_read_seq 不超过会话最新消息序号（OCH-1007：不能把没收到的消息标记为已读） |
| 4 | 路径与方法 | `PATCH /api/app/v1/conversations/{conversation_id}/read_position`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填）；`X-Openchat-Idempotency-Key`（必填，写接口，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径 `conversation_id`（UUID v7）；body：`last_read_seq`（必填，服务端序号，> 0）；幂等指纹含 conversation_id 与 last_read_seq（跨会话同键不被错误重放） |
| 7 | 响应字段 | `data`：`ReadPosition`——`conversation_id` / `account_id` / `last_read_seq` / `server_seq`（本行最后一次推进的全局写入序号，同步游标锚点）/ `source?` / `credential_id?` / `updated_at`；`meta.server_seq`：本次写入的全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（conversation_id / last_read_seq 非法或超过最新序号）；OCH-2001—2004（认证类）；OCH-3001（非参与者 / 不存在）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（请求速率过高，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；只写本账号自己的已读位置（按（会话, 账号）一行定位，无跨账号写面） |
| 10 | 幂等 | 幂等键必填；同键同参重放返回首次结果不重复推进；单调不回退——回退值被忽略并返回当前状态、不改行、不推进同步游标（FG-08：不得用客户端时间覆盖服务端序号） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 经 WritePipeline 产出写结果事实（server_seq 同源）；read_position 变更对其他设备的可见性经 GET /api/app/v1/sync 补拉（实时事件投递随 T-P2-05+ 接线） |
| 14 | 删除 / 撤回语义 | 不涉及 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（M003 / 手册 2.13）；source 与凭证 ID 落库留痕（FR-MSG-025 同口径），CFG-34 只影响出参回显 |
| 16 | 契约测试编号 | CT-08：单调不回退（回退返回当前状态）、推进后未读归零、另一设备立即可见、超最新序号 OCH-1007；守卫失效用例：缺幂等键 OCH-1002、同键异参 OCH-4001（AppRoutesTest / ReadPositionSyncDomainServiceTest） |
| 17 | 兼容策略 | ReadPosition 字段只增不改不删；单调不回退语义永不放宽（服务端唯一事实源，FR-MSG-019） |
| 18 | 对应 CLI 命令 | `conversation read`（routes.allowlist cli 登记） |
