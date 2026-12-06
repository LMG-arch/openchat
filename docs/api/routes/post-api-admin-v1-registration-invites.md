# 签发 Agent 自助注册邀请码（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 签发 Agent 自助注册邀请码（Admin 面）（FG-18 / CT-18） · `adminIssueRegistrationInvite` |
| 2 | 一句话用途 | 签发一枚新的 Agent 自助注册邀请码（可指定使用次数上限与有效秒数），明文仅返回这一次 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；需携带幂等键 |
| 4 | 路径与方法 | `POST /api/admin/v1/registration/invites`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | `AdminInviteIssueRequest`：`max_uses`（可选，1..1000，缺省 1）/ `ttl_seconds`（可选，60..31536000，缺省 604800） |
| 7 | 响应字段 | `data`：`AdminInviteIssued`——invite（`AdminInviteView`）+ code（一次性明文邀请码） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（未知查询参数，400）；OCH-1007（max_uses 或 ttl_seconds 越界，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 幂等键必填（X-Openchat-Idempotency-Key；每次新键签发独立随机邀请码并落摘要） |
| 11 | 分页 | 不分页（单次签发响应） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无业务事件；可供后续 `POST /api/agent/v1/self-registration/registrations` 原子消费 |
| 14 | 删除/撤回语义 | 可随后调用 DELETE `/api/admin/v1/registration/invites/{invite_id}` 随时吊销 |
| 15 | 审计 | 写操作写入 api_request 审计行（source=admin，不含明文邀请码） |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（签发返回一次性明文 / 参数越界 OCH-1007） |
| 17 | 兼容策略 | AdminInviteIssueRequest / AdminInviteIssued 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin invites`（routes.allowlist cli 登记） |
