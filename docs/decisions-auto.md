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

## 2026-11-14（T-P0-04）

### D-A-006 T-P0-04 不修改 contracts/（无 HTTP 面）

- **问题**：T-P0-04 产物是迁移文件、迁移版本表、SQLite 引导与备份快照接口；任务判据明确「不要求提前实现服务器元信息接口」。迁移中的实体（ServerIdentity / BackupManifest / ApiRequest / ThemeDefinition）是否要登记进 contracts/？
- **我的决定**：不修改 `contracts/`。这些是数据库实体而非接口 / 事件 / 错误码字段；白名单硬门禁（CK-03/04）约束的是接口与响应字段。实体字段以规格第 11 节 + 附录 F 为源，落地为 `docs/data/schema.md` 登记，并由测试逐表断言实际列集合一致（防漂移）。路由白名单保持为空，随 T-P1-07 等接口任务逐条登记。
- **依据**：计划书 5.2（迁移批次定义实体）、10.1 第 2 步豁免口径、CK-03/04 的作用范围。

### D-A-007 持久化层错误码映射（不发明新码）

- **问题**：错误字典中无「数据库完整性失败」「配置路径非法」「备份目录越界」的专用码，而 R03 禁止发明错误码。
- **我的决定**：全部映射到已登记码并在异常消息中点名变量 / 文件：配置类（OCH_DATA_DIR 相对路径、根目录内 secrets/backups、单独设置派生变量）→ OCH-1007；迁移失败、已应用迁移哈希漂移、降级运行、完整性校验失败、WAL 启用失败 → OCH-7002；快照失败 / 备份目录在数据根内 / 拒绝覆盖 → OCH-7001。完整映射表见 `docs/data/schema.md`。
- **依据**：手册 2.5 段位定义（1xxx 输入 / 7xxx 平台）与各码 rule 文案；若后续需要更细粒度平台码，走手册 9.4 登记流程，不就地新增。

### D-A-008 测试临时目录落在构建输出内

- **问题**：JUnit `@TempDir` 默认用系统临时目录（C:\Users\Admin\AppData\Local\Temp），而工程规则限定可写范围为本工程目录与 D:\work\toolchain\。
- **我的决定**：自建 `TestDirs`，所有测试数据写入 `<module>/build/test-data/`（构建输出，已被 .gitignore 排除），并在用例后清删。
- **依据**：CLAUDE.md 文件写入边界；build/ 不属运行期数据，不入 Git。

## 2026-11-14（T-P0-05）

### D-A-009 工具链注入变量使用 OPENCHATCTL_ 前缀，不进入 OCH_ 字典

- **问题**：`dev test --suite unit` 的 JVM 层需要定位 Gradle 与 JDK，而本机工具链不在系统 PATH；若新增 `OCH_GRADLE_HOME` 之类变量就扩展了冻结的附录 I 配置字典（R03 / CFG 白名单）。
- **我的决定**：工具私有变量一律 `OPENCHATCTL_` 前缀（`OPENCHATCTL_GRADLE_HOME` / `OPENCHATCTL_JAVA_HOME`），属于 CLI 工具装配，不是运行时配置；`OCH_` 字典不增项。缺 Gradle 时报错并指回 `docs/01-progress.md` 环境事实（R25：不自行下载安装）。
- **依据**：规格附录 I 为唯一配置字典；手册 R19 / R25。

### D-A-010 CK-08 禁止能力规则表放数据文件

- **问题**：CK-08 静态扫描的规则（R11 禁止能力关键词）若写死在扫描器代码里，扫描器扫到自身源码会永远自命中，规则也无法在不改代码的情况下维护。
- **我的决定**：规则表外置为 `tools/openchatctl/openchatctl/forbidden_capabilities.json`（13 条中英模式），扫描器只读数据文件；扫描范围限定 `server/ app/ web/ tools/` 的代码扩展名文件。
- **依据**：手册 R11 / P46+；CK-08「静态规则 + 人工复核」双轨中自动部分的实现方式。

