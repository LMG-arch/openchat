# 全量验收报告（T-P8-03，AC-01—AC-40 含 AC-01A）

- 判据来源：冻结规划书 v1.0.2 第 9.2 节「AC-01—AC-40 映射」（41 项编号），验收要点**一字不改、不放宽**。
- 生成日期：2026-11-16；**2026-11-21 复评补记**：B-002 已解除、9 项 Android 授权补做任务（T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03 / T-P4-06 / T-P5-07 / T-P6-10 / T-P7-02 / T-P7-03）已完成，客户端判据由 Android 单测与 `assembleDebug` 证据回填；真机面仍受 B-004 阻塞，不写成通过。**2026-12-03 终态复核补记（D-A-528）与 2026-12-14 同步复核（D-A-564）**：41 项 AC 结论维持 **27 通过 / 14 部分通过 / 0 缺席**（一字不改、不放宽判据，真机面仍受 B-004 缺席不伪造），自动化验证覆盖数同步更新为最新实测值（Android 582 / 0、Python 1030 / 0、契约 23 / 0、183 生成物）。对应任务：T-P8-03（计划书 7.9 第 413 行，DoD「41 项逐条有结果与证据」）。
- 结果取值定义：
  - **通过**：本机可执行的全部判据均有可复跑的自动化证据，且无未登记的功能缺口。
  - **部分通过**：服务端 / 契约面或 Android 客户端单测面有自动化证据，但真机 / 实机行为因 **B-004** 未执行，或存在已登记的接口 / 功能缺口（逐行注明）。
  - **缺席**：AC 判据整体无可执行等价路径；本报告当前无此类条目（原三项 Android 判据已由补做任务的单测覆盖），**不把「未执行」写成「通过」**。
- 证据形式：Kotlin 测试类（`server/*/src/test`）、Python 守卫（`tests/`）、契约源（`contracts/`）、文档（`docs/`）。所有测试均使用真实 SQLite 事务与真实 HTTP 路由；外部 Agent 场景使用真实 `tools/mock-agent` 进程。

## 1. 回归执行基线

| 项 | 实际执行 | 结果 |
|---|---|---|
| JVM 全模块单元 / 集成测试 | `gradle test`（core / persistence-sqlite / contracts / group / governance / backup / server-jvm / relay / adapters / mock-agent） | 全绿（`dev check` 阶段 7） |
| Python 单元守卫 | `tests/unit/`（含文档 / 契约 / 安全覆盖 / Web 控制台守卫） | 全绿（1030 项 / 0 失败，2026-12-14 D-A-564 复核） |
| 契约测试 CT-01—CT-21 | `tests/contract/` | 全绿（23 项 / 0 失败，183 生成物逐字节复现） |
| 安全覆盖追溯 | `tests/security/` | 全绿 |
| 故障注入 | `tests/faults/` | 全绿 |
| 集成层 | `tests/integration/` | 空层（计划书 DoD 允许空层通过；真实集成交由各模块 Kotlin 测试承担） |
| 端到端 | `tests/e2e/` | 空层；真实 E2E 以 `server/jvm` 内的 `MockAgentLoopE2ETest` / `AgentSelfRegistrationE2ETest`（真实外部进程 + 真实 TCP）承担 |
| 13 阶段门禁 | `openchatctl dev check` | **ALL 13 STAGES GREEN / EXIT=0** |
| Android 客户端 / 内嵌服务器单测与打包 | `:client:android` / `:server:android` / `:app:android` 的 `testDebugUnitTest`；`:app:android:assembleDebug` | 全绿（444 + 136 + 2 = 582 项 / 0 失败，2026-12-14 D-A-564 实测；原补做收口 233 项）；单一 APK `android-debug.apk`（`BUILD SUCCESSFUL`，局部 SDK 环境变量子 shell，未写全局环境） |

## 2. 汇总

| 结果 | 数量 |
|---|---|
| 通过 | 27 |
| 部分通过 | 14 |
| 缺席 | 0 |
| 合计 | 41 |

## 3. 逐条结果

