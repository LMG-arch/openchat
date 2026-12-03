# openchat 后期整体规划（T-P8-08 终态质量加固与收口）

> 本文档为实施 Agent 自主制定的后期执行规划与巡检看板，不属于冻结三件套，不修改三件套内容、不升级产品版本、不放宽任何 AC / CT / 契约判据。冲突裁决顺序严格遵循：规格 v1.1.3 > 计划书 v1.0.2 > 手册 v1.0.1 > 启动包 v1.2 > 根目录 `AGENTS.md`。

- **制定日期**：2026-12-03
- **实施主体**：Google Antigravity（单点串行实施；Claude Code 旧长跑链路已停用，禁止重启）
- **规划基线**：`develop` 处于 `e9bf266`（2246 次提交）；在途分支 `feature/T-P8-08-d-a522-api-cancel-voice-playback` 处于 `e447da4`（2247 次提交）
- **最后更新**：2026-12-03（本轮后期规划序号 0—7 全部经 `--no-ff` 合回 `develop` 并补记哈希，已达无真机条件下的软件工程终态 DoD；仅余 `B-004` / `T-P8-02` 物理真机阻塞）

---

## 一、现状盘点（2026-12-03 实核）

### 1.1 任务台账与阶段门禁
- **80 个 WBS 任务**：**79 项已完成 / 1 项环境缺席**（P0—P7 全部完成；P8 完成 7/8）。
- **唯一缺席任务**：`T-P8-02`（真机兼容：至少一台低配 + 一台主流设备，性能 / 电量 / 弱网，第 15 节指标），受唯一未解除阻塞 **`B-004`（真机缺失）** 影响，按纪律维持缺席登记，绝不伪造真机报告。
- **已解除阻塞**：`B-001`（JDK/Gradle）、`B-002`（Android SDK 已装 D 盘，9 项授权补做 T-P1-09 至 T-P7-03 已全部从零实现并验证通过）、`B-003`（API 侧等价复评已裁决）、`B-005`（Gradle 缓存迁至 D 盘已解除）。
- **阶段门禁与验收报告**：P0—P8 九份阶段门禁齐备；`docs/acceptance-report.md` 已逐条登记 41 项 AC（AC-01—AC-40 含 AC-01A）：**27 通过 / 14 部分通过 / 0 缺席**；契约测试 CT-01—CT-21（23 项）全绿；13 阶段门禁 `openchatctl dev check` 在 `develop` 基线全绿（unit 985 / 0、contract 23 / 0、CK-10 135 路由 / 63 CLI / 0 pending、CK-13 零命中、CK-14 OK）。

### 1.2 近期加固与审查闭环
- **审查交接 2026-12-03 09:00（第 38 轮）闭环状态**：
  - `SUGGESTION-1`（`restoreStoredSession` 推进 `authToken`）→ **D-A-519 已闭合**（合并 `159240b`）。
  - `SUGGESTION-3`（D-A-511 负向测试监视器死锁与 premise 修复）→ **D-A-520 已闭合**（合并 `c16de4d`）。
  - `SUGGESTION-2`（媒体批次归属判据原子化与 `voiceClips` 账号分片）→ **D-A-521 已闭合**（合并 `edf2ca0`，哈希补记 `e9bf266`）。
  - `NIT-1`（`imageUploadJob` / `voiceUploadJob` 跨线程读写非 volatile）→ 非现存缺陷，维持观察。
- **已闭合的加固面（去重边界，勿重复返工）**：
  - 账号级 `UiState` 清理与认证/会话并发链（D-A-505 / 507 / 508 / 509 / 511 / 512 / 519 / 520）；
  - 服务失败收集器原子化与运行模式切换回滚族（D-A-468—498 / 506）；
  - 媒体发送批次原子归属与 `voiceClips` 账号分片（D-A-510 / 521）；
  - `Registry` 索引写锁（D-A-513）、`AppViewModel` 全部 47 处 `scope.launch` 复核（D-A-514）；
  - `OpenchatServerService.addressNotice` 原子化（D-A-515）、`ServerLiveState` 审计（D-A-516）、`SyncPollingConnection` 生命周期（D-A-517）、录音采集锁（D-A-518）。

