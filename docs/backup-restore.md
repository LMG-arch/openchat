# 备份与恢复（规格 10.11 / T-P7-06）

> 备份是**运维面能力**：`server/backup` 模块 + 本文档，**零新增 HTTP 路由**。
> 白名单硬门禁下，规格 10.11 只要求「导出到明确目录」，没有任何机读接口条文，
> 因此备份不登记任何契约路由（D-A-140）。

## 1. 备份范围（规格 10.11「备份范围」六条）

清单里的 `scope[]` 把每条规格条款映射到**承载它的表 + 实际行数**，空表也如实登记
（不虚报、不隐藏），恢复侧与运维据此逐条核对。表与条款的对应关系见
`BackupService.scopeClauses`，与下表同源：

| 条款 | 规格要求包含 | 承载表 |
|---|---|---|
| 10.11-范围-1 | 服务器身份、全部账号与资料、账号类型标识、Agent 凭证绑定关系与账号状态 | `server_identity` `account` `account_profile` `password_credential` `agent_credential` `account_presence` `account_remark` |
| 10.11-范围-2 | 好友申请、任意主体关系、一对一会话、群会话与群成员角色 | `relation` `relation_request` `relation_block` `conversation` `group_conversation` `group_member` |
| 10.11-范围-3 | 消息、引用与撤回状态、删除标记、已读位置、媒体、语音转写、来源 `source` 标注 | `message` `message_recall` `message_tombstone` `message_read_position` `message_media_ref` `media_asset` `media_transcription` |
| 10.11-范围-4 | 动态、受众快照、评论、点赞、举报、必要内容处置记录 | `moment` `moment_audience` `moment_comment` `moment_like` `moment_media` `moment_draft` `report` `moderation_action` `governance_account_ban` |
| 10.11-范围-5 | 开放接口配置、Webhook 订阅、WS 配置、自助注册配置、未投递事件与待投递队列 | `agent_subscription` `event` `event_delivery` `self_registration` `registration_invite` `registration_source_ban` `write_idempotency` `api_request` `server_sequence` |
| 10.11-范围-6 | 用户设置、主题、服务器配置、审计与用量数据 | `theme_definition` `backup_manifest` `account_deletion` `account_deletion_confirmation` |

**不随包备份 / 随包但恢复时撤销**（规格 796，清单 `excluded[]` 逐条给出理由）：

- `media/thumbs/`：可重建缩略图，恢复后按需重建；
- `tmp/` `cache/` `logs/`：临时缓存与运行日志，不属于必须恢复的数据；
- `secrets/` 与身份私钥、第三方凭证值：数据根内本来就不允许有 `secrets/`（规格 10.16.1），
  备份包不含任何私钥或凭证值；
- 活跃设备会话（`device_session`）：随快照保存以保持库完整，但恢复流程默认**全部撤销**
  并要求重新登录（规格 796 / 799）。

## 2. 包结构（版本化清单 + 分块媒体 + 校验值）

```
<OCH_BACKUP_DIR>/openchat-backup-<UTC 文件戳>/
  manifest.json                     版本化清单（唯一入口；恢复侧只读它，不猜包内结构）
  data/openchat-snapshot-<戳>.sqlite3   一致性快照（或加密体 IV||ciphertext）
  media/originals/<media_id>.chunkNNNN  媒体分块（默认 4 MiB/块；逐块 sha256）
  config/settings.json              配置快照（只含 OCH_* 变量名与非敏感值）
  audit/backup-audit.jsonl          未加密备份的强审计流水（见第 4 节）
```

清单字段与规格 801 逐项对应：

| 规格 801 要求 | 清单字段 |
|---|---|
| 版本化清单 | `format_version`（清单结构版本，当前 1） |
| 应用版本 | `app_version` |
| 数据库迁移版本 | `schema_version` |
| 服务器 ID | `server_id`（UUID v7，来自 `server_identity`） |
| 时间 | `created_at`（RFC 3339 UTC 毫秒） |
| 数据校验值 | `database{path, bytes, sha256, plain_bytes, encrypted}` |
| 媒体校验值 | `media[]{path, bytes, sha256, content_type, chunks[]{path, bytes, sha256, plain_bytes}}` |