| AC | 验收要点（计划书 9.2 原文简写） | 结果 | 证据（可复跑） | 缺席 / 缺口说明 |
|---|---|---|---|---|
| AC-01 | 选服务器、注册登录、头像签名、换设备恢复 | 部分通过 | `P6TestSuiteTest`（双通道注册等价）、`AgentSelfRegistrationE2ETest`（真实 HTTP 注册 / 登录）、`MetadataRoutesTest`（服务器元信息）、`AccountScopingTest`（多服务器 / 多账号命名空间、切换前关闭旧连接、会话持久化）、`UiStateTest`（六态无空白页）、`AccountProfileTest`（资料 HTTP 面） | 注册 / 登录 / 选服务器已按 B-003 裁决走 API 侧等价复评，Android 客户端（T-P1-09）已从零实现并有单测；头像签名资料 HTTP 面已于后续 CHG-022 / CHG-034 登记实现；换设备 / 真机 E2E 未执行（**B-004**，随 T-P8-02） |
| AC-01A | 多设备消息 / 撤回 / 删除标记 / 已读一致，不串数据 | 部分通过 | `ReadPositionSyncDomainServiceTest`（已读位置服务端唯一事实源）、`MessageLifecycleDomainServiceTest`（撤回 / 仅自己删除 / 同步变更流）、`AppRoutesTest`（HTTP 面）、`ChatPresentationTest`（已读推进 / 撤回不显示原文 / 分页合并 / 发送态）、`AccountScopingTest`（跨账号读取显式失败） | 服务端一致性判据完整，客户端展示层与账号隔离有单测；多设备真机 E2E 未执行（**B-004**，随 T-P8-02） |
| AC-02 | 任意账号凭 ID / 二维码 / 邀请申请好友，接收方或 Agent 处理 | 部分通过 | `RelationDomainServiceTest`、`AccountDiscoveryServiceTest`（ID / 邀请材料 / 二维码内容解析同源）、`P6TestSuiteTest`（关系申请 / 接受双侧对称 + 幂等）、`GroupConsoleTest`（邀请 / 接受状态机） | 按 B-003 裁决走 API 侧等价复评；二维码 / 邀请解析在域层已实现并有测试，但**未登记 HTTP 路由、客户端无扫码入口**（白名单硬门禁下不实现未登记接口）；真机 E2E 未执行（**B-004**，随 T-P8-02） |
| AC-03 | 外部模拟 Agent 独立于 App 收事件并文字回复 | 通过 | `MockAgentLoopE2ETest`（真实 `java -jar` 外部进程、Webhook HTTPS + WS 双通道、回复落历史 source=agent） | — |
| AC-04 | 真人发图片，Agent 授权读取并回复 | 部分通过 | `MockAgentLoopE2ETest`（媒体场景：两步上传 → 媒体消息事件 → 受控读取 → SHA-256 核对）、`MediaRoutesTest`、`MediaServiceTest`、`ImageSelectionTest`（保序 / 去重 / 上限 9）、`ImageCompressionTest`（长边 2048 / 质量阶梯 / 20 MB 前置拒绝）、`ImageUploadPipelineTest`（严格按序、失败隔离、幂等键复用） | API 侧等价判据通过，客户端图片选择 / 压缩 / 上传 / 逐条发送已实现并有单测；真机相册交互未执行（**B-004**，随 T-P8-02） |
| AC-05 | 录音、取消、发送、播放、转写成功 / 失败状态明确 | 部分通过 | `TranscriptionServiceTest`（附录 E 五态 / 失败不破坏原媒体）、`MessageMediaDomainTest`（语音消息与引用）、`VoiceRecordingTest`（60 秒自停 / 取消 / 时长 / 单条播放 / 失败重发幂等） | 转写状态机服务端判据通过，客户端录音 / 取消 / 播放状态机有单测；真机麦克风与播放未执行（**B-004**，随 T-P8-02） |
| AC-06 | 图文动态选受众，重启仍在，非受众直接资源 ID 也不可读 | 部分通过 | `MomentAccessGuardTest`、`MomentRoutesTest`、`MomentInterfaceContractTest`（受众越权同形拒绝 / 收窄立即失效）、`MomentCompositionTest`（正文 / 图片 / 受众校验）、`MomentDraftStoreTest`（草稿按账号持久化与恢复）、`MomentFeedTest`（发布后立即入流 / 分页合并） | 服务端受众与直接资源 ID 判据通过，客户端草稿恢复有单测；真实杀进程重启未执行（**B-004**，随 T-P8-02） |
| AC-07 | 真人与 Agent 撤回 / 删除 / 搜索 / 引用 / 复制 / 转发对等 | 通过 | `MessageLifecycleDomainServiceTest`、`AgentRoutesTest`、`OpenInterfaceContractTest`（CT-21 差分） | — |
| AC-08 | Agent 改绑定账号头像签名，App 同步；CFG-34 开启时显示来源，关闭时审计仍写入 | 部分通过 | `DualControlCoexistenceTest`（CFG-34 两态 + 审计列照写）、`OneClickDisableE2ETest`、`PermissionMatrixTest`（资料写仅本人 / 绑定 Agent）、`ProfileSocialFieldsTest`（Agent 全资料字段写读） | 资料写授权、来源/审计判据及 HTTP 面（CHG-022 / CHG-034）已齐备；App 实机同步展示无法实机验证（**B-004**，随 T-P8-02） |
| AC-09 | Agent 发布绑定账号图文动态，作者归属明确 | 通过 | `MomentAgentRoutesTest`（作者归属恒取凭证绑定账号）、`MomentInterfaceContractTest` | — |
| AC-10 | 任何凭证不得改他号资料 / 冒用 / 读无关会话 | 通过 | `SecurityTest`、`SecurityDomainTest`、`PermissionMatrixTest`、`test_sec_coverage`（23 条 SEC 逐条映射） | — |
| AC-11 | 重复消息 / 动态 / 事件投递无重复业务结果 | 通过 | `WriteConcurrencyDualControlTest`（同键并发只写一次）、`CrossChannelDeliveryPolicyTest`、`MomentInterfaceContractTest`（发布 / 互动幂等重放） | — |
| AC-12 | Agent 离线、超时、断网、App 杀进程可恢复 | 部分通过 | `WebhookDeliveryServiceTest`（退避 / 死信 / 补投）、`AgentWebSocketRoutesTest`（断线游标补拉）、`FaultIsolationTest`、`AccountScopingTest`（会话持久化 / 切换前关闭旧连接） | Agent 侧故障恢复判据完整；App 杀进程恢复仅有客户端持久化单测，真实进程重建未执行（**B-004**，随 T-P8-02） |
| AC-13 | 任何账号可屏蔽 / 举报，管理员封禁或吊销凭证即时生效 | 通过 | `GovernanceTest`（四组合双向屏蔽 / 举报、封禁即时吊销）、`SecurityTest` | — |
| AC-14 | 无麦克风 / 相册权限时其他核心功能可用 | 部分通过 | `ImageSelectionTest`（相册拒绝降级系统 Photo Picker）、`VoiceRecordingTest`（麦克风拒绝只禁用录音，文本 / 图片不受影响） | 权限降级路径有客户端单测；真机权限弹窗与核心功能回归未执行（**B-004**，随 T-P8-02） |
| AC-15 | 新增可选字段不导致旧客户端 / 旧 Agent 崩溃 | 通过 | `VersionCompatibilityTest`（冻结旧读取面 / 事件两代解码 / 未知类型降级）、`OpenInterfaceContractTest` | — |
| AC-16 | Agent 账号可主动私聊 / 建群 / 发动态 / 点赞评论；接收方可限制 | 通过 | `AgentSelfRegistrationE2ETest`（Agent 私聊 / 建群 / 动态）、`MomentAgentRoutesTest`（Agent 互动）、`GovernanceTest`（屏蔽限制） | — |
| AC-17 | Agent 可上传图片语音，与真人入口同类型 | 通过 | `MediaRoutesTest`（双入口同实现）、`AgentRoutesTest`（CT-21 媒体差分）、`MockAgentLoopE2ETest`（受控读取 + 校验值） | — |
| AC-18 | Webhook 与 WebSocket 同事件；断线 / 重复 / 同时启用无重复结果 | 通过 | `CrossChannelDeliveryPolicyTest`、`OpenInterfaceContractTest`、`MockAgentLoopE2ETest` | — |
| AC-19 | 真人注册与 Agent 自助注册账号能力等价；自助注册受风控 | 通过 | `P6TestSuiteTest`（共用创建路径、共同字段集相等、风控四闸同阈值）、`RegistrationDomainServiceTest`、`PermissionMatrixTest` | — |
| AC-20 | 混合群真人与 AI 成员事件语义一致；移除后停止投递 | 通过 | `GroupAccessGuardTest`、`GroupEventParityTest`（信封除 recipient 外逐字段一致 / 移除后不再交付） | — |
| AC-21 | 两 Agent 账号可一对一，不阻断对话链、不设配额；资源保护才报错 | 通过 | `AiToAiConversationTest`（双真实 mock-agent 自动往返 / 唯一失败来源为资源保护 / 契约反证无阻断项） | — |
| AC-22 | 多服务器账号快速切换不串扰；未配置推送核心聊天正常 | 部分通过 | `PushDegradationTest`（推送三态均不影响消息入库与同步补拉）、`PermissionMatrixTest`（账号命名空间与凭证作用域隔离）、`AccountScopingTest`（多服务器 / 多账号命名空间、切换前停旧连接、至多一个实时连接）、`AccountConsoleTest`（在线状态与隐身对外不可区分） | 推送段通过，客户端账号作用域有单测；真机快速切换与未配推送回归未执行（**B-004**，随 T-P8-02） |
| AC-23 | Windows / Linux / Android 同接口与迁移版本；三端数据根可查、可自定义 | 部分通过 | `DeploymentMatrixTest`（同一 fat jar 三端零重建 / 同迁移版本 / 数据根默认路径与自定义 / 固定子目录）、`ServerRuntimeTest`（CFG-64 平台默认数据根接入 JVM 启动 / 空值派生变量不误拒）、`DataRootTest`（Android 单一根目录 / 根外无散落持久化文件） | JVM / 容器面与 Android 数据根代码面通过；实机拉起未执行（**B-004**，随 T-P8-02） |
| AC-24 | 手机前台服务异常停止可恢复数据与队列；数据在单一根目录、根外无散落持久化文件 | 部分通过 | `ServerLifecycleTest`（启动 / 停止 / 重启 / 异常恢复 / 后台启动拒绝）、`OutboxRecoveryTest`（SENDING 回退 / 未确认降级）、`ServerNotificationTest`（常驻不可隐藏 / 失败文案不误报已送达）、`DataRootTest` | 前台服务、通知、队列恢复与单一数据根均有 Android 单测；真机异常停止与升级未执行（**B-004**，随 T-P8-02） |
| AC-25 | 默认简洁主题可切深色；新增合法主题不改业务页面 | 部分通过 | `ThemeModelTest`（版本化主题 / 资源白名单 / 内置浅色与深色）、`ThemePreferencesTest`（设备级持久化 / 未知值回落默认） | 主题模型、校验与三模式选择有单测；真机渲染与新增主题回归未执行（**B-004**，随 T-P8-02） |
| AC-26 | 单 APK 三模式；加密隧道远程访问；中继不可读明文 | 部分通过 | `RelayTunnelTest`（TLS 透传逐字节往返 / 中继零 TLS 终止能力）、`OfficialRelayOptionalTest`、`AppRunModeTest`（三模式计划 / 回环端点）、`LoopbackMetadataTest`（真实 Ktor Netty 回环元信息） | 中继不可读明文与加密隧道判据通过，单 APK 三模式与组合模式回环有单测；真机安装与模式切换未执行（**B-004**，随 T-P8-02） |
| AC-27 | 中继地址变化不改服务器身份；中继不可用局域网仍可用 | 通过 | `RelayTunnelTest`（同一身份三地址注册 server_id 恒等 / 一钥两身份 OCH-4002）、`OfficialRelayOptionalTest`（主服务端零中继依赖） | — |
| AC-28 | 全量备份跨平台恢复完整、失败不覆盖；单一根目录；加密默认开启且可风险降级；未加密包不含隐私文件 | 通过 | `RestoreServiceTest`（七步 + 回滚 + 会话撤销）、`BackupServiceTest`（清单 / 分块 / 加密 / 未加密强审计 / 隐私检查）、`DataRootTest`（单一根目录） | Android 系统文件选择器导出交互未实现（不影响本 AC 已通过的备份 / 恢复 / 加密判据；不把未实现写成已通过） |
| AC-29 | 同服务器 ID 双实例冲突被阻止；跨服解析返回不支持 | 通过 | `MigrationWizardTest`、`MigrationConflictTest`（数据根独占 / 身份认领 / 退役拒绝启动）、`AccountDiscoveryServiceTest`（OCH-3003） | — |
| AC-30 | 公开资料仅账号自身维护；他人本地备注不影响别人 | 通过 | `AccountDomainServiceTest`（资料所有者守卫）、`PermissionMatrixTest`（资料写仅本人 / 绑定 Agent）、`RelationDomainServiceTest`（本地备注 owner 私有） | — |
| AC-31 | 平台不提供人格记忆库，日志不当作记忆接口 | 通过 | `test_docs_api`（契约面声明守卫）、`test_agent_guide`（平台边界守卫）、`docs/api/index.md` | — |
| AC-32 | 官方与自部署中继均可接入；停用官方不影响核心业务 | 通过 | `RelayAbuseControlTest`、`RelayEndpointConfigTest`、`OfficialRelayOptionalTest`（源码级零依赖反证） | — |
| AC-33 | 真人与 Agent 并存：CFG-34 开含来源（关时审计仍写）；序号冲突、一键停用即时生效 | 通过 | `DualControlCoexistenceTest`（四项判据） | — |
| AC-34 | Agent 自助注册后独立完成加好友 / 私聊 / 群聊 / 发动态 | 通过 | `AgentSelfRegistrationE2ETest`（真实 TCP + 生产装配全链路）、`P6TestSuiteTest` | — |
| AC-35 | 在线 / 离线 / 隐身切换不删除任何业务数据 | 通过 | `AccountStatusTest`（九表行数与全字段快照零变化 / 离线仍可收发 / 事件照常投递） | — |
| AC-36 | Agent 可自助注销，无强制二次确认，含冷却 / 幂等 / 提示 / 审计 | 通过 | `AccountDeletionTest`（确认凭证 / 冷却快照 / 撤销 / 到期完成 / 数据清理 / 双面同一实现） | — |
| AC-37 | 举报 / 屏蔽 / 封禁对四种主体组合双向生效，处置不冒充 | 通过 | `GovernanceTest`（四组合双向 / 处置零业务行 / 群消息可举报 / 封禁即时） | — |
| AC-38 | 首版无跨服：他服标识明确错误，元信息声明未启用 | 通过 | `AccountDiscoveryServiceTest`（OCH-3003 不降级）、`MetadataRoutesTest`（federation disabled 声明） | — |
| AC-39 | 资源保护对所有账号一致，不用于自动阻断 AI—AI | 通过 | `ResourceProtectionTest`（五类触发源 / 真人与 AI 同阈值）、`AiToAiConversationTest`（资源保护为唯一失败来源） | — |
| AC-40 | 推荐提示词仅为文档交付，平台不解析情绪 / 不自动下线注销 | 通过 | `test_agent_guide`（K.2 六句逐字 diff / 平台行为边界）、`docs/agent-guide.md` | — |