### 1.3 在途项 D-A-522 真实状态
- **所在分支**：`feature/T-P8-08-d-a522-api-cancel-voice-playback`（HEAD `e447da4`，工作树干净）。
- **已完成部分**：
  - **A 面（`OpenchatApiClient`）**：审计结论为无可复现缺陷，零生产代码改动；仅在 `ApiClientTimeoutTest.kt` 新增读取错误响应体期间协程取消传播 `CancellationException` 锁定用例（2 → 3 项）。
  - **B 面（`AppViewModel.startVoicePlayback`）**：坐实下载写回与播放器回调跨账号竞态，完成实现并新增 4 项判据于 `VoicePlaybackStaleResponseTest.kt`（4 → 8 项）。
  - **定向与变异证据**：定向绿 **11 / 0 / 0**（`da522-target-green.log` EXIT=0）；四点负向变异 **4 FAILED / 8**（`da522-negative.log` EXIT=1），源码逐字节还原一致；曾跑全模块测试（`da522-full.log` BUILD SUCCESSFUL / EXIT=0，client XML 421 / 0 / 0，server XML 130 / 0 / 0）。
- **未完成部分（中断点）**：`da522-dc.log` 在 13 阶段门禁执行中途被中断（无 `EXIT=` 行，无效需弃用）。**尚未取得 13 阶段全绿门禁证据、尚未落盘 D-A-522 决策/进度/收口段、尚未 `--no-ff` 合回 `develop`**。

---

## 二、剩余工作清单与实时进度表

> 每次收口必须同步更新下表勾选状态、合并哈希与证据路径，供外部巡检者一眼判断进展。

| 序号 | 编号 | 类别 | 范围与目标 | 状态 | 分支 / 合并哈希 | 关键证据 / 结论 |
|---|---|---|---|---|---|---|
| 0 | PLAN | 规划 | 产出并提交 `docs/LATE-STAGE-PLAN.md` | `[x]` 已完成 | `feature/T-P8-08-late-stage-plan` / `d7ddd71` | 规划首版落盘并合入 `develop` |
| 1 | **D-A-522** | ① 在途收口 | 收口 `OpenchatApiClient` 取消锁定 + `startVoicePlayback` 跨账号播放写回竞态（全模块复核 → 13 阶段门禁 → 决策/进度/收口 → `--no-ff` 合 `develop` → 补哈希） | `[x]` 已完成 | `feature/T-P8-08-d-a522-api-cancel-voice-playback` / `ff0f7b6` | 定向 11/0、变异 4 FAILED/8、全模块 421/130、`da522-dc5.log` ALL 13 STAGES GREEN / EXIT=0 |
| 2 | **D-A-523** | ② 审计/加固 | `client/android` 本地存储与持久化并发/原子性面：`AccountScopedStore` / `DraftStore` / `MomentDraftStore` / `AgentCredentialStore` / `ModePreferences` / `ThemePreferences` / `AndroidAdapters`（跨账号隔离、多步读写、异常与部分失败语义） | `[x]` 已完成 | `feature/T-P8-08-d-a523-scoped-store-atomic` / `d96badb` | 先红 3 FAILED/3、定向 27/0（+5）、全模块 426/130、`da523-dc.log` ALL 13 STAGES GREEN / EXIT=0 |
| 3 | **D-A-524** | ② 审计/加固 | `client/android/media` 媒体管线与宿主桥接面：`ImageUploadPipeline` / `ImageCompression` / `ImageSelection` / `HttpMediaGateway` / `AndroidImageIntake` / `AndroidVoiceAudio` / `VoiceClipCache`（资源关闭、取消语义、大文件边界、缓冲并发） | `[x]` 已完成 | `feature/T-P8-08-d-a524-media-resource-bounds` / `596d175` | 先红 2 FAILED/2、定向 5/0、全模块 431/130、`da524-dc.log` ALL 13 STAGES GREEN / EXIT=0 |
| 4 | **D-A-525** | ② 审计/加固 | `server/android` 与 `app/android` 运行时装配与进程边界面：`ServerRuntime` / `MetadataServerModule` / `AndroidServerBootstrap` / `ServerIdentityStore` / `ServerStateStore` / `OutboxRecovery` / `DataRoot` / `AndroidModeRuntime` / `OpenchatApplication` | `[x]` 已完成 | `feature/T-P8-08-d-a525-android-server-runtime` / `fedb944` | 先红 4 FAILED/4、定向 32/0（+4）、全模块 431/134、`da525-dc.log` ALL 13 STAGES GREEN / EXIT=0 |
| 5 | **D-A-526** | ② 审计/加固 | `web/console`（Vue 3 控制台）除 `useMetadata` 与 `ModerationPage` 外的其余页面、API 客户端与 composable（异步请求竞态、会话失效、组件卸载清理、错误降级） | `[x]` 已完成 | `feature/T-P8-08-d-a526-web-console-hardening` / `746349f` | 先红 5 FAILED/5、控制台 106/0（+5）、Vite build 绿、`da526-dc.log` ALL 13 STAGES GREEN / EXIT=0（unit 990/0） |
| 6 | **D-A-527** | ② 审计/加固 | 服务端与工具链并发/取消/资源关闭抽检：`server/jvm` / `server/core` / `relay/server` / `relay/client` / `tools/mock-agent`（WebSocket 连接注销、Webhook 投递、中继隧道取消、数据根关闭） | `[x]` 已完成 | `feature/T-P8-08-d-a527-relay-jvm-hardening` / `5039dc7` | 先红 4 模块全坐实、全量 460/0、`da527-dc.log` ALL 13 STAGES GREEN / EXIT=0（unit 990/0） |
| 7 | **D-A-528** | ③ 完成度核对 | 41 项 AC / CT-01—CT-21 / 已知问题清单（7 条开放项）/ 发布文档 / 守卫自洽全量核对；更新最新测试计数证据，输出诚实的未完成项清单与终态复核报告（不放宽任何判据） | `[x]` 已完成 | `feature/T-P8-08-d-a528-final-verification` / `21204d8` | Android 567/0（APK 19.28 MB）、Python 990/0、CT 23/0、`da528-dc.log` ALL 13 STAGES GREEN / EXIT=0、维持 B-004 缺席 |
| — | **B-004 / T-P8-02** | ④ 已知阻塞 | 真机兼容（低配 + 主流设备，性能 / 电量 / 弱网，第 15 节指标） | `[!]` 长期缺席（环境阻塞） | — | 维持缺席登记，绝不伪造报告；待真机可用后由用户另行授权补测 |

