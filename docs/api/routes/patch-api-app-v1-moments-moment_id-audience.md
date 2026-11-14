# 修改受众（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 修改受众 · `updateMomentAudience` |
| 2 | 一句话用途 | 发布后修改受众：保存新版本受众快照并按新快照重新鉴权（FR-MOM-014 / H18，DoD「受众快照版本可追溯」） |
| 3 | 前置条件 | 已认证；调用者为动态作者本人（非作者 / 不存在同形 OCH-3001）；specified 必带目标 / 非 specified 不得带目标（OCH-1003）；目标为本实例账号（跨服 OCH-3003）、不得重复 |
| 4 | 路径与方法 | `PATCH /api/app/v1/moments/{moment_id}/audience`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | body：MomentAudienceSpec——`scope`（必填）+ `target_account_ids`（仅 specified） |
| 7 | 响应字段 | `data`：`MomentView`（audience_version 递增；与最新快照一致时幂等返回不产生空版本） |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1005（查询参数未登记）；OCH-1007（字段超限 / 类型不符）；OCH-2001—2004（认证类）；OCH-4001（幂等键同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002（平台内部错误）；OCH-1003（受众无效）；OCH-3001（非作者 / 不存在同形）；OCH-3003（跨服目标） |
| 9 | 权限 | auth: session；动态资源归属作者账号，服务端从凭证推导作者（伪造作者 OCH-3005 管线守卫）；仅作者本人（FR-MOM-007 不冒用对方身份修改） |
| 10 | 幂等 | 幂等键必填：同键重放返回首次结果；与最新快照一致的修改幂等返回不产生空版本；经标准写管线 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 同事务发射 moment.audience_changed（接收面 = 新可见账号全集）；收回权限立即生效（H18 无缓存实时判定） |
| 14 | 删除 / 撤回语义 | 历史受众快照行永不删除可追溯 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；失败同样留审计行 |
| 16 | 契约测试编号 | CT-13：修改受众重新鉴权（旧受众失去 / 新受众获得可见）/ 幂等一致不产生空版本；随 AppRoutesTest 动态批次与 T-P4-07 |
| 17 | 兼容策略 | MomentAudienceSpec 字段只增不改不删 |
| 18 | 对应 CLI 命令 | `moment audience`（routes.allowlist cli 登记） |
