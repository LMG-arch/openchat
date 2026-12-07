# openchat 数据库列清单（M001—M018 批次）

本文件是 `server/persistence-sqlite` 实际表结构的**登记对照表**：单元测试
`SchemaConstraintsTest` 断言数据库实际列集合与本文件逐项一致。实体字段定义来自
规格 v1.1.3 第 11 节数据模型与附录 F 数据字典补充约束；本任务（T-P0-04）不引入
HTTP 接口，因此不修改 `contracts/`（路由白名单仍为空，元信息接口属 T-P1-07）。

通用约定（全部业务表）：

- 全部主键为不可变随机 ID，统一 UUID v7（手册 2.9），CHECK 约束在库层校验。
- 全部业务表含 `created_at` / `updated_at`（RFC 3339 UTC 毫秒）与 `row_version`
  并发控制字段（附录 F）。
- 写操作表额外含 `source`（app / agent / web / admin，契约登记枚举）与
  `credential_id`（凭证或管理员会话 ID，可空表示匿名 / 本地动作）。
- 时间统一服务端时钟；敏感参数只存脱敏摘要，不存明文（附录 F）。

## schema_migrations（迁移版本表，引导程序创建，基础设施表）

| 列 | 类型 | 约束 |
|---|---|---|
| version | INTEGER | PK，>= 1，单调连续 |
| name | TEXT | NOT NULL，`M0xx_<name>` |
| checksum | TEXT | NOT NULL，sha256 hex，与 `MANIFEST.txt` 登记值比对（R30） |
| applied_at | TEXT | NOT NULL，RFC 3339 UTC 毫秒 |

## M001 · server_identity（规格 11 / CFG-03）

| 列 | 类型 | 说明 |
|---|---|---|
| id | INTEGER | PK，CHECK id=1（单行：一个实例一个稳定身份） |
| server_id | TEXT | UNIQUE，UUID v7；稳定服务器 ID，不随域名 / 中继地址变化（H13） |
| identity_public_key | TEXT | 身份公钥；私钥按 H23 只存路径，不入库 |
| cert_fingerprint | TEXT | 证书指纹 |
| status | TEXT | CHECK ∈ {active, retired} |
| created_at / updated_at / row_version | — | 通用审计列 |

## M002 · backup_manifest（规格 11 / 10.11 / 附录 F）

| 列 | 类型 | 说明 |
|---|---|---|
| backup_id | TEXT | PK，UUID v7 |
| format_version | INTEGER | >= 1 |
| server_id | TEXT | NOT NULL；稳定服务器 ID（恢复关键，双实例冲突检测依据） |
| migration_version | INTEGER | >= 0；备份时刻迁移版本 |
| scope | TEXT | JSON：备份范围（实体 / 目录清单） |
| checksums | TEXT | JSON：各实体计数与校验值（附录 F：恢复后可逐实体核对） |
| encryption_info | TEXT | JSON：是否加密、算法、KDF 引用（CFG-54 两态由 P7 备份模块写入） |
| created_at / updated_at / row_version / source / credential_id | — | 通用审计列；备份是管理动作，source=admin |

## M003 · api_request（规格 11：请求 ID、账号 ID、凭证 ID、source、接口、结果、时间）

| 列 | 类型 | 说明 |
|---|---|---|
| request_id | TEXT | PK，UUID v7 |
| account_id | TEXT | 可空：匿名可读接口（如 /api/server/v1） |
| credential_id | TEXT | 可空 |
| source | TEXT | CHECK ∈ {app, agent, web, admin} |
| endpoint | TEXT | 方法 + 路径模板 |
| result | TEXT | `ok` 或 OCH- 错误码 |
| idempotency_key | TEXT | 可空；幂等冲突判定本体在 M014 批次的幂等记录表 |
| request_params_redacted | TEXT | 脱敏后参数摘要，禁止明文敏感值 |
| occurred_at | TEXT | 服务端时间 |
| created_at / updated_at / row_version | — | 通用审计列 |

索引：`(account_id, occurred_at)`、`(credential_id, idempotency_key)`。

## M004 · theme_definition（规格 11 / AC-25：只影响展示、可回滚、不执行业务脚本）

| 列 | 类型 | 说明 |
|---|---|---|
| theme_id | TEXT | PK，UUID v7 |
| theme_version | INTEGER | >= 1；主题版本 |
| design_tokens | TEXT | JSON：设计令牌 |
| resource_manifest | TEXT | JSON：资源清单 |
| compat_range | TEXT | 兼容范围 |
| status | TEXT | CHECK ∈ {active, deprecated, retired} |
| created_at / updated_at / row_version / source / credential_id | — | 通用审计列 |


## M005 · account（规格 11 / FR-ACC-001：统一账号实体，真人与 Agent 等价）

| 列 | 类型 | 说明 |
|---|---|---|
| account_id | TEXT | PK，UUID v7（GLOB CHECK） |
| actor_type | TEXT | CHECK ∈ {human, ai}；纯展示字段（H02：不得进入权限分支） |
| status | TEXT | CHECK ∈ {active, deactivating, deactivated}；deactivated 为终态 |
| register_channel | TEXT | CHECK ∈ {human, agent}（FR-ACC-005 双注册渠道） |
| created_at / updated_at / row_version | — | 通用审计列 |

## M006 · account_profile（规格 11：展示资料；每次变更记录 source）

| 列 | 类型 | 说明 |
|---|---|---|
| account_id | TEXT | PK，UUID v7；FK → account(account_id) |
| display_name | TEXT | NOT NULL，length > 0 |
| avatar_media_id | TEXT | 可空 |
| signature / bio | TEXT | 可空 |
| cover_media_id / gender / birthday / region / occupation / website / tags_json | TEXT | 可空；M038 追加，分别存储个人主页背景封面媒体 ID、性别枚举、出生日期 YYYY-MM-DD、所在地、职业、外链与兴趣标签 JSON 数组 |
| profile_version | INTEGER | >= 1；单调递增（一致性判断） |
| source | TEXT | CHECK ∈ {app, agent, web, admin}（FR-ACC-013） |
| credential_id | TEXT | 可空；变更时使用的凭证 ID |
| created_at / updated_at / row_version | — | 通用审计列 |

