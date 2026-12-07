package openchat.server

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respond
import java.net.URI

private const val ALLOWED_CORS_METHODS = "GET, POST, PUT, PATCH, DELETE, OPTIONS"
private const val ALLOWED_CORS_HEADERS =
    "Authorization, Content-Type, X-Openchat-Api-Version, X-Openchat-Request-Id, X-Openchat-Idempotency-Key, X-Openchat-Client"
private const val EXPOSED_CORS_HEADERS = "X-Openchat-Request-Id, X-Openchat-Api-Version"
private const val CORS_MAX_AGE_SECONDS = "600"

/**
 * 校验 CORS `Origin` 头是否为合法的 `http://` 或 `https://` 源。
 * 拒绝空值、空白/换行注入、非 http(s) 协议、带用户信息或路径/查询/锚点的伪造源。
 */
internal fun isAllowedCorsOrigin(origin: String?): Boolean {
    if (origin.isNullOrBlank()) return false
    if (origin.any { it == '\r' || it == '\n' || it.isWhitespace() }) return false
    val uri = runCatching { URI(origin) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "http" && scheme != "https") return false
    if (uri.host.isNullOrBlank()) return false
    if (uri.rawUserInfo != null) return false
    if (!uri.rawPath.isNullOrEmpty()) return false
    if (uri.rawQuery != null || uri.rawFragment != null) return false
    return true
}

private fun ApplicationCall.applyOpenchatCorsHeaders() {
    val origin = request.headers[HttpHeaders.Origin]?.trim()
    if (!isAllowedCorsOrigin(origin)) return
    if (response.headers[HttpHeaders.AccessControlAllowOrigin] != null) return
    response.headers.append(HttpHeaders.AccessControlAllowOrigin, origin!!, safeOnly = false)
    response.headers.append(HttpHeaders.Vary, HttpHeaders.Origin, safeOnly = false)
    response.headers.append(HttpHeaders.AccessControlAllowMethods, ALLOWED_CORS_METHODS, safeOnly = false)
    response.headers.append(HttpHeaders.AccessControlAllowHeaders, ALLOWED_CORS_HEADERS, safeOnly = false)
    response.headers.append(HttpHeaders.AccessControlExposeHeaders, EXPOSED_CORS_HEADERS, safeOnly = false)
    response.headers.append(HttpHeaders.AccessControlMaxAge, CORS_MAX_AGE_SECONDS, safeOnly = false)
}

/**
 * 安装星语桌面端多服务器跨域互通所需的零依赖 CORS 支持。
 * 必须在 `routing { ... }` 之前调用，确保 `OPTIONS` 预检请求在进入路由层前即响应 `204`。
 */
fun Application.installOpenchatCors() {
    intercept(ApplicationCallPipeline.Plugins) {
        call.applyOpenchatCorsHeaders()
        if (call.request.httpMethod == HttpMethod.Options) {
            if (!call.response.isCommitted) {
                call.respond(HttpStatusCode.NoContent)
            }
            finish()
            return@intercept
        }
        proceed()
    }
}
