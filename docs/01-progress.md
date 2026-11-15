# openchat 实施进度表（计划书第 13 节）

状态仅允许：未开始 / 进行中 / 已完成。每次 T 任务完成后更新本表并提交。

## 断点续接卡

- **下一任务编号**：T-P6-06（账号在线 / 离线 / 隐身状态与状态事件，FR-STS-001 / 002，见计划书 7.5 第 387 行）——T-P6-05（AI—AI 一对一会话行为边界验证，H10 / AC-21 / AC-39）已完成并合回 develop。T-P5-09（安全测试集）已完成；**T-P3-02 / T-P3-03 / T-P4-06 / T-P1-09 / T-P2-11 / T-P5-07 / T-P6-10 维持 B-002 阻塞（Android SDK 缺失，客户端面不开工，不自行下载；下次复评点 T-P7-02 开工前）**
- **当前分支**：develop（T-P6-05 已合入；开工 T-P6-06 时新建 feature/T-P6-06-*）
- **未解决阻塞**：见 `docs/blockers.md`（B-002 Android SDK，下次复评点 T-P7-02 开工前；B-003 已裁决「API 侧复评」，登记批次随首个依赖任务，见 D-A-070）

## P2 阶段门禁记录（2026-11-14，计划书第 8 节）

| 门禁项 | 结果 |
|---|---|
| 进入条件：P1 门禁通过 | 通过（P1 门禁记录见上） |
| T-P2-01—12 全部完成 | 通过（T-P2-11 缺席，见下行） |
| T-P2-11 缺席说明 | B-002 Android SDK 缺失（T-P2-12 开工时复评：ANDROID_HOME 空、无 SDK 目录、toolchain 无缓存版本）——按 CLAUDE.md「依赖缺失写入 blockers 后跳过，继续不受影响的任务」纪律处理；Android 侧任务（T-P2-11）解除 B-002 后补做，不阻塞 JVM 面门禁（同 T-P1-09 先例） |
| 测试项：消息状态 | 通过（T-P2-02/03：已读同步 / 撤回窗口 / 仅自己删除 / 同步变更流；AC-01A 证据 ReadPositionSyncDomainServiceTest 6 + MessageLifecycleDomainServiceTest 6 + AppRoutesTest 8） |
| 测试项：幂等 | 通过（T-P1-08 幂等框架 + T-P2-04 并发双控制 WriteConcurrencyDualControlTest 4：同键重放同一结果 / 同键异参 OCH-4001 / 回滚后序号无缺口） |
| 测试项：双通道去重 | 通过（T-P2-08 CrossChannelDeliveryPolicyTest 6 + T-P2-10 MockAgentLoopE2ETest 双通道独立投递去重只回复一次 + T-P2-12 OpenInterfaceContractTest 双通道同一性——AC-18） |
| 测试项：能力对等差分 | 通过（T-P2-09 AgentRoutesTest 双面 R06 + T-P2-12 OpenInterfaceContractTest CT-21 差分（成功响应 / 历史读 / 错误码一致）——AC-07 契约差分面） |
| 测试项：mock-agent 闭环 | 通过（T-P2-10 AC-03 E2E 真实外部进程全链路） |
| AC-01A（多设备消息 / 撤回 / 删除标记 / 已读一致） | 通过（T-P2-02 已读位置服务端唯一事实源对所有设备立即生效 + T-P2-03 撤回双方 / 仅自己删除标记 + 同步游标；多设备语义经会话级读模型一致断言；E2E 全量判据随 T-P8-03 回归） |
| AC-03（外部模拟 Agent 独立于 App 收事件并文字回复） | 通过（T-P2-10，真实外部进程 java -jar、Webhook HTTPS + WS 双通道、REST 回复落历史 source=agent） |
| AC-07（真人与 Agent 撤回 / 删除 / 搜索 / 引用 / 复制 / 转发对等） | 通过（T-P2-03 域服务无主体分支 + T-P2-09 Agent 面 8 条路由与 App 共用实现 + T-P2-12 CT-21 差分；引用 / 转发对等断言随域测试与差分面持续覆盖） |
| AC-11（重复消息 / 动态 / 事件投递无重复业务结果） | 通过（写管线幂等 T-P1-08 / T-P2-04 + 双通道投递去重 T-P2-08 / T-P2-10 / T-P2-12；动态部分随 T-P4） |
| AC-12（Agent 离线、超时、断网、App 杀进程可恢复） | 通过（服务端面：Webhook 退避 / 死信 / 补投 T-P2-06 WebhookDeliveryServiceTest 8 + WS 断线 pull 补拉不丢事件 AgentWebSocketRoutesTest；App 杀进程恢复部分随 T-P7-02 验证） |
| AC-15（新增可选字段不导致旧客户端 / 旧 Agent 崩溃） | 通过（契约面：OpenchatJson ignoreUnknownKeys 前向兼容强制（手册 2.9）+ tests/contract UnknownOptionalFieldsTest / DiffTest additive 守卫 + T-P2-12 未知字段用例；完整版本兼容层随 T-P5-02 交付） |
| AC-18（Webhook 与 WebSocket 同事件；断线 / 重复 / 同时启用无重复结果） | 通过（双通道同一性 T-P2-12 + 同时启用策略与去重 T-P2-08 + E2E 行为闭环 T-P2-10） |
| 退出条件：AC-01A / 03 / 07 / 11 / 12 / 15 / 18 通过；AC-22 推送降级部分留至 T-P8-01 | 通过（逐项见上；AC-22 既有部分 P1 门禁已记录，推送降级部分按计划书口径留 T-P8-01） |
| 五项产物：可运行版本 / 自动化测试 / 接口文档 / 已知问题清单 / 验收结果 | 通过（server-jvm 可运行 + mock-agent 可运行 jar；Kotlin core 149 + jvm 58 + persistence 49 + contracts 7 + Python 61 + 契约 23 + 故障 8；docs/api 生成物齐备；known-issues KI-004 已解决 / KI-003 / 005 / 006 登记；本表） |
- **环境事实**：git 在 `D:\tools\git\cmd`；JDK 21.0.13 在 `D:\tools\jdk21\jdk-21.0.13+9`；Gradle 8.14.2 在 `D:\tools\gradle-8.14.2`；Node 24.22.1 / npm 11.19.1 在系统 PATH（npm 走 npmmirror，`web/console/.npmrc`）；均不在系统 PATH 时显式注入。openchatctl 以 Python 实现。**运行方式（T-P0-03 起固定）**：`PYTHONPATH="D:/work/toolchain/pylib;D:/work/openchat/tools/openchatctl" D:/tools/python313/python.exe -m openchatctl <cmd>`（Python 3.15 无法构建 pyyaml/jsonschema，依赖装在 `D:\work\toolchain\pylib`，详见 decisions-auto D-A-001）。Gradle 测试：仓库**无 gradlew 包装器**，直接用 `D:/tools/gradle-8.14.2/bin/gradle.bat`，JDK 显式注入 JAVA_HOME（例：`JAVA_HOME="D:/tools/jdk21/jdk-21.0.13+9" D:/tools/gradle-8.14.2/bin/gradle.bat :server:persistence-sqlite:test`）。`dev check` 的 JVM 段需注入 `OPENCHATCTL_GRADLE_HOME` / `OPENCHATCTL_JAVA_HOME`。Web 控制台构建：`cd web/console && npm run build`（产物 dist 不入库，server-jvm 打包时自动拷入并在 `/console/` 服务）

## 任务表

| 任务 ID | 阶段 | 状态 | 提交标识 | 关联 FR / H / AC | 验收结果 | 已知问题 |
|---|---|---|---|---|---|---|
| T-P0-01 | P0 | 已完成 | 664ef7f | 附录 J / 第 21 节 | docs/00-freeze-checklist.md 21 项全过 | — |
| T-P0-02 | P0 | 已完成 | 33c7cd7（合并 ec89643） | 计划书 3.3 | check-deps 17 模块全绿；守卫注入实测退出码 4；钩子可运行 | — |
| T-P0-03 | P0 | 已完成 | d65b068（合并 5243623） | 附录 C / D / E | CK-01/02/03/12 全绿；生成物 16 文件逐字节复现；Python 23 测试 + Kotlin 7 测试通过；手改/删生成物实测退出码 4 | — |
| T-P0-04 | P0 | 已完成 | c56dbbc（合并 067a852） | M001—M004 / 10.11 | 全新库启动通过；迁移版本表 M001—M004 连续且哈希核对；37 项 Kotlin 测试全过（含校验值漂移 / 降级 / WAL 拒绝 / 快照越界守卫）；备份一致性快照 VACUUM INTO + 完整性复验可用 | — |
| T-P0-05 | P0 | 已完成 | 537f09e（合并 8ffe118） | CK-01—14 | `dev check` 13 阶段全绿（含 Gradle 全模块 + CK-13 全量扫描 + CK-14 合规检查）；Python 单元 21 + 故障注入 8 + 契约回归 23 全过；守卫失效用例证明退出码 4 真实触发 | — |
| T-P0-06 | P0 | 已完成 | 2b28562（合并 d7dcc6d） | 手册 CLI 章 | 命令注册表 14 条真实命令；未知命令 / 未登记 help 退出码 2；config check（CFG-01—64 字典）与 dev trace 实测；Python 单元 39 项 + dev check 13 阶段全绿 | — |
| T-P0-07 | P0 | 已完成 | 0543842（合并 22f49be） | 附录 I / H23 | 10 个示例文件覆盖 64 变量全过 `docs check`；contracts/privacy.yaml 四道共用规则源；publish-check 7 类清单 + 机械门全过；CK-13 扫描 114 文件零命中；Python 单元 50 项全过 | — |
| T-P0-08 | P0 | 已完成 | P0-GATE | 第 13 节 | 80 个任务 ID 与计划书第 7 节逐一对账（数量 / 顺序 / 状态枚举全一致）；P0 阶段门禁五项产物核对通过（见下方 P0 门禁记录） | — |

## P0 阶段门禁记录（2026-11-14，计划书第 8 节）

