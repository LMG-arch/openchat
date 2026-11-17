# 管理员登录（Admin 面）（FG-17 / CT-17）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 管理员登录（Admin 面）（FG-17 / CT-17） · `issueAdminSession` |
| 2 | 一句话用途 | 管理员以 CFG-05 登记的账号名 + 该账号既有口令换取无状态 HMAC 管理员令牌（H08 / SEC-021） |
| 3 | 前置条件 | 服务端已配置 CFG-05 `OCH_ADMIN_INITIAL_ACCOUNT`（未配置则管理面整体不可用，一律 401 同形）；账号名必须与登记值完全相等，口令经 M011 强 KDF 校验；**不自动创建管理员账号**（无头环境不把口令写进配置） |
| 4 | 路径与方法 | `POST /api/admin/v1/sessions`，主版本 v1（`X-Openchat-Api-Version: v1` 必须与路径一致，否则 OCH-4003） |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；X-Openchat-Idempotency-Key（必填，缺失 OCH-1002）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选）；本路由**不接受**设备会话 / Agent 凭证（二者在 /api/admin/v1 下一律 401） |
| 6 | 请求字段 | body：`username`（必填，字符串）/ `password`（必填，字符串） |
| 7 | 响应字段 | `data`：`AdminSessionIssued`——admin_token（不透明 HMAC 令牌，`base64url(payload).HMAC-SHA256`）/ expires_at（过期时刻，TTL 常量 900 秒，启动日志打印实际生效值） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1007（字段值越界，422）；OCH-2001（账号名不等于登记值或口令错误，401，**同形不区分原因**）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin（本路由为管理面唯一凭证来源）；管理员身份与任何账号凭证**完全分离**——管理员令牌在 app / agent 面无效，账号凭证在本面 401（H08 / OCH-3005 同口径） |
| 10 | 幂等 | 幂等键必填；同键重放不重复签发（令牌无状态、不落库） |
| 11 | 分页 | 不分页（单对象） |
| 12 | 限流与超时 | 写路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无新增事件：登录不入业务事件流；令牌不落库、不进备份、不进数据目录 |
| 14 | 删除/撤回语义 | 不适用（无删除语义；令牌到期由 exp 自然失效） |
| 15 | 审计 | 成功与失败各记录恰好一行 api_request 审计（source=admin，account_id=null，credential_id=管理员令牌标识） |
| 16 | 契约测试编号 | CT-17 / H08 / SEC-021：`GovernanceTest`（账号名不等于登记值同形 401 / 口令错误同形 401 / 账号凭证在本面 401 / 令牌过期 401 / 令牌不可用于 app·agent 面） |
| 17 | 兼容策略 | AdminSessionRequest / AdminSessionIssued 字段只增不改不删；令牌格式与 TTL 属实现细节，变更须走 additive 契约发布 |
| 18 | 对应CLI命令 | `admin login`（routes.allowlist cli 登记） |
