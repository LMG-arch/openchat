package openchat.persistence

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * UUID v7 生成器（手册 2.9：全局不可变 ID 统一 UUID v7；48 位 Unix 毫秒时间戳 +
 * 4 位版本 7 + 12 位随机 A + 2 位变体 10 + 62 位随机 B）。
 * 与迁移 SQL 中 `GLOB` CHECK 约束逐位对齐：第 13 位为 '7'，第 17 位 ∈ [89ab]。
 */
object UuidV7 {
    private val RANDOM = SecureRandom()
    private val COUNTER = AtomicLong(RANDOM.nextLong())
    private const val HEX = "0123456789abcdef"

    fun generate(): String {
        val timestamp = System.currentTimeMillis() and 0xFFFF_FFFF_FFFFL
        // 62 位随机 B 取自计数器与安全随机拼接，保证同毫秒内不重复。
        val randB = (COUNTER.incrementAndGet() xor RANDOM.nextLong()) and ((1L shl 62) - 1)
        val randA = RANDOM.nextInt() and 0x0FFF

        val tsHex = buildString { appendHex48(this, timestamp) }
        val sb = StringBuilder(36)
        sb.append(tsHex, 0, 8)                  // unix_ts_ms 高 32 位
        sb.append('-')
        sb.append(tsHex, 8, 12)                 // unix_ts_ms 低 16 位
        sb.append('-')
        sb.append('7')                          // version 7（高半字节在前）
        appendHex12(sb, randA)                  // rand_a (12 bit)
        sb.append('-')
        sb.append(HEX[8 or ((randB shr 60).toInt() and 0x3)])  // variant 10xx
        appendHex12(sb, (randB shr 48).toInt() and 0x0FFF)
        sb.append('-')
        appendHex48(sb, randB and 0xFFFF_FFFF_FFFFL)
        return sb.toString()
    }

    fun isValid(value: String): Boolean =
        value.matches(Regex(
            "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"))

    private fun appendHex12(sb: StringBuilder, value: Int) {
        for (shift in 8 downTo 0 step 4) sb.append(HEX[(value shr shift) and 0xF])
    }

    private fun appendHex48(sb: StringBuilder, value: Long) {
        for (shift in 44 downTo 0 step 4) sb.append(HEX[((value shr shift) and 0xF).toInt()])
    }
}