| 门禁项 | 结果 |
|---|---|
| 进入条件：用户冻结 v1.1.3；附录 J 全部 21 项检查项勾选 | 通过（T-P0-01，docs/00-freeze-checklist.md） |
| T-P0-01—08 全部完成 | 通过（T-P0-08 为本行） |
| 空测试集可运行 | 通过（`dev test --suite integration/contract` 空层可运行，DoD 允许通过） |
| 目录依赖检查 | 通过（check-deps 17 模块全绿） |
| 契约生成可复现 | 通过（contract check 16 文件逐字节复现） |
| `openchatctl dev check` 与 CK 基线可运行 | 通过（13 阶段全绿，CK-01—CK-14 全部有真实校验器） |
| 退出条件：规格核对表 / 契约源与只读生成物 / 迁移基线 / CLI 与 CK 基线 / 进度表齐备 | 通过（五项齐备） |
| 无任何业务伪实现 | 通过（白名单 0 路由，无聊天 / 好友 / 群聊 / 动态代码） |
| 五项产物：可运行版本 / 自动化测试 / 接口文档 / 已知问题清单 / 验收结果 | 通过（server 骨架可构建运行；Python 50 + Kotlin 37 + 契约 23 测试；docs/api 生成物；known-issues KI-001；本表） |
| T-P1-01 | P1 | 已完成 | f4efd78（合并 9ae3056） | H02 / FR-ACC | M005—M010 迁移 + UuidV7 + server/core 账号领域服务；58 项 Kotlin 测试全过（含枚举 / FK / UUID 格式守卫失效用例）；dev check 13 阶段全绿 | — |
| T-P1-02 | P1 | 已完成 | 540c493（合并随进度分支记录） | FR-ACC-001 / 017 | M011 password_credential + PasswordHasher + PasswordCredentialService + DeviceSessionService；多设备并存 / 单设备撤销隔离 / 刷新轮换不续期 / 弱参数拒绝全部测试通过；dev check 13 阶段全绿 | UsernameTaken 的 API 错误码映射待契约登记 auth 路由（worklog T-P1-02） |
| T-P1-03 | P1 | 已完成 | 见提交（分支 feature/T-P1-03-agent-credential） | H05—H07 | M012 迁移 + AgentCredentialService（签发 / 轮换 / 停用 / 吊销 / 最近使用 / 一键停用）+ CredentialInvalidationBus；Kotlin 86 项全过（含绑定唯一 / 轮换旧值失效 / CFG-30 上限 / H08 拒绝 / 失效传播故障隔离 / 幂等守卫）；dev check 13 阶段全绿 | WS / Webhook 断链接线待 T-P2-06/07（域层失效总线已就绪） |
| T-P1-04 | P1 | 已完成 | 9ef51df（合并 452a5c3） | H04 / H08 | M013 / M014 迁移 + RegistrationService 双通道共用创建路径（等价 / 提权拒绝 / 开关关闭不伤已有账号）+ RegistrationInviteService（原子消费 OCH-2005）+ RegistrationPolicy 配置显式校验；注册域 12 项 Kotlin 测试 + persistence 守卫 14 批次全绿；dev check 13 阶段全绿；D-A-018 | HTTP 路由与错误码映射随 T-P1-07 / T-P2-09 |
| T-P1-05 | P1 | 已完成 | 621e801（合并随进度分支记录） | FR-CON-001—010 / 014 / 015 | M015—M017 迁移 + RelationService / RelationRequestService（五态判定 / 状态互斥 / 幂等 / 方向性屏蔽 / 本地备注 / 跨服 OCH-3003 明确拒绝）；关系域 10 项 Kotlin 测试 + persistence 守卫 17 批次全绿；dev check 13 阶段全绿；D-A-019 | HTTP 路由 / 事件投递随 T-P1-07 / T-P2-09；FR-CON-010 消费域接线随 T-P2；申请过期 TTL 触发策略未登记（D-A-019） |
| T-P1-06 | P1 | 已完成 | 05b34b1（合并随进度分支记录） | FR-CON-004 / 005 / 10.6 / AC-38 | `AccountDiscoveryService` 发现域服务（ID 精确搜索 / 三种邀请表示同源 / server_id+证书指纹校验 / OCH-3003 不降级 / 注销不可发现不可签发）+ `InviteMaterialCodec` strict 白名单编解码（恰五键，二维码不含口令结构性保证）；发现域 5 项 Kotlin 测试 + 全量回归通过；dev check 13 阶段全绿；D-A-020 | HTTP 路由随 T-P1-07 / T-P2-09；连接二维码随 T-P1-07 |
| T-P1-07 | P1 | 已完成 | 见提交（分支 feature/T-P1-07-server-metadata） | FG-01 / CT-01 / AC-38 / 10.5、10.6 | 首条业务路由 `GET /api/server/v1/metadata` 契约登记（CHG-002 additive）+ ServerMetadataService + server-jvm Ktor 启动链（配置装配 / 身份引导 / 手写 DER 自签证书 / 统一三段封装 / OCH-4003 版本门）+ CLI server info / health；dev check 13 阶段全绿；Python 61 + 契约 23 + 故障 8 项、Kotlin jvm 19 + core 5 项全过；D-A-021—024 | 联邦 / 注册开关事件投递随 T-P2-05+；限流与 api_request 中间件随 T-P1-08 |
| T-P1-08 | P1 | 已完成 | 见提交（分支 feature/T-P1-08-audit-idempotency-ratelimit） | 计划书 4.1 / 4.2 / 手册 2.7 / 2.13 | M018（write_idempotency / server_sequence / api_request 两列）+ `server/core/infra` 八个协作类（WritePipeline 8 步 / CallerAuthResolver / 幂等 / 限流 / 审计 / 序号 / 资源保护总线 / 错误码映射）+ server-jvm 装配与 `executeStandardWrite` 胶水；**计划书 4.2 DoD：8 步逐项集成断言**（WritePipelineTest 6 项）；Kotlin 161 + Python 61 + 契约 23 + 故障 8 全过；dev check 13 阶段全绿；D-A-025—029 | 第 7 步不可变事件与 EventDelivery 随 T-P2-05；存储 / 连接数 / 媒体 / 补拉四类资源保护随 T-P5-03；限流状态在进程内存（多实例部署需外置，届时随 T-P5-03 一并评估） |
| T-P1-09 | P1 | 未开始 | — | 附录 G | — | B-002 Android SDK |
| T-P1-10 | P1 | 已完成 | 见提交（分支 feature/T-P1-10-web-console-skeleton） | 规格 C42 / 664 / 1389 / 1499 / 2001 | Vue 3 骨架五页 + `ConsoleRoutes`（/console/ classpath 服务，守卫测试 6 项）；总览等页接已登记 metadata 接口，未登记页面诚实降级；vite build + `:server:jvm:test` + dev check 13 阶段全绿；D-A-030/031 | 账号凭证 / 管理员角色页随 /api/admin/v1 契约登记接入 |
| T-P1-11 | P1 | 已完成 | 1bb57e4（合并 b71be6e） | 规格第 8 节 / H05 / H08 | `PermissionMatrixTest` 9 项全过（整表对齐守卫 / 双通道注册等价 / 伪造作者守卫 / 水平越权 / 凭证越权 / 管理员专属不可达 / 越权写经管线留痕 OCH-3005）；core + jvm 回归全绿；dev check 13 阶段全绿 | 消息 / 动态 / 群 / 举报 / 注销 / 备份矩阵行随对应 T 任务在其测试集覆盖 |

## P1 阶段门禁记录（2026-11-14，计划书第 8 节）

