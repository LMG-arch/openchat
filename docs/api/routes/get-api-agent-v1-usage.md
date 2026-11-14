# 自身用量与审计查询（CT-21 / 规格 12.2 第 12 项）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 自身用量与审计查询 · `agentQueryUsage` |
| 2 | 一句话用途 | 查询自身接口调用、错误与必要审计（规格 12.2 第 12 项）：只读 api_request 审计行，只返回调用方本人账号的行（手册 2.13「审计查询只返回调用方有权查看的范围」） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001） |
| 4 | 路径与方法 | `GET /api/agent/v1/usage`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Bearer Agent 凭证，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`cursor`（可选，不透明游标，绑定 request_id 位点，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-42 回落 CFG-39，超 CFG-40 返回 OCH-1004）；未登记查询参数一律 OCH-1005（手册 2.6） |
| 7 | 响应字段 | `data.items`：`UsageRequestView`——`request_id`（UUID v7）/ `endpoint`（method + 真实调用面路径，如 `POST /api/agent/v1/messages`）/ `result`（`ok` 或 OCH- 登记错误码）/ `idempotency_key?` / `server_seq?`（本次写入全局序号，读路由与无写入调用省略）/ `occurred_at`；`meta`：`cursor`（回显）/ `has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；服务端按调用账号过滤审计行，无跨账号查询面；管理命令审计行（account_id 为空）不在本面出现；参数与凭证明细不回显（审计行只记字段名清单与 sha256 摘要，附录 F） |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标（手册 2.6）：按 request_id（UUID v7，字典序 = 时间单调序）升序，next_cursor 锚定本页最后一行 request_id；不漏项、不重复 |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（本接口为读路由，不经标准写管线，自身不产生审计行——查询面如实反映该口径） |
| 14 | 删除 / 撤回语义 | 不涉及（审计行只追加不修改，本面无删除入口） |
| 15 | 审计 | 口径即本接口语义：审计行覆盖到达认证之后的每个请求（成功记 ok，失败记 OCH- 码，D-A-026）；版本门 / 认证前请求无归属身份不写行（D-A-037） |
| 16 | 契约测试编号 | CT-21：只返回本人审计行、request_id 升序 keyset 分页、读路由不产生审计行；他人审计行不可见（AgentRoutesTest「usage query returns own audit rows ascending with keyset pagination」） |
| 17 | 兼容策略 | UsagePage / UsageRequestView 字段只增不改不删；result 取值随错误码字典 additive 扩展 |
| 18 | 对应 CLI 命令 | `usage query`（routes.allowlist cli 登记） |
