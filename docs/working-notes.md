# working-notes（跨轮上下文，每轮开工第一件事读本文件）

> 纪律：接手任务后立即把「任务编号 / 设计决策 / 已确认的契约与配置项 / 已完成步骤 / 下一步」写进本文件并立即提交；禁止连续多轮只读探索不写盘。

## 当前轮（2026-11-16 第 N+2 轮）

### 轮首状态
- 完成到：T-P5-08（推送适配器 SPI / 三态降级 / postCommit 触发，已合入 develop，bf91ff1）
- 前序门禁：P0 / P1 / P2 / P3 / P4 五份阶段门禁记录齐备（P4 为 45ac982 补记）
- 下一任务：**T-P5-09 安全测试集**（P5 第 9 个任务，T-P5-07 维持 B-002 阻塞）
- 分支：`feature/T-P5-09-security-tests`（已存在，clean）

### T-P5-09 任务口径

计划书 7.6：安全测试：水平越权、伪造作者、重放、凭证吊销、日志泄漏｜依赖 T-P5-01｜产物「安全测试集」｜DoD「SEC-001—023 逐项有断言」。
计划书 9.1 测试层落位：安全测试 → `tests/security/`（触发时机 P1 / P5 / P8）。
规格 14 节：SEC-001—023 共 23 条（凭证分离 / 传输加密 / 事件签名防重放 / 媒体鉴权 / 服务端重校验 / 频率限制 / 账号类型标识 / 治理 / 日志脱敏 / 隐私分类 / 数据隔离 / 越权测试 / 凭证绑定 / 自助注册风控 / 换服数据接收方 / 推送凭证 / 凭证泄露 / 注销 / 举报屏蔽封禁 / 阈值一致 / 标识不改变能力）。

### 设计决策（先落盘再动手，D-A-089 起登记）

1. **D-A-089 双层落位**：行为断言写 Kotlin JUnit（`server/jvm/.../SecurityTest.kt` + `server/core/.../SecurityDomainTest.kt`），与既有任务一致走真实 SQLite / 真实 HTTP 路由 / 真实 WS；**可追溯性守卫**写 `tests/security/test_sec_coverage.py`（按计划书 9.1 落位），机械化校验 SEC-001—023 逐条在 `docs/security/sec-coverage.md` 有映射，且每条引用的测试类 / 用例名在仓库中真实存在（防「凑字面通过」）。
2. **D-A-090 每条 SEC 只能二选一**：① 有效断言（引用真实存在的测试文件 + 用例名）；② 显式「外部依赖缺席」登记（Android 客户端 B-002 / 法务文档 T-P8-06 / 治理模块 T-P6-09），守卫要求这类行必须点名下游 T 编号，且不得写成「通过」。禁止出现「待补」空白行。
3. **D-A-091 服务端面缺口补实现还是补断言**：只补**断言**，不新增功能；若某条 SEC 的服务端行为在既有冻结契约内已存在，则直接断言；若不存在且属其它任务范围（举报 / 注销 / 年龄政策），如实登记缺席并点名任务，绝不用「放过」代替断言。
4. **D-A-092 账密尝试频率（SEC-007 子项）**：登录路由未登记（B-003 口径），凭证尝试频率在服务端以标准写管线 CFG-31 与 WS / 补拉 CFG-19 / 媒体 CFG-11 面断言；登录入口频率随登录路由契约登记批次（首个依赖任务）在同批断言，本任务不发明未登记路由。

### 已完成步骤
1. [x] 读进度表 / working-notes / 计划书 7.6·8·9.1 / 规格 14 节 SEC 原文 / 既有测试与基础设施勘察
2. [x] 落盘本笔记 + 建分支提交
3. [ ] 写 `SecurityTest.kt`（HTTP 全链路行为断言）+ 必要的 `SecurityDomainTest.kt`
4. [ ] 写 `docs/security/sec-coverage.md` 映射表 + `tests/security/test_sec_coverage.py` 机械化守卫
5. [ ] 全模块测试 + `dev check` 13 阶段全绿 → 提交 → 合回 develop → 进度表 / decisions / 门禁更新

### SEC → 测试落位（本轮既定方案，不再重新推演）

| SEC | 落位 |
|---|---|
| 001 | SecurityTest：设备令牌打 Agent 面 OCH-2001 / Agent 令牌打 App 面 OCH-2001 |
| 002 | SecurityTest 服务端面：签发后令牌不可回读（`AgentCredential` 无 token 字段）；APK 侧缺席 → T-P1-09（B-002） |
| 003 | SecurityTest：Webhook 目标非 https 拒绝 + mock-agent 真实 TLS 闭环（MockAgentLoopE2ETest）；本地安全存储缺席 → T-P1-09 |
| 004 | SecurityDomainTest：WebhookSignature 篡改 / 超窗 / 坏格式全 false |
| 005 | SecurityTest：媒体非所有者读 OCH-3001 同形 |
| 006 | SecurityTest：未知字段 OCH-1001 + 客户端自报 source/作者被服务端覆盖 |
| 007 | SecurityTest：CFG-31 速率 429 + 补拉超限 OCH-5005 |
| 008 | SecurityTest：actor_type 可见 + 提权到 ADMIN 拒绝 + 不改变接口能力 |
| 009 | SecurityTest：屏蔽 / 吊销机制断言；举报与处置 → T-P6-09 登记缺席 |
| 010 | SecurityTest：审计 params 不含正文 + PushDeliveryRequest.toString 不含载荷 |
| 011 | 保存与第三方政策正文 → T-P8-06 登记缺席；`contracts/privacy.yaml` 七类分类由守卫校验 |
| 012 | SecurityTest：读无关会话 OCH-3001 + 精确 ID 发现不可枚举 |
| 013 | 目标年龄 / 敏感内容 / 上架合规 → T-P8-06 登记缺席（代码面无可断言对象） |
| 014 | SecurityTest：水平越权 + 伪造作者（SecurityTest）+ PermissionMatrixTest 既有 |
| 015 | SecurityTest：凭证—账号绑定每次写校验（他人消息撤回 OCH-3001） |
| 016 | SecurityTest：注册风控四道闸（配额 / 速率 / 邀请原子消费 / 审计） |
| 017 | SecurityTest：跨服 OCH-3003 + 元信息不含凭证 |
| 018 | SecurityTest：CFG-45 未登记适配器拒绝 + 示例配置零凭证 |
| 019 | SecurityTest：一键停用 / 最近使用 / 审计行 |
| 020 | SecurityTest：注销冷却 + 幂等二次确认 + 全凭证吊销；平台不自动注销 |
| 021 | SecurityTest：屏蔽双向 + 管理员不得冒充（提权拒绝） |
| 022 | SecurityTest：真人与 AI 阈值一致（同一 RateLimiter 判定） |
| 023 | SecurityTest：账号类型不参与能力判定（同一路由同一结果） |

### 下一步
写 `SecurityTest.kt`（骨架可编译优先）→ `SecurityDomainTest.kt` → `docs/security/sec-coverage.md` → `tests/security/test_sec_coverage.py`。