### D-A-011 CK-13 扫描器初始规则为值形态子集，合成夹具逐条登记豁免

- **问题**：手册 12.1 的 20 类隐私分类中，名称 / 消息正文 / 媒体等类别在 P0 无值形态可匹配；守卫失效用例又必须在测试里放已知样例（假密钥 / 假手机号 / 假路径），否则守卫无法证明有效。
- **我的决定**：T-P0-05 先落地值形态可检测的 5 条规则（PEM 私钥、手机号、用户目录绝对路径、内部工作区路径、密钥形赋值），完整分类清单与脱敏字典随 T-P0-07（附录 I / H23）补齐；测试夹具的合成假数据（R66 允许形式）按 R67 / 12.4 逐条登记进 `docs/privacy-exemptions.json`（含原因 / 范围 / 有效期 / 复核人），不开全局豁免。
- **依据**：手册 12.1—12.4、R66 / R67、T-P0-07 任务边界。

## 2026-11-14（T-P0-06）

### D-A-012 config check 只做名称级校验，I.14 禁止项由字典成员性收编

- **问题**：`openchatctl config check` 要校验什么？若对值做内容扫描，配置文件合法地携带绝对路径（OCH_DATA_DIR / OCH_MEDIA_DIR 等），隐私规则会误报；若单建 I.14 禁止清单模式表，又会与「未登记变量」检查重复。
- **我的决定**：字典转写为机读数据文件 `config_dict.json`（CFG-01—64 变量名，逐项取自冻结规格 I.4—I.13 组标题）；检查只做名称级：`OCH_` 前缀、字典成员性、跨文件重复声明。I.14 禁止变量（社交行为级发言配额、AI—AI 链阻断、自动内容识别开关、联邦开关等）本就不在字典内，出现即「未登记变量」失败，无需单独模式表。值内容不做校验——tracked 配置文件由 CK-13 提交时全量扫描覆盖。
- **依据**：附录 I / I.14；R67（不开目录级豁免）；CK-13 同一规则集原则。T-P0-07 的「示例与配置字典逐项一致」判据直接复用本命令验证。

### D-A-013 dev trace 断链判据的 P0 口径

- **问题**：R73 可回溯链要求 tag → 发布产物，但 P0 尚无任何发布；若把缺 tag 判为断链，P0 阶段所有提交都退出码 4，命令不可用。
- **我的决定**：断链（退出码 4）只判三处真实断点：提交无可回溯 T 编号、进度表无该 T 行、CHANGELOG 无该 T 条目；「编号引用」缺失只报告不判死（框架类任务可能无 CFG/AC 引用）；无 tag 报告为「未发布（P0 无 tag，非断链）」，首次发布后该链接自然接上。
- **依据**：R73 / 手册 12.6；最保守可执行口径，不放宽已通过阶段的任何判据。

## 2026-11-14（T-P0-07）

### D-A-014 CFG-39/40/41 模板不预填数值

- **问题**：启动包 v1.2 第 2 节说「默认配置模板可按 30 / 20 / 30 预填」，而规格 I.10 对 CFG-39/40/41 明确「字典只给变量名与用途，不给任何数值」「缺失、非正整数时启动失败并点名变量名」。
- **我的决定**：按冲突裁决顺序（规格 > 启动包）取最保守执行：`config/pagination-idempotency.example` 中三项留空并注明「必须由部署配置显式提供，本模板不预填数值」。启动包用的是许可性「可」，不预填不违反它；预填反而弱化「缺失显式报错」的演示意图。
- **依据**：规格 I.3 第 3 条（缺失即报错）、I.10 组说明；启动包 v1.2 第 2 节。

### D-A-015 脱敏字典与规则集落在 contracts/privacy.yaml，四道共用

