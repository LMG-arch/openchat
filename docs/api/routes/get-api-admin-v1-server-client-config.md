# 读取前端展示与内容控制配置（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 读取前端展示与内容控制配置（Admin 面）（FG-18 / CT-18） · `adminGetClientConfig` |
| 2 | 一句话用途 | 读取当前持久化的前端站点标题、公告横幅、默认皮肤主题与模块显隐开关配置 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；无路径参数 |
| 4 | 路径与方法 | `GET /api/admin/v1/server/client-config`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | 无请求体；无已登记查询参数；任何未登记查询参数 OCH-1005 |
| 7 | 响应字段 | `data`：`ClientDisplayConfig`——site_title / login_subtitle / welcome_message / registration_notice / announcement_enabled / announcement_text / announcement_level / default_skin / default_theme / show_moments / show_groups / allow_image_upload / allow_voice_upload / show_console_entry |
| 8 | 错误码 | OCH-1005（查询参数未登记，400）；OCH-1007（输入格式不合法，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 读路由不适用幂等键 |
| 11 | 分页 | 不适用 |
| 12 | 限流与超时 | 读路由经速率保护（CFG-31）；接口超时 CFG-15 |
| 13 | 事件副作用 | 无 |
| 14 | 删除/撤回语义 | 不适用 |
| 15 | 审计 | 读路由不产生 api_request 审计行；配置持久化于 OCH_DATA_DIR/settings/frontend-control.json |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest` |
| 17 | 兼容策略 | ClientDisplayConfig 字段只增不改不删 |
| 18 | 对应CLI命令 | `admin client-config`（routes.allowlist cli 登记） |
