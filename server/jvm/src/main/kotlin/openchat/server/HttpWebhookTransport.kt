package openchat.server

import openchat.core.event.WebhookTransport
import openchat.core.event.WebhookTransportResult
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.net.ssl.SSLContext

/**
 * Webhook HTTP 传输实现（T-P2-06）：java.net.http.HttpClient，单次投递超时 = CFG-14
 * `OCH_WEBHOOK_DELIVERY_TIMEOUT_MS`（缺失或非正整数启动失败，禁止不限时等待，规格 I.6）。
 * 超时 / 连接失败 / 非 2xx 一律返回失败结果（由投递服务按指数退避推进，重试判定不在此层）。
 *
 * [sslContext] 可选（T-P2-10 / D-A-058）：仅端到端验收装配侧传入信任 mock-agent 自签证书
 * 的上下文（证书信任走 javax.net.ssl 标准机制，本实现不做任何校验放宽）；生产部署缺省
 * null = JVM 默认信任库语义，行为与 T-P2-06 完全一致。
 */
class HttpWebhookTransport(
    private val timeoutMs: Long,
    sslContext: SSLContext? = null,
) : WebhookTransport {

    init {
        require(timeoutMs > 0) { "CFG-14 OCH_WEBHOOK_DELIVERY_TIMEOUT_MS 必须为正整数: $timeoutMs" }
    }

    private val client: HttpClient = HttpClient.newBuilder()
        .apply { sslContext?.let { sslContext(it) } }
        .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS.coerceAtMost(timeoutMs)))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun post(url: String, body: String): WebhookTransportResult {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8))
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        return if (response.statusCode() in 200..299) {
            WebhookTransportResult(success = true)
        } else {
            WebhookTransportResult(success = false, detail = "HTTP ${response.statusCode()}")
        }
    }

    companion object {
        /** TCP 连接建立超时（秒级常量）；整体超时仍以 CFG-14 为准（含响应等待）。 */
        const val CONNECT_TIMEOUT_MS = 5_000L
    }
}
