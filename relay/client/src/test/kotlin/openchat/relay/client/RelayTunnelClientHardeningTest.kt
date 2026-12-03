package openchat.relay.client

import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * D-A-527: 中继隧道客户端本地连接失败隔离与对端 EOF 断连退避判据。
 */
class RelayTunnelClientHardeningTest {

    @Test
    fun `local connect failure closes only the failed stream and keeps the tunnel alive`() {
        val relayServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val unusedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val tunnelConnections = AtomicInteger(0)
        val receivedFrames = CopyOnWriteArrayList<Frame>()
        val pingReplied = CountDownLatch(1)

        val relayThread = thread(isDaemon = true) {
            val socket = runCatching { relayServer.accept() }.getOrNull() ?: return@thread
            tunnelConnections.incrementAndGet()
            socket.use { s ->
                val input = DataInputStream(s.getInputStream().buffered())
                val output = DataOutputStream(s.getOutputStream().buffered())
                // 读取客户端首帧 OPEN
                val handshake = Frame.read(input) ?: return@thread
                receivedFrames.add(handshake)
                // 下发一条指向不可达本地端口的 OPEN 流
                Frame.write(output, Frame(7L, FrameType.OPEN, ByteArray(0)))
                val closeFrame = Frame.read(input) ?: return@thread
                receivedFrames.add(closeFrame)
                // 再发 PING 验证同一条隧道仍然存活未被炸断
                Frame.write(output, Frame(0L, FrameType.PING, ByteArray(0)))
                val pong = Frame.read(input) ?: return@thread
                receivedFrames.add(pong)
                if (pong.type == FrameType.PING) pingReplied.countDown()
            }
        }

        val client = RelayTunnelClient(
            serverId = "srv-test-1",
            tunnelToken = "tok-1",
            relayDataHost = "127.0.0.1",
            relayDataPort = relayServer.localPort,
            localHost = "127.0.0.1",
            localPort = unusedPort,
            reconnectPolicy = ReconnectPolicy(initialMillis = 50, maxMillis = 200),
        )
        val clientThread = client.start()
        try {
            val ok = pingReplied.await(5, TimeUnit.SECONDS)
            ok shouldBe true
            tunnelConnections.get() shouldBe 1
            receivedFrames.any { it.streamId == 7L && it.type == FrameType.CLOSE } shouldBe true
        } finally {
            client.stop()
            runCatching { relayServer.close() }
            relayThread.join(2_000)
            clientThread.join(2_000)
        }
    }

    @Test
    fun `peer EOF disconnect triggers reconnect backoff instead of zero-delay spin`() {
        val relayServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val accepts = AtomicInteger(0)
        val threeRejections = CountDownLatch(3)
        val states = CopyOnWriteArrayList<TunnelState>()
        val sleepDelays = CopyOnWriteArrayList<Long>()

        val relayThread = thread(isDaemon = true) {
            while (!relayServer.isClosed && accepts.get() < 4) {
                val socket = runCatching { relayServer.accept() }.getOrNull() ?: break
                val count = accepts.incrementAndGet()
                // 模拟中继认证拒绝：读握手帧后直接关闭连接（客户端读到 EOF）
                runCatching {
                    val input = DataInputStream(socket.getInputStream().buffered())
                    Frame.read(input)
                    socket.close()
                }
                if (count <= 3) threeRejections.countDown()
            }
        }

        val client = RelayTunnelClient(
            serverId = "srv-eof-1",
            tunnelToken = "bad-token",
            relayDataHost = "127.0.0.1",
            relayDataPort = relayServer.localPort,
            localHost = "127.0.0.1",
            localPort = 1,
            reconnectPolicy = ReconnectPolicy(initialMillis = 100, maxMillis = 800, multiplier = 2),
            stateListener = { states.add(it) },
            sleep = { ms -> sleepDelays.add(ms) },
        )
        val clientThread = client.start()
        try {
            threeRejections.await(5, TimeUnit.SECONDS) shouldBe true
            Thread.sleep(50)
            client.stop()
            val retrying = states.filterIsInstance<TunnelState.Retrying>()
            retrying.size shouldBeGreaterThanOrEqual 2
            sleepDelays.size shouldBeGreaterThanOrEqual 2
            // 退避必须递增（100 -> 200），而非每次归零
            sleepDelays[0] shouldBe 100L
            sleepDelays[1] shouldBe 200L
        } finally {
            client.stop()
            runCatching { relayServer.close() }
            relayThread.join(2_000)
            clientThread.join(2_000)
        }
    }
}
