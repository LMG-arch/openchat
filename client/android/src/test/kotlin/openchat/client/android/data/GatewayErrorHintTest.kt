package openchat.client.android.data

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import openchat.contracts.model.HumanLoginRequest
import org.junit.jupiter.api.Test

/**
 * 公网穿透或反代返回 502/503/504 且无星语 JSON 错误体时的中文友好提示回归测试（D-A-558）。
 */
class GatewayErrorHintTest {

    @Test
    fun `收到无星语错误体的 502 响应时提示穿透可能过期且标记可重试`(): Unit = runBlocking {
        ServerSocket(0).use { server ->
            val responder = thread(isDaemon = true) {
                server.accept().use { sock ->
                    val input = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                    sock.getOutputStream().flush()
                }
            }
            val client = OpenchatApiClient(HttpClient(CIO))
            val result = client.login(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                request = HumanLoginRequest(
                    username = "alice",
                    password = "password123",
                    deviceId = "01950000-0000-7000-8000-000000000001",
                ),
            )
            responder.join(2000)

            val failure = result.shouldBeInstanceOf<ApiResult.Failure>()
            val srvErr = failure.error.shouldBeInstanceOf<ApiFailure.Server>()
            srvErr.status shouldBe 502
            srvErr.retryable shouldBe true
            srvErr.message shouldContain "HTTP 502"
            srvErr.message shouldContain "穿透"
        }
    }

    @Test
    fun `连接本机回环未监听端口失败时在 Network 错误中附带目标地址与中文连接指引`(): Unit = runBlocking {
        val closedPort = ServerSocket(0).use { it.localPort }
        val client = OpenchatApiClient(HttpClient(CIO))
        val result = client.login(
            baseUrl = "http://127.0.0.1:$closedPort",
            request = HumanLoginRequest(
                username = "alice",
                password = "password123",
                deviceId = "01950000-0000-7000-8000-000000000001",
            ),
        )
        val failure = result.shouldBeInstanceOf<ApiResult.Failure>()
        val netErr = failure.error.shouldBeInstanceOf<ApiFailure.Network>()
        netErr.message shouldContain "127.0.0.1:$closedPort"
        netErr.message shouldContain "无法连接"
        netErr.message shouldContain "公网穿透"
    }
}