### 2.1 四类工作展开说明
1. **第一类：D-A-522 收口（最高优先，必须首先完成）**
   - 先把已合入 `develop` 的本规划文件合入 D-A-522 分支（不改写 `e447da4` 历史）。
   - 核实并重跑 Android 全模块测试（`:client:android:testDebugUnitTest :server:android:testDebugUnitTest :app:android:assembleDebug --rerun-tasks`，局部 D 盘环境变量子 shell）。
   - 跑完 Android Gradle 后执行 `gradle --stop` 释放 `journal-1.lock`，再执行完整 13 阶段 `openchatctl dev check` 直至日志末尾出现 `dev check: ALL 13 STAGES GREEN (CK framework enforced)` 与 `EXIT=0`。
   - 落盘 `docs/decisions-auto.md`、`docs/01-progress.md`、`docs/working-notes.md` 与本文档勾选 → commit → `--no-ff` 合回 `develop` → 补记合并哈希。
2. **第二类：后续审计与修复候选（D-A-523 至 D-A-527）**
   - 排序原则：按「用户数据隔离/持久化安全 → 媒体资源与宿主桥接 → Android 内嵌服务运行时 → Web 控制台异步状态 → JVM 服务端与中继抽检」由高到低推进。
   - 若在审计中发现属于同一缺陷族的次生问题，按单次最小可验证范围拆分为新编号或同项闭环，绝不跨项混改。
   - 若后续再收到新的外部审查交接（如增量只读审查），其已坐实的实质项优先插入当前队列首位（当前在途项收口后立即执行）。
3. **第三类：项目完成度与 41 项 AC / CT-01—21 核对（D-A-528）**
   - 逐条对照 `docs/acceptance-report.md`（41 项 AC）、`tests/contract/test_contract_pipeline.py`（CT-01—CT-21）、`docs/known-issues.md`（18 条 / 7 开放）与 `docs/01-progress.md`（79 完成 / 1 缺席）。
   - 核对所有自动化测试数量与证据锚点是否与当前 HEAD 一致（例如 Android 单测数已从补做收口时的 233 项增至 550+ 项，Python 单元数已增至 985+ 项），确认无任何回归、无任何判据放宽、无任何把「未执行」写成「通过」的表述。
4. **第四类：已知阻塞 B-004 处理原则**
   - `T-P8-02` 依赖物理 Android 真机（至少一台低配 + 一台主流设备）实测第 15 节性能、电量与弱网指标。
   - 无真机环境下**严格维持缺席**：不构造假测试数据、不以 JVM 单测替代真机实测结论、不将 14 项含真机段的「部分通过」AC 改写为「通过」、不修改或删除 `docs/blockers.md` 中的 `B-004` 与 `docs/known-issues.md` 中的 `KI-010`。
   - 仅当真机接入且用户明确授权补测时，方解除 `B-004` 并执行 `T-P8-02`。

