# Changelog

openchat 的用户可见变更记录。格式遵循 [Keep a Changelog](https://keepachangelog.com/)，版本号遵循语义化版本（MAJOR 仅用于契约破坏性变更；MINOR 为向后兼容的新登记能力；PATCH 为修复与文档）。

契约层变更同时登记在 `contracts/CHANGELOG.md`（含变更 ID、关联任务、FG/CT、破坏性判定与裁决记录）。本文件与 `contracts/CHANGELOG.md`、语义化 tag、`contracts/compat.baseline.json` 对齐。

## [Unreleased]

### Added

- T-P1-04: 注册双通道共用创建服务。M013 / M014 迁移（registration_invite 邀请码生命周期：SHA-256 摘要入库、明文只在签发响应出现一次、原子消费不超发；registration_source_ban 来源封禁：封禁来源而非账号、到期自动解除）；`RegistrationService`（真人注册与 Agent 自助注册共用同一账号创建路径 FR-ACC-005，生成账号在接口、数据与权限上完全等价 H04；自助通道风控闸 fail closed：CFG-25 开关 → 输入校验 → 来源封禁 → CFG-28 速率（含被拒尝试）→ CFG-27 每来源每日配额（只计成功，UTC 日滚动）→ CFG-26 邀请原子消费 OCH-2005 → 创建账号并立即签发首份凭证 H08）；`RegistrationInviteService`（签发 / 吊销 / 查询 / 消费，OCH-2005 三形态统一回答不泄露细节）；`RegistrationPolicy`（部署配置显式提供，缺失或非正整数启动失败，CFG-26 开启时验证方式必填）；每次尝试（成功与拒绝）写入 self_registration 审计留痕且审计表即配额 / 速率计数器；check-deps import 层建模 Gradle api 传递暴露（D-A-018）。
- T-P1-03: Agent 凭证模块。M012 迁移（agent_credential 追加 last_used_at / disabled_at / previous_token_hash 与前值部分唯一索引）；`AgentCredentialService`（签发 / 轮换 / 停用 / 吊销 / 最近使用 / 一键停用：凭证显式绑定唯一账号 H05、必填有效期且不接受永不过期凭证、CFG-30 每账号上限、轮换只换值且旧值立即失效 OCH-2004、校验判定序 OCH-2001→2003→2004→2002、前值识别不泄露轮换代数、注销期账号拒绝签发 FR-STS-004、管理员能力任何账号凭证不可达 H08 / OCH-3005）；`CredentialInvalidationBus`（H07 失效传播：吊销 / 停用 / 轮换广播契约事件 account.credential_*，WebSocket / Webhook 连接层按事件断链与停投递，逐监听器故障隔离且已完成结果不回滚）；认证异常统一携带已登记错误码（OCH-2001—2004 / 3005 / 1007）。
- T-P1-02: 认证模块。M011 password_credential 迁移（用户名实例内唯一、PBKDF2 哈希与随机盐分离存储、CFG-06 参数 JSON 落库）；`PasswordHasher`（PBKDF2-HMAC-SHA256，JDK 标准库，参数低于最低要求（≥100k 迭代 / ≥16 字节盐 / ≥256 位密钥）显式拒绝，常数时间校验）；`PasswordCredentialService`（注册 / 登录 / 改密，登录失败统一不区分用户名存在性，改密须校验当前密码并以全新盐重写）；`DeviceSessionService`（多设备并存、单设备撤销不影响其他会话 FR-ACC-017、刷新令牌一次一换且不延长会话寿命（CFG-07 禁止无限续期）、访问令牌校验区分过期 OCH-2002 与撤销 OCH-2003、一键撤销全部会话）。
- T-P1-01: 账号领域核心。M005—M010 迁移（account / account_profile / account_presence / device_session / agent_credential / self_registration，UUID v7 GLOB CHECK + 枚举 / FK / JSON 数组约束，MANIFEST 追加哈希）；`UuidV7` 生成器（48 位时间戳 + 版本 7 + randA + 变体 10xx + randB，与迁移 GLOB 逐位对齐）；`server/core` 账号领域服务（创建同事务产出资料行与初始 offline 状态行、状态单调 active→deactivating→deactivated 且 deactivated 为终态、资料乐观并发 profile_version/row_version 校验、source + credential_id 全程登记 FR-ACC-013、presence 一致性规则 FR-ACC-015）。H02 领域层落实：服务无任何 actor_type 权限分支，类型可改且只影响展示（专项对等测试断言 human / ai 操作序列结果一致）。
- T-P0-08: 进度表与计划书第 7 节 80 个任务 ID 逐一对账通过；P0 阶段门禁九项核对记录（进入条件 / 五项产物 / 退出条件 / 无业务伪实现）；已知问题清单登记 KI-001（Android SDK 缺失，与 B-002 互引）。**P0 阶段完成，进入 P1。**
- T-P0-07: 配置示例与脱敏模板。`config/*.example` 10 个分组示例文件覆盖附录 I 全部 64 个变量（只含变量名与 CFG 编号 / 用途 / 缺失行为说明，值全部留空；CFG-39/40/41 注明必须由部署显式提供）；`contracts/privacy.yaml` 契约级脱敏字典（12.1 分类 7 类 + R66 允许 / 禁止形式 + 值形态规则，privacy.py 四道校验共用加载）；`privacy publish-check` 第四道（机械检查 + 7 类人工确认清单）；`docs check` 示例与字典逐项一致校验（DQ-11 / DQ-12：全覆盖 / 无废弃无前缀名 / 无真实值）。Python 单元 50 项全过，dev check 13 阶段全绿（114 tracked 文件扫描）。
- T-P0-06: `openchatctl` 命令注册表（`commands.py`，手册 6.7 / 6.10：解析、帮助、退出码单点实现复用）；逐命令帮助含依据引用（`help <cmd>`）；`config check` 配置校验（附录 I CFG-01—64 机读字典，OCH_ 前缀 / 字典成员性 / 重复声明，I.14 禁止项由成员性收编）；`dev trace <commit>` 可回溯链查询（commit → T → 编号引用 → 进度表 → CHANGELOG → tag，断链退出码 4）；`contract docs`（CK-07 门禁命令）正式登记。Python 单元 39 项全过，dev check 13 阶段全绿。
- T-P0-05: 测试与质量门禁基线。`openchatctl dev check` 按手册 6.8 固定顺序串起 13 个阶段（静态检查 → CK-01/12/03/02/07 → 单元 / 集成 / 契约测试 → CK-10 → CK-08 → CK-13 → CK-14），任一阶段失败退出码 4；`openchatctl dev test --suite` 六层测试入口（unit / integration / contract / e2e / faults / security）；CK-01—CK-14 登记表与全部真实校验器；CK-13 全载体脱敏扫描（`privacy scan`，值形态规则 + R67 逐条豁免）；CK-14 版本管理合规检查（`dev release-check`：分支 / 提交备注 / tag / PR 模板）；CK-08 禁止能力静态规则（数据文件 `forbidden_capabilities.json`）；故障注入框架（计划书 10.2 故障分类 8 场景，开关式、默认惰性）。Python 单元测试 21 项含守卫失效用例全过。
- T-P0-04: M001—M004 迁移（server_identity / backup_manifest / api_request / theme_definition）、迁移版本表与迁移哈希比对（R30）、SQLite 引导（WAL / foreign_keys / integrity_check，R81）、统一数据根目录引导（CFG-64，10.16 固定子目录与禁入目录守卫）、备份一致性快照接口（VACUUM INTO，输出目录越界与覆盖拒绝守卫，10.11）。37 项 Kotlin 测试含守卫失效用例全过。
- T-P0-01: 规格 v1.1.3 第 21 节与附录 J 共 41 项开工检查全部通过，输出 `docs/00-freeze-checklist.md`。
- T-P0-02: 仓库骨架（计划书 3.3 目录结构）、Gradle 多模块构建配置、依赖方向静态检查、简化 Git Flow 分支与提交钩子、CHANGELOG 骨架。
