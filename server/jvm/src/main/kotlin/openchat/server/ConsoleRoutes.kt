package openchat.server

import io.ktor.server.http.content.staticResources
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/**
 * 统一 Web 平台静态资源服务（T-P1-10 / 规格 664 行「统一 Web 平台静态资源由每个服务器实例自行提供，
 * 不依赖官方 Web 服务」/ 判据「静态资源由本服务器提供」）。
 *
 * - 挂载点固定 `/console/`，根路径 `/` 重定向进入；
 * - 资源取自本进程 classpath 的 `console` 包（server-jvm 打包时把 `web/console/dist`
 *   的 Vite 构建产物作为 main resources 挂载，见 server/jvm/build.gradle.kts）；
 * - 前端使用 hash 路由，不需要深路径回退；缺失资源返回 404，不用 index.html 掩盖；
 * - 静态资源不是 `/api` 前缀下的契约接口，不进 routes.allowlist（手册 2.1 白名单口径）。
 */
fun Route.consoleAssets() {
    get("/") {
        call.respondRedirect("/console/")
    }
    // 裸路径 /console 重定向到带斜杠形式，保证 base=/console/ 的相对资源路径一致
    get("/console") {
        call.respondRedirect("/console/")
    }
    staticResources("/console", "console", index = "index.html")
}