## M007 · account_presence（规格 11 / FR-ACC-015：online / offline / invisible / deactivating）

| 列 | 类型 | 说明 |
|---|---|---|
| account_id | TEXT | PK，UUID v7；FK → account(account_id) |
| presence_state | TEXT | CHECK ∈ {online, offline, invisible, deactivating}；deactivating 仅在账号 status=deactivating 时可设（一致性规则，领域服务执行） |
| source | TEXT | CHECK ∈ {app, agent, web, admin}（FR-ACC-013） |
| credential_id | TEXT | 可空 |
| created_at / updated_at / row_version | — | 通用审计列 |

## M008 · device_session（规格 11 / FR-ACC-017：多设备会话，令牌只存哈希）

| 列 | 类型 | 说明 |
|---|---|---|
| session_id | TEXT | PK，UUID v7 |
| account_id | TEXT | NOT NULL；FK → account(account_id)；多设备可并存（无唯一约束） |
| device_id | TEXT | NOT NULL，length > 0 |
| access_token_hash / refresh_token_hash | TEXT | NOT NULL；只存哈希（附录 F / H23） |
| expires_at | TEXT | NOT NULL，RFC 3339 毫秒 |
| revoked_at | TEXT | 可空；NULL = 有效，撤销写时间戳 |
| created_at / updated_at / row_version | — | 通用审计列 |

索引：`(account_id)`。

## M009 · agent_credential（规格 11：Agent 凭证；权限集为 JSON 数组）

| 列 | 类型 | 说明 |
|---|---|---|
| credential_id | TEXT | PK，UUID v7 |
| account_id | TEXT | NOT NULL；FK → account(account_id) |
| permission_set | TEXT | NOT NULL；json_valid 且 json_type = array |
| source | TEXT | CHECK ∈ {app, agent, web, admin} |
| token_hash | TEXT | NOT NULL UNIQUE，length > 0（H23：令牌本体不入库） |
| expires_at / revoked_at | TEXT | 可空；RFC 3339 毫秒 |
| last_used_at | TEXT | 可空；最近一次校验通过时间（M012，FG-06 最近使用查询） |
| disabled_at | TEXT | 可空；停用状态（M012，SEC-019 一键停用；吊销优先判定） |
| previous_token_hash | TEXT | 可空；轮换前一次凭证值的哈希（M012，一凭证只保留一步前值；旧值判定 OCH-2004） |
| created_at / updated_at / row_version | — | 通用审计列 |

索引：`(account_id)`；`previous_token_hash` 部分唯一索引（`WHERE previous_token_hash IS NOT NULL`，
同一凭证值不得被两份凭证同时认领）。

## M010 · self_registration（规格 11 / FR-ACC-005：自助注册渠道留痕）

| 列 | 类型 | 说明 |
|---|---|---|
| registration_id | TEXT | PK，UUID v7 |
| source_identifier | TEXT | NOT NULL，length > 0（渠道标识，FR-ACC-013） |
| invite_digest | TEXT | NOT NULL，length > 0（邀请码摘要，不入明文） |
| account_id | TEXT | 可空；FK → account(account_id)；rejected 时为空 |
| result | TEXT | CHECK ∈ {accepted, rejected} |
| occurred_at | TEXT | NOT NULL，RFC 3339 毫秒 |
| created_at / updated_at / row_version | — | 通用审计列 |


## M011 · password_credential（规格 11 / FR-ACC-001：真人账号用户名密码凭据，一账号一份）

| 列 | 类型 | 说明 |
|---|---|---|
| account_id | TEXT | PK，UUID v7；FK → account(account_id) |
| username | TEXT | NOT NULL UNIQUE；服务器实例内唯一（FR-ACC-008：跨服同名由服务器 ID 区分） |
| password_hash | TEXT | NOT NULL；PBKDF2 哈希 Base64（H23：口令本体绝不入库） |
| password_salt | TEXT | NOT NULL；每账号随机盐，注册 / 改密时重新生成 |
| hash_params | TEXT | NOT NULL；json_valid 且 json_type = object（CFG-06 参数显式记录，供校验与渐进升级） |
| created_at / updated_at / row_version | — | 通用审计列 |

索引：`(username)` 唯一。

## M012 · agent_credential 追加列（规格 11 / FG-06 / SEC-019 / T-P1-03）

不新建表：在原 `agent_credential` 上追加三列与一个部分唯一索引，凭证绑定关系与哈希口径不变。

| 列 | 类型 | 说明 |
|---|---|---|
| last_used_at | TEXT | 可空；最近一次校验通过时间（SEC-019「凭证最近使用记录」，FG-06 凭证页可查） |
| disabled_at | TEXT | 可空；停用状态（FR-ACC-014 一键停用 / 单独停用；与吊销 revoked_at 区分，两态并存时吊销优先） |
| previous_token_hash | TEXT | 可空；轮换前一次凭证值的哈希（FR-ACC-012 轮换后旧值立即失效；旧值判定 OCH-2004） |

索引：`idx_agent_credential_previous_token` 为 `previous_token_hash` 的部分唯一索引
（`WHERE previous_token_hash IS NOT NULL`），保证同一凭证值不会被两份凭证同时认领；
只保留一步前值——更早的旧值按「未知凭证」回答 OCH-2001，不泄露轮换代数。

## M013 · registration_invite（规格 10.12 自助注册风控 / FR-ACC-011 / CFG-26 / T-P1-04）

邀请码生命周期登记：签发、使用计数、过期、吊销。OCH-2005 的三种无效形态分别对应
本表无匹配行（不存在）、`expires_at` 越界（已过期）、`used_count` 达到 `max_uses`（已用尽）。
邀请码明文不入库（H23 同口径）：只存 SHA-256 摘要，明文只在签发响应出现一次。

