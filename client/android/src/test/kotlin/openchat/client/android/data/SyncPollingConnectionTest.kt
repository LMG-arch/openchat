package openchat.client.android.data

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import openchat.client.android.core.ApiResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * D-A-517: the polling loop used to guard open() with `job != null`. When the
 * coroutine ended on its own (the result callback threw), the dead reference
 * stayed behind: `isOpen` reported false but every later open() was ignored,
 * so the account never got a live channel again. The lifecycle is also shared
 * between the login thread and the main thread, so it now runs under one
 * monitor.
 */
class SyncPollingConnectionTest {
    private val serverKey = ServerAccountKey(
        "0190a000-0000-7000-8000-00000000000a",
        "0190a000-0000-7000-8000-0000000000a1",
    )
    private val requests = AtomicInteger()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { server ->
        thread(isDaemon = true, name = "d-a517-http-peer") {
            while (!server.isClosed) {
                runCatching { server.accept().use(::answerWithFailure) }
            }
        }
    }
    private val baseUrl = "http://127.0.0.1:${httpServer.localPort}"
    private val api = OpenchatApiClient(OpenchatApiClient.defaultHttpClient())

    private fun answerWithFailure(socket: Socket) {
        val reader = socket.getInputStream().bufferedReader()
        while (true) {
            val line = reader.readLine() ?: return
            if (line.isEmpty()) break
        }
        requests.incrementAndGet()
        val out = socket.getOutputStream()
        out.write(
            "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII),
        )
        out.flush()
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        httpServer.close()
    }

    private fun connection(
        intervalMillis: Long = 60_000,
        onResult: (ApiResult<*>) -> Unit = {},
    ) = SyncPollingConnection(
        key = serverKey,
        baseUrl = baseUrl,
        accessToken = "token",
        api = api,
        scope = scope,
        intervalMillis = intervalMillis,
        onResult = { result -> onResult(result) },
    )

    @Test
    fun `open is idempotent while the channel is live`() {
        val results = CountDownLatch(1)
        val connection = connection { results.countDown() }

        connection.open()
        results.await(5, TimeUnit.SECONDS).shouldBeTrue()
        connection.open()

        Thread.sleep(300)
        requests.get() shouldBe 1
        connection.isOpen.shouldBeTrue()

        connection.close()
        connection.isOpen.shouldBeFalse()
    }

    @Test
    fun `a channel whose poll loop died can be reopened`() {
        val calls = AtomicInteger()
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val connection = connection(intervalMillis = 20) {
            if (calls.incrementAndGet() == 1) {
                first.countDown()
                throw IllegalStateException("callback failed")
            }
            second.countDown()
        }

        connection.open()
        first.await(5, TimeUnit.SECONDS).shouldBeTrue()
        awaitUntil(5_000) { !connection.isOpen }
        connection.isOpen.shouldBeFalse()

        connection.open()

        second.await(5, TimeUnit.SECONDS).shouldBeTrue()
        connection.isOpen.shouldBeTrue()
    }

    @Test
    fun `close then open starts a fresh channel`() {
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val calls = AtomicInteger()
        val connection = connection {
            when (calls.incrementAndGet()) {
                1 -> first.countDown()
                2 -> second.countDown()
            }
        }

        connection.open()
        first.await(5, TimeUnit.SECONDS).shouldBeTrue()
        connection.close()
        connection.isOpen.shouldBeFalse()

        connection.open()
        second.await(5, TimeUnit.SECONDS).shouldBeTrue()
        connection.isOpen.shouldBeTrue()
        calls.get() shouldBeGreaterThanOrEqual 2
    }

    private fun awaitUntil(timeoutMillis: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        condition().shouldBeTrue()
    }
}
