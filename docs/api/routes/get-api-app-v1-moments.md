# 动态流（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 动态流 · `listMomentFeed` |
| 2 | 一句话用途 | 请求者按受众快照授权可见的全部账号动态，发布时间倒序 keyset 游标分页（FR-MOM-004） |
| 3 | 前置条件 | 已认证；无登记过滤参数（手册 2.6 未登记查询参数 OCH-1005） |
| 4 | 路径与方法 | `GET /api/app/v1/moments`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | query：`limit`（可选，缺省 CFG-43 回落 CFG-39，上限 CFG-40 OCH-1004）、`cursor`（可选，服务端签名游标，伪造 OCH-4004） |
| 7 | 响应字段 | `data`：`MomentListPage`——`items`（MomentView 数组，无权限条目不返回不暴露存在性）；meta：`cursor` / `hasMore` / `nextCursor`（发布时间 keyset） |
| 8 | 错误码 | OCH-1004（limit 超 CFG-40）；OCH-1005（查询参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标验签失败）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: session；逐条按最新受众快照实时鉴权（FR-MOM-013 / H18），关系解除或屏蔽后历史动态立即失效（FR-MOM-014A，D-A-073 无缓存实时判定） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（发布时间倒序）；CFG-43 回落 CFG-39 / 上限 CFG-40 |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31 / CFG-35）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 已删除动态不出现在流中（status=deleted 过滤） |
| 15 | 审计 | 读路由不产生 api_request 审计行（只读面，与既有读路由同口径） |
| 16 | 契约测试编号 | CT-13：倒序与分页 / 无权限条目不返回；随 AppRoutesTest 动态批次与 T-P4-07 |
| 17 | 兼容策略 | MomentListPage 字段只增不改不删；游标载荷由服务端签名密钥全权解释 |
| 18 | 对应 CLI 命令 | `moment list`（routes.allowlist cli 登记） |
