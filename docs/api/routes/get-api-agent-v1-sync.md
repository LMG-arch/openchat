# 多设备同步补拉：Agent 入口（FG-08 / CT-08）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 多设备同步补拉（Agent 入口） · `agentSyncChanges` |
| 2 | 一句话用途 | 按全局服务端序号游标增量拉取绑定账号相关变更（新消息 + 已读位置推进 + 撤回 / 仅自己删除），按序回放即与服务器一致（FR-MSG-019）；与 App 入口同一领域服务同一判据（R06 / CT-21） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；变更集按账号归属推导，无跨账号数据面 |
| 4 | 路径与方法 | `GET /api/agent/v1/sync`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Bearer Agent 凭证，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`cursor`（可选，上次同步到达的全局序号，缺省从 0 全量同步；畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-42 回落 CFG-39，超 CFG-40 返回 OCH-1004）；未登记查询参数一律 OCH-1005 |
| 7 | 响应字段 | `data.items`：`SyncChange`（与 App 入口同一模型）——`kind`（message / read_position / recall / self_delete）/ `server_seq`（全局序号，单调升序）/ `message?` / `read_position?` / `recall?` / `self_delete?`（按 kind 择一在场）；`meta`：`cursor`（回显起始游标）/ `has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；只返回绑定账号相关会话的消息与该账号的已读推进（他人已读推进不属于本账号变更流） |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | 全局序号游标（手册 2.6）：升序回放变更即与服务器一致，不漏项、不重复；next_cursor 为本页最后一条变更的 server_seq |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（本接口是事件补拉的会话侧形态；WebSocket 事件通道随 /ws/agent/v1 实时推送，缺市由游标补齐，at-least-once 接收方按 event_id 去重，D-A-053） |
| 14 | 删除 / 撤回语义 | recall（双方可见）与 self_delete（仅本账号）为 additive 变更类别进入 SyncChangeKind 枚举（H19 两语义两接口） |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-08 / CT-21：Agent 面同步与 App 面同构（AgentRoutesTest「agent send works end to end…」sync 段） |
| 17 | 兼容策略 | 与 App 入口共用 SyncPage / SyncChange，SyncChangeKind 只增不改；游标语义（全局 server_seq）永不变更 |
| 18 | 对应 CLI 命令 | `conversation sync`（routes.allowlist cli 登记） |
