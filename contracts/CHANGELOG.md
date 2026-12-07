# openchat 契约变更登记（contracts/CHANGELOG.md）

每一次契约变更的登记与裁决记录（手册 3.5）。无登记记录的契约差异一律判定为 CK-12 失败。
每条记录必须包含：变更 ID、日期、关联任务 ID、影响的功能编号 FG 与 CT 编号、变更前 / 后契约
片段描述、是否破坏性、版本处理、用户裁决结论、文档与测试同步情况、提交标识。

## [0.1.0] - 2026-12-07（个人资料扩展字段与主页封面媒体、好友主页详情视图，D-A-555）

- **变更 ID**：CHG-034
- **日期**：2026-12-07
- **关联任务 ID**：T-P8-08（终态维护，additive 契约补齐，D-A-555）
- **影响 FG / CT**：FG-04 / FG-07；CT-04 / CT-07 / CT-21（个人资料、个人主页、好友主页详情视图）
- **变更内容**：
  - `contracts/schemas/account.schema.json`：新增 `Gender` 枚举（`unspecified` / `male` / `female` / `other`）；在 `AccountProfileView` 与 `UpdateAccountProfileRequest` 同步追加 7 个**纯可选字段**（`cover_media_id`、`gender`、`birthday`、`region`、`occupation`、`website`、`tags`），均不进 `required`。
  - `contracts/schemas/relation.schema.json`：在 `RelationView` 追加 7 个纯可选好友详情字段（`other_cover_media_id`、`other_gender`、`other_birthday`、`other_region`、`other_occupation`、`other_website`、`other_tags`）。
  - 数据库平滑追加迁移 `M038_account_profile_social_fields.sql`（纯新增可空列，零破坏既有 M001—M037）。
- **缺陷描述**：此前个人资料字段较少且直接混在设置页，缺少主页背景图、性别、出生日期、地区、职业、个人网站与兴趣标签等常见社交主页信息，也无独立「个人主页」入口与纯粹分区的系统「设置」中心。
- **是否破坏性**：否（pure additive：所有新字段均未进入 `required`，契约版本维持 `0.1.0`）。
- **版本处理**：契约版本维持 `0.1.0`；`SOURCE_DATE_EPOCH=1794832176` 重新生成并经 `contract check` 与 `contract diff` 验证。
- **文档与测试同步**：同步 `docs/compatibility-0.1.0.md` 1.1 节清单，新增后端 `ProfileSocialFieldsTest` 先红后绿判据与前端个人主页/设置分离重构测试。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-555 记录。

## [0.1.0] - 2026-12-07（递增账号短编号 account_no 与好友完整资料视图补齐，D-A-554）

- **变更 ID**：CHG-033
- **日期**：2026-12-07
- **关联任务 ID**：T-P8-08（终态维护，additive 契约补齐，D-A-554）
- **影响 FG / CT**：FG-04 / FG-07 / FG-18；CT-04 / CT-07 / CT-18 / CT-21（账号资料、好友列表详情与好友申请短号展示）
- **变更内容**：
  - `contracts/schemas/account.schema.json`：在 `AccountProfileView` 追加纯可选 `account_no`（从 `01` 按创建顺序递增的展示短号，底层全局不可变主键仍严格维持 UUID v7）。
  - `contracts/schemas/relation.schema.json`：在 `RelationRequestView` 追加可选 `requester_account_no`、`recipient_account_no`；在 `RelationView` 追加 6 个纯可选好友详情字段（`other_account_no`、`other_username`、`other_avatar_media_id`、`other_signature`、`other_bio`、`other_online`，其中 `other_online` 严格遵守 FR-STS-002 仅 `online` 为 `true`、`offline` 与 `invisible` 不可区分）。
  - `contracts/schemas/admin-control.schema.json`：在 `AdminAccountSummary` 追加纯可选 `account_no`。
  - 零新增路由、零新增错误码、零数据库迁移（短编号直接由既有 `account` 表 SQLite 单调 `rowid` 格式化提供，现有账号无缝生效）。
- **缺陷描述**：此前桌面端随处展示 36 位 UUID 体验冗长且好友页缺少签名/简介/头像/在线状态等详细信息；补齐纯可选短号与好友详情字段后，前端可直接展示 `01`/`02` 短号、支持短号添加好友，并呈现完整好友资料面板。
- **是否破坏性**：否（pure additive：所有新字段均未进入 `required`，契约版本维持 `0.1.0`）。
- **版本处理**：契约版本维持 `0.1.0`；`SOURCE_DATE_EPOCH=1794832176` 重新生成并经 `contract check` 与 `contract diff` 验证。
- **文档与测试同步**：同步 `docs/compatibility-0.1.0.md` 1.1 节清单，新增后端先红后绿测试 `FriendDetailAndAccountNoTest`，并升级桌面端左栏头像下显示昵称、全界面 `01` 递增短号、好友详情查看与通讯录直跳对话页体验。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-554 记录。

## [0.1.0] - 2026-12-07（动态视图持久化点赞人清单、本人已赞态与活跃评论返回，D-A-553）

- **变更 ID**：CHG-032
- **日期**：2026-12-07
- **关联任务 ID**：T-P8-08（终态维护，additive 契约补齐，D-A-553）
- **影响 FG / CT**：FG-13 / FG-14；CT-13 / CT-14 / CT-21（空间动态流、动态详情、个人空间、点赞与评论持久化展示）
- **变更内容**：
  - `contracts/schemas/moment.schema.json`：新增 `MomentLikerView`（`account_id` / 可选 `display_name` / `created_at`）；在 `MomentCommentView` 追加可选 `author_display_name`；在 `MomentView` 追加 5 个**纯可选字段**（`author_display_name`、`like_count`、`liked_by_me`、`likes`、`comments`），全部未进入 `required`。
  - 零新增路由、零新增错误码、零数据库迁移（直接复用既有的 `moment_like`、`moment_comment` 与 `account_profile` 表）。
- **缺陷描述**：此前 `moment_like` 与 `moment_comment` 虽已在 SQLite 永久持久化，但 `MomentView` 未向客户端下发点赞人清单、本人已赞状态与评论列表，导致前端只能暂存内存变量，刷新或切换账号后点赞与评论即消失且无法看到他人点赞人名与实时提示。
- **是否破坏性**：否（pure additive：所有新字段均未进入既有模型的 `required`，旧客户端按 `ignoreUnknownKeys` 零感知兼容，契约版本维持 `0.1.0`）。
- **版本处理**：契约版本维持 `0.1.0`；`SOURCE_DATE_EPOCH=1794832176` 重新生成并经 `contract check` 与 `contract diff` 验证。
- **文档与测试同步**：同步 `docs/compatibility-0.1.0.md` 1.1 节清单，新增 `MomentInteractionPersistenceTest` 先红后绿判据，并升级桌面端朋友圈持久化渲染、防回顶滚动与点赞/评论实时提醒。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-553 记录。

## [0.1.0] - 2026-12-07（账号资料登录名补齐与 App 端 Agent 凭证自助签发/管理面，D-A-552）

- **变更 ID**：CHG-031
- **日期**：2026-12-07
- **关联任务 ID**：T-P8-08（终态维护，additive 契约补齐，D-A-552）
- **影响 FG / CT**：FG-04；CT-04（账号资料、Agent 凭证清单、签发与吊销）
- **变更内容**：
  - `contracts/schemas/account.schema.json`：在 `AccountProfileView` 追加可选字段 `username`（不入 `required`，保持向前兼容）；新增 `AgentCredentialStatus`、`AgentCredentialView`、`AgentCredentialList`、`IssueAgentCredentialRequest`、`IssuedAgentCredentialView`。
  - `contracts/routes.allowlist.yaml`、`openchat.app.v1.yaml`：按 FG-04 登记 3 条仅设备会话（`auth: session`）可达的 App 面凭证管理路由（`GET /api/app/v1/accounts/me/agent_credentials`、`POST /api/app/v1/accounts/me/agent_credentials`、`DELETE /api/app/v1/accounts/me/agent_credentials/{credential_id}`，对应 CLI `credential list` / `credential issue` / `credential revoke`）。
- **缺陷描述**：此前 `AccountProfileView` 不返回登录用户名导致桌面端登录态缺失登录账号展示；同时 `AgentCredentialService` 域层能力虽已完备，但缺少面向账号本人的 HTTP 签发/查询/吊销路由与设置页入口，普通用户无法在桌面端为外部 AI Agent 签发或吊销绑定凭证。
- **是否破坏性**：否（pure additive：所有新字段均未进入既有模型的 `required`，新路径全归当前登录账号设备会话面，契约版本维持 `0.1.0`）。
- **版本处理**：契约版本维持 `0.1.0`；`SOURCE_DATE_EPOCH=1794832176` 重新生成并经 `contract check` 与 `contract diff` 验证。
- **文档与测试同步**：新增 3 份 `docs/api/routes/*.md`，同步 `docs/api/index.md`、`docs/compatibility-0.1.0.md` 与 `credential` CLI 命令族（清偿最后一个待办命令族），新增 `AgentCredentialRoutesTest` 并升级桌面端账号展示与设置页 Agent 凭证管理 UI。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-552 记录。

## [0.1.0] - 2026-12-06（控制中心二期：7日趋势图表、群组全景、强制下线、邀请码管理与精细前端控制，D-A-543）

- **变更 ID**：CHG-030
- **日期**：2026-12-06
- **关联任务 ID**：T-P8-08（终态维护，additive 契约补齐，D-A-543）
- **影响 FG / CT**：FG-01 / FG-18；CT-01 / CT-18（服务器元信息、仪表盘趋势、群组全景、账号会话与凭证强管、邀请码管理与精细化前端展示控制）
- **变更内容**：
  - `contracts/schemas/server.schema.json`：新增 `ClientFontSize`（`small|normal|large`），在 `ClientDisplayConfig` 追加 10 个**可选字段**（`maintenance_mode`、`maintenance_message`、`allow_registration`、`show_contacts`、`show_quick_replies`、`show_stickers`、`allow_message_export`、`default_font_size`、`custom_footer_text`、`preset_quick_replies`），不加入 `required` 保持 100% 向前兼容。
  - `contracts/schemas/admin-control.schema.json`：在 `ClientDisplayConfigPatchRequest` 同步上述 10 个可选字段；新增 `AdminDailyTrendPoint` 并以可选 `daily_trends` 挂入 `AdminServerDashboard`；新增 `AdminGroupSummary`、`AdminGroupPage`、`AdminDeviceSessionStatus`、`AdminDeviceSessionView`、`AdminAgentCredentialStatus`、`AdminAgentCredentialView`、`AdminAccountAuthDetail`、`AdminRevokeAllResult`、`AdminInviteMethod`、`AdminInviteStatus`、`AdminInviteView`、`AdminInvitePage`、`AdminInviteIssueRequest`、`AdminInviteIssued`。
  - `contracts/routes.allowlist.yaml`、`openchat.admin.v1.yaml`：在 FG-18 登记 6 条仅管理员令牌可达的管理面路由（`GET /api/admin/v1/groups`、`GET /api/admin/v1/accounts/{account_id}/sessions`、`POST /api/admin/v1/accounts/{account_id}/revoke-all`、`GET /api/admin/v1/registration/invites`、`POST /api/admin/v1/registration/invites`、`DELETE /api/admin/v1/registration/invites/{invite_id}`）。
