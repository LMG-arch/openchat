# 更新前端展示与内容控制配置（Admin 面）（FG-18 / CT-18）

| # | 项目 | 内容 |
|---|---|---|
| 1 | 接口名称与ID | 更新前端展示与内容控制配置（Admin 面）（FG-18 / CT-18） · `adminUpdateClientConfig` |
| 2 | 一句话用途 | 局部更新前端站点品牌文案、公告横幅、默认外观与模块显隐开关，并实时下发至客户端元信息 |
| 3 | 前置条件 | 已认证（管理员令牌有效）；需携带幂等键 |
| 4 | 路径与方法 | `PATCH /api/admin/v1/server/client-config`，主版本 v1 |
| 5 | 请求头 | X-Openchat-Api-Version（必填）；Authorization（必填，`Bearer <admin_token>`）；X-Openchat-Idempotency-Key（必填）；X-Openchat-Request-Id（可选）；X-Openchat-Client（可选） |
| 6 | 请求字段 | `ClientDisplayConfigPatchRequest`（全部 24 项均为可选）：site_title / login_subtitle / welcome_message / registration_notice / announcement_enabled / announcement_text / announcement_level（info/warning/success）/ default_skin（emerald/simple/indigo）/ default_theme（light/dark）/ show_moments / show_groups / allow_image_upload / allow_voice_upload / show_console_entry / maintenance_mode / maintenance_message / allow_registration / show_contacts / show_quick_replies / show_stickers / allow_message_export / default_font_size（small/normal/large）/ custom_footer_text / preset_quick_replies |
| 7 | 响应字段 | `data`：`ClientDisplayConfig`（更新后的完整配置对象） |
| 8 | 错误码 | OCH-1002（缺幂等键，400）；OCH-1005（未知查询参数，400）；OCH-1007（字段越界 / 空白站点标题 / 未登记枚举，422）；OCH-2001（管理员令牌缺失 / 无效 / 过期，401）；OCH-3001（无权限，403）；OCH-4003（版本门，409）；OCH-5001（限流，429）；OCH-7002（平台内部错误，503） |
| 9 | 权限 | auth: admin；仅管理员令牌可达（H08） |
| 10 | 幂等 | 幂等键必填（X-Openchat-Idempotency-Key；配置合并以最后确认值原子落盘） |
| 11 | 分页 | 不适用 |
| 12 | 限流与超时 | 写路由受限流（CFG-31）与超时（CFG-15）保护 |
| 13 | 事件副作用 | 无业务事件；同步反映于后续 GET /api/server/v1/metadata 响应的 client_config |
| 14 | 删除/撤回语义 | 可随时再次 PATCH 覆盖或还原为默认值 |
| 15 | 审计 | 写操作同步写入 api_request 审计行（source=admin，仅记录变更键名不含冗余文本） |
| 16 | 契约测试编号 | CT-18 / FG-18：`AdminControlRoutesTest`（缺幂等 OCH-1002 / 非法枚举 OCH-1007 / 落盘持久与 metadata 同步） |
| 17 | 兼容策略 | 请求字段均为可选，既有字段保持稳定 |
| 18 | 对应CLI命令 | `admin client-config`（routes.allowlist cli 登记） |
