# openchat 交接书（Claude Code 长跑 → Google Antigravity）

生成时间：2026-12-03。用途：实施主体切换后，Antigravity 新会话据此零成本续接。本文件是交接索引，规则以根目录 `AGENTS.md` 为准，开工指令以冻结启动包为准。

## 一、当前真实状态（截至 HEAD）

| 项 | 值 |
|---|---|
| 工程根目录 | `D:\work\openchat` |
| 冻结基线根目录 | `D:\work\openchat-baseline`（只读，四份快照 + archive 历史）|
| 当前分支 | `feature/T-P8-08-d-a519-restore-token` |
| 当前 HEAD | 以 `git log -1` 实时为准（切换时约 `904253b`）|
| 工作区 | 干净（porcelain 空），无在途半写改动 |
| 80 个 T 任务 | **79 完成 / 1 缺席**；唯一缺席 T-P8-02（B-004 真机缺失，未执行、不伪造报告）|
| 当前阶段 | T-P8-08 终态质量加固（并发/账号隔离缺陷的 D-A 决策链），非新增功能 |
| 阶段门禁 | P0—P8 九份齐备；AC 41 项如实登记 |
| 提交总数 | 约 1100+，以 `git rev-list --count HEAD` 为准 |

**注意**：Claude Code 长跑链路已由用户于 2026-12-03 人工停止（计划任务 Disabled、STOP.flag 在位、进程全停）。现在由 **Antigravity 单点实施**，不要再启动旧链路，避免并发写冲突。若需恢复旧链路由用户决定。

## 二、开工必读顺序（每次新会话第一步）

1. `AGENTS.md`（根目录，硬约束与写入边界）
2. `D:\work\openchat-baseline\星语-openchat-实施启动包-v1.2-可执行性修订.md`（唯一开工入口）
3. `docs/01-progress.md`（断点卡 + 阶段小计）
4. `docs/working-notes.md` **末尾**（最新交接、候选、去重提醒——文件已 1.4 万行，只读尾部即可）
5. `docs/blockers.md`（未解除断点）
6. `git log --oneline -12`（近期提交与合并哈希）

裁决顺序：规格 v1.1.3 > 计划书 v1.0.2 > 手册 v1.0.1 > 启动包 > AGENTS.md。三件套冻结，不就地改、不升版本。

## 三、续跑工作流（每个候选一项，严格串行）

一次只做一个 D-A 候选，在 `feature/T-P8-08-*` 分支上：

1. 写行为判据单测 → 定向跑出**红**（负向验证，证明缺陷真实存在）
2. 实现修复 → 定向转**绿**
3. 全模块测试（client + server）+ `app:android:assembleDebug`
4. `dev check`：13 阶段全绿、EXIT=0（unit 985/0、contract 23/0、CK-13 扫描零命中、CK-14 OK）
5. 决策记录 / 进度表 / 证据笔记落盘
6. commit（首行 `T-P8-08: ...`）→ `--no-ff` 合回 `develop` → 补记合并哈希
7. 在 `docs/working-notes.md` 末尾追加收口段与「下一候选」

偶发 git 子进程 `0xC0000142` 抖动导致 dev check 首跑 EXIT=4，是环境问题，重跑一次再判定，不要误判为代码失败。

## 四、待修复清单（从 working-notes 尾部梳理，动手前复核最新状态）

以下为最近审查交接中**尚未确认收口**的项；已收口的（D-A-510/511/512/513/515/517/518 主路径、failLocalAuth 七分支守卫）**勿重复修**，以 working-notes 尾部「去重提醒」为准。

| 优先级 | 项 | 位置/现象 | 状态 |
|---|---|---|---|
| 进行中 | D-A-519 | `restoreStoredSession` 不推进 authToken，旧 login attempt 误关恢复连接 | 实现 + 定向红/绿已完成（提交 `904253b`）；**待**：全模块 → dev check → commit → `--no-ff` 合 develop → 补哈希 |
| SUGGESTION-1 | D-A-510 判据位置 | `ownsMediaBatch` 判据在写回之外，pending 行与 voiceClips 写回未进 `_state.update` | 待裁定是否需补判据位置 |
| SUGGESTION-2 | D-A-511 负向测试 | 负向测试 premise 因 openLive 持有监视器而不成立（虚假保证），建议变异测试实证 | 待处理 |
| NIT-1 | 观察项 | `AppViewModel` imageUploadJob/voiceUploadJob 跨线程读写非 volatile | 非现存缺陷，观察即可 |
| 候选 | D-A-514 | `server/android` 服务启动/停止与并发写状态竞态审计 | 仅审计，需先坐实可复现缺陷再开分支 |
| 候选 | D-A-516 | `client/android/data/LiveConnection.kt` 可复现竞态审计 | 仅审计，需先坐实再修 |
| 候选 | D-A-520 | 录音/上传生命周期后续候选 | 待开工 |

**硬缺口**：T-P8-02（B-004 真机兼容/性能/电量/弱网，第 15 节指标）是物理真机测试，无真机/模拟器，**维持缺席、不伪造报告**。这是唯一未完成 T 任务，非实现缺陷。

## 五、Android 构建环境（关键约束）

- SDK：`D:\tools\android-sdk`；JDK 21：`D:\tools\jdk21\`；Gradle 8.14.2：`D:\tools\gradle-8.14.2\`；依赖缓存 `D:\work\toolchain\gradle-home`。
- 环境变量**只在单个 Android 任务子 shell 内局部设置**（JAVA_HOME / ANDROID_HOME / ANDROID_SDK_ROOT / ANDROID_USER_HOME / GRADLE_USER_HOME / TEMP / TMP / TMPDIR / JAVA_IO_TMPDIR 全部指向 D 盘）。**绝不写系统环境变量或任何 env 脚本**——全局注入会让 `dev check` 的 `gradle test` 纳入空壳模块而失败。`settings.gradle.kts` 保持条件包含现状。
- 构建配置已修好并提交：root `build.gradle.kts` 四插件 apply false、两 android 模块 `buildToolsVersion=36.0.0`、`gradle.properties`（android.useAndroidX=true）。勿重复修。

## 六、禁止事项（红线）

- 不改 `D:\work\openchat-baseline\` 任何文件；不升版本、不改三件套。
- 不放宽 AC / CT / 契约判据，不删失败用例；需改契约的停下登记待裁决。
- 不 `git push`、不建远端仓库、不提交隐私/密钥内容（CK-13/14 退出码 4 硬门禁）。
- 提交信息、文档、注释禁止出现用户主目录等本机绝对路径，一律相对路径或文件名。
- 写入边界：仅 `D:\work\openchat\` 与 `D:\work\toolchain\`，其余路径只读。
- 禁止递归强制删除（`rm -rf` / `Remove-Item -Recurse -Force` / `del /s`）作用于上述两目录之外。
- 不启动 Claude Code 旧长跑链路（已停），避免双写。

## 七、Antigravity 网络前提（已排除的坑）

Antigravity 同时校验「账号归属地」与「网络出口 IP 地区」，二者须都在支持列表且一致。当前账号改日本 + 出口切日本节点（东京）后，`User location is not supported` / 403 已消失，`streamGenerateContent` 正常。若日后对话再次地区报错，检查出口 IP 与账号地区是否仍匹配，而非改代码。