- **缺陷描述**：控制中心一期缺少多日变化趋势对比、群组运行全景视图、单账号设备与 Agent 凭证穿透核查及一键强制下线、邀请码签发与吊销界面，以及维护模式、封闭注册入口和预设快捷回复等精细化客户端控制能力。
- **是否破坏性**：否（pure additive：所有新字段均未进入既有模型的 `required`，新路径全归管理员独立控制面，契约版本维持 `0.1.0`）。
- **版本处理**：契约版本维持 `0.1.0`；`SOURCE_DATE_EPOCH=1794832176` 重新生成并经 `contract check` 与 `contract diff` 验证。
- **文档与测试同步**：新增 6 份 `docs/api/routes/*.md`，同步 `docs/api/index.md` 与 `admin` CLI 命令族，扩充 `AdminControlRoutesTest` 并升级 Web 管理控制台与桌面端实时响应。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-543 记录。

## [0.1.0] - 2026-12-06（服务器全景管理监控、前端展示实时控制、账号概览与审计日志，D-A-542）

- **变更 ID**：CHG-029
- **日期**：2026-12-06
- **关联任务 ID**：T-P8-08（终态维护，additive 契约补齐，D-A-542）
- **影响 FG / CT**：FG-01 / FG-18；CT-01 / CT-18（服务器元信息、管理员监控仪表盘、前端展示与内容实时控制、脱密账号概览与审计日志）
- **变更内容**：
  - `contracts/schemas/server.schema.json`：新增 `AnnouncementLevel`、`ClientSkin`、`ClientTheme` 与 `ClientDisplayConfig`，并在 `ServerMetadata` 追加可选字段 `client_config`（不入 `required`，保持向后兼容）。
  - `contracts/schemas/admin-control.schema.json`：新增 `AdminRuntimeInfo`、`AdminDomainStats`、`AdminRuntimeLimits`、`AdminServerDashboard`、`ClientDisplayConfigPatchRequest`、`AdminActorType`、`AdminAccountStatus`、`AdminAccountSummary`、`AdminAccountPage`、`AdminAuditLogItem`、`AdminAuditLogPage`。
  - `contracts/routes.allowlist.yaml`、`openchat.admin.v1.yaml`：按 FG-18 登记 5 条仅管理员令牌可达的管理面路由（`GET /api/admin/v1/server/dashboard`、`GET /api/admin/v1/server/client-config`、`PATCH /api/admin/v1/server/client-config`、`GET /api/admin/v1/accounts`、`GET /api/admin/v1/audit/logs`）。
- **缺陷描述**：此前 `/api/admin/v1` 仅有举报与封禁管理接口，管理控制台缺少实时宿主机/JVM/磁盘/全站业务统计展示、脱密账号与审计流查询以及由管理员实时下发控制客户端内容与功能展示的配置接口。
- **是否破坏性**：否（pure additive：只新增管理面路径、只读/配置模型与 `ServerMetadata.client_config` 可选字段，既有必填性与接口行为一字未动，契约版本维持 `0.1.0`）。
- **版本处理**：契约版本维持 `0.1.0`；`SOURCE_DATE_EPOCH=1794832176` 重新生成并经 `contract check` 与 `contract diff` 验证。
- **文档与测试同步**：新增 5 份 `docs/api/routes/*.md`，更新 `docs/api/index.md` 与 `admin` CLI 命令族，新增 `AdminControlRoutesTest` 并升级前端控制台与桌面端实时联动。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-542 记录。

## [0.1.0] - 2026-12-05（待处理好友申请查询接口与双端显示名补全，D-A-537）

- **变更 ID**：CHG-028
- **日期**：2026-12-05
- **关联任务 ID**：T-P8-08（终态维护，additive 契约补齐，D-A-537）
- **影响 FG / CT**：FG-07 / CT-07（好友申请发起、列表查询与接受）
- **变更内容**：
  - `contracts/schemas/relation.schema.json`：在 `RelationRequestView` 补充可选字段 `requester_display_name` 与 `recipient_display_name`（不入 `required`）；新增 `RelationRequestList`。
  - `contracts/routes.allowlist.yaml`、`openchat.app.v1.yaml`、`openchat.agent.v1.yaml`：按 R06 双面等价登记 `GET /api/app/v1/relations/requests` 与 `GET /api/agent/v1/relations/requests`（`cli: relation requests`）。
- **缺陷描述**：此前 `RelationRequestService.listForRecipient` / `listForRequester` 领域能力已就绪，但 HTTP 契约仅登记了发起与按 ID 接受接口，缺少待处理申请列表查询接口，导致接收方用户无法看到他人发来的好友申请。
- **是否破坏性**：否（pure additive：只新增只读路径、列表模型与可选响应字段，既有字段与必填性未动，契约版本维持 `0.1.0`）。
- **版本处理**：契约版本维持 `0.1.0`；`SOURCE_DATE_EPOCH=1794832176` 重新生成并经 `contract check` 与 `contract diff` 验证。
- **文档与测试同步**：新增 `docs/api/routes/get-api-app-v1-relations-requests.md` 与 `get-api-agent-v1-relations-requests.md`，更新 `docs/api/index.md` 与 CLI `relation requests`，新增 `RelationRequestsAndAccessLogTest`。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-537 记录。

## [0.1.0] - 2026-11-19（时间戳字段收敛到共享 `Timestamp` 类型，D-A-315）

- **变更 ID**：CHG-027
- **日期**：2026-11-19
- **关联任务 ID**：T-P8-08（终态维护，按门禁守卫族方法施工，不新增 T 编号，D-A-315）
- **影响 FG / CT**：FG-09 / FG-14 / FG-18；CT-09 / CT-14 / CT-18（治理面举报裁决、账号封禁、会话封禁）
- **变更内容**：`contracts/schemas/governance.schema.json` 中 4 个可空时间戳字段的内层
  声明由裸 `{"type": "string"}` 改为与 `common.schema.json#/$defs/Timestamp` **逐字等价**的
  `{"type": "string", "format": "date-time", "pattern": "^\d{4}-...Z$"}`：
  `resolved_at`（举报裁决）、`banned_at` / `lifted_at`（账号封禁）、`blocked_at`（会话封禁）。
  外层 `anyOf: [..., {"type": "null"}]` 与字段名、必填性、描述、顺序**一字未动**；
  零字段增删、零路径 / operation / 参数 / 错误码 / 事件改动。
- **缺陷描述**：手册 2.9 规定全平台时间统一为 RFC 3339 UTC、毫秒精度；
  `common.schema.json#/$defs/Timestamp` 同时声明 `format: date-time` 与
  `^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$` 形态，与实现侧
  `UtcClock.now()` 的产出一致。裸 `type: string` 让 SDK 生成器、请求校验与 Mock 服务
  只看到「任意字符串」——毫秒精度、UTC 时区、可解析性全部丢失。实测 18 份 schema 的
  53 个时间戳属性中这 4 个是裸字符串（其余 49 个已指向 `Timestamp`，`relay` 面的
  `lease_expires_at` 内联 `format: date-time`），而 CK-01 与既有 schema 守卫只查结构可解析，
  整条守卫链全绿。
- **是否破坏性**：否（CK-12 指纹的字段类型表达式仍为 `string`，无类型 / 字段增删；
  仅补上语义约束，既有合法数据全部通过。契约版本维持 0.1.0，`compat.baseline.json` 不变）
- **版本处理**：契约版本维持 0.1.0；`contracts/generated/` 由既有生成流程按
  `SOURCE_DATE_EPOCH=1794832176` 复核逐字节复现（`contract check` 为判据）
- **门禁新增**：`tests/unit/test_schema_timestamp_type_guard.py` **7 项**——真实仓 18 份
  schema / 53 个时间戳属性全量扫描（违约点名文件 / 字段 / 类型片段）；扫描面非平凡 +
  活体（必含 `banned_at` / `lease_expires_at` / `created_at` / `expires_at`）；
  纯函数负向自证（裸字符串判红、可空 `Timestamp` 放行、内联 `date-time` 放行、空 schema 判红）。
  修复前实测 4 个违约，修复后归零。
- **口径取舍（为何内联而非 `$ref`）**：`$ref` 会把 CK-12 指纹从 `string|null` 改为
  `common.schema.json#/$defs/Timestamp|null`，被判为破坏性变更，按手册 7.1 / R15 需升主版本
  并双跑；终态维护不为此改动已发布契约版本，故采用与 `relay` 面 `lease_expires_at` 相同的
  内联 `format: date-time` 写法并补齐共享类型的毫秒 pattern，指纹保持 `string`。
  只判命名形如时间戳的字段（`*_at` / `timestamp` / `created` / `updated`），
  不按 description 语义推断（自由文本推断必造假阳性）；不要求 `_id` 字段全部指向 `UuidV7`
  （`device_id` / `credential_id` / `account_id` 等是透明标识）；接受内联 `format: date-time`
  （relay 面既有写法，收窄到毫秒 pattern 属另一处独立取舍，本轮不扩大改动面）。
- **测试同步**：新增守卫测试 7 项；全套 `dev test unit` 计入。
- **提交标识**：见 `docs/01-progress.md` 的 D-A-315 记录。

## [0.1.0] - 2026-11-18（OpenAPI operation 引用的 tag 补齐顶层 `tags:` 登记，D-A-290）

- **变更 ID**：CHG-026
- **日期**：2026-11-18
- **关联任务 ID**：T-P8-08（终态维护，按门禁守卫族方法施工，不新增 T 编号，D-A-290）
- **影响 FG / CT**：FG-02 / FG-03 / FG-09 / FG-10 / FG-14 / FG-15 / FG-17；CT-02 / CT-03 / CT-09 /
  CT-10 / CT-14 / CT-15 / CT-17 / CT-21（分领域分组口径）
- **变更内容**：为两份 OpenAPI 的顶层 `tags:` 段**纯新增** 8 条 tag 声明（零删除零修改，
  8 条 name + 8 条 description，共 16 行）：
  - `openchat.agent.v1.yaml` 补 `auth` / `group` / `governance` / `usage`；
  - `openchat.app.v1.yaml` 补 `auth` / `message` / `group` / `governance`。
  - 每条 description 的 FG / CT 归属由 `contracts/routes.allowlist.yaml` 对应路由逐条反查得出
    （如 agent 面 `usage` 唯一被引用于 `GET /api/agent/v1/usage`，登记为 FG-15 / CT-21），
    不新造分组语义、不改动任何 operation 的 `tags:` 引用。
- **缺陷描述**：OpenAPI 3.1 的顶层 `tags:` 是**标签注册表**，operation 上的 `tags:` 只是引用。
  引用未登记的 tag 在规范层面不构成非法文档（校验器普遍放行），但所有按标签分组的消费端
  （Swagger UI 分组、按 tag 生成的 SDK 模块、文档站导航）都会把这类接口归入「未分类 / 隐式分组」，
  与契约声明的分组口径不一致。实测：agent 面 65 个 operation 用了 10 个 tag，其中 **4 个未登记**
  （`auth` / `governance` / `group` / `usage`，共 20 个 operation 受影响）；app 面 60 个 operation
  用了 9 个 tag，其中 **4 个未登记**（`auth` / `governance` / `group` / `message`，共 22 个 operation
  受影响）；admin / relay / server 三面干净。CK-01 与全部既有文档守卫均报 OK——`tags` 引用
  与顶层注册表的一致性此前无人核。
