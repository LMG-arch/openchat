package openchat.client.android.media

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * D-A-359 regression criteria for SUGGESTION-1.
 *
 * `OrderedImageSelection` is mutated from the upload coroutine (Dispatchers.IO)
 * while navigation, account switch and sign-out clear it on the main thread.
 * These tests force both flows onto one barrier and assert that the container
 * never throws `ConcurrentModificationException` and never observes a torn
 * snapshot. Before the lock in `OrderedImageSelection` they fail; with the lock
 * they pass. Deterministic: no thread sleeps, only a shared start latch.
 */
class ImageSelectionConcurrencyTest {

    private fun image(id: String): PickedImage = PickedImage(
        id = id,
        bytes = "img:$id".toByteArray(Charsets.UTF_8),
        mimeType = "image/jpeg",
        width = 32,
        height = 32,
        displayName = "$id.jpg",
    )

    @Test
    fun `concurrent clear and reader snapshot never corrupts the list`() {
        repeat(ROUNDS) { round ->
            val selection = OrderedImageSelection()
            repeat(3) { selection.add(image("seed-$round-$it")) }

            val start = CountDownLatch(1)
            val done = CountDownLatch(2)
            var failure: Throwable? = null

            val reader = Thread {
                start.await()
                try {
                    repeat(ITERATIONS) {
                        val snapshot = selection.images
                        assertEquals(
                            snapshot.size,
                            snapshot.distinctBy { it.id }.size,
                            "reader observed a duplicated entry",
                        )
                        selection.orderOf("seed-$round-1")
                        selection.size
                        selection.totalBytes
                    }
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    done.countDown()
                }
            }
            val clearer = Thread {
                start.await()
                try {
                    repeat(ITERATIONS) {
                        selection.clear()
                        selection.add(image("churn-$round-$it"))
                    }
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    done.countDown()
                }
            }

            reader.start()
            clearer.start()
            start.countDown()
            assertTrue(done.await(30, TimeUnit.SECONDS), "concurrent clear/read timed out")

            val thrown = failure
            if (thrown != null) {
                throw AssertionError(
                    "concurrent clear/read threw ${thrown::class.simpleName}: ${thrown.message}",
                    thrown,
                )
            }
        }
    }

    @Test
    fun `concurrent add remove clear keeps size consistent with images`() {
        val counter = AtomicInteger()
        repeat(ROUNDS) { round ->
            val selection = OrderedImageSelection()
            repeat(3) { selection.add(image("seed-$round-$it")) }

            val start = CountDownLatch(1)
            val done = CountDownLatch(3)
            var failure: Throwable? = null

            fun worker(body: (Int) -> Unit): Thread = Thread {
                start.await()
                try {
                    repeat(ITERATIONS) { body(counter.incrementAndGet()) }
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    done.countDown()
                }
            }

            val adder = worker { n -> selection.add(image("add-$n")) }
            val remover = worker { selection.remove("seed-$round-0") }
            val clearer = worker { selection.clear() }

            adder.start()
            remover.start()
            clearer.start()
            start.countDown()
            assertTrue(done.await(30, TimeUnit.SECONDS), "concurrent add/remove/clear timed out")

            val thrown = failure
            if (thrown != null) {
                throw AssertionError(
                    "concurrent add/remove/clear threw ${thrown::class.simpleName}: ${thrown.message}",
                    thrown,
                )
            }
            assertEquals(
                selection.images.size,
                selection.size,
                "size drifted away from the image snapshot",
            )
        }
    }

    @Test
    fun `apply and move preserve send order`() {
        val selection = OrderedImageSelection()
        listOf("a", "b", "c").forEach { selection.add(image(it)) }
        assertEquals(listOf("a", "b", "c"), selection.images.map { it.id })

        assertTrue(selection.moveDown("a"))
        assertEquals(listOf("b", "a", "c"), selection.images.map { it.id })

        assertTrue(selection.moveUp("c"))
        assertEquals(listOf("b", "c", "a"), selection.images.map { it.id })

        assertTrue(selection.remove("c"))
        assertEquals(listOf("b", "a"), selection.images.map { it.id })
        assertEquals(0, selection.orderOf("b"))
        assertEquals(1, selection.orderOf("a"))

        val application = selection.apply(
            ImagePickOutcome.Picked(listOf(image("d"), image("b"))),
        )
        assertEquals(listOf(2), application.added)
        assertEquals(1, application.duplicates)
        assertEquals(listOf("b", "a", "d"), selection.images.map { it.id })
    }

    private companion object {
        const val ROUNDS = 40
        const val ITERATIONS = 200
    }
}
