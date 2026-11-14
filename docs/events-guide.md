# 事件文档：统一信封、双通道投递与消费方义务（T-P5-05，规格 12.4 契约信息补齐）

本文件是事件面的接入导览。**事件类型唯一登记处是 `contracts/events.yaml`**，
机器可读信封与事件全表见生成物 `contracts/generated/docs/api/events.md`；
通道细节的唯一真相源是 `contracts/asyncapi/openchat.events.v1.yaml` 与手册 2.11。
本文件与生成物冲突时以契约为准。

## 1. 统一事件信封（附录 D / H20）

Webhook 与 WebSocket 共用同一信封，一个字节都不允许各写一套（H20）：

| 字段 | 必填 | 说明 |
|---|---|---|
| event_id | 必填 | 事件 ID（UUID v7）；双通道共用同一 ID，**去重以本字段为准** |
| event_type | 必填 | 事件类型，只能是 `contracts/events.yaml` 登记的值（CK-04） |
| event_version | 必填 | 载荷版本；载荷变化只允许新增可选字段，破坏性变化升版本 |
| server_id | 必填 | 稳定服务器 ID（不随域名 / 中继地址变化，H13） |
| occurred_at | 必填 | RFC 3339 UTC 毫秒精度，服务端时钟 |
| server_cursor | 必填 | 服务端单调序号；断线补拉与重放按本字段对齐（手册 2.11） |
| recipient_account_id | 必填 | 接收账号 ID——事件按接收账号逐账号一行，只收到与自己相关的事件 |
| actor_account_id | 必填 | 发起账号 ID |
| source | 必填 | 写操作来源标注（app / agent / web / admin），服务端推导 |
| resource_type / resource_id | 必填 | 事件作用的资源 |
| signature | 必填 | 签名或投递凭证；Webhook 必须验签（第 4 节） |
| trace_id | 必填 | 与写操作 request_id 贯通（手册 2.13） |
| payload | 可选 | 开式载荷：允许并必须容忍未知字段（附录 D 兼容规则） |

事件与业务写在同一事务内产生（计划书 4.2 第 7 步）：写成功则事件必然存在，
写回滚则不产生事件；事件游标继承写序号，双通道读到的顺序一致。

## 2. 事件类型清单（分组，契约 1.0 信封版本）

全部为 event_version 1；payload 未登记具体 schema 的为开式载荷（容忍未知字段）：

| 组 | 事件类型 |
|---|---|
| account | account.registered / account.profile_updated / account.type_changed / account.status_changed / account.credential_issued / account.credential_rotated / account.credential_deactivated / account.credential_revoked / account.deletion_started / account.deletion_completed |
| relation | relation.request_created / relation.request_accepted / relation.request_rejected / relation.request_cancelled / relation.removed / relation.blocked / relation.reported |
| conversation | conversation.direct_created / conversation.group_created / conversation.group_updated / conversation.member_invited / conversation.member_joined / conversation.member_left / conversation.member_removed / conversation.group_dissolved |
| message | message.created / message.media_processed / message.transcription_completed / message.transcription_failed / message.recalled / message.quoted / message.forwarded / message.read / message.self_deleted |
| agent | agent.webhook_status_changed / agent.websocket_status_changed / agent.interface_failed / agent.offline / agent.recovered / agent.source_tag_changed |
| moment | moment.created / moment.audience_changed / moment.deleted / moment.liked / moment.unliked / moment.commented / moment.comment_deleted / moment.report_moderated |
| media | media.upload_completed / media.processing_failed / media.access_revoked |
| server | server.capability_changed / server.registration_switch_changed / server.banned / server.backup_started / server.backup_completed / server.restore_completed / server.migration_offline |
| relay | relay.endpoint_changed / relay.connection_lost / relay.reconnected / relay.quota_warning |
| error | error.federation_unsupported / error.resource_protection_triggered / error.deletion_cooldown_active / error.credential_conflict |

已登记具体 payload schema 的：message.created（含媒体引用段）、
message.transcription_completed、message.transcription_failed（status 区分
failed / unsupported，D-A-063）。其余为开式载荷；消费方必须忽略未知载荷字段
（AC-15 义务，见 [docs/version-migration.md](version-migration.md)）。

## 3. 接收账号与订阅管理

- 事件按**接收账号**投递：每个事件对每个接收账号一行，接收面由事件类型对应
  的可见性判定推导（例如 message.created 收面 = 会话参与方；moment.created
  收面 = 发布时点受众可见全集；moment.audience_changed 后按最新快照实时判定，
  关系解除 / 屏蔽立即失效——FR-MOM-014A）。
- Webhook 订阅管理走 `POST / GET /api/agent/v1/webhooks/subscriptions`（仅
  Agent 面）：目标 URL 必须为 HTTPS（非 https 目标创建即拒绝，OCH-1007 /
  CK-04 封闭清单），`event_types` 过滤清单只允许登记过的事件类型且**只收窄
  Webhook 面**——WS 通道始终按接收账号全量推送，不受订阅过滤影响。