- **是否破坏性**：否（additive：只新增顶层 `tags:` 条目；135 条路由、全部 schema、错误码字典、
  事件字典、allowlist、全部 operation 的 `paths` / `tags` 引用一字不改；`contract diff` 零破坏性变更）
- **版本处理**：契约版本维持 0.1.0；`SOURCE_DATE_EPOCH=1794832176` 重生成后
  `contract check` 144 文件逐字节复现
- **门禁新增**：`tests/unit/test_openapi_tag_registration_guard.py` 3 项——operation 引用的每个 tag
  必须在同文件顶层 `tags:` 的 `name` 集合里（违约逐条点名文件 / tag / 引用次数）；扫描面非平凡 +
  活体（五份文件 / ≥120 operation / ≥120 次 tag 引用 / agent 与 app 各 ≥50 operation / 必含本轮
  8 个活体缺失 tag）；纯函数负向自证（未登记判红 / 全登记放行 / 未使用的声明不报 / 空文件不误报 /
  多文件互不串味）。修复前实测 8 个 tag 违约，修复后归零。
- **口径取舍**：只判「引用 → 已登记」一个方向；不判顶层声明的 tag 是否都被引用（预留分组合法，
  强行要求全覆盖会造假阳性）；不判 tag 与 FG / CT 的语义映射（tag 名是自由文本标识）；
  不判跨文件 tag 集合一致性（五个面各有独立分组，admin 的 `backup` 不应出现在 app 面）。

## [0.1.0] - 2026-11-18（单接口页错误码状态在 operation responses 中补齐，D-A-257）

- **变更 ID**：CHG-025
- **日期**：2026-11-18
- **关联任务 ID**：T-P8-08（终态维护，按门禁守卫族方法施工，不新增 T 编号，D-A-257）
- **影响 FG / CT**：全部 FG 的接口错误面；CT-02 / CT-03（契约有效性）、CT-07 / CT-08 / CT-13 /
  CT-17 / CT-19（分领域错误判据）
- **变更内容**：为「单接口页第 8 项点名错误码」的 OpenAPI operation 补齐缺失的 HTTP 状态声明
  （**118 行纯新增，零删除零修改**）：
  - `openchat.agent.v1.yaml` / `openchat.app.v1.yaml`：各补 55 条状态声明；
    `openchat.admin.v1.yaml` 补 2 条；`openchat.relay.v1.yaml` 补 6 条
    （`registrations` / `heartbeats` 的 422 与 `endpoints/current` / `registrations/current` 的 400 / 429）；
  - 每个状态引用哪个 `#/components/responses/*` 组件，取**同文件内其它 operation 的多数派**
    （不新造组件、不新造状态语义）；relay 两处 422 沿用同文件既有 `badRequest` 组件。
- **缺陷描述**：按 OpenAPI 生成的客户端只为**已声明状态**产出分支。页面（135 页）是第三方错误处理的
  书面依据，写着「`OCH-4003`（版本门，409）」，实现侧版本门是全局的
  （`AppRoutes.executeStandardRead` 对全部读路由、`WritePipeline` 第 1 步对全部写路由校验
  `X-Openchat-Api-Version`，不一致即 `OCH_4003` / 409），而 operation 未声明 409 时第三方拿到 409
  会落进「未知状态码」路径，**错误处理分支永远进不去**。实测 **13 组 (方法, 状态) 组合 / 156 处页面实例**。
- **是否破坏性**：否（additive：只新增 `responses` 条目；135 条路由、全部 schema、错误码字典、
  事件字典、allowlist 一字不改；`contract diff` 零破坏性变更）
- **版本处理**：契约版本维持 0.1.0；`SOURCE_DATE_EPOCH=1794832176` 重生成后
  `contract check` 144 文件逐字节复现
- **门禁新增**：`tests/unit/test_route_doc_response_guard.py` 3 项——页面第 8 项点名错误码的字典状态
  必须在该 operation 的 `responses` 中声明；扫描面非平凡（≥130 页 / ≥130 operation / ≥300 次判定 /
  必含本轮三条活体缺失项）；纯函数负向自证。修复前实测 156 处违约，修复后归零。

## [0.1.0] - 2026-11-18（OpenAPI 内部 `$ref` 悬空修复：分页与管理面组件补齐，D-A-256）

- **变更 ID**：CHG-024
- **日期**：2026-11-18
- **关联任务 ID**：T-P8-08（终态维护，按门禁守卫族方法施工，不新增 T 编号，D-A-256）
- **影响 FG / CT**：FG-13 / CT-13（动态流与个人空间分页）、FG-17 / CT-17（管理员举报队列）、
  FG-18（管理面请求头）、CT-02 / CT-03（契约有效性）
- **变更内容**：内部 `$ref` 悬空修复，纯文档片段补齐，零业务面变更——
  - `openchat.app.v1.yaml` / `openchat.agent.v1.yaml`：components 的 parameters 段补 `cursor` / `limit`
    （此前只在部分 operation 里以内联 `- name: cursor` 形式出现，`$ref` 形态从未定义）；
  - app `listMomentFeed`、agent `agentListMomentFeed` / `agentListPersonalSpace` 三个动态读
    operation 补 `cursor` / `limit` 引用（实现侧 `MomentRoutes` 早已
    `allowedQueryParams = setOf("cursor","limit")`，属契约与实现的声明面缺漏）；
  - `openchat.admin.v1.yaml`：components 的 parameters 段补 `client` / `status` / `cursor` / `limit`，
    responses 段补 `capacity`（429，与 app / agent 同名响应逐字同形）。
- **是否破坏性**：否（additive：只新增 components 定义与 operation 参数引用；135 条路由、
  全部 schema、错误码字典、事件字典、allowlist 一字不改）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive；`contract diff` 零破坏性变更；
  `SOURCE_DATE_EPOCH=1794832176` 重生成后 `contract check` 144 文件逐字节复现
- **门禁新增**：`tests/unit/test_openapi_ref_guard.py` 4 项——每个内部
  `#/components/<section>/<name>` 必须解析到真实组件；扫描面非平凡（≥5 文件 / ≥20 引用 /
  必含本轮五条悬空项）；兄弟文件引用不参与；纯函数负向自证。修复前实测有 9 处文件级悬空
  （5 个不同组件名 / 17 处使用点），修复后归零。



- **变更 ID**：CHG-023
- **日期**：2026-11-16
- **关联任务 ID**：T-P6-08 / T-P5-08 / KI-011（终态期按 `docs/known-issues.md` 计划版本清偿，
  不新增 T 编号，D-A-187）
- **影响 FG / CT**：FG-04 / CT-04 / CT-21 / FR-STS-002 / AC-22 的系统通知段 / SEC-010 / SEC-012 /
  SEC-015 / SEC-018 / H05 / H06
- **变更内容**：设备推送令牌登记面（此前适配器按接收账号自行解决目标，**零令牌路由**，D-A-088(e)）——
  - `contracts/schemas/push-token.schema.json`（新文件，5 def）：`PushTokenPlatform`
    （android / ios / web 封闭枚举）、`PushTokenProvider`（fcm / vendor 封闭枚举）、
    `RegisterPushTokenRequest`（token / platform / provider / device_id，
    `additionalProperties: false` 封闭四字段）、`PushTokenView`（token_id / account_id /
    platform / provider / device_id / registered_at / revoked_at / row_version，
    **不含令牌本体**）、`PushTokenList`（items）；
  - `contracts/openapi/openchat.app.v1.yaml` / `openchat.agent.v1.yaml`：各新增 3 条操作
    `POST` / `GET /accounts/me/push_tokens` 与 `DELETE /accounts/me/push_tokens/{token_id}`
    （App 面 `deviceSession`、Agent 面 `agentCredential`）；
  - `contracts/routes.allowlist.yaml`：6 条 additive 登记（App 3 + Agent 3，同 cli 名
    `account push-token`，fg=FG-04，ct=CT-04 / CT-21，auth=session / agent_credential），
    路由总数 129 → 135；
  - `docs/api/routes/`：6 份路由文档按手册 4.2 的 18 项模板补齐；`docs/api/index.md` 两处计数
    129 → 135；
  - 事件类型清单**零新增**：令牌是通知渠道的目标，不是业务事实（规格 637 行），登记与撤销
    **不发射任何事件**（与 `account.profile_updated` 那类业务事实相反）；
  - 错误码清单**零新增**：platform / provider 未登记取值与非法 token_id 形状复用 OCH-1007（422），
    他人令牌与不存在同形 OCH-3001（403），跨账号抢用同一厂商令牌复用 OCH-4001（409）。
- **是否破坏性**：否（additive：仅新增 1 个 schema 文件 + 6 条操作；既有 129 条路由、全部模型、
  错误码字典与事件字典一字不改；`/api/app/v1/accounts`、`/api/agent/v1/accounts` 前缀与
  `session` / `agent_credential` 认证类别早已登记）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive；compat.baseline.json 快照随生成器更新
  （routes 129 → 135，schema_defs 145 → 150）
- **安全判据**：**路径不带 account_id**——令牌只能登记 / 列表 / 撤销调用者自身，水平越权在路由
  形状层不可能（SEC-012 / SEC-015）；**令牌本体只写不读**（SEC-010 / SEC-018），读面一律以
  token_id 引用；同一 `(provider, token)` 唯一归属一个账号，跨账号抢用 OCH-4001 且**绝不静默迁移
  归属**（否则等于把他人设备变成自己的通知出口）；登记面的 `device_id` 只是设备会话的关联线索，
  不新增任何会话语义或授权含义
- **诚实边界**：本批次只交付**可机械验证的令牌登记面**；真实 FCM / 厂商通道仍需外部厂商凭证与
  公网出网，本机不可验证，按 CLAUDE.md 硬约束 5 不写桩实现——KI-011 收窄为「仅真实厂商通道
  待接入」，不冒充已解决
- **文档与测试同步情况**：`docs/api/routes/` 6 份 + index 索引；`PushTokenTest` 覆盖登记 / 列表 /
  撤销往返（响应零令牌本体）、同账号重复登记幂等、跨账号抢占 OCH-4001 且归属不变、他人与不存在
  同形 OCH-3001、非法 platform / provider / token_id OCH-1007、CT-21 双面 `data` 逐字段一致、
  零业务事件但审计留痕、通知按活跃令牌扇出且不可重试失败自愈撤销、未配置推送零查表；
  CLI `account push-token` 与 CK-10 双向核对同步登记
- **提交标识**：见 feature/T-P6-08-ki011-push-tokens 提交记录

## [0.1.0] - 2026-11-16（KI-007 资料读写路由登记：`/accounts/me/profile` additive）

