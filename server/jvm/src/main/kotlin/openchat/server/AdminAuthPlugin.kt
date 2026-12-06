package openchat.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.util.AttributeKey
import openchat.contracts.error.OchErrorCode
import openchat.governance.AdminAuthService
import openchat.governance.AdminPrincipal

private val AdminPrincipalKey = AttributeKey<AdminPrincipal>("openchat.admin.principal")

private object AdminAuthRouteSelector : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String = "(requireAdminAuth)"
}

private class AdminAuthPluginConfig {
    lateinit var adminAuth: AdminAuthService
    var apiVersion: String = "v1"
}

private val RequireAdminAuthPlugin = createRouteScopedPlugin(
    name = "RequireAdminAuth",
    createConfiguration = ::AdminAuthPluginConfig,
) {
    val adminAuth = pluginConfig.adminAuth
    val apiVersion = pluginConfig.apiVersion

    onCall { call ->
        try {
            val headerVersion = call.request.headers["X-Openchat-Api-Version"]
            if (headerVersion?.trim() != apiVersion) {
                throw RouteInputException(
                    "X-Openchat-Api-Version 头缺失或与路径主版本 $apiVersion 不一致: " +
                        (headerVersion?.trim() ?: "<缺失>"),
                    OchErrorCode.OCH_4003,
                )
            }
            val principal = adminAuth.verifyToken(call.request.headers["Authorization"])
            call.attributes.put(AdminPrincipalKey, principal)
        } catch (exc: Throwable) {
            call.respondMappedError(exc)
        }
    }
}

/**
 * `/api/admin/v1` 统一管理员鉴权与版本门中间件（D-A-547 / SUGGESTION-1 / H08）：
 *
 * 使用透明路由选择器 [AdminAuthRouteSelector] 创建隔离的受保护子路由分支并挂载
 * [RequireAdminAuthPlugin]（不污染同前缀下的公开登录端点 `POST /api/admin/v1/sessions`）：
 * 1. 校验 `X-Openchat-Api-Version` 头与路径主版本一致（否则 `409 OCH-4003` 并短路）；
 * 2. 经 [AdminAuthService.verifyToken] 验证管理员令牌（无令牌 / 错令牌 / 设备会话 / Agent 凭证
 *    一律 `401 OCH-2001` 并短路，不进入下游写路由参数/幂等键校验）；
 * 3. 将 [AdminPrincipal] 存入 `call.attributes`，供各受保护路由经 [adminPrincipal] 读取。
 */
fun Route.requireAdminAuth(
    adminAuth: AdminAuthService,
    apiVersion: String = "v1",
    build: Route.() -> Unit,
): Route {
    val guarded = createChild(AdminAuthRouteSelector)
    guarded.install(RequireAdminAuthPlugin) {
        this.adminAuth = adminAuth
        this.apiVersion = apiVersion
    }
    guarded.build()
    return guarded
}

/** 读取经 [requireAdminAuth] 中间件校验后挂载的管理员主体；若调用方未挂载中间件则立即显式失败。 */
fun ApplicationCall.adminPrincipal(): AdminPrincipal =
    attributes.getOrNull(AdminPrincipalKey)
        ?: throw RouteInputException("管理面路由未经过 requireAdminAuth 鉴权", OchErrorCode.OCH_2001)
