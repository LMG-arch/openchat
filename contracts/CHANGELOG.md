# openchat 契约变更登记（contracts/CHANGELOG.md）

每一次契约变更的登记与裁决记录（手册 3.5）。无登记记录的契约差异一律判定为 CK-12 失败。
每条记录必须包含：变更 ID、日期、关联任务 ID、影响的功能编号 FG 与 CT 编号、变更前 / 后契约
片段描述、是否破坏性、版本处理、用户裁决结论、文档与测试同步情况、提交标识。

## [0.1.0] - 2026-11-14（T-P0-03 初始契约基线）

- **变更 ID**：CHG-001
- **日期**：2026-11-14
- **关联任务 ID**：T-P0-03
- **影响 FG / CT**：为 FG-01—FG-21 / CT-01—CT-21 建立共享契约基线；本条变更不实现任何业务接口
- **变更内容**：建立契约源框架——
  - `contracts/version.yaml`：契约版本与事件契约版本唯一来源；
  - `contracts/schemas/common.schema.json`：UUID v7、时间戳、服务端序号、游标、来源标注、幂等键等共享标量与枚举；
  - `contracts/schemas/error.schema.json`：统一错误体（OCH- 错误码、retryable、建议退避、doc_url）；
  - `contracts/schemas/envelope.schema.json`：统一三段响应封装 data / meta / error 与分页字段；
  - `contracts/schemas/event-envelope.schema.json`：附录 D 统一事件信封（13 必填字段 + 开式可选载荷）；
  - `contracts/errors.yaml`：七类 OCH- 错误码字典（OCH-1001—OCH-7004，31 个码）；
  - `contracts/events.yaml`：附录 D 全部事件类型字典（10 组 53 个事件类型，v1）；
  - `contracts/openapi/openchat.{app,agent,admin,server,relay}.v1.yaml`：五份 OpenAPI 3.1 契约（统一封装、安全方案、公共请求头与错误响应；业务路径由后续任务契约先行登记）;
  - `contracts/asyncapi/openchat.events.v1.yaml`：AsyncAPI 3.0 事件契约（Webhook 与 WebSocket 共用信封）；
  - `contracts/routes.allowlist.yaml`：路由白名单（前缀 7 类 + 空路由清单，路由随实现逐条登记）。
- **是否破坏性**：否（初始基线，无既有消费者）
- **版本处理**：契约版本 0.1.0；生成 `contracts/compat.baseline.json` 初始快照
- **用户裁决结论**：无新增裁决；全部内容来自冻结基线（规格附录 C / D、手册第 2、3、9 节）
- **文档与测试同步情况**：`contracts/generated/` 由自研生成器一次性产出并登记 manifest；守卫与复现测试见 `tests/contract/`
- **提交标识**：见本仓库 develop 分支合并记录（T-P0-03）
