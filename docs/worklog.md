# openchat 实施工作日志

按 T 任务记录实际动作、验证证据与决策。每次定时运行在文末追加一节。

## 2026-11-14（T-P2-05 事件模块：不可变事件 / 投递 / 订阅 / 游标）

### 交付内容（分支 feature/T-P2-05-event-delivery）

- M023 迁移：event（每接收账号一行，信封字段全集，触发器强制 UPDATE / DELETE 一律 ABORT——不可变是 schema 级保证而非纪律约定）、agent_subscription（绑定账号，channel 首版登记 webhook / websocket，event_types 过滤 JSON 数组，removed 终态）、event_delivery（按事件 × 订阅复合 PK，附录 E 投递状态机全序登记，本层只写 pending 初态）；唯一索引 uq_event_write_recipient (server_seq, recipient_account_id)；MANIFEST 追加 sha256。
- `server/core/event`：EventService.append（与业务写同事务追加事件并为每接收账号 active 订阅 fanout 投递行；事件游标继承标准写全局序号，不二次分配 D-A-044）+ eventsAfter（游标补拉，升序 / limit / 接收账号隔离）+ deliveriesFor；AgentSubscriptionService（创建校验 CK-04 封闭清单 / 通道枚举 / JSON 目标配置，状态机 active↔paused、removed 终态不可复活 D-A-045）；复用 servermeta ServerIdentityUnavailableException（OCH-7005），不另立同名异常。
- 计划书 4.2 第 7 步接线（T-P1-08 遗留项）：ensureDirect → conversation.direct_created（双方）、sendText → message.created（双方）、recall → message.recalled（双方）、tombstone → message.self_deleted（仅本账号，H19）、markRead → message.read（仅本账号，无状态变化路径不发射）；trace_id 与写操作 request_id 贯通（手册 2.13），事件与业务写同事务原子生效。
- WritePipeline 第 7 步注释更新为已接线口径（领域服务经 EventService.append 在第 6 步事务内写入，管线 Outcome 保持事件事实载体）。
- 测试：EventDomainServiceTest 8 项（信封字段全集 / 每接收账号一行共享写序号 / 非标准写分配恰一序号 / 唯一守卫拒绝重复发射 / 游标补拉与隔离 / 过滤清单收窄投递面 + 双通道共用事件 ID / 坏输入与坏载荷整体回滚 / 业务回滚不留孤儿事件不消费序号 / 领域写路径端到端发射）；AgentSubscriptionServiceTest 3 项（创建校验与空清单语义 / CK-04 越界拒绝 / 状态机含终态不可复活）；SchemaConstraintsTest 扩展 M023 三表列清单与不可变触发器 / 唯一守卫失效用例；BootstrapMigrationTest 更新至 23 批次（broken 注入与降级守卫改用 M024 槽位）。
- 契约侧零改动（events.yaml / 信封 schema 于前置任务已登记）：载荷新增可选字段不破坏旧消费者由 ModelJsonTest 既有断言（未知载荷字段 / 未知顶层字段解码）覆盖（T-P2-05 DoD 判据）。

### 验证证据

- core 124 + persistence 49 + jvm + contracts 全模块测试绿（0 失败）。
- `dev check` 13 阶段全绿（CK-02 契约 38 文件逐字节复现、CK-07 路由文档齐、CK-13 零命中）。
- 回滚原子性证明：业务写抛异常后 event / event_delivery / server_sequence 三表均无残留（EventDomainServiceTest）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-044（事件游标继承写序号，不二次分配）/ D-A-045（订阅 removed 终态不可复活）/ D-A-046（过滤清单只收窄投递面，CK-04 编译期封闭）。
- 遗留：Webhook 签名 / 时间戳 / 退避 / 死信推进随 T-P2-06（本层 signature 空串占位、delivery 停留 pending）；WebSocket 断线游标补拉随 T-P2-07（eventsAfter 已就绪）；订阅 HTTP 路由随 T-P2-09 契约登记；B-002（Android SDK）不变。

## 2026-11-14（T-P2-04 幂等 / 序号模块：并发写入冲突与双控制来源记录）

### 交付内容（分支 feature/T-P2-04-idempotency-seq-conflict）

- `SqliteDatabase.writeLock`（公平可重入）：事务作用域整段持锁，并发事务按到达序排队、各自事务内分配全局单调序号（D-A-042）——修复共享单连接上并发事务交错的原子性隐患（H06 / 13.8「并发按序号生效」）。
- `WritePipeline.execute` 拆分：版本门（纯头校验）留在锁外，认证起进入 `db.writeLock` 临界区直到事务与幂等记录完成——认证判定看到已提交状态、幂等命中不重复执行领域写入（D-A-042 / 043）。
- `WriteConcurrencyDualControlTest` 四项（真实多线程并发 + 真实 SQLite + 标准写管线）：
  1. 6 路并发写全部成功、序号互异且无缺口（current_value == 最大序号）、每条请求恰一行审计且序号与业务写同源（13.8：两条都保留审计）；
  2. 同幂等键 4 路并发：恰一次真实执行（序号只消费一次）、其余重放返回同一首次序号、4 条审计同键（FR-MSG-005 / 006 重复请求返回同一结果）；
  3. 真人设备会话与 Agent 凭证并发写同一账号：审计保留全部来源（source app/agent、凭证 session_id / credential_id 各归其位），展示状态最终值与最大序号审计行同源（20.3 冲突以服务端序号为准、后写覆盖展示状态）；
  4. 一键停用 Agent 凭证后新写请求被拒 OCH-2004 且不留审计行（D-A-026），真人会话继续写成功且序号递增（13.8）。
- 既有幂等 / 序号能力（T-P1-08 管线八步、T-P2-01 幂等集成、T-P2-02/03 写路由接线）不重复实现，本任务补齐并发与双控制判据。

### 验证证据

- WriteConcurrencyDualControlTest 4 项全过；core + persistence-sqlite + jvm + contracts 全模块测试绿。
- `dev check` 13 阶段全绿（CK-13 扫 246 文件零命中）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-042（进程内公平锁显式化单写者）/ D-A-043（认证异常上抛映射、停用拒绝无审计行）。
- 遗留：多实例部署下进程内锁与限流状态外置随 T-P5-03 评估；`source` 与凭证 ID 全量覆盖检查报告随 T-P5-01（H06 / H07 端到端）；B-002（Android SDK）不变。


## 2026-11-14（T-P2-03 消息生命周期：撤回 / 仅自己删除 / 搜索 / 引用 / 转发）

### 交付内容（分支 feature/T-P2-03-message-lifecycle）

- M022_message_lifecycle 迁移：message_recall（撤回标记，PK=message_id，recalled_by 服务端守卫=发送者）+ message_tombstone（仅自己删除，PK=(message_id, account_id)，delete_type 仅 'self_view'）+ message 表 additive 三列（quoted_message_id / quote_summary / forward_from_message_id）；两类标记独立存储、不覆盖原记录（附录 F）；MANIFEST 追加 sha256。
- MessageLifecycleService：recall（守卫序：存在→成员→仅发送者本人→CFG-38 窗口 OCH-4007→幂等重放既有标记）、tombstone（成员即可，重复删除幂等）、readableOriginal（引用 / 转发来源守卫：可读且未撤回）、search（type='text'、会话隔离、排除撤回与自删、LIKE 转义、keyset 分页）、recallChangesFor / tombstoneChangesFor（/sync 数据源）。
- MessageService 扩展：sendText 支持引用（quoted_message_id+quote_summary 快照成对必带）与转发（forward_from_message_id，正文服务端从原消息复制），引用与转发互斥（写入前守卫，D-A-039）；history / changesForAccount 升级为读者视角合成 MessageRead（排除读者已删行、撤回占位、引用预览按读者降级「已撤回」/「已删除」）；ConversationListReadModel 最近消息摘要按读者降级、未读数剔除读者已删行。
- ConversationSyncService 四类变更流：message / read_position / recall（双方）/ self_delete（仅本账号），同一全局序号游标（D-A-040）。
- server-jvm AppRoutes 三条新路由：DELETE /messages/{message_id}（撤回）、DELETE /messages/{message_id}/self_view（仅自己删除）、GET /messages/search（q 必填）；均走标准写管线 / 读胶水（幂等指纹含 message_id 与 scope）。
- 契约 additive 登记（CHG-004）：OCH-4007 错误码、三条路由 allowlist、MessageView 扩展（status 枚举 sent/recalled、quoted_message_id / quote_summary / forward_from_message_id）、MessageRecallInfo / MessageTombstoneInfo / MessageDeleteType / MessageStatus / SearchPage 模型、SyncChangeKind 增 recall / self_delete、SendMessageRequest 增 quoted_message_id / forward_from_message_id（content 与 forward anyOf）；CFG-38 必填（非正整数启动失败）、CFG-44 可空回落 CFG-39 装配。
- 文档：三条路由 API 手册条目、sync 条目更新至四类变更、docs/data/schema.md M022 登记。

### 验证证据

- MessageLifecycleDomainServiceTest 6 项（窗口边界恰 120 秒可撤回 / 121 秒 OCH-4007、非发送者与非成员 OCH-3001、撤回双方视图降级且原文在库、自删只影响删除者（历史 / 未读数）、引用降级按读者分化、转发服务端复制正文、搜索三方隔离 + 通配符字面量 + keyset 不漏项、同步流 recall 双方 / self_delete 单方 + 游标连续）。
- AppRoutesTest / OchRuntimeConfigTest 扩展（CFG-44 回落标志、CFG-38 点名）；SchemaConstraintsTest 登记 message 三新列与两标记表列清单；迁移计数批次更新。
- `dev check` 13 阶段全绿（JVM 全模块 gradle test 全绿、Python 61、契约 23、CK-02 38 文件逐字节复现、CK-07 9 路由文档齐、CK-13 扫 235 文件零命中）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-038（OCH-4007 新登记）/ D-A-039（互斥领域守卫）/ D-A-040（标记占全局序号进同一变更流、status 保持受理语义）/ D-A-041（搜索首版 text + 转义）。
- 遗留：撤回 / 删除事件投递随 T-P2-05；会话列表摘要的撤回降级已实现；消息转发媒体访问权限复检随 P3 媒体任务；B-002（Android SDK）不变。

## 2026-11-14（T-P2-02 消息 API：发送 / 历史游标分页 / 未读 / 已读 / 多设备同步）

### 交付内容（分支 feature/T-P2-02-message-api）

- 契约登记（CHG-003 additive）：`routes.allowlist.yaml` 新增五条 `/api/app/v1` 路由——`GET /conversations`（会话列表，FR-MSG-010）、`GET /conversations/{id}/messages`（历史游标分页 + 已读位置 + 未读数）、`PATCH /conversations/{id}/read_position`（幂等写）、`POST /messages`（幂等写，FR-MSG-001 / 005 / 006 / 012）、`GET /sync`（多设备同步补拉，FR-MSG-019）；`openapi/openchat.app.v1.yaml` 五条 paths；新增 `schemas/message.schema.json` 十二个共享模型；生成物（12 个 DTO、routes.json、docs/api 五页路由参考）重新产出。
- M021_message_read_position 迁移：已读位置按（会话, 账号）一行、服务端唯一事实源；last_read_seq CHECK ≥1、source 契约枚举、created_at / updated_at GLOB、row_version；`idx_read_position_account_seq(account_id, server_seq)` 支撑同步补拉。撤回 / 删除标记不预留（随 T-P2-03 新迁移，附录 F）。
- `ReadPositionService`（server/core/message）：markRead 在调用方写事务内——成员资格（OCH-3001）→ 序号为正且不超过会话最新消息序号（OCH-1007，不能把没收到的消息标记已读）→ 单调不回退（不前进时返回当前状态、不改行不推同步游标）；unreadCount 服务端推导（已读之后非本人消息数，不落库计数防漂移）；changesFor 供同步补拉。
- `MessageService.changesForAccount`：本账号相关会话（conversation 双方列 JOIN）server_seq 之后的新消息升序；`ConversationListReadModel`：keyset 游标分页会话列表（最近消息摘要 + 未读 + 对端标识）；`ConversationSyncService`：消息与已读推进两类变更按全局序号归并（M018 server_sequence 统一游标，limit+1 探测 has_more）。
- server-jvm `AppRoutes`：五个端点接线——读路由统一胶水（版本门 OCH-4003 → 查询参数白名单 OCH-1005 → limit 校验缺省 CFG-42 回落 CFG-39 / 上限 CFG-40 OCH-1004 → 游标验签 OCH-4004 → 认证 OCH-2001—2004 → 领域读 → 统一三段封装）；写路由走 WritePipeline 八步标准序列（幂等键必填，发送消息幂等指纹含 to_account_id + content、read_position 指纹含 conversation_id + last_read_seq，跨资源不串）；非成员读取 OCH-3001 先于任何数据读取；`OpaqueCursorCodec` HMAC-SHA256 自签名不透明游标（密钥取 CFG-04 身份私钥文件字节、常量时间比较、畸形 / 截断 / 篡改一律 OCH-4004）。source / credential_id 出参统一受 CFG-34 门控。
- `OchRuntimeConfig`：CFG-39 / 40 必填显式校验（CFG-40 ≥ CFG-39）、CFG-42 可空回落 CFG-39 并在启动日志记回落事实（规格 I.4 明文登记）。
- 域异常补登记码属性（错误码映射唯一提取点）：会话 / 消息不存在 → OCH-3001（与非成员不可见同语义，不泄露存在性）、账号不可交互 → OCH-3004（不区分注销中 / 已注销，避免状态枚探）；不新增错误码。
- 输入门（body 解析 / 查询参数校验）在管线认证之前、不产生审计行（手册 2.13 口径延伸，D-A-037）。

### 验证证据

- `openchatctl dev check` 13 阶段全绿：JVM 测试 61 项 0 失败（新增 AppRoutesTest 8 项——发送幂等重放返回首次结果 / 异参 OCH-4001 / 无关系与未认证与版本门拒绝、历史 server_seq 游标无缺口无重复、非成员 / 伪造游标 / limit 超限 / 未登记参数拒绝、已读位置服务端事实源跨设备生效且单调、会话列表摘要与未读、同步合并与游标连续、CFG-34 关闭隐藏 source；ReadPositionSyncDomainServiceTest 6 项）；契约 33 文件逐字节复现（CHG-003 additive）；CK-10 白名单 6 路由全部文档 / CLI / CT 登记；CK-13 扫描 209 tracked 文件零命中；CK-14 feature 分支合规。
- 迁移计数测试更新至 21 批次；SchemaConstraintsTest 扩展 M021 列清单守卫（PK 复合主键、source 枚举、序号下限、外键与 UUID 格式失效用例）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-035（HMAC 游标签名密钥取身份私钥字节，不新增配置变量）/ D-A-036（不存在与非成员统一 OCH-3001、注销拒绝映射 OCH-3004，不发明新码）/ D-A-037（输入门在认证前不写审计行、幂等指纹含路径上下文）。
- 遗留：撤回 / 删除 / 引用 / 转发随 T-P2-03（独立表扩展，同一同步游标语义）；事件投递随 T-P2-05；Agent 面 CLI `conversation list / history / read / sync / message send` 命令实现随 CLI 批次接线（CK-10 已映射命令名）；HTTP 路由仅 device session（auth: session）入口，Agent 凭证调用随 T-P2-09 统一登记评估。B-002（Android SDK）不变。

## 2026-11-14（T-P2-01 一对一会话与消息领域服务）

### 交付内容（分支 feature/T-P2-01-conversation-message）

- M019 conversation 迁移：direct 会话无序对规范化（account_a_id < account_b_id CHECK + 唯一索引，同一双方一个会话），不含主体类型字段（FR-CON-006 同口径）；created_by 必须是参与者；last_seq / last_message_at 成对 CHECK（最近消息游标，FR-MSG-010 摘要数据源）。type 仅 'direct'——群会话随 T-P6-01 新迁移扩展枚举并引入群成员授权表（附录 F），不预留无授权表的半成品值（D-A-032）。
- M020 message 迁移：server_seq 全局唯一索引（M018 server_sequence 事实源，冲突判定按服务端序号 FR-MSG-025）；source NOT NULL 契约枚举 + credential_id 凭证留痕；status 仅 'sent'（平台只存已受理消息；撤回 / 删除标记按附录 F 独立存储随 T-P2-03 新迁移）；type 仅 'text'（媒体随 P3 新迁移扩展）；content length(TRIM)>0（空白正文底线）。索引：conversation_id+server_seq（历史游标）、sender+conversation。
- `ConversationService`（server/core/conversation）：ensureDirect（双方 active FR-STS-004 → 关系 ESTABLISHED 才放行 FR-MSG-012，BLOCKED → OCH-3004；同一双方幂等复用同一行）；byId / directByPair / isMember / requireMember（非参与者 OCH-3001）/ listFor（只可见自己的会话 FR-CON-004，按最近消息倒序）/ touchLastMessage（与消息行同事务刷新游标）。
- `MessageService`（server/core/message）：sendText 在调用方写事务（标准写管线第 6 步或测试事务）内执行——守卫序：成员资格（OCH-3001）→ 双方 active（FR-STS-004）→ 关系仍已建立（FR-CON-010 实时判定，OCH-3004）→ 任一方向屏蔽拒绝（FR-GOV-004）→ 正文非空白（OCH-1007）；消息行 + 会话游标同事务原子生效，失败整体回滚；history(conversationId, beforeServerSeq, limit) 领域读能力（游标分页默认值与接口随 T-P2-02）。
- 幂等零重复实现（D-A-033）：FR-MSG-005 / 006 全部由 M018 WritePipeline / write_idempotency 承担，域层只参与管线事务；会话 / 消息行不复制关系状态（D-A-034），发送时实时判定 relation / relation_block。
- SchemaConstraintsTest 扩展 M019 / M020 列清单 + 13 行守卫失效用例（无序对唯一与规范化、type / status / source 枚举、created_by 参与者、last_seq 成对、server_seq 全局唯一、空白正文、会话与账号外键、序号为正）；BootstrapMigrationTest / MigrationRegistryTest / BackupSnapshotTest 更新至 20 批次（注入用例版本号顺延 19→21）。
- docs/data/schema.md 登记 M019 / M020 列清单与四条错误码映射（OCH-3004 / OCH-3001 / OCH-1007 复用已登记码，不发明新码）。

### 验证证据

- `:server:core:test :server:persistence-sqlite:test` 全绿（ConversationMessageDomainServiceTest 10 项：三主体组合同一路径 / 无序对唯一与自会话拒绝 / 关系与屏蔽双方向守卫 / 解除即时失效与重建恢复 / 注销账号不可收发 / 非成员 OCH-3001 / 序号单调与游标原子与回滚无残留 / source 凭证留痕 / 会话列表隔离；**幂等管线集成测试以真实 WritePipeline 证明**：同键同参重放返回首次 message_id 与 server_seq 且无重复行、同键异参 OCH-4001、CFG-34 开启时业务行 source / credential_id 由真实调用者推导、回滚后序号无缺口）。
- `openchatctl dev check` 13 阶段全绿（CK-13 扫描 202 tracked 文件零命中；CK-08 503 code 文件无禁止能力；CK-10 白名单 1 路由不变；契约零变更）。

### 决策与遗留

- 决策见 docs/decisions-auto.md D-A-032（迁移编号顺延 + 枚举只登记当日实现形态）/ D-A-033（幂等不重复实现，域层只参与管线事务）/ D-A-034（会话行不复制关系状态，发送时实时判定）。
- 遗留：消息 / 会话 HTTP 路由与契约登记随 T-P2-02 / T-P2-09（历史分页默认值取 CFG-39，App 与 Agent 双入口复用本服务）；撤回 / 删除 / 已读 / 引用 / 转发随 T-P2-02 / 03 以独立表扩展（附录 F）；FR-CON-010 的历史读取侧失效随 T-P2-02 接口层鉴权接线；事件投递随 T-P2-05。B-002（Android SDK）不变。

## 2026-11-14（T-P1-11 权限矩阵自动化断言与水平越权测试）

### 交付内容（分支 feature/T-P1-11-permission-matrix）

