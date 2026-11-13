# openchat 实施工作日志

按 T 任务记录实际动作、验证证据与决策。每次定时运行在文末追加一节。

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
