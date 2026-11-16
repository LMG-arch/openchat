package openchat.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException

/**
 * 隧道帧（AC-26「中继不可读业务明文」的最小落地形态）。
 *
 * 帧只由四个字段组成：`[streamId: Long][type: Byte][len: Int][payload: ByteArray]`。
 * payload 是**客户端与服务器之间 TLS 记录层的原始字节**——中继不做 TLS 终止、不持有任何
 * 服务器私钥或会话密钥，因此它拿到的是密文，**没有任何解密能力**（H13 / 规格 770）。
 *
 * 帧本身不携带任何业务语义：没有账号 ID、没有会话 ID、没有消息类型。中继唯一能按业务
 * 无关方式做的事，是按 [RelayLimits] 计数字节与连接（规格 773「最多可见连接元数据、流量
 * 和时间」）。
 */
enum class FrameType(val code: Byte) {
    /** 打开一条新的邏辑流；payload 为空，streamId 由发起方分配。 */
    OPEN(1),

    /** 承载加密流量的数据帧；payload 必须是端到端 TLS 密文。 */
    DATA(2),

    /** 关闭逻辑流；payload 为空。 */
    CLOSE(3),

    /** 心跳保活；payload 为空，不占用逻辑流。 */
    PING(4),
    ;

    companion object {
        fun of(code: Byte): FrameType =
            entries.firstOrNull { it.code == code }
                ?: throw IOException("未登记的隧道帧类型：$code（白名单硬门禁，不猜测）")
    }
}

data class TunnelFrame(
    val streamId: Long,
    val type: FrameType,
    val payload: ByteArray,
) {
    init {
        require(streamId >= 0) { "streamId 不得为负：$streamId" }
        require(payload.size <= MAX_PAYLOAD_BYTES) {
            "帧载荷超过上限 $MAX_PAYLOAD_BYTES 字节：${payload.size}"
        }
    }

    val frameBytes: Int get() = HEADER_BYTES + payload.size

    companion object {
        /** 帧头固定 13 字节：8(streamId) + 1(type) + 4(len)。 */
        const val HEADER_BYTES: Int = 13

        /**
         * 单帧载荷上限。取值来自「TLS 记录层最大 16 KiB + 余量」的工程事实，不是业务阈值：
         * 超过它的只可能是坏帧或攻击帧，直接判错而非缓冲（不静默截断）。
         */
        const val MAX_PAYLOAD_BYTES: Int = 32 * 1024

        fun read(input: DataInputStream): TunnelFrame? {
            val streamId = try {
                input.readLong()
            } catch (_: EOFException) {
                return null
            } catch (_: IOException) {
                return null
            }
            val typeCode = input.readByte()
            val length = input.readInt()
            if (length < 0 || length > MAX_PAYLOAD_BYTES) {
                throw IOException("非法帧长度：$length（上限 $MAX_PAYLOAD_BYTES）")
            }
            val payload = ByteArray(length)
            input.readFully(payload)
            return TunnelFrame(streamId, FrameType.of(typeCode), payload)
        }

        fun write(output: DataOutputStream, frame: TunnelFrame) {
            output.writeLong(frame.streamId)
            output.writeByte(frame.type.code.toInt())
            output.writeInt(frame.payload.size)
            if (frame.payload.isNotEmpty()) {
                output.write(frame.payload)
            }
            output.flush()
        }
    }
}

/**
 * 中继侧资源限额（规格 10.10 可靠性段「流量限额、最大连接数、超时」）。
 *
 * 全部为**必填构造参数**：附录 I 里中继参数是 CFG-50 / CFG-51 / CFG-52，
 * 但它们属中继运营者配置，主服务端启动链不读（D-A-131）。以构造参数给出并在启动日志
 * 打印生效值，与 `GroupLimits` 先例（D-A-096）同型，不新增配置变量。
 */
data class RelayLimits(
    /** 单一服务器身份的最大并发隧道连接数（CFG-51 语义）。 */
    val maxConnectionsPerServer: Int,
    /** 单一服务器身份的累计字节上限；达上限后拒绝新连接但不清空既有隧道（CFG-50 语义）。 */
    val maxBytesPerServer: Long,
    /** 注册租约秒数；超时未续租即判定 expired。 */
    val leaseSeconds: Int,
    /**
     * 单身份每秒转发字节上限（CFG-52「速率上限」语义，T-P7-05）。`null` = 不设速率闸。
     *
     * 与 [maxBytesPerServer] 的区别：后者是**累计额度**（CFG-50），达上限拒新连接；
     * 本项是**瞬时速率**（CFG-52），超限显式关闭该逻辑流并留审计，不静默丢字节。
     */
    val maxBytesPerSecondPerServer: Long? = null,
) {
    init {
        require(maxConnectionsPerServer > 0) { "maxConnectionsPerServer 必须为正" }
        require(maxBytesPerServer > 0) { "maxBytesPerServer 必须为正" }
        require(leaseSeconds > 0) { "leaseSeconds 必须为正" }
        require(maxBytesPerSecondPerServer == null || maxBytesPerSecondPerServer > 0) {
            "maxBytesPerSecondPerServer 必须为正或 null（禁止设成无限额度的变体）：$maxBytesPerSecondPerServer"
        }
    }

    /** 建议心跳间隔：租约的三分之一，保证连丢两拍仍在线。 */
    val heartbeatIntervalSeconds: Int get() = maxOf(1, leaseSeconds / 3)
}
