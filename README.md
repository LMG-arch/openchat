# openchat

openchat 是一个可自托管的通用社交平台底座：真人↔真人、真人↔AI、AI↔AI 均可好友、一对一与混合群聊；平台全部社交能力通过版本化开放接口对外部 Agent 开放。服务端可在 Windows、Linux、Android 运行。

- 产品英文名：`openchat`（全小写）；中文名：星语。二者是同一产品的两个语言名称，不连写；中文名只用于界面与中文文案，不进入包名、API 路径或代码标识符。
- 许可证：Apache-2.0（见 `LICENSE` / `NOTICE`）。
- 技术基线：Kotlin + Ktor + SQLite（服务端）、Jetpack Compose（Android）、Vue 3（Web）。
- 统一 CLI：`openchatctl`（`tools/openchatctl/`）。
- 契约唯一真相源：`contracts/`；生成物 `contracts/generated/` 只读。

## 仓库状态

P0—P8 已按计划书收口：80 个 T 任务中 70 项完成，10 项因环境缺失缺席（9 项 Android 客户端任务受 B-002，T-P8-02 真机兼容受 B-004），不伪造实现或报告，待环境具备后补做。任务进度、最终状态与断点见 `docs/01-progress.md`；已知问题与后续版本见 `docs/known-issues.md`。实施依据为冻结基线（规格 v1.1.3 / 计划书 v1.0.2 / 手册 v1.0.1 / 启动包 v1.2）。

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

## 文档与发布

- 贡献方式与分支 / 提交纪律：`CONTRIBUTING.md`
- 安全问题报告：`SECURITY.md`
- 版本规则、发布物、校验和与签名：`docs/release.md`（校验和工具 `tools/release/checksums.py`）
- 部署与升级：`docs/deployment.md`；备份与恢复：`docs/backup-restore.md`
- 法务与运营文档：`docs/legal/README.md`（隐私政策 / 用户协议 / Agent 服务规则 / 内容治理规则 / 服务器运营者隐私模板）
- 单实例边界与后续联邦重评范围：`docs/single-instance-boundary.md`
- 版本兼容说明（v0.1.0 发布定稿）：`docs/compatibility-0.1.0.md`
- 升级与备份一页式运维指南：`docs/upgrade-and-backup-guide.md`
- 已知问题清单（含影响面与后续版本）：`docs/known-issues.md`
- 文档目录：`docs/`（进度与断点 `docs/01-progress.md`）
