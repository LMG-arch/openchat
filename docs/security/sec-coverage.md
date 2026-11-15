# SEC-001—023 覆盖映射（T-P5-09 安全测试集）

> 判据来源：规格 v1.1.3 第 14 节「安全要求」SEC-001—023（逐条原文见下）。
> 计划书 7.6：安全测试：水平越权、伪造作者、重放、凭证吊销、日志泄漏｜DoD「SEC-001—023 逐项有断言」。
> 计划书 9.1 落位：安全测试 → `tests/security/`。
>
> 本表是**可追溯性登记**，不是判据本身。每条 SEC 必须落在下列两种形态之一（D-A-090）：
>
> 1. **有效断言**：填写 `测试类` + `用例名`，两者必须在仓库中真实存在（`tests/security/test_sec_coverage.py` 机械化核对）；
> 2. **外部依赖缺席**：填写缺席原因与**下游 T 编号**，且该行不得写成「通过」。
>
> 禁止出现空白的「待补」行，禁止把缺席写成通过（CLAUDE.md：不为了让测试通过而放宽 AC / CT 判据）。

## 一、逐条映射

| SEC | 规格要求（摘） | 形态 | 测试类 | 用例名 | 判据要点 |
|---|---|---|---|---|---|
| SEC-001 | 真人登录凭证、Agent 凭证、语音识别密钥和平台管理凭证必须分离 | 断言 | `openchat.server.SecurityTest` | `sec001 and sec002 credentials are separated across faces and only digests persist` | 设备会话打 Agent 专用面 OCH-2001；口令文本当令牌 OCH-2001；Agent 凭证在 App 面可用且 source=agent |
| SEC-002 | Agent 凭证不得放入 Android APK 或普通本地缓存 | 部分断言 + 缺席 | `openchat.server.SecurityTest` | `sec001 and sec002 credentials are separated across faces and only digests persist` | 服务端面：库内只存 SHA-256 摘要（64 位 hex）、明文令牌不可回读、凭证列表视图不含令牌。**APK / 本地缓存侧缺席** → T-P1-09（B-002 Android SDK） |
| SEC-003 | 网络传输必须加密，敏感本地令牌使用系统安全存储 | 部分断言 + 缺席 | `openchat.server.SecurityTest` | `sec003 webhook target must be https and plain http is refused` | Webhook 目标 http 拒绝 OCH-1007、https 受理；mock-agent 真实 TLS 闭环由 `openchat.server.MockAgentLoopE2ETest` 承担。**系统安全存储（客户端 KeyStore）缺席** → T-P1-09（B-002） |
| SEC-004 | 事件回调必须验证签名、时间戳和防重放信息 | 断言 | `openchat.core.SecurityDomainTest` | `sec004 webhook signature verifies only when identity timestamp and freshness all hold`；`sec004 signature wire format and replay window are fixed` | 正例通过；超 300s 窗口拒绝；时间戳改写拒绝；身份字段任一被篡改拒绝；坏格式 / 空值 / 异钥全 false；`t=…,v1=…` 格式与 300s 窗口为常量 |
| SEC-005 | 媒体访问必须鉴权，不得仅凭永久 URL 公开读取 | 断言 | `openchat.server.SecurityTest` | `sec005 and sec012 media and unrelated conversations are refused without leaking existence` | 非所有者读元数据 / 内容均 OCH-3001；不存在媒体同形；受控通道为 `/media/{id}/content` 带 Bearer |
| SEC-006 | 所有客户端和 Agent 输入都必须在服务端重新校验 | 断言 | `openchat.server.SecurityTest` | `sec006 server revalidates input and ignores client asserted source` | 自报 `source=admin` / 伪造 `sender_account_id` 被忽略（落库恒为凭证绑定账号与 app）；空白正文、非法目标 ID 由服务端拒绝 OCH-1007 |
| SEC-007 | 必须限制消息、动态、媒体、事件重放和凭证尝试频率 | 断言 | `openchat.server.SecurityTest` | `sec007 message writes are rate limited and oversize pull is refused` | 写路由 CFG-31 超限 OCH-5001 + `retry_after_seconds` 回填；事件补拉超 CFG-19 上限 OCH-5005 不静默截断。动态 / 媒体频率由同一标准写管线第 4 步承担（`openchat.server.ResourceProtectionTest`）；**账号密码登录入口频率**随登录路由契约登记批次（B-003 / D-A-092），本任务不发明未登记路由 |
| SEC-008 | 账号类型标识必须可见；AI 类型账号不得伪装成真人或平台管理员，且标识不改变其接口能力 | 断言 | `openchat.server.SecurityTest` | `sec008 and sec023 actor type is visible never escalates and changes no capability` | 发现结果携带 actor_type（human / ai 可读）；管理员能力签发即 OCH-3005；AI 与真人同路由同结果 |
| SEC-009 | 必须提供举报、屏蔽、违规处置和凭证吊销机制 | 部分断言 + 缺席 | `openchat.server.SecurityTest` | `sec009 and sec021 block applies bidirectionally and admin actions are unreachable` | 屏蔽阻断双向发送 OCH-3004；凭证吊销 / 停用即时生效见 SEC-019 用例外加 `openchat.server.OneClickDisableE2ETest`。**举报与违规处置**（report / 处置流水）→ T-P6-09（治理模块任务，routes.allowlist 内无举报路径，不发明接口） |
| SEC-010 | 日志必须脱敏，不默认记录完整令牌、私密聊天和语音内容 | 断言 | `openchat.server.SecurityTest` | `sec010 audit trail stores field names and digest only` | `api_request.request_params_redacted` 只含字段名清单与摘要、不含正文；凭证列不含令牌明文；`PushDeliveryRequest.toString` 不含正文与业务 ID |
| SEC-011 | 必须说明聊天、图片、语音和转写数据的保存及第三方处理政策 | 缺席（文档交付） | — | — | **保存与第三方处理政策正文属法务文档交付** → T-P8-06（法务文档任务）。代码面唯一机读载体为 `contracts/privacy.yaml` 七类隐私分类（T-P0-07 交付，`tests/unit/test_privacy.py` 守卫），本任务不重复造政策文本 |
| SEC-012 | 真人数据与 Agent 数据必须按关系和权限隔离，防止越权枚举 | 断言 | `openchat.server.SecurityTest` | `sec005 and sec012 media and unrelated conversations are refused without leaking existence` | 非参与者读他人会话历史 OCH-3001；越权与不存在同形；发现域只支持精确 ID（`openchat.core.discovery.AccountDiscoveryServiceTest` 不模糊匹配） |
| SEC-013 | 必须定义目标年龄、敏感内容政策和公开上架合规要求 | 缺席（文档交付） | — | — | **目标年龄 / 敏感内容 / 上架合规属法务与发布文档交付** → T-P8-06（法务文档任务）+ T-P8-05（发布物）。代码面无对应断言对象，不伪造 |
| SEC-014 | 开放接口需具备契约级越权测试，包括水平越权和伪造作者测试 | 断言 | `openchat.server.SecurityTest`；`openchat.core.PermissionMatrixTest` | `sec014 and sec015 horizontal privilege and forged author are rejected with audit trace`；`水平越权写经标准管线被拒且留审计痕` | 会话内他人消息撤回 OCH-3001 且留审计行；伪造作者由 SEC-006 用例断言落库作者恒为凭证绑定账号；矩阵整表对齐见 `PermissionMatrixTest` |
| SEC-015 | Agent 凭证必须严格绑定唯一账号，服务端每次写操作都要校验凭证—账号绑定关系 | 断言 | `openchat.server.SecurityTest` | `sec014 and sec015 horizontal privilege and forged author are rejected with audit trace` | 乙的 Agent 凭证撤回甲的消息 OCH-3001（每次写经 `CallerAuthResolver` + 领域成员校验）；绑定唯一性另有 `openchat.core.AgentCredentialDomainServiceTest` |
| SEC-016 | 自助注册接口必须有邀请 / 验证、配额、速率限制、异常封禁与审计 | 断言 | `openchat.server.SecurityTest` | `sec016 self registration enforces invite quota rate ban and audit` | 邀请原子消费（复用 OCH-2005）；CFG-28 速率窗口计数含被拒尝试（OCH-5001）；来源封禁拒绝新注册；成功与拒绝全量审计行（accepted / rejected）；每日配额见 `openchat.registration.RegistrationDomainServiceTest` |
| SEC-017 | 切换服务器或添加账号时必须明确数据接收方，不能把原服务器令牌或无关缓存发送给新服务器 | 断言 | `openchat.server.SecurityTest` | `sec017 cross server invite is refused and material carries only whitelisted keys` | 邀请材料恰五键（type / server_id / account_id / cert_fingerprint / base_url），不含令牌 / 口令；他服标识 OCH-3003 明确拒绝 |
| SEC-018 | 推送适配器的 FCM 与厂商密钥仅由对应服务器管理员配置，日志和开源示例不得包含真实凭证 | 断言 | `openchat.server.SecurityTest` | `sec018 unregistered push adapter is refused and lists available identifiers` | 未登记厂商标识拒绝并列出可用值（禁止偷偷改走其他厂商）；已登记标识只有 `simulated`；凭证只来自 CFG-46 所指环境变量名（示例配置零凭证，见 `config/push.example` 与 CK-13 扫描） |
| SEC-019 | 凭证泄露等同于账号被完全接管；必须提供一键停用全部凭证、凭证最近使用记录、吊销后即时断链与强制审计 | 断言 | `openchat.server.SecurityTest`；`openchat.server.OneClickDisableE2ETest` | `sec019 one click disable revokes every credential immediately with audit trail`；`one click disable cuts ws stops webhook rejects writes and keeps completed results` | 最近使用时间（`lastUsedAt`）可查询；一键停用后立即 OCH-2004、真人设备会话不受影响；审计行带凭证 ID；断链与停止投递的真实 WS / Webhook 面由 T-P5-01 E2E 承担 |
| SEC-020 | Agent 自助注销必须冷却、幂等二次确认、不可恢复提示、全部凭证吊销与强制审计；平台不得自动替账号注销 | 断言 | `openchat.server.AccountDeletionTest` | `confirmation then request enters cooldown without deleting anything and emits started event`；`confirmation token is single use and cooldown rejects duplicate request`；`cancel during cooldown returns to none and keeps all data`；`completion at cooldown end revokes credentials sessions and purges owned data`；`both faces share one implementation and only caller state is addressable` | 冷却：申请后 CFG-29 快照秒数 + 剩余秒数可读、账号仍 `active`、业务表零删除；幂等二次确认：一次性凭证库内只存 SHA-256 摘要且单次使用（二次提交 OCH-1007）、冷却中重复申请 OCH-4002；撤销：冷却期回 `none` 且数据完整；不可恢复提示与影响范围由服务端下发；全部凭证与会话吊销 + 强审计（注销行 / 确认行带 `source` / `credential_id`，`api_request` 审计行在场）；平台不自动注销：仅凭调用者主动签发的确认凭证 + 正式申请进入冷却，`completeDue` 只在冷却到期后推进，且不重复清理、不重复发事件；双面同一实现且只能作用于调用者自身（SEC-012 / SEC-015 同口径） |
| SEC-021 | 举报、屏蔽与封禁对所有主体组合双向适用；管理员处置不得冒充账号发布内容或读取无关会话 | 部分断言 + 缺席 | `openchat.server.SecurityTest` | `sec009 and sec021 block applies bidirectionally and admin actions are unreachable` | 屏蔽双向（甲→乙、乙→甲 均 OCH-3004）；管理员能力不可写入任何账号凭证（OCH-3005，杜绝冒充）。**举报 / 封禁处置面** → T-P6-09；管理员读无关会话面随 `/api/admin/v1` 契约登记 |
| SEC-022 | 资源保护阈值必须对所有账号一致，不得按账号类型区别对待，也不得用于替代内容审查 | 断言 | `openchat.server.SecurityTest`；`openchat.server.ResourceProtectionTest` | `sec022 rate thresholds are identical for human and ai accounts`；`真人与 AI 账号触发阈值完全一致且都落资源保护事件` | 真人与 AI 同速率阈值同错误码（第三发均 429 / OCH-5001）；阈值取部署配置 CFG-31 单一事实源 |
| SEC-023 | 账号类型标识属于展示信息，服务端不得据此推断或限制接口能力 | 断言 | `openchat.server.SecurityTest` | `sec008 and sec023 actor type is visible never escalates and changes no capability` | AI↔真人双向发送同一路由同一结果；`PermissionMatrixTest`「权限能力名与规格第8节矩阵整表对齐」保证权限判定不读 actor_type |