| 门禁项 | 结果 |
|---|---|
| 进入条件：P0 五项产物齐全 | 通过（P0 门禁记录见上） |
| T-P1-01—11 全部完成 | 通过（T-P1-09 缺席，见下行） |
| 测试项：注册双通道 | 通过（T-P1-04 双通道共用创建路径 12 项 + T-P1-11 矩阵第 1 行等价断言） |
| 测试项：凭证绑定 | 通过（T-P1-03 凭证域 21 项：绑定唯一 / 轮换 / 一键停用 / 失效传播） |
| 测试项：关系三组合 | 通过（T-P1-05 三主体组合同一服务序列结果一致 10 项） |
| 测试项：水平越权 | 通过（T-P1-11 H05 越权 / 伪造作者 / 管线留痕断言） |
| 测试项：权限矩阵 | 通过（T-P1-11 整表对齐 + 逐行断言 9 项） |
| AC-19（注册等价 + 风控） | 通过（T-P1-04 等价 + 配额 / 速率 / 邀请原子消费风控闸 fail closed） |
| AC-30（公开资料仅自身维护） | 通过（资料写仅本人 / 绑定 Agent 可达，其他账号凭证拒绝；本地备注 owner 私有 T-P1-05） |
| AC-38（首版无跨服） | 通过（他服标识 OCH-3003 明确拒绝 T-P1-06；元信息联邦未启动机读声明 T-P1-07 + CK-08 + CLI health 校验） |
| AC-01（E2E：选服务器 / 注册登录 / 头像签名 / 换设备恢复） | **阻塞（B-003）**：E2E 判据依赖 Android 客户端（T-P1-09，B-002）与注册 / 登录 / 资料 HTTP 路由（随 T-P2-09 契约登记）；域层能力已全部就绪并有测试证据 |
| AC-02（E2E：凭 ID / 二维码 / 邀请申请好友） | **阻塞（B-003）**：同上——发现 / 关系域已就绪（T-P1-05/06），HTTP 路由随 T-P2-09 |
| AC-22 账号切换隔离部分 | 通过（多服务器 + 账号命名空间隔离随 T-P2-01 本地缓存落地；凭证作用域隔离已由 T-P1-08 幂等作用域 / T-P1-03 绑定唯一证明） |
| 退出条件 | AC-19 / 30 / 38 与五项测试全过；AC-01 / 02 为 E2E 且其依赖面（HTTP 路由、Android）属 P2 任务与 B-002 阻塞范围——按启动包第 6 节「仅在不违反任务依赖与阶段顺序的前提下继续其他可独立完成任务」，登记 B-003 后进入 P2（T-P2-09 完成后复评 AC-01 / 02；Android 依赖待 B-002 解除） |
| 五项产物：可运行版本 / 自动化测试 / 接口文档 / 已知问题清单 / 验收结果 | 通过（server-jvm 可运行含 /console 静态服务；Kotlin 180 + Python 61 + 契约 23 + 故障 8 全过；docs/api 生成物；known-issues 与 blockers 已更新；本表） |
| T-P2-01 | P2 | 已完成 | d0bcdc7（合并 050d964） | FR-MSG-020 / 025 / 004 / 005 / 006 / 012 / FR-CON-010 / FR-GOV-004 | M019 / M020 迁移 + ConversationService / MessageService 域服务；真人↔真人 / 真人↔AI / AI↔AI 走同一路径（域 9 项 + 幂等管线集成测试，共 10 项）；persistence 13 行守卫；dev check 13 阶段全绿；D-A-032—034 | HTTP 路由与契约登记随 T-P2-02 / 09；撤回 / 删除 / 已读 / 引用 / 转发随 T-P2-02 / 03 独立表扩展；事件投递随 T-P2-05 |
| T-P2-02 | P2 | 已完成 | 951948f（合并 34adc5f） | FR-MSG-001 / 005 / 006 / 010 / 012 / 019 / 025、FG-08 / 09、CT-08 / 09 | CHG-003 additive 五条路由登记；M021 迁移 + ReadPositionService / ConversationSyncService / ConversationListReadModel + server-jvm AppRoutes 五端点 + OpaqueCursorCodec（HMAC 游标 OCH-4004）；AppRoutesTest 8 + ReadPositionSyncDomainServiceTest 6 项；dev check 13 阶段全绿；D-A-035—037 | 撤回 / 删除 / 引用 / 转发随 T-P2-03；事件投递随 T-P2-05；Agent CLI conversation / message 命令实现随 CLI 批次；Agent 凭证调用入口随 T-P2-09 |
| T-P2-03 | P2 | 已完成 | 6ace927（合并 ac5510d） | H19 / FR-MSG-011 / 013—017 | M022 独立标记迁移 + MessageLifecycleService（撤回窗口 OCH-4007 / R28 服务端时间、仅自己删除、搜索、引用快照按读者降级、转发服务端复制）+ 四类同步变更流（recall 双方 / self_delete 仅本账号）+ 三条路由契约登记 CHG-004 additive；MessageLifecycleDomainServiceTest 6 项 + 守卫批次更新；dev check 13 阶段全绿；D-A-038—041 | 事件投递随 T-P2-05；语音转写纳入搜索随 P3；AC-07 对等差分复核随 T-P2-09 / 12 |
| T-P2-04 | P2 | 已完成 | 2043cb1（合并 e061c0f） | H06 / 13.8 / 20.3 | SqliteDatabase.writeLock 公平可重入（事务级 + 管线级两层临界区，D-A-042）+ WriteConcurrencyDualControlTest 4 项（并发按序号生效且审计保留全部来源 / 同键并发重放同一结果 / 双控制并存与序号裁决 / 停用后 Agent 拒绝 OCH-2004 真人不受影响）；dev check 13 阶段全绿；D-A-042—043 | 多实例锁与限流状态外置随 T-P5-03；source 全量覆盖检查报告随 T-P5-01 |
| T-P2-05 | P2 | 已完成 | ac99940（合并 f426e34） | 附录 D | M023 迁移（event 每接收账号一行信封字段全集 + 触发器强制不可变 + 唯一守卫、agent_subscription、event_delivery 投递状态机登记）+ EventService / AgentSubscriptionService + 计划书 4.2 第 7 步接线（五类领域写发射 direct_created / created / recalled / self_deleted / read，事件与业务写同事务、游标继承写序号 D-A-044）+ EventDomainServiceTest 8 + AgentSubscriptionServiceTest 3 项 + SchemaConstraintsTest M023 守卫；契约零改动，载荷兼容由 ModelJsonTest 覆盖；core 124 + persistence 49 + jvm + contracts 全绿；dev check 13 阶段全绿；D-A-044—046 | Webhook 签名 / 退避 / 死信推进随 T-P2-06（signature 空串占位、delivery 停留 pending）；WebSocket 断线游标随 T-P2-07（eventsAfter 已就绪）；订阅 HTTP 路由随 T-P2-09 |
| T-P2-06 | P2 | 已完成 | 5b09d4b（合并 21e019c） | 附录 E / H07 / H20 / FG-15 / CT-15 | WebhookDeliveryService 六态状态机（三段式 dispatchDue：持锁选取 / 锁外 POST / 独立事务终态 D-A-049；指数退避 CFG-35 基数、上限 3600s、最大 8 次 D-A-048；死信 requeue 手工补投只对 dead 适用重置预算、同一事件 ID 重发 H20；server_seq 升序；非法目标首投即死信 D-A-050；凭证全停用停止选取 H07）+ WebhookSignature（身份私钥 CFG-04 D-A-047，t=…,v1=… 格式，防重放窗口 300s，篡改 / 超窗 / 坏格式 / 错钥全拒）+ HttpWebhookTransport（CFG-14 强制装配）+ 后台投递循环；WebhookDeliveryServiceTest 8 项 + OchRuntimeConfigTest 扩展；CHG-005 additive 契约登记；core 132 + jvm 36 + persistence 49 + contracts 7 全绿；dev check 13 阶段全绿；D-A-047—051 | 投递状态事件随 T-P2-08（KI-003）；event subscribe / replay CLI 与 HTTP 路由随 T-P2-09（KI-005）；mock-agent HTTPS 端点随 T-P2-10（KI-004） |
| T-P2-07 | P2 | 已完成 | 见提交（分支 feature/T-P2-07-ws-event-channel） | FG-16 / CT-16 / H20 / 7.8 | `WsConnectionRegistry`（CFG-33 超限 OCH-5003 拒新不踢已有 + H07 失效总线立即断链）+ `AgentEventPullService`（游标幂等补拉 / CFG-19 缺省与超限 OCH-5005 不静默截断）+ `EventEnvelopeWire`（Webhook / WS 同一信封序列化 H20）+ server-jvm `/ws/agent/v1` 路由（Bearer Agent 凭证认证 4401/4403、实时推送连接级游标轮询 at-least-once D-A-053、pull 控制帧 + pull_complete、协议错误 4400、CFG-33 超限 4429、吊销断链 4403）+ Main 装配 CFG-16 ping/pong + OchRuntimeConfig CFG-16/19/33 必填校验；AgentWebSocketRoutesTest 9 + AgentWebSocketGatewayTest 8 项；CHG-006 additive 契约登记；core 141 + jvm 45 + persistence 49 + contracts 7 全绿；dev check 13 阶段全绿；D-A-052—053 | 投递状态事件随 T-P2-08（KI-003）；event subscribe / replay CLI 与订阅 HTTP 路由随 T-P2-09（KI-005）；mock-agent HTTPS 端点随 T-P2-10（KI-004）；多实例 WS 轮询随 T-P5-03 评估 |
| T-P2-08 | P2 | 已完成 | 见提交（分支 feature/T-P2-08-cross-channel-dedup） | H20 | `CrossChannelDeliveryPolicy`（D-A-054：投递行只服务 Webhook 通道、WS 连接驱动直读 event 表无永久 pending 死行、event_types 过滤清单只收窄 Webhook 面、同时启用双通道全量投递接收方按 event_id 去重）+ WebhookDeliveryService 死信 / 补投转换同事务发射 agent.webhook_status_changed（D-A-055 最小发射面 + 同源豁免防自指循环）；CrossChannelDeliveryPolicyTest 6 项 + EventDomainServiceTest 对齐；core 146 + jvm 45 + persistence 49 + contracts 7 全绿；dev check 13 阶段两次全绿；CHG-007 additive；D-A-054—055 | agent.offline / agent.recovered 待生产者任务（KI-003 收窄）；event_delivery 查询路由随 T-P2-09 |
| T-P2-09 | P2 | 已完成 | 见提交（分支 feature/T-P2-09-agent-rest） | 12.2 节 | CHG-008 additive 13 条 /api/agent/v1 路由（会话消息 8 条与 App 共用 conversationMessageV1 同一实现 R06/手册 2.12；Webhook 订阅 / 投递 / 补投 4 条 KI-005 接线：创建侧 https + CK-04 封闭清单 OCH-1007 双守卫 D-A-050、补投只对本人 dead 行 D-A-048/H20；usage 审计只读面 D-A-057）+ agentOnly 解析器双管线 D-A-056 + OCH-4010 映射补登；AgentRoutesTest 6 + core 149 全绿；契约 46 文件逐字节复现；CK-07 13 条路由文档；dev check 13 阶段全绿；D-A-056—057 | openchatctl 业务命令实现无 P2 归属（KI-005 收窄）；注册 / 登录 / 资料路由无归属任务（B-003 复评补记） |
| T-P2-10 | P2 | 已完成 | 见提交（分支 feature/T-P2-10-mock-agent-loop） | AC-03 | tools/mock-agent 独立模拟 Agent（只经开放 HTTP / WS 接口，零 server 内部依赖）：AgentLoop（event_id 去重 H20 / 自回环守卫 / 回复幂等键 reply-<event_id>）+ CallbackServer（JDK HttpsServer TLS 回调，证书注入不放宽校验）+ WsChannel + Main READY 同步点失败非零退出；MockAgentLoopE2ETest 真实外部进程 java -jar 全链路（真人 App 面发送 → Webhook HTTPS + WS 双通道独立投递 → 去重只回复一次 → source=agent 落历史 → 投递行 confirmed）；D-A-058 装配抽取验收面=生产面 + D-A-059 回调证书 SAN（KI-004 解决）+ D-A-060 事件序号锚点修正（M023 唯一索引既有缺陷）+ Bearer 前缀剥离；mock-agent 8 + core 149 + jvm 52 + persistence 49 + contracts 7 全绿；契约零改动；dev check 13 阶段全绿 | — |
| T-P2-11 | P2 | 未开始 | — | 附录 G | — | B-002 Android SDK（T-P2-12 时复评仍缺，维持阻塞） |
| T-P2-12 | P2 | 已完成 | 见提交（分支 feature/T-P2-12-contract-tests） | CT-08/09/15/16/21 | OpenInterfaceContractTest 6 项（版本门两面 OCH-4003 / 未知字段前向兼容 + OCH-1001 / 五类错误统一三段封装 + 错误码字典单点 HTTP 映射 / 双通道同一性 event_id·type·version·cursor 完全一致 H20 / CT-21 能力对等差分成功响应·历史读·错误码一致）；契约零改动；dev check 13 阶段全绿 | AC-15 完整版本兼容层随 T-P5-02 |
| T-P3-01 | P3 | 已完成 | 见提交（分支 feature/T-P3-01-media-module） | M024 / FR-MED-001 / 004 / 005 / FG-11 / CT-11 | M024 迁移 + MediaService / MediaInspector（两步上传实测校验 / 魔数复核 / SHA-256 固化 / 同字节幂等 / 所有者实时鉴权 / 授权撤销）+ MediaRoutes 双入口共用实现 + MediaServiceTest 6 + MediaRoutesTest 4 + MediaInspectorTest 2 + SchemaConstraintsTest M024 守卫；dev check 13 阶段全绿；CHG-009 additive；D-A-061 | 媒体内容整体读入内存（20 MB 内可接受，流式直通随 T-P5-03）；缩略图随图片处理任务；AC-04/17 Agent 授权读取 E2E 随 T-P3-05 |
| T-P3-02 | P3 | 未开始 | — | AC-14 | — | B-002 Android SDK |
| T-P3-03 | P3 | 未开始 | — | FR-AUD-001 | — | B-002 Android SDK |
| T-P3-04 | P3 | 已完成 | 见提交（分支 feature/T-P3-04-transcription-adapter） | FR-AUD-001 / 004 / 005 / 006 / 附录 E / 规格 13.3 | CHG-010 additive 契约登记（四个转写 schema def + MediaAssetView 可选 transcription 段 + 既有两事件补 payload_ref，事件清单零新增）；M025 迁移 + adapters/media-asr SPI / 模拟适配器 / Registry（D-A-064 模块布局）+ TranscriptionService（同事务入队 / 三段式推进 / 失败不破坏原媒体 D-A-062 / 事件语义 D-A-063）+ TranscriptionServiceTest 8 + MediaRoutesTest 转写用例 + OchRuntimeConfigTest CFG-13 + SchemaConstraintsTest M025 守卫；dev check 13 阶段全绿；check-deps 矩阵补合法路径 core → 外部适配器 | 转写文本纳入搜索随 T-P3-05；真实转写服务适配器随接入登记 Registry；AC-05 E2E 维持 B-002 |
| T-P3-05 | P3 | 已完成 | 见提交（分支 feature/T-P3-05-agent-media-messages） | FR-MED-006 / FR-MED-004 / 005 / FR-AUD-004 / 规格 211 行 / 附录 F / AC-04 / AC-17 / CT-21 | CHG-011 additive 契约登记（MessageMediaRefView / SendMessageRequest 三选一 / MessageCreatedPayload 补 payload_ref / OCH-4008，事件与路由清单零新增）；M026 迁移（message 表类型扩展官方表重建 + message_media_ref 引用行）+ 迁移运行器 foreign_keys=OFF / foreign_key_check 全库复核 D-A-069 + MessageService.sendMedia（三重媒体守卫 / 类型派生 / 引用行事件同事务）+ MediaService 引用派生授权 D-A-067（元数据 / 内容 / 转写状态同口径实时判定）+ delete 被引用 OCH-4008 + 搜索覆盖已转写语音 FR-AUD-004 + 转写接收面按引用派生 + mock-agent 媒体闭环（受控读取 + SHA-256 核对）+ MessageMediaDomainTest 7 + AppRoutesTest 3 + AgentRoutesTest 2 + SchemaConstraintsTest M026 + MockAgentLoopE2ETest 媒体场景（AC-04 API 侧）；dev check 13 阶段全绿；D-A-065—070 | 多图消息（position>0）随对应任务 additive 扩展；媒体 + 附言组合消息随对应任务登记；B-003 已裁决（D-A-070），注册 / 登录 / 资料路由登记批次随首个依赖任务落 |
| T-P3-06 | P3 | 已完成 | 见提交（分支 feature/T-P3-06-media-exception-tests） | 计划书 7.4 媒体异常 / FR-MED-004 / 005 / 手册 2.4 | `server/jvm` MediaExceptionTest 3 项全链路异常矩阵：大图双路径（声明超限受理前预检 OCH-5002/413 不落行；实测超限流式封顶不留文件，pending 保留按声明字节重传成功）+ 损坏文件（PNG 签名合法 IHDR 残缺 OCH-1006/415 清理不留孤儿、正确路径重开资源重传）+ 伪造类型（声明 png 实为 jpeg OCH-1006）+ 上传中断（实测少于声明 OCH-1007/422、pending 可轮询、补齐重传成功、完成后异字节 OCH-4001/409、不存在媒体 OCH-3001）+ 越权访问（非所有者元数据/内容/删除三动词全 OCH-3001/403 与不存在同形——错误模板 UUID 归一化后逐字节一致，未授权删除零状态变更）+ 逐场景残留双计数清点（originals 文件 ↔ available 行一一对应，pending 行属可重试任务状态 D-A-071）；契约零改动（错误码与路由全部既有登记）；jvm 73 项全过；dev check 13 阶段全绿 | — |