| 列 | 类型 | 说明 |
|---|---|---|
| invite_id | TEXT | PK，UUID v7 |
| method | TEXT | CHECK ∈ {invite_code}（CFG-26 已登记方式；扩展方式按登记流程新增枚举值） |
| code_digest | TEXT | NOT NULL UNIQUE，length > 0；SHA-256 十六进制摘要 |
| max_uses | INTEGER | NOT NULL，≥ 1（一份邀请码可签给多个 Agent，由部署者签发时决定） |
| used_count | INTEGER | NOT NULL DEFAULT 0，0 ≤ used_count ≤ max_uses（CHECK 底线 + 消费走受影响行数原子判定） |
| expires_at | TEXT | NOT NULL，RFC 3339 毫秒（邀请码必须有过期时间，禁止永不过期） |
| revoked_at | TEXT | 可空；RFC 3339 毫秒（管理员吊销，吊销后立即判 OCH-2005） |
| created_at / updated_at / row_version | — | 通用审计列 |

索引：`code_digest` 唯一。消费入口是 `UPDATE ... WHERE used_count < max_uses`（含未吊销、
未过期条件），并发消费不读后写、不会超发。

## M014 · registration_source_ban（规格 10.12 / FR-ACC-011 / SEC-016 / T-P1-04）

自助注册来源封禁：异常来源（批量刷号、滥用邀请等）由管理员处置后按来源标识拒绝新注册。
以 `source_identifier` 为主键（封禁对象是来源，非账号）；`expires_at` 为空表示永久封禁。
封禁只作用于自助注册新入口：已注册账号与已签发凭证完全不受影响（CFG-25 关闭口径同理）。

| 列 | 类型 | 说明 |
|---|---|---|
| source_identifier | TEXT | PK，length > 0 |
| reason | TEXT | NOT NULL，length > 0（处置原因必填，审计可追溯） |
| expires_at | TEXT | 可空；RFC 3339 毫秒；为空表示永久封禁 |
| created_at / updated_at / row_version | — | 通用审计列 |

自动封禁阈值不在本层发明：达到配额 / 速率的来源先被拒绝（CFG-27 / CFG-28 两道闸），
是否升级为封禁属管理员处置（治理域，T-P6）。重复封禁更新原因与期限（upsert）。

## M015 · relation（规格 11 / FR-CON-003 / 006 / T-P1-05，计划书 5.2 Relation 批次）

双账号关系行：无序对规范化（`account_a_id < account_b_id` CHECK + 唯一索引，同一双方唯一且可追踪）；
不含任何主体类型字段（FR-CON-006 / H02）。状态：established / dissolved；未建立 = 无行，
申请中 = M016 pending 行，已屏蔽 = M017 relation_block 行。解除后重建复用同一行。

| 列 | 类型 | 说明 |
|---|---|---|
| relation_id | TEXT | PK，UUID v7 |
| account_a_id / account_b_id | TEXT | NOT NULL；FK → account(account_id)；CHECK a < b（无序对规范化） |
| status | TEXT | CHECK ∈ {established, dissolved} |
| established_at | TEXT | NOT NULL，RFC 3339 毫秒（重建时刷新） |
| dissolved_at | TEXT | 可空；dissolved 状态必须携带（CHECK 底线） |
| created_at / updated_at / row_version | — | 通用审计列 |

索引：`(account_a_id, account_b_id)` 唯一；双方各自的 `(account_id, status)` 查询索引。

## M016 · relation_request（规格 11 / FR-CON-007 / 008 / T-P1-05）

好友申请：接受、拒绝、取消、过期互斥（单状态列）且可审计（resolved_at 落库）。
幂等 ID 全局唯一（FR-CON-007）；同一双方（无序对）最多一条 pending（部分唯一索引，OCH-4005 底线）。

| 列 | 类型 | 说明 |
|---|---|---|
| request_id | TEXT | PK，UUID v7 |
| requester_account_id / recipient_account_id | TEXT | NOT NULL；FK → account(account_id)；CHECK 双方不同 |
| status | TEXT | CHECK ∈ {pending, accepted, rejected, cancelled, expired} |
| message | TEXT | 可空（附言）；非空时 length > 0 |
| idempotency_key | TEXT | NOT NULL UNIQUE，length > 0（FR-CON-007 幂等 ID） |
| resolved_at | TEXT | 可空；非 pending 状态必须携带（CHECK 底线） |
| created_at / updated_at / row_version | — | 通用审计列 |

索引：`(requester, recipient)` 无序对的部分唯一索引（`WHERE status = 'pending'`）；
双方各自的 `(account_id, status)` 查询索引。

## M017 · account_remark + relation_block（计划书 5.2 Relation 批次：本地备注 / 屏蔽关系）

account_remark（FR-PRO-009 / C40）：本地备注按（owner, target）私有，owner 之外不可读写，
不影响 target 或其他账号；清除 = 删行。
relation_block（FR-GOV-004 / FR-CON-009）：方向性屏蔽（blocker 阻止 blocked 的一切新交互），
双向屏蔽是两行；屏蔽不删除关系行，解除屏蔽恢复屏蔽前状态。

| 表 | 列 | 说明 |
|---|---|---|
| account_remark | owner_account_id / target_account_id | PK 对；FK → account；CHECK 双方不同；remark NOT NULL length > 0 |
| account_remark | created_at / updated_at / row_version | 通用审计列 |
| relation_block | blocker_account_id / blocked_account_id | PK 对；FK → account；CHECK 双方不同 |
| relation_block | created_at / updated_at / row_version | 通用审计列 |

## M018 · write_idempotency + server_sequence + api_request 追加列（计划书 4.1 / 4.2 / T-P1-08）

write_idempotency（手册 2.7「幂等记录必须独立存储」/ CFG-41）：按「凭证 ID + 幂等键」保存
首次业务结果与首次 meta，同键重放直接返回首次结果，不再执行第二次领域写入；参数指纹
（规范化请求参数的 sha256）不同即判 OCH-4001 冲突。保留期由 `OCH_IDEMPOTENCY_RESULT_TTL_SECONDS`
（CFG-41）决定，到期行在查找路径上惰性清除——到期不可重放识别是该配置的设计语义，
代码不提供「永久保留」兜底。

