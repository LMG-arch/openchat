# 版本兼容说明（v0.1.0 发布定稿，T-P8-08）

本文件固化 openchat **0.1.0** 首版的版本快照、兼容承诺、数据与备份兼容规则、升级路径与验证证据。
通用兼容策略与未来双跑规则见 `docs/version-migration.md`；发布流程见 `docs/release.md`。

## 0. 版本快照

| 项 | 值 | 唯一来源 |
|---|---|---|
| 产品 / 服务端版本 | 0.1.0 | `server/jvm/src/main/kotlin/openchat/server/ServerVersions.kt` |
| 契约版本 | 0.1.0 | `contracts/version.yaml` |
| 事件契约版本 | 1 | `contracts/version.yaml` |
| API 主版本 | v1（`/api/app/v1`、`/api/agent/v1`） | 路径与 `X-Openchat-Api-Version` 头 |
| 数据库迁移版本 | 38（M001—M038 连续） | `server/persistence-sqlite/src/main/resources/migrations/MANIFEST.txt` |
| 备份包格式版本 | 1 | `server/backup/.../BackupModels.kt`（`FORMAT_VERSION`） |
| 中继控制面版本 | 0.1.0 | `relay/server/.../RelayControlPlane.kt` |
| Android 客户端 | 缺席（B-002，见 `docs/known-issues.md` KI-001） | 无发布物 |

四个版本位置（服务端常量、事件契约、兼容基线、Android `versionName`）由
`tests/unit/test_release_metadata.py` 机械对齐；本表数值与 `docs/release.md` 第 1 节一致。

## 1. 兼容承诺（0.1.0 起生效）

1. **同版本 additive**：新增可选响应字段、可选事件载荷字段、可选请求参数可随 0.1.x 发布；
   调用方必须忽略未知字段（AC-15，客户端 JSON 解码开启 `ignoreUnknownKeys`）。
2. **破坏性变更升主版本**：删除 / 改名 / 改类型 / 改语义、收紧权限、改变错误码 / 事件语义、
   改变幂等 / 分页 / 撤回语义，一律升 v2 并双跑；旧错误码保留映射至少一个双跑期。
3. **事件信封 14 字段为闭集**，不改不删；载荷为开式结构；未知 `event_type` 必须安全忽略，
   不得崩溃；事件游标绑定单调序号，老游标继续有效。
4. **版本协商失败显式拒绝**：声明不受支持的 API 版本返回 `OCH-4003`（409，不可重试），
   不静默降级、不丢弃。
5. **契约登记先行**：新增路由 / 事件 / 错误码先登记 `contracts/` 并通过 CK-04 / CK-10，
   再由实现落地；未登记一律不实现（白名单硬门禁）。

### 1.1 0.1.0 基线之后追加的 additive 变更清单（D-A-549 语义澄清）

> **版本处理裁决**：按《AGENTS.md》冻结约束与本节第 1 条「同版本 additive」承诺，以下全部变更均为纯向前兼容增量（经 `CK-12 contract diff` 逐项验证零破坏性变更，所有新字段均未入 `required`，既有客户端与 Agent 零感知兼容），因此本阶段**维持契约版本 `0.1.0`**（不改冻结三件套与四处版本号基线），并在本清单显式披露 0.1.0 原始基线（135 条路由 / 150 个 schema def / 144 个生成物）之后的全部增量。待下一个功能版 `0.2.0` 立项发版时，再统一推进契约版本号与 `compat.baseline.json` 基线。

