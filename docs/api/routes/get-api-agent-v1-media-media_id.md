# 媒体元数据查询（FG-11 / CT-11）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 媒体元数据查询 · `getMediaAsset` |
| 2 | 一句话用途 | 返回 media_id 的 MediaAssetView 元数据（不含存储位置——文件路径不出服务端，FG-11 边界） |
| 3 | 前置条件 | 已认证；调用账号为媒体所有者（FR-MED-005 受控访问）；非所有者与不存在同形拒绝，不暴露资源存在性 |
| 4 | 路径与方法 | `GET /api/agent/v1/media/{media_id}`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径参数 `media_id`（必填，UUID v7）；查询参数不登记（任何查询参数 OCH-1005） |
| 7 | 响应字段 | `data`：`MediaAssetView`——media_id / media_type / format / byte_size / status / sha256 / width / height / duration_ms / created_at / updated_at（source / credential_id 受 CFG-34 门控） |
| 8 | 错误码 | OCH-1005（查询参数未登记）；OCH-1007（media_id 非 UUID v7）；OCH-2001—2004；OCH-3001（非所有者 / 不存在 / 已删除同形）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002 |
| 9 | 权限 | auth: agent_credential；仅所有者可读（授权每次请求实时判定，关系解除 / 授权撤销立即失效，FR-MED-005） |
| 10 | 幂等 | 读接口不适用幂等键（手册 2.2） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 速率保护 CFG-31（OCH-5001 retryable）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | status=deleted 的资产读取同形拒绝（行保留审计，不覆盖原记录，附录 F） |
| 15 | 审计 | 读路由不产生审计行（D-A-037 口径：读面不写 api_request） |
| 16 | 契约测试编号 | CT-11：所有者读取返回完整元数据；守卫失效用例：非所有者 OCH-3001、版本门 OCH-4003、未登记查询参数 OCH-1005（MediaRoutesTest） |
| 17 | 兼容策略 | MediaAssetView 字段只增不改不删；存储位置永远不出现在响应中（冻结边界） |
| 18 | 对应 CLI 命令 | `media get`（routes.allowlist cli 登记） |
