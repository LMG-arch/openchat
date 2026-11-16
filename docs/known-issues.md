# openchat 已知问题清单（v0.1.0 发布定稿）

格式：问题 ID、发现阶段、影响任务、影响 AC、严重度、描述、**影响（用户 / 开发者 / 运维）**、
临时规避、**计划解决版本**、状态。未解决问题不得从清单中静默删除；已解决项保留原条目并补记
解决方式与证据。**每条开放问题必须写明影响面与后续版本**（T-P8-08 DoD，计划书 7.9 第 418 行）。

## 0. 发布判定（v0.1.0）

- 共 17 条：开放 8 条（KI-001 / 002 / 009 / 010 / 011 / 012 / 013 / 017）、已解决 8 条
  （KI-003 / 004 / 005 / 007 / 008 / 014 / 015 / 016）、已关闭纪律登记 1 条（KI-006）。
- **无高严重度问题，首版不阻断**：唯一「中」severity 的 KI-001 是环境缺失（Android SDK），
  不影响服务端 / 契约 / Web / Agent 链路；10 项 Android 相关 T 任务按 B-002 / B-004 缺席登记，
  验收报告如实标注「部分通过 / 缺席」，未把「未执行」写成「通过」。
- 开放问题的后续版本口径：`0.2.0` = 下一个功能版本；`0.1.1` = 首个补丁版发布前补齐证据。
  版本号规则见 `docs/release.md` 第 1 节；兼容承诺见 `docs/compatibility-0.1.0.md`。

## 1. 问题清单

