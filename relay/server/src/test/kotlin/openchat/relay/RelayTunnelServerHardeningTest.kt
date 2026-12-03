package openchat.relay

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket

/**
 * D-A-527: 中继服务端同 serverId 重连时旧隧道退出不得误删新隧道映射。
 */
class RelayTunnelServerHardeningTest {

    @Test
    fun `closing a superseded tunnel for the same serverId does not remove the newer tunnel`() {
        val limits = RelayLimits(maxConnectionsPerServer = 4, maxBytesPerServer = 8L * 1024 * 1024, leaseSeconds = 60)
        val registry = RelayRegistry(limits, dataEndpoint = { "tcp://relay:9000" })
        val serverId = "0192f3a4-5b6c-7d8e-9f01-234567890def"
        val registration = registry.register(
            serverId = serverId,
            identityPublicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE-reconnect-key",
            certificateFingerprint = "sha256:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00",
            relayType = "self_hosted",
            endpointHint = "tcp://relay:9000",
        )
        val tunnel = RelayTunnelServer(registry)
        tunnel.start()

        val oldSocket = Socket("127.0.0.1", tunnel.boundTunnelPort).apply { tcpNoDelay = true }
        val newSocket = Socket("127.0.0.1", tunnel.boundTunnelPort).apply { tcpNoDelay = true }
        try {
            val payload = "$serverId\n${registration.tunnelToken}".toByteArray(Charsets.UTF_8)
            val oldOut = DataOutputStream(oldSocket.getOutputStream().buffered())
            TunnelFrame.write(oldOut, TunnelFrame(0, FrameType.OPEN, payload))
            awaitCondition { tunnel.activeTunnels() == 1 }

            // 同 serverId 建立第二条（重连）隧道，接管 pumps[serverId]
            val newOut = DataOutputStream(newSocket.getOutputStream().buffered())
            val newIn = DataInputStream(newSocket.getInputStream().buffered())
            TunnelFrame.write(newOut, TunnelFrame(0, FrameType.OPEN, payload))
            // 发送 PING 确保新隧道已进入 pump.run() 且写入 pumps[serverId]
            TunnelFrame.write(newOut, TunnelFrame(0, FrameType.PING, ByteArray(0)))
            val pong = TunnelFrame.read(newIn)
            pong?.type shouldBe FrameType.PING

            // 关闭旧隧道：旧隧道的 closeAll/onExit 不得删掉新隧道
            oldSocket.close()
            Thread.sleep(150)

            tunnel.activeTunnels() shouldBe 1
            // 新隧道依然可正常响应 PING
            TunnelFrame.write(newOut, TunnelFrame(0, FrameType.PING, ByteArray(0)))
            TunnelFrame.read(newIn)?.type shouldBe FrameType.PING
        } finally {
            runCatching { oldSocket.close() }
            runCatching { newSocket.close() }
            tunnel.stop()
        }
    }

    private fun awaitCondition(timeoutMs: Long = 3_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20)
        }
        error("condition not met within ${timeoutMs}ms")
    }
}
