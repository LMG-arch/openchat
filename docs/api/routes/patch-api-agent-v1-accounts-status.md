# 变更自身在线状态（Agent 入口，FG-05 / CT-21）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 变更自身在线状态（Agent 入口，FG-05 / CT-21） · `updateAccountStatusAgent` |
| 2 | 一句话用途 | 切换调用者自身的在线 / 离线 / 隐身状态，并发射状态变更事件（FR-STS-001 / 002） |
| 3 | 前置条件 | 已认证；目标状态必须是 online / offline / invisible（注销中由注销状态机驱动 T-P6-07） |
| 4 | 路径与方法 | `PATCH /api/agent/v1/accounts/status`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`UpdateAccountStatusRequest`——status（必填，封闭清单 online·offline·invisible） |
| 7 | 响应字段 | `data`：`AccountStatusView`——account_id / status / visible / source / changed_at |
| 8 | 错误码 | OCH-1001（缺必填）；OCH-1007（未登记取值，422）；OCH-1002（缺幂等键，400）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 写路由必须携带幂等键；同键重放返回首次结果，不重复发事件 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线限流（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 `account.status_changed`（既有登记类型，接收面 = 账号自身，载荷 status / visible / source / changed_at） |
| 14 | 删除 / 撤回语义 | 不适用（状态变更不删除任何数据；FR-STS-002 逐表零删除由测试断言） |
| 15 | 审计 | 经标准写管线写 api_request 审计行（source 与凭证 ID 全量记录；CFG-34 关闭只影响展示） |
| 16 | 契约测试编号 | （能力对等 R06 / 手册 2.12 / CT-21） / CT-05：`AccountStatusTest`（Agent 面写状态生效且 source=agent，账号类型不改变能力 SEC-023）；路由实现 `server/jvm/.../AccountStatusRoutes.kt` |
| 17 | 兼容策略 | UpdateAccountStatusRequest 字段只增不改不删；PresenceUpdateState 三态封闭清单不扩（deactivating 永不经本接口） |
| 18 | 对应 CLI 命令 | `account status`（routes.allowlist cli 登记） |
