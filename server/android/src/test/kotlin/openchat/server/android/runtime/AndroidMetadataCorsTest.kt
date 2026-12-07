package openchat.server.android.runtime

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import openchat.server.android.identity.ServerIdentity
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * 手机内置服务器 CORS 跨域测试（D-A-557）：
 * 使用标准 TCP Socket 发送含真实 Origin 头的 HTTP/1.1 请求（规避 HttpURLConnection 默认拦截 Origin 头的限制），
 * 验证真实 Netty 引擎下桌面端跨域 OPTIONS 预检与 GET 元数据回显。
 */
class AndroidMetadataCorsTest {

    private data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
    )

    private fun pickFreePort(): Int =
        ServerSocket(0).use { it.localPort }

    private fun sendHttpRequest(port: Int, method: String, path: String, extraHeaders: Map<String, String>): RawHttpResponse {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5000
            val out = sock.getOutputStream()
            val sb = StringBuilder()
                .append("$method $path HTTP/1.1\r\n")
                .append("Host: 127.0.0.1:$port\r\n")
                .append("Connection: close\r\n")
            for ((k, v) in extraHeaders) {
                sb.append("$k: $v\r\n")
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            val statusLine = reader.readLine() ?: error("服务端未返回状态行")
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: error("无法解析状态行: $statusLine")
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            return RawHttpResponse(statusCode, headers)
        }
    }

    @Test
    fun `手机内置服务器允许合法桌面端 Origin 的 OPTIONS 预检与 GET 元数据`() {
        val port = pickFreePort()
        val module = MetadataServerModule(
            identity = ServerIdentity(
                serverId = "0190a000-0000-7000-8000-000000000777",
                certFingerprint = "a".repeat(64),
            ),
            baseUrl = { "http://127.0.0.1:$port" },
        )
        val engine = embeddedServer(Netty, host = "127.0.0.1", port = port) {
            module.install(this)
        }
        engine.start(wait = false)
        try {
            val preflight = sendHttpRequest(
                port = port,
                method = "OPTIONS",
                path = "/api/server/v1/metadata",
                extraHeaders = mapOf(
                    "Origin" to "http://127.0.0.1:18116",
                    "Access-Control-Request-Method" to "GET",
                    "Access-Control-Request-Headers" to "X-Openchat-Api-Version, Authorization",
                ),
            )
            preflight.statusCode shouldBe 204
            preflight.headers["access-control-allow-origin"] shouldBe "http://127.0.0.1:18116"
            (preflight.headers["access-control-allow-headers"] ?: "") shouldContain "X-Openchat-Api-Version"

            val getRes = sendHttpRequest(
                port = port,
                method = "GET",
                path = "/api/server/v1/metadata",
                extraHeaders = mapOf(
                    "Origin" to "http://127.0.0.1:18116",
                    "X-Openchat-Api-Version" to "v1",
                ),
            )
            getRes.statusCode shouldBe 200
            getRes.headers["access-control-allow-origin"] shouldBe "http://127.0.0.1:18116"
            (getRes.headers["vary"] ?: "") shouldContain "Origin"

            val badRes = sendHttpRequest(
                port = port,
                method = "GET",
                path = "/api/server/v1/metadata",
                extraHeaders = mapOf(
                    "Origin" to "javascript:alert(1)",
                    "X-Openchat-Api-Version" to "v1",
                ),
            )
            badRes.statusCode shouldBe 200
            badRes.headers.containsKey("access-control-allow-origin") shouldBe false
        } finally {
            engine.stop(100, 500)
        }
    }

    @Test
    fun `Origin 校验函数拒绝非法协议与注入格式`() {
        isAllowedAndroidCorsOrigin("http://192.168.1.50:18080") shouldBe true
        isAllowedAndroidCorsOrigin("https://chat.example.com") shouldBe true
        isAllowedAndroidCorsOrigin("javascript:alert(1)") shouldBe false
        isAllowedAndroidCorsOrigin("http://example.com/path") shouldBe false
        isAllowedAndroidCorsOrigin("http://user:pass@example.com") shouldBe false
        isAllowedAndroidCorsOrigin("") shouldBe false
    }
}
