# 发布动态（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 发布动态 · `publishMoment` |
| 2 | 一句话用途 | 发布纯文字 / 纯图片 / 图文动态，受理后返回动态视图（audience_version=1，FR-MOM-001 三形态） |
| 3 | 前置条件 | 已认证；content 与 media_ids 至少其一非空（空动态禁止 OCH-1007）；正文字数 ≤ CFG-36（超出 OCH-1007 不静默截断）；图片数 ≤ CFG-37 且全部为作者自有 available 图片媒体（非自有 / 不存在同形 OCH-3001、非图片 OCH-1006、重复引用 OCH-1007）；audience 缺省全部联系人（FR-MOM-012） |
| 4 | 路径与方法 | `POST /api/app/v1/moments`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`content`（可选，纯图片动态为空串）、`media_ids`（可选，附录 F MediaAsset 引用清单，顺序即展示顺序 FR-MOM-009）、`audience`（可选，MomentAudienceSpec：scope + 指定目标；specified 必带目标 / 非 specified 不得带目标 OCH-1003） |
| 7 | 响应字段 | `data`：`MomentView`——`moment_id`（UUID v7）/ `author_account_id` / `content` / `audience_scope` / `audience_version`（=1）/ `media`（图片动态按 position 升序）/ `created_at` / `updated_at` |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1005（查询参数未登记）；OCH-1007（字段超限 / 类型不符）；OCH-2001—2004（认证类）；OCH-4001（幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误）；OCH-1003（受众无效 / 目标跨服 OCH-3003）；OCH-1006（非图片媒体）；OCH-3001（引用媒体非自有 / 不存在） |
| 9 | 权限 | auth: session；动态资源归属作者账号，服务端从凭证推导作者（伪造作者 OCH-3005 管线守卫） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回同一 moment_id 不重复发布（FR-MOM-008 重试不重复发布）；同键异参 OCH-4001；经标准写管线 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 moment.created（接收面 = 发布时点可见账号全集 FR-MOM-011，不泄漏给无权限账号 FR-MOM-015） |
| 14 | 删除 / 撤回语义 | 发布失败不产生行；发布成功后删除走 DELETE /moments/{moment_id}（软删除行保留审计） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-13：发布受理三形态 / 空动态 OCH-1007 / CFG-36、37 边界 / 受众缺省全部联系人；守卫失效用例随 AppRoutesTest 动态批次与 T-P4-07 CT-13 集合 |
| 17 | 兼容策略 | MomentPublishRequest / MomentView 字段只增不改不删；MomentAudienceScope 三态封闭清单不扩 |
| 18 | 对应 CLI 命令 | `moment publish`（routes.allowlist cli 登记） |