- **问题**：手册第 12 节记录表把「脱敏规则集与四道校验记录」登记在 `contracts/privacy.yaml`；T-P0-05 时规则还硬编码在 privacy.py 里，四道共用同一规则集缺少机器可读的唯一登记处。
- **我的决定**：新增 `contracts/privacy.yaml`（12.1 隐私分类 7 类 + R66 允许 / 禁止脱敏形式 + 5 条值形态规则 + 豁免登记文件指引）；privacy.py 改为从该文件加载规则（规则标签即豁免登记引用键，改名视为规则变更）；`privacy publish-check`（第四道）一并实现：机械检查（扫描干净 + 豁免未过期）通过后输出 7 类人工逐项确认清单。
- **依据**：手册 12.1—12.4、R63—R68、第 9 节记录表；T-P0-07 交付判据「隐私分类清单与脱敏字典模板」。

## 2026-11-14（T-P1-03）

### D-A-016 Agent 凭证有效期为必填参数，不接受「永不过期」

- **问题**：`AgentCredentialService.issue` 的有效期参数如何取值？附录 I 未登记凭证有效期变量（CFG 字典冻结 64 项，不得新增 `OCH_CREDENTIAL_TTL_*`），而规格 11 与认证基线要求「凭证必须绑定唯一账号 ID、权限集合、来源标注和过期时间」。
- **我的决定**：`ttlSeconds` 为必填参数（无默认值、类型不可空、必须为正整数）；`verify` 对 `expires_at` 为空的行按已过期拒绝（fail closed）——签发入口强制写入过期时间，空值只可能来自绕过签发入口的手改 / 导入数据，不得放过永不过期凭证。有效期的具体数值由调用方（后续 API 层任务）显式提供；若届时需要部署级配置，走手册 9.4 登记流程扩展字典，不在领域层就地发明。
- **依据**：规格 7.3 / 11 / 17.1 认证基线（过期时间为必携字段）、FR-ACC-012；CLAUDE.md 硬约束 2（白名单硬门禁，未登记变量不实现）；冲突裁决取最保守（拒绝永不过期凭证）。

### D-A-017 迁移编号相对计划书 5.2 批次表顺延

- **问题**：计划书 5.2 把 M011—M013 分给 Relation 批次（T-P1-05），但 T-P1-02 已用 M011 建 `password_credential`（规格认证基线要求的表，不在 5.2 的 M005—M010 实体清单内，且已应用迁移不可改写），本任务 M012 又为 `agent_credential` 追加列。
- **我的决定**：迁移编号按实际实施顺序顺延，不改写已应用迁移；后续批次实体集合与判据完全保持计划书 5.2 原文（Relation 批次落 M013—M015，M014—M018 的 Conversation/Message 等批次相应后移）。判据（关键约束 / 验收查询）不因编号顺延而放宽。
- **依据**：迁移不可变（MANIFEST 哈希核对 / R30）；计划书 5.2 批次表定义的是实体与判据，非不可变的编号绑定；每批实体集合逐一对账在 docs/data/schema.md 维护。

## 2026-11-14（T-P1-06）

### D-A-020 发现材料的线格式键名、解析错误码与无状态口径

- **问题**：(1) 二维码 / 邀请材料的 JSON 键名大小写：冻结基线未登记二维码载荷字段名（10.6 只规定必须编码服务器来源与账号 ID）。(2) 材料非法（未知键 / 缺字段 / type 不符 / 非 JSON / 非法 Base64URL）套用哪个已登记错误码？(3) 签发的邀请材料是否入库登记？
- **我的决定**：(1) 键名取 snake_case（`server_id` / `account_id` / `cert_fingerprint` / `base_url`），与手册 2.x 线格式统一约定（meta 字段全 snake_case）一致；`@SerialName` 显式标注，键序即属性序、逐字节可复现。(2) 统一 OCH-1007（字段值超限或类型不符）语义，不发明新码；跨服标识仍走 OCH-3003（与关系域同码同口径）。(3) 材料无状态不入库：持有者自行分发，可发现性由账号状态实时判定（注销即失效），避免引入未登记的「邀请材料」实体表与字段——5.2 批次清单未含该实体，白名单硬门禁不新增表。
- **依据**：手册线格式约定（snake_case）与 2.5 码段判据（不挪用不新造）；规格 10.6（材料必须编码来源与账号 ID、不带口令——字段集白名单结构性保证）；计划书 5.2（实体批次清单）；冲突裁决取最保守（无状态、不新增实体、不新造码）。

