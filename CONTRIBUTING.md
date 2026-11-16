# 贡献指南（openchat）

本文面向代码、契约、文档与测试贡献者。项目按 Apache-2.0 发布（见 `LICENSE` / `NOTICE`）。

## 1. 开始之前

- 阅读 `README.md`、`docs/01-progress.md` 与 `docs/deployment.md`。
- 契约唯一真相源是 `contracts/`；`contracts/generated/` 只读，禁止手改。
- 运行时配置统一 `OCH_` 前缀，配置字典见 `config/` 与 `docs/`；不要发明未登记变量。
- 错误码统一 `OCH-` 前缀，未登记的错误码 / 事件 / 路由一律不实现（白名单硬门禁）。

## 2. 分支与提交

| 分支 | 用途 |
|---|---|
| `main` | 可发布状态，只接受 `release/*`、`hotfix/*` 合并 |
| `develop` | 日常集成，接受 `feature/*` 合并 |
| `feature/T-P<阶段>-<编号>-<简述>` | 单个任务，从 `develop` 切出并合回 |

- 禁止直推 `main` / `develop`（pre-commit 钩子会拒绝）。
- 提交信息必须以 `T-P<阶段>-<编号>: ` 开头（例如 `T-P8-05: 发布元数据`）。
- 一个任务至少一次提交；合回 `develop` 前 `openchatctl dev check` 必须全绿。

## 3. 本地验证

```bash
openchatctl dev check
```

`dev check` 覆盖 CK-01—CK-14：契约生成可复现、迁移基线、单元 / 集成 / 契约测试、
能力对等差分、反模式静态扫描、脱敏扫描与版本管理合规。任一阶段失败退出码为 4。

Kotlin 测试（示例）：

```bash
gradle :server:jvm:test --tests openchat.server.AppRoutesTest --console=plain
```

Python 单元测试：

```bash
python -m unittest discover -s tests/unit -p "test_*.py"
```

## 4. 隐私与密钥纪律

- **禁止提交任何真实密钥、口令、令牌、私钥或用户数据**。示例只能写变量名，
  值使用占位符（如 `<REDACTED>`）。
- 构建 / 运行期密钥只存在于部署环境变量或构建机本地，不进入仓库、日志、备份与截图。
- 提交前确保 CK-13 脱敏扫描通过（`dev check` 第 12 阶段）。
- 安全问题的报告方式见 `SECURITY.md`，不要用公开 issue 披露漏洞细节。

## 5. 契约变更流程

1. 只修改 `contracts/` 下的源文件（schema / openapi / asyncapi / errors / events / allowlist）。
2. 运行 `openchatctl contract generate`，再运行 `openchatctl contract check` 确认逐字节可复现。
3. 在 `contracts/CHANGELOG.md` 登记变更 ID、关联任务、破坏性判定与兼容性影响；
   additive 变更不得改变既有必填集 / 字段语义。
4. 白名单、路由文档（`docs/api/routes/`）与客户端能力必须同批更新。

## 6. 测试与验收

- 新能力必须有自动化测试；测试失败不得删除用例或放宽判据。
- 涉及 AC / CT 判据的变更，必须在 `docs/acceptance-report.md` 或其阶段门禁记录中留痕。
- 文档变更需与代码同批提交，避免文档漂移。

## 7. 发布

发布步骤、签名与校验和流程见 `docs/release.md`。发布相关工作由维护者执行，
不接受在 PR 中提交签名产物或密钥材料。