- `server/core` 新增 `PermissionMatrixTest`（规格第 8 节权限矩阵自动化断言集，9 项）：
  1. **整表对齐**：`PERMISSION_MATRIX_MAP` 恰 12 个凭证能力行 + 注册行 + 管理员专属行 = `PERMISSION_MATRIX_ROW_COUNT`(14)，`DEFAULT_PERMISSION_SET` 与能力行键集恰等，无能力名携带管理员前缀（防漂移守卫）；
  2. **矩阵第 1 行（注册账号）**：双通道走同一创建路径产物结构一致；human 与 ai 账号签发的凭证权限集合完全相同（H02：类型不影响能力）；注册不产生管理员权限——请求 `admin.ban` 的权限集合直接拒绝（AC-30 语义 / H08）；
  3. **矩阵第 2 行（修改资料）**：设备会话入口（source=app）与 Agent 凭证入口（source=agent）同字段语义一致；**伪造作者守卫**：写行 source / credential_id 是 `CallerAuthResolver` 从 bearer 推导的真实调用者（不信任客户端自报），不是调用方可控任意值；
  4. **水平越权（H05）**：B 账号凭证访问 A 账号的资料写 / 在线状态写能力全部 `CredentialScopeException`（OCH-3005），被拒后目标账号数据不变；
  5. **凭证越权**：权限集合缺所需权限被拒、含权限的能力本账号放行；
  6. **矩阵第 5 行（好友申请）**：非接收方凭证以接收方名义接受 → 权限层拒绝 + 域层第二道（accept 只认接收方）拒绝；接收方本人的 Agent 凭证（绑定接收方）通过 `requirePermission` 后可代为接受（「接收方本人或其 Agent」）；
  7. **矩阵第 11 行（凭证管理）**：`credential.manage` 仅绑定账号可达，他人凭证拒绝；
  8. **矩阵第 14 行（管理员专属）**：四类管理员前缀（admin. / server. / backup. / relay.）签发侧全部拒绝；即使伪造出携带管理员能力的凭证对象绕过签发，校验侧 `requirePermission` 仍拒绝并带 H08 标注；
  9. **判据「越权被拒并留痕」**：越权者的 Agent 凭证经标准写管线（WritePipeline 8 步）对他人账号发起资料写 → 领域调用内 `requirePermission` 拒绝 → 管线第 8 步收敛为 `PipelineRejection(OCH-3005)`，审计行存在（result=OCH-3005、幂等键可追溯、account_id 记真实调用者而非被冒充账号），目标资料未被改写。

### 验证证据

- `PermissionMatrixTest` 9/9 通过（真实 SQLite，测试夹具播种 M001 身份行供关系申请域使用）。
- 回归：`:server:core:test` `:server:jvm:test` 全绿（无退化）；`openchatctl dev check` 13 阶段全绿（CK-13 扫描 201 tracked 文件零命中；CK-08 反模式扫描无命中——测试中的越权调用均走真实守卫，非禁止能力）。
- 契约零变更：本任务为测试集，不新增接口 / 字段 / 错误码 / 事件。

### 决策与遗留

- 矩阵中随业务面尚未实现的行（消息 P2、动态 P4、群 P6、举报处置 P6、注销 P6、备份 P7）不在本测试集预造断言——白名单硬门禁下不提前实现，也不伪造断言；各 T 任务完成时在对应测试集覆盖其矩阵行，本测试集的整表对齐守卫保证能力名不漂移。
- 无新增决策（守卫机制全部复用既有登记实现）；B-002（Android SDK）不变。

## 2026-11-14（T-P1-10 统一 Web 平台骨架：总览 / 账号与凭证 / 自助注册配置 / 服务器设置 / 管理员与角色）

### 交付内容（分支 feature/T-P1-10-web-console-skeleton，续接上轮半成品 npm 脚手架）

- `web/console` Vue 3 单页应用（计划书 3.3 目录 `web/console`，Vue 3 技术选型规格 1332 行）：
  - 导航五页（hash 路由，无新增运行时依赖）：总览 / 账号与凭证 / 自助注册配置 / 服务器设置 / 管理员与角色；
  - 唯一 API 调用点 `src/api/client.js`（D-A-031 白名单边界）：仅调用已登记的 `GET /api/server/v1/metadata`（T-P1-07，规格 2001 行明文该接口服务于统一 Web 平台状态页），统一携带 `X-Openchat-Api-Version`（版本门 OCH-4003），三段封装解析，OCH- 码与 message 展示；
  - 总览页：服务器身份（ID / 证书指纹 / 版本 / 契约版本）、联邦未启动机读声明、媒体与存储限制、可选转写 / 推送适配器与中继端点——全部为 metadata 已登记字段，字段缺失省略显示不填假值；
  - 注册配置页：metadata 的 RegistrationPolicy 只读读数（CFG-25/26/27）；服务器设置页：部署读数 + 指引 `openchatctl admin storage show`；账号与凭证 / 管理员与角色页：依赖尚未登记的 `/api/admin/v1`，页面明确说明（白名单硬门禁，不造数据、不做伪接口），域层能力锚点（T-P1-02/03 已就绪）与权限模型锚点（H05/H08）在页内注明；
  - 界面显示名「星语」仅用于标题文案，代码标识符与路径保持 openchat（规格 21 行）。
- server-jvm `ConsoleRoutes`：`/` 与裸路径 `/console` 重定向到 `/console/`，`staticResources` 由本进程 classpath「console」资源包提供（D-A-030）；缺失资源 404 不用 index.html 掩盖（hash 路由无需深路径回退）；静态资源不属 `/api` 契约接口，不进 routes.allowlist。
- `server/jvm/build.gradle.kts`：`syncWebConsole` Copy 任务把 `web/console/dist`（Vite 产物，不入 Git）拷入 `build/web-console/console` 并挂为 main resources；dist 缺失时 onlyIf 跳过，JVM 构建与测试不受影响。
- `web/console/README.md`：骨架范围、构建与服务序列、白名单与三段封装约定。

### 验证证据

- 新增 `ConsoleRoutesTest` 6 项（守卫失效用例含：缺失资源 404 非 index 掩盖、路径穿越与其他 classpath 资源拒绝；真实产物断言：dist 存在时哈希 JS bundle 经 `/console/assets/` 被服务，6/6 无跳过全过）。
- `vite build` 成功（17 模块；dist/index.html 0.44KB + assets 76KB）。
- Kotlin `:server:jvm:test` 全模块绿（ConsoleRoutesTest 6 + 元信息路由 6 + 身份引导 5 + 配置装配 8 等既有套件）。
- `openchatctl dev check` 13 阶段全绿（CK-02/CK-08 的 FAILED 输出为守卫失效用例预期打印；CK-13 扫描 191 tracked 文件零命中；CK-10 白名单 1 路由完整性不变；CK-14 feature 分支合规）。
- 契约零变更：本任务不新增 / 修改任何接口、字段、错误码、事件（前端只消费已登记接口），routes.allowlist 与生成物不动，CK-12 additive 判定无新增。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-030（classpath 服务 + 产物不入库 + 静态资源不进 API 白名单）/ D-A-031（前端调用白名单边界，未登记页面诚实降级）。
- 遗留：账号与凭证 / 管理员与角色页及注册配置修改能力随 `/api/admin/v1` 契约登记的 T 任务接入；导航其余五项随对应 T 任务加入；数据目录与存储用量页内展示（规格 887 行）随 admin 接口登记。B-002（Android SDK）不变。

## 2026-11-14（T-P1-08 审计日志、source 标注中间件、幂等框架、资源保护限流骨架，计划书 4.2）

### 交付内容（分支 feature/T-P1-08-audit-idempotency-ratelimit，续接上轮半成品）

- M018 迁移（`write_idempotency` / `server_sequence` / `api_request` 追加 `server_seq` + `client` 两列）：幂等记录独立存储（手册 2.7），主键 = 「凭证 ID + 幂等键」，参数指纹 64 位 sha256 CHECK，保留期由 CFG-41 决定且到期惰性清除；全局单行计数器 `seq_name = 'global'` 只允许一行、不得回退为负。回滚说明（R30）写在迁移头注释。
- `server/core/infra` 八个协作类：
  - `WritePipeline`（第 1—8 步标准序列宿主）：版本门 OCH-4003 → 认证 → 幂等（OCH-1002 / 重放 / OCH-4001）→ 限流（OCH-5001 + 退避）→ 领域调用收到 `CallerContext`（不读 actor_type）→ 事务内业务表 + source + 凭证 ID + 序号 + 审计原子生效 → 产出事件事实载体 `Outcome` → 成败都有稳定机器可读码；
  - `CallerAuthResolver`：同一中间件内解析 Agent 凭证与设备会话两类 bearer，`source` 由服务端推导（不采信客户端自报），吊销 / 停用 / 过期的明确判定直接上抛、不回退第二凭证库稀释；
  - `WriteIdempotencyService`：命中返回首次结果与首次 meta，同键不同指纹判 OCH-4001，作用域隔离，TTL 必须为正（禁止永久保留兜底）；
  - `RateLimiter`：CFG-31 次/分钟固定窗口，键取 `account_id`（D-A-028），允许的请求也计数，`peek` 只读供响应 meta 回填；
  - `ApiRequestAuditWriter`：审计只追加不修改；`request_params_redacted` 只存字段名清单 + sha256 摘要（附录 F：不存明文正文或凭证）；
  - `ServerSequenceAllocator`：事务内 UPDATE 抢占 + SELECT 回读，无缺口递增；
  - `ResourceProtectionBus`：限流触发即发布资源保护事实（逐监听器隔离故障，R13 显式暴露），EventDelivery 接线随 T-P2-05；
  - `ErrorCodeMapping`：唯一错误码提取点（载体接口 + 反射读约定属性）。
- server-jvm 装配：`OchRuntimeConfig` 补 CFG-31 / CFG-34 / CFG-41 显式校验（缺失 / 非法启动失败）；`Main` 装配管线；`WriteRoutes.executeStandardWrite` 提供 P2 起全部写路由复用的 HTTP 胶水（头装配 / 三段封装 / 中间重试头回填）；`ServerRoutes.respondError` 支持 `retryAfterSeconds` 与 `requestIdOverride`，使响应 meta 与审计行同源。
- `IdentityCert` 顺带修复 CK-13 门禁：原实现把完整 PEM 装甲标记写成字面量，被 `pem_private_key` 值形态规则命中（T-P1-07 遗留，publish-check 退出码 4）。改为 `PEM_BEGIN` / `PEM_END` 前缀常量 + 逐行剥离，语义不变（支持带算法名的装甲行），扫描不再误报常量。
- docs/data/schema.md 登记 M018 三处变更与四条新增错误码映射（OCH-1002 / OCH-4001 / OCH-5001 / OCH-4003）。

### 验证证据

- 新增 `WritePipelineTest` 6 项（**计划书 4.2 DoD：8 步逐项断言**）：
  1. 版本门缺失 / 不一致 → OCH-4003，认证失败 → OCH-2001，两者均不产生审计行（D-A-026）；
  2. 幂等键缺失 OCH-1002 留审计 / 重放返回首次结果与首次 server_seq 且域调用未再发生 / 同键不同参数 OCH-4001 拒绝第二次写入；
  3. 限流 OCH-5001 + `retryAfterSeconds=30` + 资源保护事实已发布 + H11 跨账号互不影响 + 被拒请求未落业务表；
  4. 业务行、source、凭证 ID（= session_id）、`server_sequence.current_value`、幂等行、审计行同事务同源；
  5. CFG-34 关闭时对外 `sourceTag` 省略，但审计行与业务行 source / 凭证 ID 一条不少；
  6. 领域异常回滚业务写入与序号分配且留 OCH- 审计行；无登记码异常映射 OCH-7002 且**响应不回显原始文本**（本项实测发现管线会泄露异常文本，已按 D-A-029 在管线内集中修复）；回滚后序号无缺口。
- 新增 `WriteInfrastructureTest` 7 项：幂等命中 / 冲突 / 作用域隔离 / TTL 守卫、过期惰性清除、序号单调与同事务连续、限流允许 / 拒绝 / 重置 / peek / 非正参数守卫、审计脱敏（值绝不入库）、认证解析（两类凭证 + 不采信自报 source + 吊销不回退）、错误码提取。
- persistence：`SchemaConstraintsTest` 新增 M018 两表列清单与 105 行守卫（主键唯一、指纹长度、account 外键、只允许 global 单行、计数器不得为负、api_request 新列可空）；迁移计数测试更新至 18 批次；`M018` sha256 入 MANIFEST 并核对一致。
- Kotlin 161 项全过（core 71 含新增 13 项 / persistence 46 / jvm 19 / registration 12 / contracts 7）；Python 61 项单元 + 契约 23 + 故障注入 8 全过。
- `openchatctl dev check` 13 阶段全绿（CK-13 扫描 179 tracked 文件零命中；publish-check 由 FAIL 转为 OK）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-025（幂等表 / 序号表落 M018，事件投递不提前发明）/ D-A-026（审计覆盖边界：认证前拒绝不写伪 source 行）/ D-A-027（幂等键必填，服务端不生成兜底键）/ D-A-028（限流按账号计量）/ D-A-029（未登记码异常不回显原始文本）。
- 遗留：第 7 步不可变事件与 EventDelivery 写入随 T-P2-05（域层已通过 `Outcome` 与 `ResourceProtectionBus` 提供唯一接入点）；存储上限 / 连接数 / 媒体大小 / 补拉上限四类资源保护随 T-P5-03 复用同一触发语义；`X-Openchat-Client` 的取值规范随首个真实写路由（T-P2-09）契约登记确定。B-002（Android SDK）不变。
- 环境备注：`dev check` 的 JVM 段需要显式注入 `OPENCHATCTL_GRADLE_HOME` / `OPENCHATCTL_JAVA_HOME`（未注入时该阶段以 `FileNotFoundError` 崩溃，属工具装配缺失而非门禁失败）。

## 2026-11-14（T-P1-07 服务器元信息接口与能力协商，/api/server/v1）

### 交付内容（分支 feature/T-P1-07-server-metadata，续接上轮半成品）

- 契约登记（CHG-002，纯 additive）：`GET /api/server/v1/metadata` 进 routes.allowlist（auth: none、幂等不适用、cli: server info）与 OpenAPI server surface；`contracts/schemas/server.schema.json` 新增 ServerMetadata / FederationStatus / RegistrationPolicy / MediaLimits / CapabilityAdapter / RelayEndpoint / CertFingerprint 七个共享模型；errors.yaml 按手册 2.5 登记流程新增 OCH-7005（服务器身份不可用，503 不可重试，D-A-023）；生成物重新产出（DTO 6 个新模型、routes.json、文档参考源）。
- 生成器修正：contractgen/model.py 共享 schema 从硬编码文件名清单改为 glob 扫描（新增 server.schema.json 自然纳入）；contractgen/validate.py 前缀校验 startswith 传 tuple（原传 list 使路由校验恒空未暴露——首个路由登记时发现）。
- `ServerMetadataService`（server/core）：稳定身份只读 M001 server_identity 单行（H13：地址只是别名）；身份无行 / 已退役抛 `ServerIdentityUnavailableException`（OCH-7005），不降级不填假身份；联邦恒未启用（H12 / AC-38 机读字段）；注册政策 / 媒体限制 / 适配器 / 中继端点全部来自部署配置（CFG-01/02/11/12/25/26/27/32/13/45/47/48/53），未配置项字段省略。
- server-jvm 落地：`OchRuntimeConfig`（缺失 / 非法聚合点名启动失败；CFG-01 端口成分作监听端口 D-A-022；CFG-02 缺省回退主机名；CFG-47/48 成对校验）；`ServerIdentityBootstrap`（CFG-04 私钥由部署方提供，缺失即启动失败；首次启动生成 UUID v7 稳定 ID + 自签证书，指纹入 M001，重启幂等）；`IdentityCert`（手写最小 DER X.509 v3 + SHA256withECDSA，JDK CertificateFactory 解析 + 验签双确认；公钥由私钥标量做 P-256 点乘推导——修复上轮把曲线生成元当公钥的错误，推导错误被 selfSign 验签当场拒绝）；`ServerRoutes`（统一三段封装 data/meta/error、版本门 OCH-4003、request_id 缺失回填 UUID v7）。
- CLI 补齐（R13 / CK-10）：`openchatctl server info` / `server health` 真实 HTTP 客户端（urllib，--server 必填、--json 三段同构输出、--timeout）；退出码按手册 6.4：0 / 1（服务器登记错误封装，打印 OCH- 码与 doc_url）/ 2 / 5（不可达）；health 校验 AC-38（联邦声明为启用即 exit 1）。新增 14 项 Python 单元测试（本地回环真 HTTP + 失效用例）。
- CK-08 规则修正（D-A-024）：联邦规则从「提及即禁」收窄为「启用 / 实现信号」（词边界 + 未 / 不否定放行 + 值启用判定），规格 10.6 强制要求的未启用声明代码合法；守卫失效注入用例（cross-server federation enabled）实测仍退出码 4，禁令未放宽。
- docs/api/routes/get-api-server-v1-metadata.md 按 18 项模板登记。

### 验证证据

- `dev check` 13 阶段全绿（含 Gradle 全模块 + CK-13 扫描 157 tracked 文件零命中 + CK-14）；契约段：CK-02 22 文件逐字节复现、CK-03/04 双向核对、CK-12 additive 9 项（新 schema def + OCH-7005）、CK-07/10 文档与 CLI 映射齐备。
- 测试：Python 61 项单元（含 server CLI 14 项）+ 契约 23 项 + 故障注入 8 项全过；Kotlin：server/jvm 19 项（元信息路由 6 项含版本门 / OCH-7005 / DTO 往返、身份引导 5 项、配置装配 8 项）+ core 元信息域 5 项（含 OCH-7005 守卫失效）全过。

### 决策与遗留

- 决策见 docs/decisions-auto.md：D-A-021（隐私链接随 T-P1-10 补登）、D-A-022（监听端口取 CFG-01 端口成分）、D-A-023（新增 OCH-7005 走手册 2.5 登记流程）、D-A-024（CK-08 联邦规则收窄为启用 / 实现信号）。
- 遗留：能力变更 / 注册开关变更事件投递随 T-P2-05+ 接线；限流与 api_request 中间件随 T-P1-08。B-002（Android SDK）不变。

## 2026-11-14（T-P1-04 注册双通道共用创建服务）

### 交付内容（分支 feature/T-P1-04-registration，续接上轮半成品）

- M013 registration_invite（邀请码生命周期：UUID v7、方式枚举 CHECK ∈ {invite_code}、code_digest 唯一、used_count ≤ max_uses 数据库底线、必须带 expires_at、吊销 revoked_at）；M014 registration_source_ban（来源封禁：source_identifier 主键、原因必填、永久 / 到期两态）。MANIFEST 追加 sha256；`UtcClock.plusSeconds` 提为持久层公共工具；core 以 api 暴露 persistence（D-A-018）。
- `RegistrationService.registerHuman / registerAgentSelf`：真人通道与自助通道都经 `AccountService.create` 同一创建路径（FR-ACC-005 能力等价 H04，register_channel 是唯一按通道区分的字段）；自助通道风控闸 fail closed 逐道通过：CFG-25 开关 → 输入校验 → 来源封禁 → CFG-28 速率（窗口内含被拒尝试）→ CFG-27 每来源每日配额（只计成功，UTC 日滚动，次日自动恢复）→ CFG-26 邀请原子消费 → 创建账号 + 立即签发首份凭证（H08：默认权限集合不含管理员能力，提权路径测试证明不存在）。
- `RegistrationInviteService`：签发（256 位 Base64URL 明文只出现一次）/ 吊销（幂等）/ 按 ID / 摘要查询 / 原子消费（UPDATE ... WHERE used_count < max_uses 受影响行数判定，并发不超发）；OCH-2005 三形态 + 吊销统一回答，不泄露邀请状态细节。
- `RegistrationPolicy`：CFG-25/26/27/28/35 全部由部署配置显式提供（缺失或非正整数启动失败；CFG-26 开启时验证方式必填，未登记方式报错并列出可用值）。
- 审计留痕：每次自助注册尝试（成功与拒绝）写 self_registration 行，邀请材料只存摘要；审计表即配额 / 速率计数器（重启不失忆、逐行可对账）。
- check-deps：import 层改为「模块 ∪ 声明依赖 ∪ api 传递暴露」闭包（D-A-018），声明层矩阵不变。
- SchemaConstraintsTest 扩展 M013/M014 列清单守卫 + 方式枚举 / used_count 越界 / 空原因 CHECK 失效用例；BootstrapMigrationTest / MigrationRegistryTest / BackupSnapshotTest 更新至 14 批次（降级 / 半迁移注入用例改用 M015）；docs/data/schema.md 登记 M013/M014 与 OCH-2005 / OCH-5001 映射行。