- 订阅与投递状态查询走 `GET /api/agent/v1/webhooks/deliveries`；死信手工补投
  走 `POST /api/agent/v1/webhooks/deliveries/{event_id}/replay`（只对本人 dead
  行适用，重置重试预算，同一事件 ID 重发 H20）。
- 凭证全部停用 / 吊销后投递立即停止选取（H07），恢复凭证前事件按保留策略积压。

## 4. Webhook 通道

- **投递状态机**：`pending / requeued → delivering → confirmed / retrying → dead`
  （dead 仅可经手工补投转 `requeued`）。confirmed 为终态；retrying 表示按退避
  计划继续；dead 表示重试预算（指数退避基数 CFG-35，上限 3600 秒，最多 8 次）
  用尽，事件仍在，等手工补投。
- **投递语义**：at-least-once。服务端按 server_seq 升序推进；超时 CFG-14
  （`OCH_WEBHOOK_DELIVERY_TIMEOUT_MS`）；HTTP 非 2xx 或超时进入退避重试。
- **签名验证（SEC-004 必做）**：请求头携带 `t=<unix 秒>,v1=<HMAC>` 格式签名
  （HMAC-SHA256，密钥由服务器身份私钥派生，D-A-047）；消费方必须校验签名、
  时间戳与防重放窗口（300 秒）：超窗、篡改、坏格式、密钥不符一律丢弃并计数。
- **非法目标**：无法建立 TLS 连接或非 HTTPS 的目标首投即死信（不占用重试预算）。
- **崩溃恢复**：delivering 状态遗留行由后台循环按超时回收重新推进，不丢事件。

## 5. WebSocket 通道（`/ws/agent/v1`）

- **认证**：握手 `Authorization: Bearer <Agent 凭证令牌>`。令牌缺失 / 未知关闭码
  4401；已吊销 / 停用 / 过期关闭码 4403；设备会话不适用本通道。凭证轮换 / 吊销 /
  一键停用后已建立连接**立即**以 4403 断开（H07），一个账号的全部连接同时断链。
- **实时推送**：连接期间按连接级游标轮询推送新事件，at-least-once；事件信封与
  Webhook 完全一致（同一序列化器）。
- **心跳**：CFG-16（`OCH_WS_PING_INTERVAL_SECONDS` 配置族）驱动 RFC 6455
  ping/pong；超时未响应按断线处理。连接在线只代表通道状态，不代表对方已理解
  （规格 13.1）。
- **断线补拉**：客户端发送 `{"kind":"pull","cursor":<server_cursor>,"limit":<n>}`
  控制帧按游标幂等补齐（升序，`pull_complete` 终止帧携带下一游标）；缺 cursor /
  负游标 / 非正 limit / 坏 JSON / 未知 kind 关闭码 4400；显式 limit 超过冻结基线
  200 条返回 OCH-5005（不静默截断），分批拉取。
- **连接数限制**：每账号并发连接数上限 CFG-33（`OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT`），
  超限拒绝新连接（OCH-5003，关闭码 4429），**不踢已有连接**。
- **断线恢复**：重连后从本地记录的最大 server_cursor 发起 pull 即可补齐离线期间
  事件；同一事件可能既经 WS 收到又经 Webhook 收到（见第 6 节去重）。

## 6. 双通道去重与同时启用（AC-18 / H20）

- 两通道事件 ID、类型、版本、去重语义完全一致；**消费方按 event_id 去重**即可
  保证重复投递不产生重复业务结果（AC-11）。
- 同时启用 Webhook 与 WS 时双通道全量投递：Webhook 面受订阅 event_types 收窄，
  WS 面全量；接收方按 event_id 去重。
- at-least-once 意味着同一通道内也可能重复（重试 / 补拉重叠窗口）；
  event_id 幂等消费是唯一正确姿势，mock-agent（tools/mock-agent）的 AgentLoop
  给出了参考实现。

## 7. 离线与故障语义（计划书 13.5 / AC-12）

- Agent 离线（双通道均不可达）不阻塞其他账号的事件投递：投递循环逐账号独立，
  单目标挂死在 CFG-14 超时内收敛失败，健康账号照常 confirmed（AC-12）。
- 离线期间事件按保留策略等待；恢复后经 WS pull 或 Webhook 补投按游标补齐。
- 资源保护触发（速率 / 补拉超限等）落 `error.resource_protection_triggered`
  事件并回填 `meta.rate_limit` 与建议退避 CFG-35，不静默丢弃（手册 2.10 / H11）。

## 8. 消费方义务清单（接入自查）

1. 按 `event_id` 去重（幂等消费）。
2. 忽略未知 `event_type`（安全降级，规格 10.4——poll 未知类型即可）与未知载荷字段。
3. Webhook 必须验签 + 时间戳 + 防重放（300 秒窗口）。
4. WS 重连后按本地最大 server_cursor 发起 pull 补拉，不假设内存状态存活。
5. 只对 `retryable=true` 的错误退避重试（见 [docs/error-codes.md](error-codes.md)）。
6. 事件是「发生通知」不是「对方已理解」：不得把事件投递成功当成消息被理解（规格 13.1）。
7. 平台无人格记忆库（FR-PRO-010）：事件流是实时通知，不是可回放的记忆接口，
   长期记忆由 Agent 外部系统自行管理。
