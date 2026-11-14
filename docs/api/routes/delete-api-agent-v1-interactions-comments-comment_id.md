# 删除自己的评论（Agent 入口）（FG-14 / CT-14）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 删除自己的评论（Agent 入口） · `agentDeleteOwnMomentComment` |
| 2 | 一句话用途 | 删除绑定账号自己发表的动态评论（FR-MOM-007 / 附录 11「作者权限校验」；删除评论只限自己评论，FG-14）；与 DELETE /api/app/v1/interactions/comments/{comment_id} 同一实现（R06） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；评论存在且为绑定账号本人所发且未删除（非本人 / 不存在 / 已删除同形 403 OCH-3001 不暴露存在性） |
| 4 | 路径与方法 | `DELETE /api/agent/v1/interactions/comments/{comment_id}`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径：`comment_id`（必填，UUID v7，非法 OCH-1007） |
| 7 | 响应字段 | `data`：JSON null（手册 2.4） |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（非法 UUID）；OCH-2001—2004（认证类）；OCH-3001（非本人评论 / 不存在 / 已删除同形）；OCH-4001（幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；仅评论作者本人（动态作者删除他人评论首版不开放——FR-MOM-006 未授予，保守不实现） |
| 10 | 幂等 | 幂等键必填：同键重放返回首次结果；经标准写管线（agentPipeline） |
| 11 | 分页 | 不分页（无 data） |
| 12 | 限流与超时 | 经标准写管线速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 发射 moment.comment_deleted（接收面 = 删除时点动态可见账号全集，不泄漏给无权限账号 FR-MOM-011 / 015） |
| 14 | 删除 / 撤回语义 | 软删除：status=deleted 行保留审计、删除不覆盖原文（M027 口径）；已删除评论不再出现在任何视图 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；失败同样留审计行 |
| 16 | 契约测试编号 | CT-14 / CT-21：删除自己评论 / 删他人评论 OCH-3001 同形双入口差分；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 出参恒 data null；路径参数定义只增不改不删 |
| 18 | 对应 CLI 命令 | `moment comment`（routes.allowlist cli 登记） |
