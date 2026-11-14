# 取消点赞（Agent 入口）（FG-14 / CT-14）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 取消点赞（Agent 入口） · `agentUnlikeMoment` |
| 2 | 一句话用途 | 取消对指定动态的点赞（FR-MOM-010）：与点赞语义两清（FG-14 不得共用一个接口且不区分语义）；与 DELETE /api/app/v1/interactions/likes/{moment_id} 同一实现（R06） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；调用者（绑定账号）对该动态可见（不可见 / 不存在 / 已删除同形 404 OCH-3002 不暴露存在性）；已点赞（未点赞取消 OCH-4001） |
| 4 | 路径与方法 | `DELETE /api/agent/v1/interactions/likes/{moment_id}`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 路径：`moment_id`（必填，UUID v7，非法 OCH-1007） |
| 7 | 响应字段 | `data`：JSON null（手册 2.4） |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（非法 UUID）；OCH-2001—2004（认证类）；OCH-3002（动态不可见同形 404）；OCH-4001（未点赞取消 / 幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；互动入口经 MomentService.requireViewable 按最新受众快照逐次鉴权（FR-MOM-013 / H18，T-P4-03 收敛单点） |
| 10 | 幂等 | 幂等键必填：同键重放返回首次结果；经标准写管线（agentPipeline） |
| 11 | 分页 | 不分页（无 data） |
| 12 | 限流与超时 | 经标准写管线速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 发射 moment.unliked（接收面 = 取消时点动态可见账号全集，不泄漏给无权限账号 FR-MOM-011 / 015） |
| 14 | 删除 / 撤回语义 | 删行（附录 11 Like 点赞状态表）；取消后可再次点赞 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；失败同样留审计行 |
| 16 | 契约测试编号 | CT-14 / CT-21：取消点赞 / 未点赞取消 OCH-4001 / 非受众同形 OCH-3002 双入口差分；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 出参恒 data null；路径参数定义只增不改不删 |
| 18 | 对应 CLI 命令 | `moment unlike`（routes.allowlist cli 登记） |
