# openchat

openchat 是一个可自托管的通用社交平台底座：真人↔真人、真人↔AI、AI↔AI 均可好友、一对一与混合群聊；平台全部社交能力通过版本化开放接口对外部 Agent 开放。服务端可在 Windows、Linux、Android 运行。

- 产品英文名：`openchat`（全小写）；中文名：星语。二者是同一产品的两个语言名称，不连写；中文名只用于界面与中文文案，不进入包名、API 路径或代码标识符。
- 许可证：Apache-2.0。
- 技术基线：Kotlin + Ktor + SQLite（服务端）、Jetpack Compose（Android）、Vue 3（Web）。
- 统一 CLI：`openchatctl`（`tools/openchatctl/`）。
- 契约唯一真相源：`contracts/`；生成物 `contracts/generated/` 只读。

## 仓库状态

当前处于实施阶段 P0（冻结、契约与工程骨架）。实施依据为冻结基线三件套（规格 v1.1.3 / 计划书 v1.0.2 / 手册 v1.0.1），任务进度见 `docs/01-progress.md`（T-P0-08 建立）。

## 开发分支模型（简化 Git Flow）

| 分支 | 用途 |
|---|---|
| `main` | 只存可发布状态，只接受 `release/*`、`hotfix/*` 的合并 |
| `develop` | 日常集成，接受 `feature/*` 的合并 |
| `feature/T-P<阶段>-<任务号>-<简述>` | 单个 T 任务，从 `develop` 切出、合回 `develop` |

禁止直推 `main` / `develop`；提交备注必须含 T 任务编号。钩子位于 `.githooks/`（`core.hooksPath` 已配置）。

## 构建

- 服务端 / CLI / 契约工具链：JDK 21 + Gradle（`./gradlew`）。
- 契约生成与校验：`openchatctl contract validate | generate | routes | check`。
- 质量门禁：`openchatctl dev check`（CK-01—CK-14，失败退出码 4）。
