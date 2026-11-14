# 服务器元信息与能力协商（FG-01 / CT-01）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 服务器元信息与能力协商 · `getServerMetadata` |
| 2 | 一句话用途 | 客户端与 Agent 在连接前获知服务器身份、版本、能力开关、自助注册政策、TLS 指纹与中继端点 |
| 3 | 前置条件 | 无（匿名可读）；服务器身份已初始化（M001 server_identity 单行，首次启动生成） |
| 4 | 路径与方法 | `GET /api/server/v1/metadata`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填，不一致 OCH-4003）；`X-Openchat-Request-Id`（可选，缺失服务端生成回填）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 无请求体 |
| 7 | 响应字段 | `data`：`ServerMetadata`——`server_id` / `display_name` / `base_url` / `cert_fingerprint` / `server_version` / `contract_version` / `federation{enabled, disabled_notice_enabled}` / `registration{self_enabled, method?, daily_quota_per_source?}` / `media{max_file_bytes, max_voice_seconds, storage_bytes_per_account}` / `transcription?{adapter}` / `push?{adapter}` / `relay?{relay_type, url}`；`meta`：`request_id` / `api_version` / `server_id`。可省略字段省略而不是填假值（手册 2.4） |
| 8 | 错误码 | OCH-4003（接口版本不兼容，409，不可重试）；OCH-7005（服务器身份不可用，503，不可重试） |
| 9 | 权限 | 无认证（auth: none）；不涉及账号类型；不返回账号列表、密钥或管理员信息 |
| 10 | 幂等 | 不适用（只读接口，无需幂等键） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 适用 OCH_LIMIT_REQUESTS_PER_MINUTE（CFG-31）资源保护骨架（限流中间件随 T-P1-08 接线）；接口超时 OCH_API_REQUEST_TIMEOUT_MS（CFG-15） |
| 13 | 事件副作用 | 能力变更产生 `server.capability_changed`、自助注册开关变更产生 `server.registration_switch_changed`（附录 D；投递通道随 T-P2-05+ 接线） |
| 14 | 删除 / 撤回语义 | 不涉及 |
| 15 | 审计 | 匿名读不写业务审计；HTTP 请求登记进 api_request（M003，随 T-P1-08 中间件接线） |
| 16 | 契约测试编号 | CT-01：元信息显式声明联邦未启用、字段可机读；守卫失效用例：版本头缺失 / 不一致返回 OCH-4003；身份未初始化返回平台错误 |
| 17 | 兼容策略 | 响应字段只增不改不删；`federation.enabled` 首版恒 false，未来联邦为 additive + 行为变更，需契约版本评审 |
| 18 | 对应 CLI 命令 | `openchatctl server info --server <url>`（完整元信息，`--json` 输出原始封装）；`openchatctl server health --server <url>`（存活与身份自检） |