- **变更 ID**：CHG-022
- **日期**：2026-11-16
- **关联任务 ID**：T-P6-08 / KI-007（终态期按 `docs/known-issues.md` 计划版本清偿，不新增 T 编号，D-A-187）
- **影响 FG / CT**：FG-04 / CT-04 / CT-21 / FR-ACC-013 / AC-01 / AC-08 / AC-30 / SEC-012 / SEC-015 / H05
- **变更内容**：资料（头像 / 签名 / 简介）读写路由登记（此前资料只有域层与审计判据，无开放接口）——
  - `contracts/schemas/account.schema.json`（既有文件，新增 2 def，累计 6 def）：
    `AccountProfileView`（account_id / display_name / avatar_media_id / signature / bio /
    profile_version / source / created_at / updated_at / row_version）与
    `UpdateAccountProfileRequest`（display_name / avatar_media_id / signature / bio /
    expected_row_version 全部可选，`additionalProperties: false` 封闭四字段）；
    头像只以媒体 ID 引用呈现，**不含任何资源本体或转写文本**；
  - `contracts/openapi/openchat.app.v1.yaml` / `openchat.agent.v1.yaml`：各新增 2 条操作
    `GET` / `PATCH /accounts/me/profile`（App 面 `deviceSession`、Agent 面 `agentCredential`）；
  - `contracts/routes.allowlist.yaml`：4 条 additive 登记（App 2 + Agent 2，同 cli 名
    `account profile`，fg=FG-04，ct=CT-04 / CT-21，auth=session / agent_credential），
    路由总数 125 → 129；
  - `docs/api/routes/`：4 份路由文档按手册 4.2 的 18 项模板补齐；`docs/api/index.md` 两处计数
    125 → 129；
  - 事件类型清单**零新增**：`account.profile_updated` 自 T-P0-03 起已登记（events.yaml 14 行），
    本批次首次真实发射，接收面 = 账号自身（同 `account.status_changed` 口径 D-A-110）；
  - 错误码清单**零新增**：字段空白 / 未登记取值复用 OCH-1007，非本人媒体与不可用资源同形
    OCH-3001（D-A-067），乐观并发冲突复用 OCH-4001。
- **是否破坏性**：否（additive：仅新增 2 个 schema def + 4 条操作；既有 125 条路由、全部模型、
  错误码字典与事件字典一字不改；`/api/app/v1/accounts`、`/api/agent/v1/accounts` 前缀与
  `session` / `agent_credential` 认证类别早已登记）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive；compat.baseline.json 快照随生成器更新
  （operations 125 → 129）
- **安全判据**：**路径不带 account_id**——资料只能读 / 改调用者自身，水平越权在路由形状层不可能
  （SEC-012 / SEC-015 / H05）；Agent 面作者归属恒取凭证绑定账号（AC-09 口径）；头像只登记为媒体 ID
  引用，其可读性仍由媒体路由的所有者判定单独把关（D-A-067），本批次不放宽任何授权口径
- **文档与测试同步情况**：`docs/api/routes/` 4 份 + index 索引；`AccountProfileTest` 覆盖读写往返 /
  仅自身可达 / 乐观并发冲突 / 非本人媒体同形拒绝 / display_name 空白 / CT-21 双面差分 /
  `account.profile_updated` 事件 / 未登记路径 404；`openchatctl contract generate` 后
  `contract check` 逐字节复现

## [0.1.0] - 2026-11-16（T-P7-04 中继控制面路由登记：`/api/relay/v1` additive）

- **变更 ID**：CHG-021
- **日期**：2026-11-16
- **关联任务 ID**：T-P7-04
- **影响 FG / CT**：FG-19 / CT-19 / 规格 10.10（759—782 行）/ 规格 1407 行 / 规格 1421 /
  CFG-47—52 / H13 / AC-26 / AC-27
- **变更内容**：中继控制面路由登记（首次启用 `/api/relay/v1` 前缀下的操作，此前 `paths` 为空）——
  - `contracts/schemas/relay.schema.json`（新增 schema 文件，7 def）：`RelayType`
    （official_public / self_hosted / third_party_compatible，**无「明文转发」取值**）/
    `RelayRegistrationRequest` / `RelayRegistrationView` / `RelayHeartbeatRequest` /
    `RelayHeartbeatView` / `RelayEndpointView` / `RelayDeregistrationView`；
    全部模型 `additionalProperties: false`，**不含任何业务明文载荷字段**；
  - `contracts/openapi/openchat.relay.v1.yaml`：新增 4 条操作
    `POST /registrations`、`POST /heartbeats`、`GET /endpoints/current`、
    `DELETE /registrations/current`（security: relayCredential）；
  - `contracts/routes.allowlist.yaml`：4 条 additive 登记（surface=relay，fg=FG-19，ct=CT-19，
    auth=relay_credential，cli 分别为 `relay register` / `relay heartbeat` /
    `relay endpoint show` / `relay deregister`），路由总数 121 → 125；
  - `docs/api/routes/`：4 份路由文档按手册 4.2 的 18 项模板补齐；`docs/api/index.md` 两处计数
    121 → 125 并新增「中继与公网隧道」索引段；
  - 事件类型清单**零新增**（中继状态属可达性元数据，不为它发明事件类型）；
    错误码清单**零新增**（中继凭证无效复用既有 OCH-2006，连接数超限复用 OCH-5003，
    速率与心跳限流复用 OCH-5001 / OCH-5005，中继不可达复用 OCH-6002）。
- **是否破坏性**：否（additive：仅新增 1 个 schema 文件 + 4 条操作；既有 121 条路由、
  全部模型、错误码字典与事件字典一字不改；`/api/relay/v1` 前缀与 `relay_credential`
  认证类别自 T-P0-03 起已登记，本次只是首次在既有前缀下登记操作）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive；compat.baseline.json 快照随生成器更新
  （operations 121 → 125）
- **安全判据**：中继只转发端到端 TLS 密文、不终止 TLS、不持有任何服务器私钥（AC-26）；
  `server_id` 为唯一键、端点地址只是别名，地址变化不产生新身份（AC-27）；
  中继凭证与业务账号凭证完全分离，双向均不可用（规格 1421 / H13）
- **文档与测试同步情况**：`docs/api/routes/` 4 份 + index 索引；`relay/` 两个模块实现与
  `RelayTunnelTest` 验收；`openchatctl contract generate` 后 `contract check` 逐字节复现
- **提交标识**：见本仓库 feature/T-P7-04-relay-tunnel 分支提交记录

## [0.1.0] - 2026-11-16（T-P6-07 账号自助注销双面路由登记：App / Agent additive）

- **变更 ID**：CHG-018
- **日期**：2026-11-16
- **关联任务 ID**：T-P6-07
- **影响 FG / CT**：FG-05 / CT-05 / CT-21 / FR-STS-003 / FR-STS-004 / FR-ACC-016 / CFG-29 / H15 /
  13.7 / 附录 K / SEC-012 / SEC-015 / SEC-020 / SEC-023 / R06 / 手册 2.12 / AC-36
- **变更内容**：账号自助注销路由登记（App / Agent 双面，同一实现）——
  - `contracts/schemas/account-deletion.schema.json`（新增 schema 文件，4 def）：`DeletionStatus`
    （none / cooling / completed）/ `DeletionConfirmationIssued`（confirmation_token / expires_at /
    irreversible_notice / affected_scope）/ `AccountDeletionRequest`（confirmation_token 必填）/
    `AccountDeletionView`（status / started_at / cooldown_ends_at / cooldown_seconds /
    remaining_seconds / completed_at / irreversible_notice）；
  - `contracts/openapi/openchat.app.v1.yaml` + `openchat.agent.v1.yaml`：各新增 4 条路径
    `POST /accounts/deletion/confirmation`、`POST|DELETE|GET /accounts/deletion`
    （沿用 account tag，security 分别为 deviceSession / agentCredential）；
  - `contracts/routes.allowlist.yaml`：8 条 additive 登记（三条写路由幂等键必填，cli =
    `account deletion`，App / Agent 同一命令族）；
  - 事件类型清单零新增（`account.deletion_started` / `account.deletion_completed` 自 T-P1-01 起
    已登记，从未发射，本任务起真实发射）；错误码清单零新增（确认凭证无效 OCH-1007，冷却中重复
    申请沿用既有 OCH-4002，缺幂等键 OCH-1002，未登记查询参数 OCH-1005，无进行中申请 OCH-3001）。
- **是否破坏性**：否（additive：仅新增 1 个 schema 文件 + 8 条路由；既有路由、模型、错误码、
  事件与信封判据一字不改）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive；compat.baseline.json 快照随生成器更新
  （94 路由 / 97 schema defs / 41 错误码 / 66 事件类型）
- **用户裁决结论**：无新增用户裁决；自动裁决——(a) 二次确认落成**一次性确认凭证**而非人工审批或
  `confirm=true` 布尔字段：布尔无法阻止请求体重放与误重放，一次性凭证 + 标准写管线幂等键共同保证
  「一次签发只能确认一次」，且凭证与账号绑定（SEC-020 防凭证被盗后一键毁号）；(b) 冷却期语义以
  CFG-29 原文为准——**确认凭证在进入冷却前校验**，冷却期只有「撤销」一种主动动作，到期未撤销即完成，
  不存在冷却后的第二次确认（FR-STS-003 不强制真人二次确认，D-A-113）；(c) 申请期账号仍为
  `active`，冷却中由派生形态表达，避免「撤销后状态不可回退」与 `AccountService.setStatus`
  单调性冲突（D-A-116）；(d) 数据删除边界按 D-A-114 取最保守可验证口径：删账号自有数据、留他人
  历史与不可变事件行（`account` 行置 deactivated 墓碑）；(e) CFG-29 进必填正整数组，缺失或
  `<=0` 启动失败，禁止 0 跳过冷却（D-A-115）；(f) 见 `docs/decisions-auto.md` D-A-112—116。
- **文档与测试同步情况**：`docs/api/routes/` 8 份按 18 项模板写全并登记进 `docs/api/index.md`
  （86 → 94 份）；`AccountDeletionTest` 覆盖签发 → 申请 → 冷却 → 撤销 / 到期完成、凭证一次性与
  过期、双面对等与自身边界、数据删除规则逐表核对；生成物逐字节复现；CK-07 94 条路由双向一致
- **提交标识**：见 `feature/T-P6-07-account-deletion` 分支提交与合并记录

## [0.1.0] - 2026-11-16（T-P6-06 账号在线状态双面路由登记：App / Agent additive）

- **变更 ID**：CHG-017
- **日期**：2026-11-16
- **关联任务 ID**：T-P6-06
- **影响 FG / CT**：FG-05 / CT-05 / CT-21 / FR-STS-001 / FR-STS-002 / SEC-012 / SEC-015 /
  SEC-023 / R06 / 手册 2.12 / AC-35 / H16
- **变更内容**：账号在线状态读写路由登记（App / Agent 双面，同一实现）——
  - `contracts/schemas/account.schema.json`（新增 schema 文件，4 def）：`PresenceState`
    （online / offline / invisible / deactivating，与 M005 登记枚举一致）/
    `PresenceUpdateState`（online / offline / invisible，写面封闭清单）/
    `AccountStatusView`（account_id / status / visible / source / changed_at）/
    `UpdateAccountStatusRequest`（status 必填）；
  - `contracts/openapi/openchat.app.v1.yaml` + `openchat.agent.v1.yaml`：各新增 2 条路径
    `GET` / `PATCH /api/{app,agent}/v1/accounts/status`（沿用 account tag，security 分别为
    deviceSession / agentCredential）；
  - `contracts/routes.allowlist.yaml`：4 条 additive 登记（写路由幂等键必填，cli =
    `account status`，App / Agent 同一命令族）；
  - 事件类型清单零新增（`account.status_changed` 自 T-P1-01 起已登记，从未发射，本任务起真实
    发射）；错误码清单零新增（非法取值复用既有 OCH-1007，缺幂等键 OCH-1002，未登记查询参数
    OCH-1005）。
- **是否破坏性**：否（additive：仅新增 1 个 schema 文件 + 4 条路由；既有路由、模型、错误码、
  事件与信封判据一字不改）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive；compat.baseline.json 快照随生成器更新
  （86 路由 / 93 schema defs / 41 错误码 / 66 事件类型）
