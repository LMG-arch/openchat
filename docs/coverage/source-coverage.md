# `source` 标注与凭证 ID 全量覆盖检查报告（T-P5-01 / H06 / H07）

- 任务：T-P5-01　`source` 标注与凭证 ID 全量覆盖检查、一键停用凭证端到端
- 判据（计划书 7.6 / 第 7 节 T-P5-01 行）：**所有写表均有来源**；**并发写入与停用后立即断链可测**
- 关联：H06 / H07 / FR-ACC-013 / FR-MSG-025 / 规格 175、176、10.16.6、13.8、20.3 / 附录 D、F
- 机读部分：`server/persistence-sqlite/src/test/kotlin/openchat/persistence/SourceCoverageCheckTest.kt`（4 项）
  与 `server/jvm/src/test/kotlin/openchat/server/OneClickDisableE2ETest.kt`（1 项）
- 结论：**通过**（14 张写表 source + credential_id 全覆盖；1 张信封副本表 `event` source
  全覆盖、凭证列按冻结契约豁免，理由见 §3；22 张纯机制表封闭豁免登记；一键停用端到端可测）

## 1. 判定口径

规格 175 / 176 行全局口径：CFG-34 开关关闭时 `source` 对外**字段可空、界面不展示**，但
「审计记录本身、幂等、凭证 ID 绑定、服务端序号、权限校验与能力对等规则**一条都不减少**」。

由此本报告区分两个层面，互不替代：

| 层面 | 判据 | 证据 |
|---|---|---|
| 库层结构覆盖 | 每个写表都有 `source` 列，且 `source` 为 `NOT NULL` + CHECK 白名单（app / agent / web / admin） | `SourceCoverageCheckTest` 4 项 |
| 运行期落库覆盖 | 每个经标准写管线的写操作都把 `source` 与 `credential_id` 落库，开关两态不漂移 | `WritePipelineTest` / `WriteConcurrencyDualControlTest`（T-P1-08 / T-P2-04）+ `MomentInterfaceContractTest` CFG-34 两态用例（T-P4-07） |

## 2. 写表清单与覆盖结果（14 写表 + 1 信封副本表全覆盖）

「写表」= 承载账号 / Agent 业务写入、需要按 H06 追溯来源的表。

| # | 表 | source | credential_id | 写入方（领域服务 / 路由） |
|---|---|---|---|---|
| 1 | `account_profile` | ✅ NOT NULL + CHECK | ✅ 可空 | 资料域（FR-ACC-013） |
| 2 | `account_presence` | ✅ NOT NULL + CHECK | ✅ 可空 | 在线状态 |
| 3 | `agent_credential` | ✅ NOT NULL + CHECK | ✅（列名即凭据主体） | `AgentCredentialService` |
| 4 | `message` | ✅ NOT NULL + CHECK | ✅ 可空 | `MessageService` / 双入口 |
| 5 | `message_recall` | ✅ NOT NULL + CHECK | ✅ 可空 | `MessageLifecycleService` |
| 6 | `message_tombstone` | ✅ NOT NULL + CHECK | ✅ 可空 | `MessageLifecycleService` |
| 7 | `message_read_position` | ✅ NOT NULL + CHECK | ✅ 可空 | `ReadPositionService` |
| 8 | `media_asset` | ✅ NOT NULL + CHECK | ✅ 可空 | `MediaService` |
| 9 | `moment` | ✅ NOT NULL + CHECK | ✅ 可空 | `MomentService` / 双入口 |
| 10 | `moment_comment` | ✅ NOT NULL + CHECK | ✅ 可空 | `MomentInteractionService` |
| 11 | `moment_like` | ✅ NOT NULL + CHECK | ✅ 可空 | `MomentInteractionService` |
| 12 | `backup_manifest` | ✅ NOT NULL + CHECK | ✅（共用审计列） | 备份（source=admin） |
| 13 | `theme_definition` | ✅ NOT NULL + CHECK | ✅ 可空 | 主题（source=admin） |
| 14 | `api_request` | ✅ NOT NULL + CHECK | ✅ 可空 | `ApiRequestAuditWriter`（H06 追溯载体本体） |
| 15 | `event` | ✅ NOT NULL + CHECK | ⛔ 按契约不设列（§3） | `EventService` 信封副本 |
| 16 | `self_registration` | ✅（`source_identifier` 渠道标识，语义等价来源） | — | `RegistrationService`（FR-ACC-011） |

