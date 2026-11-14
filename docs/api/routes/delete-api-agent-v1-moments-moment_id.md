# 删除动态（Agent 入口）（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 删除动态（Agent 入口） · `agentDeleteMoment` |
| 2 | 一句话用途 | 作者（凭证绑定账号）删除自己的动态：软删除行保留 status=deleted 审计，对任何账号立即不可见（FR-MOM-006）；与 DELETE /api/app/v1/moments/{moment_id} 同一实现（R06） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；调用者为动态作者本人（非作者 / 不存在同形 OCH-3001） |
| 4 | 路径与方法 | `DELETE /api/agent/v1/moments/{moment_id}`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`moment_id`（必填） |
| 7 | 响应字段 | `data`：`MomentView`（删除后回显；MomentView 无 status 字段——删除语义由后续读取同形 404 OCH-3002 表达） |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1005（查询参数未登记）；OCH-1007（字段超限 / 类型不符）；OCH-2001—2004（认证类）；OCH-4001（幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误）；OCH-3001（非作者 / 不存在同形，不暴露存在性） |
| 9 | 权限 | auth: agent_credential；动态资源归属凭证绑定账号，服务端从凭证推导作者（伪造作者 OCH-3005 管线守卫）；仅作者本人（FR-MOM-007 不冒用对方身份） |
| 10 | 幂等 | 幂等键必填：重复删除幂等返回同形结果且不再重复发事件；经标准写管线（agentPipeline） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 moment.deleted（接收面 = 删除前可见账号全集，一次） |
| 14 | 删除 / 撤回语义 | 软删除：行保留审计（内容按删除与审计规则保留）；评论与点赞随动态不可见（可见性继承原动态受众 FR-MOM-015） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；失败同样留审计行 |
| 16 | 契约测试编号 | CT-13 / CT-21：仅作者可删 / 幂等 / 事件一次双入口同构；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 与 App 入口共用 MomentView，字段只增不改不删 |
| 18 | 对应 CLI 命令 | `moment delete`（routes.allowlist cli 登记） |