| 变更 ID | 日期 | 路由增量 | Schema / 字段增量 | 生成物累计 | 摘要说明 |
|---|---|---|---|---|---|
| **CHG-028** | 2026-12-05 | +2（135 → 137） | `RelationRequestList`；`RelationRequestView` 追加可选 `requester_display_name` / `recipient_display_name` | 145 | App / Agent 双面对等查询待处理好友申请列表（`GET /api/{app,agent}/v1/relations/requests`） |
| **CHG-029** | 2026-12-06 | +5（137 → 142） | `ClientDisplayConfig`（挂为 `ServerMetadata` 可选 `client_config`）与 `admin-control.schema.json` 11 个管理面模型 | 160 | 服务器全景控制中心一期（仪表盘、前端展示实时控制、脱密账号概览、审计日志，仅 `/api/admin/v1` 管理员令牌可达） |
| **CHG-030** | 2026-12-06 | +6（142 → 148） | `ClientFontSize`、`ClientDisplayConfig` +10 可选控制项、`AdminDailyTrendPoint`（`daily_trends` 可选）及群组/会话强制下线/邀请码管理模型 | 176 | 服务器控制中心二期深化（7 日趋势、群组全景、账号会话与凭证强管、邀请码签发吊销及 10 项精细前端实时控制） |
| **CHG-031** | 2026-12-07 | +3（148 → 151） | `AccountProfileView` 追加可选 `username`；新增 `AgentCredentialStatus`、`AgentCredentialView`、`AgentCredentialList`、`IssueAgentCredentialRequest`、`IssuedAgentCredentialView` | 181 | 账号资料登录名补齐与 App 端设备会话自助管理名下 Agent 凭证（列表/签发/一键吊销，`credential` CLI 命令族清偿） |
| **CHG-032** | 2026-12-07 | 0（151 → 151） | 新增 `MomentLikerView`；`MomentView` 追加可选 `author_display_name` / `like_count` / `liked_by_me` / `likes` / `comments`；`MomentCommentView` 追加可选 `author_display_name` | 182 | 空间动态流/详情/个人空间直接下发持久化点赞人清单、本人已赞态与未删除活跃评论列表，解决切号/刷新丢失互动与缺少点赞人显示问题 |
| **CHG-033** | 2026-12-07 | 0（151 → 151） | `AccountProfileView` / `AdminAccountSummary` 追加可选 `account_no`；`RelationRequestView` 追加可选 `requester_account_no` / `recipient_account_no`；`RelationView` 追加可选 `other_account_no` / `other_username` / `other_avatar_media_id` / `other_signature` / `other_bio` / `other_online` | 182 | 补齐从 `01` 递增的账号展示短号（底层主键仍为 UUID v7）与好友完整资料详情视图，支撑桌面端短号展示、好友详情查看与直跳对话 |
| **CHG-034** | 2026-12-07 | 0（151 → 151） | 新增 `Gender` 枚举；`AccountProfileView` / `UpdateAccountProfileRequest` / `RelationView` 追加可选个人主页背景与社交资料 7 字段（`cover_media_id` / `gender` / `birthday` / `region` / `occupation` / `website` / `tags` 及 `other_*`） | 183 | 支撑个人主页与设置页彻底解耦、主页背景封面图与出生日期/性别/地区/职业/标签/网站持久化及好友主页完整展示 |

- **当前实测规模**：白名单路由 **151** 条、共享 Schema Def **189** 个、契约生成物 **183** 个、错误码 **41** 个（零新增）、事件类型 **66** 类（零新增）；`CK-12 contract diff` 报告 95 项 additive 增量、0 破坏性变更。
- **防漂移守卫**：`tests/unit/test_final_release_docs.py` 的 `test_post_baseline_additive_changes_are_disclosed` 机械核对 `contracts/CHANGELOG.md` 中自 `CHG-028` 起全部基线后变更必须登记于本节。

## 2. 数据与备份兼容

| 场景 | 规则 | 失败行为 |
|---|---|---|
| 旧库 + 新程序 | 启动时由 `MigrationRegistry` 单调前进迁移（M001—M038，清单 sha256 校验） | 迁移失败整体回滚并拒绝启动（`OCH-7002`），不留半迁移状态 |
| 新库 + 旧程序（降级运行） | **禁止** | 启动即拒绝，提示升级程序 |
| 备份包 `schema_version` 低于程序 | 允许；恢复后打开时自动前进迁移 | — |
| 备份包 `schema_version` 高于程序 | **拒绝**，提示先升级程序 | 数据根零改动 |
| 备份包 `format_version` 不等于 1 | **拒绝** | 数据根零改动 |
| 跨平台恢复 | 包内路径一律 `/` 分隔相对路径，Windows / Linux / 容器三端可还原同一兼容版本完整备份 | 平台绝对路径不存在于包内 |