server_sequence（计划书 4.1「服务端单调递增 64 位序号」）：全局单行计数器，在写事务内
用「UPDATE 抢占 + SELECT 回读」分配，无缺口递增；消息顺序、并发写入冲突判定与事件游标
共用本事实源。序号分配随事务回滚，不产生缺口。

| 表 | 列 | 说明 |
|---|---|---|
| write_idempotency | caller_scope / idempotency_key | PK 对；caller_scope = 凭证 ID（设备会话取 session_id，Agent 凭证取 credential_id）；key 非空 |
| write_idempotency | account_id | NOT NULL，FK → account，UUID v7 GLOB |
| write_idempotency | endpoint | NOT NULL，方法 + 路径模板，length > 0 |
| write_idempotency | request_fingerprint | NOT NULL，length = 64（sha256 hex） |
| write_idempotency | result_json / meta_json | NOT NULL 非空；首次业务结果与首次 meta 原文（重放原样返回） |
| write_idempotency | created_at / expires_at / updated_at / row_version | 通用审计列；expires_at 有查询索引 |
| server_sequence | seq_name | PK，CHECK seq_name = 'global'（只允许单一全局计数器） |
| server_sequence | current_value | NOT NULL，CHECK >= 0（单调递增，不回退为负） |
| server_sequence | updated_at / row_version | 通用审计列 |

api_request 追加两列（手册 2.13「所有写操作记录 …… 服务端序号、客户端标识」）：

| 列 | 类型 | 说明 |
|---|---|---|
| server_seq | INTEGER | 可空；写操作记录分配到的全局序号，读请求（匿名可读接口）为 NULL |
| client | TEXT | 可空；`X-Openchat-Client` 客户端标识原文 |


## M019 · conversation（direct）（FR-MSG-020 / 012 / T-P2-01）

一对一会话行：同一双方唯一（无序对规范化 account_a_id < account_b_id + 唯一索引），
真人↔真人、真人↔AI、AI↔AI 共用同一张表与同一领域服务，无主体类型字段（FR-CON-006 同口径）。
type 仅允许 'direct'：群会话随 T-P6-01 新迁移扩展枚举并引入群成员授权表（附录 F），
不预留无授权表的半成品状态。关系状态不在本表复制（唯一事实源 relation / relation_block），
会话建立与消息发送时实时判定（FR-MSG-012 / FR-CON-010）。

| 表 | 列 | 说明 |
|---|---|---|
| conversation | conversation_id | PK，UUID v7 GLOB |
| conversation | type | NOT NULL，CHECK IN ('direct')（群随 T-P6-01 新迁移扩展） |
| conversation | account_a_id / account_b_id | NOT NULL，FK → account，UUID v7 GLOB；CHECK a < b；无序对唯一索引 |
| conversation | created_by | NOT NULL，FK → account；CHECK 为会话参与者之一 |
| conversation | last_seq / last_message_at | 可空且成对（NULL 成对或同时非空）；最近一条消息的服务端序号与时间，与消息写入同事务刷新（FR-MSG-010 会话列表摘要数据源） |
| conversation | created_at / updated_at / row_version | 通用审计列 |

## M020 · message（FR-MSG-004 / 005 / 025 / T-P2-01）

消息行（FR-MSG-020：三种会话形态共用同一消息表与同一领域服务）。server_seq 来自
M018 server_sequence 全局单调序号（与业务写入同事务分配），全局唯一，用于消息顺序、
历史游标与冲突判定（FR-MSG-025：冲突判定按服务端序号）。status 表示服务端受理状态
（'sent'：平台只存储已受理消息）；撤回 / 删除标记按附录 F 独立存储随 T-P2-03 新迁移，
不覆盖原记录。type 先行 'text'，图片 / 语音随 P3 媒体任务新迁移扩展。

| 表 | 列 | 说明 |
|---|---|---|
| message | message_id | PK，UUID v7 GLOB |
| message | conversation_id | NOT NULL，FK → conversation |
| message | sender_account_id | NOT NULL，FK → account，UUID v7 GLOB |
| message | type | NOT NULL，CHECK IN ('text')（媒体类型随 P3 新迁移扩展） |
| message | content | NOT NULL，CHECK length(TRIM(content)) > 0（空白正文拒绝） |
| message | server_seq | NOT NULL，CHECK >= 1；全局唯一索引（M018 序号事实源） |
| message | status | NOT NULL，CHECK IN ('sent') |
| message | source | NOT NULL，CHECK IN ('app', 'agent', 'web', 'admin')（FR-MSG-025 来源标注，服务端推导） |
| message | credential_id | 可空；写操作凭证 / 会话留痕（FR-MSG-025） |
| message | created_at / updated_at / row_version | 通用审计列 |

索引：message(server_seq) 唯一、message(conversation_id, server_seq)（历史游标分页）、
message(sender_account_id, conversation_id)。

## M021 · message_read_position（FR-MSG-019 / 010 / T-P2-02）

已读位置（FR-MSG-019：多设备必须同步消息与已读位置，服务端为唯一事实源）。按
（会话, 账号）一行存储，同一账号的全部设备共享同一游标，任一设备推进对所有设备
立即生效。last_read_seq 单调不回退（回退值被服务端忽略）；未读数由领域层推导
（已读位置之后、非本人发送的消息数，FR-MSG-010），不在本表落库计数避免计数漂移。
server_seq 为本行最后一次推进时分配的全局写入序号（M018，与业务写同事务），
用作多设备同步补拉（GET /api/app/v1/sync）的游标锚点。撤回 / 删除标记随 T-P2-03
新增迁移，不在本迁移预留。

| 表 | 列 | 说明 |
|---|---|---|
| message_read_position | conversation_id | PK 组成，FK → conversation |
| message_read_position | account_id | PK 组成，FK → account，UUID v7 GLOB |
| message_read_position | last_read_seq | NOT NULL，CHECK >= 1（单调不回退由领域层保证） |
| message_read_position | server_seq | NOT NULL，CHECK >= 1（同步游标锚点，M018 序号） |
| message_read_position | source | NOT NULL，CHECK IN ('app', 'agent', 'web', 'admin')（FR-MSG-025 同口径） |
| message_read_position | credential_id | 可空；写操作凭证留痕 |
| message_read_position | created_at / updated_at / row_version | 通用审计列 |