- **用户裁决结论**：无新增用户裁决；自动裁决——(a) 路径**不带 account_id**，只能读写调用者
  自身状态：在线状态若可被他人按 ID 读取即成「在线状态枚举」能力，规格未登记该能力，白名单
  硬门禁下不实现（SEC-012）；(b) 事件接收面 = 账号自身：FR-STS-001 只要求「状态变更必须生成
  事件并记录来源」，向他人广播属未登记的可见性面，保守不实现；(c) `visible` 由服务端派生下发
  （offline 与 invisible 对外同形），避免各客户端自行实现同一套判定而产生漂移；(d) 推送抑制
  经 `MessagePushNotifier` 的可选 `pushable` 钩子装配，**不进入消息 / 事件投递与任何授权判定**
  ——FR-STS-002 只允许改变「在线可见性与推送行为」，投递是授权语义（AC-20 由 `GroupAccessGuard`
  独担），两条面必须正交；(e) 见 `docs/decisions-auto.md` D-A-110 / D-A-111。
- **文档与测试同步情况**：`docs/api/routes/get|patch-api-{app,agent}-v1-accounts-status.md`
  四份按 18 项模板写全并登记进 `docs/api/index.md`（82 → 86 份）；`AccountStatusTest` 4 项
  （事件与来源 / 逐表零删除与离线仍可收发 / 推送抑制 / 双面对等与自身边界）；生成物 87 文件
  逐字节复现；CK-07 86 条路由双向一致
- **提交标识**：见 `feature/T-P6-06-account-presence` 分支提交与合并记录

## [0.1.0] - 2026-11-16（T-P6-04 群消息会话内发送路由登记：App / Agent 双面 additive）

- **变更 ID**：CHG-016
- **日期**：2026-11-16
- **关联任务 ID**：T-P6-04（补登 T-P6-02 的 CHG-015，见下一条）
- **影响 FG / CT**：FG-08 / FG-10 / CT-08 / CT-10 / CT-21 / FR-MSG-001 / 016 / 017 / 020 /
  FR-GRP-005 / FR-GRP-006 / FR-MED-006 / H09 / R06 / 手册 2.12 / AC-20
- **变更内容**：会话内发送消息路由登记（群消息对等入口）——
  - `contracts/schemas/message.schema.json`：新增 1 def `ConversationSendMessageRequest`
    （同 `SendMessageRequest` 去掉 `to_account_id`，会话由路径参数指定；正文 / 媒体引用 /
    转发三选一 anyOf、引用与转发互斥、媒体与正文 / 引用 / 转发互斥等口径逐字沿用）；
    **既有 `SendMessageRequest` 必填集一字不改**（改必填集属破坏性，additive 优先）；
  - `contracts/openapi/openchat.app.v1.yaml` + `openchat.agent.v1.yaml`：各新增 1 条路径
    `POST /api/{app,agent}/v1/conversations/{conversation_id}/messages`（沿用 conversation
    tag，security 分别为 deviceSession / agentCredential）；
  - `contracts/routes.allowlist.yaml`：2 条 additive 登记（写路由幂等键必填，cli =
    `conversation send`，App / Agent 同一命令族）；
  - 事件类型清单零新增（`message.created` 既有登记，接收面由领域层按会话形态给出：
    一对一 = 双方、群 = 当前有效成员全集）；错误码清单零新增（全部既有登记码复用）。
- **是否破坏性**：否（additive：仅新增 2 条路由 + 1 个 schema def；既有 `POST /messages`
  的必填集、语义、幂等指纹口径全部不变）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive；compat.baseline.json 快照随
  生成器更新（82 路由 / 89 schema defs / 41 错误码 / 66 事件类型）
- **用户裁决结论**：无新增用户裁决；自动裁决——(a) FR-GRP-005 要求「群消息须提供 Agent
  对等接口」，而既有登记只有读面 `GET /conversations/{id}/messages` 与必须携带
  `to_account_id` 的 `POST /messages`（`ensureDirect` 语义），群消息**写面无法被既有契约
  满足**，故按 additive 补登记而非改写既有必填集；(b) 消息写入不新增任何领域逻辑：
  `MessageService.sendText` / `sendMedia` 原样复用（H09 / FR-MSG-020 三种会话形态共用一套
  规则），HTTP 层把 `POST /messages` 的输入校验与写入段抽成
  `validateSendRequest` / `executeSendMessage` 单点，两条路由共用（避免第二套逻辑）；
  (c) 推送收件面复用领域层同一接收面（`MessageService.recipientsFor`）去掉发送者本人，
  不自行推导第二套接收面；(d) 见 `docs/decisions-auto.md` D-A-107。
- **文档与测试同步情况**：`docs/api/routes/post-api-app-v1-conversations-conversation_id-messages.md`
  与 `docs/api/routes/post-api-agent-v1-conversations-conversation_id-messages.md` 按 18 项
  模板登记（CK-07）；生成物 83 文件 `contract check` 逐字节复现；`GroupEventParityTest`
  4 项覆盖真人与 AI 成员事件逐字段一致 / Agent 面群操作同类事件 / 群消息双入口等价 /
  邀请—加入—退出链路事件面（AC-20）。
- **提交标识**：见本仓库 `feature/T-P6-04-group-event-delivery` 合并记录

## [0.1.0] - 2026-11-15（T-P6-02 群会话与成员资格路由登记：补登）

- **变更 ID**：CHG-015
- **日期**：2026-11-15
- **关联任务 ID**：T-P6-02（本条为 T-P6-04 巡检发现的登记缺口补登，契约内容与
  T-P6-02 提交时逐字一致，无任何新增 / 修改）
- **影响 FG / CT**：FG-10 / CT-10 / CT-21 / FR-GRP-001—008 / FR-MSG-020 / R06 / 手册 2.12
- **变更内容**：群会话与成员资格 HTTP 接口登记——新增 `contracts/schemas/group.schema.json`
  （13 def：GroupCreateRequest / GroupView / GroupMemberView / GroupMemberList /
  GroupInviteRequest / GroupInviteAcceptRequest / GroupRoleChangeRequest / GroupRenameRequest /
  GroupListPage 等）；App 面 10 条 + Agent 面 10 条 `/groups*` 路径（同一实现 `groupV1`，
  差异只在路径前缀与 `agentOnly` 认证适配层）；allowlist 20 条 additive 登记；事件零新增
  （复用 T-P6-01 已登记的 7 类 `conversation.*` 群事件）；错误码零新增。
- **是否破坏性**：否（additive）
- **版本处理**：契约版本维持 0.1.0；CK-12 判定 additive
- **用户裁决结论**：无新增用户裁决；自动裁决见 D-A-099 / D-A-100 / D-A-101 / D-A-102
  （群消息不登记新路由的原判据已被 T-P6-04 的 CHG-016 收窄为「读面零新增、写面 additive
  补登记」，原因见 CHG-016 与 D-A-107）
- **文档与测试同步情况**：`docs/api/routes/` 群接口 20 份条目已登记；生成物逐字节复现；
  `GroupRoutesTest` 覆盖双面差分与上限守卫
- **提交标识**：见 `feature/T-P6-02-group-api` 合并记录（本条文为补登，不计新增契约差异）

## [0.1.0] - 2026-11-15（T-P4-05 Agent 动态发布 / 修改 / 删除 / 互动接口登记）

- **变更 ID**：CHG-014
- **日期**：2026-11-15
- **关联任务 ID**：T-P4-05
- **影响 FG / CT**：FG-13 / FG-14 / CT-13 / CT-14 / CT-21 / FR-MOM-001 / 011 / 016 / R06（能力对等）/ 手册 2.12 / AC-09
- **变更内容**：Agent 面 13 条 `/api/agent/v1` 动态与互动路由登记（与 App 面 T-P4-02
  九条 + T-P4-04 四条路由共用同一实现同一判据，R06 / 手册 2.12「双入口一个字节不允许
  各写一套」，差异只在认证适配层——仅 Agent 凭证，agentOnly 解析器不回退设备会话库
  OCH-2001，D-A-056 先例）——
  - `contracts/openapi/openchat.agent.v1.yaml`：新增 13 条路径（POST/GET
    /api/agent/v1/moments、GET/DELETE /api/agent/v1/moments/{moment_id}、GET
    /api/agent/v1/accounts/{account_id}/moments、PATCH
    /api/agent/v1/moments/{moment_id}/audience、GET/POST/DELETE
    /api/agent/v1/moment_drafts、POST /api/agent/v1/interactions/likes、DELETE
    /api/agent/v1/interactions/likes/{moment_id}、POST
    /api/agent/v1/interactions/comments、DELETE
    /api/agent/v1/interactions/comments/{comment_id}），沿用既有 moment tag，
    security 全部 agentCredential；作者归属取凭证绑定账号（AC-09 作者归属明确），
    source 标注 =agent 同 CFG-34 门控口径；
  - `contracts/routes.allowlist.yaml`：13 条路由 additive 登记（auth:
    agent_credential，写路由全部幂等键必填，cli 沿用 moment 命令族）；
  - schema def 零新增（全部复用 moment.schema.json 既有 12 def，一处定义全平台引用
    手册 3.1）；事件类型清单零新增（moment.created / audience_changed / deleted /
    liked / unliked / commented / comment_deleted 全部既有登记）；错误码零新增
    （OCH-1002 / 1003 / 1004 / 1005 / 1006 / 1007 / 2001—2004 / 3001 / 3002 / 3003 /
    3005 / 4001 / 4003 / 4004 / 5001 / 7002 全部既有登记）；
  - 举报面不随本批次登记（计划书 7.5 任务名含「举报」，保守方案：举报接口随对应
    治理任务登记后实现，FR-MOM-010 动态转发不进入已确认范围——维持 T-P4-01 既有口径）。
- **是否破坏性**：否（additive：仅新增 13 条新路由；未改动既有路由 / schema def /
  必填集 / 枚举 / 错误码语义 / 事件类型清单）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive；compat.baseline.json
  快照随契约变更由生成器更新（58 路由 / 75 schema defs / 41 错误码 / 66 事件类型）
- **用户裁决结论**：无新增用户裁决；自动裁决——Agent 面动态路由与 App 面共用同一
  HTTP 实现函数（momentV1 / momentInteractionV1 双入口），仅装配层差异（agentPipeline /
  agentAuthResolver）；个人空间路由 `moment space` cli 登记沿用查询面命名（无独立
  openchatctl 命令实现归属，KI-005 口径）
- **文档与测试同步情况**：docs/api/routes 13 条路由文档按 18 项模板登记（CK-07）；
  生成物重新产出（contract check 69 文件逐字节复现）；MomentAgentRoutesTest 随实现
  提交；CT-13 / CT-14 独立契约测试集随 T-P4-07
- **提交标识**：见本仓库 feature/T-P4-05-agent-moment-api 合并记录

## [0.1.0] - 2026-11-15（T-P4-04 动态互动 HTTP 接口登记）