### 验证证据

- `:server:registration:test :server:persistence-sqlite:test :server:core:test :contracts:test` 全绿（注册域 12 项含双通道等价 / 提权拒绝 / 开关关闭不伤已有账号 / 四种邀请无效形态 / 多用邀请恰满 max_uses / 明文不入库全库扫描 / 配额 / 速率 / 封禁到期 / 审计全留痕）。
- `openchatctl dev check` 13 阶段全绿（OPENCHATCTL_GRADLE_HOME / OPENCHATCTL_JAVA_HOME 注入，CK-13 扫描 141 tracked 文件零命中）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-018（core api 暴露持久层 + check-deps 建模）/ M013、M014 顺延记录（Relation 批次落 M015—M017）。
- 遗留：自助注册 / 封禁 / 邀请管理的 HTTP 路由与 API 错误码映射随 T-P1-07 / T-P2-09 契约登记（域层异常已带语义）；注册配置读取接线随 server-jvm 配置任务落地（RegistrationPolicy 已定义启动期校验）。B-002（Android SDK）不变。

## 2026-11-14（T-P1-05 关系与好友申请领域服务）

### 交付内容（分支 feature/T-P1-05-relation）

- M015 relation（无序对规范化 a<b CHECK + 唯一索引，同一双方唯一且可追踪；established / dissolved，不含主体类型字段 FR-CON-006）；M016 relation_request（五态单列互斥 + resolved_at 可审计、幂等键唯一 FR-CON-007、同一双方 pending 部分唯一索引 OCH-4005 底线）；M017 account_remark（owner 私有本地备注 FR-PRO-009）+ relation_block（方向性屏蔽 FR-GOV-004）。MANIFEST 追加 sha256。
- `RelationRequestService`：send（幂等键同键同参幂等返回 / 同键异参 OCH-4001；已建立或未完结申请 OCH-4005；屏蔽守卫；账号 active 守卫）/ accept / reject（仅接收方 OCH-3001）/ cancel（仅发起方）/ expire（显式触发）；并发终结以 UPDATE ... WHERE status='pending' 受影响行数判定。
- `RelationService`：statusBetween 五态唯一判定入口（FR-CON-003）；establish / dissolve（解除后重建复用同一行）/ block / unblock（方向性行，屏蔽不删关系行）/ setRemark / remarkFor / listEstablishedFor（只可见自己的关系 FR-CON-004）。
- 跨服拒绝（FR-CON-014 / 10.6 / OCH-3003）：`AccountRef.resolveLocal` 支持裸 UUID 与 `<uuid>@<serverId>` 全局标识；他服标识明确拒绝不降级本地模糊匹配；裸 UUID 本地不存在同样明确拒绝（账号 active 状态守卫）。
- SchemaConstraintsTest 扩展 M015—M017 列清单 + 自对禁止 / 无序对规范化 / dissolved 必带 dissolved_at / pending 无序对唯一 / 状态枚举 / 幂等键唯一守卫失效用例；BootstrapMigrationTest / MigrationRegistryTest / BackupSnapshotTest 更新至 17 批次；docs/data/schema.md 登记 M015—M017 与关系域错误码映射行。

### 验证证据

- `:server:core:test :server:persistence-sqlite:test :server:registration:test :contracts:test` 全绿（关系域 10 项：三主体组合等价 / 类型不进关系模型 / 状态机互斥与参与者守卫 / 重复申请与解除后重建 / 幂等键 / 跨服拒绝与全局标识受理 / 注销账号不可收发 / 五态判定与方向性屏蔽 / 屏蔽双向守卫 / 备注私有 / 关系列表隔离）。
- `openchatctl dev check` 13 阶段全绿（CK-13 扫描 147 tracked 文件零命中）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-019（屏蔽致申请拒绝不套用 OCH-4005；申请过期触发策略未登记配置，expired 状态由调用方显式触发；裸 UUID 本地不存在按 FR-CON-014 明确拒绝不模糊匹配）。
- 遗留：关系 / 申请 HTTP 路由与事件投递随 T-P1-07 / T-P2-09 契约登记；FR-CON-010 的消息 / 动态受众 / 群成员资格 / 事件权限同步失效由各消费域按本表状态判定（接线随 T-P2 各任务，域层已提供唯一事实源）。B-002（Android SDK）不变。

## 2026-11-14（T-P1-06 账号发现：ID 精确搜索与二维码 / 邀请码 / 邀请链接解析）

### 交付内容（分支 feature/T-P1-06-discovery，续接上轮半成品）

- `AccountDiscoveryService`（发现领域服务，FR-CON-004 / 005 / 10.6）：`searchByExactId` 只按精确 ID 解析（裸 UUID 或 `<uuid>@<serverId>` 全局标识，复用关系域 `AccountRef.resolveLocal`，跨服 OCH-3003 同口径）；`mintInvite` 一次产出三种同源表示（二维码 JSON 载荷 / Base64URL 邀请码 / `<base>/invite/<code>` 邀请链接）；`resolveInvite` / `resolveQrContent` 同一校验链：载荷解码 → 本实例 server_id 与证书指纹比对（10.6 保留字段，未来联邦协商复用）→ 账号 active 可发现守卫。
- `InviteMaterialCodec`：strict JSON 编解码（未知键即拒绝，与 API 载荷的 ignoreUnknownKeys 刻意相反——发现材料是安全敏感的机器可读凭证载体）；载荷字段集白名单恰为五键（type / server_id / account_id / cert_fingerprint / base_url），结构性保证 DoD：二维码不含长期管理员密码——携带口令 / 密钥 / token 的材料不可构造；缺字段、type 不符、非 JSON、非法 Base64URL、链接形态非法统一 OCH-1007 语义拒绝。
- 材料无状态不入库：签发人自行分发，可发现性由账号状态实时判定（注销中 / 已注销不可发现、不可签发，旧材料自然失效）；M001 server_identity 单行为身份事实源，未初始化即平台级错误；base_url 取 CFG-01（缺失由配置层启动失败，服务不兜底）。
- 只有 active 账号可被发现（复用 `AccountService.byId` + 状态守卫）；返回公开展示信息（actor_type / displayName / signature / avatarMediaId，FR-CON-001 / 015：类型标识不改变能力）。
- server/core 增加 kotlinx-serialization-json 依赖（根构建已统一应用 serialization 编译器插件，无新增插件）。
- 测试 5 项含守卫失效用例：精确搜索不模糊不枚举、三表示同源往返与逐字节可复现、字段集白名单与超集 / 缺字段 / type / 非 JSON 拒绝、他服 server_id 与指纹不匹配 OCH-3003 不降级本地解析、注销中不可发现不可签发。

### 验证证据

- `:server:core:test` 全绿（发现域 5 项 + 既有 58 项回归）。
- `openchatctl dev check` 13 阶段全绿（OPENCHATCTL_GRADLE_HOME / OPENCHATCTL_JAVA_HOME 注入，CK-13 扫描 154 tracked 文件零命中）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-020（二维码 / 邀请材料线格式键名取 snake_case；材料解析错误统一 OCH-1007 语义；材料无状态不入库）。
- 遗留：发现与邀请材料 HTTP 路由随 T-P1-07 / T-P2-09 契约登记（`/invite/<code>` 链接形态已可解析，路由未登记前白名单不含）；连接二维码（连接材料另行编码）随服务器元信息 / 部署任务（T-P1-07）落地。B-002（Android SDK）不变。

## 2026-11-13（首轮运行）

### T-P0-01 开工确认表

- 核对规格 v1.1.3 第 21 节 10 项 + 附录 J 21 项，全部通过，输出 `docs/00-freeze-checklist.md`。
- 实证核对：CFG 条目计数 = 64（findstr）、10.16.6 / I.16 / I.17 存在、冻结批准记录于第 21 节第 10 项。
- 纯文档任务，按计划书 10.1 豁免契约与测试。

### 环境探测与工具链决策

- 发现：git 位于 `D:\tools\git`（未入 PATH，调用时显式加入）；node v24.22.1、python 3.15.2 可用；choco 存在。
- 缺失：JDK / Gradle / Android SDK。github.com 直连受阻（下载 0 字节），改用 Azure CDN（Microsoft JDK 21.0.13）与腾讯镜像（gradle-8.14.2）后台下载。
- 决策：`openchatctl` 用 Python 实现（手册未限定 CLI 语言；本机 Python 3.15 可用；契约校验与生成器同为 Python，符合"自研生成器"要求）。
- Android SDK 缺失期间：settings.gradle.kts 条件包含 Android 模块，JVM/契约/工具链管线不受影响；Android SDK 在进入 Android 相关任务（T-P1-09 起）前必须解决，否则按断点规则登记。

### T-P0-02 仓库骨架（进行中→完成）

- 建仓：main 分支、local config（user= openchat-impl-agent）、core.hooksPath=.githooks。
- 目录骨架 30 个目录（计划书 3.3 全部模块 + contracts 子目录 + tests 四类 + .githooks）。
- Gradle 多模块：版本目录 libs.versions.toml（Kotlin 2.2.20 / Ktor 3.3.1 / SQLite JDBC 3.50.3）、settings.gradle.kts（条件包含 Android）、根 build（JVM 工具链 21，排除 Android 模块）、17 个模块 build 文件（依赖方向按 3.3 矩阵）。
- `openchatctl check-deps`：Python 实现，双层检查（Gradle project() 依赖矩阵 + Kotlin import 扫描），17 模块全绿。
- 守卫有效性实测：临时注入 `:server:core -> :api:app` 非法依赖，检查器报 1 violation 退出码 4；还原后复绿。
- 钩子：commit-msg（T 编号格式，merge/init 豁免）+ pre-commit（禁直推 main/develop、禁暂存密钥/运行时文件）。
- CHANGELOG 骨架、worklog、blockers、known-issues 建立。

## 2026-11-14（T-P0-03 契约源与自研生成器）

### 交付内容（分支 feature/T-P0-03-contract-generator）

- 契约源（contracts/，唯一真相源）：
  - `version.yaml`（contract 0.1.0 / event contract v1）；`schemas/` 5 个 JSON Schema 2020-12 文件、19 个 $defs（UuidV7、Timestamp、统一响应封装 data/meta/error、附录 D 13 必填事件信封等）。
  - `openapi/` 5 个 surface（app/agent/admin/server/relay）OpenAPI 3.1.0 骨架，paths 为空（契约先行，路由随业务任务加入）；`asyncapi/openchat.events.v1.yaml`（agentWebhook + agentWebSocket 双通道共享 EventEnvelope，H20）。
  - `errors.yaml` 7 类 37 个 OCH- 错误码（段位 1xxx—7xxx）；`events.yaml` 10 组 66 个事件类型；`routes.allowlist.yaml` 7 前缀 + 空路由（CK-10/R75）；`CHANGELOG.md` CHG-001。
