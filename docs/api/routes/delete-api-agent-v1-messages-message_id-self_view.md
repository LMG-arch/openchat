# 仅自己视图删除：Agent 入口（FG-09 / CT-09）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 仅自己视图删除（Agent 入口） · `agentDeleteMessageSelfView` |
| 2 | 一句话用途 | 把一条消息从绑定账号自己的视图中删除（MessageTombstone）：只影响该账号自己的历史 / 搜索 / 会话摘要 / 未读计数，不影响对方视图（FR-MSG-014 / H19）；与 App 入口同一领域服务同一判据（R06 / CT-21） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；调用账号是该消息所属会话成员（自己收到的消息同样可删除，不要求是发送者） |
| 4 | 路径与方法 | `DELETE /api/agent/v1/messages/{message_id}/self_view`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填，Bearer Agent 凭证）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径参数：`message_id`（必填，UUID v7，非法 OCH-1007）；无请求体 |
| 7 | 响应字段 | `data`：`MessageTombstoneInfo`（与 App 入口同一模型）——`message_id` / `conversation_id` / `account_id` / `delete_type`（首版仅 self_view）/ `server_seq` / `deleted_at` / `source?`（=agent）/ `credential_id?`；`meta.server_seq`：本次写入全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（message_id 非 UUID v7）；OCH-2001—2004（认证类）；OCH-3001（消息不存在 / 非会话成员）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率，可重试）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；只写绑定账号自己的标记行（account_id 由服务端从凭证推导，无代删面）；真人与 Agent 同一判定（AC-07 对等） |
| 10 | 幂等 | 幂等键必填（标准写管线）：同键同参重放返回首次标记；已删除消息重复删除幂等返回既有标记；同键异参 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable）；接口超时 CFG-15 |
| 13 | 事件副作用 | 标记行与全局序号同事务落库；self_delete 变更只进入本账号自己的 /sync 变更流（本账号多入口视图一致，对方不可见）；事件经双通道投递（H20 / D-A-054） |
| 14 | 删除 / 撤回语义 | 写 message_tombstone 独立标记（按消息 + 账号一行），不覆盖原记录、不影响对方视图；与撤回是两个语义两个接口（H19，规格反模式 21） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（source=agent、credential_id 落库）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-09 / CT-21：Agent 面仅自己删除成功并返回 MessageTombstoneInfo（AgentRoutesTest「agent recall self delete search and read position work on agent surface」删除段）；对方视图不受影响与 App 同一实现 |
| 17 | 兼容策略 | 与 App 入口共用 MessageTombstoneInfo；delete_type 枚举只 additive 扩展 |
| 18 | 对应 CLI 命令 | `message delete`（routes.allowlist cli 登记） |
