package openchat.relay.client

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** 隧道帧类型（与 `relay/server` 同源定义：两侧必须逐字节兼容）。 */
internal enum class FrameType(val code: Byte) {
    OPEN(1),
    DATA(2),
    CLOSE(3),
    PING(4),
    ;

    companion object {
        fun of(code: Byte): FrameType =
            entries.firstOrNull { it.code == code } ?: throw IOException("未登记帧类型：$code")
    }
}

internal data class Frame(val streamId: Long, val type: FrameType, val payload: ByteArray) {
    companion object {
        const val MAX_PAYLOAD = 32 * 1024

        fun read(input: DataInputStream): Frame? {
            val streamId = try {
                input.readLong()
            } catch (_: Exception) {
                return null
            }
            val type = FrameType.of(input.readByte())
            val length = input.readInt()
            if (length < 0 || length > MAX_PAYLOAD) throw IOException("非法帧长度 $length")
            val payload = ByteArray(length)
            input.readFully(payload)
            return Frame(streamId, type, payload)
        }

        fun write(out: DataOutputStream, frame: Frame) {
            out.writeLong(frame.streamId)
            out.writeByte(frame.type.code.toInt())
            out.writeInt(frame.payload.size)
            if (frame.payload.isNotEmpty()) out.write(frame.payload)
            out.flush()
        }
    }
}

/** 重连退避策略（规格 10.10「重连」）。1s 起、翻倍、上限 30s，永不自弃。 */
data class ReconnectPolicy(
    val initialMillis: Long = 1_000,
    val maxMillis: Long = 30_000,
    val multiplier: Int = 2,
) {
    init {
        require(initialMillis > 0) { "initialMillis 必须为正" }
        require(maxMillis >= initialMillis) { "maxMillis 不得小于 initialMillis" }
    }

    /** 第 1 次重试等 [initialMillis]，之后每次乘 [multiplier]，封顶 [maxMillis]。 */
    fun delayFor(attempt: Int): Long {
        if (attempt <= 1) return initialMillis
        var delay = initialMillis
        repeat(attempt - 1) { if (delay < maxMillis) delay = (delay * multiplier).coerceAtMost(maxMillis) }
        return delay
    }
}

/** 客户端可观察到的隧道状态（不静默假装在线，规格 10.10 / CFG-48「缺失 / 非法」条）。 */
sealed interface TunnelState {
    data object Disconnected : TunnelState
    data class Connected(val relayAddress: String) : TunnelState
    data class Retrying(val attempt: Int, val nextDelayMillis: Long, val reason: String) : TunnelState
}

/**
 * 服务器侧隧道客户端：把中继的公网端口接回本地 openchat 服务端（规格 10.10）。
 *
 * 职责严格限定为**字节搬运**：
 * 1. 向中继数据面建 TCP 连接，首帧 `OPEN` 携带 `serverId + tunnelToken`（仅中继自证用）；
 * 2. 对中继下发的每个逻辑流，拨本地服务端一次，双向原样复制字节；
 * 3. 心跳续租，失败即明确进入 [TunnelState.Retrying]（不伪装在线）；
 * 4. 重连沿用**同一 `serverId`**——地址变化不产生新身份（AC-27）。
 *
 * 本类不做 TLS 终止：它连本地服务端时也是**明文 TCP 到 127.0.0.1**，而远程客户端与本地
 * 服务端之间的 TLS 握手字节被原样透传。因此中继与隧道客户端都不持有服务器私钥。
 */
