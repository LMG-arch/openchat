# 申请上传——媒体资源创建（FG-11 / CT-11）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 申请上传 · `requestMediaUpload` |
| 2 | 一句话用途 | 登记媒体大类、封装格式与声明字节数，受理后返回 media_id（status=pending）——媒体上传两步可恢复协议的第一步（FR-MED-004） |
| 3 | 前置条件 | 已认证；media_type / format 在契约登记清单内（OCH-1006）；声明字节 ≤ CFG-11（超限 OCH-5002 不受理）；voice 时长 ≤ CFG-12（超长 OCH-1007 不自动裁剪）；账号存储余量足 CFG-32（OCH-5004） |
| 4 | 路径与方法 | `POST /api/agent/v1/media/uploads`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填）；`X-Openchat-Idempotency-Key`（必填，缺失 OCH-1002）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | body：`media_type`（必填，image / voice）、`format`（必填，jpeg / png / webp / wav / mp4）、`byte_size`（必填，≥1）、`width` / `height`（image 必填）、`duration_ms`（voice 必填）；source / credential_id 由服务端从凭证推导（FR-MSG-025 同口径） |
| 7 | 响应字段 | `data`：`MediaAssetView`——`media_id`（UUID v7）/ `media_type` / `format` / `byte_size`（声明值）/ `status`（pending）/ `width` / `height` / `duration_ms` / `created_at` / `updated_at`；sha256 在完成上传前省略 |
| 8 | 错误码 | OCH-1002（幂等键缺失）；OCH-1006（媒体类型 / 格式未登记）；OCH-1007（voice 时长超 CFG-12 / 字段类型不符）；OCH-2001—2004（认证类）；OCH-4001（同键异参）；OCH-4003（版本门）；OCH-5001（速率）；OCH-5002（声明字节超 CFG-11）；OCH-5004（存储上限 CFG-32）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；媒体资源归属申请账号（所有者 = 调用账号），服务端从凭证推导归属，无越权创建面 |
| 10 | 幂等 | 幂等键必填：同键同参重放返回同一 media_id，不重复创建资源；同键异参 OCH-4001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 经标准写管线速率保护（CFG-31 / CFG-35，OCH-5001 retryable + 建议退避）；接口超时 CFG-15 |
| 13 | 事件副作用 | 只创建 pending 行，无事件；media.upload_completed 在内容受理（完成上传）时发射 |
| 14 | 删除 / 撤回语义 | pending 可被 DELETE 提前放弃；申请本身不可撤回状态 |
| 15 | 审计 | 认证后每个请求恰一行 api_request 审计（参数只记字段名，媒体内容不入审计，附录 F 脱敏口径）；失败同样留审计行 |
| 16 | 契约测试编号 | CT-11：申请受理返回 pending 媒体；守卫失效用例：超 CFG-11 OCH-5002、voice 超 CFG-12 OCH-1007、未登记格式 OCH-1006、存储上限 OCH-5004（MediaServiceTest / MediaRoutesTest） |
| 17 | 兼容策略 | MediaUploadRequest / MediaAssetView 字段只增不改不删；MediaType / MediaFormat 枚举随后续任务 additive 扩展（动态配图 / 头像等） |
| 18 | 对应 CLI 命令 | `media upload`（routes.allowlist cli 登记） |
