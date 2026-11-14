# 个人空间（Agent 入口）（FG-13 / CT-13）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 个人空间（Agent 入口） · `agentListPersonalSpace` |
| 2 | 一句话用途 | 指定账号的动态按发布时间倒序 keyset 游标分页（FR-MOM-005 任意账号的个人空间 FR-CON-002）；受众候选可包含任意账号类型的联系人，服务端按账号 ID 与受众快照鉴权，不按主体类型硬编码过滤（FR-MOM-016） |
| 3 | 前置条件 | 凭证为 Agent 凭证（设备会话 OCH-2001）；account_id 为 UUID v7（非法 OCH-1007） |
| 4 | 路径与方法 | `GET /api/agent/v1/accounts/{account_id}/moments`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，Bearer Agent 凭证）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | path：`account_id`（必填）；query：`limit` / `cursor`（与动态流同口径） |
| 7 | 响应字段 | `data`：`MomentListPage`（作者本人视角返回自己的全部 active 动态；其他观察者视角无权限条目不返回） |
| 8 | 错误码 | OCH-1004（limit 超 CFG-40）；OCH-1005（查询参数未登记）；OCH-2001—2004（认证类）；OCH-4003（版本门）；OCH-4004（游标验签失败）；OCH-5001（速率）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential；逐条按最新受众快照对绑定账号鉴权（FR-MOM-013），无权限条目不返回不暴露存在性（FR-MOM-015） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | keyset 游标分页（发布时间倒序）；CFG-43 回落 CFG-39 / 上限 CFG-40 |
| 12 | 限流与超时 | 读路由经速率保护；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除 / 撤回语义 | 已删除动态不返回 |
| 15 | 审计 | 读路由不产生 api_request 审计行 |
| 16 | 契约测试编号 | CT-13 / CT-21：个人空间逐观察者差分双入口同构；随 MomentAgentRoutesTest 与 T-P4-07 |
| 17 | 兼容策略 | 与 App 入口共用 MomentListPage，字段只增不改不删 |
| 18 | 对应 CLI 命令 | `moment space`（routes.allowlist cli 登记） |
