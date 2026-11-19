package openchat.client.android.core

import kotlin.random.Random

/**
 * UUID v7 generator for client-side identifiers (idempotency keys).
 * 48-bit big-endian unix milliseconds, version nibble 7, variant 10.
 * The spec requires every globally immutable ID to be UUID v7; no ID is
 * generated anywhere else in the client.
 */
object UuidV7 {
    fun newId(nowMillis: Long = System.currentTimeMillis(), random: Random = Random.Default): String {
        require(nowMillis >= 0) { "timestamp must be non-negative" }
        val millis = nowMillis and 0xFFFF_FFFF_FFFFL
        val msb = (millis shl 16) or 0x7000L or random.nextInt(0x1000).toLong()
        val lsb = (random.nextLong() and 0x3FFF_FFFF_FFFF_FFFFL) or Long.MIN_VALUE
        return format(msb, lsb)
    }

    private fun format(msb: Long, lsb: Long): String {
        // Long.toString(radix) keeps the sign for negative values; the variant
        // bit makes lsb negative, so use the unsigned hex form for both halves.
        val hex = java.lang.Long.toHexString(msb).padStart(16, '0') +
            java.lang.Long.toHexString(lsb).padStart(16, '0')
        return buildString(36) {
            hex.forEachIndexed { index, ch ->
                if (index == 8 || index == 12 || index == 16 || index == 20) append('-')
                append(ch)
            }
        }
    }
}