补充字段：`backup_id`（UUID v7，与 `backup_manifest.backup_id` 同源）、`scope[]`、
`excluded[]`、`tables[]{name, rows}`、`config[]`、`warnings[]`。

**`sha256` 一律是明文摘要**，与是否加密无关——恢复后逐字节复核用它；密文完整性由
AES-GCM 认证标签保证，不另建密文摘要。

## 3. 一致性与分块（规格 790 / 803）

- **数据库**：`SqliteDatabase.createConsistentSnapshot` 的 `VACUUM INTO`，SQLite 内部一致性读，
  **不是复制 `.sqlite3` 文件**（复制会拿到撕裂的页，规格明确禁止）。快照生成后立即做
  `integrity_check` + 迁移版本核对 + sha256 复算。
- **媒体分块**：逐块流式读（默认 4 MiB），单块常驻内存，**不整体读入内存**，
  也不持有全局写锁——备份过程不阻塞消息服务（规格 803）。
- **断点续传**：每块独立文件 + 独立明文 sha256。`createBackup` 遇到已存在且解开后与本次
  明文块逐字节一致的块**直接跳过**；不一致（被篡改 / 上次写坏）则重写该块。
  续传判据是**内容**，不看文件时间戳、顺序或包内位置。
- **续传沿用原盐**：续传会读回中断包的清单，沿用其 `salt_base64` 与 `backup_id`——
  否则新旧块用不同派生密钥，已写块全部解不开，断点续传会退化成整包重写。
  清单缺失（真正「写到一半」）时按新包处理。

## 4. 加密与未加密风险（CFG-54 / CFG-58 / 规格 804）

| 项 | 形态 |
|---|---|
| 算法 | AES-256-GCM（AEAD，篡改一个字节即解密失败） |
| 密钥派生 | PBKDF2（JDK 自带），迭代 210000，盐 16 B 随机 |
| 密钥来源 | CFG-58 `OCH_BACKUP_KEY_ENV` **所指环境变量的值**；模块只接收口令值，不读环境 |
| 盐 / 迭代次数 | 存清单（公开参数） |
| 每文件 IV | 96-bit 随机，**内嵌文件头**（`IV || ciphertext+tag`），单文件即可解密 |
| 密钥值 | **不进清单、不进日志、不进备份**（CFG-58「变量名进备份、密钥值不进」） |
| 清单记录的变量名 | 就是 CFG-58 的**值**（操作者实际配置的那个名字），恢复前保护备份与正式备份同一口径；恢复流程缺这个名字时点名 CFG-58 并拒绝落盘，不会填一个字典里没有的默认名（D-A-234） |

- **默认开启**（CFG-54 默认 true）。开启而缺口令 → 备份命令**失败并点名变量名**，
  **禁止静默降级为不加密**（`BackupOptions` 构造即校验）。
- **显式关闭时**三处风险信号必须同时成立（规格 804 / CFG-54「关闭时必须记录一次强审计
  事件，并在备份清单里明确标注未加密」）：
  1. 返回值 `BackupResult.warnings` 与清单 `warnings[]` 含显著风险警告；
  2. 清单 `encryption{enabled:false, risk_warning:"…"}` 明确标注；
  3. 强审计事件 `backup.unencrypted`（`severity: high`）写入**包内** `audit/backup-audit.jsonl`
     与**数据根** `audit/backup-audit.jsonl` 各一份。
- 未加密包**仍不得含隐私文件**：验证器的 `privacy.no_secrets` 检查遍历整包，
  出现 `secrets/` 或 `.pem` / `.p12` / `.pfx` / `.jks` / `.keystore` / `id_rsa` / `id_ed25519`
  即判失败（规格 804 / 10.16.5 / AC-28）。