> 说明：第 16 行 `self_registration` 以 `source_identifier`（渠道来源标识，NOT NULL）表达
> 来源，属注册风控专用语义（FR-ACC-011 / SEC-016），不适用业务来源四值枚举；其账号主体
> 由 `account` 行承载，后续业务写表覆盖由第 1—14 行保证。故该表登记在豁免清单而非写表清单，
> 此处列出以说明来源可追溯性未被遗漏。

## 3. 事件表的凭证列豁免（D-A-078）

`event` 行是**对外投递的信封副本**，字段集由冻结契约
`contracts/schemas/event-envelope.schema.json` 的 `EventEnvelope` 闭集定义
（`additionalProperties: false`，13 个必填字段，**不含 `credential_id`**），
`contracts/generated/` 的序列化代码据此生成并受 CK-02 逐字节守卫。

因此：

- 事件行**恒有 `source`**（NOT NULL + CHECK），满足「写表有来源」；
- 事件行按契约**不含凭证列**——给表加列会同时破坏信封闭集与 Webhook / WebSocket 双通道
  序列化同一性（H20），属应避免的破坏性变更；
- H06 的凭证追溯链仍完整：同一写事务内 `api_request` 审计行记录 `endpoint` / `result` /
  `source` / `credential_id`，事件行记录 `resource_type` / `resource_id` / `server_seq`，
  二者经 `server_seq` 与资源标识可关联（T-P1-08 审计 + T-P2-05 事件同事务口径）。

保守取舍理由与「拒绝为凑齐列数破坏冻结契约」判据见 `docs/decisions-auto.md` D-A-078。

## 4. 一键停用凭证端到端（H07）

判据：停用后**立即断 WebSocket、停 Webhook、拒绝新写**；已完成结果不回滚；并发写入按
服务端序号生效且审计保留全部来源。

| 断言 | 证据（`OneClickDisableE2ETest`） |
|---|---|
| 停用即时断链（4403） | 连接中 WS 在 `disableAllForAccount` 后经失效总线立即 4403 关闭 |
| 停 Webhook | 凭证全停用后 `dispatchDue` 返回 0（不选取任何投递，H07 选取前提） |
| 拒绝新写 | 同账号另一份已停用凭证经真实 HTTP 路由 → 401 / OCH-2004 |
| 并发写入恰一种结局 | 写入先提交 → 200 且已完成结果不回滚；停用先提交 → 401 / OCH-2004，无第三态 |
| 真人不受影响 | 设备会话写路径照常 200（凭证作用域隔离，T-P2-04 先例） |
| 审计保留全部来源 | 全部审计行 `source` 与 `credential_id` 非空；认证阶段拒绝按 D-A-026 不产生审计行 |

## 5. 复现方式

```
JAVA_HOME="D:/tools/jdk21/jdk-21.0.13+9" D:/tools/gradle-8.14.2/bin/gradle.bat \
  :server:persistence-sqlite:test --tests "openchat.persistence.SourceCoverageCheckTest" \
  :server:jvm:test --tests "openchat.server.OneClickDisableE2ETest"
```

结果：persistence 4 项 + jvm 1 项全过。

## 6. 已知边界

- 多实例部署下限流状态与写锁仍需外置（T-P5-03 / KI 既有登记），本报告不覆盖多进程场景。
- `event_delivery` / `agent_subscription` 等投递机制表不承载主体业务写入（投递状态机内部行），
  登记为豁免表；其状态变更的来源追溯由发起写操作的 `api_request` 审计行承担。
- 客户端面来源展示（CFG-34 开启时界面标注）属 Android / Web 客户端任务（B-002 阻塞），
  服务端侧字段与审计已就绪。
