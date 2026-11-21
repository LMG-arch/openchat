package openchat.client.android.media

import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test

/**
 * D-A-347 / code review SUGGESTION-3.
 *
 * The clip cache is touched by the main thread (account switch clears it) and
 * by IO coroutines (downloads and uploads store bytes). An access-order
 * LinkedHashMap mutates its structure even on get(), so unsynchronised access
 * can corrupt the map. Every access must go through the cache's own lock.
 */
class VoiceClipCacheTest {
    @Test
    fun `keeps at most the limit and evicts the least recently used clip`() {
        val cache = VoiceClipCache(limit = 3)
        cache.put("a", byteArrayOf(1))
        cache.put("b", byteArrayOf(2))
        cache.put("c", byteArrayOf(3))

        cache["a"] shouldBe byteArrayOf(1)
        cache.put("d", byteArrayOf(4))

        cache.keys() shouldBe listOf("c", "a", "d")
        cache.size() shouldBe 3
        cache["b"] shouldBe null
    }

    @Test
    fun `a mutation waits for the cache monitor instead of interleaving with a clear`() {
        // Deterministic counterpart to the stress loop: every access must hold
        // the same lock (the cache instance monitor). If a mutation stops taking
        // it, the put below completes while another thread holds the monitor,
        // reproducing the main-thread-clear vs IO-write race.
        val cache = VoiceClipCache(limit = 20)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            synchronized(cache) {
                held.countDown()
                release.await()
            }
        }
        holder.start()
        held.await()

        val putCompleted = CountDownLatch(1)
        val writer = Thread {
            cache.put("clip", byteArrayOf(1))
            putCompleted.countDown()
        }
        writer.start()

        putCompleted.await(300, TimeUnit.MILLISECONDS) shouldBe false
        release.countDown()
        holder.join()
        writer.join()
        putCompleted.await(5, TimeUnit.SECONDS) shouldBe true
        cache["clip"] shouldBe byteArrayOf(1)
    }

    @Test
    fun `concurrent puts gets and clears neither throw nor break the capacity bound`() {
        val cache = VoiceClipCache(limit = 20)
        val workers = 8
        val iterations = 2000
        val pool = Executors.newFixedThreadPool(workers)
        val start = CountDownLatch(1)
        val done = CountDownLatch(workers)
        val failures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())

        repeat(workers) { worker ->
            pool.execute {
                try {
                    start.await()
                    repeat(iterations) { i ->
                        cache.put("clip-$worker-$i", byteArrayOf(i.toByte()))
                        cache["clip-${(worker + 1) % workers}-$i"]
                        if (i % 97 == 0) cache.clear()
                    }
                } catch (error: Throwable) {
                    failures += error
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        val finished = done.await(60, TimeUnit.SECONDS)
        pool.shutdownNow()

        finished shouldBe true
        failures.toList() shouldBe emptyList()
        cache.size().shouldBeLessThanOrEqual(20)
    }
}
