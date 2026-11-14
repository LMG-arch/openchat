# 动态详情（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 动态详情 · `getMoment` |
| 2 | 一句话用途 | 按 ID 读取单条动态；按最新受众快照逐次鉴权（FR-MOM-013，不能仅依赖动态流过滤 H18） |
| 3 | 前置条件 | 已认证；moment_id 为 UUID v7（非法 OCH-1007） |
| 4 | 路径与方法 | `GET /api/app/v1/moments/{moment_id}`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`moment_id`（必填） |
| 7 | 响应字段 | `data`：`MomentView`（media 段仅图片动态在场，按 position 升序） |
| 8 | 错误码 | OCH-1004（limit 超 CFG-40）；OCH-1005（查询参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标验签失败）；OCH-5001（速率）；OCH-7002（平台内部错误）；OCH-3002（非受众 / 不存在 / 已删除同形 404，不暴露存在性） |
| 9 | 权限 | auth: session；作者本人恒可见；非受众读取返回权限错误（AC-06：非受众用直接资源 ID 读取返回权限错误——404 OCH-3002 同形不暴露存在性） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 已删除动态与不存在同形 404（行保留审计） |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-13：详情逐次鉴权 / 同形 404；随 AppRoutesTest 动态批次与 T-P4-07 |
| 17 | 兼容策略 | MomentView 字段只增不改不删 |
| 18 | 对应 CLI 命令 | `moment get`（routes.allowlist cli 登记） |