- **变更 ID**：CHG-013
- **日期**：2026-11-15
- **关联任务 ID**：T-P4-04
- **影响 FG / CT**：FG-14 / CT-14 / FR-MOM-007 / 010 / 011 / 013 / 015 / H18 / 附录 11（Comment / Like「需唯一约束与作者权限校验」）/ 计划书 7.5
- **变更内容**：动态互动 App 面 HTTP 接口契约登记（领域层 MomentInteractionService
  T-P4-01 已就绪，守卫收敛单点 T-P4-03）——
  - `contracts/schemas/moment.schema.json`：新增四 def——MomentLikeRequest（点赞请求，
    moment_id 必填）、MomentLikeView（点赞回执：动态 ID / 操作账号 / source（CFG-34 门控）/
    时间）、MomentCommentRequest（评论请求，moment_id + content 必填，空白 OCH-1007）、
    MomentCommentView（评论回执：标识 / 正文 / source（门控）/ 时间；软删除口径登记）；
    顶层描述补互动接口路由面与事件接收面口径（可见性继承原动态受众 FR-MOM-015，
    通知与事件不泄漏给无权限账号 FR-MOM-011 / 015）；
  - `contracts/openapi/openchat.app.v1.yaml`：新增 4 条路径（POST
    /api/app/v1/interactions/likes、DELETE /api/app/v1/interactions/likes/{moment_id}、
    POST /api/app/v1/interactions/comments、DELETE
    /api/app/v1/interactions/comments/{comment_id}），沿用既有 moment tag；
  - `contracts/routes.allowlist.yaml`：4 条路由 additive 登记（FG-14 / CT-14，写路由
    全部幂等键必填）；
  - 事件类型清单零新增（moment.liked / unliked / commented / comment_deleted 为
    T-P0 基线既有登记，白名单硬门禁）；错误码零新增（OCH-1002 / 1007 / 3001 / 3002 /
    4001 / 4003 全部既有登记）。
- **是否破坏性**：否（additive：新增 schema def 与四条新路由；未改动既有路由 / 必填集 /
  枚举 / 错误码语义 / 事件类型清单）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive；compat.baseline.json
  快照随契约变更由生成器更新
- **文档与测试同步**：docs/api 四条条目随本批次登记（CK-07）；路由测试随实现提交
  （MomentInteractionRoutesTest）；CT-14 独立契约测试集随 T-P4-07。

## [0.1.0] - 2026-11-15（T-P4-02 空间动态 HTTP 接口登记）

- **变更 ID**：CHG-012
- **日期**：2026-11-15
- **关联任务 ID**：T-P4-02
- **影响 FG / CT**：FG-13 / CT-13 / FR-MOM-001—009 / 012 / 013 / 014 / 014A / 016 / 附录 11 / 附录 F / AC-06（T-P4-03 差分面）/ H18
- **变更内容**：空间动态 App 面 HTTP 接口契约先行登记（领域层 T-P4-01 已就绪）——
  - `contracts/schemas/moment.schema.json`（新增）：MomentAudienceScope（三态封闭清单）、
    MomentAudienceSpec（scope + 指定目标，specified 必带目标 / 非 specified 不得带目标
    OCH-1003）、MomentContent（长度上限 CFG-36 服务端复核不写死契约）、
    MomentPublishRequest（content | media_ids 至少其一非空，audience 缺省全部联系人）、
    MomentMediaRefView（动态图片引用段，附录 F）、MomentView（audience_version 最新
    快照版本可追溯，受众目标清单不下发）、MomentListPage、MomentDraftSaveRequest /
    MomentDraftView（草稿按所有者单行 upsert）；
  - `contracts/openapi/openchat.app.v1.yaml`：新增 9 条路径（POST+GET /moments、
    GET+DELETE /moments/{moment_id}、GET /accounts/{account_id}/moments、PATCH
    /moments/{moment_id}/audience、GET+POST+DELETE /moment_drafts），moment tag 既有
    登记启用；
  - `contracts/routes.allowlist.yaml`：9 条路由 additive 登记（FG-13 / CT-13，写路由
    全部幂等键必填，动态流与个人空间 CFG-43 回落 CFG-39 keyset 游标分页）；
  - 事件类型清单零新增（moment.created / audience_changed / deleted 为 T-P0 基线既有
    登记，白名单硬门禁）；错误码零新增（OCH-1007 / 1003 / 1006 / 3001 / 3002 / 3003 /
    4001 全部既有登记）。
- **是否破坏性**：否（additive：新 schema 文件与九条新路由；未改动既有路由 / 必填集 /
  枚举 / 错误码语义 / 事件类型清单）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive；compat.baseline.json
  快照随契约变更由生成器更新
- **文档与测试同步**：docs/api/routes 九条条目随本批次登记（CK-07）；路由测试随实现
  提交（AppRoutesTest 动态批次）；CT-13 / CT-14 独立契约测试集随 T-P4-07。

## [0.1.0] - 2026-11-14（T-P3-05 媒体消息与引用派生授权登记）

- **变更 ID**：CHG-011
- **日期**：2026-11-14
- **关联任务 ID**：T-P3-05
- **影响 FG / CT**：FR-MED-006 / FR-MED-004 / FR-MED-005 / FR-MSG-015 / FR-AUD-004 / 规格 211 行 / 附录 F / AC-04 / AC-17 / CT-21
- **变更内容**：媒体消息（image / voice）与消息-媒体引用派生授权——
  - `contracts/schemas/message.schema.json`：MessageContent 去掉 minLength（媒体消息正文
    恒为空串，附录 F「不把文件路径写入正文」；text 消息服务端仍拒绝空白 OCH-1007）；
    MessageView additive 增加可选 `media` 段（MessageMediaRefView）与 type 登记
    image / voice；SendMessageRequest additive 增加可选 `media_id`（anyOf 扩为
    content | media_id | forward 三选一，媒体消息与真人入口同类型 FR-MED-006）；
    新增 MessageCreatedPayload（message.created 载荷：标识字段 + 可选 media 段——
    规格 211 行「向 Agent 投递图片消息事件，提供受控媒体访问方式与必要元数据」）；
    SearchPage description 扩为文字消息 + 已成功转写的语音消息（转写文本纳入搜索，
    承接 T-P3-04 登记）；
  - `contracts/schemas/media.schema.json`：新增 MessageMediaRefView（media_id / 类型 /
    封装 / 实测字节 / 排序位置 / 校验值 / 尺寸或时长——附录 F「MediaAsset ID 和排序位置
    引用」；接收方授权由引用行派生）；MediaTranscriptionCompletedPayload 接收面口径更新
    （所有者 + 会话参与者，D-A-063 预留的本任务分发面落地）；
  - `contracts/events.yaml`：既有登记事件 message.created 补 payload_ref（事件类型清单
    零新增，白名单硬门禁）；
  - `contracts/errors.yaml` 按手册 9.4 新增 OCH-4008（媒体仍被引用，409）：所有者删除
    仍被引用的媒体被拒绝（附录 F「按引用计数清理，不得删仍被引用的文件」；
    routes.allowlist DELETE 媒体路由既有 notes「所有者删除（未被引用）」的判据落码），
    既有码段判据均不覆盖（不挪用）；
  - `contracts/routes.allowlist.yaml`：POST /messages、search 与媒体 GET / DELETE 六条
    notes 更新（三选一输入、引用派生授权、OCH-4008），路由清单零新增；
  - 生成物重新产出（DTO、routes/routes.json、docs/api 参考源）。
- **是否破坏性**：否（additive：新增可选字段与新 schema def；MessageContent minLength
  放宽仅影响媒体消息新取值空串，既有 text 消息取值集合不变；未改动既有必填集、
  枚举、错误码语义、事件类型清单）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive；compat.baseline.json
  快照随契约变更由生成器更新
- **用户裁决结论**：无新增用户裁决；自动裁决见 docs/decisions-auto.md D-A-065—067
  （媒体消息不带附言、首版单媒体引用、引用派生授权与 OCH-4008）
- **文档与测试同步情况**：docs/api 同步产出；领域守卫 MediaServiceTest /
  MessageMediaDomainTest、路由 AppRoutesTest / MediaRoutesTest / AgentRoutesTest
  （CT-21 媒体差分）、SchemaConstraintsTest M026 守卫批次与 MockAgentLoopE2ETest
  媒体场景（AC-04 API 侧）同批提交
- **提交标识**：见本仓库 feature/T-P3-05-agent-media-messages 合并记录

## [0.1.0] - 2026-11-14（T-P3-04 语音转写适配器：元数据转写段与事件载荷登记）

- **变更 ID**：CHG-010
- **日期**：2026-11-14
- **关联任务 ID**：T-P3-04
- **影响 FG / CT**：FR-AUD-001 / 004 / 005 / 006 / 规格 13.3 / 附录 E 语音转写状态机 / 附录 D 事件面
- **变更内容**：`contracts/schemas/media.schema.json` 新增四个 schema def——
  MediaTranscriptionStatus（五态：pending / processing / succeeded / failed / unsupported，
  附录 E 状态机；状态与语音消息状态分离，规格 13.3）、MediaTranscriptionView（任务可查询
  视图：状态 / 文本 / 原因 / 适配器标识 / 时间戳，FR-AUD-004；凭证不入库不出服务端，
  FR-AUD-006）、MediaTranscriptionCompletedPayload（message.transcription_completed 载荷，
  含转写文本）、MediaTranscriptionFailedPayload（message.transcription_failed 载荷，
  payload.status 区分 failed / unsupported——事件类型清单不扩，白名单硬门禁，D-A-063）。
  `MediaAssetView` additive 增加可选 `transcription` 段（仅 voice 媒体且 CFG-13 已配置时
  在场；pending / processing 期只有状态无结果，终态经事件同步，规格 981 行第 6 项）。
  `contracts/events.yaml` 为既有登记事件 message.transcription_completed /
  message.transcription_failed 补 payload_ref 指向（事件本身零新增，附录 D 既有登记；
  transcription_failed summary 文字补 D-A-063 说明）。契约零新增路由、错误码。
- **是否破坏性**：否（纯 additive：新 schema def + 既有视图新增可选字段 + 既有事件补
  payload_ref；未改动既有字段、枚举、错误码、事件类型清单）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive（6 项 additive 变更）；
  compat.baseline.json 快照随契约变更由生成器更新
- **用户裁决结论**：无新增用户裁决；自动裁决 D-A-062（转写状态独立成行 M025 不写
  media_asset——转写失败不破坏原媒体）与 D-A-063（非成功终态统一发射
  message.transcription_failed，payload.status 区分 failed / unsupported——事件类型
  清单不扩，白名单硬门禁）
- **文档与测试同步情况**：docs/data/schema.md M025 段登记；生成物重新产出（contract
  check 55 文件逐字节复现）；TranscriptionServiceTest 8 项 + MediaRoutesTest 转写元数据
  用例 + OchRuntimeConfigTest CFG-13 用例 + SchemaConstraintsTest M025 守卫批次全过
- **提交标识**：见本仓库 feature/T-P3-04-transcription-adapter 合并记录

## [0.1.0] - 2026-11-14（T-P3-01 媒体模块 MediaAsset 两步上传 / 受控读取 / 授权撤销登记）

