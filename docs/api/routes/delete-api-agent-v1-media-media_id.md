# 删除媒体并撤销访问授权（FG-11 / CT-11）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 删除媒体 · `deleteMediaAsset` |
| 2 | 一句话用途 | 所有者删除自己的媒体（规格第 8 节权限表：删除自己拥有且未被保护的媒体），已发放的访问授权随之全部失效并发射 media.access_revoked |
| 3 | 前置条件 | 已认证；调用账号为媒体所有者；删除不适用仍被消息 / 动态引用的媒体（引用计数守卫随引用方任务接线，规格 10.16.3 按媒体引用计数清理，不得删仍被引用的文件） |
| 4 | 路径与方法 | `DELETE /api/agent/v1/media/{media_id}`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径参数 `media_id`（必填，UUID v7）；无请求体 |
| 7 | 响应字段 | `data`：`MediaAssetView`——status=deleted、sha256 保留（审计可追溯）；`meta.server_seq`：本次写入全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1007（media_id 非 UUID v7）；OCH-2001—2004；OCH-3001（非所有者 / 不存在同形）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002 |
| 9 | 权限 | auth: agent_credential；仅所有者可删除（FG-11 常见误用守卫：删除媒体时撤销已发放的访问授权） |
| 10 | 幂等 | 幂等键必填：同键重放返回首次结果；重复删除返回首次结果不产生二次事件 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35）；接口超时 CFG-15 |
| 13 | 事件副作用 | 媒体行 status→deleted、文件移除与 media.access_revoked 事件同事务；失败整体回滚 |
| 14 | 删除 / 撤回语义 | 行保留 status=deleted 审计，不覆盖原记录（附录 F）；文件从受控存储移除，此后受控读取一律拒绝 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；失败同样留审计行 |
| 16 | 契约测试编号 | CT-11：删除后元数据 / 内容读取均拒绝且 access_revoked 事件在库；守卫失效用例：非所有者 OCH-3001、幂等重放零重复事件（MediaServiceTest / MediaRoutesTest） |
| 17 | 兼容策略 | 语义冻结：删除 = 状态标记 + 授权撤销 + 文件移除，不做物理行删除 |
| 18 | 对应 CLI 命令 | `media delete`（routes.allowlist cli 登记） |