- 自研生成器 `tools/openchatctl/openchatctl/contractgen/`（Python，无第三方代码生成器）：
  - `contract validate`（CK-01：schema 合法性、$ref 全解析、错误码段位、事件组一致性、白名单双向检查）
  - `contract generate`（16 个生成物：Kotlin DTO/@Serializable 枚举/OpenchatJson/ApiVersions/OchErrorCode/EventType + routes.json + docs/api/*.md + manifest.json，带 GENERATED 头与只读标记）
  - `contract check`（CK-02：SOURCE_DATE_EPOCH 固化重放逐字节比对 + sha256，手改/删文件退出码 4）
  - `contract routes`（CK-03 报告）、`contract baseline/diff`（CK-12：指纹 diff，breaking/additive 分类，手册 7.1 破坏性变更清单）
- `contracts/generated/` 16 文件入库（只读产物，manifest 锁哈希）；contracts Gradle 模块挂 generated/kotlin 为源集，kotlinx-serialization 依赖。

### 验证证据

- `contract validate` OK（CK-01）：19 defs / 37 错误码 / 66 事件 / 0 路由。
- `contract generate` + `contract check` OK（CK-02）：16 文件逐字节复现。
- `contract routes` OK（CK-03）、`contract diff` OK（CK-12，与 compat.baseline.json 零变更）。
- Kotlin 测试 7 PASSED（未知字段容忍、必填缺失抛异常、错误码/事件注册表、版本常量）。
- Python 测试 23 OK（CK-01 守卫注入 4 例、确定性 2 例、CK-02 守卫 2 例、未知字段双向 6 例、CK-12 分类 7 例）。
- 守卫实测：手改 generated 文件与删除 routes.json 均 CK-02 退出码 4。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-001—D-A-005（含 T-P0-02 settings.gradle.kts 回归修复）。
- 遗留：无新增阻塞；B-002（Android SDK）不变。

## 2026-11-14（T-P0-04 SQLite 引导、M001—M004 迁移与备份快照接口）

### 交付内容（分支 feature/T-P0-04-sqlite-bootstrap）

- 迁移文件 `server/persistence-sqlite/src/main/resources/migrations/`：
  - M001 `server_identity`（单行约束 + UUID v7 CHECK）、M002 `backup_manifest`、
    M003 `api_request`（脱敏参数 + 幂等键索引）、M004 `theme_definition`；
  - `MANIFEST.txt` 登记每个迁移的 sha256（R30 迁移不可变 / 迁移哈希比对），
    启动时校验已应用迁移校验值，漂移即 OCH-7002 拒绝启动；降级运行同样拒绝；
  - 每个迁移独立事务执行，失败整体回滚、保留原库不动（OCH-7002）。
- SQLite 引导 `SqliteDatabase`：`<OCH_DATA_DIR>/db/openchat.sqlite3`（CFG-08 派生），
  WAL（结果非 wal 即拒绝启动）、foreign_keys、synchronous=FULL、busy_timeout、
  启动 integrity_check（R81）；任一步失败关闭连接并保留原库。
- 数据根目录 `DataRoot`（CFG-64 / 规格 10.16）：环境变量解析 + 三端默认路径、
  绝对路径校验、10 个固定子目录、启动清空 tmp/、拒绝根目录内 secrets/ 与 backups/、
  拒绝单独设置 OCH_DB_SQLITE_PATH / OCH_MEDIA_DIR（派生只读值）。
- 备份一致性快照接口 `createConsistentSnapshot`：`VACUUM INTO` 事务一致快照
  （禁止直接拷贝运行中的库，10.11），输出目录必须在数据根目录外（CFG-10）、
  拒绝覆盖、快照 integrity_check + 迁移版本比对 + sha256 校验值。
- 列清单登记 `docs/data/schema.md`（规格 11 / 附录 F 逐项对照），测试断言实际列一致。

### 验证证据

- Gradle：`:server:persistence-sqlite:test` 37 PASSED（迁移 10、注册表 7、数据目录 12、
  快照 5、约束 4），含守卫失效用例：篡改已应用迁移校验值、降级运行、损坏库文件、
  非法 UUID v7 / 时间戳 / source 枚举、快照目录越界均被真实拒绝。
- 回归：`:contracts:test` 通过；`check-deps` 17 模块全绿；`contract check` CK-02 全绿；
  Python 契约测试 23 OK。
- 快照一致性实测：写入 api_request / theme_definition 后快照可独立打开，
  integrity_check ok、行数与源库一致、sha256 可复现。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-006 / D-A-007。
- 遗留：无新增阻塞；B-002（Android SDK）不变。

## 2026-11-14（T-P0-05 测试与质量门禁基线）

### 交付内容（分支 feature/T-P0-05-ck-framework）

- CK 登记表 `ck_registry.py`：CK-01—CK-14 逐条登记标题、门禁命令与真实校验器，作为手册第 7 节的单一映射源。
- `openchatctl dev check`（`devcmd.py`）：手册 6.8 固定顺序 13 阶段一键检查，末尾按 6.8 修订追加 CK-13 脱敏扫描与 CK-14 版本管理；任一阶段失败（含阶段崩溃）停止并退出码 4。
- `openchatctl dev test --suite`：六层测试入口（unit / integration / contract / e2e / faults / security），unit 层先跑 Gradle 全模块测试再跑 `tests/unit/`（Python），空测试集为 DoD 允许的可运行通过。
- CK-07 / CK-10 校验器（`ck_checks.py`）：docs/api 路由条目与白名单双向同步、接口完整性三要素（文档 / CLI / CT）校验；空白名单为合法零报告。
- CK-08 禁止能力静态扫描：规则外置 `forbidden_capabilities.json`（R11 十三项中英模式），扫描 server / app / web / tools 代码文件。
- CK-13 脱敏扫描（`privacy.py`）：全 tracked 文件扫描，值形态 5 条规则（PEM / 手机号 / 用户目录 / 工作区路径 / 密钥形赋值），豁免逐条登记 `docs/privacy-exemptions.json`（R67 强制字段），无全局开关。
- CK-14 版本管理检查（`release_check.py`）：分支名简化 Git Flow、非 merge 提交备注 T 编号、tag 语义化、PR 模板五必填字段。
- 故障注入框架 `tests/faults/harness.py`：计划书 10.2 故障分类 8 场景登记，开关式 FaultInjector（默认惰性，未开启布防即拒绝）。
- PR 模板 `.github/PULL_REQUEST_TEMPLATE.md`：R71 五必填字段。
- 守卫失效用例：CK-08 命中检出 / 干净树放行、CK-13 各规则命中 / 占位符放行、CK-14 各格式正反例、dev check 阶段失败与崩溃均退出码 4、故障注入未开启拒绝布防。

### 验证证据

- `openchatctl dev check` 全 13 阶段 GREEN（含 JVM 单元层 Gradle 全模块测试、CK-13 全量扫描 108 个 tracked 文件、CK-14 分支 / 提交 / tag / PR 模板检查）。
- Python 单元测试 21 项（tests/unit）+ 故障注入 8 项（tests/faults）全过；契约测试 23 项回归通过。
- CK-13 正向证明：测试夹具合成样例（假 PEM / 假手机号 / 假密钥赋值 / 假用户路径）均被真实命中，仅 R66 合成形式按 R67 豁免登记放行。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-009 / D-A-010 / D-A-011。
- 遗留：无新增阻塞；B-002（Android SDK）不变。

## 2026-11-14（T-P0-06 openchatctl 基础命令体系）

### 交付内容（分支 feature/T-P0-06-cli-baseline）

- 命令注册表 `commands.py`：14 条命令单表登记（名称 / 用法 / 帮助 / 依据引用 / 运行器），`__main__` 只做最长前缀匹配调度与帮助渲染，未登记命令明确报错退出码 2；新增命令只加表行，不再写 if 链。
- 逐命令帮助 `openchatctl help <cmd>`：用法、说明、依据（CK / R / 手册章节），满足手册 6.10「帮助文本必须包含对应接口 ID 与契约测试编号」的工程侧要求。
- `config check`：附录 I CFG-01—64 机读字典 `config_dict.json`；OCH_ 前缀、字典成员性、重复声明三查；I.14 禁止项由成员性收编；值内容不查（路径类合法值避免误报，tracked 文件由 CK-13 覆盖）。
- `dev trace <commit>`：commit → T（subject 或 merge 分支名解析）→ AC/CT/CFG/FR/H 引用 → 进度表行 → CHANGELOG 条目 → tag → 发布产物；断链（无 T / 无进度行 / 无 CHANGELOG）退出码 4；`--json` 输出。
- `contract docs`（CK-07 官方门禁命令）由 ck_checks.run_docs_sync 提供实现并登记。
- 守卫失效用例：未知命令 / 未知 help / 未登记变量 / 禁止项形态变量 / 重复声明 / 缺文件 / 断链三处（无 T、无 CHANGELOG）均为真实失败路径测试；临时 git 仓库全链路 trace 实测。

### 验证证据

- dev check 13 阶段全绿（CK-08 扫描器曾自命中 configcmd.py 文档字符串，已改写措辞消除自匹配，41 个代码文件复扫通过）。
- Python 单元测试 39 项全过；契约回归 23 项通过。
- 实测：`dev trace` 对 T-P0-04 / T-P0-05 合并提交输出完整链；`config check` 对字典变量放行、对 OCH_FEDERATION_SWITCH（I.14 形态）退出码 4；未知命令 / 未登记 help 退出码 2。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-012 / D-A-013。
- 遗留：无新增阻塞；B-002（Android SDK）不变。

## 2026-11-14（T-P0-07 配置示例与脱敏模板）

### 交付内容（分支 feature/T-P0-07-config-example）

- `config/*.example` 10 个分组示例（A 服务器与身份 … J CLI 契约与数据目录），覆盖附录 I CFG-01—64 全部变量：逐变量 CFG 编号 / 中文名 / 用途一句 / 缺失非法行为一句，值全部留空；CFG-39/40/41 注明必须由部署显式提供不预填（D-A-014）。
- `contracts/privacy.yaml`：12.1 隐私分类 7 类（身份与账号 / 凭证与密钥 / 通信内容 / 行为与关系 / 环境与拓扑 / 运行产物 / 元数据载体）、R66 允许与禁止脱敏形式、5 条值形态规则（PEM / 手机号 / 用户目录 / 工作区路径 / 密钥形赋值）；privacy.py 改为从该文件加载规则，四道校验共用同一规则集与同一脱敏字典（D-A-015）。
- `openchatctl privacy publish-check`：第四道实现——扫描干净 + 豁免结构合法 + 豁免未过期三重机械检查，通过后输出 7 类人工逐项确认清单（R64 / 12.3）。
- `openchatctl docs check`：示例与字典逐项一致校验（DQ-11 / DQ-12）——64 变量全覆盖、无未登记变量、已废弃无前缀名（PAGINATION_DEFAULT_LIMIT 等）不得作为声明出现、每条声明必须带 CFG 编号注释、模板值必须留空。
- 守卫失效用例：缺字典硬报错、过期豁免拦截第四道、缺示例逐变量报告、留值 / 无 CFG 注释 / 废弃名声明 / 未登记变量均真实失败。

### 验证证据

- dev check 13 阶段全绿；CK-13 扫描 114 tracked 文件（含新增 yaml 与示例）零命中（规则定义文件不自命中）。
- Python 单元测试 50 项全过；契约回归 23 项通过。
- 实测：`docs check` 对仓库 10 个示例全过；`privacy publish-check` 输出 7 类清单且机械门全过；豁免登记 rule 键与 privacy.yaml 规则标签一致性有专项测试。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-014 / D-A-015。
- 遗留：无新增阻塞；B-002（Android SDK）不变。

## 2026-11-14（T-P1-03 AgentCredential 签发 / 轮换 / 停用 / 吊销 / 最近使用 / 一键停用）

### 交付内容（分支 feature/T-P1-03-agent-credential）

- M012 迁移：`agent_credential` 追加 `last_used_at` / `disabled_at` / `previous_token_hash` 三列（RFC 3339 GLOB CHECK、前值 length > 0 CHECK）与 `previous_token_hash` 部分唯一索引（同一凭证值不得被两份凭证同时认领）；MANIFEST 追加 sha256；SchemaConstraintsTest 扩展列清单与守卫失效用例。
- `AgentCredentialService`（规格 11 / FR-ACC-012—014 / H05—H07）：
  - 签发：必填有效期（D-A-016）、CFG-30 上限统计只算仍可用凭证（停用释放名额，禁止静默复用旧凭证）、注销中 / 已注销账号拒绝签发（FR-STS-004）、权限集合非空无重复且管理员能力直接拒绝（H08 / OCH-3005）；
  - 轮换：同 credential_id 只换凭证值，前值哈希入 `previous_token_hash`，旧值立即失效判 OCH-2004，`last_used_at` 清零，广播 ROTATED 事件；
  - 校验（认证中间件唯一入口）：判定顺序 不存在 OCH-2001 → 吊销 OCH-2003（优先）→ 停用 OCH-2004 → 过期 OCH-2002；前值识别为「轮换后旧值失效」不泄露轮换代数；空 `expires_at` fail closed（D-A-016）；校验通过刷新最近使用时间，失败不刷新；
  - 停用 / 吊销：幂等且不重复广播；已吊销凭证不再被改为停用（吊销优先不被改写）；一键停用 / 全吊销只作用于目标账号；
  - `requirePermission`：凭证必须属于目标账号（H05 水平越权守卫）、管理员能力任何账号凭证不可达（H08）、权限集合必须包含所需权限。
- `CredentialInvalidationBus`（H07 失效传播）：领域层只发布「凭证状态已变」事实；WebSocket 连接层与 Webhook 投递层各自订阅（T-P2-06 / T-P2-07 落地时接入，无需改动凭据服务）；同步广播逐监听器隔离故障，部分失败抛 `CredentialInvalidationPropagationException`（状态已提交不回滚，R13 显式暴露传播故障）；事件类型取契约登记的 account.credential_rotated / deactivated / revoked（CK-04 白名单内）。
- AuthModels 各认证异常补 `errorCode` 属性（OCH-2001—2004），错误码映射登记进 docs/data/schema.md；CFG-30 超限映射 OCH-1007（31 个登记码无专项码，不发明新码）。

### 验证证据

- Kotlin 86 项全过（core 44 含凭证域 21 项：绑定唯一性 / 多凭证并存 / 只存哈希全表扫描 / 轮换旧值立即失效 / 轮换拒绝吊销凭证 / 轮换清零最近使用 / 过期边界 / 空 expires_at fail closed / 参数守卫 / CFG-30 上限与名额释放 / 管理员能力拒绝 / 跨账号越权 / 失效传播与故障隔离 / 幂等不重复广播 / 一键停用账号隔离 / 全吊销 / 注销期签发拒绝 / 最近使用与来源可查 / 失败不刷新 / 不泄露存在性 / 权限矩阵整表对账 / JSON 往返防手改；persistence 42 含 M012 列与 GLOB / 前值唯一守卫）。
- `openchatctl dev check` 13 阶段全绿（CK-13 扫描 136 tracked 文件零命中；CK-08 / CK-02 的 FAILED 输出为守卫失效用例预期打印，非门禁失败）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-016（有效期必填）/ D-A-017（迁移编号顺延）。
- 遗留：凭证失效到 WebSocket 断连 / Webhook 停投递的接线在 T-P2-06 / T-P2-07（连接层尚未存在，域层已通过失效总线提供唯一接入点）；Agent 凭证 HTTP 路由随 T-P1-07 / T-P2-09 契约登记。B-002（Android SDK）不变。

## 2026-11-14（T-P1-02 认证模块：密码强哈希与设备会话）

### 交付内容（分支 feature/T-P1-02-credential-session）

- M011 password_credential：username 实例内唯一（FR-ACC-008）、password_hash / password_salt 分列、hash_params JSON 对象 CHECK；MANIFEST 追加 sha256。
- PasswordHasher：PBKDF2WithHmacSHA256（JDK 自带，非通用快速哈希）；CFG-06 最低参数门槛（迭代 ≥100k、盐 ≥16 字节、密钥 ≥256 位），低于门槛显式拒绝不静默降级；常数时间比较。
- PasswordCredentialService：注册（唯一冲突 UsernameTakenException）、登录（失败统一 OCH-2001 语义，不枚举用户名）、改密（须验当前密码，全新盐 + 可选参数升级）。
- DeviceSessionService：多设备并存；单设备撤销不影响其他会话（FR-ACC-017 判据）；刷新令牌一次一换、会话绝对到期不延长（禁无限续期）；校验区分 OCH-2002 过期 / OCH-2003 撤销；revokeAllForAccount 一键停用。
- SchemaConstraintsTest 扩展 M011 列清单与唯一性 / JSON / FK 守卫；迁移计数相关测试更新至 11 批次。

### 验证证据

- Kotlin 测试全过（含弱参数拒绝、重复用户名、错误凭据不枚举、改密盐轮换、多设备撤销隔离、刷新轮换旧值失效、过期拒绝、一键停用隔离）。
- `openchatctl dev check` 13 阶段全绿（CK-13 扫描 130 tracked 文件零命中）。

### 决策与遗留

- UsernameTakenException 的 API 层错误码映射待契约登记 auth 路由时确定（当前 31 个 OCH 码无「用户名已存在」专项，域层只抛冲突语义异常），不影响本层判据。
- B-002（Android SDK）不变。

## 2026-11-14（T-P1-01 账号领域核心与 M005—M010 迁移）

### 交付内容（分支 feature/T-P1-01-account-core）

- M005—M010 六个迁移：account（统一账号实体）、account_profile（展示资料 + source 登记）、account_presence（四种在线状态）、device_session（令牌只存哈希）、agent_credential（权限集 JSON 数组）、self_registration（注册留痕）。MANIFEST.txt 追加 sha256；SqliteDatabase.connection / UtcClock 提为 public 供领域层使用。
- `UuidV7`：修复版本半字节位置与 8-4 时间戳分组（初版实现把时间戳写成单一 12 位组、版本 nibble 位置错误，未通过迁移 GLOB；已修复并新增 UuidV7Test 四项守卫：格式 1000 次、万条同毫秒无碰撞、时间戳推进字典序递增、v4/坏变体拒绝）。
- `server/core` 账号领域服务：AccountService（同事务创建账号+资料+offline 状态行；状态单调、deactivated 终态；updateActorType 无权限分支）、AccountProfileService（profile_version 单调 + 乐观并发冲突异常）、AccountPresenceService（deactivating 仅在账号注销中可设、已注销不得上线）。
- SchemaConstraintsTest 扩展至 M005—M010 列清单守卫 + 枚举 / 外键 / revoked_at / JSON 数组守卫失效用例；BootstrapMigrationTest / MigrationRegistryTest / BackupSnapshotTest 更新至 10 批次。
- docs/data/schema.md 登记 M005—M010 列清单与一致性规则。

### 验证证据

- `:server:core:test :server:persistence-sqlite:test :contracts:test` 全绿（58 项 Kotlin 测试）。
- `openchatctl dev check` 13 阶段全绿；`contract check` 单跑 OK（契约测试段出现的 CK-02 FAILED 输出为守卫失效用例的预期打印，非门禁失败）。

### 决策与遗留

- 无新增决策；B-002（Android SDK）不变，不影响本任务。

## 2026-11-14（T-P0-08 进度表核对与 P0 门禁）

### 交付内容（分支 feature/T-P0-08-progress）

- 进度表与计划书第 7 节逐一对账：80 个任务 ID 数量一致、顺序一致、无缺失无多余、状态枚举合法（脚本核对，纯文档任务按计划书 10.1 豁免契约 / 测试）。
- P0 阶段门禁记录写入 docs/01-progress.md：进入条件、T-P0-01—08、五项产物、退出条件逐项核对，全过；白名单 0 路由确认无业务伪实现。
- 已知问题清单登记 KI-001（Android SDK 缺失，与 blockers.md B-002 互引）。

### 验证证据

- 对账脚本输出：plan count 80 / progress count 80 / missing 0 / order ok。
- P0 门禁九项核对全过（见 docs/01-progress.md P0 门禁记录表）。

### 决策与遗留

- 无新增决策；P0 阶段完成，下一阶段 P1（T-P1-01 账号领域服务与 M005—M010 迁移）。

## 2026-11-14（T-P2-06 Webhook 投递：签名 / 时间戳 / 防重放 / 超时 / 退避 / 死信 / 手工补投）

### 交付内容（分支 feature/T-P2-06-webhook-delivery）

- `WebhookDeliveryService`（core/event）：附录 E 六态状态机推进——三段式 dispatchDue（D-A-049：phase 1 持锁事务选取到期候选 pending / requeued / retrying 到期 / 崩溃遗留 delivering 并标记 delivering 累计 attempts；phase 2 锁外逐行 POST，单行故障隔离；phase 3 逐行独立事务推进终态）；指数退避基数 CFG-35、上限 3600s、最大尝试 8 次（D-A-048 常量）；死信经 requeue 手工补投（只对 dead 适用、重置预算、同一事件 ID 重发、不产生新投递行）；候选按订阅 × server_seq 升序；凭证全停用 / 吊销账号不选取（H07）；目标配置缺 url / 非 https 直接死信（D-A-050）。
- `WebhookSignature`（core/event）：服务器身份私钥签名（D-A-047）、signature 字段值 `t=<unix秒>,v1=<base64(DER)>`、规范签名串（时间戳 + 信封身份字段）、verify 统一验签入口（篡改 / 超窗 / 坏格式 / 错钥全拒）、防重放窗口 300s。
- EventService 重构：mapEventRow / sourceFromWire 提为文件级共享映射，新增 delivery(event, subscription) 按键查询；EventModels 新增 DeliveryNotFoundException（OCH-3001）/ DeliveryNotDeadException（OCH-1007）。
- server-jvm：HttpWebhookTransport（java.net.http，CFG-14 整体超时、5s 连接超时、不跟随重定向、非 2xx 记失败）；OchRuntimeConfig 装配 CFG-14（缺失 / 非正整数启动失败点名）；Main 装配签名器（IdentityCert 同密钥对）+ 后台单线程投递循环（scheduleWithFixedDelay 5s，逐轮 try/catch 隔离，启动日志含 webhook 段）。
- 契约：asyncapi agentWebhook 通道 description 登记签名机制口径（CHG-005 additive，零结构变更；contract validate / generate / check / diff / routes 全绿）。
- 测试：WebhookDeliveryServiceTest 8 项（重复补投同 ID 不新增行 / 补投仅死信 / server_seq 升序乱序安全 / 指数退避序列 + 超时异常记失败 + 死信冻结 / 真实 EC 密钥验签 + 篡改 + 重放窗口 + 坏格式 + 错钥 / H07 停投与 paused 不 fanout / 非法目标首投即死信 / 崩溃遗留 delivering 重投）；OchRuntimeConfigTest 扩展 CFG-14（全量装配 + 缺失点名）。

### 验证证据

- core 132 项 + jvm + persistence 49 + contracts 全绿（gradle :server:core:test :server:jvm:test :server:persistence-sqlite:test :contracts:test）。
- `contract validate / generate / check / diff / routes` 全绿（diff 无新增破坏性，基线不变）。
- `dev check` 13 阶段全绿（见提交前运行记录）。

### 决策与遗留

- D-A-047—051（签名密钥口径 / 退避常量与补投语义 / 临界区外 HTTP / https 强制与 H07 停投 / 投递状态事件不发射防自指循环）。
- 遗留：KI-003（状态事件随 T-P2-08）、KI-004（mock-agent https 随 T-P2-10）、KI-005（event subscribe / replay CLI 随 T-P2-09）；B-002（Android SDK）不变。

## 2026-11-14（T-P2-07 WebSocket 事件通道：认证 / 心跳 / 断线游标补拉 / 连接数限制 / 吊销断链）

### 交付内容（分支 feature/T-P2-07-ws-event-channel）

- `WsConnectionRegistry`（core/event）：连接登记表（CFG-33 单账号上限注册时检查，超限抛 WsConnectionLimitException OCH-5003 拒绝新连接不踢已有连接）；订阅 CredentialInvalidationBus 实现凭证吊销 / 停用 / 轮换立即断链（H07，关闭回调由连接层注册，core 不依赖任何 WebSocket 实现）。
- `AgentEventPullService`（core/event）：游标补拉（升序、按游标幂等 FG-16）；limit 缺省取 CFG-19 上限，显式超限抛 WsPullLimitException OCH-5005 不静默截断（规格 I.6 手册 2.10）；EventService 新增 latestSeqForAccount（实时推送起点，无事件返回 0）。
- `EventEnvelopeWire`（core/event）：eventEnvelopeJson 共享序列化——Webhook 与 WebSocket 同一信封 DTO 同一 JSON 产出（手册 2.11「一个字节都不允许各写一套」，H20 同一事件 ID 同一去重语义）；WebhookDeliveryService 改为复用（零行为变更）。
- server-jvm `AgentWebSocketRoutes`（/ws/agent/v1，FG-16 / CHG-006）：握手 Authorization Bearer Agent 凭证认证（设备会话不适用本通道，D-A-053；缺 / 未知令牌关闭码 4401，吊销 / 停用 / 过期 4403）；连接登记（CFG-33 超限先发 OCH-5003 错误帧再 4429 关闭）；实时推送循环（连接建立时取当前最大序号为起点、按游标轮询增量推送，at-least-once 接收方按 event_id 去重 D-A-053；发送互斥锁串行化并发写帧）；pull 控制帧（坏 JSON / 未知 kind / 缺 cursor / 负游标 / 非正 limit → 错误帧 + 4400 关闭；补拉逐帧带签名（D-A-047 同口径）+ pull_complete 终止帧；CFG-19 超限错误帧 OCH-5005 retryable + CFG-35 退避建议且连接不断开）；吊销断链经失效总线 launch close 4403。
- Main 装配：WebSockets 插件 CFG-16 ping/pong（超时 = 2 倍心跳）；失效总线从 AgentCredentialService 构造贯通（Webhook 投递以选取时凭证状态校验承担同一判据 D-A-050，不重复订阅）；启动日志补 ws 段。OchRuntimeConfig 新增 CFG-16 / CFG-19 / CFG-33 三个必填变量（缺失或非正整数启动失败点名）。
- 契约：asyncapi agentWebSocket 通道 description 登记连接与控制帧协议口径（CHG-006 additive，认证 / 心跳 / 推送 / 控制帧 / 关闭码 4400/4401/4403/4429 / 连接数；D-A-052——WS 关闭码为传输层语义不占 OCH- 字典）；contracts/CHANGELOG.md 登记 CHG-006。
- 测试：AgentWebSocketRoutesTest 9 项（缺凭证与未知令牌 4401 / 已吊销令牌 4403 / pull 升序信封帧逐帧真实 EC 验签 + pull_complete 游标 / CFG-19 超限 OCH-5005 错误帧且连接保持 / CFG-33 超限 4429 且预填连接不受影响（持有连接计数与配额释放语义由 core 层覆盖）/ 连接中途吊销立即 4403 / 断线期间事件重连后全部补齐 / 在线期增量推送 / 未知 kind 4400）；AgentWebSocketGatewayTest 8 项（CFG-33 上限 / 注销释放配额 / 吊销只断对应凭证连接 / 轮换与一键停用断链 / 游标补齐与幂等 / CFG-19 缺省与超限 / latestSeqForAccount / close 解除总线订阅）；OchRuntimeConfigTest 扩展 CFG-16/19/33。
- 测试收尾修复：CFG-33 路由测试原稿以客户端 cancel 撕断持有连接，ktor 内存引擎下服务端会话无法感知导致 runTest 悬挂 60s（jstack 定位全协程静止等待）；改为预填注册表证明超限拒绝路径，持有连接语义保留在 core 层测试。

### 验证证据

- core 141 项 + jvm 45 + persistence 49 + contracts 7 全模块测试绿（gradle 四模块 0 失败）。
- `contract validate / generate / check / diff / routes` 全绿（check 38 文件逐字节复现；diff 判定 additive 无新增破坏性）。
- `dev check` 13 阶段全绿（CK-08 反模式扫描 528 文件、CK-10 路由完整性 9 路由、CK-13 零命中）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-052（WS 关闭码传输层语义 / 控制帧协议登记口径）/ D-A-053（连接级游标轮询推送 + 双通道复用信封与签名实现 + 设备会话不适用 WS）。
- 遗留：投递状态事件随 T-P2-08（KI-003，D-A-051）；event subscribe / replay CLI 与订阅 HTTP 路由随 T-P2-09（KI-005）；mock-agent HTTPS 端点随 T-P2-10（KI-004）；多实例 WS 轮询与限流 / 锁外置随 T-P5-03 评估。B-002（Android SDK）不变。

## 2026-11-14（T-P2-08 跨通道去重与同时启用策略 / 投递状态事件接线）

### 交付内容（分支 feature/T-P2-08-cross-channel-dedup）

- `CrossChannelDeliveryPolicy`（core/event）：跨通道投递与去重策略单点（D-A-054 / H20 / 规格 7.8）——`webhookDeliveryAllowed(type)` 承载同源豁免白名单（仅 agent.webhook_status_changed），EventService fanout 前置检查。
- EventService fanout 收窄（D-A-054）：event_delivery 行只对 webhook 订阅写出（websocket 订阅不再产生永久 pending 死行——WS 通道 T-P2-07 起连接驱动直读 event 表，投递行机制对其不可解释）；event_types 过滤清单只收窄 Webhook 投递面，WS 推送 / 补拉按账号全量（避免「在线期丢事件、补拉又回来」撕裂）；双通道同时启用 = 两通道全量投递，服务端不择一，重复业务副作用由接收方按 event_id 去重兜底（H20）。
- WebhookDeliveryService 状态事件接线（D-A-051 归口 / D-A-055）：delivering → dead 与 dead → requeued 手工补投转换在与状态推进同一事务内发射 agent.webhook_status_changed（载荷 subscription_id / delivery_state / delivered_event_id / detail；actor 与接收账号 = 订阅所属账号，source = AGENT 封闭字典登记值）；confirmed / retrying 不在发射面（最小发射面）；同源豁免使状态事件不 fanout 到任何 Webhook 订阅（与 event_types 过滤清单正交，显式订阅状态事件同样豁免）——自指死信循环由构造不可达，事件仍落 event 表由 WS 通道与断线补拉可达。markDead 死信 UPDATE 加 `AND status = 'delivering'` 守卫（只在真实转换时发射）。
- 契约：asyncapi agentWebhook / agentWebSocket 通道 description 登记跨通道去重与同时启用策略口径（CHG-007 additive 描述登记，零结构变更）；contracts/CHANGELOG.md 登记 CHG-007。
- 断点续接说明：本任务开工时工作树已有上一会话半成品断点（策略类 + fanout 收窄 + 接线主体 + 测试草稿），本会话核实接口与契约登记后在断点上续作完成。
- 测试收尾修复两处：① CrossChannelDeliveryPolicyTest「手工补投」用例原稿断言状态事件总量为 1，而 dead 与 requeued 是两次独立转换各发射一次（断点草稿自身缺陷），改为按 server_seq 断言转换序列 [dead, requeued] 且确认后不新增；② ConversationMessageDomainServiceTest「duplicate sends」用例 t0 固定为 2026-11-14T08:00Z + 会话 TTL 3600s，verifyAccessToken 用真实时钟判过期，09:00Z 后必然过期击穿（定时炸弹，与本任务无关的既有缺陷），t0 改为当前 UTC 整分动态取值（Clock 注入面随 CallerAuthResolver 随 T-P2-09 路由批次再评估，不在本任务改生产语义）。

### 验证证据

- core 146 项 + jvm 45 + persistence 49 + contracts 7 全模块测试绿（0 失败 0 错误）。
- `contract generate` 后 `contract check` 38 文件逐字节复现通过。
- `dev check` 13 阶段全绿（见提交前运行记录）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-054（通道消费机制：投递行只服务 Webhook、WS 连接驱动直读、过滤清单不收窄 WS 面）/ D-A-055（状态事件接线：发射面 dead + requeued、同源豁免、agent.offline/recovered 不在本任务发射面）。
- 遗留：KI-003 收窄（agent.offline / agent.recovered 待生产者任务）；event subscribe / replay CLI 与订阅 HTTP 路由随 T-P2-09（KI-005）；mock-agent HTTPS 端点随 T-P2-10（KI-004）。B-002（Android SDK）不变。

## 2026-11-14（T-P2-09 /api/agent/v1 消息、会话、事件、用量接口）

### 交付内容（分支 feature/T-P2-09-agent-rest）

- 断点续接说明：本任务开工时工作树已有上一会话半成品断点（契约登记 + 路由主体 + 测试草稿，约 1500 行未提交），本会话核实接口与契约登记后在断点上续作完成，并修复测试草稿四处缺陷（见「测试收尾修复」）。
- 契约（CHG-008 additive，纯新增）：`contracts/openapi/openchat.agent.v1.yaml` 登记 13 条 `/api/agent/v1` 路由——会话与消息 8 条（conversations 列表 / 历史 / 已读 / sync / 发送 / 撤回 / 仅自己删除 / 搜索，FG-08 / FG-09 / CT-08 / CT-09）与 App 入口同一套响应模型；Webhook 订阅与投递管理 4 条（GET/POST subscriptions、GET deliveries、POST deliveries/{event_id}/replay，FG-15 / CT-15 / KI-005 接线）；用量审计查询 1 条（GET usage，规格 12.2 第 12 项 / CT-21）。新增 usage.schema.json 与 webhook.schema.json 共 8 个 schema def；errors.yaml 新增 OCH-4010（账号名已占用，T-P1-02 UsernameTaken 的 API 映射补登，AuthModels 异常携带登记码）；routes.allowlist.yaml 登记 13 条路由（auth: agent_credential，cli 列登记命令名映射）。
- server/core：`CallerAuthResolver` 增加 agentOnly 装配开关（D-A-056：Agent 专用入口不回退设备会话库，设备会话令牌打 Agent 入口 OCH-2001，杜绝设备会话越面使用）；`AgentSubscriptionService` 创建侧 webhook 目标校验补齐（url 必填且 https，D-A-050 创建侧守卫，运行期非法目标首投即死信兜底不变）+ `forAccount` 订阅管理查询面；`SubscriptionEventTypeInvalidException`（订阅输入面 OCH-1007，与发射面平台错误 `UnregisteredEventTypeException` 分语境不共用码）；`EventService.deliveriesForAccount`（经订阅表服务端过滤本人投递行、联事件行取 server_seq 升序 keyset 分页）；`WebhookDeliveryService.requeueOwned`（按调用账号手工补投：只对本人 dead 行、重置预算、同一事件 ID 不产生新投递行 H20、返回重置后联查行）；`ApiRequestAuditReader`（api_request 只读查询面，只返回本人行，request_id 升序 keyset 分页，无写入入口）；`AccountDeliveryRow` 投递管理联查行模型。
- server/jvm：AppRoutes 重构为 `conversationMessageV1(apiPath, ...)` 共享实现（App / Agent 面同一函数，差异只在 apiPath 前缀与注入的管线 / 解析器，手册 2.12 一个字节不各写一套；endpoint 审计字段记录真实调用面前缀）；新增 `agentV1`（消息会话面）、`EventRoutes.agentWebhookV1`（订阅 / 投递 / 补投面）、`UsageRoutes.agentUsageV1`（用量面）；Main 装配双 WritePipeline（共享幂等 / 审计 / 限流 / 序号 / 资源保护口径，差异只在认证适配层 agentOnly）与启动日志 agent 段。
- 测试：AgentRoutesTest 6 项（双面 agentOnly 认证读写两路 OCH-2001 不回退 / 发送端到端 + source=agent + 幂等重放 + 会话列表历史同步 / 撤回窗口内 + 仅自己删除 + 搜索会话隔离 + 已读 PATCH / 订阅创建 https + 封闭清单 + 列表只本人行 / 投递查询 keyset 分页只本人行 + 补投只本人 dead 行 + 非死信态拒绝 / usage 只本人审计行 + keyset 续页）；WriteInfrastructureTest 新增审计读取面用例（本人行过滤 / 升序 / keyset 位点 / limit 收窄 / 匿名管理行不可见）；AgentSubscriptionServiceTest / WebhookDeliveryServiceTest 扩展（https 守卫 / 封闭清单 / requeueOwned 口径）。
- 文档：docs/api/routes/ 13 条路由文档按 18 项模板登记（CK-07）；contracts/CHANGELOG.md 登记 CHG-008；CHANGELOG.md 登记 T-P2-09；known-issues KI-005 收窄（HTTP 路由面已接线，CLI 业务命令实现无 P2 任务归属、不注册桩命令，遗留登记）；新增 KI-006（UUID v7 同毫秒非单调纪律登记）。

### 测试收尾修复四处（断点草稿缺陷 / 既有定时炸弹）

1. AgentRoutesTest 断言 `status.value shouldBe "200"`：Ktor HttpStatusCode.value 是 Int，字面量类型错致 6 处断言失败，改 `shouldBe 200`。
2. AgentRoutesTest `has_more` / `next_cursor` 从 data 段取：分页字段在 meta 段（手册 2.4 三段封装），dataOf 取 null NPE，补 metaOf 助手并改两用例。
3. AgentRoutesTest 已读位置用 `agentPost` 打 PATCH 路由致 404，补 agentPatch 助手；补投非死信态断言 OCH-4005（重复关系申请）系草稿笔误，T-P2-06 契约口径为 OCH-1007（DeliveryNotDeadException），对齐修正。
4. 既有测试定时炸弹两处：AppRoutesTest outsider 设备令牌仍以固定 t0（09:00Z）签发、TTL 3600s 被真实时钟 10:00Z 后击穿（T-P2-08 修复同类问题时漏掉的非 Stack 内签发点），改真实时钟签发；WriteInfrastructureTest 审计分页用例以连续两次 `UuidV7.generate()` 断言字典序——同毫秒内 rand_b 随机不保证单调（KI-006），改确定性有序合法 UUID v7 字面量。

### 验证证据

- core 149 + jvm 50 + persistence 49 + contracts 7 全模块测试绿（0 失败 0 错误）。
- `contract validate / generate / check / diff / routes` 全绿（check 46 文件逐字节复现；diff 判定 additive 57 项，基线不变；routes 22 条双向核对）。
- `dev check` 13 阶段全绿（见提交前运行记录）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-056（Agent 面仅 Agent 凭证：agentOnly 解析器不回退 + 双管线装配 + conversationMessageV1 共享实现）/ D-A-057（usage 只读面口径：只本人行、如实登记审计覆盖面、参数凭证明细不回显）。
- 遗留：openchatctl 业务命令（conversation / message / event / usage）实现无 P2 任务归属，不注册桩命令（KI-005 收窄登记）；注册 / 登录 / 资料 / 关系 HTTP 路由在 80 任务清单无归属任务，AC-01 / 02 API 侧仍缺该登记批次（B-003 已裁决：API 侧等价复评（D-A-070，见 blockers.md B-003 行），证据映射随阶段门禁记录登记；HTTP 路由契约登记批次随首个依赖任务）；mock-agent HTTPS 端点随 T-P2-10（KI-004）。B-002（Android SDK）不变。

## 2026-11-14（T-P2-10 mock-agent 文字闭环：Webhook / WebSocket 收事件 → REST 回复）

### 交付内容（分支 feature/T-P2-10-mock-agent-loop）

- 断点续接说明：本任务开工时工作树已有上一会话半成品断点（mock-agent 五个源文件 + E2E 测试 + 装配抽取约 950 行未提交），本会话核实实现后续作完成，并在验收运行中发现并修复回调证书 SAN 形态缺陷（见「验收暴露的缺陷与修复」）。
- tools/mock-agent（独立模拟 Agent，计划书 3.3：只通过开放 HTTP / WS 接口工作，无任何 server 内部代码依赖——依赖面只有 ktor client 与 kotlinx.serialization）：`AgentLoop`（收事件 → event_id 去重 H20 → 只对他人发来的 message.created 经 REST 回复；判定纯函数 decide 与执行副作用分离、单线程执行器顺序化双通道去重门槛、回复幂等键 reply-<event_id>、自回环守卫 actor==自身忽略使闭环有界）；`CallbackServer`（JDK 内置 HttpsServer + TLS 的 Webhook 回调端点，证书由调用方注入 PEM——不自签发证书、不生成临时密钥蒙混，对齐规格 I.5；收到投递读走请求体立即 200，附录 E 接收方快速确认义务）；`WsChannel`（T-P2-07 /ws/agent/v1 实时推送通道，Bearer Agent 凭证握手，信封与 Webhook 同构 H20；断线即退出不内置重连——工具诚实呈现断线事实）；`Options`（启动参数解析，失败用法提示退出码 2 与 openchatctl 同纪律；webhook 通道强制 callback-port / 双 PEM 文件存在性校验）；`Main`（装配顺序：回调先起 → REST 创建 Webhook 订阅（event_types 只订阅 message.created，CK-04 封闭清单内）→ WS 连接 → 打印 READY 同步点；任一应启用通道未就绪非零码退出，禁止带病闭环）。
- server/jvm：`Main.main` 装配抽取为 `buildOpenchatServer(config, db, webhookTransport, webhookPollSeconds)`（main 与 E2E 共用同一装配，D-A-058：验收面 = 生产装配面）；`HttpWebhookTransport` 可选 `sslContext` 参数（验收装配侧注入信任 mock-agent 自签证书的上下文，javax.net.ssl 标准机制，代码不放宽任何 TLS 校验；生产缺省 null = JVM 默认信任库语义与 T-P2-06 一致）；`IdentityCert.selfSign` 可选 `sanIpOctets`（D-A-059 / KI-004：JDK 端点识别对 v3 证书只认 SAN 不回退 CN，回调证书以合格形态通过标准校验；服务器身份证书路径不传参，DER 产出与 T-P1-07 字节完全一致）；`CallerAuthResolver` Authorization 头按 RFC 6750 剥离 `Bearer ` 前缀（RFC 7235 scheme 大小写不敏感；裸令牌保持接受，既有调用面不变，契约 securitySchemes scheme=bearer 标准形态可直连）。
- server/core（D-A-060 事件序号锚点修正）：`ConversationService.ensureDirect` 移除 `writeServerSeq` 入参——会话首条消息写同事务产生 direct_created 与 message.created 且接收账号重合，两者若共享写序号即违反 M023 唯一索引（每接收账号每写至多一个事件），端到端验收暴露的既有缺陷；direct_created 作为辅事实在同一写事务内经 EventService.append 缺省路径向 ServerSequenceAllocator 取新序号（单一全局序号机制，不引入第二套序号），主事实 message.created 保持继承写序号（消息行 server_seq 与事件游标对齐的同步口径不变）；`WritePipeline` 第 8 步失败路径补服务端 stderr 日志（平台异常 request_id + endpoint + 堆栈只进日志不回显——稳定文案承诺「详情见服务端日志」此前无此行承诺落空）。
- 测试：tools/mock-agent `AgentLoopTest` 8 项（他人消息请求回复 / 跨通道同 ID 去重 / 自回环守卫 / 非消息事件不回复 / 坏信封不崩且不消耗合法事件去重资格 / 回复请求体契约形态含转义 / PEM 剥装甲 / URL 改写）；server-jvm `MockAgentLoopE2ETest`（AC-03 端到端：mock-agent 以真实外部进程 java -jar 运行、真实 TCP、真实 Webhook 投递循环 1s 轮询——真人经 App 面设备会话发送 → 双通道（Webhook HTTPS 回调 + WS 推送）独立送达同一事件 → mock-agent 按 event_id 去重只回复一次 → 真人在历史看到 source=agent 回复 → 本人投递行全部 confirmed 附录 E 状态机全链路；判据「不依赖 App 内部代码」由 jar 路径系统属性这一唯一接缝承担，任务排序 dependsOn 不是 project() 依赖不进计划书 3.3 矩阵）；`IdentityCertTest` 扩展 SAN 两形态守卫。
- 文档：known-issues KI-004 解决登记（本地回环豁免预案未启用）；KI-005 补记 T-P2-10 复评（mock-agent 独立进程不经 openchatctl，CLI 业务命令需求面不变）；decisions-auto D-A-058 / 059 / 060。

### 验收暴露的缺陷与修复

1. **回调证书 SAN 缺失（既有缺陷，E2E 首跑暴露）**：IdentityCert.selfSign 产出证书只有 basicConstraints 扩展，JDK HttpClient 对 IP 目标的主机名校验只认 subjectAltName iPAddress（v3 证书不回退 CN）——服务端 Webhook 投递全部 TLS 握手失败零回执，WS 通道正常（恰好证明双通道独立投递 D-A-054）。修复为证书合格形态（D-A-059），明确不采用「禁用主机名校验」的放宽路径。
2. 断点草稿注释行合并一处（server-jvm build.gradle.kts 两行注释挤成一行）顺手修正；IdentityCertTest SAN 断言首版误用 subjectAlternativeNames 元素结构（Collection<List<?>> 的 [type, value] 对）修正后通过。

### 验证证据

- mock-agent 8 + core 149 + jvm 52（50 既有 + E2E 1 + SAN 守卫 1）+ persistence 49 + contracts 7 全模块测试绿（0 失败 0 错误）。
- 契约零改动（46 文件 check 逐字节复现不变——mock-agent 只消费既有已登记接口与 Bearer securitySchemes，无新增路由 / 字段 / 错误码）。
- `dev check` 13 阶段全绿（见提交前运行记录）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-058（装配抽取 = 验收面即生产装配面 + TLS 信任装配侧注入）/ D-A-059（回调证书 SAN 合格形态，不放宽校验）/ D-A-060（事件序号锚点修正：辅事实分配器取新序号，主事实继承写序号 + Bearer 前缀剥离 + 管线失败日志）。
- 遗留：AC-03 判据达成（外部模拟 Agent 独立于 App 收事件并文字回复，E2E 真实进程确认）；KI-003（agent.offline / recovered 待生产者任务）与 KI-005（openchatctl 业务命令）不变；B-002（Android SDK）不变。下一任务 T-P2-11（附录 G，B-002 阻塞——Android SDK 缺失，届时按断点登记跳过并推进 P3）。

## 2026-11-14（T-P2-12 契约测试 CT-08 / CT-09 / CT-15 / CT-16 / CT-21）

### 交付内容（分支 feature/T-P2-12-contract-tests）

- 断点处置：T-P2-11（Android 客户端）按 B-002 维持阻塞——复评工具链（ANDROID_HOME 空、无 SDK 目录）确认不可开工，不跳过门禁记录（见 P2 门禁记录），按 CLAUDE.md 纪律跳过并推进首个不受影响的任务。
- `server/jvm OpenInterfaceContractTest` 6 项：把散在各 T 任务路由测试里的跨面契约纪律收拢为独立验收面（规格 1105 行「开放接口契约测试：新旧版本、未知字段、错误格式、限流和兼容」），任一面漂移即在此失败：
  1. **新旧版本**（手册 2.3）：`X-Openchat-Api-Version` 头与路径主版本不一致（v2）/ 头缺失 → OCH-4003 拒绝，App / Agent 两面同口径，不静默降级；契约演进 additive / breaking 判定由既有 tests/contract DiffTest 守卫（23 项）。
  2. **未知字段**（手册 2.9 / OpenchatJson ignoreUnknownKeys 前向兼容强制）：请求体携带未来版本新字段必须接受（接收方永不为新字段失败）；缺必填字段 → OCH-1001 统一封装（parseJsonBody 登记映射：缺失 / 畸形 / 类型不符 OCH-1001 / 1007）。
  3. **错误格式**（手册 2.4 / 2.5）：五类登记错误（无凭证 OCH-2001 / 查询白名单 OCH-1005 / 伪造游标 OCH-4004 / 版本门 OCH-4003 / 输入结构 OCH-1001）统一断言三段结构字段恒在场（data 恒 JSON null、meta.request_id UUID、meta.api_version、error.code / 稳定文案 / doc_url）+ HTTP 状态与错误码字典单点映射一致（OchErrorCode.httpStatus，不逐路由漂移）。
  4. **双通道同一性**（CT-15 / CT-16 / H20 / 手册 2.11）：同一 message.created 事件经 WS 实时推送帧与 Webhook 投递体（同一写事务 fanout + dispatchDue 捕获传输）到达同一接收账号，event_id / event_type / event_version / server_cursor / actor_account_id 完全一致——接收方按 event_id 去重的契约前提（MockAgentLoopE2ETest 验收行为闭环，本测试锁服务端线格式契约）。
  5. **能力对等差分**（CT-21 / R06 / 手册 2.12）：同一会话 App 面（设备会话）与 Agent 面（Agent 凭证 + Bearer 标准形态头，同时锁定 D-A-060 前缀剥离）成功响应模型一致（仅 source 按真实调用面）、双面历史读逐条一致、同一违规（未登记查询参数）双面同一 OCH-1005；唯一登记的不对称是入口认证类别（D-A-056）。
- 装配为生产形态（D-A-056 双管线：共享幂等 / 审计 / 限流口径，差异只在认证适配层）；凭证真实时钟签发（KI-006 纪律）。

### 验证证据

- OpenInterfaceContractTest 6 项全过；契约零改动（46 文件 check 逐字节复现不变）。
- `dev check` 13 阶段全绿（见提交前运行记录）。

### 决策与遗留

- 决策：无新编号决策（本任务为既有契约纪律的验收面收拢，口径全部沿用已登记决策与手册章节；测试中两处断言初值按实现登记口径修正——缺必填字段 OCH-1001 而非 1007、发送响应 data 字段集以契约模型为准）。
- 遗留：T-P2-11 维持 B-002 阻塞；AC-15 完整版本兼容层随 T-P5-02（本阶段以契约测试集 + OpenchatJson 前向兼容 + DiffTest 覆盖契约面）；B-002 / B-003 不变。下一任务 T-P3-01。

## 2026-11-14（T-P3-01 媒体模块：MediaAsset 两步上传 / 受控读取 / 访问授权撤销）

### 交付内容（分支 feature/T-P3-01-media-module）

- 断点续接说明：本任务开工时工作树已有上一会话半成品断点（契约登记 CHG-009 + M024 迁移 + MediaService / MediaInspector / MediaRoutes 主体 + MediaInspectorTest 草稿约 1400 行未提交），本会话核实实现后续作完成：修复迁移守卫测试（M024 入列）、修复 MediaInspectorTest WebP 夹具缺陷、补 MediaServiceTest 6 项 / MediaRoutesTest 4 项 / SchemaConstraintsTest M024 守卫批次、修复 MediaRoutes 版本门缺陷（见下）、补齐契约 CHANGELOG CHG-009 / decisions D-A-061 / 主 CHANGELOG / 进度表。
- 契约（CHG-009 additive，纯新增）：App 面与 Agent 面各登记 5 条媒体路由（uploads 申请 / uploads/{media_id}/content 受理 / GET 元数据 / GET content 内容 / DELETE 撤销，双入口同一模型 R06）；新增 media.schema.json 六个 schema def（MediaUploadRequest / MediaAssetView / MediaType / MediaFormat / MediaStatus / MediaLimits）；routes.allowlist.yaml 登记 10 条路由。零新增错误码与事件类型（复用 OCH-1001/1005/1006/1007/3001/4001/4003/4004/5002/5004 与 media.upload_completed / media.access_revoked 既有登记）；compat.baseline.json 由生成器随契约变更更新（补齐 CHG-003—008 期间缺登记的 OCH-4007/4010/7005 与对应 schema 快照）。
- server/persistence：M024_media_asset 迁移（UUID v7 GLOB、类型 / 封装封闭清单、image 与 voice 维度互斥表级 CHECK、三态校验值一致性 CHECK（pending 无校验值 / available 固化 / deleted 保留）、storage_key 禁路径穿越与绝对路径、受控存储键唯一、FK → account）；DataRoot.requiredSubdirs 增加 media/originals（10.16.3 媒体原文件区，storage_key 锚定）。
- server/core：`MediaService`（requestUpload 逐项守卫：声明大小 CFG-11 OCH-5002 → voice 时长 CFG-12 OCH-1007 → 配对封闭清单 OCH-1006 → 单账号存储总量 CFG-32 OCH-5004 按未删除行汇总；completeUpload 实测大小与声明不一致 OCH-1007、MediaInspector 魔数复核不采信自报、尺寸 / 时长以服务端解析为权威覆盖声明值、SHA-256 固化、同字节重传幂等 / 异字节 OCH-4001、受理失败异常路径清理已写文件不留孤儿；readContent / metadataFor 所有者实时鉴权（D-A-061 派生模型：授权即所有权，非所有者 / 不存在 / 已删除同形 OCH-3001）；delete 幂等撤销、available 撤销移除文件并发 media.access_revoked 每资源至多一次）+ `MediaInspector`（JPEG SOF 段扫描 / PNG IHDR / WebP VP8X·VP8·VP8L 尺寸解析，WAV fmt+data / MP4 moov·mvhd 时长解析，纯函数无 IO）。
- server/jvm：`MediaRoutes.mediaV1` 双入口共用实现（mediaAppV1 / mediaAgentV1，差异只在认证适配层与管线装配，R06）；写路由走标准写管线（幂等指纹含 media_id 与实测字节数）；受理前 Content-Length 预检 + 流式读取全程封顶（OCH-5002 不读入超限体内存、空体 OCH-1001）；GET content 直出 octet-stream 附 X-Openchat-Media-Sha256 校验值响应头（接收方逐字节自证）；Main 装配 MediaService（mediaDir = OCH_DATA_DIR/media，上限取 CFG-11/12/32）。
- 测试：MediaServiceTest 6 项（申请守卫矩阵 / 实测校验 + 校验值 + 幂等 / 语音服务端解析与超限拒绝 / 失败受理无脏残留且可重试 / 受控读取越权·不存在·已删除同形 / 撤销幂等 + 配额释放）；MediaRoutesTest 4 项（App 面全链路 + 校验值头 + 越权 403 / 输入门矩阵 OCH-2001·4003·1005·1007·5002·1006·1001 / 申请幂等重放 data 段一致同键异参 OCH-4001 / Agent 面 agentOnly + source=agent + Agent 凭证可走 App 面）；MediaInspectorTest 2 项；SchemaConstraintsTest M024 守卫批次（三态一致性 / 配对封闭清单 / 维度互斥 / storage_key 穿越 / 键唯一 / 悬空 FK / 非 UUID v7）。

### 本会话修复的断点缺陷

1. **MediaRoutes 版本门缺陷**：mediaV1 以 `ApiVersions.APP_V1`（完整路径 /api/app/v1）作版本门比对值，与头值 "v1" 恒不等——全部 GET 恒 OCH-4003（路由测试暴露）。修复：路由前缀与 endpoint 审计用完整 apiPath（与 AppRoutes apiPath 口径一致），版本门比对路径主版本 "v1"（手册 2.1），与既有路由同口径。
2. **MediaInspectorTest WebP 夹具缺陷**：VP8X chunk 体写成 8 字节保留 + 6 字节画布（实为 4 字节 flags/保留 + 3+3 字节宽高-1），解析器按规范偏移读到保留零字节返回 1×1——夹具错非解析器错，修正夹具（chunk 体 10 字节，RIFF size 30 恰合）。
3. 迁移守卫测试三处（BootstrapMigrationTest / MigrationRegistryTest / BackupSnapshotTest）按 M024 入列更新版本计数与注入迁移编号（future/broken 用例顺延 M025）。

### 验证证据

- core 157 + jvm 62（含 MediaRoutesTest 4）+ persistence 50 + contracts 7 + mock-agent 8 全模块测试绿（0 失败 0 错误）。
- `contract validate / check / diff / routes` 全绿（check 51 文件逐字节复现；diff 判定 additive 无未登记破坏性变更；routes 32 条双向核对）。
- `dev check` 13 阶段全绿（见提交前运行记录）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-061（媒体受控读取为派生模型：授权 = 所有权实时鉴权，不设独立媒体授权表——P3 无授权他人读取的输入面生产者，独立表属空接口；「访问授权撤销」落地为所有者删除：行保留审计 + 文件移除 + media.access_revoked 每资源至多一次；消息 / 动态对媒体的引用授权随引用方任务 T-P3-05 / P4 以引用行派生判定登记）。
- 遗留：媒体内容当前整体读入内存（CFG-11 上限 20 MB 内可接受；流式直通存储随 T-P5-03 资源保护评估）；缩略图区（media/thumbs）随图片处理任务；AC-04 / AC-17 的 Agent 授权读取与上传对等 E2E 随 T-P3-05；B-002（Android SDK）不变——T-P3-02 / T-P3-03（客户端图片 / 语音链路）维持阻塞，下一不受影响任务为 T-P3-04（转写适配器）。

## 2026-11-14（T-P3-04 语音转写适配器：模拟 / 真实适配器、转写完成 / 失败 / 不支持事件）

### 交付内容（分支 feature/T-P3-04-transcription-adapter）

- 断点续接说明：本任务开工时工作树已有上一会话半成品断点（契约 CHG-010 登记 + M025 迁移 + TranscriptionService / TranscriptionAdapter 主体 + 测试草稿，全部未提交），本会话核实实现后续作完成：适配器模块布局修正（SPI 迁入 adapters/media-asr，D-A-064）、修复 Main.kt 注释行合并缺陷、补齐契约 CHANGELOG CHG-010 / decisions D-A-062—064 / 主 CHANGELOG / 进度表。
- 契约（CHG-010 additive，纯新增）：media.schema.json 新增四个 schema def（MediaTranscriptionStatus 五态 / MediaTranscriptionView / MediaTranscriptionCompletedPayload / MediaTranscriptionFailedPayload）；MediaAssetView additive 增加可选 transcription 段（仅 voice 且 CFG-13 已配置时在场）；events.yaml 为既有 message.transcription_completed / failed 补 payload_ref（事件类型清单零新增）。零新增路由与错误码。
- adapters/media-asr（计划书 3.3 media-asr-adapter 位）：TranscriptionAdapter SPI（纯输入输出判定，不写库不发事件不碰原媒体文件）+ SimulatedTranscriptionAdapter（确定性模拟，规格 666 行开发模式必备）+ TranscriptionRegistry（CFG-13 白名单唯一事实源，未登记标识启动失败列出可用值）；模块只依赖 contracts（D-A-064）。
- server/persistence：M025_media_transcription 迁移（media_id 主键 FK→media_asset 一媒体一任务、附录 E 五态封闭清单、状态与字段一致性表级 CHECK、UUID v7 GLOB、idx (state, updated_at) 轮次领取扫描；转写状态独立成行不写 media_asset——转写失败不破坏原媒体，D-A-062）。
- server/core：TranscriptionService（voice 媒体 available 同事务入队、CFG-13 未配置空操作合法降级；三段式推进 D-A-049 同构——持锁领取标 processing / 原语音已删除行直接终止 / 锁外适配器调用故障隔离异常收敛失败终态 / 独立事务终态 + 同事务事件；状态查询所有者实时鉴权非所有者同形 OCH-3001）；事件语义 D-A-063（成功发射 message.transcription_completed 含文本；非成功终态统一发射 message.transcription_failed，payload.status 区分 failed / unsupported；事件推终态 + 元数据 transcription 段轮询查全量，规格 981 行 / 13.3）。
- server/jvm：Main 装配（CFG-13 解析、后台调度循环复用 webhookPollSeconds 不新增配置变量、逐轮异常隔离）；MediaRoutes 受理响应与元数据读取带 transcription 段；OchRuntimeConfig 启动校验（未登记 CFG-13 标识启动失败列出可用值）。
- 测试：TranscriptionServiceTest 8 项（voice 入队 image 与未配置不入队 / 成功终态固化文本发 transcription_completed 且媒体完好 / 适配器失败原语音逐字节可读发 transcription_failed——FR-AUD-005 判据 / unsupported 终态 payload.status 区分 / 入队幂等与崩溃遗留 processing 重取 / forMedia 所有者实时鉴权无行返回 null / 已删除语音 stranded 任务不经适配器直接终止 / Registry 未登记拒绝与模拟适配器确定性）+ MediaRoutesTest 转写元数据用例（受理响应 pending 段 / 轮询 pending→succeeded / Agent 面同口径 / 非所有者同形拒绝 / image 不带段）+ OchRuntimeConfigTest CFG-13 三形态 + SchemaConstraintsTest M025 守卫批次（列集 / 状态字段一致性 / 封闭清单 / FK / 主键幂等 / 非 UUID v7）。

### 本会话修复的断点缺陷

1. **适配器模块布局**：SPI 与模拟适配器原写进 server/core——计划书 3.3 将 adapters/media-asr 登记为转写插件位且「开发模式提供本地模拟转写适配器」，留空骨架违反交付与硬约束 5；迁入 adapters/media-asr（只依赖 contracts，类型自包含），check-deps 矩阵按 T-P1-04 先例补合法路径 core → 外部适配器（D-A-064）。
2. **Main.kt 注释行合并**：转写调度循环插入时把 WebSocket 通道两行注释挤成一行，恢复原注释行。

### 验证证据

- core（157+8）+ persistence 50 + jvm 63 + contracts 7 + mock-agent 8 全模块测试绿（0 失败 0 错误）；Python 单元 61 项全过（含 modules.py 矩阵扩展后 check-deps 守卫）。
- `contract validate / check / diff / routes` 全绿（check 55 文件逐字节复现；diff 判定 additive 6 项无破坏性变更；routes 32 条双向核对不变）。
- `check-deps` 17 模块方向矩阵与 Kotlin import 层全绿（含 media-asr 新布局）。
- `dev check` 13 阶段全绿（CK-13 扫描 322 tracked 文件零命中）。

### 决策与遗留

- 决策见 `docs/decisions-auto.md` D-A-062（转写状态独立成行 M025 不写 media_asset——转写失败不破坏原媒体）/ D-A-063（非成功终态统一 transcription_failed、payload.status 区分——事件清单不扩）/ D-A-064（SPI 入 adapters/media-asr、check-deps 矩阵补合法路径）。
- 遗留：转写文本纳入搜索（FR-MSG-015）随消息-媒体引用任务 T-P3-05 落地；真实转写服务适配器随其接入在 TranscriptionRegistry 登记；AC-05（录音 / 播放 / 转写状态 E2E）依赖 Android 客户端维持 B-002 阻塞；B-002 / B-003 不变。下一任务 T-P3-05（FR-MED-006 媒体引用）。

## 2026-11-14（T-P3-05 媒体消息与引用派生授权：FR-MED-006 / AC-04 API 侧 E2E）

### 交付内容（分支 feature/T-P3-05-agent-media-messages）

- 断点续接说明：本任务开工时工作树已有上一会话半成品断点（契约 CHG-011 登记 + M026 迁移 + sendMedia / 引用派生授权主体 + 路由与测试草稿，全部未提交），本会话核实实现后补齐收尾：contracts/CHANGELOG 声称的 MockAgentLoopE2ETest 媒体场景当时尚未实现——本会话真实实现（mock-agent 媒体闭环 + E2E 媒体场景），并补齐决策 D-A-065—070 / 根 CHANGELOG / worklog / 进度表。
- 契约（CHG-011 additive）：MessageView 可选 media 段（MessageMediaRefView）+ SendMessageRequest 三选一（content | media_id | forward）+ MessageCreatedPayload（message.created 补 payload_ref，事件清单零新增）+ OCH-4008（媒体仍被引用，409）+ 六条既有路由 notes 更新（清单零新增）；生成物 57 文件逐字节复现，diff additive 11 项无破坏性变更。
- 持久化：M026 迁移——message 表类型扩展 image / voice（官方 lang_altertable 表重建 + legacy_alter_table 限定 RENAME 不改写子表引用）+ message_media_ref 引用行（复合主键 (message_id, position)、idx(media_id) 授权派生主扫描键）；SqliteDatabase.applyOne 统一升级：迁移事务外 foreign_keys=OFF + 提交前 PRAGMA foreign_key_check 全库悬空引用复核 + 提交后恢复（D-A-069，对所有迁移生效）。
- 领域：MessageService.sendMedia（三重媒体守卫——存在性 / 自有或转发引用派生可读 / available；类型由媒体派生、正文恒空串、引用行 + 事件同事务）+ appendCreatedEvent 载荷化（MessageCreatedPayload）；MediaService 元数据 / 内容 / 转写状态查询统一「所有者 OR 会话参与者经引用行」实时判定（D-A-067）+ delete 被引用 OCH-4008 守卫 + refForMessage / readableByReference 共享静态；MessageLifecycleService.search 覆盖已转写语音（FR-AUD-004）；TranscriptionService 终态事件接收面按引用行派生（所有者 + 会话参与者，D-A-063 预留落地）；MessageLifecycleService 引用快照按类型占位（[图片] / [语音]）。
- 路由：AppRoutes conversationMessageV1 双入口共用 POST /messages 三选一输入守卫（互斥 OCH-1007、UUID v7 校验、幂等指纹含 media_id）+ 媒体转发服务端复制引用行 + MessageView 映射 media 段。
- mock-agent：AgentLoop 媒体闭环——message.created 载荷 media 段解析（mediaRefOf 纯函数）+ 引用派生授权受控读取（GET /api/agent/v1/media/{media_id}/content）+ SHA-256 逐字节核对（MOCKAGENT MEDIA ... sha256_ok=true）+ RestClient 读请求统一 API 版本头（GET 同过版本门）。
- 测试：MessageMediaDomainTest 7（引用行写入与载荷 / 发送守卫 / 转发复制引用 / 派生授权三元 / OCH-4008 与撤回不解除 / 占位快照 / 转写搜索）+ AppRoutesTest 3（HTTP 媒体消息与派生读取 / 输入守卫 / 转发）+ AgentRoutesTest 2（Agent 面发送 + 双面派生授权与 OCH-4008，CT-21）+ MediaRoutesTest 追加 + SchemaConstraintsTest M026 守卫批次 + AgentLoopTest 媒体载荷解析 + MockAgentLoopE2ETest 媒体场景（AC-04 API 侧：真实外部进程两步上传 → 媒体消息事件 → 受控读取 → 校验值核对，双通道去重只读取一次）。

### 本会话修复的缺陷

1. **E2E 媒体场景首次运行失败（MEDIA_FETCH_FAILED 409）**：mock-agent RestClient 读请求未携带 X-Openchat-Api-Version 头，GET 同样过版本门 OCH-4003（409）——requestBuilder 统一携带版本头（读 / 写同口径），并核对了信封载荷字段为 `payload`（初稿误写 `data`）。
2. **gradle UP-TO-DATE 掩盖**：mock-agent jar 重建后 :server:jvm:test 被 gradle 判 UP-TO-DATE（jar 路径是 systemProperty 字符串非任务输入）——以 --rerun 强制重跑确认 E2E 真实执行。

### 验证证据

- 全模块 Kotlin 测试绿（core / persistence / jvm / contracts / media-asr / mock-agent，含 MockAgentLoopE2ETest 2 场景 0 失败）；Python 单元 61 项全过。
- `contract check` 57 文件逐字节复现；`contract diff` additive 11 项无破坏性变更；`dev check` 13 阶段全绿（exit 0）。

### 决策与遗留

- 决策见 docs/decisions-auto.md D-A-065（媒体消息不承载附言、三选一）/ D-A-066（首版单媒体引用 position=0）/ D-A-067（引用派生授权 + OCH-4008 + 转写接收面）/ D-A-068（转发双重校验）/ D-A-069（迁移运行器表重建支持）/ D-A-070（B-003 用户裁决登记：API 侧等价复评）。
- 遗留：B-003 已按用户裁决更新为「已裁决：API 侧复评」（docs/blockers.md），注册 / 登录 / 资料路由契约登记批次随首个依赖它的任务落；B-002（Android SDK）不变，T-P3-02 / T-P3-03 维持阻塞，下一不受影响任务为 T-P3-06（媒体异常）。

## 2026-11-14（T-P3-06 媒体异常测试集：大图 / 损坏 / 伪造 / 中断 / 越权 + P3 阶段门禁）

### 交付内容（分支 feature/T-P3-06-media-exception-tests）

- `server/jvm` `MediaExceptionTest` 3 项 HTTP 全链路异常矩阵（契约零改动——五类异常的错误码与路由全部既有登记）：
  1. 大图 / 损坏 / 伪造组合场景：声明超限 OCH-5002（413）受理前预检不落行；实测超限流式封顶 OCH-5002 不留文件、pending 行保留按声明字节重传成功；损坏 PNG（签名合法 IHDR 残缺）OCH-1006（415）清理不留孤儿、正确路径重开资源重传；伪造类型 OCH-1006；末尾残留双计数清点（available 3 ↔ originals 文件 3、OCH-1006 pending 行保留 2 属可重试任务状态）。
  2. 上传中断场景：实测少于声明 OCH-1007（422）、pending 可轮询（所有者元数据 pending 视图）、补齐重传成功、完成后异字节 OCH-4001（409）、受理路由指向不存在媒体 OCH-3001。
  3. 越权访问场景：非所有者元数据 / 内容 / 删除三动词全 OCH-3001（403），与不存在资源同形（错误模板 UUID 归一化后逐字节一致，不暴露存在性），未授权删除零状态变更（行仍 available、文件仍在）。
- 决策 D-A-071：「无残留脏数据」清点口径（文件 ↔ available 一一对应 + pending 计数防静默漂移）与同形判据模板化比较。

### 验证证据

- `:server:jvm:test` 73 项全过（MediaExceptionTest 3 项新增）；全模块回归绿。
- `dev check` 13 阶段全绿（见下）。

### P3 阶段门禁记录（计划书第 8 节，随本任务登记于 docs/01-progress.md）

- 必须通过测试四项证据：媒体异常（T-P3-06 MediaExceptionTest）/ 权限降级（T-P3-06 越权同形 + T-P1-11 矩阵）/ 转写失败（T-P3-04 TranscriptionServiceTest 8 项，FR-AUD-005 失败不破坏原媒体）/ Agent 媒体对等（T-P3-05 AgentRoutesTest CT-21 差分）。
- 退出 AC：AC-17 通过（契约差分）；AC-04 API 侧通过（MockAgentLoopE2ETest 媒体场景，D-A-070 API 侧等价复评口径，Android 侧随 B-002）；AC-05 服务端面通过（转写状态机 + 故障收敛 + 元数据轮询），客户端录音 / 播放随 B-002；AC-14 纯 Android 判据维持 B-002 缺席（先例同 T-P1-09 / T-P2-11，解除后补做，T-P8-03 全量回归兜底）。

### 遗留

- B-002（Android SDK）不变：T-P3-02 / T-P3-03（客户端图片 / 语音链路、AC-14）维持阻塞；下一任务 T-P4-01（P4 起步）。

## 2026-11-15（T-P4-02 空间动态 HTTP 接口：九条路由 + 契约登记 CHG-012）

### 交付内容（分支 feature/T-P4-02-moment-routes）

- 契约登记 CHG-012（additive）：`contracts/schemas/moment.schema.json` 八 def（MomentAudienceScope 三态封闭清单 / MomentAudienceSpec specified 必带目标 / MomentContent 上限 CFG-36 服务端复核不写死契约 / MomentPublishRequest content|media_ids 至少其一 / MomentMediaRefView 附录 F / MomentView audience_version 可追溯受众目标不下发 / MomentListPage / MomentDraftSaveRequest·View）+ `openapi.app.v1.yaml` 九条路径 + `routes.allowlist.yaml` 九条 additive（写路由幂等键必填；事件类型与错误码清单零新增——全部既有登记）。
- `server/jvm` `MomentRoutes`：POST /moments（三形态，缺省受众全部联系人 FR-MOM-012 由装配层落实）、GET /moments/{id}（canView 逐次实时鉴权，不可见 / 不存在 / 已删除同形 404 OCH-3002）、PATCH /moments/{id}/audience（新版本快照重新鉴权 H18，与最新快照一致幂等返回不产生空版本）、GET+DELETE /moments/{id}、GET /accounts/{id}/moments、GET+POST+DELETE /moment_drafts（单行 upsert，无草稿 data 为 JSON null 手册 2.4）；全部走标准写管线 / 读胶水与版本门、查询参数白名单、UUID v7 路径参数守卫。
- `MomentService.listFeed` 域方法（动态流，与个人空间同口径先物化再逐条实时鉴权）；CFG-43（OCH_PAGINATION_MOMENT_DEFAULT_LIMIT，规格 I.4 既有登记）接线 OchRuntimeConfig，未配置回落 CFG-39 并记启动日志。
- 分页正确性修复（D-A-074）：keyset 谓词升级为与 ORDER BY 对齐的复合谓词 `created_at < ? OR (created_at = ? AND moment_id < ?)`，游标载荷 `{k,t}` 扩 `{k,t,i}`，域层守卫两键成对——同毫秒发布续页不漏项（个人空间 / 动态流同口径）。
- 测试：`MomentRoutesTest` 9 项（发布三形态 + 缺省受众 + 幂等重放 / 同键异参 OCH-4001 / 空动态与超限 OCH-1007 / 幂等键缺失 OCH-1002 / 版本门 / 未认证 / 非法 UUID 路径参数 / 未登记查询参数 / limit 超 CFG-40 / 纯图 media 段升序 + 他人图片与不存在同形 OCH-3001 + 超 CFG-37 / 详情非受众·不存在·已删除同形 404 / 受众修改重鉴权 + 版本递增 + 幂等无空版本 + 非作者 OCH-3001 / 动态流两页拼接不漏不重 + 非联系人条目不返回 + 伪造游标 OCH-4004 / 个人空间按观察者 3·2·1 分化 / 删除仅作者幂等行保留审计 / 草稿 upsert·隔离·null data·清除）；`MomentDomainTest` keyset 决胜补项（同毫秒续页不漏 + 两键成对守卫）。

### 验证证据

- core + persistence + jvm + contracts 全模块测试绿；契约 65 文件逐字节复现（CK-02）。
- `dev check` 13 阶段全绿（CK-07 41 条路由文档齐；CK-10 41 路由全登记 / CLI 映射 / CT 标注）。
- 决策 D-A-074 见 `docs/decisions-auto.md`。

### 遗留

- 互动（点赞 / 评论）HTTP 面随 T-P4-04；Agent 动态面随 T-P4-05；CT-13 / CT-14 独立契约测试集随 T-P4-07；B-002（Android SDK）不变。

## 2026-11-15（T-P4-03 服务端受众鉴权中间件：动态 / 媒体 / 互动 / 详情逐次校验）

### 交付内容（分支 feature/T-P4-03-audience-auth-middleware）

- `MomentService.requireViewable` 统一守卫入口（T-P4-03 中间件单点）：详情 / 互动单资源读取逐次判定，不可见 / 不存在 / 已删除同形抛 MomentNotVisibleException（OCH-3002 404）；详情路由内联判定与互动域 requireVisible 三处映射点全部收敛到该入口；列表读保持逐条过滤口径不变（FR-MOM-015）。
- `MomentService.canViewMedia` 动态图片受众派生授权（媒体面 / H18 可见性继承）：媒体被任一 active 动态引用且请求者对该动态可见即放行——判定复用 canView（最新快照 + 关系实时，无缓存），受众修改 / 关系解除 / 动态删除后立即失效（FR-MOM-014A 结构性保证）；同一媒体被多条动态引用时任一可见即放行。
- `MediaService` 读守卫扩展：所有者 → M026 消息引用派生 → 动态受众派生（attachMomentVisibility 装配期回接，构造循环经回接解除 D-A-075）；媒体被动态引用而钩子未接线抛 IllegalStateException 显式失败（装配错误不静默降级）；元数据与内容两入口同口径生效（metadataFor / readContent 经 requireReadableAsset 单点）。
- Main 装配回接：moments 构建后 `media.attachMomentVisibility { moments.canViewMedia }`（与生产面同一装配，D-A-058 验收面=生产面先例）。
- 测试：`MomentAccessGuardTest` 4 项（requireViewable 四态同形 / canViewMedia 全生命周期即时撤销矩阵：指定→收窄→恢复→all_contacts→关系解除→动态删除 / 多引用任一可见即放行 / MediaService 接线前未接线装配错误显式失败 + 回接后受众放行·非受众同形拒绝·所有者直读）；`MomentRoutesTest` 补 HTTP 全链路 1 项（受众经媒体路由读取动态图片内容 200 + 字节逐一致 + SHA-256 校验值头 + 元数据同口径；非受众直接资源 ID 同形 OCH-3001 403 不暴露存在性 AC-06；受众收窄立即失效）。契约零改动（派生授权是既有路由的授权面扩展，无新路由 / 字段 / 错误码）。

### 验证证据

- core + persistence + jvm + contracts 全模块测试绿；契约 65 文件逐字节复现。
- `dev check` 13 阶段全绿；决策 D-A-075 见 `docs/decisions-auto.md`。

### 遗留

- 点赞 / 评论 HTTP 路由随 T-P4-04（互动域守卫已收敛到 requireViewable）；Agent 动态面随 T-P4-05；CT-13 / CT-14 独立契约测试集随 T-P4-07；B-002（Android SDK）不变。

## 2026-11-15（T-P4-07 动态模块独立契约测试集：CT-13 / CT-14 双面契约与 CT-21 差分）

### 交付内容（分支 feature/T-P4-07-moment-contract-tests）

- `MomentInterfaceContractTest` 6 项独立契约测试集（server/jvm，双入口装配 = 生产装配形态 D-A-056 先例：momentAppV1 / momentInteractionAppV1 / momentAgentV1 / momentInteractionAgentV1 同装，全管线 / 审计 / 幂等 / 限流真实协作）：
  - 发布幂等（CT-13 / R10 / FG-13 逐字判据）：Agent 重试同一幂等 ID 返回同一 moment_id；moment.created 接收面 = 发布时点可见账号全集（all_contacts → 甲乙，丙无关系不在内）且每接收账号恰一行信封（附录 D），重放不再重复发射；
  - 发布三形态（FR-MOM-001 / 009 / 012）：纯文 / 纯图 / 图文经 Agent 面发布，media 段按 position 升序，三形态缺省受众全部联系人事件接收面恰甲乙；同一账号 App 面设备会话与 Agent 面凭证读详情 data 逐字段一致（CT-21 读差分）；
  - 关系解除 / 屏蔽后历史动态立即失效（计划书 7.5 T-P4-07 完成判据 / FR-MOM-014A）：解除关系后详情两面同形 OCH-3002、动态流立即排除、互动两面同形 OCH-3002（CT-21）；重建关系后任一方向屏蔽立即失效；解除屏蔽关系仍在实时恢复可见；
  - 互动事件接收面恰可见全集（CT-14 / FR-MOM-011 / 015）：点赞 / 取消点赞 / 评论 / 删评论经两面混合调用，moment.liked / unliked / commented / comment_deleted 接收面 = 互动时点可见账号全集每账号恰一行，丙全程不出现在任何接收面；点赞与取消点赞两个独立端点语义两清（取消成功 data null、再取消 OCH-4001）；写幂等同键重放同一回执 / 同一 comment_id；
  - CFG-34 两态不漂移（规格 930 / 2129）：开关关闭时 source 字段可空但审计行、幂等同键重放、错误码语义（空动态 OCH-1007）一条不少；开启时 source=app / agent 原判据不变；
  - CT-21 差分与统一三段封装：同一违规（非受众点赞）经 App 面与 Agent 面错误码 / HTTP 状态 / 错误体一致；违规响应 data null / meta（request_id、api_version）/ error（code、message、doc_url）恒在场；非受众与不存在动态同形 404 OCH-3002 不暴露存在性（AC-06）。
- 契约零改动（本任务为既有登记路由族的跨面契约验收面，无新路由 / 字段 / 错误码 / 事件）。

### 验证证据

- MomentInterfaceContractTest 6 项全过；core + persistence + jvm + contracts 全模块测试绿；契约 69 文件逐字节复现（CK-02）。
- `dev check` 13 阶段全绿（CK-10 58 路由全登记 / CLI 映射 / CT 标注；CK-13 扫描 385 文件零命中；CK-14 分支合规）。

### 遗留

- T-P4-06（Android 动态页）维持 B-002 阻塞，解除后补做；下一任务 T-P5-01。

## 2026-11-15（T-P5-01 source 标注与凭证 ID 全量覆盖检查 + 一键停用凭证端到端 H06 / H07）

### 交付内容（分支 feature/T-P5-01-source-coverage-disable）

- 覆盖检查报告 `docs/coverage/source-coverage.md`（判定口径 / 逐表覆盖结果 / 事件表豁免理由 / H07 断链面证据 / 复现方式 / 已知边界，所有写表条目均有来源依据）。
- `SourceCoverageCheckTest` 4 项（persistence-sqlite，机读覆盖检查）：
  - 表集合封闭守卫：实际表集合恰等于「写表 ∪ 仅 source 写表 ∪ 豁免表」三分类并集且两两不交——新写表未登记即失败，不静默漏检；
  - 14 张写表（账号资料 / 在线 / 凭证 / 消息四表 / 媒体 / 动态三表 / 备份 / 主题 / 审计）`source` + `credential_id` 双列在场；信封副本表 `event` source 在场且凭证列**不在场**（D-A-078：冻结契约 EventEnvelope 13 字段闭集 additionalProperties=false 不含 credential_id，加列即死列且破坏 H20 双通道序列化同一性）；
  - `source` CHECK 白名单守卫失效用例：app / agent / web / admin 四值可写，unknown / APP / 空串 / internal 全被拒——列在场但无约束即为空壳覆盖；
  - 全部写表 `source` NOT NULL（规格 175 / 176：CFG-34 开关只门控对外展示，库层恒有来源）。
- `OneClickDisableE2ETest` 1 项（server/jvm，真实 HTTP 路由 + WS + Webhook 全装配）：一键停用 `disableAllForAccount` 后——连接中 WS 经失效总线立即 4403 断链（H07）；凭证全停用后 `dispatchDue` 返回 0 不选取任何投递（停 Webhook）；同账号另一份已停用凭证经真实 `/api/agent/v1/messages` 路由 401 / OCH-2004（拒新写）；写与停用并发竞争恰一种结局（写入先提交 200 已完成结果不回滚且 message 行 source=agent + credential_id 落库；停用先提交 OCH-2004，无第三态，D-A-079）；设备会话真人写路径照常 200（作用域隔离 T-P2-04 先例）；全部审计行 source 与 credential_id 非空且无 OCH-2004 审计行（认证阶段拒绝无已认证身份，D-A-026 口径）。
- 契约零改动（覆盖检查为库层结构验收面，无新路由 / 字段 / 错误码 / 事件）。

### 验证证据

- persistence 4 项 + jvm 1 项全过；core + persistence + jvm + contracts 全模块测试绿（dev test unit 全模块）。
- `dev check` 13 阶段全绿；决策 D-A-078 / D-A-079 见 `docs/decisions-auto.md`；报告见 `docs/coverage/source-coverage.md`。

### 遗留

- 多实例限流 / 写锁外置随 T-P5-03；客户端来源展示随客户端任务（B-002）；下一任务 T-P5-02。

## 2026-11-15（T-P5-02 版本兼容层：AC-15 接收侧旧读取面验收）

### 交付内容（分支 feature/T-P5-02-version-compat-layer）

- `VersionCompatibilityTest` 5 项（server/jvm，App 面 + Agent 面 + 媒体双入口生产装配形态）——补齐 T-P2-12 缺席的 AC-15 另一半（接收侧）：
  - 冻结旧读取面（D-A-080）：仅契约 required 字段集的 OldMessageView / OldSendMessageResult / OldEventEnvelope 解码当前完整响应（媒体消息 media 段 + source + credential_id、引用 quoted_message_id + quote_summary、转发 forward_from_message_id 全在场的历史页）无损，已知字段逐项核对；当前生成模型解码同批行确认新旧读取面视差 = 扩展空间本身；
  - 事件侧旧 Agent 读取面：message.created Webhook 信封（payload 含 media 引用段）经 13 必填旧信封模型无损解码；未来 additive 字段注入 payload（附录 D 开式载荷）后两代读取面解码一致；信封本体保持 13 字段闭集（D-A-078）；
  - 规格 10.4 未知类型安全降级：假想未来类型值（poll / poll.created）注入真实响应行与事件信封后经两代读取面解码成功且已知字段无损；接收侧行为面 = mock-agent Decision.Ignore（未知事件类型忽略不失败）；封闭枚举（status / source / sync kind）全部服务端派生、客户端不可注入；
  - 旧式最小请求（仅历史必填字段，无任何新增可选请求字段）两面受理：App 面 content-only 发送 + Agent 面同形态 + 已读位置仅 last_read_seq + 同步流无参数；
  - 退役 / 未知主版本（手册 2.14「拒绝新操作并返回可理解错误，不得静默丢失」）：v0 / v9 两面 OCH-4003 统一三段封装拒绝，文案含实际头值；头缺失文案指明 `<缺失>`。
- 兼容演进纪律不重复实现：CK-12 `contract diff` + compat.baseline.json + tests/contract DiffTest（dev check「契约 diff（兼容基线）」阶段既有）。
- 契约零改动（无新路由 / 字段 / 错误码 / 事件；版本兼容层 = OpenchatJson ignoreUnknownKeys 强制 + String 型开放扩展字段 + 版本门 OCH-4003 + CK-12 基线守卫的组合验收面）。

### 验证证据

- VersionCompatibilityTest 5 项全过；全模块测试绿（core + persistence + jvm + contracts + mock-agent）。
- `dev check` 13 阶段全绿（CK-12 兼容基线 diff 阶段在列）；决策 D-A-080 见 `docs/decisions-auto.md`。

### 遗留

- 完整版本兼容文档（12.4 全部契约信息 / 迁移指南）随 T-P5-05 文档任务；下一任务 T-P5-03。

## 2026-11-15（T-P5-03 资源保护限流完整实现：五类触发源接线 / H11 / 手册 2.10）

### 交付内容（分支 feature/T-P5-03-resource-protection）

- 恢复上下文：接手工作区半成品（12 处修改 + 新文件），核对契约登记面（error.resource_protection_triggered 事件 events.yaml:103 已登记、RateLimitInfo 与 Meta.rate_limit 生成物在场）后确认契约零改动路径成立，补齐验收面。
- `server/core/infra`：
  - `ResourceProtectionBus.ProtectionTriggered` 扩展 `source` 与可空 `endpoint` / `limit` / `retryAfterSeconds`（五类触发源统一事实形态，不可重试类 OCH-5002/5004 无退避，D-A-082）。
  - 新文件 `ResourceProtectionEventWriter`：订阅总线把触发事实写为 `error.resource_protection_triggered` 不可变事件行（接收账号 = 被限流账号，独立事务落库——触发点可能在业务事务回滚后），事件载荷携带 kind / endpoint / rate_limit（与 meta.rate_limit 同源）。
  - `WritePipeline`：第 4 步速率拒绝发布触发事实并构造 RateLimitInfo（limit / remaining / reset_after / retry_after）；第 8 步领域容量类异常（OCH-5001—5005 五码封闭清单）发布触发事实（kind 按 CAPACITY_KIND_BY_CODE 封闭映射）并把 carrier 的 rateLimit / retryAfterSeconds 传入 failWithAudit → PipelineRejection → meta.rate_limit 回填（手册 2.10）。
- `server/core/media`：`MediaTooLargeException` / `MediaStorageLimitException` 携带登记限额 limitBytes（CFG-11 / CFG-32）并实现 `WritePipeline.ErrorCodeCarrier`（RateLimitInfo(limit, remaining=0)）；MediaService 三处触发点传入限额。
- `server/jvm`：WS 面 `agentWebSocketRoutes` 增 protectionBus 参数，连接数（OCH-5003）与补拉（OCH-5005）触发发布事实（认证后身份归属，endpoint=/ws/agent/v1）；`respondError` / `respondMappedError` / `executeStandardWrite` 统一回填 meta.rate_limit（读面媒体 413 与写面管线拒绝同口径）；Main 装配单条共享保护总线 + 事件写入器订阅（生产装配，五类触发源全部接线不静默丢弃）。
- `ResourceProtectionTest` 6 项（全链路 HTTP + WS 真实路由）：速率触发 429 + retryable + retry_after_seconds=CFG-35 + meta.rate_limit 全量回填 + 事件行恰一行；H11 阈值一致性（真人与 AI 账号同一限额逐账号独立窗口、AI 触发同样落事件，无分档）；媒体大小 / 存储上限触发 meta.rate_limit 回填登记限额 + retryable=false 按冻结契约 + 事件行（kind=media_size / storage）；WS 连接数超限 4429 关闭前先落事件（注册表预填消除注销时序假设，拆分独立用例各自确定性）；WS 补拉超限错误帧前先落事件。
- 既有测试签名适配（agentWebSocketRoutes 增 protectionBus 参数：AgentWebSocketRoutesTest / OneClickDisableE2ETest / OpenInterfaceContractTest 传独立总线实例）。

### 决策

- D-A-081：多实例锁与限流状态外置评估——维持进程内 / 库级实现（T-P1-08 / T-P2-04 遗留评估项清偿）。冻结部署形态为单实例（规格 10.16 唯一数据根、SQLite 单写者、首版无联邦），配置字典无外置状态存储登记变量，白名单硬门禁禁止引入未登记配置；不添加预留空接口。
- D-A-082：资源保护事件落库口径——五类触发在身份归属点全部落事件行；传输层受理门（认证前，无已认证身份）不落事件行（D-A-026 同口径，meta.rate_limit 回填不依赖事件行）；retryable 与退避按冻结契约封闭清单（OCH-5002/5004 = 413/false 无退避，手册 2.10「retryable=true」按其适用类满足），契约零改动。

### 验证

- ResourceProtectionTest 6 项全过；dev check 13 阶段（结果见提交信息）；契约零改动（无新路由 / 字段 / 错误码 / 事件，meta.rate_limit 与事件均为既有登记）。

## 2026-11-15（T-P5-04 故障隔离：单 Agent 故障不扩散 / 超时 / 可重试 / 不可重试与退避建议）

### 交付内容（分支 feature/T-P5-04-fault-isolation）

- 缺口分析：T-P2-06 已交付指数退避 / 死信 / 手工补投 / 崩溃回收 / 凭证停投，T-P2-07 已交付 WS 逐连接协程隔离与超限拒绝；T-P5-04 判据「一个 Agent 挂死不阻塞其他账号事件」缺独立验收面——多账号并存的故障隔离从未被端到端断言。
- `FaultIsolationTest` 3 项（server/jvm，真实 HTTPS 端点 + 真实 CFG-14 超时 + 真实 WS 路由）：
  - **挂死 Agent 不阻塞其他账号**：CallbackEndpoint 自建 HTTPS 服务器（IdentityCert.selfSign + SAN iPAddress 127.0.0.1，D-A-059 口径；javax.net.ssl 标准信任机制不放宽校验），`/hung` 处理器永不响应 + `/healthy` 即回 200；`HttpWebhookTransport(timeoutMs=400)` 真实超时收敛——同一轮 dispatchDue 返回 2、挂死账号 retrying（error 落库）、健康账号 confirmed、端点被真实连接 2 次、整轮耗时被 CFG-14 界定（< 10s 判据）；
  - **可重试错误退避收敛**：持续 5xx 端点按 CFG-35 基数 1s 指数退避逐轮推进——前 7 轮 retrying、第 8 轮 dead（预算耗尽，不可恢复收敛），端点恰被尝试 8 次（退避窗内不空烧）；
  - **WS 单连接生命周期事件不扩散**：双连接并存，B 凭证吊销经失效总线 4403 断链（H07），断链处理隔离在 B 自身协程与登记行内——A 账号事件照常实时推送 + 补拉通道照常工作。
- 测试口径说明：测试引擎（ktor testApplication 内存传输）中客户端 abrupt 取消会遗留永久悬挂的服务端会话（无 TCP 层关闭语义可模拟），故 WS 面以 H07 吊销断链面证明服务端单连接生命周期事件不扩散；「客户端挂死后服务端推送失败静默退出」为逐连接协程 + try/catch 的结构性保证（AgentWebSocketRoutes liveJob catch → return@launch），与 Webhook 面的传输超时收敛（本测试实证）共同覆盖「挂死不阻塞」判据。

### 验证

- FaultIsolationTest 3 项全过；dev check 13 阶段（结果见提交信息）；契约零改动（无新路由 / 字段 / 错误码 / 事件）。

## 2026-11-15（T-P5-05 契约信息补齐：OpenAPI 3.1 指引 / 事件文档 / 错误码表 / 自助注册接入指南 / 版本迁移指南）

### 交付内容（分支 feature/T-P5-05-contract-info-docs）

- 缺口分析：规格 12.4 的 17 项契约信息在 58 份逐路由文档（手册 4.2 的 18 项模板）已逐份写全（本任务机械化核验）；缺的是五项 named 交付物——文档站总索引（OpenAPI 3.1 指引）、事件文档、错误码表、自助注册接入指南、版本迁移指南（T-P5-02 遗留注记「完整版本兼容文档随 T-P5-05」一并清偿）。
- `docs/api/index.md`：文档地图 / 统一约定速览（手册第 2 节一页速查）/ 机器可读契约（OpenAPI 3.1.0 五文件）指引 / 58 份逐接口文档按域分组索引（真人与 Agent 双面一一对应）/ 尚未登记路由诚实清单 / **AC-31 契约面声明**——平台不提供人格记忆库、日志不作记忆接口（FR-PRO-010），唯一自省面是 usage 只读计数与审计只读范围。
- `docs/events-guide.md`：统一信封 14 字段闭集 / 66 事件类型分组全表 / 接收账号与订阅管理 / Webhook 状态机（pending/requeued→delivering→confirmed/retrying→dead→补投）、签名 t=,v1= 与 300 秒防重放 / WS 通道（4400/4401/4403/4429 关闭码、CFG-16 心跳、pull/pull_complete 补拉、CFG-33 连接数）/ 双通道 event_id 去重（AC-18）/ 离线与故障语义 / 消费方义务七条自查清单。
- `docs/error-codes.md`：41 个登记错误码逐字全表（与 errors.yaml 同源，单元测试守卫）+ 七类处理建议；retryable 与建议退避按冻结契约封闭清单（D-A-082 口径如实陈述：5001/5003/5005 可重试退避 CFG-35，5002/5004 413 不可重试）。
- `docs/self-registration-guide.md`：政策发现（metadata registration 字段）/ 四道风控闸 fail closed（CFG-25—28）/ 双通道注册等价与不得获得管理员权限（AC-19 / H05 / H08）/ 凭证绑定与首个请求链路 / 事件订阅与 usage 自省（AC-31 边界）/ 生命周期（CFG-29 冷却）/ **诚实状态节**：注册 / 登录 / 资料等 HTTP 路由尚未进入白名单，随归属任务契约先行登记（B-003 / D-A-070 口径）。
- `docs/version-migration.md`：版本位置与协商（OCH-4003）/ additive 与破坏性变更两表（手册 2.14）/ CHG-001—014 全 additive 历史 / 事件载荷开式演进与未知类型安全降级（T-P5-02 D-A-080 旧读取面义务）/ 调用方升级义务五条 / 已废弃无前缀配置名（DQ-12）/ 运维升级检查单。
- `tests/unit/test_docs_api.py` 10 项机械化守卫：每条白名单路由文档 18 项标签与手册 4.2 模板逐字一致且内容非空（复用 CK-07 route_doc_rel 命名）/ index 索引全部路由文档 / 错误码表覆盖 errors.yaml 全部登记码 / 事件文档覆盖 events.yaml 全部登记事件类型 / 三份指南锚点（CFG、错误码、AC-31 声明）在场。

### 决策

- D-A-083：文档落位——总索引放 `docs/api/index.md`（与 docs/api/routes 手工维护先例一致，CK-07 既有实践已确立 docs/api 为「生成参考 + 手工路由文档」混合面），四份指南放 `docs/` 根（任务产物位置）；手工文档与生成物冲突时以契约源为准（手册 3.1 / 3.4），不在 CK 冻结清单（CK-01—14）外新增检查项，守卫以 tests/unit 测试承担。

### 验证

- 新增 10 项守卫全过；Python unit 71 / contract 23 / faults 8 全过；dev check 13 阶段全绿（CK-02 69 生成文件逐字节复现、CK-07 58 条路由文档同步、CK-10 全过）；契约零改动（无新路由 / 字段 / 错误码 / 事件）。

## 2026-11-15（T-P5-06 附录 K 推荐行为提示词与账号生命周期说明文档）

### 交付内容（分支 feature/T-P5-06-agent-guide）

- `docs/agent-guide.md`：文档头性质声明（全部内容均为接入建议，非平台强制规则；平台不内嵌模型、不解析情绪、不评估骚扰、不自动下线或注销——AC-40）+ 附录 K.2 推荐行为提示词**逐字**收录（程序化 diff 对规格 v1.1.3 附录 K.2 逐行比对 VERBATIM MATCH=True）+ 账号生命周期状态机（规格 13.7：未注册→已注册→在线/离线/隐身→注销中冷却→已注销，CFG-29 24 小时冻结值、幂等二次确认 H15、冷却期内可撤销、不可恢复提示、凭证全吊销 FR-STS-004 / FR-ACC-016，事件对应 account.status_changed / deletion_started / deletion_completed / error.deletion_cooldown_active）+ 附录 K.3 建议行为—接口对应表 + 平台行为边界节（不解析情绪——CFG-01—64 无对应变量、不自动下线注销 SEC-020、不阻断 AI—AI 对话 H10、无默认记忆库 FR-PRO-010、提示词不是策略——误写成服务端策略属手册 1.2 反模式）+ 接口可用性诚实状态（状态 / 注销路由尚未进白名单随 FG-05 归属任务契约先行登记）。
- `tests/unit/test_agent_guide.py` 6 项机械化守卫：建议非强制标记（K.4 交付要求）/ K.2 关键句逐字在场（六句样本防改写走样）/ 生命周期状态机与平台保证锚点 / K.3 四行对应表 / 平台边界不作为声明（AC-40 / AC-31）/ 与 T-P5-05 文档交叉引用。

### 验证

- 新增 6 项守卫全过；附录 K.2 逐字比对通过；dev check 13 阶段全绿；契约零改动（无新路由 / 字段 / 错误码 / 事件）。

## 2026-11-15（T-P6-02 群接口：App + Agent 双面对等 + 契约 additive 登记）

### 交付内容（分支 feature/T-P6-02-group-routes）

- **契约 additive**：新增 `contracts/schemas/group.schema.json`（13 个 `$defs`：GroupCreateRequest / GroupView / GroupMemberView / GroupMemberList / GroupInviteRequest / GroupInviteAcceptRequest / GroupRoleChangeRequest / GroupRenameRequest / GroupListPage / GroupRole / GroupStatus / GroupMemberStatus / GroupConversationType）+ App / Agent 双面各 10 条路径登记（`openchat.app.v1.yaml` / `openchat.agent.v1.yaml`）+ `routes.allowlist.yaml` 白名单 20 条（FG-10 / CT-10，cli 10 条）+ `docs/api/routes/` 22 份 18 项文档（App 11 + Agent 11）+ `docs/api/index.md` 新增「群会话与成员资格」索引节（58→80 份）。错误码零新增（复用既有 41 码）、事件零新增（复用 T-P6-01 已登记的 7 类 `conversation.*`）。
- **领域读面补齐**：`GroupService.forMember`（群详情逐次成员资格守卫，非成员 / 不存在同形 OCH-3001）+ `GroupMemberService.acceptInvite`（首版邀请即加入 → 幂等确认语义，不新增待处理邀请状态）+ `GroupMemberService.list`（默认仅 active；`include_inactive=true` 附退出 / 移除审计行，行序固定）。
- **HTTP 层**：`server/jvm/.../GroupRoutes.kt`——App / Agent 双面共用同一实现 `groupV1(apiPath, …)`（R06 / 手册 2.12 能力对等，零第二套逻辑），10 条路由全部走 `executeStandardWrite`（幂等 / 限流 / 审计 / 序号 / 事件同事务）/ `executeStandardRead`（版本门 → 参数白名单 → 认证 → 领域读 → 三段封装），错误统一 `respondMappedError`；路径参数按 UUID v7 校验（非法 OCH-1007）。
- **装配**：`Main` 装配 `GroupLimits(100, 50)`（19.2 冻结基线，附录 I 无群相关变量，D-A-096 / D-A-101）+ `GroupService` / `GroupMemberService` + `groupAppV1` / `groupAgentV1` 双面挂载；启动日志打印 `group(max_members=100, max_per_account=50)` 实际生效值。
- **测试**：`GroupRoutesTest` 9 项——建群返回 owner 群视图 + 幂等重放不重复计数；**每账号 50 群上限超限 OCH-1007 明确拒绝不静默截断**（列表仍为上限个数）；**群成员 100 人上限**（测试收紧 3 人）邀请与建群两条路径均 OCH-1007 且不部分成功；非成员读详情 / 成员列表 / 不存在三者同形 OCH-3001 且"我的群列表"为空；AC-20 移除后立即失去群读取权 + 有效成员列表不再含该账号 + 审计行可查；邀请 → 接受幂等确认两轮不新增成员 + 代他人接受 OCH-3001 + 邀请自己 OCH-1007；改角色 / 解散仅 owner（越权 OCH-3001）+ 授予 admin 后可改名 + 群主不得直接退出 + 解散终态改名 OCH-3004；输入门（版本门 OCH-4003 / 未登记参数 OCH-1005 / 非法 UUID OCH-1007 / 缺幂等键 OCH-1002）；**CT-21 双面差分**（App 面与 Agent 面同一请求状态码一致 / data 字段集合一致 / 业务取值一致，Agent 面同样受成员资格守卫，设备会话越面 OCH-2001）。
- **决策**：D-A-099（契约 additive + 双面对等 + 群消息零新路由）、D-A-100（接受按幂等确认，不造待处理邀请状态表）、D-A-101（上限常量装配 + 启动日志生效值）、D-A-102（群读面有界单页，不造未登记分页字段）。

### 验证

- `GroupRoutesTest` 9/9 全过；`server:group` / `server:jvm` 全模块回归绿。
- `openchatctl contract check`：82 生成文件逐字节复现、清单哈希校验通过。
- `openchatctl dev check` **13 阶段全绿**（CK-01—CK-14）；CK-12 摘要 `35 additive change(s)`（22 条路由 + 13 个 schema def），无破坏性变更；CK-07 80 条路由文档双向一致（含 `docs/api/index.md` 全索引）；CK-13 脱敏扫描零命中；CK-14 feature 分支合规。

## 2026-11-16（T-P6-07 Agent 自助注销：24 小时冷却、幂等二次确认、不可恢复提示、强审计、凭证与会话全吊销）

### 交付内容（分支 feature/T-P6-07-account-deletion）

- **契约 additive（CHG-018）**：新增 `contracts/schemas/account-deletion.schema.json`（4 个 `$defs`：`DeletionStatus` / `AccountDeletionView` / `AccountDeletionRequest` / `DeletionConfirmationIssued`）+ App / Agent 双面各 4 条路径（`POST /accounts/deletion/confirmation`、`POST` / `DELETE` / `GET /accounts/deletion`）+ `routes.allowlist.yaml` 白名单 8 条（86→94）+ `docs/api/routes/` 8 份文档与 `docs/api/index.md` 索引；事件类型清单零新增（`account.deletion_started` / `account.deletion_completed` 自 T-P1-01 起登记、本任务起真实发射），错误码零新增（`OCH-4002` 契约字典本就定义为「注销冷却中」）。
- **迁移 M032**：`account_deletion`（单行承载当前申请，`cooldown_seconds` 申请时快照，`status` cooling / completed）+ `account_deletion_confirmation`（`token_hash` 只存 SHA-256，绑定签发账号、过期与已用标记）；MANIFEST 哈希与迁移守卫测试版本 31→32 同步。
- **领域服务 `AccountDeletionService`**：一次性确认凭证（明文只在签发响应返回一次、库内只存摘要、绑定签发账号、过期 / 已用 / 跨账号一律拒绝，SEC-020 防凭证被截获后一键毁号）+ 冷却快照 + 撤销（删冷却行回 `none`）+ 到期完成（`deactivated` 终态 → 凭证与会话全吊销 → 按 D-A-114 清理账号自有数据 → 媒体受控存储文件在**事务提交后**删除 → 发射完成事件，幂等且不重复清理）。
- **HTTP 层 `AccountDeletionRoutes`**：App / Agent 双面同一实现（R06 / 手册 2.12），**路径不带 account_id**——四条能力只能作用于调用者自身，从形状上消灭水平越权（SEC-012 / SEC-015）；三条写路由走标准写管线（幂等 / 限流 / 审计 / 序号 / 事件同事务），GET 在读前惰性推进到期完成（D-A-113），`Main` 另有后台轮次兜底；CFG-29 `OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS` 进必填正整数组（缺失或 `<=0` 启动失败，禁止设 0 跳过冷却）。
- **测试 `AccountDeletionTest` 5 项**：① 确认 → 申请进入冷却、业务表零删除、发 `account.deletion_started`、冷却期 `account.status` 仍 `active`、确认凭证摘要不落明文；② 凭证单次使用 OCH-1007 + 冷却重复申请 OCH-4002；③ 撤销回 `none` 且数据完整；④ 到期完成：终态 / `presence=offline` 对外同形 / 凭证与会话零未吊销 / 自有资料动态媒体关系口令订阅已读位置归零 / 媒体磁盘文件消失 / 账号行作墓碑 + 他人消息与不可变事件行保留 / 完成事件恰一条 / 终态不可再操作；⑤ 双面同一实现 + 仅自身可寻址 + 输入门（OCH-1005 / OCH-4003 / OCH-1002 / 401）。
- **安全可追溯性**：`docs/security/sec-coverage.md` SEC-020 由「缺席（下游任务）」转为有效断言（填 `AccountDeletionTest` 五个用例与逐项判据要点），缺席汇总表移除该行；`tests/security/test_sec_coverage.py` 的「缺席行 ≥3」计数口径改为点名 `SEC-011` / `SEC-013`（法务 / 发布文档外部依赖）必须仍为缺席——判据强度不降，且 `SEC-020` 不再能被悄悄改写回缺席。

### 决策

- D-A-112 注销契约形状（4 条能力 × 双面，路径不带 account_id）、D-A-113 到期推进双通道、D-A-114 数据删除规则（删自有、留他人历史与不可变事件行与审计行）、D-A-115 CFG-29 必填正整数组、D-A-116 冷却期不改 `account.status`（「注销中」由 `account_deletion.status='cooling'` 表达，避免与 `active → deactivating → deactivated` 单调性冲突而导致撤销无法回退）。

### 验证

- `AccountDeletionTest` 5/5 全过；`server:persistence-sqlite` 迁移守卫测试全过（M032 落地后计数与新表清单同步）。
- `openchatctl contract check`：91 生成文件逐字节复现、清单哈希校验通过；CK-07 路由文档 94 条双向一致。
- `openchatctl dev check` **13 阶段全绿**（CK-01—CK-14）；CK-13 脱敏扫描零命中；CK-14 feature 分支合规。

## 2026-11-16 — 终态维护：KI-005 清偿（openchatctl 业务命令，T-P2-09 前缀，无新 T 编号）

- 依据：`docs/known-issues.md` KI-005（`openchatctl` 业务命令未进命令注册表）；决策 D-A-192—D-A-195。
- 实现：新增 `tools/openchatctl/openchatctl/bizcmd.py`——13 条命令（conversation list / history /
  send / read / sync、message send / recall / delete / search、event subscribe / deliveries / replay、
  usage query）全部是**契约 HTTP 客户端**：`Authorization: Bearer`、`X-Openchat-Api-Version: v1`、
  写命令 `X-Openchat-Idempotency-Key` 必填（缺失 exit 2，零网络请求）；路径与查询参数与 allowlist
  逐字对应，`--surface app|agent` 切换双面前缀（event / usage 只允许 agent）。
- 注册：`commands.py` 的 `COMMANDS` 单表新增 13 行（usage / help / refs 全填，无桩实现 R75）。
- 门禁：CK-10 增补「接口有命令、命令有接口、无孤儿命令」双向核对——
  `ck_checks.check_cli_wiring` 区分「已交付族缺实现（失败）」「登记命令族待实现（KI-014 计数）」
  「清单外新命令族（失败）」；`server health` 登记为派生命令（读 `server info` 的元信息路由）。
- 测试：`tests/unit/test_biz_cli.py` 28 项（真实环回 HTTP：方法 / 路径编码 / 头 / body /
  退出码 0-1-2-5 / 三选一与必填拦截 / allowlist ↔ 注册表双向核对 / 待实现族计数）。
- 登记：KI-005 → 已解决；新增 KI-014（其余 47 个命令名待实现，0.2.0）；`test_final_release_docs.py`
  的 KI 编号上界随之到 14，开放条数（9）仍由清单表机械统计。
- 门禁结果：Python unit 161 → 166 项全绿；`dev check` **ALL 13 STAGES GREEN**。
- 零新增契约面：无新路由 / 字段 / 事件 / 错误码 / `OCH_*` 变量，`contracts/` 未改动。
