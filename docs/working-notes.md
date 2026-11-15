# working-notes（跨轮上下文，每轮开工第一件事读本文件）

> 纪律：接手任务后立即把「任务编号 / 设计决策 / 已确认的契约与配置项 / 已完成步骤 / 下一步」写进本文件并立即提交；禁止连续多轮只读探索不写盘。

## 当前轮（2026-11-16 第 N+1 轮）

### 轮首状态
- 完成到：T-P5-06（合入 develop）+ P4 阶段门禁补记（commit 45ac982）
- 下一任务：T-P5-07 阻塞（B-002 Android SDK）→ 本轮做 **T-P5-08**（推送适配器接口与未配置降级）
- 分支：`feature/T-P5-08-push-adapter`（已存在，clean）

### T-P5-08 设计决策（先落盘再动手）

任务（计划书 7.6）：推送适配器接口与未配置降级（不接真实厂商凭证）｜产物 `adapters/push/`｜DoD「未配置时核心聊天正常」。

规格依据：
- 规格 C26 / 1338 行：系统通知采用可插拔推送适配器，未配置 FCM 或厂商通道时保留应用内提醒、不影响核心聊天；
- CFG-45 `OCH_PUSH_ADAPTER`：空值 = 合法降级；填未登记标识 = 启动失败并列出可用值，禁止偷偷改走其他厂商；
- CFG-46 `OCH_PUSH_CREDENTIAL_ENV`：只存**环境变量名**不存值；CFG-45 启用而本项缺失、或所指环境变量不存在时启动失败；
- 规格 637 行 / 附录 B push-adapter 行：不保存业务主数据，未配置推送不影响聊天；SEC-018：密钥只由管理员配置，日志与示例不得含真实凭证；1137/1117 行：已配置 / 未配置 / 失败三态均不得影响核心消息同步。

决定（D-A-085 起登记；D-A-084 已被 P4 门禁补记占用，见 decisions-auto）：
1. **D-A-085 SPI 与注册表**：`adapters/push` 内 `PushAdapter`（id + 纯输入输出 `deliver(PushDeliveryRequest): PushDeliveryResult`）+ `PushAdapterRegistry` 封闭白名单（先例 D-A-064 media-asr）。已登记标识仅 `simulated`（确定性本地实现，供验收与开发；不发起任何外部调用、不需要真实厂商凭证）。未登记标识启动期失败并列出可用值。
2. **D-A-086 降级三态显式化**：`PushNotificationDispatcher` 持有 `PushAdapter?`——`null` → `NotConfigured`（纯 no-op，不抛异常、不写业务数据）；已配置 → 调适配器，适配器异常 / 超时 / 不可重试一律收敛为 `Failed(retryable, reason)` 并**绝不向上抛**（规格 1937 行：推送失败不得阻塞消息入库或事件投递）。装配期以 CFG-46 指向的环境变量取值构造适配器，值不入 config / 日志 / 元信息。
3. **D-A-088 触发点与诚实接线边界**：推送**下发目标**（设备令牌登记面）尚无契约登记路由（routes.allowlist 内无 push/device-token 路径），本任务不发明接口、不伪造下发链路——只交付 SPI + 注册表 + 降级 + 失败隔离 + 启动期装配（`server/jvm` 装配 `PushNotificationDispatcher` 并在启动日志写明「已配置 / 未配置」），实际「消息 → 推送」触发接线随 T-P8-01（其判据为三态不影响核心消息同步）。
4. **D-A-087 配置校验**：`OchRuntimeConfig` 增 `pushCredentialEnvName`（只有变量名）；CFG-45 非空时 CFG-46 必填且所指环境变量必须存在（缺失即启动失败）；CFG-45 未登记即启动失败并列出 `PushAdapterRegistry.ALL` 可用值；两者皆空 = 合法降级（`pushAdapter = null`）。元信息 `push` 段维持「未配置省略字段，不填假值」。

已完成步骤：
1. [x] 契约与配置面勘察（CFG-45/46 原文、元信息 push 段、routes.allowlist 无推送路由、adapters/push 空壳模块已 include）
2. [x] 写 `adapters/push/src/main/kotlin/openchat/adapters/push/PushAdapter.kt`（SPI + 注册表 + 分发器 + 模拟适配器）
3. [x] `OchRuntimeConfig` CFG-45/46 校验 + `OchRuntimeConfigTest` 追加用例
4. [x] `server/jvm` Main 装配 + 启动日志 + MessagePushNotifier（postCommit 钩子）；`PushDegradationTest`
5. [ ] `dev check` 13 阶段全绿 + 进度表/decisions 更新 + 合回 develop

实现已提交于 ede8ba4（尚未合入 develop）。下一步：第 5 步验证与收尾。