- **变更 ID**：CHG-009
- **日期**：2026-11-14
- **关联任务 ID**：T-P3-01
- **影响 FG / CT**：FG-11 / CT-11 / FR-MED-001 / 004 / 005 / FR-ACC-003 / FR-MED-006 前置（Agent 对等）/ 手册 2.12 R06
- **变更内容**：`contracts/openapi/openchat.app.v1.yaml` 与 `contracts/openapi/openchat.agent.v1.yaml`
  各登记 5 条媒体路由（双入口同一模型，R06 能力对等）——POST /media/uploads（申请上传，
  FR-MED-004 第一步）、POST /media/uploads/{media_id}/content（完成上传，octet-stream 内容
  受理，FR-MED-001 实测校验）、GET /media/{media_id}（元数据受控读取）、
  GET /media/{media_id}/content（内容受控读取，响应附 X-Openchat-Media-Sha256 校验值头）、
  DELETE /media/{media_id}（删除 + 访问授权撤销）。
  新增 schema：media.schema.json（MediaUploadRequest / MediaAssetView / MediaType / MediaFormat /
  MediaStatus / MediaLimits——声明值仅作资源保护预检，服务端从字节内容复核为权威，规格 I.5；
  MediaAssetView 不含存储位置，媒体 URL 不作永久身份、不返回可猜测直链）。
  `contracts/routes.allowlist.yaml` 登记 10 条路由（App 面 auth: session、Agent 面
  auth: agent_credential，cli 列登记 media upload / get / delete 命令名）。
  契约零新增错误码与事件类型：媒体域全部复用已登记码（OCH-1001 / 1005 / 1006 / 1007 / 3001 /
  4001 / 4003 / 4004 / 5002 / 5004）与已登记事件（media.upload_completed /
  media.access_revoked，附录 D 既有登记）。
- **是否破坏性**：否（纯新增：新路由 + 新 schema，未改动既有字段、枚举、错误码、事件）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive；compat.baseline.json 快照随
  契约变更由生成器更新（补齐 CHG-003—008 期间缺登记的 OCH-4007 / 4010 / 7005 与对应 schema）
- **用户裁决结论**：无新增用户裁决；自动裁决 D-A-061——受控读取为派生模型（所有者实时鉴权，
  不设独立媒体授权表：授权 = 所有权本身，非所有者 / 不存在 / 已删除同形 OCH-3001 不暴露
  存在性；授权撤销 = 删除，行保留审计，media.access_revoked 每资源至多一次）
- **文档与测试同步情况**：docs/api/routes/ 10 条路由文档按 18 项模板登记（CK-07）；生成物
  重新产出（contract check 51 文件逐字节复现）；MediaServiceTest 6 项 + MediaRoutesTest 4 项 +
  MediaInspectorTest 2 项 + SchemaConstraintsTest M024 守卫批次全过
- **提交标识**：见本仓库 feature/T-P3-01-media-module 合并记录

## [0.1.0] - 2026-11-14（T-P2-09 Agent REST 会话 / 消息 / 事件 / 用量接口登记）

- **变更 ID**：CHG-008
- **日期**：2026-11-14
- **关联任务 ID**：T-P2-09
- **影响 FG / CT**：FG-08 / FG-09 / FG-15 / CT-08 / CT-09 / CT-15 / CT-21 / R06（能力对等）
- **变更内容**：`contracts/openapi/openchat.agent.v1.yaml` 登记 13 条 `/api/agent/v1` 路由——
  会话与消息 8 条（GET conversations、GET conversations/{id}/messages、
  PATCH conversations/{id}/read_position、POST messages、GET sync、DELETE messages/{id}、
  DELETE messages/{id}/self_view、GET messages/search；与 App 入口同一领域服务同一模型，
  R06 / 手册 2.12）；Webhook 订阅与投递管理 4 条（GET/POST webhooks/subscriptions、
  GET webhooks/deliveries、POST webhooks/deliveries/{event_id}/replay，FG-15 / CT-15 /
  KI-005 接线）；用量审计查询 1 条（GET usage，规格 12.2 第 12 项 / 手册 2.13 查询面）。
  新增 schema：usage.schema.json（UsagePage / UsageRequestView）、webhook.schema.json
  （WebhookSubscriptionView / WebhookSubscriptionListPage / WebhookSubscribeRequest /
  WebhookDeliveryView / WebhookDeliveryListPage / WebhookReplayResult）。
  `contracts/errors.yaml` 新增 OCH-4010（账号名已占用，409：T-P1-02 UsernameTaken 域层判定
  的 API 映射补登，注册 HTTP 路由随后续契约登记批次接线）；conflict 类描述同步。
  `contracts/routes.allowlist.yaml` 登记 12 条路由（auth: agent_credential，cli 列登记
  conversation / message / event / usage 命令名）。
- **是否破坏性**：否（纯新增：新路由 + 新 schema + 新错误码，未改动既有字段、枚举、事件类型）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive，基线快照不变
- **用户裁决结论**：无新增用户裁决；自动裁决——D-A-056（Agent 面仅 Agent 凭证，agentOnly
  解析器不回退设备会话库，设备会话 OCH-2001）；D-A-057（usage 只读面口径：读路由不经标准
  写管线不产生审计行，本查询面如实反映该口径；按 request_id 升序 keyset 分页）；补投非死信态
  沿用 T-P2-06 已登记 OCH-1007（无「状态不允许」专项码，不挪用 OCH-4005）
- **文档与测试同步情况**：docs/api/routes/ 13 条路由文档按 18 项模板登记（CK-07）；生成物
  重新产出（contract check 46 文件逐字节复现）；AgentRoutesTest 6 项 + WriteInfrastructureTest
  审计读取面新增用例 + AgentSubscriptionServiceTest https / 封闭清单守卫用例 + core 事件查询
  面用例全过
- **提交标识**：见本仓库 feature/T-P2-09-agent-rest 合并记录

## [0.1.0] - 2026-11-14（T-P2-08 跨通道去重与同时启用策略口径登记）

- **变更 ID**：CHG-007
- **日期**：2026-11-14
- **关联任务 ID**：T-P2-08
- **影响 FG / CT**：H20 / AC-18 / CT-15 / CT-21（双通道去重判据口径）
- **变更内容**：`contracts/asyncapi/openchat.events.v1.yaml` agentWebhook 与 agentWebSocket
  通道 description 登记跨通道去重与同时启用策略口径——双通道消费同一事件行（同一事件 ID、
  类型、版本与去重语义，规格 7.8 / 1453 行）；同时启用 = 两通道全量投递，服务端不择一投递，
  同一事件不得触发重复业务副作用由接收方按 event_id 去重保证；Webhook 通道为订阅驱动
  （投递行 + 附录 E 状态机），event_types 过滤清单只收窄 Webhook 投递面，WebSocket 通道为
  连接驱动（按账号全量消费事件表，不写投递行、不受过滤清单收窄）；Webhook 投递状态事件
  （agent.webhook_status_changed，dead / 手工补投转换发射，D-A-055）同源豁免不经 Webhook
  通道投递（防自指死信循环），仅经 WebSocket 通道与断线补拉可达。
- **是否破坏性**：否（描述性登记；信封 schema、事件字典、路由白名单零改动，无新增字段 /
  路由 / 错误码 / 事件类型）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive，基线快照不变
- **用户裁决结论**：无新增用户裁决；自动裁决——发射面取最小（仅 dead 与手工补投转换发射，
  confirmed / retrying 不发射，D-A-055）；同源豁免与 event_types 过滤清单正交（显式订阅状态
  事件同样豁免，D-A-051 最保守防自指方案落地）
- **文档与测试同步情况**：生成物重新产出（contract check 38 文件逐字节复现）；同时启用双通道
  同一事件行、websocket 订阅无投递行、死信 / 补投状态事件同源豁免、死信冻结不重复发射、
  过滤清单与豁免正交由 CrossChannelDeliveryPolicyTest 6 项覆盖；重复 dispatch 不新增投递行
  由 WebhookDeliveryServiceTest 既有断言覆盖
- **提交标识**：见本仓库 feature/T-P2-08-cross-channel-dedup 合并记录

## [0.1.0] - 2026-11-14（T-P2-07 WebSocket 连接与控制帧协议登记）

- **变更 ID**：CHG-006
- **日期**：2026-11-14
- **关联任务 ID**：T-P2-07
- **影响 FG / CT**：FG-16 / CT-16 / CT-15（双通道信封同构 H20 复核）
- **变更内容**：`contracts/asyncapi/openchat.events.v1.yaml` agentWebSocket 通道 description
  登记连接与控制帧协议口径——认证：握手 `Authorization: Bearer <Agent 凭证令牌>`（agent_credential；
  设备会话不适用本通道），令牌缺失 / 未知关闭码 4401，已吊销 / 停用 / 过期关闭码 4403；凭证
  吊销 / 停用 / 轮换后已建立连接立即 4403 断开（H07）。心跳：RFC 6455 ping/pong，间隔
  CFG-16。事件推送：信封帧与 EventEnvelope 消息同构（Webhook / WebSocket 同一事件 ID 与去重
  语义，H20），signature 字段口径同 agentWebhook（D-A-047）。控制帧（JSON 文本帧）：客户端
  `{"kind":"pull","cursor":<server_cursor>,"limit":<int>?}`，补拉按游标幂等、升序、limit 缺省
  CFG-19，显式超限返回错误帧 OCH-5005（retryable，建议退避 CFG-35）且连接不断开；服务器
  响应为事件信封帧 + 终止帧 `{"kind":"pull_complete","cursor":…,"delivered":…}` 与错误帧
  `{"kind":"error","code":"<OCH-xxxx>",…}`。连接数：CFG-33 超限拒绝新连接（OCH-5003，关闭码
  4429）不踢已有连接。协议错误（坏 JSON / 未知 kind / 缺 cursor / 负游标 / 非正 limit）关闭码
  4400。无任何结构变更（不新增字段 / 路由 / 错误码 / 事件类型）。
- **是否破坏性**：否（描述性登记；信封 schema、事件字典、路由白名单零改动）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive，基线快照不变
- **用户裁决结论**：无新增用户裁决；自动裁决——WS 关闭码（4400 / 4401 / 4403 / 4429）为
  WebSocket 传输层语义，不占用 OCH- 错误码白名单（CK-03 字典封闭），以 asyncapi 通道描述
  登记为唯一口径（D-A-052）；控制帧 kind 枚举（pull / pull_complete / error）随协议描述登记，
  不另立 schema 文件（首版控制帧仅一种客户端动作，事件补拉复用 eventsAfter 同一实现，
  手册 2.11「一个字节都不允许各写一套」）
- **文档与测试同步情况**：生成物重新产出（contract check 38 文件逐字节复现）；认证关闭码、
  补拉幂等与验签、CFG-33 拒绝、H07 断链、断线恢复补齐、实时推送由 AgentWebSocketRoutesTest
  9 项 + AgentWebSocketGatewayTest 8 项覆盖；CT-16 判据（心跳 / 重连 / 断线游标 / 补拉 /
  连接数限制 / 吊销断链齐备）逐项对应
- **提交标识**：见本仓库 feature/T-P2-07-ws-event-channel 合并记录

## [0.1.0] - 2026-11-14（T-P2-06 Webhook 投递签名机制登记）

- **变更 ID**：CHG-005
- **日期**：2026-11-14
- **关联任务 ID**：T-P2-06
- **影响 FG / CT**：FG-15 / CT-15
- **变更内容**：`contracts/asyncapi/openchat.events.v1.yaml` agentWebhook 通道 description
  登记 Webhook 签名机制口径（D-A-047）——signature 字段值 `t=<unix秒>,v1=<base64(DER)>`、
  签名密钥为服务器身份密钥（CFG-04，SHA256withECDSA / P-256）、签名串 = 时间戳行 + 信封
  身份字段换行拼接、接收方防重放窗口 300 秒、at-least-once 投递语义与接收方按 event_id
  去重、投递状态机六态；无任何结构变更（不新增字段 / 路由 / 错误码 / 事件类型）。
