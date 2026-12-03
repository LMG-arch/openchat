package openchat.client.android.data

import io.ktor.client.HttpClient
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import openchat.client.android.core.ApiFailure
import openchat.client.android.core.ApiResult
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * D-A-401: the production HTTP client must not wait forever when the peer
 * accepts the connection and then goes silent (weak network / stalled backend,
 * the JVM-coverable part of T-P8-02). Before the fix `defaultHttpClient()`
 * installed no `HttpTimeout`, so these calls never returned and every screen
 * stayed in a loading state with no way to retry.
 */
class ApiClientTimeoutTest {

    private fun client(
        connectTimeoutMillis: Long,
        socketTimeoutMillis: Long,
    ): Pair<HttpClient, OpenchatApiClient> {
        val http = OpenchatApiClient.defaultHttpClient(
            connectTimeoutMillis = connectTimeoutMillis,
            socketTimeoutMillis = socketTimeoutMillis,
            requestTimeoutMillis = null,
        )
        return http to OpenchatApiClient(http)
    }

    @Test
    fun stalledServerSurfacesNetworkFailureInsteadOfHanging() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = thread(isDaemon = true, name = "stalled-http-peer") {
            runCatching {
                server.accept().use {
                    // Accept, then never read or answer: a black-holing middlebox
                    // or a wedged backend. Only the client's idle timeout ends it.
                    Thread.sleep(10_000)
                }
            }
        }
        val (http, api) = client(connectTimeoutMillis = 1_000, socketTimeoutMillis = 300)
        val startedAt = System.nanoTime()
        try {
            val result = withTimeout(10_000) {
                api.checkServer("http://127.0.0.1:${server.localPort}")
            }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue(result is ApiResult.Failure, "卡死服务端必须返回失败，不能永久挂起")
            assertTrue(
                (result as ApiResult.Failure).error is ApiFailure.Network,
                "空闲超时应归类为 ApiFailure.Network，实际 ${result.error}",
            )
            assertTrue(
                elapsedMs < 5_000,
                "空闲超时应按注入的 300ms 量级结束，实际 ${elapsedMs}ms（说明超时未生效）",
            )
        } finally {
            http.close()
            runCatching { server.close() }
            accepted.join(1_000)
        }
    }

    @Test
    fun refusedConnectionIsStillANetworkFailure() = runBlocking {
        val refusedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val (http, api) = client(connectTimeoutMillis = 1_000, socketTimeoutMillis = 1_000)
        try {
            val result = withTimeout(10_000) {
                api.checkServer("http://127.0.0.1:$refusedPort")
            }
            assertTrue(result is ApiResult.Failure, "连接被拒必须返回失败")
            assertTrue(
                (result as ApiResult.Failure).error is ApiFailure.Network,
                "连接被拒应归类为 ApiFailure.Network，实际 ${result.error}",
            )
        } finally {
            http.close()
        }
    }

    @Test
    fun cancellationWhileReadingErrorBodyPropagatesCancellationException() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val headersSent = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val peer = thread(isDaemon = true, name = "stalled-error-body-peer") {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val buf = ByteArray(1024)
                    input.read(buf)
                    val out = socket.getOutputStream()
                    // Write 500 headers promising 128 body bytes, then stall so
                    // errorFrom()'s response.bodyAsText() suspends on the socket.
                    out.write(
                        (
                            "HTTP/1.1 500 Internal Server Error\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: 128\r\n" +
                                "\r\n"
                            ).toByteArray(Charsets.US_ASCII),
                    )
                    out.flush()
                    headersSent.countDown()
                    releaseServer.await(10, TimeUnit.SECONDS)
                }
            }
        }
        val (http, api) = client(connectTimeoutMillis = 5_000, socketTimeoutMillis = 5_000)
        val outcome = AtomicReference<ApiResult<*>?>(null)
        val cancelled = AtomicBoolean(false)
        try {
            val job = launch(Dispatchers.IO) {
                try {
                    outcome.set(api.checkServer("http://127.0.0.1:${server.localPort}"))
                } catch (ce: CancellationException) {
                    cancelled.set(true)
                    throw ce
                }
            }
            assertTrue(headersSent.await(5, TimeUnit.SECONDS), "测试服务端未收到请求")
            delay(150)
            job.cancel()
            withTimeout(5_000) { job.join() }

            assertNull(
                outcome.get(),
                "读取错误响应体期间协程取消必须抛出 CancellationException，而非返回伪造结果: ${outcome.get()}",
            )
            assertTrue(cancelled.get(), "取消异常必须向调用方传播")
        } finally {
            releaseServer.countDown()
            http.close()
            runCatching { server.close() }
            peer.join(1_000)
        }
    }
}