## 5. 导出路径（三端，规格 806）

| 平台 | 形态 | 说明 |
|---|---|---|
| Windows / Linux（JVM 服务端） | **明确目录**，由 CFG-10 `OCH_BACKUP_DIR` 指定 | 目录必须在 `OCH_DATA_DIR` **之外**；落在数据根内直接失败（`OCH-7001`）并给出 `OCH_DATA_DIR` 实际路径 |
| 容器 | 与 Linux 同：`OCH_BACKUP_DIR` 指向挂载卷 | `docker-compose.yml` 已把 `/var/lib/openchat-backups` 与数据卷分开挂载 |
| Android | 系统文件选择器导出（T-P7-02，受 B-002 缺席） | 不依赖应用私有路径才能读取；客户端侧解除阻塞后补做 |

**目录写满时备份必须失败并告警，不得删旧备份腾空间**（CFG-10 条文）。`createBackup`
遇到任何写盘异常直接抛出 `BackupException`，不做自动清理。

## 6. 验证（规格 805）

`BackupVerifier.verify(packageDir, passphrase)` 一次列全所有失败项，不遇错即停：

| 检查项 | 判据 |
|---|---|
| `manifest.format_version` / `server_id` / `created_at` | 版本匹配、服务器 ID 非空、RFC 3339 UTC 毫秒 |
| `encryption.declared` | 加密包三项参数齐备；未加密包有风险声明且 `warnings` 非空 |
| `encryption.key` | 加密包未提供口令 → 显式失败（**不把「解不开」当「没损坏」**） |
| `database` | 落盘字节数 = 清单、解密后明文 sha256 与长度 = 清单 |
| `database.integrity` / `database.schema_version` / `database.tables` | `integrity_check` ok、迁移版本一致、逐表行数与清单一致 |
| `media <path>` | 逐块校验 + 拼接后明文整文件 sha256 与总字节 = 清单 |
| `privacy.no_secrets` | 包内无 `secrets/` 与私钥文件 |

口令错误、缺口令、篡改任意字节都会让 `passed=false`——三种情形都有测试用例覆盖。

## 7. 恢复（规格 796 / 799 / 807 / 808，`RestoreService`，T-P7-07）

恢复侧由 `RestoreService.restore(options, current)` 承担，**七步，任一步失败都不进入下一个
破坏性阶段**；切换之后失败必定回滚（规格 807「失败不得覆盖现有数据」/ 10.16.4「不得产生
一半旧一半新」）。

| 步骤 | 做什么 | 失败时的后果 |
|---|---|---|
| 1 预检（只读） | 清单可解析 → 整包校验通过（`BackupVerifier` 八类）→ 版本双向判定 → 空间足够 → 包不在数据根内 → CFG-55 副本够 | 现有数据**零改动** |
| 2 恢复前保护备份 | 对**当前实例**先做一份加密一致性备份，写入 CFG-10 目录 | 未提供口令 → 拒绝（**不得产出弱副本**）；现有数据零改动 |
| 3 暂存解包 | 解到**数据根之外**的临时目录，逐块复核 sha256 | 解到一半失败 → 丢弃暂存，现有数据零改动 |
| 4 切换 | 旧库（含 `-wal` / `-shm`）与旧媒体原文件先**改名**到 `<数据根>/tmp/restore-rollback-*`（不删除），再移入暂存内容 | 失败 → 立即从回滚目录移回 |
| 5 撤销活跃设备会话 | `device_session.revoked_at` 全量置为恢复时刻（规格 799；AC-28 明列） | — |
| 6 完整性核对 | `PRAGMA integrity_check` + 迁移版本 + 逐表行数与清单 `tables[]` + 媒体逐字节抽查 | 任一项不过 → 回滚 |
| 7 提交或回滚 | 核对全过才清掉回滚目录；否则原样移回 | — |

