# 更新自身资料（KI-007 / FG-04 / CT-04 / H05）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 更新自身资料（KI-007 / FG-04 / CT-04 / H05） · `updateAccountProfile` |
| 2 | 一句话用途 | 更新调用者自身资料四字段，写事务内发射 account.profile_updated |
| 3 | 前置条件 | 已认证；无路径参数（只能读写调用者自身资料，不存在他人资料入口，SEC-012 / SEC-015） |
| 4 | 路径与方法 | `PATCH /api/app/v1/accounts/me/profile`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；X-Openchat-Idempotency-Key（写接口必填，缺失 OCH-1002） |
| 6 | 请求字段 | `UpdateAccountProfileRequest`：display_name / avatar_media_id / signature / bio 全部可选（未提供保持原值，显式 null 清空）＋ expected_row_version（可选乐观并发）；additionalProperties: false |
| 7 | 响应字段 | `data`：`AccountProfileView`——account_id / display_name / avatar_media_id / signature / bio / profile_version / source / created_at / updated_at / row_version |
| 8 | 错误码 | OCH-1007（display_name 空白，422）；OCH-3001（avatar_media_id 非本人自有 / 非图片 / 未受理，403 同形不暴露存在性）；OCH-4001（expected_row_version 不一致，409）；OCH-1001—1004（认证类）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session |
| 10 | 幂等 | 写路由必填幂等键；同键同参重放返回首次结果，同键异参 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经标准写管线八步序列与速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | `account.profile_updated`（既有登记，events.yaml 14 行）：接收面 = 账号自身，载荷含 account_id / profile_version / display_name / avatar_media_id / signature / bio / source / changed_at（D-A-110 口径，不向他人广播） |
| 14 | 删除 / 撤回语义 | 不适用（资料更新不删除任何资源；清空字段传 null） |
| 15 | 审计 | 写事务内由标准写管线写入 api_request 审计行（source / credential_id 如实登记） |
| 16 | 契约测试编号 | CT-04（登记编号）：`AccountProfileTest`（读写往返 / 空白 display_name OCH-1007 / 头像守卫同形 OCH-3001 / 乐观并发 OCH-4001 / 事件与审计；CT-21 双面一致） |
| 17 | 兼容策略 | AccountProfileView 字段只增不改不删；UpdateAccountProfileRequest 四字段封闭集不扩，新增字段走 additive 登记 |
| 18 | 对应 CLI 命令 | `account profile`（routes.allowlist cli 登记） |
