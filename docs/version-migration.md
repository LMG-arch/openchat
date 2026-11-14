# 版本迁移指南：兼容策略、升级义务与双跑流程（T-P5-05，规格 12.4 契约信息补齐）

本文件面向客户端与 Agent 开发者说明 openchat 的版本与兼容规则；规范原文见
手册 2.14（兼容与版本演进）与规格附录 D（事件兼容）。契约当前版本 **0.1.0**
（`contracts/version.yaml`），事件信封契约版本 **1**。

## 1. 版本在哪里、如何协商

- **主版本写在路径中**（`/api/app/v1`），禁止用请求头或查询参数选主版本。
- 全部接口同时携带 `X-Openchat-Api-Version` 头（值与路径主版本一致，如 `v1`）。
  不一致、缺失语义按错误处理：声明版本不受支持返回 **OCH-4003（409，不可重试）**，
  服务端拒绝新操作，不静默丢失（AC-15 接收侧旧读取面验收见 T-P5-02）。
- 事件信封版本独立演进（`event_contract_version: 1`）：信封字段集是闭集，
  载荷开式演进（第 4 节）。
- 契约版本、语义化 tag、`contracts/CHANGELOG.md`、`contracts/compat.baseline.json`
  四者对齐（R72）；每条契约变更登记 CHG-xxx 记录（手册 3.5），无登记差异判定
  CK-12 失败。

## 2. 什么变更不破坏兼容（同版本 additive 发布）

| 变更类型 | 处理方式 |
|---|---|
| 新增可选响应字段 | 同版本发布，登记 CHANGELOG；契约测试验证旧读取面无损解码（AC-15） |
| 新增可选事件载荷字段 | 同版本发布（附录 D）；消费方必须忽略未知字段 |
| 新增可选请求参数 | 同版本发布，必须给默认值并登记 |
| 新增路由 / 事件类型 / 错误码 | 先登记 `contracts/`（CK-04 / CK-10）再实现；白名单外一律不实现 |

历史佐证：契约 0.1.0 至今全部变更（CHG-001—014）均为 additive，未升主版本；
`contract diff`（CK-12）对 `compat.baseline.json` 快照逐项比对，additive 之外
的差异一律拦截。

## 3. 什么变更属破坏性（升主版本并双跑）

| 变更类型 | 处理方式 |
|---|---|
| 新增必填请求字段 | 升主版本 v2，双跑期同时支持 v1 / v2 |
| 删除 / 改名 / 改类型 / 改语义字段 | 同上 |
| 收紧权限、改变错误码、改变事件类型或序号语义 | 同上 |
| 改变幂等、分页、撤回 / 删除语义 | 同上 |
| 删除 / 改名路径、枚举值、错误码 | 升主版本；旧码保留映射至少一个双跑期 |

双跑期纪律（R15 / 手册 2.14）：新主版本上线后旧版本继续服务一个双跑期，
期间新版本只允许 additive 自增；双跑结束由生成器更新兼容基线
（`openchatctl contract diff` → 更新 `compat.baseline.json`），禁止人工编辑基线。
首版（0.1.0）尚未发生破坏性变更，尚无 v2；本节是未来演进时对调用方的承诺。

## 4. 事件载荷兼容（附录 D）

- 信封 14 字段为闭集，不增不删不改语义。
- 载荷为**开式结构**：任何任务可以 additive 注入新的可选字段（含未来事件类型
  复用统一信封）；两代读取面解码结果一致由契约测试守卫（T-P5-02
  VersionCompatibilityTest：旧 Agent 13 必填信封解码 + additive 注入两代一致）。
- **未知事件类型安全降级**：消费方遇到未登记的 event_type 应安全忽略（如
  poll 后跳过），不得崩溃；mock-agent 的 Decision.Ignore 是参考实现。
- 事件重放 / 补拉按 server_cursor 对齐，老游标依然有效（游标绑定单调序号）。

## 5. 调用方升级义务（旧客户端 / 旧 Agent 必须做到）

1. **忽略未知响应字段与事件载荷字段**（AC-15 硬义务；`OpenchatJson`
   ignoreUnknownKeys 强制开启，手册 2.9）。
2. 只依赖契约 required 字段集渲染，不得假设可选字段存在（T-P5-02 冻结的旧读取面
   = 仅契约 required 集，D-A-080 保守下界）。
3. 版本头随路径走：升级到 v2 时同步改路径与 `X-Openchat-Api-Version`；
   收到 OCH-4003 表示版本不匹配，停止重试并升级（不可重试）。
4. 错误处理只按 `code` 分支，不解析 message 文案（message 可本地化）；
   `retryable=true` 才重试并按 CFG-35 建议退避。
5. 分页只用 `meta.next_cursor` 游标，不缓存游标格式（不透明游标）。

## 6. 已废弃名称（不得沿用）

| 已废弃 | 替代 |
|---|---|
| `PAGINATION_DEFAULT_LIMIT`（无前缀） | `OCH_PAGINATION_DEFAULT_LIMIT`（CFG-39） |
| `PAGINATION_MAX_LIMIT`（无前缀） | `OCH_PAGINATION_MAX_LIMIT`（CFG-40） |
| `IDEMPOTENCY_RESULT_TTL_SECONDS`（无前缀） | `OCH_IDEMPOTENCY_RESULT_TTL_SECONDS`（CFG-41） |

规格 0.2 裁决：运行时配置统一 `OCH_` 前缀；`docs check`（DQ-12）守卫示例文件
不出现旧名。

## 7. 服务器运维升级检查单

1. `openchatctl dev check` 13 阶段全绿（含 CK-12 契约 diff、CK-13 脱密）。
2. 迁移版本表 M001—Mxxx 连续且哈希核对（`openchatctl dev trace` 可回溯）；
   迁移失败启动失败并保留原库（OCH-7002，禁止半迁移服务）。
3. 全量备份（`OCH_DATA_DIR` 单根；备份输出目录在根之外）后再升级。
4. 升级后 `GET /api/server/v1/metadata` 的 `contract_version` 与客户端预期比对。
5. 契约变更涉及新路由 / 事件时，逐份核对 `contracts/CHANGELOG.md` 的
   CHG 条目与本文第 2 / 3 节归类。
