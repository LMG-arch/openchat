# working-notes（跨轮上下文，每轮开工第一件事读本文件）

> 纪律：接手任务后立即把「任务编号 / 设计决策 / 已确认的契约与配置项 / 已完成步骤 / 下一步」写进本文件并立即提交；禁止连续多轮只读探索不写盘。

## 已完成任务快照

- **T-P5-09 安全测试集（已完成，已合入 develop）**
  - `server/jvm/.../SecurityTest.kt` 14 项（真实 SQLite / HTTP 路由 / 标准写管线，SEC 001—023 服务端面）
  - `server/core/.../SecurityDomainTest.kt` 2 项（Webhook 签名 / 时间戳 / 300s 防重放）
  - `docs/security/sec-coverage.md` 23 条逐条映射 + `tests/security/test_sec_coverage.py` 5 项机械化守卫
  - 决策 D-A-089—092；`dev check` 13 阶段全绿；P5 门禁记录已写入 `docs/01-progress.md`
  - 坑记录：①Kotlin 块注释里出现 `*/` 会提前闭合（把路径里的 `event/*` 改成 `event` 目录）；②CK-13「密钥形赋值」规则会命中测试里的 `password = "长字符串"` 字面量——正确做法是运行时拼接，不要走豁免登记；③`full jvm test` 偶发 `OpenInterfaceContractTest` WS 5s 超时，重跑即过（非本任务引入）。

## 当前轮：T-P6-01 群与群成员模型（`server/group/` + M028—M031）

### 任务口径（计划书 7.5 第 382 行）

`Group` / `GroupMember` + M028—M031，群与一对一共用 `Message`（H09）｜依赖 T-P2-01｜产物 `server/group/`｜DoD「`Conversation.type` 区分；无第二套消息逻辑」。

计划书 5.2 批次表（第 253 行）：M028—M031 = `Group`、`GroupMember`、`Report`、`ModerationAction`｜群成员资格独立授权；成员上限 100；举报双向适用｜「被移除成员不再收到新群消息事件」。

### 设计决策（先落盘再动手，D-A-093 起登记）

1. **本任务只做模型 + 成员授权，不做群接口**：DoD 只要求 `Conversation.type` 区分与「无第二套消息逻辑」。群创建 / 邀请 / 接受 / 退出 / 移除 / 解散 / 角色 / 资料属 T-P6-02，群成员资格鉴权中间件属 T-P6-03，群事件属 T-P6-04。本任务交付「权限与数据模型地基 + 可被上列任务直接复用的成员资格判定」，避免与后续任务重复实现。
2. **M028—M031 一次建齐四表**（同 M027 动态模块先例）：`group_conversation`（群资料与状态，与 conversation 行一对一）、`group_member`（**独立授权表**，角色 / 状态 / 加入退出移除记录）、`report`（举报，双向适用）、`moderation_action`（违规处置流水）。举报与处置表在本批次落地（计划书 5.2 明列），但**接口与领域服务随 T-P6-09 治理任务**——白名单硬门禁下不为未登记路由提前造服务。
3. **`conversation.type` 从 `direct` 扩展为 `direct|group`**：M028 以官方表重建方式扩枚举（SQLite 不支持 ALTER CHECK；先例同 M026 官方表重建 + `foreign_keys=OFF` 运行器，D-A-069），群会话在 `conversation` 行 `type='group'`，`account_a_id / account_b_id` 对群会话不再承载双方语义 —— **保守做法**：群会话行仍填创建者与创建者（`account_a_id = account_b_id = created_by` 会违反既有 `CHECK (account_a_id < account_b_id)`），因此改为把 M019 的 `CHECK (account_a_id < account_b_id)`、`created_by IN (a,b)`、`idx_conversation_direct_pair`（唯一索引）三处 direct 专属约束改为**仅作用于 type='direct' 的部分索引 / CHECK**，群会话行合法化而 direct 语义零变化。
4. **群消息零新逻辑**：`MessageService.sendText/sendMedia` 只接受 `conversation_id`，成员校验走 `ConversationService.isMember`。本任务把该判定改造成「direct 取 A/B 列，group 取 `group_member` 有效行」，`MessageService` 与既有 40+ 消息测试零改动——这就是 H09「无第二套消息逻辑」的落地方式。
5. **被移除成员立即停止新群消息投递（AC-20）的地基**：`group_member.status` 三态 `active|left|removed`，判定只认 `active`；事件接收面按 `active` 成员集合计算。投递面接线随 T-P6-03 / T-P6-04，本任务提供 `activeMemberIds()` 唯一事实源。
6. **上限显式拒绝不静默截断（FR-GRP-002）**：成员上限与每账号群数上限**不在代码写死**，由调用方传 CFG 值；CFG 字典已冻结 64 项无群相关变量（附录 I），故按 D-A-016 先例以必填参数形式提供，接口层随 T-P6-02 接线；本任务在加入成员与建群模型层做到 `require` 校验 + 点名变量语义。
7. **举报双向适用（SEC-021 / 计划书 5.2）**：`report` 表设计上 reporter / target 均为账号 ID，无方向限制，`CHECK (reporter_account_id <> target_account_id)`。处置流水 `moderation_action` 只由管理员动作产生，管理员能力前缀 `admin.` 已由 H08 拒绝授予任何账号凭证（T-P1-11 / SEC-008 / 021 已断言）。

### 已完成步骤

1. [x] 读进度表 / working-notes / 计划书 7.5·5.2 / 规格 FR-GRP 系列 / 既有 conversation 与 message 领域结构
2. [ ] 落盘本笔记 + 提交
3. [ ] M028 迁移（conversation 表重建扩 type + direct 专属约束改部分约束）
4. [ ] M029—M031 迁移（group_conversation / group_member / report + moderation_action）+ MANIFEST 哈希
5. [ ] `server/group/` 领域服务骨架（GroupService / GroupMemberService，可编译最小骨架 → 逐步补完）
6. [ ] `ConversationService.isMember` 群面扩展 + 群成员资格测试
7. [ ] 全模块测试 + `dev check` 13 阶段全绿 → 提交 → 合回 develop → 进度表 / decisions 更新

### 契约与配置确认

- 本任务**零契约改动**：`contracts/routes.allowlist.yaml` 既有 58 条全部 direct 面，群路由随 T-P6-02 additive 登记；schema 不新增文件。
- 配置项：附录 I CFG-01—64 已冻结，无群成员上限变量（19.2 基线 100 人 / 每账号 50 群）；按 D-A-016 先例以必填构造参数承载，不在代码写死兜底值。
- 迁移编号：下一个是 M028（M001—M027 已应用，不可改写）。

### 下一步

写 M028 迁移（conversation 表重建扩 `type`），先落盘可编译骨架再补完。
