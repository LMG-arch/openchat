# 消息搜索（FG-09 / CT-09 / FR-MSG-015）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 消息搜索 · `searchMessages` |
| 2 | 一句话用途 | 在当前账号已加入的全部会话内按关键字搜索文字消息，结果按会话隔离、排除已撤回与自己已删除的消息，keyset 游标分页（FR-MSG-015） |
| 3 | 前置条件 | 已认证；搜索范围由服务端按账号归属推导（direct 会话参与方），无跨账号数据面 |
| 4 | 路径与方法 | `GET /api/app/v1/messages/search`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`Authorization`（必填，OCH-2001—2004）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 查询参数：`q`（必填，搜索关键字，非空白 OCH-1001，≤ 4000 字符 OCH-1007；通配符按字面量匹配，不注入通配语义）；`cursor`（可选，畸形 / 伪造 OCH-4004）；`limit`（可选，缺省 CFG-44 回落 CFG-39，超 CFG-40 返回 OCH-1004）；未登记查询参数一律 OCH-1005 |
| 7 | 响应字段 | `data.items`：`MessageView` 数组（撤回 / 引用降级视角与历史读取同口径合成：status=recalled 时 content 恒「已撤回」，quote_summary 按读者降级）；`meta`：`cursor`（回显起始游标）/ `has_more` / `next_cursor` |
| 8 | 错误码 | OCH-1001（q 缺失 / 空白）；OCH-1004（limit 超限）；OCH-1005（过滤参数未登记）；OCH-1007（q 超限）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标无效 / 伪造）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；只返回调用账号已加入会话内的文字消息；已撤回消息不出现在结果中（原文不再下发）；调用账号已仅自己删除的消息不出现 |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | keyset 游标（手册 2.6）：按 server_seq 倒序，next_cursor 锚定本页最后一条的 server_seq；不漏项、不重复 |
| 12 | 限流与超时 | 读接口暂未挂请求速率中间件（随 T-P5-03 评估）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（只读；结果即时反映当前撤回 / 删除标记状态） |
| 14 | 删除 / 撤回语义 | 已撤回消息排除在结果之外（不返回占位行）；引用消息的 quote_summary 按读者降级（原消息已撤回 →「已撤回」，已被读者删除 →「已删除」，其余回放发送时快照） |
| 15 | 审计 | 读操作不属手册 2.13 业务审计对象 |
| 16 | 契约测试编号 | CT-09：关键字子串命中且仅限本人会话；撤回 / 自删消息被排除；分页游标续拉不漏项不重复；守卫失效用例：q 缺失 OCH-1001、伪造游标 OCH-4004（AppRoutesTest / MessageLifecycleDomainServiceTest） |
| 17 | 兼容策略 | SearchPage / MessageView 字段只增不改不删；媒体 / 语音转写文本纳入搜索随 P3 additive 扩展 |
| 18 | 对应 CLI 命令 | `message search`（routes.allowlist cli 登记） |
