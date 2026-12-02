package openchat.server.android.lifecycle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * D-A-515: the network callback thread and the main thread both mutate the notification
 * subtext. A callback whose transform read the old value must not be able to overwrite a
 * failure reason published meanwhile.
 */
class AddressNoticeHolderTest {
    @Test
    fun `a failure published during an in-flight callback update wins`() {
        val holder = AddressNoticeHolder(initial = "旧地址提示")
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        val setReturned = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()

        // Callback thread: reads the old notice, then parks "after the read, before the write".
        val callback = Thread {
            runCatching {
                holder.update { current ->
                    read.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    current
                }
            }.onFailure { failure.set(it) }
        }
        callback.start()
        assertTrue(read.await(5, TimeUnit.SECONDS))

        // Main thread publishes the failure reason while the transform is parked.
        val main = Thread {
            runCatching { holder.set("启动失败：端口被占用") }
                .onFailure { failure.set(it) }
            setReturned.countDown()
        }
        main.start()

        // With one monitor the set must wait for the update to finish; without it the set
        // completes immediately and the parked update later restores the stale notice.
        assertFalse(
            setReturned.await(200, TimeUnit.MILLISECONDS),
            "set must wait for the in-flight update instead of racing it",
        )
        release.countDown()
        callback.join(5_000)
        main.join(5_000)

        failure.get()?.let { throw AssertionError("worker failed", it) }
        assertEquals("启动失败：端口被占用", holder.value)
    }

    @Test
    fun `update applies to the latest value and returns it`() {
        val holder = AddressNoticeHolder(initial = "旧")
        val result = holder.update { current -> (current ?: "") + "新" }

        assertEquals("旧新", result)
        assertEquals("旧新", holder.value)
    }

    @Test
    fun `set replaces the value and clear releases it`() {
        val holder = AddressNoticeHolder(initial = "旧")
        holder.set("失败原因")
        assertEquals("失败原因", holder.value)
        holder.set(null)
        assertEquals(null, holder.value)
    }

    @Test
    fun `sequential updates keep their order`() {
        val holder = AddressNoticeHolder()
        holder.update { "第一" }
        holder.update { current -> current + "第二" }
        holder.set("失败")
        holder.update { current -> current + "第三" }

        assertEquals("失败第三", holder.value)
    }
}
