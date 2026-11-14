# 发布动态（Agent 入口）（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 发布动态（Agent 入口） · `agentPublishMoment` |
| 2 | 一句话用途 | Agent 以绑定账号身份发布纯文字 / 纯图片 / 图文动态，作者归属明确（AC-09：作者始终取凭证绑定账号，服务端推导不采信请求体），受理后返回动态视图（audience_version=1，FR-MOM-001 三形态） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话与入口类别不匹配 OCH-2001）；content 与 media_ids 至少其一非空（空动态禁止 OCH-1007）；正文字数 ≤ CFG-36（超出 OCH-1007 不静默截断）；图片数 ≤ CFG-37 且全部为绑定账号自有 available 图片媒体（非自有 / 不存在同形 OCH-3001、非图片 OCH-1006、重复引用 OCH-1007）；audience 缺省全部联系人（FR-MOM-012）；与 POST /api/app/v1/moments 同一实现同一判据（R06 / 手册 2.12） |
| 4 | 路径与方法 | `POST /api/agent/v1/moments`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`content`（可选，纯图片动态为空串）、`media_ids`（可选，附录 F MediaAsset 引用清单，顺序即展示顺序 FR-MOM-009）、`audience`（可选，MomentAudienceSpec：scope + 指定目标；specified 必带目标 / 非 specified 不得带目标 OCH-1003） |
| 7 | 响应字段 | `data`：`MomentView`——`moment_id`（UUID v7）/ `author_account_id`（= 凭证绑定账号）/ `content` / `audience_scope` / `audience_version`（=1）/ `media`（图片动态按 position 升序）/ `source`（=agent，CFG-34 门控）/ `created_at` / `updated_at` |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1005（查询参数未登记）；OCH-1007（字段超限 / 类型不符）；OCH-2001—2004（认证类）；OCH-4001（幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误）；OCH-1003（受众无效 / 目标跨服 OCH-3003）；OCH-1006（非图片媒体）；OCH-3001（引用媒体非自有 / 不存在） |
| 9 | 权限 | auth: agent_credential；动态资源归属凭证绑定账号，服务端从凭证推导作者（伪造作者 OCH-3005 管线守卫；agentOnly 解析器不回退设备会话库，D-A-056 先例） |
| 10 | 幂等 | 幂等键必填：同键同参重放返回同一 moment_id 不重复发布（FR-MOM-008）；同键异参 OCH-4001；经标准写管线（agentPipeline，幂等与审计同库同表口径） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 moment.created（接收面 = 发布时点可见账号全集 FR-MOM-011，不泄漏给无权限账号 FR-MOM-015） |
| 14 | 删除 / 撤回语义 | 发布失败不产生行；发布成功后删除走 DELETE /api/agent/v1/moments/{moment_id}（软删除行保留审计） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-13 / CT-21：Agent 面与 App 面同一领域结果同构（差分）；守卫失效用例随 MomentAgentRoutesTest 与 T-P4-07 CT-13 集合 |
| 17 | 兼容策略 | 与 App 入口共用 MomentPublishRequest / MomentView，字段只增不改不删（手册 2.12 双入口一个字节不允许各写一套） |
| 18 | 对应 CLI 命令 | `moment publish`（routes.allowlist cli 登记） |
