# openchat 已知问题清单

格式：问题 ID、发现阶段、影响任务、影响 AC、严重度、临时规避、计划解决版本、状态。未解决问题不得从清单中静默删除。

| ID | 发现阶段 | 影响任务 | 影响 AC | 严重度 | 描述 | 临时规避 | 计划解决版本 | 状态 |
|---|---|---|---|---|---|---|---|---|
| KI-001 | P0 | T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03 / T-P4-06 / T-P5-07 / T-P6-10 / T-P7-02 / T-P7-03 | 附录 G 相关 AC | 中 | Android SDK 缺失（详见 docs/blockers.md B-002），Android 模块无法构建；settings.gradle.kts 已条件包含 Android 模块，JVM 管线不受影响 | 进入首个 Android 任务前安装 cmdline-tools + SDK（不自行下载安装，待环境具备）；期间所有非 Android 任务照常推进 | P1 前（T-P1-09 开始时） | 未解决 |
| KI-002 | P1 | T-P5-03 / 多实例部署 | H11 / CFG-31 | 低 | `RateLimiter` 的固定窗口计数保存在进程内存（`ConcurrentHashMap`）：单实例部署完全满足 H11 与 CFG-31；一旦部署为多进程 / 多实例，各进程各持一份计数，实际总速率 = 实例数 × CFG-31 | 首版为单实例部署（规格首版范围无跨服联邦与多实例横向扩展要求），计数口径不受影响；多实例部署前须把计数外置（共享存储或网关层） | 多实例部署需求出现时随 T-P5-03 评估 | 未解决 |
| KI-003 | P2 | T-P2-09 / T-P2-10 | AC-03 / CT-15 | 低 | Webhook 投递状态事件发射面收窄后遗留：agent.webhook_status_changed 已随 T-P2-08 接线（dead / 手工补投转换同事务发射，同源豁免不经 Webhook 通道投递，D-A-051 / 055）；agent.offline / agent.recovered（Agent 在线状态事实）尚未发射——P2 无在线状态生产者任务，归属待有生产者的任务登记 | event_delivery 状态机与死信 / 补投可用；投递常态状态可经 event_delivery 查询路由（随 T-P2-09）获取 | T-P2-10（如 mock-agent 闭环需要）或后续在线状态任务 | 未解决 |
| KI-004 | P2 | T-P2-10 | AC-03 | 低 | Webhook 投递目标强制 https（D-A-050，规格 7.8）：T-P2-10 mock-agent 需提供 HTTPS 回调端点（自签证书需被服务端信任或走本地信任配置），HTTP 目标直接死信不可用 | mock-agent 实现时提供本地 HTTPS 端点；如验收环境无法满足，届时按裁决顺序评估本地回环豁免并登记新决策 | T-P2-10 | 未解决 |
| KI-005 | P2 | T-P2-09 | CT-15 | 低 | `openchatctl event subscribe` / `event replay`（FG-15 登记 CLI）HTTP 路由面已随 T-P2-09 接线（13 条 /api/agent/v1 路由契约登记 CHG-008，AgentRoutesTest 覆盖）；openchatctl 业务命令（conversation / message / event / usage 各命令）尚未进入命令注册表——业务 CLI 实现不在 80 任务清单任何 P2 任务 DoD 内，按 T-P0-06「命令注册表 = 已登记命令真实实现」纪律不注册桩命令，业务命令随首个需要 CLI 验收面的任务批次实现 | 域层与 HTTP 路由判据已齐（订阅创建 https 强制 / 补投只对死信 / 投递查询 keyset 分页，AgentRoutesTest 6 项覆盖）；routes.allowlist cli 列已登记命令名映射（白名单口径就绪） | 首个需要 CLI 业务命令的任务（如 mock-agent 闭环或验收批次） | 未解决 |
| KI-006 | P2 | T-P2-10 | AC-03 | 低 | T-P2-09 测试收尾发现的既有缺陷登记：`UuidV7.generate()` 同一毫秒内不保证字典序单调（rand_b 由计数器与安全随机异或构成，同毫秒两次生成字典序随机）——对生产无影响（分页 / 排序只要求稳定全序，字典序仍是合法稳定序），但任何依赖「连续两次 generate() 字典序 = 生成序」的测试断言都是不稳定断言；同类定时炸弹 T-P2-08 修复一处（ConversationMessageDomainServiceTest t0），本任务修复两处（AppRoutesTest outsider 设备令牌 t0 签发过期 401 击穿、WriteInfrastructureTest 审计分页用例改确定性有序 ID） | 新写测试不得假设同毫秒 UUID 字典序单调；需要有序 ID 的用例用确定性合法 UUID v7 字面量 | 无（纪律登记，无生产代码改动） | 已登记纪律 |