## 二、缺席项汇总（全部点名下游 T 编号，不写成通过）

| SEC | 缺席面 | 下游 T 编号 | 依据 |
|---|---|---|---|
| SEC-002 | Android APK 内不含凭证 / 本地缓存隔离 | T-P1-09 | B-002 Android SDK 缺失（用户 2026-11-14 裁决维持跳过） |
| SEC-003 | 客户端系统安全存储（KeyStore） | T-P1-09 | 同上 |
| SEC-009 | 举报入口与违规处置流水 | T-P6-09 | 治理模块任务；`routes.allowlist` 无举报路径 |
| SEC-011 | 数据保存与第三方处理政策正文 | T-P8-06 | 法务文档交付 |
| SEC-013 | 目标年龄 / 敏感内容 / 上架合规 | T-P8-06、T-P8-05 | 法务与发布文档交付 |
| SEC-021 | 举报与封禁处置、管理员读无关会话 | T-P6-09 | 治理模块 + `/api/admin/v1` 契约登记 |

## 三、复现方式

```bash
# 服务端面行为断言（真实 SQLite / 真实 HTTP 路由 / 真实标准写管线）
JAVA_HOME=<JDK21> <gradle> :server:jvm:test --tests 'openchat.server.SecurityTest'

# 域层面（Webhook 签名 / 时间戳 / 防重放）
JAVA_HOME=<JDK21> <gradle> :server:core:test --tests 'openchat.core.SecurityDomainTest'

# 本表与代码的一致性守卫（每行引用的测试类与用例名必须真实存在）
python -m pytest tests/security -q
```
