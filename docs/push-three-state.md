# 推送通知三态（CFG-45 / CFG-46 / AC-22 / T-P8-01）

推送是**可选**的系统通知通道。三态——**已配置 / 未配置 / 失败**——都不得影响核心消息入库、
消息同步（`GET /api/app/v1/sync`）与 WebSocket 投递。本文是该判据的落点说明与运维口径。

## 1. 配置（唯一两个变量，均已登记）

| 变量 | 含义 | 缺省 | 非法时 |
|---|---|---|---|
| `OCH_PUSH_ADAPTER`（CFG-45） | 推送适配器标识，取值必须在 `PushAdapterRegistry` 登记 | 空 = 未启用推送（合法降级） | 未登记标识 → **启动失败**并列出可用值，禁止改走未登记厂商 |
| `OCH_PUSH_CREDENTIAL_ENV`（CFG-46） | **凭证所在环境变量的名字**，不是凭证本身 | 空 = 未启用 | CFG-45 已启用而本项缺失、或所指变量不存在 / 为空 → 启动失败；CFG-45 空而本项非空 → 半配置同样启动失败 |

凭证只从环境变量读取，**不进数据根、不进备份、不进日志**（SEC-018）；`OCH_PUSH_CREDENTIAL_ENV`
的值（变量名）可进备份，凭证值不可。当前登记适配器只有 `simulated`（开发 / 验收用，确定性、
不发起外部调用）；接入 FCM 或国内厂商时在 `PushAdapterRegistry.ALL` 登记工厂即可，配置侧与
调用侧零改动。

## 2. 三态行为

| 状态 | 触发 | 行为 | 对核心消息同步 |
|---|---|---|---|
| **未配置** | CFG-45 / 46 为空 | `PushNotificationDispatcher.configured = false`；通知器 `notifyNewMessage` 立即返回，**不排队、不建线程、不查表** | 完全无影响；应用内提醒照常 |
| **已配置** | 适配器标识已登记且凭证变量存在 | 消息写事务**提交后**把通知排入有界队列，由独立守护线程投递；载荷只含 `message_id` / `conversation_id` 线索，**不含正文** | 无影响；投递在写路径之外 |
| **失败** | 适配器抛异常、返回 `Retryable` / `Rejected`、或队列饱和 | 异常在分发器内收敛为 `PushDispatchOutcome.Failed`；**不向上传播**；队列饱和按 `AbortPolicy` 丢弃并计数；不发明未登记的重试配置 | 无影响：消息已提交，同步与事件照常；只少一条系统通知 |

失败计数与告警口径：`MessagePushNotifier` 暴露 `deliveredCount` / `failedCount` / `droppedCount`
（只含计数，不含业务数据）；`toString()` 只输出状态、适配器标识与计数，不含凭证（凭证只保留
SHA-256 指纹前缀用于诊断）。

## 3. 隔离机制（为什么三态都影响不到核心路径）

1. `PushNotificationDispatcher.dispatch` **在签名上不抛出**，任何 `Throwable` 收敛为失败态；
2. `notifyNewMessage` 只在消息**写事务提交后**调用（`postCommit`），且非重放才触发；
3. 分派使用单线程守护线程 + 有界队列（1024），队列满即丢弃并计数，**绝不反压消息写路径**；
4. 通知器只依赖 SPI 类型，`adapters/push` 不反向依赖 `server/core`；未配置时零副作用；
5. 载荷不含消息正文，不写库、不发业务事件、不保存业务主数据（规格 637）。

## 4. 验收判据（可复跑）

| 用例 | 覆盖 |
|---|---|
| `PushAdapterTest` 7 项 | 注册表闭集 / 模拟适配器确定性且不泄露凭证 / 请求 `toString` 隐去载荷 / 未配置零副作用 / 已配置装配与投递 / 凭证缺失降解为未配置（不假装可用）/ 适配器异常隔离 |
| `OchRuntimeConfigTest`「push adapter configuration validates cfg 45 and cfg 46 pairing」 | 三态配置合法性、未登记标识、半配置与凭证缺失均启动失败 |
| `PushDegradationTest` 6 项 | 未配置 / 已配置 / 失败 / 队列饱和 / 幂等重放不重发 / **三态下 `GET /api/app/v1/sync` 均返回刚写入的消息**（AC-22 后半） |

`PushDegradationTest` 的三态用例走真实 HTTP 写路由（`POST /api/app/v1/messages`）与真实同步
拉取路由（`GET /api/app/v1/sync`），不是纯单元桩。

## 5. 明确边界（不冒充已实现）

- **真实厂商通道未接入**：只有 `simulated` 适配器登记；真实适配器是注册表扩展点，
  接入时需新增登记与其自身凭证变量，不改变本三态语义；
- **设备令牌登记面尚无契约路由**：首版不发明接口（D-A-088），适配器按接收账号自行解决投递目标；
- **Android 实机通知**随 T-P7-02 维持 B-002 缺席，AC 条文一字不改；
- 本任务**零新增路由 / 表 / 字段 / 事件 / 错误码 / `OCH_*` 变量**；三态为既有 CFG-45 / 46 的
  验收与隔离闭环。