class RelayTunnelClient(
    private val serverId: String,
    private val tunnelToken: String,
    private val relayDataHost: String,
    private val relayDataPort: Int,
    private val localHost: String,
    private val localPort: Int,
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    private val stateListener: (TunnelState) -> Unit = {},
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val running = AtomicBoolean(false)
    private val nextStreamId = AtomicLong(1)
    private val streams = ConcurrentHashMap<Long, Socket>()
    private var tunnel: Socket? = null
    private var attempt = 0

    @Volatile
    private var _state: TunnelState = TunnelState.Disconnected

    val currentState: TunnelState get() = _state

    /** 在后台持续维持隧道，直到 [stop]。返回的线程可 join 用于测试收敛。 */
    fun start(): Thread {
        check(running.compareAndSet(false, true)) { "隧道客户端已启动" }
        return thread(isDaemon = true, name = "relay-client-$serverId") { loop() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { tunnel?.close() }
        streams.values.forEach { runCatching { it.close() } }
        streams.clear()
        setState(TunnelState.Disconnected)
    }

    private fun loop() {
        while (running.get()) {
            try {
                connectAndServe()
                // D-A-527: peer closed the tunnel (EOF, e.g. auth/limit rejection) while
                // we are still running; treat it as a disconnect and back off instead of
                // spinning with zero delay.
                if (!running.get()) return
                attempt += 1
                val delay = reconnectPolicy.delayFor(attempt)
                setState(TunnelState.Retrying(attempt, delay, "tunnel closed by peer"))
                runCatching { sleep(delay) }
            } catch (e: Exception) {
                if (!running.get()) return
                attempt += 1
                val delay = reconnectPolicy.delayFor(attempt)
                setState(TunnelState.Retrying(attempt, delay, e.message ?: e::class.simpleName.orEmpty()))
                runCatching { sleep(delay) }
            }
        }
    }

    private fun connectAndServe() {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(relayDataHost, relayDataPort), CONNECT_TIMEOUT_MILLIS)
        tunnel = socket
        try {
            val input = DataInputStream(socket.getInputStream().buffered())
            val output = DataOutputStream(socket.getOutputStream().buffered())
            // 首帧：仅携带身份与票据（不含业务数据）
            Frame.write(output, Frame(0, FrameType.OPEN, "$serverId\n$tunnelToken".toByteArray(Charsets.UTF_8)))
            setState(TunnelState.Connected("$relayDataHost:$relayDataPort"))
            pump(input, output)
        } finally {
            runCatching { socket.close() }
            streams.values.forEach { runCatching { it.close() } }
            streams.clear()
            tunnel = null
        }
    }

    private fun pump(input: DataInputStream, output: DataOutputStream) {
        val writeLock = Any()
        while (running.get()) {
            val frame = Frame.read(input) ?: return
            // Only reset backoff once the peer actually accepted the tunnel and sent traffic.
            attempt = 0
            when (frame.type) {
                FrameType.OPEN -> openLocalStream(frame.streamId, output, writeLock)
                FrameType.DATA -> streams[frame.streamId]?.let { local ->
                    runCatching {
                        local.getOutputStream().write(frame.payload)
                        local.getOutputStream().flush()
                    }
                }
                FrameType.CLOSE -> streams.remove(frame.streamId)?.let { runCatching { it.close() } }
                FrameType.PING -> synchronized(writeLock) { Frame.write(output, Frame(frame.streamId, FrameType.PING, ByteArray(0))) }
            }
        }
    }

    private fun openLocalStream(streamId: Long, output: DataOutputStream, writeLock: Any) {
        val local = Socket()
        try {
            local.tcpNoDelay = true
            local.connect(InetSocketAddress(localHost, localPort), CONNECT_TIMEOUT_MILLIS)
        } catch (_: IOException) {
            // D-A-527: local dial failure belongs only to this stream; inform the peer
            // with CLOSE and keep the shared tunnel alive for all other streams.
            runCatching { synchronized(writeLock) { Frame.write(output, Frame(streamId, FrameType.CLOSE, ByteArray(0))) } }
            runCatching { local.close() }
            return
        }
        streams[streamId] = local
        thread(isDaemon = true, name = "relay-local-$streamId") {
            val buffer = ByteArray(16 * 1024)
            try {
                val localIn = local.getInputStream()
                while (running.get()) {
                    val read = localIn.read(buffer)
                    if (read <= 0) break
                    synchronized(writeLock) {
                        Frame.write(output, Frame(streamId, FrameType.DATA, buffer.copyOf(read)))
                    }
                }
            } catch (_: IOException) {
                // 本地服务端断开：走统一关闭路径
            } finally {
                streams.remove(streamId)
                runCatching { synchronized(writeLock) { Frame.write(output, Frame(streamId, FrameType.CLOSE, ByteArray(0))) } }
                runCatching { local.close() }
            }
        }
    }

    private fun setState(state: TunnelState) {
        _state = state
        stateListener(state)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MILLIS = 5_000
    }
}
