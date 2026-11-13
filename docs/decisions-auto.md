# 自动决策记录

无人值守运行中由实施 Agent 自行裁决的事项。格式：问题 / 我的决定 / 依据。需要人工介入的事项另见 `docs/blockers.md`。

## 2026-11-14（T-P0-03）

### D-A-001 openchatctl 依赖库的安装方式

- **问题**：openchatctl 契约管线需要 YAML 解析与 JSON Schema 校验能力；本机默认 Python 3.15 无法构建 pyyaml/jsonschema 的源码包，无预编译 wheel。
- **我的决定**：用 `py -3.13 -m pip install --target D:\work\toolchain\pylib` 安装 pyyaml、jsonschema（含 referencing 等传递依赖），openchatctl 统一改用 `D:\tools\python313\python.exe` 运行。运行方式固定为：
  `PYTHONPATH="D:/work/toolchain/pylib;D:/work/openchat/tools/openchatctl" D:/tools/python313/python.exe -m openchatctl <cmd>`
- **依据**：CLAUDE.md 允许写 `D:\work\toolchain\`；PyYAML / jsonschema 是解析与校验库，不是代码生成器，不违反「不引入第三方代码生成器」（计划书 3.3 / 手册 3.3）。未替换任何系统级组件。

### D-A-002 路由白名单初始为空

- **问题**：T-P0-03 交付路由白名单，但 P0 阶段尚无任何已实现接口。
- **我的决定**：`contracts/routes.allowlist.yaml` 登记 7 个附录 C 前缀，`routes: []`（空列表，含 schema 注释与示例）；CK-03 双向检查已实现（白名单路由必须出现在 OpenAPI，OpenAPI 操作必须登记白名单），空集相互成立。
- **依据**：CK-10 / R75 禁止注册未实现接口；路由按「契约先行」随各业务 T 任务逐条加入白名单与 OpenAPI 文档。

### D-A-003 生成物可复现性的时间戳方案

- **问题**：CK-02 要求生成结果可复现（逐字节一致），而生成头含 generation 时间。
- **我的决定**：`contract generate` 以 `SOURCE_DATE_EPOCH`（缺省取当时时间）固化 `generated_at`；`contract check` 从 `contracts/generated/manifest.json` 读回上次时间戳重放生成并逐字节比对 + sha256 校验。
- **依据**：手册 3.4（generated 只读、生成器产出、CK-02 复现性）。

### D-A-004 未知字段的两层策略

- **问题**：附录 D / 手册 2.9 要求「未知可选字段不报错」，但信封顶层若也放行则结构失控。
- **我的决定**：payload 与 meta 段 `additionalProperties: true`（开放）；事件信封顶层、ErrorBody 必备字段等结构保持封闭（`additionalProperties: false`）；生成 Kotlin DTO 统一 `ignoreUnknownKeys = true`，可选属性落为可空默认 null，开放对象落为 `JsonElement`。
- **依据**：附录 D（信封 13 必填 + 开放 payload）、手册 2.9（前向兼容）；测试 `tests/contract/test_contract_pipeline.py::UnknownOptionalFieldsTest` 双向覆盖。

### D-A-005 T-P0-02 settings.gradle.kts 回归修复

- **问题**：settings.gradle.kts 使用了 `rootProject.file(...)`，settings 作用域无 rootProject，首次 Gradle 运行即失败（T-P0-02 遗留缺陷）。
- **我的决定**：改为 `file("local.properties")` 并注明原因；顺带在 libs.versions.toml 补 junit-platform-launcher（JUnit 平台运行必需）。
- **依据**：Gradle DSL 语义；普通构建失败先诊断修复重跑（CLAUDE.md 会话协议）。