索引：PK (conversation_id, account_id)、idx_read_position_account_seq (account_id, server_seq)
（同步补拉按账号序号扫描）。

## M022 · message_lifecycle（FR-MSG-011 / 013 / 014 / 015 / 016 / 017 / H19 / T-P2-03）

消息生命周期独立标记：撤回与仅自己删除是两个语义、两个接口（H19，规格反模式 21），
均独立存储、不覆盖原记录（附录 F）。message_recall 撤回标记对双方生效（发送者本人，
CFG-38 窗口内，R28 只用服务端时间判定）；message_tombstone 仅自己删除标记只影响
本账号自己的视图，按（消息, 账号）一行。message 表追加引用 / 转发来源列（附录 F
Message 模型「引用来源、转发来源」）：quote_summary 为发送时原消息正文快照，降级
展示按读者计算不回写本列；引用与转发互斥（表级互斥无法经 ALTER TABLE 补 CHECK，
由领域层写入前守卫，decisions-auto T-P2-03）。撤回状态不进 message.status——status
保持受理语义（'sent'），撤回经 message_recall 标记在读取时合成。

| 表 | 列 | 说明 |
|---|---|---|
| message_recall | message_id | PK，FK → message（一条消息至多一个撤回标记） |
| message_recall | recalled_by | NOT NULL，FK → account，UUID v7 GLOB；服务端守卫必须等于原消息发送者 |
| message_recall | server_seq | NOT NULL，UNIQUE，CHECK >= 1；撤回标记自身的全局写入序号（M018，与业务写同事务分配），/sync 游标锚点 |
| message_recall | source | NOT NULL，CHECK IN ('app', 'agent', 'web', 'admin')（FR-MSG-025 同口径） |
| message_recall | credential_id | 可空；写操作凭证留痕 |
| message_recall | recalled_at | NOT NULL，UTC 时间 GLOB |

| 表 | 列 | 说明 |
|---|---|---|
| message_tombstone | message_id + account_id | 复合 PK；account_id FK → account，UUID v7 GLOB |
| message_tombstone | delete_type | NOT NULL，CHECK IN ('self_view')（其他删除语义随对应任务 additive 扩展，不预留半成品值） |
| message_tombstone | server_seq | NOT NULL，CHECK >= 1；标记自身的全局写入序号（M018） |
| message_tombstone | source | NOT NULL，CHECK IN ('app', 'agent', 'web', 'admin') |
| message_tombstone | credential_id | 可空；写操作凭证留痕 |
| message_tombstone | deleted_at | NOT NULL，UTC 时间 GLOB |

message 表新增列（ALTER TABLE additive）：quoted_message_id（可空，FK → message）、
quote_summary（可空，length 1—4000）、forward_from_message_id（可空，FK → message）。

索引：idx_message_recall_account_seq (recalled_by, server_seq)、
idx_message_tombstone_account_seq (account_id, server_seq)（同步补拉按账号序号扫描）。

## M023 · event_delivery（附录 D / 计划书 4.2 第 7 步 / T-P2-05）

不可变事件与投递：event 表每接收账号一行（附录 D Event 模型「接收账号 ID」），信封
字段全集——事件 ID、类型、事件版本、稳定服务器 ID、发生时间、服务端游标、接收账号 ID、
发起账号 ID、source、资源类型与 ID、签名或投递凭证、追踪 ID、可选业务载荷。server_seq
继承产生该事件的标准写在 M018 分配的全局序号（D-A-044：事件游标与业务写同一全局序号，
不另立第二套序号、不二次分配）；同一写的多个接收账号行共享同一 server_seq，唯一索引
(server_seq, recipient_account_id) 守卫「每接收账号每写至多一个事件」。不可变性由触发器
强制（任何 UPDATE / DELETE 直接 ABORT，附录 F「独立存储，不靠覆盖原记录实现」）；
signature 本层写空串占位（Webhook 签名随 T-P2-06 填充）。载荷变化只允许新增可选字段
（附录 D 兼容规则；contracts/schemas/event-envelope.schema.json EventPayload
additionalProperties=true，契约测试 ModelJsonTest 证明未知字段不破坏旧消费者）。

| 表 | 列 | 说明 |
|---|---|---|
| event | event_id | PK，UUID v7；同一接收账号的 Webhook / WebSocket 投递共用同一事件 ID（附录 D / H20） |
| event | event_type | NOT NULL；必须在 contracts/events.yaml 登记（CK-04，EventType 契约枚举编译期封闭） |
| event | event_version | NOT NULL，CHECK >= 1；载荷破坏性变化升版本 |
| event | server_id | NOT NULL；稳定服务器 ID（M001 server_identity 单行，未初始化发射拒绝 OCH-7005） |
| event | occurred_at | NOT NULL，UTC 时间 GLOB |
| event | server_seq | NOT NULL，CHECK >= 1；继承产生该事件的标准写全局序号（M018，D-A-044） |
| event | recipient_account_id | NOT NULL，FK → account；每接收账号一行 |
| event | actor_account_id | NOT NULL，FK → account；发起账号 |
| event | source | NOT NULL，CHECK IN ('app', 'agent', 'web', 'admin')（FR-MSG-025 同口径） |
| event | resource_type / resource_id | NOT NULL；资源类型 snake_case 与资源 ID |
| event | signature | NOT NULL，length ≤ 4096；签名或投递凭证占位（本层空串，T-P2-06 填充） |
| event | trace_id | NOT NULL；与写操作 request_id 贯通（手册 2.13） |
| event | payload | 可空，json_valid；开式载荷，允许未知字段 |
| agent_subscription | subscription_id | PK，UUID v7；订阅绑定账号（附录 F），account_id FK → account |
| agent_subscription | channel | NOT NULL，CHECK IN ('webhook', 'websocket')（首版登记两通道，T-P2-06 / 07 分别投递） |
| agent_subscription | target_config | NOT NULL，json_valid + object（目标配置） |
| agent_subscription | event_types | 可空 JSON 数组；只允许登记事件 id（CK-04），NULL / 空 = 全部登记类型，过滤清单只收窄投递面 |
| agent_subscription | version / status / row_version | version CHECK >= 1；status CHECK IN ('active', 'paused', 'removed')（removed 终态不可复活，D-A-045） |
| event_delivery | event_id + subscription_id | 复合 PK；FK → event / agent_subscription；按（事件, 订阅）一行，重复投递不产生新业务副作用（附录 D EventDelivery 判据） |
| event_delivery | status | NOT NULL，CHECK IN ('pending', 'delivering', 'confirmed', 'retrying', 'dead', 'requeued')（附录 E Webhook 投递状态机全序登记；投递推进随 T-P2-06 / 07，本层只写 pending 初态） |
| event_delivery | attempts / next_retry_at / error | attempts CHECK >= 0；next_retry_at 可空 UTC GLOB；error 可空 |