### 版本判定（双向）

- 包 `schema_version` **低于**当前程序支持版本 → **允许**（打开时由 `SqliteDatabase.open` 自动前进迁移）；
- 包 `schema_version` **高于**当前程序 → **拒绝**，报「请先升级程序」（旧程序写新库会破坏数据）；
- 清单 `format_version` 不等于当前格式版本 → 拒绝。

### 空间预检

所需空间 = 包内（数据库 + 全部媒体块）字节数 × 2（解包 + 切换临时副本）+ 当前实例体积估算
（保护副本）。不足时拒绝并给出「需要 X 字节 / 可用 Y 字节」，不尝试部分恢复。

### CFG-55 恢复前保护副本

- `preRestoreCopies` 至少 1，**构造即拒绝 0**（规格 807「禁止设成 0」）；
- **数据根里已有库且调用方未提供可备份实例**（`current = null`）→ 要求备份目录里事先已有
  足够副本，否则拒绝。理由：CFG-55 的目的是「别把原数据一起弄没」，没有备份手段就不能覆盖；
- 数据根是空的（首次安装直接恢复）→ 没有原数据可丢，豁免副本份数要求。

### 跨平台可移植性

清单里所有 `path` 一律是 `/` 分隔的**相对路径**（`media/originals/<id>.chunkNNNN`），
恢复侧只做 `packageDir.resolve(path)` 与 `mediaDir.resolve(relative)`，**不出现任何平台绝对路径**。
因此同一份包在 Windows / Linux / 容器三端还原到同一结构（规格 808「三端之间必须可恢复同一
兼容版本的完整备份」）。测试以「Windows 上写出的包 → 在另一个数据根上逐字节还原」承担；
Linux 侧走完全相同的代码路径，因不含绝对路径而不可能不同。

### 未在本任务范围（属 T-P7-08 迁移向导）

- **保留服务器身份的迁移要求原实例停止或下线**（规格 798）。本模块把「替换库文件前必须先关掉
  连接」落实为流程约束（保护备份完成后关闭 `current`）；「原实例永久停用」与
  **同一 `server_id` 双实例冲突检测**（AC-29）由 T-P7-08 迁移向导承担，见第 8 节；
- Agent 凭证保留 / 轮换 / 全部冻结的选择由迁移向导明确给出（本模块只做设备会话默认撤销，见 8.3）。

## 8. 保留身份迁移与双实例冲突（规格 798 / 807 / 808，`MigrationWizard`，T-P7-08）

口径（规格 808）：首版**只支持保留原服务器身份的跨平台搬迁**，不支持生成新身份克隆、
不支持跨服合并（10.6 单实例边界）。迁移是运维面操作，**零新增 HTTP 路由 / 表 / 事件 / 错误码**；
向导与备份 / 恢复同构，由部署工具在服务停止后调用。

### 8.1 向导三步（`server/backup/MigrationWizard`）

1. **预检**（`plan`，只读、一次列全）：不改动任何数据，返回 `MigrationPlan.checks`；
2. **恢复**（`migrate` 内部复用 `RestoreService` 七步，见第 7 节）：校验 → 暂存 → 切换 → 撤销设备会话 → 核对 → 回滚；
3. **收尾**：按三选处理 Agent 凭证 → 退役原实例（写墓碑）。

预检六项：

| 检查 | 判据 | 不通过时 |
|---|---|---|
| `target_identity` | 目标根无身份，或已有身份与包内 `server_id` **相同** | 拒绝：首版不支持换成新身份克隆 |
| `package_outside_target_root` | 备份包目录在目标数据根之外 | 拒绝：包不得位于将被替换的区域 |
| `source_instance_stopped` | 本机 `server_id` 认领锁空闲（原实例已停） | 拒绝：先停用原实例（规格 807） |
| `schema_version` | 包内迁移版本 ≤ 当前程序支持版本 | 拒绝：先升级程序（旧程序写新库会写坏） |
| `protection_backup_outside_root` | 保护副本目录在目标数据根之外（CFG-10） | 拒绝 |
| `pre_restore_copies` | ≥ 1（CFG-55） | 拒绝；构造参数为 0 时在选项层即失败 |

