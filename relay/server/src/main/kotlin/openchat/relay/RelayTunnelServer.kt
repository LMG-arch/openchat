package openchat.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 数据面：端到端 TLS 透传的双向字节拼接（AC-26 的实现面）。
 *
 * 拓扑（规格 10.10）：
 * ```
 * 远程客户端 ──TLS 记录层密文──> 中继 ──原样字节──> 服务器侧隧道客户端 ──> 本地 openchat server
 *            (TLS 握手在两端之间完成，中继不参与)
 * ```
 *
 * 中继对每个远程连接分配一个逻辑流 ID，把远程侧进来的字节打成 [FrameType.DATA] 帧发给
 * 隧道侧，隧道侧回来的字节解帧写回远程侧。整个过程中继**没有 SSLContext、没有私钥、没有
 * 会话密钥**，因此不存在「解密」这一条代码路径——AC-26 的机械判据是静态可查的
 * （[RelayTunnelServerTest] 以源码扫描断言中继模块不含任何 TLS 终止能力）。
 *
 * 中继只在两处碰字节：① 复制到对端 socket；② 累加计数（[RelayRegistry.accountBytes]）。
 * 不解析、不落盘、不记日志正文。
 */
class RelayTunnelServer(
    private val registry: RelayRegistry,
    private val bindHost: String = "127.0.0.1",
    private val tunnelPort: Int = 0,
    private val publicPort: Int = 0,
) {
    private var tunnelListener: ServerSocket? = null
    private var publicListener: ServerSocket? = null
    private val pumps = ConcurrentHashMap<String, TunnelPump>()
    private val nextStreamId = AtomicLong(1)
    private val running = AtomicBoolean(false)

    /** 隧道端口（服务器侧隧道客户端接入）。 */
    val boundTunnelPort: Int get() = tunnelListener?.localPort ?: -1

    /** 公网端口（远程客户端接入）。 */
    val boundPublicPort: Int get() = publicListener?.localPort ?: -1

    fun start() {
        check(running.compareAndSet(false, true)) { "中继数据面已启动，禁止重复启动" }
        val addr = InetAddress.getByName(bindHost)
        tunnelListener = ServerSocket(tunnelPort, 64, addr).also { listener ->
            thread(isDaemon = true, name = "relay-tunnel-accept") { acceptLoop(listener) { handleTunnel(it) } }
        }
        publicListener = ServerSocket(publicPort, 256, addr).also { listener ->
            thread(isDaemon = true, name = "relay-public-accept") { acceptLoop(listener) { handleRemote(it) } }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        tunnelListener?.close()
        publicListener?.close()
        pumps.values.forEach { it.closeAll() }
        pumps.clear()
    }

    /** 当前活跃隧道数（测试与端点视图共用同一事实源）。 */
    fun activeTunnels(): Int = pumps.size

    private inline fun acceptLoop(listener: ServerSocket, crossinline handler: (Socket) -> Unit) {
        while (!listener.isClosed) {
            val socket = try {
                listener.accept()
            } catch (_: IOException) {
                return
            }
            thread(isDaemon = true, name = "relay-conn") { handler(socket) }
        }
    }

    /**
     * 一条隧道连接 = 服务器侧隧道客户端（`relay/client`）。
     *
     * 首帧必须是 `OPEN`，载荷 = `serverId + "\n" + tunnelToken`。这段明文只用于**中继自证**
     * （中继认证服务器），不含任何业务数据——业务数据在 DATA 帧里是端到端密文。
     */
    private fun handleTunnel(socket: Socket) {
        var handle: RelayConnectionHandle? = null
        try {
            socket.tcpNoDelay = true
            val tunnelIn = DataInputStream(socket.getInputStream().buffered())
            val tunnelOut = DataOutputStream(socket.getOutputStream().buffered())

            val handshake = TunnelFrame.read(tunnelIn) ?: return
            if (handshake.type != FrameType.OPEN) return
            val parts = String(handshake.payload, Charsets.UTF_8).split('\n', limit = 2)
            if (parts.size != 2) return
            val serverId = parts[0]
            val token = parts[1]

            handle = registry.openConnection(serverId, token)

            val pump = TunnelPump(registry, serverId, tunnelIn, tunnelOut, ::removePump)
            pumps[serverId] = pump
            try {
                pump.run()
            } finally {
                pumps.remove(serverId, pump)
                pump.closeAll()
            }
        } catch (_: RelayException) {
            // 认证 / 限额拒绝：直接关闭，不向对端泄漏原因细节（错误码只走控制面）
        } catch (_: IOException) {
            // 隧道断开由读侧循环收敛
        } finally {
            handle?.let { registry.closeConnection(it) }
            runCatching { socket.close() }
        }
    }

    /** 远程客户端接入：为它开一条逻辑流，字节原样转发到对应隧道。 */
    private fun handleRemote(socket: Socket) {
        val serverId = singleTunnelServerId() ?: run {
            runCatching { socket.close() }
            return
        }
        val pump = pumps[serverId] ?: run {
            runCatching { socket.close() }
            return
        }
        val streamId = nextStreamId.getAndIncrement()
        try {
            socket.tcpNoDelay = true
            pump.openStream(streamId, socket)
        } catch (_: IOException) {
            runCatching { socket.close() }
        }
    }

    private fun singleTunnelServerId(): String? = pumps.keys.firstOrNull()

    private fun removePump(serverId: String, pump: TunnelPump) {
        // D-A-527: conditional remove prevents an exiting superseded tunnel from
        // erasing the newly reconnected tunnel for the same serverId.
        pumps.remove(serverId, pump)
    }

    /**
     * 单条隧道上的多路复用：一条逻辑流 = 一个远程 socket。
     *
     * 读方向：DATA 帧 → 对应远程 socket 的输出流（原样字节）；
     * 写方向：远程 socket 的输入流 → DATA 帧（原样字节）。
     * 两个方向都只做字节搬运，从不解释内容。
     */
    internal class TunnelPump(
        private val registry: RelayRegistry,
        private val serverId: String,
        private val tunnelIn: DataInputStream,
        private val tunnelOut: DataOutputStream,
        private val onExit: (String, TunnelPump) -> Unit,
    ) {
        private val streams = ConcurrentHashMap<Long, Socket>()
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)

        fun run() {
            while (!closed.get()) {
                val frame = try {
                    TunnelFrame.read(tunnelIn)
                } catch (_: IOException) {
                    null
                } ?: return

                when (frame.type) {
                    FrameType.OPEN -> Unit // 服务器侧从不开流；未登记语义不猜测
                    FrameType.PING -> send(TunnelFrame(frame.streamId, FrameType.PING, ByteArray(0)))
                    FrameType.CLOSE -> {
                        streams.remove(frame.streamId)?.let { runCatching { it.close() } }
                        registry.accountBytes(serverId, 0, frame.frameBytes.toLong())
                    }
                    FrameType.DATA -> {
                        // 速率闸在转发**之前**判定；超限显式关闭该逻辑流（不静默丢字节）
                        if (registry.admitBytes(serverId, frame.payload.size.toLong())
                            is RelayRateDecision.Throttled
                        ) {
                            closeStreamExplicitly(frame.streamId)
                        } else {
                            streams[frame.streamId]?.let { remote ->
                                runCatching {
                                    remote.getOutputStream().write(frame.payload)
                                    remote.getOutputStream().flush()
                                }
                            }
                            registry.accountBytes(serverId, frame.frameBytes.toLong(), 0)
                        }
                    }
                }
            }
        }

        /** 远程侧接入：登记 socket 并启动「远程 → 隧道」方向的字节泵。 */
        fun openStream(streamId: Long, remote: Socket) {
            streams[streamId] = remote
            send(TunnelFrame(streamId, FrameType.OPEN, ByteArray(0)))
            thread(isDaemon = true, name = "relay-remote-$streamId") {
                val buffer = ByteArray(16 * 1024)
                try {
                    val input = remote.getInputStream()
                    while (!closed.get()) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        sendData(streamId, buffer.copyOf(read))
                    }
                } catch (_: IOException) {
                    // 远程侧断开：走统一关闭路径
                } finally {
                    streams.remove(streamId)
                    sendClose(streamId)
                    runCatching { remote.close() }
                }
            }
        }

        private fun sendData(streamId: Long, payload: ByteArray) {
            // 上行同样过速率闸：超限显式关闭该流（对端可感知 EOF），不静默丢弃
            if (registry.admitBytes(serverId, payload.size.toLong()) is RelayRateDecision.Throttled) {
                closeStreamExplicitly(streamId)
                return
            }
            send(TunnelFrame(streamId, FrameType.DATA, payload))
        }

        /**
         * 显式关闭一条逻辑流：通知远端 + 关闭本地 socket。
         *
         * 这是「资源保护触发必须返回可重试错误、不得静默丢弃」的落地形态——对端会看到 TCP FIN，
         * 而不是以为连接健在却收不到数据。既有**其他**流不受影响（限流不误伤，D-A-026 同型）。
         */
        private fun closeStreamExplicitly(streamId: Long) {
            streams.remove(streamId)?.let { runCatching { it.close() } }
            sendClose(streamId)
        }

        private fun sendClose(streamId: Long) {
            send(TunnelFrame(streamId, FrameType.CLOSE, ByteArray(0)))
        }

        private fun send(frame: TunnelFrame) {
            if (closed.get()) return
            try {
                synchronized(writeLock) {
                    TunnelFrame.write(tunnelOut, frame)
                    registry.accountBytes(serverId, 0, frame.frameBytes.toLong())
                }
            } catch (_: IOException) {
                // 写失败由读侧循环收敛（单点判死，避免两处各自处理）
            }
        }

        /** 关闭全部逻辑流并唤醒读循环；可重复调用。 */
        fun closeAll() {
            if (!closed.compareAndSet(false, true)) return
            streams.values.forEach { runCatching { it.close() } }
            streams.clear()
            // D-A-527: serialize CLOSE frame write with writeLock so concurrent send()
            // calls cannot interleave bytes on tunnelOut.
            runCatching {
                synchronized(writeLock) {
                    TunnelFrame.write(tunnelOut, TunnelFrame(0, FrameType.CLOSE, ByteArray(0)))
                }
            }
            onExit(serverId, this)
        }

        /** 供测试与运维观察：当前活跃逻辑流数（不含内容）。 */
        fun activeStreams(): Int = streams.size
    }
}
