# 消息搜索：Agent 入口（FG-09 / CT-09）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 消息搜索（Agent 入口） · `agentSearchMessages` |
| 2 | 一句话用途 | 在绑定账号已加入的全部会话内按关键字搜索文字消息，结果按会话隔离，排除已撤回与自己已删除的消息，keyset 游标分页（FR-MSG-015）；与 App 入口同一领域服务同一判据（R06 / CT-21） |
| 3 | 前置条件 | 已认证且凭证为 Agent 凭证（设备会话 OCH-2001）；搜索范围由服务端按账号归属推导（direct 会话参与方） |
| 4 | 路径与方法 | `GET /api/agent/v1/messages/search`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，Bearer Agent 凭证，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`q`（必填，非空白 OCH-1001，≤ 4000 字符 OCH-1007；通配符按字面量匹配）；`cursor`（可选，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-44 回落 CFG-39，超 CFG-40 返回 OCH-1004）；未登记查询参数一律 OCH-1005 |
| 7 | 响应字段 | `data.items`：`MessageView` 数组（撤回 / 引用降级视角与历史读取同口径合成）；`meta`：`cursor`（回显）/ `has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1001（q 缺失 / 空白）；OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-1007（q 超限）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；只返回绑定账号已加入会话内的文字消息；已撤回消息不出现在结果中；该账号已仅自己删除的消息不出现 |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标（手册 2.6）：按 server_seq 倒序，next_cursor 锚定本页最后一条的 server_seq；不漏项、不重复 |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（只读；结果即时反映当前撤回 / 删除标记状态） |
| 14 | 删除 / 撤回语义 | 已撤回消息排除在结果外（不返回占位行）；引用消息 quote_summary 按读者降级 |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-09 / CT-21：Agent 面关键字命中且仅限本人会话（AgentRoutesTest「agent recall self delete search and read position work on agent surface」搜索段）；撤回 / 自删排除与 App 同一实现 |
| 17 | 兼容策略 | 与 App 入口共用 SearchPage / MessageView，字段只增不改不删；转写文本纳入搜索随 P3 additive |
| 18 | 对应 CLI 命令 | `message search`（routes.allowlist cli 登记） |
