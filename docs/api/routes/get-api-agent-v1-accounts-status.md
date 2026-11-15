# 读取自身在线状态（Agent 入口，FG-05 / CT-21）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 读取自身在线状态（Agent 入口，FG-05 / CT-21） · `getAccountStatusAgent` |
| 2 | 一句话用途 | 读取调用者自身的在线状态与对外可见性派生（FR-STS-001 / 002） |
| 3 | 前置条件 | 已认证；无路径参数（只能读自身状态，不存在他人状态入口，SEC-012） |
| 4 | 路径与方法 | `GET /api/agent/v1/accounts/status`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无（读路由；查询参数白名单为空，携带任何查询参数 OCH-1005） |
| 7 | 响应字段 | `data`：`AccountStatusView`——account_id / status（online·offline·invisible·deactivating）/ visible / source / changed_at |
| 8 | 错误码 | OCH-1005（查询参数未登记）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 不适用（状态查询不改数据） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | （能力对等 R06 / 手册 2.12 / CT-21） / CT-05：`AccountStatusTest`（App 面与 Agent 面 data 逐字段一致）；路由实现 `server/jvm/.../AccountStatusRoutes.kt`（与 App 面同一实现） |
| 17 | 兼容策略 | AccountStatusView 字段只增不改不删；PresenceState 四态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `account status`（routes.allowlist cli 登记） |