| ID | 发现阶段 | 影响任务 | 影响 AC | 严重度 | 描述 | 影响（用户 / 开发者 / 运维） | 临时规避 | 计划解决版本 | 状态 |
|---|---|---|---|---|---|---|---|---|---|
| KI-001 | P0 | T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03 / T-P4-06 / T-P5-07 / T-P6-10 / T-P7-02 / T-P7-03 | 附录 G 客户端判据；AC-01 / 01A / 02 / 04 / 05 / 06 / 08 / 12 / 14 / 22 / 23 / 24 / 25 / 26 的客户端段 | 中 | Android SDK 缺失（B-002），Android 模块无法构建；`settings.gradle.kts` 已条件包含 Android 模块，JVM 管线不受影响 | 用户：无 Android 客户端可用，只能经 Web 控制台 / Agent 接入；开发者：9 个 Android 任务与 T-P8-02 缺席；运维：服务端部署与升级不受影响 | 环境具备 SDK 后按原任务顺序补做，不自行下载系统级组件 | 0.2.0（Android 客户端交付） | 未解决（B-002） |
| KI-002 | P1 | T-P5-03 / 多实例部署 | H11 / CFG-31 | 低 | `RateLimiter` 固定窗口计数保存在进程内存（`ConcurrentHashMap`），多进程 / 多实例部署时各持一份计数 | 用户：单实例无影响；开发者：多实例限流口径失真；运维：部署前须外置计数 | 首版按单实例部署（规格首版范围无横向扩展要求） | 0.2.0（出现多实例需求时随 T-P5-03 评估） | 未解决 |
| KI-003 | P2 | T-P2-09 / T-P2-10 | AC-03 / CT-15 | 低 | `agent.webhook_status_changed` 已接线；`agent.offline` / `agent.recovered` 尚无生产者，未发射 | 开发者：Agent 无法经事件感知离线 / 恢复，需以超时或轮询推断；用户：消息同步不受影响 | 投递状态可经 `event_delivery` 查询路由获取 | — | **已解决（2026-11-16，T-P2-09）**：`WsConnectionRegistry` 按「零连接 ↔ 有连接」真实迁移发射 `agent.recovered` / `agent.offline`（接收面 = 账号自身，D-A-190），凭证吊销断链不误报离线（D-A-191）；`AgentPresenceEventTest` 4 项（含缺省监听器零事件回归） |
| KI-004 | P2 | T-P2-10 | AC-03 | 低 | Webhook 投递目标强制 https（D-A-050）：mock-agent 需提供 HTTPS 回调端点 | 开发者：HTTP 回调目标直接死信；用户 / 运维：无影响 | mock-agent 以 JDK 内置 HttpsServer + 注入 PEM 提供本地 HTTPS | — | **已解决（2026-11-14，T-P2-10）**：真实 HTTPS POST 全链路 `MockAgentLoopE2ETest` 确认 confirmed；未启用任何豁免（D-A-058 / 059） |
| KI-005 | P2 | T-P2-09 | CT-15 | 低 | `openchatctl` 业务命令（conversation / message / event / usage）未进入命令注册表；按 T-P0-06 纪律不注册桩命令 | 开发者：业务操作须走 HTTP，无法脚本化 CLI；用户 / 运维：无影响 | 域层与 HTTP 路由判据齐备；allowlist 的 cli 列已登记命令名映射 | — | **已解决（2026-11-16，T-P2-09）**：13 条命令名（conversation list/history/send/read/sync、message send/recall/delete/search、event subscribe/deliveries/replay、usage query）注册为真实 HTTP 客户端（`bizcmd.py`，Bearer + 版本头 + 写命令必带幂等键，D-A-192—D-A-195）；CK-10 增加「接口有命令、命令有接口、无孤儿命令」双向核对；`tests/unit/test_biz_cli.py` 23 项 |
| KI-006 | P2 | T-P2-10 | AC-03 | 低 | `UuidV7.generate()` 同一毫秒内不保证字典序单调；依赖该假设的测试断言不稳定 | 开发者：仅测试纪律，生产分页 / 排序不受影响；用户 / 运维：无影响 | 新测试不得假设同毫秒 UUID 字典序单调；需要有序 ID 时用确定性合法 UUID v7 字面量 | 无（纪律登记） | 已关闭（纪律） |
| KI-007 | P8 | T-P6-08 / T-P8-03 | AC-01 / AC-08 的开放接口段 | 低 | 资料（头像 / 签名）写与读未登记 HTTP 路由：域层、权限与审计判据齐备，客户端与 Agent 不能经开放接口改资料（D-A-124 最小集取舍） | 用户：资料编辑入口受限；开发者：绑定 Agent 不能改资料；运维：无影响 | 白名单硬门禁下未登记即不实现；需要时先 additive 契约登记再实现 | 0.2.0（additive 契约登记后） | **已解决（2026-11-16，T-P6-08 / 资料 HTTP 面）**：CHG-022 additive 登记 4 条路由（`GET` 与 `PATCH` 两条动词 × App / Agent 两面共 4 条：`/api/{app,agent}/v1/accounts/me/profile`，129 = 125 + 4），新增 `AccountProfileView` / `UpdateAccountProfileRequest` 两个 schema def 与 OpenAPI 四个 operation；实现 `AccountProfileService.updateInWrite`（同事务发射既有登记的 `account.profile_updated`，接收面=账号自身）+ `AccountProfileRoutes.kt` 双面对等 + `account profile` CLI；头像越权 / 并发冲突 / 空名复用 OCH-3001 / OCH-4001 / OCH-1007，零新增错误码与事件；`AccountProfileTest` 7 项全绿，`dev check` ALL 13 STAGES GREEN（D-A-200 / 201 / 202） |
| KI-008 | P6 | T-P6-09 / T-P6-11 | 不直接影响已验收 AC；关系事件投递面 | 低 | `relation.*` 7 类事件已在契约登记，但 `RelationRequestService` / `RelationService` 未发射（D-A-126） | 开发者：Agent 不能经事件感知好友申请 / 接受 / 删除等变化；用户：关系功能本身可用 | 关系状态可经 HTTP 查询路由读取 | — | **已解决（2026-11-16，T-P6-11）**：`RelationRequestService` 发射 `request_created` / `accepted` / `rejected` / `cancelled`，`RelationService` 发射 `removed`（双方）/ `blocked`（仅屏蔽发起者），接收面与来源口径见 D-A-188；`RelationEventEmissionTest` 4 项（真实 HTTP 双面 + 幂等重放不重复 + 守卫失败不落事件）。第 7 类 `relation.reported` 的写面在 `server/governance`，按 D-A-189 不在关系域发射，未实现事件化 |
| KI-009 | P7 | T-P7-08 | AC-29 的跨机段 | 低 | 进程无法本地感知另一台机器上的同 `server_id` 实例；已实现同数据根锁、同机认领锁、退役启动拒绝三层机械判据（D-A-156） | 运维：跨机双实例冲突依赖「原实例必须停止或下线」的运维约束；用户 / 开发者：无影响 | 迁移向导要求先停原实例；退役身份启动即拒绝 | 0.2.0（跨机租约 / 心跳检测增强） | 未解决 |
| KI-010 | P8 | T-P8-02 | 第 15 节性能 / 电量 / 弱网指标 | 低 | 真机缺失（B-004）：无 Android 设备、无模拟器，T-P8-02 未执行；不伪造真机报告 | 用户：真机体验指标未验证；开发者：无；运维：无影响 | 设备与 SDK 可用后补做；先以 JVM / 契约面自动化证据覆盖可覆盖部分 | 0.2.0（随 Android 客户端与真机环境） | 未解决（B-004） |
| KI-011 | P5 | T-P5-08 / T-P8-01 | AC-22 的系统通知段 | 低 | **收窄（2026-11-16，KI-011 前半已清偿）**：设备令牌登记面已按 CHG-023 additive 登记并实现（`POST` / `GET /accounts/me/push_tokens` + `DELETE /accounts/me/push_tokens/{token_id}`，App / Agent 双面，白名单 129 → 135，M034_push_token 一行一令牌 + 撤销保留行），`MessagePushNotifier` 已按活跃令牌扇出通知并在适配器报不可重试失败时自愈撤销令牌；备份取证与恢复撤销口径已补齐（`push_token` 纳入 10.11-范围-1、恢复时与设备会话同事务撤销，D-A-207）；注销完成与管理员封禁同事务吊销推送令牌（D-A-208）；设备会话纳入取证条款并新增「库表全部可追溯」封闭守卫（D-A-209）；推送令牌唯一索引由全量唯一改为**部分唯一**（`WHERE revoked_at IS NULL`，M035）——修掉「A 撤销令牌后 B 永久无法登记同一令牌」的实测缺陷，`ownerOf` 只认活跃行（D-A-210）；**仍开放**：真实推送厂商通道（FCM / 厂商通道）未接入——仅 `simulated` 适配器登记，接真实通道需外部厂商凭证与公网出网，本机不可验证，按硬约束不写桩实现 | 用户：无系统级推送，仅应用内提醒；开发者：接入真实厂商需实现 `PushAdapter` SPI 并在 `PushAdapterRegistry` 登记 + 配置 CFG-45 / CFG-46；运维：三态降级不影响核心同步 | 未配置推送是合法降级（零查表零投递）；令牌登记面已可用，接入厂商后无需改契约 | 0.2.0（真实厂商通道适配器接入登记） | 未解决（已收窄为仅真实厂商通道；令牌登记面已解决） |
| KI-012 | P8 | T-P8-04 | 部署 / 升级演练的实机证据 | 低 | 三端（容器 / systemd / Windows 服务）未实机拉起；旧二进制跨版本升级未实机执行（D-A-165）；由 `DeploymentMatrixTest` 机械判据承担。**本机复核（2026-11-16，KI-011 收尾轮）：`docker` 命令不存在（`docker: command not found`，`where docker` 无输出）、无 Linux 宿主、无 systemd —— 容器 / systemd 两列的实机演练在本机结构性不可执行，非本仓库缺陷** | 运维：部署矩阵有测试证据但缺实机演练记录；用户 / 开发者：无影响 | 首个补丁版发布前在具备 Docker / Linux 宿主的环境补演练 | 0.1.1（首个补丁版发布前） | 未解决 |
| KI-013 | P3 | T-P3-04 | AC-05 的转写服务段 | 低 | 真实 ASR 服务未接入：`TranscriptionRegistry` 仅登记 `simulated`（确定性模拟），真实适配器是注册表扩展点 | 用户：转写为模拟结果，非真实识别；开发者：接入真实 ASR 需实现 SPI 并登记；运维：无影响 | 转写五态与失败不破坏原媒体的判据已由模拟适配器覆盖 | 0.2.0（真实 ASR 适配器） | 未解决 |
| KI-014 | P8 | T-P8-08 / CLI 验收面 | 手册 6.11「禁止只能靠直接调接口完成的管理动作」 | 低 | allowlist `cli:` 列登记的命令族中，`account` / `admin` / `agent` / `auth` / `credential` / `group` / `media` / `moderation` / `moment` / `relation` / `relay` 共 47 个命令名尚无 CLI 实现（KI-005 只清偿 conversation / message / event / usage 四族，D-A-193） | 开发者：这些族的操作仍须直接调 HTTP，无法脚本书面化；用户：无影响（客户端与 SDK 面不受影响）；运维：部署 / 备份类命令族另由 CMD-F 覆盖范围承接 | CK-10 把这些命令名计为「待实现」而非失败，出现清单外新命令族仍失败；实现时按族补齐并同步更新待办清单 | — | **已解决（2026-11-16，T-P8-08 / CLI 验收面）**：47 个命令名全部实现为契约 HTTP 客户端并注册（`bizcmd.py` 60 条 `Command` / `commands.py` 78 条注册行），零新增路由、零新增错误码或配置；多路由命令名用显式开关区分（`--status` / `--confirmation` / `--start` / `--cancel` / `--save` / `--clear` / `--comment-id` / `--bytes` / `--admin` / `--file`，D-A-196）；`auth: none` 命令不发 `Authorization`（D-A-197），管理面 / 中继面独立令牌入口（D-A-198），媒体字节不进 JSON（D-A-199）。CK-10 现报 `61 cli names / 0 pending KI-014`，`DELIVERED_CLI_FAMILIES` 覆盖 11 族，仅 `credential` 族无 allowlist 行待未来登记。证据：`tests/unit/test_biz_cli_families.py` 14 项（环回服务器逐命令断言 method+path 命中 allowlist 登记行 / 认证类别 / 幂等头 / 二进制落盘 / 两步上传）+ `tests/unit/test_biz_cli.py` 28 项，合跑 42 项；`dev check` 13 阶段全绿 |
| KI-015 | P6 | T-P6-09 / 举报面 | FR-GOV / SEC-009 / SEC-021 | 低 | `M030_report.sql` 的 `idx_report_reporter_resource` 曾为**全量唯一**，配合 `ReportService.existing()` 不过滤 `status` → 举报人撤回举报（open → withdrawn）后，对同一资源再次举报**永远不可能成功**：第二次提交返回 withdrawn 行的回执（created=false），举报队列不出现新行，无任何错误提示，用户以为举报成功而实际**静默丢失**；账号类举报尤为明显（撤回后换 `reason_code` 重新举报在结构上不可能） | 用户：撤回后无法重新举报违规内容，且无任何提示；开发者：唯一约束语义与注释承诺背离；运维：无需干预 | M036 之前无规避手段（表设计不允许删行）；现在直接重新举报即可 | — | **已解决（2026-11-17，KI-015 / D-A-211）**：M036 把索引改为**部分唯一** `WHERE status <> 'withdrawn'`（撤回是举报人自己撤销、不构成裁决，故允许重报；resolved / dismissed 是管理员已裁决终态，继续阻止重复举报）；`existing()` 同口径过滤 + 显式 `ORDER BY`，消除同资源多行时非确定返回；撤回行保留可回溯；三处迁移基线 35→36；`GovernanceTest` 补用例（撤回后重报新行 / 撤回行保留 / open 幂等 / resolved 仍阻止）并做负向验证（去掉过滤 → 用例立刻红）；零新增路由 / 字段 / 事件 / 错误码 / `OCH_*` 变量 |
| KI-016 | P6 | T-P1-05 / 关系申请面 | FR-CON-007 / FR-CON-008 / SEC-012 / SEC-015 | 低 | `M016_relation_request.sql` 第 21 行把 `idempotency_key` 写成**表级全局唯一**（`idempotency_key TEXT NOT NULL UNIQUE`，不区分发起人），而 `RelationRequestService.send` 用 `byIdempotencyKey(key)` **全局查**后仅比较 `requesterAccountId`，不同即抛 409 → **甲用一个幂等键发起申请后，乙用同一个键发起申请会被 409 拒绝**，而乙从未发起过任何申请。幂等键是客户端自选的 `X-Openchat-Idempotency-Key`，按请求体摘要派生键值是常见做法 → 两个不同账号对同一目标发同样的文字时，第二个人的加好友申请**永久失败**；恶意账号还可预先占用一批常见键值，**阻断他人的加好友路径**（跨账号互相顶掉） | 用户：正常加好友被莫名 409，且换客户端/换设备也绕不开；开发者：幂等语义作用域写错，与 `write_idempotency` 按账号隔离的口径不一致；运维：无需干预 | M037 之前只能在客户端对键值加账号前缀规避（服务端无法自愈）；现在直接按发起人幂等即可 | — | **已解决（2026-11-17，KI-016 / D-A-212）**：M037 按官方 12 步流程重建 `relation_request` 表（M016 的内联 `UNIQUE` 是 `sqlite_autoindex`，无法 DROP INDEX），把唯一性收窄为复合唯一索引 `(requester_account_id, idempotency_key)`——同一发起人同键仍严格幂等（重放返回原行），不同发起人同键互不干扰；`byIdempotencyKey` 增加必填发起人参数并在查询中过滤；pending 无序对部分唯一索引与其余列、状态机一律不动；迁移基线 36→37；`RelationDomainServiceTest` / `RelationEventEmissionTest` 补用例（两个账号同键各自成功两行 / 同账号同键重放返回原行不新增 / 同键异参仍 OCH-4009 冲突）并做负向验证（去掉发起人过滤 → 新用例立刻以跨账号 409 FAILED）；零新增路由 / 字段 / 事件 / 错误码 / `OCH_*` 变量 |

