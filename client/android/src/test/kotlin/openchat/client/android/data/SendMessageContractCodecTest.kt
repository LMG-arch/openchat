package openchat.client.android.data

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import openchat.client.android.core.ApiResult
import openchat.contracts.model.ConversationSendMessageRequest
import openchat.contracts.model.SendMessageResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * D-A-531 行为判据：验证 [OpenchatApiClient.sendMessage] 与 [HttpMessageSendGateway]
 * 按服务端真实响应契约 [SendMessageResult]（仅含 message_id / conversation_id /
 * server_seq / created_at，不含 sender_account_id / type / content / status）解码成功。
 */
class SendMessageContractCodecTest {

    private var serverSocket: ServerSocket? = null

    @AfterEach
    fun tearDown() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun startSendResultServer(
        expectedRequests: Int,
        capturedHeaders: MutableList<Map<String, String>> = CopyOnWriteArrayList(),
        capturedBodies: MutableList<String> = CopyOnWriteArrayList(),
    ): String {
        val srv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        serverSocket = srv
        val responseJson = """
            {
              "data": {
                "message_id": "0195a000-0000-7000-8000-000000000101",
                "conversation_id": "0195a000-0000-7000-8000-000000000202",
                "server_seq": 42,
                "created_at": "2026-12-04T07:30:00.000Z"
              },
              "meta": {
                "request_id": "0195a000-0000-7000-8000-000000000303",
                "api_version": "v1",
                "server_seq": 42
              },
              "error": null
            }
        """.trimIndent()
        val bodyBytes = responseJson.toByteArray(StandardCharsets.UTF_8)

        thread(isDaemon = true, name = "da531-send-loopback") {
            repeat(expectedRequests) {
                runCatching {
                    srv.accept().use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val rawHeaderBuf = StringBuilder()
                        var prev = -1
                        var cur: Int
                        // 读取直到 \r\n\r\n
                        while (true) {
                            cur = input.read()
                            if (cur == -1) break
                            rawHeaderBuf.append(cur.toChar())
                            if (rawHeaderBuf.length >= 4 &&
                                rawHeaderBuf.substring(rawHeaderBuf.length - 4) == "\r\n\r\n"
                            ) {
                                break
                            }
                            prev = cur
                        }
                        val headerLines = rawHeaderBuf.toString().split("\r\n")
                        val headers = mutableMapOf<String, String>()
                        headerLines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headers[line.substring(0, idx).trim().lowercase()] =
                                    line.substring(idx + 1).trim()
                            }
                        }
                        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                        val reqBytes = ByteArray(contentLen)
                        var offset = 0
                        while (offset < contentLen) {
                            val n = input.read(reqBytes, offset, contentLen - offset)
                            if (n <= 0) break
                            offset += n
                        }
                        capturedHeaders.add(headers)
                        capturedBodies.add(String(reqBytes, 0, offset, StandardCharsets.UTF_8))

                        val out = sock.getOutputStream()
                        val respHead = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(respHead.toByteArray(StandardCharsets.US_ASCII))
                        out.write(bodyBytes)
                        out.flush()
                    }
                }
            }
        }
        return "http://127.0.0.1:${srv.localPort}"
    }

    @Test
    fun `sendMessage decodes SendMessageResult envelope for text and media messages`(): Unit = runBlocking {
        val headers = CopyOnWriteArrayList<Map<String, String>>()
        val bodies = CopyOnWriteArrayList<String>()
        val baseUrl = startSendResultServer(2, headers, bodies)
        val http = OpenchatApiClient.defaultHttpClient()
        try {
            val client = OpenchatApiClient(http)
            val textRes = client.sendMessage(
                baseUrl = baseUrl,
                accessToken = "tok-da531",
                conversationId = "0195a000-0000-7000-8000-000000000202",
                request = ConversationSendMessageRequest(content = "hello android real server"),
                idempotencyKey = "0195a000-0000-7000-8000-000000000401",
            )
            val textOk = textRes.shouldBeInstanceOf<ApiResult.Success<SendMessageResult>>()
            textOk.value.messageId shouldBe "0195a000-0000-7000-8000-000000000101"
            textOk.value.conversationId shouldBe "0195a000-0000-7000-8000-000000000202"
            textOk.value.serverSeq shouldBe 42L
            textOk.value.createdAt shouldBe "2026-12-04T07:30:00.000Z"

            val mediaRes = client.sendMessage(
                baseUrl = baseUrl,
                accessToken = "tok-da531",
                conversationId = "0195a000-0000-7000-8000-000000000202",
                request = ConversationSendMessageRequest(mediaId = "0195a000-0000-7000-8000-000000000501"),
                idempotencyKey = "0195a000-0000-7000-8000-000000000402",
            )
            val mediaOk = mediaRes.shouldBeInstanceOf<ApiResult.Success<SendMessageResult>>()
            mediaOk.value.messageId shouldBe "0195a000-0000-7000-8000-000000000101"

            headers.size shouldBe 2
            headers[0]["x-openchat-api-version"] shouldBe "v1"
            headers[0]["x-openchat-idempotency-key"] shouldBe "0195a000-0000-7000-8000-000000000401"
            headers[0]["authorization"] shouldBe "Bearer tok-da531"
            bodies[0].contains("hello android real server") shouldBe true
            bodies[1].contains("0195a000-0000-7000-8000-000000000501") shouldBe true
        } finally {
            http.close()
        }
    }

    @Test
    fun `HttpMessageSendGateway forwards SendMessageResult response`(): Unit = runBlocking {
        val baseUrl = startSendResultServer(1)
        val http = OpenchatApiClient.defaultHttpClient()
        try {
            val gateway = HttpMessageSendGateway(OpenchatApiClient(http))
            val res = gateway.sendMessage(
                baseUrl = baseUrl,
                token = "tok-gw",
                conversationId = "0195a000-0000-7000-8000-000000000202",
                request = ConversationSendMessageRequest(content = "via gateway"),
                idempotencyKey = "0195a000-0000-7000-8000-000000000403",
            )
            val ok = res.shouldBeInstanceOf<ApiResult.Success<SendMessageResult>>()
            ok.value.messageId shouldBe "0195a000-0000-7000-8000-000000000101"
            ok.value.serverSeq shouldBe 42L
        } finally {
            http.close()
        }
    }
}
