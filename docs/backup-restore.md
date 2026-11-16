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

## 7. 与恢复流程的关系（规格 796 / 799 / 807 / 808，T-P7-07 落地）

本文档只覆盖**备份侧**。恢复侧（T-P7-07）按以下已冻结口径执行，本模块已把所需判据
全部写进清单，不依赖现场推断：

- **恢复前自动创建当前实例的新备份**，并校验空间 / 版本 / 清单 / 校验值；
  失败**不得覆盖现有数据**。保护副本最少份数由 CFG-55 约束（缺失、非正整数或 < 1 启动失败，
  **禁止设成 0**，副本不足时恢复必须被拒绝）。
- **保留服务器身份的迁移要求原实例停止或下线**（避免同一 `server_id` 双实例对外服务）；
  恢复完成后做同一服务器 ID 双实例冲突检查。
- **恢复后默认撤销活跃设备会话**；Agent 凭证保留 / 轮换 / 全部冻结由恢复向导明确选择。
- 首版只支持**保留原服务器身份的跨平台搬迁**，不支持生成新身份克隆；无跨服联邦，
  因此不存在远端联系人改指向或跨服通知需求（不得伪装为已完成）。

## 8. 失败排查

| 现象 | 原因 | 处置 |
|---|---|---|
| `OCH-7001` 备份输出目录必须位于数据根目录之外 | CFG-10 指向了 `OCH_DATA_DIR` 内部 | 改为数据根之外的目录（报错信息里给出实际 `OCH_DATA_DIR`） |
| `OCH-7001` 数据库内没有稳定服务器身份 | `server_identity` 为空（未完成首次启动引导） | 先正常启动服务完成身份引导 |
| 备份加密已开启但未提供口令 | CFG-58 所指变量未设 / 为空 | 设置该变量的值；**不要**为了跑通而关闭 CFG-54 |
| `OCH-7001` 断点续传目标包不存在 | `resumePackage` 指向不存在的目录 | 新建备份而不是续传 |
| 验证器 `encryption.key` 失败 | 未提供口令，或口令与清单盐不匹配 | 提供创建该包时使用的口令 |
| 验证器 `database` / `media` 失败 | 包被篡改或写盘中断 | 重新备份；续传可修复个别媒体块 |
| 续传时已写块未复用 | 包清单丢失（无法取回原盐） | 属预期：全新派生密钥，块按新包重写 |

## 9. 判据对照（T-P7-06 DoD）

| 规格条文 | 落点 |
|---|---|
| 790 一致性快照，不得简单复制 SQLite 文件 | `createConsistentSnapshot`（`VACUUM INTO`）+ 测试「不跟随后续写」 |
| 801 清单七项 | `BackupManifest` + 测试「清单字段齐全」 |
| 803 分块 / 断点续传 / 完整性 / 不阻塞消息服务 | 逐块流式 + 续传跳过与修复 + 测试两项 + 不持全局写锁 |
| 804 加密可配 + 未加密显著风险警告 | `BackupOptions` 校验 + 三处风险信号 + 测试 |
| 805 验证空间、版本、清单和校验值 | `BackupVerifier` 八类检查 + 测试 |
| 806 三端导出路径 | 第 5 节（Android 列维持 B-002 缺席） |
| 796 排除项 | `excluded[]` + `privacy.no_secrets` 检查 |