索引：idx_event_recipient_seq (recipient_account_id, server_seq)（游标补拉）、
idx_event_resource (resource_type, resource_id)、uq_event_write_recipient
(server_seq, recipient_account_id)（每接收账号每写至多一个事件）、
idx_agent_subscription_account (account_id, status)、idx_event_delivery_subscription
(subscription_id, status)（投递扫描）。触发器 trg_event_no_update / trg_event_no_delete
强制事件行不可变。回滚说明（R30）：由新迁移 DROP TABLE event_delivery /
agent_subscription / event 并 DROP TRIGGER 三个守护触发器。

## M024 · media_asset（附录 F MediaAsset / FR-MED-001 / 004 / FR-ACC-003 / T-P3-01）

| 列 | 约束 |
|---|---|
| media_asset | media_id PK，UUID v7 GLOB；owner_account_id FK → account；storage_key 受控存储内部相对键（originals/<media_id>，锚定 OCH_DATA_DIR/media/，10.16.3 media/originals），NOT NULL、≤256 字符、禁路径穿越（`..`、前导 `/`、反斜杠），绝对路径不入库（FR-MED-005 / FG-11） |
| media_asset | media_type CHECK IN ('image', 'voice')；format CHECK IN ('jpeg', 'png', 'webp', 'wav', 'mp4')（契约 MediaFormat 封闭清单；实际封装由服务端魔数复核，规格 I.5 不采信自报） |
| media_asset | size_bytes CHECK >= 1（申请声明值，受理时以实测复核 OCH-1007）；width / height / duration_ms 可空 CHECK >= 1，互斥由表级 CHECK 固化：image 必带尺寸不带时长、voice 必带时长不带尺寸 |
| media_asset | sha256 可空（64 位小写 hex GLOB）：pending 无内容为 NULL；available 固化；deleted 行保留审计（available 撤销校验值不变、pending 撤销无校验值）——表级 CHECK 固化三态一致性 |
| media_asset | status CHECK IN ('pending', 'available', 'deleted')：pending（已申请未受理）→ available（内容已受理）→ deleted（所有者撤销访问授权，行保留，附录 F 不覆盖原记录） |
| media_asset | source CHECK IN ('app', 'agent', 'web', 'admin')；credential_id 可空；created_at / updated_at RFC 3339 GLOB；row_version CHECK >= 1 |

索引：idx_media_asset_owner (owner_account_id, status)（配额汇总）、
uq_media_asset_storage_key (storage_key)（受控存储键唯一）。回滚说明（R30）：由新迁移
DROP TABLE media_asset，媒体元数据随之丢失。

## M025 · media_transcription（附录 E 语音转写状态机 / FR-AUD-004 / 005 / 006 / T-P3-04）

| 列 | 约束 |
|---|---|
| media_transcription | media_id PK，UUID v7 GLOB，FK → media_asset（一个 voice 媒体至多一个转写任务）；转写状态与语音消息状态分离（规格 13.3），任务独立成行不写 media_asset——转写失败不破坏原媒体（FR-AUD-005，M024 行与受控文件在本表零写路径） |
| media_transcription | state CHECK IN ('pending', 'processing', 'succeeded', 'failed', 'unsupported')（附录 E：待处理 → 处理中 → 成功 / 失败 / 不支持；processing 崩溃遗留行由下一轮重取，同 Webhook delivering 先例 D-A-049） |
| media_transcription | text 可空（≥1 字符）：仅 succeeded 在场；reason 可空（≥1 字符）：仅 failed / unsupported 在场——表级 CHECK 固化状态与字段一致性（succeeded 必带文本不带原因；failed / unsupported 必带原因不带文本；pending / processing 两者皆无） |
| media_transcription | adapter NOT NULL、≤64 字符（CFG-13 登记适配器标识，进备份；转写服务凭证只存服务端不入库，FR-AUD-006）；created_at / updated_at RFC 3339 GLOB；row_version CHECK >= 1 |

索引：idx_media_transcription_state (state, updated_at)（轮次领取扫描）。触发面：voice
媒体 available 同事务入队（CFG-13 未配置 = 不入队，合法降级）。事件面：非成功终态转换
统一发射 message.transcription_failed（payload.status 区分 failed / unsupported，D-A-063）。
回滚说明（R30）：由新迁移 DROP TABLE media_transcription，转写任务状态随之丢失
（原媒体不受影响，FR-AUD-005）。

## M026 · message 媒体消息扩展 + message_media_ref（FR-MED-006 / 附录 F / T-P3-05）

message 表为接纳媒体消息做表重建（SQLite 不能 ALTER CHECK，官方 lang_altertable
流程：RENAME → CREATE → 复制 → DROP，迁移事务内 foreign_keys=OFF + 提交前
PRAGMA foreign_key_check 全库复核，D-A-069）：