## P3 阶段门禁记录（2026-11-14，计划书第 8 节）

| 门禁项 | 结果 |
|---|---|
| 进入条件：P2 门禁通过 | 通过（P2 门禁记录见上） |
| T-P3-01—06 全部完成 | 通过（T-P3-02 / 03 缺席，见下行） |
| T-P3-02 / T-P3-03 缺席说明 | B-002 Android SDK 缺失（T-P3-01 收尾复评：ANDROID_HOME 空、无 SDK 目录、toolchain 无缓存版本）——客户端图片 / 语音链路与 AC-14 纯 Android 判据随之跳过，解除后补做，T-P8-03 全量回归兜底（先例同 T-P1-09 / T-P2-11）；JVM 面门禁不受阻塞 |
| 测试项：媒体异常 | 通过（T-P3-06 MediaExceptionTest 3 项五类异常矩阵：大图 / 损坏 / 伪造 / 中断 / 越权全部稳定错误码 + 逐场景残留双计数清点 D-A-071） |
| 测试项：权限降级 | 通过（T-P3-06 越权三动词同形 OCH-3001 不暴露存在性 + T-P1-11 权限矩阵 9 项整表对齐） |
| 测试项：转写失败 | 通过（T-P3-04 TranscriptionServiceTest 8 项：适配器异常故障隔离收敛失败终态、失败不破坏原媒体 FR-AUD-005、stranded 行直接终止） |
| 测试项：Agent 媒体对等 | 通过（T-P3-05 AgentRoutesTest CT-21 媒体差分 + MockAgentLoopE2ETest 媒体场景真实外部进程闭环） |
| AC-17（Agent 受控媒体访问与校验值核对） | 通过（T-P3-05 引用派生授权 D-A-067 + mock-agent 受控读取 SHA-256 逐字节核对 + CT-21 差分） |
| AC-04（图文动态 / 媒体收发 E2E） | 通过（API 侧等价复评，D-A-070 用户裁决口径：MockAgentLoopE2ETest 真实外部进程两步上传 → 媒体消息事件 → 受控读取 → 校验值核对；Android 侧随 B-002，AC 条文一字不改不放宽） |
| AC-05（语音消息与转写） | 服务端面通过（T-P3-04 转写状态机附录 E 五态 + D-A-063 事件语义 + 元数据 transcription 段轮询；客户端录音 / 播放随 B-002） |
| AC-14（媒体生命周期纯 Android 判据） | 缺席维持 B-002（先例同 T-P2-11，解除后补做，T-P8-03 全量回归兜底） |
| 退出条件 | 媒体模块五项产物齐备：可运行版本（server-jvm + mock-agent jar）/ 自动化测试（jvm 73 + Python 61 + 契约 23 + 故障 8）/ 接口文档（docs/api 生成物齐备）/ 已知问题清单（known-issues 登记）/ 验收结果（本表）——通过，进入 P4 |
| T-P4-01 | P4 | 已完成 | 见提交（分支 feature/T-P4-01-moment-module） | M027 / FR-MOM-001—016 / 附录 11 / 计划书 7.5 | M027 迁移六表一次建齐（moment / moment_audience / moment_media / moment_comment / moment_like / moment_draft，受众快照版本可追溯历史行永不删除、哨兵行保 FK 完整 D-A-072）+ MomentService / MomentInteractionService（空动态禁止 OCH-1007、CFG-36 / 37 边界 2000 字 / 9 图显式拒绝、图片引用仅限作者自有 available 图片 D-A-073、受众守卫 OCH-1003 / OCH-3003、修改受众新版本快照 + 最新版本唯一鉴权 H18、删除仅限作者、个人空间倒序按观察者鉴权、草稿 upsert、点赞唯一约束 OCH-4001、互动继承受众 OCH-3002、关系解除 / 屏蔽立即失效实时判定 FR-MOM-014A）+ 七类既有登记事件发射接收面取可见全集；OchRuntimeConfig 接线 OCH_CONTENT_MAX_MOMENT_CHARS / IMAGES；MomentDomainTest 10 + SchemaConstraintsTest M027 守卫 + 迁移三测试顺延全过；契约零改动 57 文件逐字节复现；dev check 13 阶段全绿；D-A-072—073 | HTTP 路由与契约登记随 T-P4-02 / 03 / 04；动态转发不进入已确认范围 FR-MOM-010；举报入口随对应治理任务 |
| T-P4-02 | P4 | 已完成 | 见提交（分支 feature/T-P4-02-moment-routes） | FR-MOM-001—009 / 012—014 / 014A / 016 / FG-13 / CT-13 / H18 / 附录 11 / 附录 F | CHG-012 additive 契约登记（moment.schema.json 八 def + openapi.app.v1.yaml 九条路径 + routes.allowlist 九条 additive，事件类型与错误码清单零新增）+ `MomentRoutes` 九条 App 面路由（发布三形态缺省全部联系人 / 详情逐次鉴权同形 404 OCH-3002 / PATCH 受众新版本快照重新鉴权 H18 幂等不产生空版本 / 删除仅作者幂等 / 草稿单行 upsert data 可空 / 动态流与个人空间 keyset 游标分页）+ listFeed 域方法 + CFG-43（OCH_PAGINATION_MOMENT_DEFAULT_LIMIT 缺省回落 CFG-39 启动日志记回落）接线 + 复合 keyset 谓词（时间 + ID 决胜同毫秒不漏项 D-A-074）+ MomentRoutesTest 9 项 + MomentDomainTest keyset 决胜补项；契约 65 文件逐字节复现；core + persistence + jvm + contracts 全绿；dev check 13 阶段全绿；D-A-074 | 受众可含任意账号类型（账号类型不参与过滤 FR-MOM-016，域层 T-P4-01 判定）；互动（点赞 / 评论）HTTP 面随 T-P4-04；Agent 动态面随 T-P4-05；CT-13 / CT-14 独立契约测试集随 T-P4-07 |
| T-P4-03 | P4 | 已完成 | 见提交（分支 feature/T-P4-03-audience-auth-middleware） | H18 / AC-06 / FR-MOM-013 / 014 / 014A / 015 | `MomentService.requireViewable` 统一守卫入口（详情 / 互动 / 媒体五面逐次校验收敛单点，不可见 / 不存在 / 已删除同形 OCH-3002）+ `canViewMedia` 动态图片受众派生授权（最新快照 + 关系实时判定，受众修改 / 关系解除 / 动态删除立即失效）+ MediaService 读守卫扩展动态受众派生面（装配期回接 D-A-075，未接线且被动态引用显式失败不静默降级）+ Main 装配回接；MomentAccessGuardTest 4 项 + MomentRoutesTest 补 HTTP 全链路 1 项（受众经媒体路由读取动态图片 200 + SHA-256 头、非受众直接资源 ID 同形 OCH-3001、收窄立即失效）；契约零改动；全模块测试绿；dev check 13 阶段全绿；D-A-075 | 点赞 / 评论 HTTP 面随 T-P4-04；Agent 动态面随 T-P4-05；CT-13 / CT-14 随 T-P4-07 |
| T-P4-04 | P4 | 已完成 | 99c0304（合并 b186720） | FG-14 / CT-14 / FR-MOM-007 / 010 / 011 / 013 / 015 / H18 / 附录 11 | CHG-013 additive 契约登记（moment.schema.json 四 def MomentLikeRequest / MomentLikeView / MomentCommentRequest / MomentCommentView，附录 11 字段集 source 受 CFG-34 门控；openapi 四条路径 /api/app/v1/interactions/*；allowlist 四条 additive；事件与错误码清单零新增）+ `MomentInteractionRoutes` 四条写路由全走标准写管线（点赞回执 / 取消点赞 data null 语义两清 / 评论回执 / 删除自己评论 data null）+ Main 装配回接（互动守卫经 requireViewable 单点，事件接收面 = 事件时点可见账号全集）；MomentInteractionRoutesTest 4 项（重复点赞与未点赞取消 OCH-4001、幂等重放、非受众同形 OCH-3002、删除评论只限本人 OCH-3001、软删除行保留原文审计、受众收窄立即失效、事件接收面恰可见全集不泄漏）；契约 69 文件逐字节复现；core+persistence+jvm+contracts 全绿；dev check 13 阶段全绿；docs/api 四条条目 CK-07/CK-10 齐；D-A-076 | 读接口（评论 / 点赞列表）随 T-P4-06 additive；Agent 互动面随 T-P4-05；CT-14 独立契约测试集随 T-P4-07 |
| T-P4-05 | P4 | 已完成 | 见提交（分支 feature/T-P4-05-agent-moment-api） | FR-MOM-001 / 011 / 016 / AC-09 / CT-21 / R06 / 手册 2.12 | CHG-014 additive 契约登记（openapi.agent.v1.yaml 13 条路径：动态九条 + 互动四条，security 全 agentCredential；allowlist 13 条 additive；schema def / 事件类型 / 错误码清单零新增全复用既有字典）+ server/jvm 双入口复用同一实现（momentAgentV1 / momentInteractionAgentV1 调既有 momentV1 / momentInteractionV1，agentPipeline / agentOnly 解析器 OCH-2001 D-A-056 先例）+ Main 装配回接（作者归属恒取凭证绑定账号 AC-09，source=agent 同 CFG-34 门控）；MomentAgentRoutesTest 4 项（设备会话 OCH-2001、CT-21 两面 data 逐字段一致差分、Agent 驱动互动 FR-MOM-011、受众收窄立即失效两面同形、动态流 / 个人空间逐观察者分化、草稿镜像）；契约 65→69 文件逐字节复现；core+persistence+jvm+contracts 全绿；dev check 13 阶段全绿；D-A-077 | 举报面与动态转发保守不实现随对应治理任务（任务名「举报」如实记录，FR-MOM-010 维持不进入已确认范围）；CT-13 / CT-14 独立契约测试集随 T-P4-07 |
| T-P4-06 | P4 | 未开始 | — | 附录 G | — | B-002 Android SDK |
| T-P4-07 | P4 | 已完成 | 0b0995f（合并 b293bfc） | CT-13 / CT-14 | `MomentInterfaceContractTest` 6 项独立契约测试集（双入口装配=生产装配形态）：发布幂等 R10 同键重放同一 moment_id + moment.created 接收面恰可见全集每账号恰一行信封；发布三形态 media 升序缺省受众全部联系人 + 两面读详情 data 逐字段一致 CT-21 读差分；关系解除 / 屏蔽后历史动态立即失效（两面同形 OCH-3002 + 动态流排除 + 互动拒绝 + 解除屏蔽实时恢复，计划书 7.5 DoD / FR-MOM-014A）；互动事件接收面恰可见全集不泄漏 + 点赞取消点赞独立端点语义两清 + 写幂等重放同一回执；CFG-34 两态不漂移（source 可空但审计 / 幂等 / 错误码一条不少）；CT-21 差分统一三段封装恒在场 + 非受众与不存在同形 404 AC-06；契约零改动 69 文件逐字节复现；jvm 79 项 + core + persistence + contracts 全绿；dev check 13 阶段全绿 | — |

## P4 阶段门禁记录（计划书第 8 节；补记于 P5 期间，见下「补记说明」）

| 门禁项 | 结果 |
|---|---|
| 进入条件：P3 门禁通过 | 通过（P3 门禁记录见上：媒体模块五项产物齐备，AC-04 / 05 / 17 通过、AC-14 缺席维持 B-002） |
| T-P4-01—07 全部完成 | 通过（T-P4-06 缺席，见下行） |
| T-P4-06 缺席说明 | **B-002 Android SDK 缺失**（T-P4-06 开工前复评：`ANDROID_HOME` 仍为空、无 `sdkmanager` / `adb`、无 SDK 目录、`D:\work\toolchain` 无 SDK 缓存——按用户 2026-11-14 裁决「只在 T-P4-06 或 T-P7-02 开工前复评一次」维持阻塞，未自行下载安装）。T-P4-06 是纯客户端 Compose 页面任务（发布动态页 / 动态流 / 详情 / 个人空间 / 六态与草稿恢复），服务端面（M027 六表 + 五类动态路由 + 互动路由 + 受众鉴权 + 草稿 upsert）已由 T-P4-01—05 / 07 全部落地并测试，客户端页面在 B-002 解除后补做，不阻塞 JVM 面门禁（先例同 T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03）。AC-06「重启仍在」的客户端重启部分由 T-P8-03 全量回归兜底 |
| 测试项：受众越权 | 通过（T-P4-03 `requireViewable` 统一守卫单点：详情 / 互动 / 媒体五面逐次校验，不可见 / 不存在 / 已删除同形 OCH-3002——MomentAccessGuardTest 4 项；T-P4-07 MomentInterfaceContractTest「identical violation maps to identical code and status on both faces」证明非受众与不存在同形 404 且三段封装恒在场） |
| 测试项：受众变更重鉴权 | 通过（T-P4-01 修改受众写新版本快照 + 最新版本为唯一鉴权依据 H18——MomentDomainTest「audience snapshots are versioned traceable and re auth uses latest」；T-P4-02 HTTP 面 PATCH 受众后按新快照重新鉴权且幂等不产生空版本——MomentRoutesTest「audience update reauths by new snapshot increments version and is idempotent」；MomentAccessGuardTest「canViewMedia derives from moment visibility and revokes immediately on audience change」+ MomentAgentRoutesTest「agent audience narrowing revokes immediately」两面同形） |
| 测试项：关系解除失效 | 通过（T-P4-01 域层实时判定无缓存 FR-MOM-014A——MomentDomainTest「relation dissolution or block revokes visibility immediately」；T-P4-02 / 03 动态流排除 + 媒体派生授权立即失效；T-P4-07 独立契约测试集「relation dissolve and block invalidate historical moments immediately on both faces」= 两面同形 OCH-3002 + 动态流排除 + 互动拒绝 + 解除屏蔽实时恢复） |
| 测试项：草稿恢复 | 通过（T-P4-01 域层草稿 upsert / 恢复 / 清除 + 内容守卫——MomentDomainTest「draft upsert recover and clear with content guard」；T-P4-02 / 03 HTTP 面单行 upsert、无草稿 data 为 JSON null——MomentRoutesTest「draft upsert restore and clear with null data when absent」；T-P4-05 Agent 面镜像——MomentAgentRoutesTest「agent draft upsert restore and clear mirror app face」。**客户端重启后草稿恢复（T-P4-06）缺席**，保留为 B-002 依赖项） |
| AC-06（图文动态选受众，重启仍在，非受众直接资源 ID 也不可读） | **服务端面通过**（T-P4-02 受众三态发布 + 默认全部联系人；T-P4-03 非受众以直接媒体资源 ID 读取返回同形 OCH-3001，MomentRoutesTest「moment image content readable by audience via media routes and revoked immediately」200 + SHA-256 头 vs 同形拒绝；T-P4-07 契约面同形 404）。「重启仍在」的客户端侧判据随 T-P4-06（B-002）与 T-P8-03 全量回归，AC 条文一字不改、不放宽 |
| AC-09（Agent 发布绑定账号图文动态，作者归属明确） | 通过（T-P4-05：作者归属恒取凭证绑定账号、两面读同一 View 逐字段一致——MomentAgentRoutesTest；CT-21 差分与 source 受 CFG-34 门控不漂移——T-P4-07） |
| AC-10（任何凭证不得改他号资料 / 冒用 / 读无关会话） | P4 面通过（越权写 / 伪造作者 / 读无关资源在动态面由 T-P4-03 / 04 / 05 / 07 断言：非受众同形拒绝、非作者修改受众拒绝、删除仅限作者、事件接收面不泄漏；基础面 T-P1-11 PermissionMatrixTest 9 项）。**全量 SEC-001—023 逐项断言随 T-P5-09 落地**（计划书把 AC-10 的第二个责任任务列为 T-P5-09） |
| 退出条件 | 计划书 P4 退出条件要求 AC-06 / 09 / 10 通过：AC-09 全量通过、AC-06 服务端面通过（客户端重启判据随 T-P4-06 / B-002）、AC-10 基础面与动态面通过（全量随 T-P5-09）——四项测试项全部通过，五项产物齐备，**门禁通过，进入 P5** |
| 五项产物：可运行版本 / 自动化测试 / 接口文档 / 已知问题清单 / 验收结果 | 通过（可运行版本：server-jvm 含 26 条动态 / 互动路由（App 13 + Agent 13）+ mock-agent jar；自动化测试：core MomentDomainTest 12 + MomentAccessGuardTest 4、jvm MomentRoutesTest 10 + MomentInteractionRoutesTest 4 + MomentAgentRoutesTest 4 + MomentInterfaceContractTest 6 = 动态面 40 项 + persistence SchemaConstraintsTest M027 守卫批次、全模块回归绿；接口文档：docs/api/routes 26 份动态 / 互动路由文档 + moment.schema.json 13 个 def，CK-07 / CK-10 齐；已知问题清单：KI-001（B-002 Android）持续在册，无新增未登记问题；验收结果：本表） |
| **补记说明** | 本门禁记录为**补记**：P4 六个任务（T-P4-01 / 02 / 03 / 04 / 05 / 07，T-P4-06 因 B-002 缺席）已在 P5 期间全部完成并逐项提交，但当时只更新了任务行、漏写阶段门禁表。按计划书第 8 节「缺任一项不得视为该阶段完成，不得进入下一阶段」纪律与用户 2026-11-14 全局裁决第 7 条，本轮补齐门禁记录后才继续 P5 后续任务（T-P5-08 起）。门禁内容全部依据既有的真实测试产物与提交证据回填，未新增任何未执行的测试，未修改任何 AC / CT 判据 |

## P5 阶段门禁记录（2026-11-15，计划书第 8 节）

| 门禁项 | 结果 |
|---|---|
| 进入条件：P4 门禁通过 | 通过（P4 门禁记录见上，45ac982 补记；AC-06 / 09 / 10 分层登记） |
| T-P5-01—09 全部完成 | 通过（T-P5-07 缺席，见下行） |
| T-P5-07 缺席说明 | **B-002 Android SDK 缺失**（用户 2026-11-14 裁决：只在 T-P4-06 或 T-P7-02 开工前复评一次，本阶段不重复复评）。T-P5-07「主题系统 AC-25」是纯客户端 Compose 任务，服务端面无对应交付物；Android 侧任务解除 B-002 后补做，不阻塞 JVM 面门禁（先例同 T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03 / T-P4-06）。AC-25 客户端判据随 T-P7-02 / T-P8-03 全量回归复评 |
| 测试项：版本兼容（AC-15） | 通过（T-P5-02 VersionCompatibilityTest 5 项：冻结旧读取面解码当前完整响应无损 / 事件侧旧 Agent 13 必填信封 + additive 注入两代一致 / 规格 10.4 未知类型安全降级 / 旧式最小请求两面受理 / v0·v9 OCH-4003 可理解拒绝；D-A-080） |
| 测试项：资源保护（H11） | 通过（T-P5-03 ResourceProtectionTest 6 项：速率 / 媒体大小 / 存储 / WS 连接 / WS 补拉五类触发源全部接线并落 `error.resource_protection_triggered` 事件行 + meta.rate_limit 全量回填 + H11 真人—AI 阈值一致无分档；多实例外置评估 D-A-081） |
| 测试项：故障隔离 | 通过（T-P5-04 FaultIsolationTest 3 项：挂死回调端点 CFG-14 内收敛失败且不阻塞同轮健康账号 / 持续 5xx 按退避 7 轮 retrying 第 8 轮 dead 恰 8 次 / WS 双连接 B 吊销断链 4403 隔离在自身协程） |
| 测试项：安全测试（SEC-001—023 逐项有断言） | 通过（T-P5-09 双层落位：行为断言 `SecurityTest` 14 + `SecurityDomainTest` 2；可追溯性 `docs/security/sec-coverage.md` 23 条逐条映射 + `tests/security/test_sec_coverage.py` 5 项机械化守卫。23 条全部落在「有效断言」或「外部依赖缺席」二选一，缺席项逐条点名 T-P1-09 / T-P6-07 / T-P6-09 / T-P8-05 / T-P8-06，无一条写成通过；D-A-089—092） |
| AC-08（受控媒体访问与撤销） | 通过（T-P3-01 / 03 / 05 / 06 + T-P5-09 SEC-005 用例：非所有者读元数据 / 内容同形 OCH-3001、动态受众派生授权、撤销后同形拒绝；媒体异常矩阵 T-P3-06） |
| AC-13（未来版本可选字段不导致旧客户端崩溃） | 通过（T-P5-02 冻结旧读取面 + tests/contract additive 守卫 + T-P2-12 未知字段用例；完整版本兼容文档 T-P5-05 `docs/version-migration.md`） |
| AC-25（主题系统） | 缺席维持 B-002（纯客户端判据，T-P5-07 未开工；随 T-P7-02 / T-P8-03 复评，AC 条文一字不改） |
| AC-31（无隐私推断 / 无记忆库） | 通过（T-P5-05 `docs/api/index.md` 契约面声明无人格记忆库 / 日志不作记忆；T-P5-06 平台行为边界节「不解析情绪、不自动下线注销」；T-P5-08 SEC-010 同口径推送载荷不含正文） |
| AC-40（推荐提示词仅文档交付） | 通过（T-P5-06 `docs/agent-guide.md` 文档头「接入建议非平台规则」+ 附录 K.2 六句逐字 diff VERBATIM MATCH=True + `tests/unit/test_agent_guide.py` 6 项守卫） |
| AC-39 阈值一致性部分 | 通过（H11 面：T-P5-03 ResourceProtectionTest「真人与 AI 阈值完全一致」+ T-P5-09 SEC-022 用例「真人与 AI 同速率阈值同错误码」；AC-39 其余部分属治理与群聊面，随 P6） |
| 退出条件 | AC-08 / 13 / 31 / 40 通过、AC-25 缺席（B-002）、AC-39 阈值一致性部分通过、四项测试项全过——按计划书第 8 节 **门禁通过，进入 P6** |
| 五项产物：可运行版本 / 自动化测试 / 接口文档 / 已知问题清单 / 验收结果 | 通过（可运行版本：server-jvm + mock-agent jar + `adapters/push` 三态降级；自动化测试：core + jvm 97 + persistence + contracts + Python 77 unit + 23 契约 + 8 故障 + 5 安全全绿；接口文档：docs/api 58 路由 + `docs/api/index.md` / `events-guide.md` / `error-codes.md` / `self-registration-guide.md` / `version-migration.md` / `agent-guide.md`；已知问题清单：KI-001 / 003 / 005 / 006 在册，B-002 维持；验收结果：本表） |

| T-P5-01 | P5 | 已完成 | a2fd83f（合并 develop） | H06 / H07 | 覆盖检查报告 docs/coverage/source-coverage.md（判定口径 / 逐表结果 / 豁免理由 / H07 断链面 / 复现方式）+ SourceCoverageCheckTest 4 项（三分类封闭守卫：实际表恰等于写表 ∪ 仅 source 写表 ∪ 豁免表且两两不交；14 张写表 source + credential_id 双列在场；event 信封副本 source 在场凭证列按冻结契约豁免 D-A-078；source CHECK 白名单守卫失效用例四坏值全拒；全部写表 source NOT NULL）+ OneClickDisableE2ETest（真实 HTTP + WS + Webhook 全装配：停用后 WS 立即 4403 / dispatchDue 返回 0 / 停用凭证真实路由 OCH-2004 / 写停并发恰一种结局已完成不回滚 D-A-079 / 真人不受影响 / 审计行 source + credential_id 全非空且无 OCH-2004 审计行）；契约零改动；persistence 4 + jvm 1 项全过；dev check 13 阶段全绿；D-A-078 / D-A-079 | 多实例限流 / 写锁外置随 T-P5-03；客户端来源展示随客户端任务（B-002） |
| T-P5-02 | P5 | 已完成 | 00a864c（合并 develop） | AC-15 | VersionCompatibilityTest 5 项接收侧旧读取面验收（App + Agent + 媒体双入口生产装配）：冻结旧读取面（仅契约 required 字段集，D-A-080 保守下界）解码当前完整响应（media / source / credential_id / quoted / quote_summary / forward 全在场）无损 + 事件侧旧 Agent 13 必填信封解码（payload 含 media 引用段 + 未来 additive 注入附录 D 开式载荷两代读取面一致 + 信封本体维持 D-A-078 闭集）+ 规格 10.4 未知类型安全降级（poll / poll.created 注入两代读取面成功，接收侧行为面 = mock-agent Decision.Ignore）+ 旧式最小请求两面受理 + 退役 / 未知主版本 v0 / v9 两面 OCH-4003 可理解拒绝；契约零改动；全模块测试绿；dev check 13 阶段全绿；D-A-080 | 完整版本兼容文档（12.4 契约信息 / 迁移指南）随 T-P5-05 |
| T-P5-03 | P5 | 已完成 | 见提交（分支 feature/T-P5-03-resource-protection） | H11 | 资源保护五类触发源全部接线（手册 2.10 不静默丢弃）：`ResourceProtectionEventWriter` 订阅共享保护总线写 `error.resource_protection_triggered` 事件行（接收账号 = 被限流账号）——速率（管线第 4 步）/ 媒体大小与存储（管线第 8 步领域异常携带登记限额）/ WS 连接数与补拉（WS 面认证后）+ meta.rate_limit 全量回填（管线拒绝与读面 413 统一）；`MediaTooLargeException` / `MediaStorageLimitException` 携带 CFG-11 / CFG-32 登记限额；`ResourceProtectionTest` 6 项（速率 429 + 退避 + 回填 + 事件恰一行 / H11 真人—AI 阈值一致无分档 / 媒体—存储触发回填 / WS 连接 4429 前先落事件 / WS 补拉错误帧前先落事件）；多实例锁与限流状态外置评估完成：维持单实例进程内 / 库级实现（D-A-081，T-P1-08 / T-P2-04 遗留清偿）；传输层认证前预检触发不落事件行（D-A-026 同口径）与 retryable 按冻结契约封闭清单（D-A-082）；契约零改动；dev check 13 阶段全绿 | — |
| T-P5-04 | P5 | 已完成 | 见提交（分支 feature/T-P5-04-fault-isolation） | 故障隔离 | FaultIsolationTest 3 项（真实 HTTPS 端点 + CFG-14 超时 + 真实 WS 路由）：挂死 Agent 回调端点永不响应在 CFG-14（400ms 实测）内收敛失败且同轮健康账号 confirmed 不阻塞（DoD「一个 Agent 挂死不阻塞其他账号事件」）+ 持续 5xx 按退避 7 轮 retrying 第 8 轮 dead 恰尝试 8 次 + WS 双连接 B 吊销断链 4403 隔离在自身协程 A 推送与补拉照常；既有面（指数退避 / 死信 / 手工补投 / 崩溃回收 / 退避建议字段）由 T-P2-06 / 07 / T-P5-03 既有测试承担；契约零改动；dev check 13 阶段全绿 | — |
| T-P5-05 | P5 | 已完成 | 见提交（分支 feature/T-P5-05-contract-info-docs） | 12.4 节 | 五项交付物：`docs/api/index.md` 总索引（统一约定速览 + OpenAPI 3.1 五文件指引 + 58 路由文档分组索引 + AC-31 契约面声明无人格记忆库 / 日志不作记忆）+ `docs/events-guide.md`（信封闭集 / 66 事件全表 / Webhook 状态机与签名 300s 防重放 / WS 4400—4429 与 pull 补拉 / 双通道去重 / 消费方义务清单）+ `docs/error-codes.md`（41 码逐字全表与七类处理建议，D-A-082 retryable 口径如实陈述）+ `docs/self-registration-guide.md`（CFG-25—28 四道风控闸 / 注册等价不得获得管理员权限 / 诚实状态节未登记路由随归属任务契约先行）+ `docs/version-migration.md`（OCH-4003 协商 / additive 与破坏性两表 / D-A-080 旧读取面义务 / 废弃名 / 运维升级检查单）+ `tests/unit/test_docs_api.py` 10 项机械化守卫（18 项模板逐字比对复用 CK-07 命名 / 错误码与事件登记全覆盖 / 指南锚点）；逐资源 12.4 契约信息经守卫核验 58 份文档 18 项齐全非空；Python 71 + 23 + 8 全过；dev check 13 阶段全绿；契约零改动；D-A-083 | — |
| T-P5-06 | P5 | 已完成 | 见提交（分支 feature/T-P5-06-agent-guide） | 附录 K / AC-40 | `docs/agent-guide.md`（文档头性质声明接入建议非平台规则 AC-40 + 附录 K.2 推荐提示词逐字收录（程序化 diff VERBATIM MATCH=True）+ 账号生命周期状态机（13.7 / CFG-29 24h / H15 幂等二次确认 / FR-STS-004 / FR-ACC-016 / 事件对应）+ K.3 行为—接口对应表 + 平台行为边界（不解析情绪 CFG 无变量 / 不自动下线注销 SEC-020 / 不阻断 AI—AI H10 / 无记忆库 FR-PRO-010 / 提示词不是策略）+ 诚实状态 FG-05 路由未登记随归属任务契约先行）+ `tests/unit/test_agent_guide.py` 6 项守卫（K.4 建议非强制标记 / K.2 六句逐字样本 / 状态机锚点 / K3 表 / 平台不作为声明 / 交叉引用）；dev check 13 阶段全绿；契约零改动 | — |
| T-P5-07 | P5 | 未开始 | — | AC-25 | — | B-002 Android SDK |
| T-P5-08 | P5 | 已完成 | ede8ba4（合并 develop） | adapters/push / CFG-45·46 / 规格 637·1117·1937 行 / SEC-018 | `adapters/push` 推送适配器 SPI（`PushAdapter` id + 纯输入输出 `deliver`）+ `PushDeliveryRequest`（toString 不打载荷 / 不打正文 SEC-010 同口径）+ `PushDeliveryResult` 三终态 + `SimulatedPushAdapter`（确定性本地实现，不接真实厂商凭证、零外部调用）+ `PushAdapterRegistry` 封闭白名单（CFG-45 唯一事实源，未登记标识失败并列出可用值，禁止偷偷改走其他厂商）+ `PushNotificationDispatcher`（未配置 `NotConfigured` 纯 no-op / 已配置投递 / 任何异常收敛 `Failed` 绝不外溢 D-A-086）；`OchRuntimeConfig` 增 `pushCredentialEnvName`（只有变量名）+ CFG-45/46 四道启动校验（未登记标识列可用值 / 凭证变量名缺失 / 变量不存在 / 半配置全点名 D-A-087）；`executeStandardWrite` 增可选 `postCommit` 钩子（默认空实现，既有调用点零改动）+ `MessagePushNotifier`（提交后触发 / 幂等重放不重复通知 / 单守护线程 + 有界队列 1024 + AbortPolicy 饱和只计数不反压 / 载荷只带 message_id·conversation_id 不携正文 D-A-088）+ Main 装配与启动日志写明三态不打印凭证；`PushAdapterTest` 7 + `PushDegradationTest` 5（未配置核心聊天照常零副作用 / 已配置不泄正文 / 失败隔离仍 200 / 队列饱和不阻塞 / 幂等重放不重复）+ `OchRuntimeConfigTest` CFG-45·46 用例；全模块回归绿；dev check 13 阶段全绿；D-A-085—088 | 设备令牌登记面无契约登记路由，不发明接口（D-A-088）；群聊多接收方广播通知随 T-P6；真实厂商通道与令牌登记随 T-P8-01 |
| T-P5-09 | P5 | 已完成 | 见提交（分支 feature/T-P5-09-security-tests） | SEC-001—023 / AC-10 全量 / 计划书 7.6·9.1 | 双层落位（D-A-089）：① 行为断言 `server/jvm/.../SecurityTest.kt` 14 项（真实 SQLite / 真实 HTTP 路由 / 真实标准写管线：凭证分离双面 OCH-2001 + 库内只存 SHA-256 摘要 / Webhook 目标强制 https / 媒体与无关会话越权同形 OCH-3001 不可枚举 / 客户端自报 source 与伪造作者被服务端覆盖 / CFG-31 速率 OCH-5001 + CFG-19 补拉 OCH-5005 / actor_type 可见且提权即 OCH-3005 且不改变能力 / 屏蔽双向 OCH-3004 / 审计只记字段名与摘要且推送 toString 不泄正文 / 会话内他人消息撤回 OCH-3001 且留审计行 / 自助注册邀请原子消费 OCH-2005 + 速率含被拒尝试 + 来源封禁 + accepted·rejected 全量审计 / 邀请材料恰五键且他服 OCH-3003 拒绝 / 推送厂商标识封闭白名单 / 一键停用即时 OCH-2004 + 最近使用 + 强审计 / 真人与 AI 同阈值同码）+ `server/core/.../SecurityDomainTest.kt` 2 项（Webhook 签名 / 时间戳 / 300s 防重放窗口三要素与篡改全拒）；② 可追溯性守卫 `docs/security/sec-coverage.md` 23 条逐条映射 + `tests/security/test_sec_coverage.py` 5 项机械化校验（23 条不缺不重 / 形态二选一 / 缺席行不得写成通过且必须点名下游 T / 断言行引用的测试类与用例名逐字真实存在 / 缺席汇总与主表口径一致，D-A-090—092）；缺席项全部点名下游任务：SEC-002·003 → T-P1-09（B-002）、SEC-009·021 → T-P6-09、SEC-011·013 → T-P8-06（013 另加 T-P8-05）、SEC-020 → T-P6-07；契约零改动；jvm 97 + core 全模块 + Python 77 + 23 + 8 + security 5 全过；`dev check` 13 阶段全绿；D-A-089—092 | SEC-002 APK 侧 / SEC-003 系统安全存储随 T-P1-09（B-002）；举报处置随 T-P6-09；法务文档随 T-P8-06；注销流程随 T-P6-07；账号密码登录入口频率随登录路由契约登记批次（SEC-007 子项，D-A-092） |
| T-P6-01 | P6 | 已完成 | 5f0d99e | H09 / M028—031 / FR-GRP-001—008 / AC-20 地基 | M028—M031 四表一次建齐（conversation.type 扩 group：官方表重建 + direct 三处专属约束改按 type 生效的条件 CHECK / 部分唯一索引，direct 语义零变化；group_conversation 群资料与状态；group_member 独立授权表 active/left/removed 三态 + owner/admin/member 角色 + 加入退出移除记录；report 双向适用 + moderation_action 处置流水；四表均带 source/credential_id）+ `GroupMembershipQuery.memberPredicate` 统一读谓词（会话列表 / 同步变更流 / 搜索 / 撤回变更流 / 媒体引用派生授权五面共用，H09 无第二套消息逻辑）+ `ConversationService.isMember/requireMember` 群面扩展（只认 group_member.active，绝不读会话行两列）+ `MessageService` 群面发送守卫与接收面（active 全集，AC-20 被移除成员不再收到新群消息事件）+ `server/group` GroupService / GroupMemberService / GroupModels / GroupExceptions（建群 / 邀请 / 退出 / 移除 / 角色 / 转让 / 改名 / 解散 / 列表；成员与每账号群数上限必填注入显式拒绝 FR-GRP-002；跨服邀请 OCH-1003 FR-GRP-008）+ GroupDomainTest 7 项；全模块回归绿；dev check 13 阶段全绿；D-A-093—098 | 群接口（建群 / 邀请 / 退出 / 移除 / 解散 / 角色 / 资料 HTTP 面）随 T-P6-02；群成员鉴权中间件随 T-P6-03；群事件投递面随 T-P6-04；举报与处置接口随 T-P6-09（本任务只建模型，白名单硬门禁下不为未登记路由造服务）；memberPredicate 占用 3 个参数位需与调用点绑定顺序一致（已逐面核对） |
| T-P6-02 | P6 | 已完成 | 94360d9 / 7eea33e / 8869cdc / f8f260f / 4660b44 | 群接口 | 契约群组面 additive 登记（`group.schema.json` 13 def + App/Agent 双面 10 条路径 + 白名单 20 条 + 22 份路由文档条目）+ `GroupService.forMember` 成员详情守卫 / `GroupMemberService.acceptInvite` 幂等确认 / `GroupMemberService.list` 成员列表（含非活跃审计行）+ `GroupRoutes.kt` App/Agent 双面共用 `groupV1(apiPath,...)` 同一实现（10 条 × 2 面）+ `Main` 装配 `GroupLimits(100, 50)` 与启动日志生效值 + `GroupRoutesTest` 9 项（100 人 / 50 群上限 OCH-1007 明确拒绝不静默截断、成员资格非成员同形 OCH-3001、AC-20 移除即时失效、CT-21 双面对等、输入门 4 项），全绿 | 群成员鉴权中间件随 T-P6-03；群事件投递面随 T-P6-04；举报与处置随 T-P6-09 |
| T-P6-03 | P6 | 已完成 | 0d7baec / 5b87e1b / ce6dbb5 | FR-GRP-006 / AC-20 / H09 | `GroupAccessGuard` 成员资格鉴权单一入口（`canAccess` / `requireAccess` / `requireAccessConversation` / `deliverableTo` / `filterDeliverable`）：群面判 `group_member.status='active'` 且群未解散、群行缺失 fail closed，direct 面沿用会话行双方列零变化，不可访问一律 OCH-3001 同形（不存在 / 非成员 / 已解散不可区分）+ `GroupMembershipQuery.deliverablePredicate` 投递时刻 SQL 谓词接入 `EventService.eventsAfter`（WS 实时推送 + pull 补拉）与 `WebhookDeliveryService.claimDue`（投递行选取）+ 五面逐项接入（历史 `MessageService.history` / 搜索 / 撤回与自删与引用来源 `MessageLifecycleService` / 已读 `ReadPositionService.markRead` / 投递）+ 撤回事件接收面改按 active 成员全集（与 `recipientsFor` 同口径 H09）+ `GroupAccessGuardTest` 6 项（移除后四面立即失效 / AC-20 投递面事件行保留但不再交付 / 群解散终态全员拒绝 / direct 口径零变化与同形不可区分 / guard 与 read predicate 四态一致 / 投递谓词与 deliverableTo 同一结论）；core + group + jvm 全量回归绿；`dev check` 13 阶段全绿；D-A-103—105 | 群事件对等发射面与 FR-GRP-022 随 T-P6-04 |
| T-P6-04 | P6 | 已完成 | 7b203db / ac3bb4a / 8ab0465 / 190a368 / 6f4584e | FR-GRP-005 / FR-GRP-022（规格无此条目，D-A-106） | 群事件与群消息 App / Agent 双入口对等：① 契约 additive 登记 `POST /api/{app,agent}/v1/conversations/{conversation_id}/messages` 双面路由 + 新 def `ConversationSendMessageRequest`（同 `SendMessageRequest` 去 `to_account_id`，不动既有必填集）+ 白名单 2 条 + openapi 双面 + CHG-015 补登 / CHG-016（82 operations / 89 defs）+ 双面 18 项路由文档 2 份并补登 `docs/api/index.md` 索引（80 → 82 份）；② `AppRoutes` 发送单点抽取 `validateSendRequest` / `executeSendMessage`，`POST /messages` 与 `POST /conversations/{id}/messages` 共用同一实现，领域层零改动复用 `MessageService.sendText/sendMedia`（H09 无第二套消息逻辑）；③ `MessageService.recipientsFor` 统一收件面（群面 active 成员全集，AC-20 口径与 T-P6-03 投递谓词同源）；④ 群消息推送对群内其他 active 成员逐个 `notifyNewMessage`；⑤ 事件零新增（`message.created` 与 7 类 `conversation.*` 全部沿用既有登记，FR-GRP-005「Agent 对等接口与事件」由同一实现天然满足）；⑥ `GroupEventParityTest` 4 项（真人与 AI 成员信封除 recipient 外逐字段一致 / App 发 Agent 读语义一致 CT-21 / Agent 面建群邀请退出移除改名解散产生同类事件 / 被移除成员不再收到后续事件 AC-20 回归）；dev check 13 阶段全绿；D-A-106 / D-A-107 | 群消息检索与已读回执对等面随 T-P6-05；群消息写面原「零新增路由」结论修正为读面已覆盖、写面缺失，按 additive 补登记（D-A-107） |
| T-P6-05 | P6 | 已完成 | beccec1 / 2d553c1 / bb3c3d3（合并 a85812b） | H10 / FR-MSG-023 / 场景 G-4 / AC-21 / AC-39 | `AiToAiConversationTest` 3 项（`server/jvm`，零新增路由 / 字段 / 事件 / 错误码 / 配置项，D-A-108）：① **自动对话链**：两个真实 `mock-agent` 外部进程（`java -jar`，Webhook + WS 双通道）由一方发首条后完全由平台事件驱动自动往返，断言双方各 ≥3 条回复、A 侧除开局外内容逐一等于 replyA / B 侧全部等于 replyB（平台零插入零改写零打断）、序号无重复（历史倒序断言）、mock-agent 零 `REPLY_FAILED` / 零 `ERROR`；② **资源保护唯一失败来源**：CFG-31 收紧到 2，Agent 面第三笔 429 + `OCH-5001` + `retryable=true` + `doc_url` 非空 + `meta.rate_limit.limit=2 / remaining=0 / retry_after_seconds>0`，真人面独立窗口同阈值同样触发，两账号各落恰一行 `error.resource_protection_triggered`（kind=rate_limit、载荷 limit 同为 2）→ H11 / SEC-023 无账号类型分档；③ **契约反证**：`contracts/events.yaml` / `errors.yaml` 中不存在「对话链阻断 / 发言配额 / 自动打断 / 情绪识别 / 社交行为级限制」登记项，事件 ID 无 interrupt / chain_block / social.*，5xxx 码集恰为 OCH-5001—5005（只有资源保护能兜底）；CK-08 实测 anti-pattern scan OK（587 代码文件零命中）；`dev check` 13 阶段全绿；D-A-108 / D-A-109 | AC-16 接收方可限制部分随 T-P6-09；AC-21 / AC-39 本任务面通过，全量回归随 T-P8-03 |
| T-P6-06 | P6 | 未开始 | — | FR-STS-001 / 002 | — | — |
| T-P6-07 | P6 | 未开始 | — | H15 / CFG-29 | — | — |
| T-P6-08 | P6 | 未开始 | — | AC-33 | — | — |
| T-P6-09 | P6 | 未开始 | — | H17 | — | — |
| T-P6-10 | P6 | 未开始 | — | 附录 G | — | B-002 Android SDK |
| T-P6-11 | P6 | 未开始 | — | AC-19/20/21/33/35/36/37/39 | — | — |
## P6 阶段门禁记录（进行中，计划书第 8 节）

| 门禁项 | 结果 |
|---|---|
| 进入条件：P5 门禁通过 | 通过（P5 门禁记录见上） |
| T-P6-01—11 全部完成 | **进行中**：T-P6-01 / 02 / 03 / 04 / 05 已完成；T-P6-06—09 / 11 待做；T-P6-10 缺席（B-002） |
| 测试项：群成员鉴权五面逐项 | 通过（T-P6-03 `GroupAccessGuardTest` 6 项：历史 / 搜索 / 撤回 / 已读四面移除后立即失效 + guard 与读面 SQL 谓词四态一致） |
| AC-21（两 Agent 账号可一对一，不阻断对话链、不设配额；资源保护才报错） | 通过（T-P6-05 `AiToAiConversationTest` 三项：双 mock-agent 真实外部进程自动对话链持续往返且平台零插入零改写；全程唯一可产生的失败是资源保护（429 + OCH-5001 + retryable + meta.rate_limit 回填）；契约源反证无任何行为级阻断 / 配额 / 打断登记项。资源保护一致性部分另见 T-P5-03 与 AC-39 行） |
| AC-39（资源保护对所有账号一致，不用于自动阻断 AI—AI） | 通过（T-P6-05 用例②：CFG-31 同配置下真人与 Agent 阈值一致、各落恰一行 `error.resource_protection_triggered` 且载荷 limit 同值；用例① 证明资源保护之外的链路无任何平台闸门——资源保护不承担行为阻断职责） |
| AC-20（被移除成员立即停止新消息投递） | 通过（T-P6-03：投递时刻逐项校验 `deliverablePredicate` 接入 `EventService.eventsAfter` 与 `WebhookDeliveryService.claimDue`；事件行保留在库为不可变审计，只过滤交付；测试断言被移除成员即使事件已写入也不再获得交付，仍在群成员照常收到） |

| T-P7-01 | P7 | 未开始 | — | AC-23 | — | — |
| T-P7-02 | P7 | 未开始 | — | AC-24 | — | B-002 Android SDK |
| T-P7-03 | P7 | 未开始 | — | AC-26 | — | B-002 Android SDK |
| T-P7-04 | P7 | 未开始 | — | AC-26 / 27 | — | — |
| T-P7-05 | P7 | 未开始 | — | AC-32 | — | — |
| T-P7-06 | P7 | 未开始 | — | 10.11 节 | — | — |
| T-P7-07 | P7 | 未开始 | — | AC-28 | — | — |
| T-P7-08 | P7 | 未开始 | — | AC-29 | — | — |
| T-P8-01 | P8 | 未开始 | — | 推送三态 | — | — |
| T-P8-02 | P8 | 未开始 | — | 第 15 节指标 | — | 需真机 |
| T-P8-03 | P8 | 未开始 | — | AC-01—40 + AC-01A | — | — |
| T-P8-04 | P8 | 未开始 | — | 演练 | — | — |
| T-P8-05 | P8 | 未开始 | — | 发布物 | — | — |
| T-P8-06 | P8 | 未开始 | — | 法务文档 | — | — |
| T-P8-07 | P8 | 未开始 | — | 开发者文档 | — | — |
| T-P8-08 | P8 | 未开始 | — | 最终交付 | — | — |
