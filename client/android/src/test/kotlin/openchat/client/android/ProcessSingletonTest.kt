package openchat.client.android

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-A-481: the process-scoped view model must be created once. Configuration
 * changes recreate the Activity and its composition; the Application container
 * is what keeps the UI state and the live session in step.
 */
class ProcessSingletonTest {
    @Test
    fun `creates the instance once and always returns it`() {
        val creates = AtomicInteger()
        val singleton = ProcessSingleton {
            creates.incrementAndGet()
            Any()
        }

        val first = singleton.get()
        val second = singleton.get()

        assertSame(first, second)
        creates.get() shouldBe 1
    }

    @Test
    fun `concurrent first access still creates a single instance`() {
        val creates = AtomicInteger()
        val start = CountDownLatch(1)
        val singleton = ProcessSingleton {
            creates.incrementAndGet()
            Any()
        }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..8).map {
                pool.submit {
                    start.await()
                    singleton.get()
                }
            }
            start.countDown()
            val instances = results.map { it.get(10, TimeUnit.SECONDS) }
            instances.forEach { assertSame(instances.first(), it) }
        } finally {
            pool.shutdownNow()
        }
        creates.get() shouldBe 1
    }
}
