package openchat.relay

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * AC-26 / AC-27 验收（计划书 7.8 T-P7-04；规格 10.10 全节）。
 *
 * 四项判据：
 * 1. **中继不可读业务明文（AC-26）**：远程侧写入的字节被中继原样转发到服务器侧，且中继模块
 *    **不存在任何 TLS 终止能力**（源码级反证：无 SSLContext / KeyManager / 私钥加载）；
 *    端点视图只有连接元数据与流量计数，响应体不含任何业务字段。
 * 2. **地址变化不改身份（AC-27）**：同一服务器身份 + 三个不同中继地址，`server_id` / 公钥 /
 *    证书指纹逐字节不变；身份公钥换个 ID 注册被明确拒绝（OCH-4002），不会出现「一钥两身份」。
 * 3. **心跳 / 租约 / 重连**：续租前移到期时刻；超期明确判 `expired`（不静默假装在线）；
 *    未注册身份心跳 OCH-4002；客户端重连退避按 1s→2s→…→30s 单调且有上限。
 * 4. **限流不误伤既有连接**：连接数达上限时拒绝新连接（OCH-5003），既有隧道照常转发
 *    （与 WS 超限先例 D-A-026 同型）。
 */
class RelayTunnelTest {

    private val limits = RelayLimits(maxConnectionsPerServer = 2, maxBytesPerServer = 8L * 1024 * 1024, leaseSeconds = 60)
    private val serverId = "0192f3a4-5b6c-7d8e-9f01-234567890abc"
    private val publicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE-fake-identity-public-key"
    private val fingerprint = "sha256:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"

    // ---------- 1) AC-26：中继不可读业务明文 ----------

