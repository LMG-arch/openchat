# openchat 已知问题清单

格式：问题 ID、发现阶段、影响任务、影响 AC、严重度、临时规避、计划解决版本、状态。未解决问题不得从清单中静默删除。

| ID | 发现阶段 | 影响任务 | 影响 AC | 严重度 | 描述 | 临时规避 | 计划解决版本 | 状态 |
|---|---|---|---|---|---|---|---|---|
| KI-001 | P0 | T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03 / T-P4-06 / T-P5-07 / T-P6-10 / T-P7-02 / T-P7-03 | 附录 G 相关 AC | 中 | Android SDK 缺失（详见 docs/blockers.md B-002），Android 模块无法构建；settings.gradle.kts 已条件包含 Android 模块，JVM 管线不受影响 | 进入首个 Android 任务前安装 cmdline-tools + SDK（不自行下载安装，待环境具备）；期间所有非 Android 任务照常推进 | P1 前（T-P1-09 开始时） | 未解决 |
| KI-002 | P1 | T-P5-03 / 多实例部署 | H11 / CFG-31 | 低 | `RateLimiter` 的固定窗口计数保存在进程内存（`ConcurrentHashMap`）：单实例部署完全满足 H11 与 CFG-31；一旦部署为多进程 / 多实例，各进程各持一份计数，实际总速率 = 实例数 × CFG-31 | 首版为单实例部署（规格首版范围无跨服联邦与多实例横向扩展要求），计数口径不受影响；多实例部署前须把计数外置（共享存储或网关层） | 多实例部署需求出现时随 T-P5-03 评估 | 未解决 |
| KI-003 | P2 | T-P2-09 / T-P2-10 | AC-03 / CT-15 | 低 | Webhook 投递状态事件发射面收窄后遗留：agent.webhook_status_changed 已随 T-P2-08 接线（dead / 手工补投转换同事务发射，同源豁免不经 Webhook 通道投递，D-A-051 / 055）；agent.offline / agent.recovered（Agent 在线状态事实）尚未发射——P2 无在线状态生产者任务，归属待有生产者的任务登记 | event_delivery 状态机与死信 / 补投可用；投递常态状态可经 event_delivery 查询路由（随 T-P2-09）获取 | T-P2-10（如 mock-agent 闭环需要）或后续在线状态任务 | 未解决 |
| KI-004 | P2 | T-P2-10 | AC-03 | 低 | Webhook 投递目标强制 https（D-A-050，规格 7.8）：T-P2-10 mock-agent 需提供 HTTPS 回调端点（自签证书需被服务端信任或走本地信任配置），HTTP 目标直接死信不可用 | mock-agent 实现时提供本地 HTTPS 端点；如验收环境无法满足，届时按裁决顺序评估本地回环豁免并登记新决策 | T-P2-10 | 未解决 |
| KI-005 | P2 | T-P2-09 | CT-15 | 低 | `openchatctl event subscribe` / `event replay`（FG-15 登记 CLI）未实现：订阅创建与手工补投目前为域层能力（AgentSubscriptionService / WebhookDeliveryService.requeue，测试覆盖），HTTP 路由与 CLI 注册随 T-P2-09 契约登记批次接入 | 域层判据已齐（补投只对死信、重置预算、主键去重）；CLI 白名单登记随路由批次 | T-P2-09 | 未解决 |
