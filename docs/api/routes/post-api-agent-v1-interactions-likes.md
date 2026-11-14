# 点赞动态（Agent 入口）（FG-14 / CT-14）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 点赞动态（Agent 入口） · `agentLikeMoment` |
| 2 | 一句话用途 | 对指定动态点赞（FR-MOM-010）：接收方无论由真人还是 Agent 驱动均可点赞（FR-MOM-011 能力对等 R06），可见性继承原动态受众（FR-MOM-015），逐次鉴权（FR-MOM-013） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；调用者（绑定账号）对该动态可见（不可见 / 不存在 / 已删除同形 404 OCH-3002 不暴露存在性）；未重复点赞（重复 OCH-4001，moment_like PK 唯一约束，附录 11「需唯一约束」） |
| 4 | 路径与方法 | `POST /api/agent/v1/interactions/likes`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：`moment_id`（必填，UUID v7） |
| 7 | 响应字段 | `data`：`MomentLikeView`（moment_id / account_id（= 凭证绑定账号）/ source（=agent，CFG-34 门控）/ created_at） |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（字段类型不符 / 非法 UUID）；OCH-2001—2004（认证类）；OCH-3002（动态不可见同形 404）；OCH-4001（重复点赞 / 幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；互动入口经 MomentService.requireViewable 按最新受众快照逐次鉴权（FR-MOM-013 / H18，T-P4-03 收敛单点） |
| 10 | 幂等 | 幂等键必填：同键重放返回首次点赞回执；经标准写管线（agentPipeline） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 发射 moment.liked（接收面 = 点赞时点动态可见账号全集，不泄漏给无权限账号 FR-MOM-011 / 015） |
| 14 | 删除 / 撤回语义 | 取消点赞为独立接口 DELETE /api/agent/v1/interactions/likes/{moment_id}（语义两清不得共用接口且不区分语义，FG-14） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；失败同样留审计行 |
| 16 | 契约测试编号 | CT-14 / CT-21：点赞 / 重复点赞 OCH-4001 / 非受众同形 OCH-3002 双入口差分；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 与 App 入口共用 MomentLikeRequest / MomentLikeView，字段只增不改不删 |
| 18 | 对应 CLI 命令 | `moment like`（routes.allowlist cli 登记） |
