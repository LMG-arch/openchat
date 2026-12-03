package openchat.client.android.media

/**
 * Thread-safe LRU cache of voice clip bytes, keyed by media_id.
 *
 * The cache is written from IO coroutines (upload / download) and read and
 * cleared from the main thread (playback / account switch). An access-order
 * [LinkedHashMap] mutates its structure on [get] as well as on [put], so every
 * access must hold the same lock (D-A-347, code review SUGGESTION-3).
 */
class VoiceClipCache(private val limit: Int = 20) {
    private val entries = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ByteArray>?,
        ): Boolean = size > limit
    }

    @Synchronized
    fun put(mediaId: String, bytes: ByteArray) {
        entries[mediaId] = bytes
    }

    @Synchronized
    operator fun get(mediaId: String): ByteArray? = entries[mediaId]

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    /** Snapshot of the keys in least-recently-used order; for assertions. */
    @Synchronized
    fun keys(): List<String> = entries.keys.toList()

    companion object {
        /**
         * D-A-521: namespace cache entries by account scope so a late write
         * from a previous account can never be read by another account even if
         * it races with [clear].
         */
        fun scopedKey(accountScope: String?, mediaId: String): String =
            if (accountScope.isNullOrBlank()) mediaId else "$accountScope:$mediaId"
    }
}