迁移只允许追加；已发布迁移文件内容改动 = 篡改，启动即拒绝（R30 / R81）。
升级前必须先做一致性备份；恢复前保护副本 `OCH_BACKUP_PRE_RESTORE_COPIES`（CFG-55）不得为 0。

## 3. 平台与产物矩阵（0.1.0）

| 产物 / 平台 | 状态 | 说明 |
|---|---|---|
| `openchat-server.jar`（JVM 21） | 已交付 | Windows / Linux / 容器三端共用同一 jar，部署端零编译 |
| Web 控制台 | 已交付 | 由 server-jvm 静态服务 `/console` 提供 |
| `relay/server` + `relay/client` | 已交付 | 可选公网中继，独立进程；停用不影响核心业务 |
| `openchatctl` | 已交付 | 契约 / 开发 / 服务器 / 备份 / 发布校验命令 |
| `tools/mock-agent` | 已交付 | 真实外部进程 Agent 验收夹具 |
| Android 客户端（APK / AAB） | **缺席** | B-002（SDK 缺失）与 B-004（真机缺失）；不影响服务端兼容承诺 |

## 4. 升级路径（0.1.x）

0.1.0 是首个正式版本，**没有更早的正式版本需要迁移**。后续 0.1.x 补丁 / additive 版本：

1. 升级前用 `openchatctl` 或平台备份命令做一致性备份，确认输出目录在 `OCH_DATA_DIR` 之外。
2. 停服务 → 用新 `openchat-server.jar` 覆盖旧文件（三端同一份）→ 启动。
3. 启动事务内迁移自动前进；失败回滚并拒绝启动（`OCH-7002`）。
4. 升级后核对 `GET /api/server/v1/metadata` 的 `contract_version`、`schema_migrations`
   最大版本与 `server_version`。
5. **回滚 = 恢复升级前备份 + 换回旧 jar**：库版本高于程序版本时启动即拒绝，不能仅换回旧 jar。

详细步骤与三端命令见 `docs/deployment.md` 第 6 节；备份 / 恢复 / 迁移向导见
`docs/backup-restore.md`；一页式运维检查单见 `docs/upgrade-and-backup-guide.md`。

## 5. 兼容性验证证据（可复跑）

| 判据 | 承担 |
|---|---|
| 契约差异仅 additive | CK-12 `contract diff` 对 `contracts/compat.baseline.json` 逐项比对 |
| 四版本号一致 | `tests/unit/test_release_metadata.py` |
| 旧读取面 / 新载荷两代一致 | `VersionCompatibilityTest`（旧 Agent 13 必填信封解码 + additive 注入两代一致） |
| 旧库 + 新程序迁移、降级拒绝 | `DeploymentMatrixTest`（三端同一产物 / 旧库前进 / 降级拒绝） |
| 备份包版本双向判定与跨平台恢复 | `BackupServiceTest` / `BackupVerifier` / `RestoreService` 测试 |
| 恢复前保护副本不可为 0 | CFG-55 构造即拒绝的单元测试 |

## 6. 明确不承诺（首版边界）

- 不提供跨服务器联邦：跨服好友 / 消息 / 动态 / 群成员一律不支持，详见
  `docs/single-instance-boundary.md`（AC-38）。
- 不承诺 Android 客户端兼容性：客户端整体缺席（B-002 / KI-001、KI-010）。
- 不承诺多实例横向扩展：限流计数为进程内（KI-002）。
- 不承诺真实推送厂商通道与真实 ASR 服务：仅有 `simulated` 适配器（KI-011 / KI-013）。
- 以上边界不改变服务端 / 契约 / Web / Agent 链路在 0.1.x 内的兼容承诺。

## 7. 关联文档

- `docs/version-migration.md`：通用兼容策略、调用方升级义务、双跑流程
- `docs/release.md`：版本号规则、发布物、签名与校验和
- `docs/deployment.md`：三端部署与升级步骤
- `docs/backup-restore.md`：备份、验证、恢复、迁移向导
- `docs/known-issues.md`：开放问题、影响面与计划解决版本
- `docs/acceptance-report.md`：AC-01—AC-40 逐条验收结果与证据

