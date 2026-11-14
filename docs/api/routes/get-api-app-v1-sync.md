# 多设备同步补拉（FG-08 / CT-08 / FR-MSG-019）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 多设备同步补拉 · `syncChanges` |
| 2 | 一句话用途 | 设备会话恢复入口：按全局服务端序号游标增量拉取本账号相关变更（新消息 + 本账号已读位置推进），按序回放即与服务器一致（FR-MSG-019） |
| 3 | 前置条件 | 已认证（设备会话或 Agent 凭证）；变更集按账号归属推导，无跨账号数据面 |
| 4 | 路径与方法 | `GET /api/app/v1/sync`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`cursor`（可选，上次同步到达的全局序号，缺省从 0 全量同步；畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-42 回落 CFG-39，超 CFG-40 返回 OCH-1004）；未登记查询参数一律 OCH-1005 |
| 7 | 响应字段 | `data.items`：`SyncChange`——`kind`（message / read_position / recall / self_delete）/ `server_seq`（全局序号，单调升序）/ `message?`（kind=message 时在场，撤回 / 引用降级视角与历史读取同口径合成）/ `read_position?`（kind=read_position 时在场，为本账号的已读推进，本账号任一设备的推进都会回放给全部其他设备）/ `recall?`（kind=recall 时在场，对双方设备生效）/ `self_delete?`（kind=self_delete 时在场，仅本账号设备）；`meta`：`cursor`（回显起始游标）/ `has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；只返回调用账号相关会话的消息与本账号的已读推进（他人已读推进不属于本账号变更流） |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | 全局序号游标（手册 2.6）：升序回放变更即与服务器一致，不漏项、不重复；next_cursor 为本页最后一条变更的 server_seq |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（本接口即事件补拉通道的会话侧形态；实时推送与事件游标随 T-P2-05 / 07 接线；撤回 / 仅自己删除标记已 additive 进入同一变更流，不另立第二套同步通道） |
| 14 | 删除 / 撤回语义 | 撤回（recall，双方可见）与仅自己删除（self_delete，仅本账号设备）为 additive 变更类别进入 SyncChangeKind 枚举（H19 两语义两接口）；标记不覆盖原记录，message 视角随行合成 |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-08：消息与已读推进按全局序号交错归并；分页不漏项不重复；B 的已读推进不进入 A 的变更流；守卫失效用例：伪造游标 OCH-4004（AppRoutesTest / ReadPositionSyncDomainServiceTest） |
| 17 | 兼容策略 | SyncChangeKind 只增不改（additive 枚举扩展）；游标语义（全局 server_seq）永不变更 |
| 18 | 对应 CLI 命令 | `conversation sync`（routes.allowlist cli 登记） |