## 2026-11-14（T-P1-04）

### D-A-018 下游领域模块经 core 的 api 传递面访问持久层，check-deps 建模 Gradle api 暴露

- **问题**：`server/registration` 是第一个 DB 领域服务下游模块（计划书 3.3 允许依赖仅 core、contracts），需要 `SqliteDatabase` / `UtcClock` / `UuidV7`；直接声明 `implementation(project(":server:persistence-sqlite"))` 违反 3.3 矩阵，而 check-deps 原 import 层检查按「模块 ∪ 直接依赖」平铺判定，把经 core 传递的持久层 import 误判为违规。
- **我的决定**：core 以 `api(project(":server:persistence-sqlite"))` 暴露持久层（registration 对持久层的可见性来自 core 的公开面，3.3 声明层矩阵不变）；check-deps 的 import 层改为「模块 ∪ 声明依赖 ∪ 各依赖经 Gradle api 传递暴露的模块」闭包判定（新增 `modules.api_exposed_dependencies` 解析 `api(project(...))`）。声明层矩阵检查保持原样，未放宽任何方向的合法性。
- **依据**：计划书 3.3（registration 允许依赖 core、contracts；依赖方向唯一合法路径 core → persistence）；Gradle api 语义（api 依赖进入消费者编译类路径）；check-deps 的职责是执行 3.3 判定而非发明更严的平铺规则。

### T-P1-04 迁移编号：M013 / M014 用于自助注册风控表

按 D-A-017 的顺延原则：T-P1-04 新增 `registration_invite`（M013）与 `registration_source_ban`（M014）两表（规格 10.12 / FR-ACC-011 风控要求，不在 5.2 各批次实体清单内）。Relation 批次（T-P1-05）相应落 M015—M017，P2 批次继续后移；批次实体集合与判据保持计划书 5.2 原文，逐批对账在 `docs/data/schema.md` 维护。

## 2026-11-14（T-P1-05）

### D-A-019 关系域异常的错误码映射与申请过期触发口径

- **问题**：(1) 屏蔽导致好友申请被拒时套用哪个已登记码？OCH-4005 的登记判据是「同一双方存在未完结申请或已建立关系」，屏蔽拒绝不属于该判据。(2) 规格把 expired 列为申请终态之一，但附录 I 64 个 CFG 未登记申请过期 TTL。(3) 裸 UUID 在本地账号表无行时按「账号不存在」还是「跨服不支持」回答？
- **我的决定**：(1) 域层抛无错误码的 `RelationBlockedException`（冲突语义），API 层映射随 T-P2-09 契约登记确定（T-P1-02 / T-P1-04 同口径）；(2) `expire(requestId)` 作为显式状态迁移入口（pending → expired），TTL 触发策略未登记配置不在本层发明数值，接线随 API / 事件层任务按手册 9.4 流程登记；(3) 裸 UUID 本地无行抛 `RelationAccountUnavailableException`，message 点明 FR-CON-014「关系与申请限定本服务器实例」——首版无联邦，不降级为本地模糊匹配，也不冒用 OCH-3003 的「携带其他服务器标识」判据（该码只对显式他服标识抛出）。
- **依据**：手册 2.5 码段判据（错误码按登记 rule 使用，不挪用）；FR-CON-014 / 10.6；附录 I 白名单硬门禁；冲突裁决取最保守（不发明新码、不发明未登记配置）。
