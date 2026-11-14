# 完成上传——媒体内容受理（FG-11 / CT-11）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 完成上传 · `uploadMediaContent` |
| 2 | 一句话用途 | 上传申请受理时返回的 media_id 对应的原始字节，服务端逐项复核后固化校验值并进入 available（FR-MED-004 第二步 / FR-MED-001） |
| 3 | 前置条件 | 已认证；media_id 为本账号 pending 资产；实测字节与声明一致（OCH-1007）；≤ CFG-11（OCH-5002，不写入部分数据）；魔数与声明封装一致（OCH-1006 伪造 / 损坏拒绝）；图片尺寸、语音时长从内容解析并复核 CFG-12；存储余量足 CFG-32（OCH-5004） |
| 4 | 路径与方法 | `POST /api/agent/v1/media/uploads/{media_id}/content`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`Content-Type: application/octet-stream`（原始字节）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 请求体为原始字节（application/octet-stream）；不携带 JSON 字段——媒体内容不入审计只记字段名（附录 F） |
| 7 | 响应字段 | `data`：`MediaAssetView`——status=available、`byte_size` 实测值、`sha256`（SHA-256 小写 hex）、`width` / `height`（服务端解析，image）、`duration_ms`（服务端解析，voice）；`meta.server_seq`：本次写入全局序号 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1006（实际封装与声明不符 / 无法解析维度或时长）；OCH-1007（实测与声明不一致）；OCH-2001—2004；OCH-3001（非本账号资产）；OCH-4001（同键异参；同一 media_id 已 available 后再传不同字节）；OCH-4003（版本门）；OCH-5001（速率）；OCH-5002（超 CFG-11）；OCH-5004（存储上限）；OCH-7002 |
| 9 | 权限 | auth: agent_credential；仅资产所有者可完成上传（非所有者与不存在同形 OCH-3001，不暴露存在性） |
| 10 | 幂等 | 幂等键必填：同键重放返回首次结果；同键异参（不同字节）OCH-4001；同一 media_id 已 available 时再传相同字节返回既有结果（内容指纹一致幂等），不同字节 OCH-4001 拒绝 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35）；接口超时 CFG-15；传输上限 CFG-11，超限拒绝不静默截断 |
| 13 | 事件副作用 | 媒体行 pending→available 与 media.upload_completed 事件同事务（计划书 4.2 第 6—7 步）；失败整体回滚不留脏文件（失败路径清理已写文件） |
| 14 | 删除 / 撤回语义 | 不适用（本接口只推进 pending→available；删除走 DELETE /media/{media_id}） |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计；媒体二进制不入审计不落日志（附录 F 脱敏口径） |
| 16 | 契约测试编号 | CT-11：受理后 sha256 / 尺寸 / 时长固化且事件同事务；守卫失效用例：伪造类型 OCH-1006、实测不符 OCH-1007、超限 OCH-5002、越权 OCH-3001（MediaServiceTest / MediaRoutesTest） |
| 17 | 兼容策略 | 请求 / 响应结构只增不改不删；校验值口径（SHA-256）为冻结语义 |
| 18 | 对应 CLI 命令 | `media upload`（routes.allowlist cli 登记） |
