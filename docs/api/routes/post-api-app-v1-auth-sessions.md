# 真人登录（FG-02 / CT-02）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 真人登录 · `createHumanSession` |
| 2 | 一句话用途 | 校验用户名口令并签发设备会话（多设备并存、令牌一次一换、已注销账号拒绝） |
| 3 | 前置条件 | 无需认证（匿名入口）；`X-Openchat-Idempotency-Key` 必填；账号未注销、凭证未停用 |
| 4 | 路径与方法 | `POST /api/app/v1/auth/sessions`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`username`（必填）、`password`（必填）、`device_id`（必填，设备标识） |
| 7 | 响应字段 | `data`：`HumanLoginView`——account_id / session_id / access_token / refresh_token / expires_at（明文只此一次） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1007（字段值越界，422）；OCH-2001（口令错误 / 账号不存在同形，401，不区分原因）；OCH-2004（凭证已停用，401）；OCH-3004（账号已注销不可交互，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: none（匿名入口）。会话令牌作用域限于该账号，不可跨账号使用（SEC-012） |
| 10 | 幂等 | 幂等键必填；重放返回首次签发的会话结果，不重复签发 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 匿名入口受速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无（登录不产生业务事件） |
| 14 | 删除 / 撤回语义 | 不适用 |
| 15 | 审计 | 审计不缺席（D-A-125）：成功时记会话 ID，失败记错误码；参数清单不含口令明文 |
| 16 | 契约测试编号 | CT-02：`P6TestSuiteTest`（越权 / 版本门 / 缺幂等键输入门）、`AgentSelfRegistrationE2ETest`（真人侧前置） |
| 17 | 兼容策略 | HumanLoginView 字段只增不改不删；令牌明文只出现在签发响应 |
| 18 | 对应 CLI 命令 | auth login（routes.allowlist cli 登记） |
