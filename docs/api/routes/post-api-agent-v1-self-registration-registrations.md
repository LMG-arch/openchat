# Agent 自助注册（FG-03 / CT-03 / AC-19 / AC-34）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | Agent 自助注册 · `registerAgentSelfAccount` |
| 2 | 一句话用途 | 自助创建 Agent 账号并立即签发首份凭证；四道风控闸 + 邀请原子消费；与真人注册共用同一账号创建路径 |
| 3 | 前置条件 | 无需认证（匿名入口）；`X-Openchat-Idempotency-Key` 必填；CFG-25 自助开关开启；CFG-26 验证方式为 invite_code |
| 4 | 路径与方法 | `POST /api/agent/v1/self-registration/registrations`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`source_identifier`（必填，风控与审计主体）、`invite_code`（必填，CFG-26）、`display_name`（必填） |
| 7 | 响应字段 | `data`：`AccountRegistrationView`——account_id / actor_type / register_channel / display_name / created_at，可选 `credential`（credential_id + token + expires_at，明文只此一次） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1007（字段值越界，422）；OCH-2005（邀请码无效 / 已用尽 / 过期，原子消费失败）；OCH-3005（CFG-25 关闭或来源封禁）；OCH-4003（版本门，409）；OCH-5001（CFG-28 速率，429，含被拒尝试计数）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: none（匿名入口）。自助注册绝不下发管理员权限（H08）：凭证权限集由服务端固定清单决定，管理员能力结构性不可达 |
| 10 | 幂等 | 幂等键必填；同键重放返回首次结果。来源级速率与每日配额按 CFG-28 / CFG-27 计数，超限 fail closed |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 四道风控闸顺序 fail closed：CFG-25 开关 → 输入校验 → 来源封禁 → CFG-28 速率 → CFG-27 每日配额 → 邀请原子消费；接口超时 CFG-15 |
| 13 | 事件副作用 | 无新增事件（`account.registered` 已在册）；self_registration 表 accepted / rejected 全量留痕（SEC-016） |
| 14 | 删除 / 撤回语义 | 不适用 |
| 15 | 审计 | 审计不缺席（D-A-125）：成功记 account_id + credential_id，失败记错误码；参数清单只记字段名（不含邀请码明文） |
| 16 | 契约测试编号 | CT-03 / AC-19 / AC-34：`P6TestSuiteTest`（双通道等价 + 风控 fail closed + 无分档）、`AgentSelfRegistrationE2ETest`（自助注册作为 E2E 链路起点，凭证明文驱动后续全部调用） |
| 17 | 兼容策略 | AccountRegistrationView 字段只增不改不删；风控阈值全部来自部署配置，代码不设兜底值 |
| 18 | 对应 CLI 命令 | agent register（routes.allowlist cli 登记） |