---

## 三、单项标准执行协议

所有候选（D-A-522 收口及 D-A-523+）严格串行执行，同一时刻只推进一项，一项一分支一收口：

### 3.1 路径 A：审计坐实可复现缺陷（标准 12 步）
1. **开分支**：从最新 `develop` 创建 `feature/T-P8-08-d-a<nnn>-<slug>`（禁止直推 `main` / `develop`）。
2. **审计坐实**：阅读目标源码与调用点，构造确定性可复现时序/边界路径；未坐实前不改生产代码。
3. **写判据并定向跑红**：编写行为判据单测（或负向变异探针），在未修复基线上实测 **FAILED（EXIT=1）**，留存日志至 `D:\work\toolchain\tmp\da<nnn>-target-red.log`。
4. **最小实现修复**：遵守白名单硬门禁（零未登记路由/字段/错误码/事件，不改冻结契约与基线），保持改动最小且可验证。
5. **定向转绿与变异自证**：重跑定向测试 **0 failures（EXIT=0）**；必要时做单点/多点变异确认判据非恒真，还原后核验文件与基线一致。
6. **全模块测试与打包**：在局部 D 盘环境变量子 shell 中运行：
   - Android 相关改动：`:client:android:testDebugUnitTest :server:android:testDebugUnitTest :app:android:assembleDebug --rerun-tasks`（记录精确 XML 测试总数与 `BUILD SUCCESSFUL`）。
   - JVM/Python/Web 改动：运行对应模块完整单测套件并记录通过数。
7. **释放守护进程并跑 13 阶段门禁**：执行 `gradle --stop`（避免 IDLE daemon 占 `journal-1.lock`），再运行 `openchatctl dev check` 输出到 `D:\work\toolchain\tmp\da<nnn>-dc.log`，**仅以日志末尾同时出现 `ALL 13 STAGES GREEN` 与 `EXIT=0` 为有效通过**。
   - **环境抖动处置**：若首跑出现 Windows `git` 子进程 `0xC0000142`（返回码 `3221225794`）或 `journal-1.lock` 锁冲突，确认堆栈全属该环境故障且工作树干净后，记明原因弃用该日志并重跑一次再判定；绝不因环境抖动放宽门禁或跳过重跑。
8. **文档与证据落盘**：同步更新：
   - `docs/decisions-auto.md`（问题、决定、依据、验证证据）；
   - `docs/01-progress.md`（收口条目与断点卡）；
   - `docs/working-notes.md`（末尾追加收口段与「下一候选」）；
   - `docs/LATE-STAGE-PLAN.md`（更新进度表勾选、哈希与结论）。
9. **提交**：提交信息首行以 `T-P8-08: ` 开头（通过 `.githooks/commit-msg` 与 CK-13 脱密内容闸）。
10. **合并**：切回 `develop`，执行 `git merge --no-ff feature/T-P8-08-d-a<nnn>-<slug>`（触发 `pre-merge-commit` CK-13/CK-14 门禁）。
11. **补记合并哈希**：在 `docs/01-progress.md`、`docs/working-notes.md` 与 `docs/LATE-STAGE-PLAN.md` 补记真实合并提交哈希（经短分支提交并 `--no-ff` 合回 `develop`，确保不直推 `develop` 且工作树最终干净）。
12. **推进下一项**：立即按本规划顺序进入下一候选，不空转、不等待人工放行（除非命中需要人工裁决的断点）。

### 3.2 路径 B：审计后无可复现缺陷（合法零改动产出）
- **禁止硬造 bug、禁止无意义重构、禁止为了「有代码提交」而加多余防御代码**。
- 合法收口产出：
  1. 在 `feature/T-P8-08-d-a<nnn>-<slug>` 分支上，于 `docs/decisions-auto.md`、`docs/01-progress.md`、`docs/working-notes.md` 如实登记「**未发现可复现缺陷 + 核查的文件清单与不变量依据 + 维持观察**」。
  2. 如发现有价值的既有不变量缺回归锁，可仅补测试锁并走路径 A；若完全无需改动源码与测试，则零源码改动、更新 `docs/LATE-STAGE-PLAN.md` 勾选状态。
  3. 跑 CK-13/14 与相关文档守卫确认合规后 commit → `--no-ff` 合回 `develop` → 补记合并哈希 → 推进下一项。

