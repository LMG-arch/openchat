# 读取自身资料（KI-007 / FG-04 / CT-04）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 读取自身资料（KI-007 / FG-04 / CT-04） · `getAccountProfile` |
| 2 | 一句话用途 | 读取调用者自身资料（展示名 / 头像引用 / 签名 / 简介），头像只以媒体 ID 引用呈现 |
| 3 | 前置条件 | 已认证；无路径参数（只能读写调用者自身资料，不存在他人资料入口，SEC-012 / SEC-015） |
| 4 | 路径与方法 | `GET /api/app/v1/accounts/me/profile`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无（读路由；查询参数白名单为空，携带任何查询参数 OCH-1005） |
| 7 | 响应字段 | `data`：`AccountProfileView`——account_id / display_name / avatar_media_id / signature / bio / profile_version / source / created_at / updated_at / row_version |
| 8 | 错误码 | OCH-1005（查询参数未登记）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 不适用（资料查询不改数据） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-04（登记编号）：`AccountProfileTest`（读写往返 / 只能读自身 / 未登记路径 404）；路由实现 `server/jvm/.../AccountProfileRoutes.kt` |
| 17 | 兼容策略 | AccountProfileView 字段只增不改不删；UpdateAccountProfileRequest 四字段封闭集不扩，新增字段走 additive 登记 |
| 18 | 对应 CLI 命令 | `account profile`（routes.allowlist cli 登记） |
