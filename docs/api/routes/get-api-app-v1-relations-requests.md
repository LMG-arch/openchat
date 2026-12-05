# 待处理好友申请列表（App 面）（FG-07 / CT-07）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 待处理好友申请列表 · `listRelationRequests` |
| 2 | 一句话用途 | 读取调用者自身收到与发出的待处理（`pending`）好友申请列表；供接收方展示好友请求并一键同意 |
| 3 | 前置条件 | 已认证；不允许任何查询参数（未登记 OCH-1005） |
| 4 | 路径与方法 | `GET /api/app/v1/relations/requests`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，设备会话令牌）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；无查询参数（未登记参数 OCH-1005） |
| 7 | 响应字段 | `data`：`RelationRequestList`——items[]，每项 `RelationRequestView`（request_id / requester_account_id / requester_display_name / recipient_account_id / recipient_display_name / status / message / created_at / updated_at） |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-2001（凭证缺失 / 无效，401）；OCH-4003（版本门，409）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: session。只返回调用者自身收到或发出的 pending 申请，路径不带 account_id（SEC-012） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不分页（契约 RelationRequestList 仅 items；只返回 pending 申请） |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 已接受 / 已拒绝 / 已取消 / 已过期申请不再出现在待处理列表 |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-07 / AC-34：`RelationRequestsAndAccessLogTest`（接收方读取并接受后移出列表 + 双面等价） |
| 17 | 兼容策略 | RelationRequestView / RelationRequestList 字段只增不改不删；本路由不登记分页参数（白名单硬门禁） |
| 18 | 对应 CLI 命令 | relation requests（routes.allowlist cli 登记） |