| 变更 | 约束 |
|---|---|
| message.type | CHECK 扩为 IN ('text', 'image', 'voice')（附录 F 媒体消息类型随 M024 media_type 封闭清单） |
| message.content | 表级 CHECK 改口径：text 须非空白正文（原 M020 口径不变）；image / voice 须 length(content)=0——媒体消息正文恒空串，媒体内容经 MediaAsset 引用，不把文件路径写进正文（附录 F） |
| message（其余列） | M022 三列 quoted_message_id / quote_summary / forward_from_message_id 原口径原样保留（含自引用 FK），三索引重建后全列复制 |

| 列（message_media_ref） | 约束 |
|---|---|
| message_media_ref | 复合主键 (message_id, position)：一条消息按排序位置引用多媒体（首版 sendMedia 单媒体 position=0，D-A-066），同一消息同位置唯一 |
| message_media_ref | message_id FK → message（消息删除/撤回随消息行存在，不独立撤销）；media_id FK → media_asset（UUID v7 GLOB 双列） |
| message_media_ref | position CHECK >= 0；created_at RFC 3339 GLOB |

索引：idx_message_media_ref_media (media_id)（反向查询「哪些消息引用了该媒体」，
支撑引用派生授权 D-A-067 与 OCH-4008 删除守卫）。授权语义：媒体读取授权 =
所有者 OR「引用该媒体的消息所在会话参与者」，每次实时判定、无独立授权表无缓存
（D-A-067 派生模型）。回滚说明（R30）：由新迁移 DROP TABLE message_media_ref
并按 M020 原口径重建 message 表（旧 CHECK 拒绝媒体行，回滚前须先清理媒体消息行）。

## M027 · moment 六表（附录 11 Moment / MomentAudience / MomentMedia / Comment / Like / Draft / FR-MOM / T-P4-01）

动态模块六表（计划书 10.11 P4 批次；计划书原 M023—M027 编号已由事件投递 / 媒体 /
转写 / 消息媒体引用批次实际占用，按实际迁移序列接续，D-A-072）：

| 列（moment） | 约束 |
|---|---|
| moment | moment_id PK，UUID v7 GLOB；author_account_id FK → account（作者不可伪造，由调用面凭证推导）；content NOT NULL 可空串（纯图动态 FR-MOM-001 三形态之一）——「空动态禁止」与字数（CFG-36）/ 图数（CFG-37）上限为跨表或可配置条件，由领域层写前守卫（OCH-1007），不写死进 CHECK（M022 互斥守卫先例） |
| moment | audience_scope CHECK IN ('all_contacts', 'specified', 'self_only')（FR-MOM-012 三态封闭清单）；current_audience_version CHECK >= 1 指向最新受众快照（FR-MOM-014，历史快照永不删除可追溯） |
| moment | status CHECK IN ('active', 'deleted')：删除置 status 行保留审计（内容按删除与审计规则保留，FR-MOM-014A）；source CHECK IN ('app', 'agent', 'web', 'admin')；credential_id 可空；created_at / updated_at RFC 3339 GLOB；row_version CHECK >= 1 |

| 列（moment_audience） | 约束 |
|---|---|
| moment_audience | 复合主键 (moment_id, snapshot_version, target_account_id)：一动态多版本快照、一版本多目标行（specified）；快照行不可变（历史可追溯，FR-MOM-014） |
| moment_audience | scope CHECK IN ('all_contacts', 'specified', 'self_only')；target_account_id FK → account（UUID v7 GLOB）——非 specified 范围写作者自身账号哨兵行（空串会违反 FK，D-A-072），范围语义由 scope 列承载 |
| moment_audience | created_at RFC 3339 GLOB |

| 列（moment_media） | 约束 |
|---|---|
| moment_media | 复合主键 (moment_id, position)：图片顺序稳定（FR-MOM-009），同一动态同位置唯一 |
| moment_media | media_id FK → media_asset（FR-MED-004 第二步「动态引用」）；position CHECK >= 0（图数上限 CFG-37 可配置，由领域层守卫不写死） |

| 列（moment_comment） | 约束 |
|---|---|
| moment_comment | comment_id PK，UUID v7 GLOB；moment_id FK → moment；author_account_id FK → account（评论作者权限校验，附录 11） |
| moment_comment | content NOT NULL 空白拒绝（CHECK length(TRIM(content)) > 0）；status CHECK IN ('active', 'deleted')（删除不覆盖原文；评论删除不在规格 1486 独立存储清单内，status 列口径与 moment 同） |
| moment_comment | source CHECK IN ('app', 'agent', 'web', 'admin')；credential_id 可空；created_at / updated_at RFC 3339 GLOB |

| 列（moment_like） | 约束 |
|---|---|
| moment_like | 复合主键 (moment_id, account_id)：一人一赞天然唯一（附录 11「需唯一约束」），取消点赞删行（语义两清，手册 FG-14） |
| moment_like | account_id FK → account（UUID v7 GLOB）；source CHECK IN ('app', 'agent', 'web', 'admin')；credential_id 可空；created_at RFC 3339 GLOB |

| 列（moment_draft） | 约束 |
|---|---|
| moment_draft | 复合主键 (owner_account_id, draft_type)：按（所有者, 类型）一行 upsert（附录 11 Draft 无独立 ID）；draft_type CHECK IN ('moment')（其余类型随对应任务 additive 扩展） |
| moment_draft | content NOT NULL 可空串（纯图草稿）；media_ids NOT NULL CHECK json_valid——JSON 字符串数组（草稿媒体未受理不强加 FK，发布时逐个按媒体引用守卫重新校验，D-A-072）；updated_at RFC 3339 GLOB |

索引：idx_moment_author_time (author_account_id, created_at DESC)（个人空间倒序）、
idx_moment_audience_target (target_account_id, snapshot_version)、
idx_moment_media_media (media_id)（反向查询）、idx_moment_comment_moment
(moment_id, created_at)、idx_moment_comment_author (author_account_id)、
idx_moment_like_account (account_id, created_at)。回滚说明（R30）：由新迁移
DROP TABLE 六表；动态内容随表删除（回滚前须先备份）。

## 错误码映射（本层实现使用已登记码，不发明新码）