## 4. 缺口与后续动作

| 缺口 | 影响 AC | 处理 |
|---|---|---|
| 真机 / 实机执行缺失（B-004） | AC-14 / 23 / 24 / 25 / 26 的实机段，以及 AC-01 / 01A / 02 / 04 / 05 / 06 / 08 / 12 / 22 / 26 的客户端实机回归；T-P8-02 第 15 节性能 / 电量 / 弱网指标 | 9 项 Android 补做任务已完成（JVM 单测 233 项全过 + 单一 APK `assembleDebug` 成功），代码面不再缺席；实机行为与指标维持缺席登记、不写成通过，设备可用后随 T-P8-02 补测 |
| 资料（头像 / 签名）HTTP 面（已清偿） | AC-01 / AC-08 的开放接口段 | 早期 D-A-124 最小集暂缺，后续已通过 CHG-022 与 CHG-034 additive 契约登记并交付 `GET/PATCH /api/{app,agent}/v1/accounts/me/profile`（`AccountProfileTest` / `ProfileSocialFieldsTest`），见 `docs/known-issues.md` KI-007 |
| 关系事件 7 类已登记但领域层未发射（D-A-126） | 不影响上表 AC 判据（无 AC 依赖关系事件投递） | 已登记在 `docs/decisions-auto.md`；涉及关系事件投递的任务必须先补发射 |
| 跨机器双实例无法本地机械检测（D-A-156） | AC-29 的跨机段 | 由规格「原实例必须停用」运维约束 + 退役拒绝启动 + 同机认领锁承担，已在 P7 门禁如实登记 |

## 5. 结论

- 41 项编号逐条有结果与证据（27 通过 / 14 部分通过 / 0 缺席），无一项把「未执行」写成「通过」，未修改任何 AC 条文与判据。
- **B-002（Android SDK / 客户端）已解除**：9 项授权补做任务完成，原先 3 项整体缺席的 Android 判据（AC-14 / 24 / 25）转为部分通过并附单测证据；资料 HTTP 面亦已于 CHG-022 / CHG-034 补齐。剩余部分通过项主要归因于 **B-004（真机）** 的实机执行缺席（及 AC-02 二维码扫码 HTTP 路由未登记）。
- 本报告与 `docs/01-progress.md` 的 P8 门禁记录互为索引；机械化一致性由 `tests/unit/test_acceptance_report.py` 守卫（41 项不缺不重、结果取值合法、证据指向真实存在的测试类 / 文件、缺席与部分通过必须点名原因与下游任务、禁止悬置措辞）。