预检不通过 → `MigrationException`，**目标与原数据零改动**，`rolledBack = false`。

### 8.2 同一 `server_id` 双实例冲突：三层机械判据（AC-29 前半）

进程能机械证明的只有本机范围；跨机器的双实例由规格 798 / 807 的「原实例必须停止或下线」
运维约束与第③层的退役守卫共同承担，**不假装本地能感知跨机进程**。

| 层 | 场景 | 机制 | 拒绝码 |
|---|---|---|---|
| ① | 同一数据根启动第二个实例 | `InstanceLease` 对 `<OCH_DATA_DIR>/openchat.instance.lock` 取独占文件锁 | `OCH-7005`（数据根已被另一个服务器实例占用） |
| ② | 同一机器、不同数据根、同一 `server_id` | `IdentityClaimRegistry` 在共享认领目录（默认系统临时目录 `openchat-identity-claims/`，可由部署方注入）按 `server_id` 取独占锁，内容为 `{pid, data_root, claimed_at}` | `OCH-7005`（服务器 ID 已被本机上另一个实例占用，消息含占用者） |
| ③ | 原实例在迁移后再次启动 | `ServerIdentityBootstrap` 启动守卫读到 `server_identity.status = 'retired'` 即拒绝 | `OCH-7005`（服务器身份已退役） |

认领文件只含进程号与数据根诊断信息，**不含任何机密**；持有进程退出后锁自动释放，
下一次认领读取旧内容作为「陈旧认领」保留取证，不静默覆盖语义。

### 8.3 Agent 凭证三选（规格 799，`AgentCredentialPolicy`）

恢复流程**只撤销设备会话**，Agent 凭证必须由向导显式选择，**没有隐式缺省**：

| 选择 | 行为 | 不可逆性 |
|---|---|---|
| `RETAIN` | 完全不动（`token_hash` / `disabled_at` / `revoked_at` 均不变） | — |
| `ROTATE` | 每条**未吊销且未停用**凭证换新值：`token_hash` 更新、旧值落 `previous_token_hash`，逐条 `row_version + 1`；新明文**只在本次结果返回一次**，不落盘、不写日志 | 旧值立即失效（`OCH-2004`） |
| `FREEZE` | 全部**未吊销**凭证置 `disabled_at = 恢复时刻`；**不写 `revoked_at`** | 可再启用（冻结 ≠ 吊销） |

三者都在单个事务内完成；返回 `rotatedCredentials` / `frozenCredentials` 计数供向导展示。

### 8.4 原实例永久停用（规格 798 / 807 / 1337）

迁移成功后写两条痕迹：

1. 原数据根 `server_identity.status = 'retired'` → 原实例重启被第③层守卫拒绝；
2. `<原数据根>/manifests/identity-retired.json` 墓碑（`server_id` / `retired_at` / 原因），人可读取证。

退役是**不可撤销**动作：如确需复用该身份，只能从备份恢复到新的数据根，旧根不得再服务。

### 8.5 跨服标识解析（AC-29 后半）

首版无联邦：账号表示 `<uuid>@<其他 server_id>` 在发现域与关系域均明确返回
`OCH-3003`（不降级为本地模糊匹配）。该行为在 T-P2 已实现，本任务补回归断言
（`MigrationConflictTest`），不重写、不新增错误码。

### 8.6 运维步骤（停机迁移）

1. 在原实例执行 `backup export`，把包复制到目标机（U 盘 / 内网传输均可）；
2. **停掉原实例**（规格 807；同机迁移时认领锁必须已释放）；
3. 在目标机以新数据根调用向导：`plan` 看全六项 → 选凭证三选 → `migrate`；
4. 启动目标实例（`server_id` 与旧实例相同，客户端无需重新加好友）；
5. 原实例保持停机；如需保留现场，迁移后把原数据根整体归档（墓碑已在其中）。

