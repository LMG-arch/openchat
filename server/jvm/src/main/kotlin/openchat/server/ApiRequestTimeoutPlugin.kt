package openchat.server

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.path
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import openchat.contracts.error.OchErrorCode

/**
 * REST 请求超出 CFG-15 `OCH_API_REQUEST_TIMEOUT_MS` 时抛出的超时异常（D-A-550 / KI-018）。
 *
 * 复用已登记的可重试平台保护码 `OCH-7004`（HTTP 503，retryable=true），零新增错误码与契约改动。
 */
class ApiRequestTimeoutException(val timeoutMs: Long) :
    RuntimeException("API 请求处理超过配置上限（CFG-15 OCH_API_REQUEST_TIMEOUT_MS=${timeoutMs}ms）") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_7004
}

/**
 * 为所有 `/api/` REST 路由安装服务端请求处理超时守卫（CFG-15 `OCH_API_REQUEST_TIMEOUT_MS`）。
 *
 * - 跳过 `/ws/` 长连接与 `/console/` 静态资源；
 * - 超时后取消当前协程处理链，若尚未提交响应则统一返回三段错误信封（`503 OCH-7004`）。
 */
fun Application.installApiRequestTimeout(timeoutMs: Long) {
    require(timeoutMs > 0) {
        "业务接口超时（CFG-15 OCH_API_REQUEST_TIMEOUT_MS）必须为正整数: $timeoutMs"
    }
    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()
        if (!path.startsWith("/api/")) {
            proceed()
            return@intercept
        }
        try {
            withTimeout(timeoutMs) {
                proceed()
            }
        } catch (_: TimeoutCancellationException) {
            if (!call.response.isCommitted) {
                call.respondMappedError(ApiRequestTimeoutException(timeoutMs))
            }
            finish()
        }
    }
}