| KI-017 | P8 | T-P7-08 / T-P8-08 错误码面 | AC-29 / 附录 F 服务器 ID 冲突 | 低 | `contracts/errors.yaml` 登记 `OCH-4006`（服务器 ID 冲突，`http_status: 409`、`class: conflict`）用于「恢复或迁移时检测到同一稳定服务器 ID 的另一实例在运行」，但实现侧（`InstanceLease` / `IdentityClaimRegistry` / `ServerIdentityBootstrap`）按 D-A-155 决定**统一抛 `OCH-7005`（503，platform 段）**——同一语义在字典与实现里落两个不同码段与 HTTP 状态 | 开发者：按字典写 409 分支的客户端 / 运维脚本永远进不去，实际收到 503；运维：双实例阻断本身有效（`MigrationConflictTest` 7 项证明拒绝生效），只是码值不符字典；用户：无影响 | 按现网行为为准：把 `OCH-7005` 当作本场景的权威码；字典措辞分歧已由 `tests/unit/test_error_code_guard.py` 冻结登记（`UNREACHABLE` 表内 `OCH-4006` 一条），不会静默漂移 | 0.2.0（首个功能版本统一码段口径：要么实现改用 4006，要么字典把 4006 标注为保留词汇，二者取一，需同批改契约与实现） | 未解决 |

## 2. 与断点登记表的对应

| 已知问题 | 断点 | 说明 |
|---|---|---|
| KI-001 / KI-007—KI-011 / KI-013 的 Android 段 | B-002 | Android SDK 缺失；只影响客户端判据与 Android 构建 |
| KI-010 | B-004 | 真机缺失；T-P8-02 不执行、不伪造报告 |
| KI-007—KI-013 的其他项 | — | 已在 `docs/decisions-auto.md` 对应决策（D-A-088 / 124 / 126 / 156 / 165）登记，不属于环境阻塞 |

## 3. 维护规则

1. 新问题先登记本表再修；修复后保留条目，状态改为「已解决」并附证据（测试类 / 命令 / 决策号）。
2. 开放问题必须同时具备「影响（用户 / 开发者 / 运维）」与「计划解决版本」两列，缺一视为清单不完整。
3. 发布前复核：`tests/unit/test_final_release_docs.py` 机械校验每条开放问题的版本与影响列；
   v0.1.0 发布判定见第 0 节与 `docs/acceptance-report.md` 第 5 节。