## 9. 失败排查

| 现象 | 原因 | 处置 |
|---|---|---|
| `OCH-7001` 备份输出目录必须位于数据根目录之外 | CFG-10 指向了 `OCH_DATA_DIR` 内部 | 改为数据根之外的目录（报错信息里给出实际 `OCH_DATA_DIR`） |
| `OCH-7001` 数据库内没有稳定服务器身份 | `server_identity` 为空（未完成首次启动引导） | 先正常启动服务完成身份引导 |
| 备份加密已开启但未提供口令 | CFG-58 所指变量未设 / 为空 | 设置该变量的值；**不要**为了跑通而关闭 CFG-54 |
| `OCH-7001` 断点续传目标包不存在 | `resumePackage` 指向不存在的目录 | 新建备份而不是续传 |
| 验证器 `encryption.key` 失败 | 未提供口令，或口令与清单盐不匹配 | 提供创建该包时使用的口令 |
| 验证器 `database` / `media` 失败 | 包被篡改或写盘中断 | 重新备份；续传可修复个别媒体块 |
| 续传时已写块未复用 | 包清单丢失（无法取回原盐） | 属预期：全新派生密钥，块按新包重写 |
| 恢复：`备份包校验未通过` | 包被篡改 / 口令错 / 包不完整 | 重新导出备份；此时现有数据零改动 |
| 恢复：`备份的数据库迁移版本 X 高于本程序支持的 Y` | 用旧程序恢复新程序的包 | 先升级程序再恢复，**不要**降级程序硬恢复 |
| 恢复：`空间不足` | 数据根所在卷装不了解包 + 保护副本 | 清理空间或换卷；现有数据零改动 |
| 恢复：`保护副本不足` | CFG-55 要求的最小份数未满足，且未提供可备份实例 | 先用当前实例 `backup export` 建一份，再恢复 |
| 恢复：`无法创建恢复前保护备份：未提供备份口令` | CFG-58 所指变量缺失 | 设置口令；**不得**为了跑通而接受缺省口令 |
| 恢复：`切换数据时失败，已回滚到原数据` | 目标卷不可写 / 被占用 / 权限不足 | 修正权限或换卷后重试；`<数据根>/tmp/restore-rollback-*` 会保留现场 |
| 启动：`服务器身份已退役` | 原实例已被迁移向导置 `retired` | 停掉原实例，从备份恢复到新数据根；不得强行改回 `active` |
| 启动：`数据根已被另一个服务器实例占用` | 同一 `OCH_DATA_DIR` 启动了第二个进程 | 停掉其中一个；确认两个实例没有共用数据根 |
| 启动：`服务器 ID 已被本机上另一个实例占用` | 同机另一数据根使用同一 `server_id` | 停掉原实例；按消息中的认领文件路径查看占用者 |

## 10. 判据对照（T-P7-06 DoD）

| 规格条文 | 落点 |
|---|---|
| 790 一致性快照，不得简单复制 SQLite 文件 | `createConsistentSnapshot`（`VACUUM INTO`）+ 测试「不跟随后续写」 |
| 801 清单七项 | `BackupManifest` + 测试「清单字段齐全」 |
| 803 分块 / 断点续传 / 完整性 / 不阻塞消息服务 | 逐块流式 + 续传跳过与修复 + 测试两项 + 不持全局写锁 |
| 804 加密可配 + 未加密显著风险警告 | `BackupOptions` 校验 + 三处风险信号 + 测试 |
| 805 验证空间、版本、清单和校验值 | `BackupVerifier` 八类检查 + 测试 |
| 806 三端导出路径 | 第 5 节（Android 列维持 B-002 缺席） |
| 796 排除项 | `excluded[]` + `privacy.no_secrets` 检查 |
