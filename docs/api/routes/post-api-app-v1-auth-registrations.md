# 真人注册（FG-02 / CT-02）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 真人注册 · `registerHumanAccount` |
| 2 | 一句话用途 | 创建真人账号并建立用户名口令凭据；与 Agent 自助注册共用同一账号创建领域路径（FR-ACC-005 / AC-19） |
| 3 | 前置条件 | 无需认证（匿名入口）；`X-Openchat-Idempotency-Key` 必填（缺失 OCH-1002）；display_name 非空、用户名未被占用 |
| 4 | 路径与方法 | `POST /api/app/v1/auth/registrations`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；Authorization 不需要（匿名入口） |
| 6 | 请求字段 | body：`display_name`（必填）、`username`（必填）、`password`（必填，强哈希 CFG-06）、`device_id`（可选；给出则同批签发设备会话） |
| 7 | 响应字段 | `data`：`AccountRegistrationView`——account_id / actor_type / register_channel / display_name / created_at，可选 `device_session`（会话 ID + 访问 / 刷新令牌 + 到期时刻，明文只此一次） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1007（字段值越界，422）；OCH-4001（用户名已占用，409）；OCH-4003（版本门，409）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: none（匿名入口）。创建出的账号不含任何管理员能力（H08）；source 由服务端按入口推导为 app，不信任客户端自报 |
| 10 | 幂等 | 幂等键必填；同键同参重放返回首次结果；同键异参 OCH-4001。用户名唯一性由 password_credential 唯一索引兜底 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 匿名入口不进速率写管线，但受 CFG-28 注册速率与 CFG-27 配额约束（Agent 通道）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无新增事件（`account.registered` 已在册，由注册域发射） |
| 14 | 删除 / 撤回语义 | 不适用（创建语义，无删除 / 撤回） |
| 15 | 审计 | 审计不缺席（D-A-125）：成功与失败各写一行 api_request，参数清单只记字段名，不记口令明文（SEC-010） |
| 16 | 契约测试编号 | CT-02 / AC-19：`P6TestSuiteTest`（双通道共用创建路径 + 响应共同字段集相等 + 风控无分档）、`AgentSelfRegistrationE2ETest`（真实 TCP 链路起点） |
| 17 | 兼容策略 | AccountRegistrationView 字段只增不改不删；可选槽 device_session / credential 按通道各占其一 |
| 18 | 对应 CLI 命令 | auth register（routes.allowlist cli 登记） |