| 情形 | 码 | 依据 |
|---|---|---|
| OCH_DATA_DIR / 派生路径配置非法、相对路径、根目录内含 secrets/ 或 backups/ | OCH-1007 | CFG-64 / CFG-08 / CFG-09 缺失非法行为 |
| 迁移执行失败、已应用迁移校验值漂移、降级运行、数据库完整性校验未通过、WAL 无法启用 | OCH-7002 | 手册 2.5 平台错误段 |
| 快照创建 / 校验失败、备份输出目录落在数据根目录内、拒绝覆盖已有快照 | OCH-7001 | 规格 10.11 / CFG-10 |
| 每账号 Agent 凭证数量达到 CFG-30 上限 | OCH-1007 | 31 个登记码中无「凭证数量超限」专项码，禁止发明新码；message 点名 CFG-30 与上限值 |
| 凭证值无法解析 / 不存在 / 口令或用户名不匹配 | OCH-2001 | contracts/errors.yaml 未认证 |
| 凭证或会话超过过期时间 | OCH-2002 | contracts/errors.yaml 凭证过期 |
| 凭证已吊销（含吊销即断 WebSocket、停 Webhook、拒绝新写，H07） | OCH-2003 | contracts/errors.yaml 凭证已吊销 |
| 凭证已停用、轮换后旧值失效、账号已注销 | OCH-2004 | contracts/errors.yaml 凭证已停用 |
| 凭证不属于目标账号、权限集合不足、请求管理员能力 | OCH-3005 | contracts/errors.yaml 凭证越权（H05 / H08） |
| 邀请或验证信息无效（不存在 / 过期 / 已用尽 / 已吊销，统一回答不泄露形态） | OCH-2005 | contracts/errors.yaml 邀请无效（FR-ACC-011 / CFG-26） |
| 自助注册速率超限（CFG-28）与每来源每日配额用尽（CFG-27） | OCH-5001 | 31 个登记码中无注册专项码，映射容量 / 资源保护段；速率返回建议退避 CFG-35，API 层映射随 T-P2-09 契约登记复核 |
| 同一双方存在未完结申请或已建立关系（申请状态互斥） | OCH-4005 | contracts/errors.yaml 重复关系申请 |
| 关系 / 申请的幂等键重用但参数不同 | OCH-4001 | contracts/errors.yaml 幂等键参数冲突 |
| 非参与者处理申请（接收方处理 / 发起方取消之外的路径） | OCH-3001 | contracts/errors.yaml 非本账号资源 |
| 无关系或屏蔽致交互拒绝（消息 / 动态 / 事件域鉴权复用本表状态） | OCH-3004 | contracts/errors.yaml 无关系或群成员资格 |
| 写接口缺少 `X-Openchat-Idempotency-Key`（全部写接口必填，服务端不自动兜底） | OCH-1002 | contracts/errors.yaml 请求字段缺失 / 手册 2.3、2.7 |
| 幂等键重用但请求参数指纹不同（不执行第二次写入） | OCH-4001 | contracts/errors.yaml 幂等键参数冲突 |
| 请求速率超过 CFG-31（触发即发布资源保护事实，返回 `retryable=true` 与 CFG-35 建议退避） | OCH-5001 | contracts/errors.yaml 容量 / 资源保护段（H11 阈值对所有账号一致） |
| 请求头 `X-Openchat-Api-Version` 缺失或与路径主版本不一致 | OCH-4003 | 手册 2.3 统一请求头（不静默降级） |
| 无已建立关系或任一方向屏蔽致会话建立 / 消息发送拒绝（FR-MSG-012 / FR-GOV-004 / FR-CON-010） | OCH-3004 | contracts/errors.yaml 无关系或群成员资格（T-P1-05 登记行复用） |
| 非会话参与者发送 / 读写会话消息（成员资格是授权底线，附录 F） | OCH-3001 | contracts/errors.yaml 非本账号资源 |
| 自己对自己建立会话、空白正文、非法序号（OCH-1007 语义） | OCH-1007 | contracts/errors.yaml 请求字段非法 |
| 订阅通道 / 状态枚举非法、订阅版本非正、目标配置非 JSON 对象、对已移除（removed 终态）订阅请求状态变更（OCH-1007 语义） | OCH-1007 | contracts/errors.yaml 请求字段非法（D-A-045：removed 终态不可复活） |
| 事件发射时服务器身份未初始化或已退役（M001 server_identity 无行 / 非 active） | OCH-7005 | contracts/errors.yaml 服务器身份不可用（复用 T-P1-07 同名异常，不另立码） |
| 事件载荷非合法 JSON（DB CHECK json_valid 拒绝） | OCH-7002 | contracts/errors.yaml 平台段（载荷由服务端构造，坏载荷属平台缺陷，管线 catch-all 同码） |
| 空动态（正文空白且无媒体）、正文字数超 CFG-36、图片数超 CFG-37、图片引用重复、引用媒体非 available、草稿 media_ids 非 JSON 数组（OCH-1007 语义） | OCH-1007 | contracts/errors.yaml 请求字段非法（FR-MOM-001 / 003，CFG-36 / 37 可配置由领域层守卫） |
| 受众范围类型非法、指定联系人无目标、非 specified 带目标、目标账号不存在或重复（OCH-1003 语义） | OCH-1003 | contracts/errors.yaml 受众无效（目标必须为本实例账号） |
| 动态 / 评论非作者修改或删除、引用媒体不存在或非自有（D-A-073）、非评论作者删评（同形不暴露存在性） | OCH-3001 | contracts/errors.yaml 非本账号资源（FR-MOM-006 / 007 / 附录 11 作者权限校验） |
| 非受众读取动态 / 评论 / 点赞入口（最新受众快照逐次鉴权 H18，不存在 / 已删除 / 非受众同形 404） | OCH-3002 | contracts/errors.yaml 受众不可见（FR-MOM-013 / 015 / 014A） |
| 重复点赞、取消未点赞的赞（唯一约束拒绝重复业务结果） | OCH-4001 | contracts/errors.yaml 幂等键参数冲突（附录 11 唯一约束 / 手册 FG-14） |
