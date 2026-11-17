# 冷却期内撤销注销申请（AGENT 入口）（FG-05 / SEC-023）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与 ID | 冷却期内撤销注销申请（AGENT 入口）（FG-05 / CT-21 / R06 / 手册 2.12） · `cancelAccountDeletionAgent` |
| 2 | 一句话用途 | 冷却期内撤销注销申请，账号回到无进行中注销的状态（AC-36 / CFG-29） |
| 3 | 前置条件 | 已认证；存在进行中的注销申请（cooling）；已完成注销不可撤销 |
| 4 | 路径与方法 | `DELETE /api/agent/v1/accounts/deletion`，主版本 v1（路径 + `X-Openchat-Api-Version: v1`） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；请求体无 |
| 6 | 请求字段 | 无（写路由但不携请求体；参数指纹只含作用域常量 scope=deletion_cancel） |
| 7 | 响应字段 | `data`：`AccountDeletionView`——撤销后形态恒为 status=none（其余状态字段为 null），irreversible_notice 回显提示原文 |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（查询参数未登记，400）；OCH-3001（无进行中申请 / 不存在同形，403，不暴露账号是否申请过）；OCH-3004（注销已完成不可撤销，403）；OCH-4003（版本门，409）；OCH-5001（限流）；OCH-7002（平台内部错误） |
| 9 | 权限 | auth: agent_credential |
| 10 | 幂等 | 幂等键必填；重放返回首次结果；冷却行删除本身幂等，第二次撤销因无进行中申请返回 OCH-3001 |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无新增事件（撤销不改账号生命周期状态；事件清单零新增） |
| 14 | 删除 / 撤回语义 | 删除 account_deletion 冷却行与 account_deletion_confirmation 凭证行（申请事实作废，旧明文立即失效）；业务数据全程未删除 |
| 15 | 审计 | 写路由记录 api_request 审计行（撤销动作本身留痕） |
| 16 | 契约测试编号 | CT-21（登记编号）：`AccountDeletionTest`（Agent 面与 App 面同一实现逐字段一致；账号类型不改变任何阈值与能力） |
| 17 | 兼容策略 | 撤销语义与 none 形态不放宽；已完成注销永不可撤销（13.7 终态） |
| 18 | 对应 CLI 命令 | `account deletion`（routes.allowlist cli 登记） |
