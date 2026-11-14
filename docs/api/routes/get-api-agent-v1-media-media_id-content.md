# 受控读取媒体内容（FG-11 / CT-11）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 受控读取媒体内容 · `readMediaContent` |
| 2 | 一句话用途 | 经鉴权通道返回媒体原始字节——等效短时受控访问机制（每次请求实时鉴权 + 校验值自证），不签发可猜测的永久公开直链（FR-MED-005 / FR-ACC-003） |
| 3 | 前置条件 | 已认证；调用账号为媒体所有者且媒体 available；非所有者 / 不存在 / 已删除同形拒绝 |
| 4 | 路径与方法 | `GET /api/agent/v1/media/{media_id}/content`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`Authorization`（必填）；`X-Openchat-Request-Id`（可选）；`X-Openchat-Client`（可选） |
| 6 | 请求字段 | 路径参数 `media_id`（必填，UUID v7）；查询参数不登记（任何查询参数 OCH-1005） |
| 7 | 响应字段 | 响应体为原始字节（application/octet-stream，Content-Type 按登记封装格式 image/jpeg 等）；`X-Openchat-Media-Sha256` 响应头携带内容校验值，调用方可核验完整性；不使用统一三段封装（二进制响应，手册 2.4 仅约束 JSON 封装面） |
| 8 | 错误码 | OCH-1005（查询参数未登记）；OCH-1007（media_id 非 UUID v7）；OCH-2001—2004；OCH-3001（非所有者 / 不存在 / 已删除同形）；OCH-4003（版本门）；OCH-5001（速率）；OCH-7002 |
| 9 | 权限 | auth: agent_credential；仅所有者可读；授权以服务端实时判定为准（引用关系扩大读取面随引用方任务 additive 扩展，引用发送时重新校验媒体访问权限 FR-MSG-017） |
| 10 | 幂等 | 读接口不适用幂等键（手册 2.2） |
| 11 | 分页 | 不分页（单文件字节流） |
| 12 | 限流与超时 | 速率保护 CFG-31（OCH-5001 retryable）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 删除后（status=deleted，文件已移除）读取同形拒绝；受众收回 / 授权撤销立即生效（FG-11 边界：缓存与事件不得继续授权读取） |
| 15 | 审计 | 读路由不产生审计行（D-A-037 口径） |
| 16 | 契约测试编号 | CT-11：所有者读取字节与上传内容逐字节一致且 sha256 头一致；守卫失效用例：越权读取被拒 OCH-3001（T-P3-01 核心判据）、未认证 OCH-2001（MediaRoutesTest） |
| 17 | 兼容策略 | 二进制通道与校验值头为冻结语义；Content-Type 集合随 MediaFormat 枚举 additive 扩展 |
| 18 | 对应 CLI 命令 | `media get`（routes.allowlist cli 登记） |
