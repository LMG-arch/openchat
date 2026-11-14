# openchat 统一 Web 平台（web-console）

开发、服务器管理、审核、举报、配置与备份统一进入的 Vue 3 单页应用（规格 C42 / 计划书 3.3）。
静态资源由每个服务器实例自行提供（挂载于 `/console/`），不依赖官方 Web 服务。

## 骨架范围（T-P1-10）

导航五页：总览 / 账号与凭证 / 自助注册配置 / 服务器设置 / 管理员与角色。

- 已接入真实接口：`GET /api/server/v1/metadata`（T-P1-07 登记，auth: none）——总览、注册配置、服务器设置页的部署读数均来自该接口；
- 未接入页面（账号与凭证、管理员与角色）依赖 `/api/admin/v1`，该前缀尚未登记（白名单硬门禁：未登记的接口一律不实现），页面明确说明，不造数据、不做伪接口；
- 规格 1499 行最小导航集合的其余项（开放接口凭证 / 中继 / 内容审核与举报 / 备份恢复 / 日志与用量）随对应 T 任务登记接口后加入。

## 构建与服务

```bash
# 1. 构建（产物输出 web/console/dist，不入 Git）
npm install
npm run build

# 2. 打包服务端（syncWebConsole 任务把 dist 拷入 jar 的 console/ 资源包）
gradle :server:jvm:installDist

# 3. 启动服务器后访问
# http://<server>/console/      （根路径 / 自动重定向进入）
```

未执行 `npm run build` 时 dist 缺失，`syncWebConsole` 自动跳过，服务端构建不受影响；
此时 `/console/` 返回 404，属预期（静态资源尚未构建）。

## 约定

- 前端只允许调用 `contracts/routes.allowlist.yaml` 已登记接口（`src/api/client.js` 是唯一调用点）；
- 请求统一携带 `X-Openchat-Api-Version` 头（版本门 OCH-4003，手册 2.3）；
- 响应按三段封装解析（data / meta / error，手册 2.4），错误展示 OCH- 码与 message；
- 字段缺失时省略显示，不填假值（手册 2.4）；
- 中文显示名「星语」仅用于界面标题与文案，不进入代码标识符与 API 路径。