### 3.3 环境与安全红线（每步强制复核）
- Android 工具链环境变量（`JAVA_HOME` / `ANDROID_HOME` / `ANDROID_SDK_ROOT` / `ANDROID_USER_HOME` / `GRADLE_USER_HOME` / `TEMP` / `TMP` / `TMPDIR` / `JAVA_IO_TMPDIR`）**仅在单条命令子 shell 内局部设置**，绝不写入系统环境或任何 env 脚本；`settings.gradle.kts` 保持条件包含现状。
- 写入边界仅限工程目录与 `D:\work\toolchain\`；绝不修改只读基线目录；绝不 `git push` 或建立远端；提交信息、文档、注释中绝不出现本机用户主目录等敏感路径。

---

## 四、断点与恢复约定（含外部巡检协议）

### 4.1 每次收口必留三处续接锚点
1. **`docs/LATE-STAGE-PLAN.md`（本文档）**：更新顶部「最后更新」与第二节进度表（`[x]` 已完成 / `[~]` 在途中断 / `[ ]` 待开始 / `[!]` 阻塞缺席），写明合并哈希与结论。
2. **`docs/working-notes.md` 末尾**：追加最新收口段，**最后一行必须明确写明「下一候选：D-A-xxx（简要目标）」或「本轮后期规划队列已全部收口，仅余 B-004 阻塞」**。
3. **`docs/01-progress.md` 末尾**：追加收口记录、合并哈希补记与最新断点卡（含下一任务编号 `T-P8-02`、当前分支、未解决阻塞 `B-004`）。

### 4.2 外部巡检者（WorkBuddy 每 6 小时）判定与恢复协议
外部巡检者只需只读检查以下 5 项信号即可无歧义判断当前状态：

1. **检查工作树与分支**：`git status --short`、`git branch --show-current`、`git log --oneline -5`
2. **读取最新进度看板**：读取 `docs/LATE-STAGE-PLAN.md` 第二节进度表与「最后更新」时间戳
3. **读取最新续接锚点**：读取 `docs/working-notes.md` 末尾 40 行与 `docs/01-progress.md` 末尾 15 行
4. **检查是否有在途日志**：查看 `D:\work\toolchain\tmp\` 下最新 `da*.log` 的最后 5 行是否含 `EXIT=0`

**状态判定与处置矩阵**：

| 观测信号 | 状态判定 | 外部巡检者动作 |
|---|---|---|
| `git log` 最近 6 小时有新提交，且 `docs/LATE-STAGE-PLAN.md` 勾选数递增，工作树干净或正常在途 | **正常推进中** | 无需干预，记录最新已完成编号与 `develop` HEAD |
| 当前停在 `feature/T-P8-08-*` 分支超过 6 小时无新提交/日志更新，或最新 `da*-dc.log` 无 `EXIT=` 终结行，或工作树存在未提交改动 | **在途中断（需恢复）** | 触发续跑会话：指示 Agent 按本规划第三节从当前分支中断点恢复（先 `git status` / `git diff` 核对半成品，补跑门禁并合回 `develop`，不丢弃有效工作） |
| 位于 `develop`、工作树干净、仍有 `[ ]` 待执行候选且超过 6 小时无推进 | **额度/时间窗口中断（需恢复）** | 触发续跑会话：指示 Agent 读取 `docs/LATE-STAGE-PLAN.md` 与 `docs/working-notes.md` 末尾的「下一候选」，从首个 `[ ]` 项继续串行执行 |
| `docs/blockers.md` 新增待用户裁决条目，或 `docs/LATE-STAGE-PLAN.md` 出现新 `[!]` 人工断点 | **人工裁决阻塞** | 向用户汇报具体条款、冲突与可选方案，不自动绕过或改判据 |
| 进度表序号 0—7 全部 `[x]`、工作树干净、当前在 `develop`、仅剩 `B-004 / T-P8-02` 为 `[!]` | **本轮后期规划已达软件工程终态** | 无需继续盲跑；汇报最终状态（79/80，仅待真机解除 B-004 后补做 T-P8-02） |

---

## 五、完成定义（DoD）与诚实的未完成项清单

### 5.1 两层完成口径（严格区分，绝不混淆）

1. **本轮后期规划完成定义（无真机条件下的软件工程终态 DoD）**：
   - 本规划进度表序号 0—7（`PLAN`、`D-A-522` 至 `D-A-528`）全部勾选 `[x]` 且全部经 `--no-ff` 合回 `develop`、合并哈希均已补记；
   - `develop` HEAD 最近一次完整运行满足：
     - Android 全模块单测（`:client:android:testDebugUnitTest` + `:server:android:testDebugUnitTest`）**0 failures / 0 errors**，`:app:android:assembleDebug` **BUILD SUCCESSFUL**；
     - `openchatctl dev check` **13 阶段逐段 `[PASS]`、`ALL 13 STAGES GREEN`、`EXIT=0`**（含 CK-01—CK-14、CT-01—CT-21、CK-13 零隐私命中、CK-14 合规）；
   - 工作树干净（`git status --porcelain` 为空），无在途孤儿分支未合并改动，无未登记的待裁决冲突；
   - `docs/acceptance-report.md`、`docs/known-issues.md`、`docs/01-progress.md`、`docs/blockers.md` 与本文档相互一致且经自动化守卫全绿。
2. **冻结启动包 4.5 节完整项目交付完成定义（全量 80/80 DoD）**：
   - 在满足上述软件工程终态 DoD 的基础上，**还必须解除 `B-004`（接入至少一台低配 + 一台主流真实 Android 设备）**，真实执行 `T-P8-02`（第 15 节性能 / 电量 / 弱网指标）并补测 14 项含真机段 AC 的实机行为，使 80/80 任务全部达标且 41 项 AC 均有完整通过证据。
   - **诚实声明**：在 `B-004` 解除前，项目不可标记为「80/80 全量交付完成」，最高仅能标记为「**软件工程与自动化验证面全部收口（79/80 完成，唯一缺席 T-P8-02 / B-004 真机实测）**」。

### 5.2 诚实的未完成项与开放问题清单（截至规划制定日）

| 类型 | 编号 | 现状与诚实说明 | 计划解决条件 / 版本 |
|---|---|---|---|
| 缺席 WBS 任务 | `T-P8-02`（`B-004` / `KI-010`） | 物理真机缺失（无真实 Android 设备与实机测试环境），未执行、不伪造真机报告 | 真机可用后由用户授权补测（`0.2.0` 或补测批次） |
| 部分通过 AC（实机段） | AC-01 / 01A / 02 / 04 / 05 / 06 / 08 / 12 / 14 / 22 / 23 / 24 / 25 / 26（共 14 项） | 服务端 / 契约面及 Android 客户端/内嵌服务单测面均有自动化证据；实机交互、真机杀进程/异常停止/权限弹窗/跨机部署实机段受 `B-004` 维持部分通过 | 随 `T-P8-02` 真机实测补齐（其中 AC-02 扫码路由未在白名单登记、AC-01/08 头像签名客户端联调待真机） |
| 开放已知问题 | `KI-002` | `RateLimiter` 固定窗口计数驻留进程内存，单实例无影响，多实例需外置存储 | `0.2.0`（多实例需求时） |
| 开放已知问题 | `KI-009` | 跨机器同 `server_id` 双实例无法纯本地机械检测（已具备同根锁 / 认领锁 / 退役拒启三层机制） | `0.2.0`（跨机租约增强） |
| 开放已知问题 | `KI-011` | 推送设备令牌登记面已清偿，仅真实推送厂商通道（FCM / 厂商 SPI）未接入（需外部凭据与公网出网，本机不可验证） | `0.2.0`（真实厂商适配器） |
| 开放已知问题 | `KI-012` | 容器 / systemd / Windows 服务三端部署与旧二进制跨版本升级由 `DeploymentMatrixTest` 覆盖，本机无 Docker/Linux 宿主未做实机拉起 | `0.1.1`（具备 Docker/Linux 环境补演练） |
| 开放已知问题 | `KI-013` | 语音转写五态与容错由 `simulated` 适配器覆盖，真实 ASR 服务适配器未接入 | `0.2.0`（真实 ASR 适配器） |
| 开放已知问题 | `KI-018` | 附录 I 未接线运行期变量已清偿 8 项并由 `test_config_usage_guard.py` 双向封闭冻结，剩余 7 项待后续功能与契约落地后接线 | `0.2.0`（逐变量接线） |
| 观察项（非缺陷） | `NIT-1`（审查第 38 轮） | `AppViewModel` 中 `imageUploadJob` / `voiceUploadJob` 跨线程读写非 volatile（已有 `_state` 标志二道守卫） | 维持观察；如在后续审计坐实竞态再立项 |