- **是否破坏性**：否（描述性登记；信封 schema、事件字典、路由白名单零改动）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive，基线快照不变
- **用户裁决结论**：无新增用户裁决；D-A-047 自动裁决——签名密钥复用 CFG-04 服务器身份
  私钥（附录 I 明文把 Webhook 签名列于其生效与影响），不为订阅另发明密钥存储（数据目录
  不含密钥，CFG-64 / H23）；时间戳编入 signature 字段值内而非新增信封字段（信封
  additionalProperties:false，零结构契约变更）
- **文档与测试同步情况**：生成物重新产出（asyncapi 拷贝逐字节一致）；签名 / 防重放 / 篡改
  拒绝由 WebhookSignatureTest 与 WebhookDeliveryServiceTest 覆盖；CT-15 判据（签名、时间戳、
  防重放、超时、退避、死信、补投齐备）由 WebhookDeliveryServiceTest 全部覆盖
- **提交标识**：见本仓库 feature/T-P2-06-webhook-delivery 合并记录

## [0.1.0] - 2026-11-14（T-P2-02 消息 API：发送 / 历史 / 已读 / 同步登记）

- **变更 ID**：CHG-003
- **日期**：2026-11-14
- **关联任务 ID**：T-P2-02
- **影响 FG / CT**：FG-08 / FG-09 / CT-08 / CT-09
- **变更内容**：登记会话与消息五个端点（全部 auth: session）——
  - `contracts/routes.allowlist.yaml`：新增 `GET /api/app/v1/conversations`、
    `GET /api/app/v1/conversations/{conversation_id}/messages`、
    `PATCH /api/app/v1/conversations/{conversation_id}/read_position`（幂等）、
    `POST /api/app/v1/messages`（幂等）、`GET /api/app/v1/sync`；
  - `contracts/openapi/openchat.app.v1.yaml`：五条 paths 登记（keyset 游标分页、
    已读位置单调不回退、幂等键必填语义写入 description）；
  - `contracts/schemas/message.schema.json`：新增共享模型 MessageContent / MessageView /
    SendMessageRequest / SendMessageResult / ReadPosition / ReadPositionRequest /
    MessageHistoryPage / ConversationSummary / ConversationListPage / SyncChangeKind /
    SyncChange / SyncPage；
  - 生成物重新产出（DTO、routes/routes.json、docs/api 参考源）。
- **是否破坏性**：否（纯新增：新路由 + 新 schema，未改动既有字段、枚举、错误码、事件）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive，基线快照不变
- **用户裁决结论**：无新增用户裁决；错误码不新增——消息域全部复用已登记码
  （OCH-3001 成员资格与不泄露存在性、OCH-3004 关系 / 屏蔽 / 注销拒绝、OCH-1007
  字段超限、OCH-1004 limit 超限、OCH-1005 过滤参数未登记、OCH-4004 游标无效、
  OCH-4001 幂等冲突），不存在既有判据覆盖不了的场景
- **文档与测试同步情况**：生成 docs/api 同步产出；CT-08 / CT-09 判据由
  AppRoutesTest（8 项）与 ReadPositionSyncDomainServiceTest（6 项）覆盖；
  server-jvm 路由实现与契约登记同批提交
- **提交标识**：见本仓库 feature/T-P2-02-message-api 合并记录

## [0.1.0] - 2026-11-14（T-P1-07 服务器元信息接口登记）

- **变更 ID**：CHG-002
- **日期**：2026-11-14
- **关联任务 ID**：T-P1-07
- **影响 FG / CT**：FG-01 / CT-01
- **变更内容**：登记首条业务路由——
  - `contracts/routes.allowlist.yaml`：新增 `GET /api/server/v1/metadata`（auth: none、幂等不适用、cli: server info）；
  - `contracts/openapi/openchat.server.v1.yaml`：paths 增加 /metadata 操作（200 封装 ServerMetadata、409 OCH-4003、503 平台错误）；
  - `contracts/schemas/server.schema.json`：新增共享模型 ServerMetadata / FederationStatus / RegistrationPolicy / MediaLimits / CapabilityAdapter / RelayEndpoint / CertFingerprint；
  - 生成物重新产出（DTO、routes/routes.json、文档参考源）；
  - 生成器修正两处（contractgen/model.py：schemas 目录改为 glob 扫描，不再硬编码文件名清单；
    contractgen/validate.py：前缀校验 startswith 传 tuple——此前路由清单恒空未暴露）；
  - `contracts/errors.yaml` 按手册 9.4 新增 OCH-7005（服务器身份不可用，503）：元信息接口的
    平台级失败需要已登记码，既有 OCH-7001—7004 判据均不覆盖（不挪用）。
- **是否破坏性**：否（纯新增：新路由 + 新 schema，未改动既有字段、枚举、错误码、事件）
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive，基线快照不变
- **用户裁决结论**：无新增用户裁决；D-A-021 自动裁决——隐私链接（规格 10.5 元信息内容之一）不在本版契约登记：附录 I 64 变量字典无隐私链接变量、统一 Web 平台隐私与协议页属 T-P1-10，届时以 additive 变更补登，禁止现在填假值
- **文档与测试同步情况**：docs/api/routes/get-api-server-v1-metadata.md 按 18 项模板登记；CT-01 守卫测试随 server/jvm 实现；CLI server info / server health 同步实现
- **提交标识**：见本仓库 feature/T-P1-07-server-metadata 合并记录

## [0.1.0] - 2026-11-16（T-P6-11 注册 / 登录 / 关系契约登记）

- **变更 ID**：CHG-020
- **日期**：2026-11-16
- **关联任务 ID**：T-P6-11
- **影响 FG / CT**：FG-02（CT-02）/ FG-03（CT-03）/ FG-07（CT-07）；判据面 AC-19（双通道注册等价 + 风控）/ AC-34（Agent 自助注册后独立完成加好友 / 私聊 / 群聊 / 发动态）
- **变更内容**：
  - 新增 `contracts/schemas/auth.schema.json`：`ActorType` / `RegisterChannel` / `HumanRegistrationRequest` /
    `HumanLoginRequest` / `AgentSelfRegistrationRequest` / `AccountRegistrationView` / `HumanLoginView` /
    `VerificationMethod` / `RegistrationPolicyView` 共 9 个 def；
  - 新增 `contracts/schemas/relation.schema.json`：`RelationRequestStatus` / `RelationStatus` /
    `RelationRequestCreateRequest` / `RelationRequestView` / `RelationView` / `RelationList` 共 6 个 def；
  - `openapi.app.v1.yaml` 新增 5 条路径：`POST /auth/registrations`、`POST /auth/sessions`、
    `POST /relations/requests`、`POST /relations/requests/{request_id}/acceptance`、`GET /relations`；
  - `openapi.agent.v1.yaml` 新增 5 条路径：`POST /self-registration/registrations`、
    `GET /self-registration/policy`、`POST /relations/requests`、
    `POST /relations/requests/{request_id}/acceptance`、`GET /relations`；
  - `routes.allowlist.yaml` 白名单 111 → 121（App 5 + Agent 5），全部标注 fg / ct / cli / idempotent / auth。
- **是否有事件变更**：否。注册与关系事件 `account.registered` / `relation.request_created` /
  `relation.request_accepted` 等**已在册**（`contracts/events.yaml` 13 / 26—32 行），本变更零新增事件类型。
- **是否有错误码变更**：否。全部复用既有 41 码（OCH-1002 缺幂等键 / OCH-1003 跨服 / OCH-1007 字段范围 /
  OCH-2003 口令或令牌无效 / OCH-2005 邀请无效 / OCH-3001 不存在 / OCH-3004 屏蔽 /
  OCH-3005 越权 / OCH-4001 幂等冲突 / OCH-4002 状态冲突 / OCH-4005 重复申请 / OCH-5001 限流）。
- **是否破坏性**：否（纯新增：新 schema 文件 + 新路径 + 新白名单条目，未改动任何既有字段、枚举、错误码、事件）。
- **版本处理**：契约版本维持 0.1.0；CK-12 diff 判定 additive；兼容基线随生成更新（121 operations / 138 defs）。
- **为何这三组此前未登记**：D-A-070（用户 2026-11-14 裁决「API 侧等价复评」）明确注册 / 登录 / 资料 /
  关系路由的登记批次「随首个依赖任务落」；T-P2-09 亦记录「注册 / 登录 / 资料路由无归属任务」。
  T-P6-11 的 AC-34（Agent 自助注册 E2E）与 AC-19（双通道等价）是首个真实依赖这两组路由的任务，
  故在本任务契约先行登记并同批实现（D-A-124）。
- **范围收敛（不登记不实现）**：刷新 / 退出 / 会话列表（FG-02 其余接口）、拒绝 / 取消好友申请、
  账号 ID 搜索与二维码解析（FG-07 其余接口）**不在 AC-19 / AC-34 判据路径上**，按白名单硬门禁
  不登记、不实现，留给各自归属任务。
- **文档与测试同步情况**：10 份 `docs/api/routes/` 条目按 18 项模板登记并补 `docs/api/index.md`
  索引；AC-19 / AC-34 断言见 `server/jvm` 的 `AgentSelfRegistrationE2ETest` 与 `P6SocialMatrixTest`。
- **提交标识**：见 feature/T-P6-11-p6-test-suite 提交记录。

## [0.1.0] - 2026-11-14（T-P0-03 初始契约基线）

- **变更 ID**：CHG-001
- **日期**：2026-11-14
- **关联任务 ID**：T-P0-03
- **影响 FG / CT**：为 FG-01—FG-21 / CT-01—CT-21 建立共享契约基线；本条变更不实现任何业务接口
- **变更内容**：建立契约源框架——
  - `contracts/version.yaml`：契约版本与事件契约版本唯一来源；
  - `contracts/schemas/common.schema.json`：UUID v7、时间戳、服务端序号、游标、来源标注、幂等键等共享标量与枚举；
  - `contracts/schemas/error.schema.json`：统一错误体（OCH- 错误码、retryable、建议退避、doc_url）；
  - `contracts/schemas/envelope.schema.json`：统一三段响应封装 data / meta / error 与分页字段；
  - `contracts/schemas/event-envelope.schema.json`：附录 D 统一事件信封（13 必填字段 + 开式可选载荷）；
  - `contracts/errors.yaml`：七类 OCH- 错误码字典（OCH-1001—OCH-7004，31 个码）；
  - `contracts/events.yaml`：附录 D 全部事件类型字典（10 组 53 个事件类型，v1）；
  - `contracts/openapi/openchat.{app,agent,admin,server,relay}.v1.yaml`：五份 OpenAPI 3.1 契约（统一封装、安全方案、公共请求头与错误响应；业务路径由后续任务契约先行登记）;
  - `contracts/asyncapi/openchat.events.v1.yaml`：AsyncAPI 3.0 事件契约（Webhook 与 WebSocket 共用信封）；
  - `contracts/routes.allowlist.yaml`：路由白名单（前缀 7 类 + 空路由清单，路由随实现逐条登记）。
- **是否破坏性**：否（初始基线，无既有消费者）
- **版本处理**：契约版本 0.1.0；生成 `contracts/compat.baseline.json` 初始快照
- **用户裁决结论**：无新增裁决；全部内容来自冻结基线（规格附录 C / D、手册第 2、3、9 节）
- **文档与测试同步情况**：`contracts/generated/` 由自研生成器一次性产出并登记 manifest；守卫与复现测试见 `tests/contract/`
- **提交标识**：见本仓库 develop 分支合并记录（T-P0-03）
