# openchat 工程规则（本目录优先，Antigravity / 通用 Agent 入口）

适用范围：`D:\work\openchat` 及其子目录。工程已于 2026-11-13 从旧盘迁移至此，旧目录仅作迁移备份、不再写入。上级目录中关于 dsh、pm2、Magpie 网关、记忆库、其他项目的现场规则与本工程无关；实施期间不得据此重启、停止或修改任何服务与进程。当前实施主体为 Google Antigravity，网络出口与账号地区须匹配 Antigravity 支持地区（当前已切至日本），否则对话 API 会被地区校验拒绝。

## 唯一开工入口

`D:\work\openchat-baseline\星语-openchat-实施启动包-v1.2-可执行性修订.md`

每次新会话先完整读取该启动包再动手。实施范围是计划书全部 80 个 T 任务：当前 **79 项已完成，仅 T-P8-02 因 B-004 真机缺失缺席（未执行、不伪造）**，现处于 T-P8-08 终态质量加固阶段。每次会话从 `docs/01-progress.md`、`docs/working-notes.md`（末尾为最新交接）、`git log` 与断点登记续接，不重复已完成任务，不自行扩大范围到首版之外。

## 只读冻结基线

- 星语-openchat-产品与技术规划-v1.1.3-可执行性修订.md（规格，唯一有效）
- 星语-openchat-开发实施计划书-v1.0.2-可执行性修订.md（计划书）
- 星语-openchat-接口统一规范与维护手册-v1.0.1-可执行性修订.md（手册）
- 星语-openchat-实施启动包-v1.2-可执行性修订.md（当前唯一开工入口）

以上四份均位于 `D:\work\openchat-baseline\`，为冻结快照，禁止就地修改；archive 子目录下的旧版本仅为历史存档，不得作为实施依据。冲突裁决顺序：规格 v1.1.3 > 计划书 v1.0.2 > 手册 v1.0.1 > 启动包 > 本文件。冻结后需求变更须另起新版本并重查引用与验收；本轮交接不升版本、不改三件套。

## 硬约束摘要

1. 按计划书第 7 节从 T-P0-01 到 T-P8-08 串行实施，同一时间只做一个任务；每项满足 DoD 后立即推进下一项。当前仅余终态加固与 T-P8-02（真机缺席，维持）。每阶段五项产物与对应 AC 全过后直接进入下一阶段，不等待人工放行。
2. 白名单硬门禁：未登记的接口、字段、错误码、事件一律不实现；错误码前缀 OCH-；全局不可变 ID 统一 UUID v7；运行时配置统一 OCH_ 前缀；契约源 `contracts/` 为唯一真相源，`contracts/generated/` 只读。
3. 信息脱密：未脱密内容禁止进入任何提交及历史，禁止先上传再删除，脱密后才可上传；CK-13、CK-14 失败退出码 4 禁止合并。提交信息、文档、注释中禁止出现用户主目录等本机绝对路径，一律用相对路径或文件名。
4. 版本可追溯：`feature/T-P<phase>-<nn>-<slug>` 分支，禁止直推 main / develop，语义化 tag 与契约版本、CHANGELOG、兼容性基线对齐，`dev trace` 可回溯。提交信息首行以 `T-Px-yy: ` 开头（终态加固用 `T-P8-08: `）。
5. 代码质量：禁止空接口、桩实现、冗余死代码、无意义循环；实现必须可运行、可验证。修复缺陷遵循先红后绿：先补行为判据单测（负向验证），再改实现。
6. 本地读写与持久化：所有运行期数据收拢到唯一数据根目录 OCH_DATA_DIR，内部固定子目录隔离，备份输出目录在根目录之外，数据目录不含密钥。
7. 模块联调：按手册 12.9 全链路 E2E 链路表逐段打通，断点写入断点登记表，不做猜测式拼接。
8. 首版范围：不做跨服务器联邦、实时语音视频通话、支付、直播、陌生人匹配、平台级公开广场推荐；不内嵌大模型；中文名「星语」不进入包名、API 路径与代码标识符。

## 会话与续跑协议

- 每次会话开头依次读：`docs/01-progress.md`（断点卡与阶段小计）→ `docs/working-notes.md` 末尾（最新交接与去重提醒）→ `docs/blockers.md` → `git log --oneline -12` → 定位首个待办项。
- 一次只做一个候选，在 `feature/T-P8-08-*` 分支上做：先写判据单测跑出红 → 实现转绿 → 全模块测试 + app assembleDebug → `dev check`（13 阶段全绿）→ 决策/进度/证据笔记 → commit → `--no-ff` 合回 `develop` → 补记合并哈希。
- 每项至少一次提交；收尾把「下一任务编号 / 当前分支 / 未解决阻塞」写入 `docs/01-progress.md` 与 `docs/working-notes.md`，供下次会话零成本续接。
- 不要向用户提问。需要用户决策的，写入 `docs/blockers.md` 单列清单后跳过该子项，继续不受依赖影响的任务。
- 普通构建、测试、CK 或联调失败：先诊断修复并重跑，不得因此结束整个项目。注意 git 子进程偶发 `0xC0000142` 抖动，重跑一次再判定。
- 每轮资源将尽前保存安全断点，不留半完成、未提交的改动。

## Android 构建环境（关键，勿违反）

- Android SDK 已全量安装：`D:\tools\android-sdk`（cmdline-tools / platform android-36 / build-tools 36.0.0 / platform-tools）。JDK 21 在 `D:\tools\jdk21\`，Gradle 8.14.2 在 `D:\tools\gradle-8.14.2\`，依赖缓存 `D:\work\toolchain\gradle-home`。
- SDK 环境变量**只在单个 Android 任务的子 shell 内局部设置**（`JAVA_HOME`、`ANDROID_HOME`/`ANDROID_SDK_ROOT`、`ANDROID_USER_HOME`、`GRADLE_USER_HOME`、`TEMP`/`TMP`/`TMPDIR`/`JAVA_IO_TMPDIR` 全部指向 D 盘）。**绝不写入系统环境变量或任何 env 脚本**——全局注入会让 `dev check` 的全模块 `gradle test` 纳入空壳模块而失败。Android 模块保持 `settings.gradle.kts` 条件包含现状。
- 依赖缺失不要自行下载或替换系统级组件；先看 `D:\work\toolchain\` 是否有可用版本，仍缺则写进 `docs/blockers.md` 后跳过相关任务。

## 禁止事项

- 不修改 `D:\work\openchat-baseline\` 下任何文件。
- 不在本工程内执行 `pm2`、重启网关、改动其他项目目录或用户配置目录。
- 不 `git push` 到任何远端（当前无远端），不创建 GitHub 仓库，不提交任何含隐私或密钥的内容。
- 不为了让测试通过而放宽 AC / CT 判据，不删除失败用例；需改契约或判据的停下登记待裁决。
- **文件写入边界**：除本工程目录 `D:\work\openchat\` 外，只允许写 `D:\work\toolchain\`。工具盘、旧盘、用户主目录下其他位置一律只读——可读可调用可执行文件，但禁止删除、覆盖、移动或重命名其中文件。
- 禁止执行任何形式的递归强制删除（`Remove-Item -Recurse -Force`、`del /s`、`rm -rf`）作用于工程目录与工具缓存目录之外的任何路径。