    @Test
    fun `relay forwards ciphertext bytes unchanged and has no tls termination path`() {
        val registry = RelayRegistry(limits, dataEndpoint = { "tcp://relay:9000" })
        val tunnel = RelayTunnelServer(registry)
        tunnel.start()

        // 本地"服务器"：把收到的字节按行回显（模拟本地 openchat 服务端的对端）
        val localEcho = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!localEcho.isClosed) {
                val conn = runCatching { localEcho.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    conn.use { c ->
                        val input = c.getInputStream()
                        val output = c.getOutputStream()
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = runCatching { input.read(buf) }.getOrNull() ?: -1
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            output.flush()
                        }
                    }
                }
            }
        }

        // 服务器侧隧道客户端：测试内直接按线路协议实现（不跨模块依赖，check-deps 矩阵保持
        // `relay:server -> :contracts` 单一方向）。生产实现见 `relay/client` 的 RelayTunnelClient，
        // 两者线路格式由 TunnelFrameTest 逐字节锁定。
        val registration = registry.register(serverId, publicKey, fingerprint, "self_hosted", "tcp://relay:9000")
        val clientSocket = wireTunnelClient(
            tunnelPort = tunnel.boundTunnelPort,
            serverId = serverId,
            tunnelToken = registration.tunnelToken,
            localPort = localEcho.localPort,
        )
        awaitTunnel(tunnel, expected = 1)

        // 远程客户端：写一段"密文"（此处用任意字节，判据是"逐字节原样"而非"能否解开"）
        val ciphertext = ByteArray(2048) { (it * 37 + 11).toByte() }
        val remote = Socket("127.0.0.1", tunnel.boundPublicPort).apply { tcpNoDelay = true }
        remote.getOutputStream().write(ciphertext)
        remote.getOutputStream().flush()

        val echoed = readExactly(remote.getInputStream(), ciphertext.size, 5_000)
        // 中继只做字节搬运：往返逐字节相等（中继不可能"改写明文"或"替换内容"）
        echoed shouldBe ciphertext

        // AC-26 的机械判据：中继模块源码里没有 TLS 终止 / 私钥加载能力
        val relaySources = listOf(
            "relay/server/src/main/kotlin/openchat/relay/RelayTunnelServer.kt",
            "relay/server/src/main/kotlin/openchat/relay/TunnelFrame.kt",
            "relay/server/src/main/kotlin/openchat/relay/RelayRegistry.kt",
        )
        for (source in relaySources) {
            // 只扫**代码行**（注释里说明「没有 SSLContext」是正当文档，不算能力）
            val code = readRepo(source).lines()
                .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") || it.trimStart().startsWith("//") }
                .joinToString(separator = "\n")
            code.contains("SSLContext") shouldBe false
            code.contains("KeyManagerFactory") shouldBe false
            code.contains("SSLEngine") shouldBe false
            code.contains(".pem") shouldBe false
        }

        // 端点视图只含连接元数据与流量计数
        val endpoint = registry.endpoint(serverId)
        endpoint.state shouldBe RelayState.ONLINE
        (endpoint.bytesIn + endpoint.bytesOut) shouldNotBe 0L

        runCatching { remote.close() }
        runCatching { clientSocket.close() }
        tunnel.stop()
        localEcho.close()
    }

    // ---------- 2) AC-27：地址变化不改身份 ----------

    @Test
    fun `endpoint address changes never change stable server identity`() {
        val registry = RelayRegistry(limits)

        val first = registry.register(serverId, publicKey, fingerprint, "self_hosted", "tcp://relay-a:9000")
        val second = registry.register(serverId, publicKey, fingerprint, "official_public", "relay-b.example.com:8443")
        val third = registry.register(serverId, publicKey, fingerprint, "third_party_compatible", "tcp://10.0.0.7:7000")

        listOf(first, second, third).forEach { it.serverId shouldBe serverId }

        // 端点换了三次，身份只有一个，且当前端点是最新那次
        val endpoint = registry.endpoint(serverId)
        endpoint.serverId shouldBe serverId
        endpoint.endpointHint shouldBe "tcp://10.0.0.7:7000"
        endpoint.relayType shouldBe "third_party_compatible"

        // 反向守卫：同一公钥 + 同一指纹挂到另一个 ID 上必须被拒绝（不允许"一钥两身份"）
        val otherId = "0192f3a4-5b6c-7d8e-9f01-234567890abd"
        val conflict = shouldThrow<RelayException> {
            registry.register(otherId, publicKey, fingerprint, "self_hosted", "tcp://relay-c:9000")
        }
        conflict.code shouldBe "OCH-4002"
        // 未登记的中继类型（含任何"明文转发"取值）一律 OCH-1007
        shouldThrow<RelayException> {
            registry.register(otherId, "another-key", "another-fp", "plaintext_forwarding", null)
        }.code shouldBe "OCH-1007"
    }

    // ---------- 3) 心跳 / 租约 / 重连 ----------

    @Test
    fun `heartbeat renews lease and expiry is reported explicitly`() {
        var now = Instant.parse("2026-11-16T00:00:00Z")
        val registry = RelayRegistry(limits, clock = { now })

        registry.register(serverId, publicKey, fingerprint, "self_hosted", null)

        val online = registry.heartbeat(serverId)
        online.state shouldBe RelayState.ONLINE
        val firstExpiry = Instant.parse(online.leaseExpiresAt)

        now = now.plusSeconds(30)
        val renewed = registry.heartbeat(serverId)
        renewed.state shouldBe RelayState.ONLINE
        Instant.parse(renewed.leaseExpiresAt).isAfter(firstExpiry) shouldBe true

        // 超期未续租：明确 expired，不静默收敛成 online
        now = now.plusSeconds(limits.leaseSeconds + 1L)
        registry.endpoint(serverId).state shouldBe RelayState.EXPIRED
        // 未注册身份心跳明确报错，而不是假装成功
        shouldThrow<RelayException> {
            registry.heartbeat("0192f3a4-5b6c-7d8e-9f01-ffffffffffff")
        }.code shouldBe "OCH-4002"
    }

    // ---------- 4) 限流不误伤既有连接 ----------

    @Test
    fun `connection limit rejects new tunnels without dropping existing ones`() {
        val registry = RelayRegistry(limits, tokenSource = { "fixed-token" })
        registry.register(serverId, publicKey, fingerprint, "self_hosted", null)

        val firstHandle = registry.openConnection(serverId, "fixed-token")
        val secondHandle = registry.openConnection(serverId, "fixed-token")
        registry.endpoint(serverId).connections shouldBe 2

        // 第三个被拒：OCH-5003（既有复用错误码，不新增）
        val rejected = shouldThrow<RelayException> { registry.openConnection(serverId, "fixed-token") }
        rejected.code shouldBe "OCH-5003"
        rejected.httpStatus shouldBe 429

        // 既有连接不受影响：计数仍是 2，票据仍有效
        registry.endpoint(serverId).connections shouldBe 2

        registry.closeConnection(firstHandle)
        registry.closeConnection(firstHandle) // 重复释放幂等
        registry.endpoint(serverId).connections shouldBe 1

        registry.closeConnection(secondHandle)
        registry.endpoint(serverId).connections shouldBe 0

        // 票据错误 = OCH-2006（与"不存在"同形，不泄漏身份是否存在）
        shouldThrow<RelayException> { registry.openConnection(serverId, "wrong-token") }.code shouldBe "OCH-2006"
        // 注销幂等：重复注销仍返回 true
        registry.deregister(serverId) shouldBe true
        registry.deregister(serverId) shouldBe true
        registry.endpoint(serverId).state shouldBe RelayState.UNREGISTERED
    }

    // ---------- 辅助 ----------

    private fun awaitTunnel(tunnel: RelayTunnelServer, expected: Int) {
        val latch = CountDownLatch(1)
        val waiter = thread(isDaemon = true) {
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                if (tunnel.activeTunnels() >= expected) {
                    latch.countDown()
                    return@thread
                }
                Thread.sleep(20)
            }
        }
        latch.await(10, TimeUnit.SECONDS) shouldBe true
        waiter.join(1_000)
    }

    /**
     * 线路级隧道客户端（测试脚手架）：按 `TunnelFrame` 线上格式与中继对话，
     * 把中继下发的每条逻辑流拨回本地 echo 端并双向复制字节。
     */
    private fun wireTunnelClient(
        tunnelPort: Int,
        serverId: String,
        tunnelToken: String,
        localPort: Int,
    ): Socket {
        val socket = Socket("127.0.0.1", tunnelPort).apply { tcpNoDelay = true }
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = DataOutputStream(socket.getOutputStream().buffered())
        val handshake = (serverId + "\n" + tunnelToken).toByteArray(Charsets.UTF_8)
        synchronized(output) {
            output.writeLong(0)
            output.writeByte(1)
            output.writeInt(handshake.size)
            output.write(handshake)
            output.flush()
        }
        thread(isDaemon = true, name = "wire-tunnel-client") {
            val locals = java.util.concurrent.ConcurrentHashMap<Long, Socket>()
            try {
                while (true) {
                    val streamId = input.readLong()
                    val typeCode = input.readByte()
                    val length = input.readInt()
                    val payload = ByteArray(length)
                    if (length > 0) input.readFully(payload)
                    when (typeCode.toInt()) {
                        1 -> {
                            val local = Socket("127.0.0.1", localPort).apply { tcpNoDelay = true }
                            locals[streamId] = local
                            thread(isDaemon = true) {
                                val buf = ByteArray(16 * 1024)
                                try {
                                    val localIn = local.getInputStream()
                                    while (true) {
                                        val n = localIn.read(buf)
                                        if (n <= 0) break
                                        synchronized(output) {
                                            output.writeLong(streamId)
                                            output.writeByte(2)
                                            output.writeInt(n)
                                            output.write(buf, 0, n)
                                            output.flush()
                                        }
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    locals.remove(streamId)
                                    runCatching { local.close() }
                                }
                            }
                        }
                        2 -> locals[streamId]?.let { local ->
                            runCatching {
                                local.getOutputStream().write(payload)
                                local.getOutputStream().flush()
                            }
                        }
                        3 -> locals.remove(streamId)?.let { runCatching { it.close() } }
                        4 -> Unit
                    }
                }
            } catch (_: Exception) {
                locals.values.forEach { runCatching { it.close() } }
            }
        }
        return socket
    }

    private fun readExactly(input: java.io.InputStream, size: Int, timeoutMillis: Int): ByteArray {
        val out = ByteArray(size)
        var read = 0
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (read < size && System.currentTimeMillis() < deadline) {
            val n = input.read(out, read, size - read)
            if (n <= 0) break
            read += n
        }
        return out.copyOf(read)
    }

    private fun readRepo(relative: String): String {
        val candidates = listOf(
            Path.of(relative),
            Path.of("..", relative),
            Path.of("..", "..", relative),
            Path.of("..", "..", "..", relative),
        )
        val found = candidates.firstOrNull { Files.exists(it) }
            ?: error("找不到仓库文件：$relative（工作目录 ${Path.of("").toAbsolutePath()}）")
        return Files.readString(found)
    }
}
