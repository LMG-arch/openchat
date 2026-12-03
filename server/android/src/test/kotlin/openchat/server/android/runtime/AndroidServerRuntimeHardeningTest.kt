package openchat.server.android.runtime

import openchat.server.android.lifecycle.DeliveryState
import openchat.server.android.lifecycle.OutboxEntry
import openchat.server.android.lifecycle.ServerAddress
import openchat.server.android.store.DataRoot
import openchat.server.android.store.OutboxLoad
import openchat.server.android.store.OutboxStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * D-A-525: Android 内嵌服务端解析严格性、临时文件清理、运行时并发启停与 Android 15+ FGS onTimeout 判据。
 */
class AndroidServerRuntimeHardeningTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `OutboxStore rejects non-numeric sequence corruption instead of treating it as null`() {
        val root = DataRoot.of(tempDir)
        val store = OutboxStore(root)

        assertNull(store.parseLine("msg-1|DELIVERED|corrupt"))
        assertNull(store.parseLine("msg-2|PENDING|abc"))

        Files.createDirectories(root.outboxFile.parent)
        Files.write(root.outboxFile, listOf("msg-1|DELIVERED|corrupt"))
        val inspect = store.inspect()
        assertTrue(inspect is OutboxLoad.Unreadable, "expected Unreadable but got $inspect")
    }

    @Test
    fun `OutboxStore save cleans up temporary file when writing fails`() {
        val root = DataRoot.of(tempDir)
        val store = OutboxStore(
            dataRoot = root,
            writeLines = { path, _ ->
                Files.write(path, "partial-data".toByteArray())
                throw IOException("disk full")
            },
        )

        assertThrows<IOException> {
            store.save(listOf(OutboxEntry("msg-1", DeliveryState.PENDING, null)))
        }
        val tmp = root.outboxFile.resolveSibling("${root.outboxFile.fileName}.tmp")
        assertFalse(Files.exists(tmp), "temporary file should be cleaned up on write failure")
    }

    @Test
    fun `KtorAndroidServerRuntime serializes concurrent start calls without leaking a second engine`() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val createdCount = AtomicInteger(0)
        val runtime = KtorAndroidServerRuntime { _, _ ->
            val idx = createdCount.incrementAndGet()
            object : ServerEngine {
                override fun start() {
                    if (idx == 1) {
                        firstEntered.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                    }
                }

                override fun stop() = Unit
            }
        }
        val address = ServerAddress("127.0.0.1", 18081)
        val module = ServerModule { _ -> }

        val r1 = AtomicReference<ServerStartResult>()
        val r2 = AtomicReference<ServerStartResult>()
        val t1 = thread { r1.set(runtime.start(address, module)) }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

        val t2 = thread { r2.set(runtime.start(address, module)) }
        Thread.sleep(60)
        releaseFirst.countDown()
        t1.join(5_000)
        t2.join(5_000)

        assertEquals(1, createdCount.get(), "concurrent start must not create a second engine")
        assertTrue(r1.get() is ServerStartResult.Started)
        assertTrue(r2.get() is ServerStartResult.Failed)
    }

    @Test
    fun `OpenchatServerService overrides onTimeout for Android 15 dataSync FGS compliance`() {
        val userDir = System.getProperty("user.dir") ?: error("user.dir is not set")
        var dir = File(userDir).absoluteFile
        val relative = "server/android/src/main/kotlin/openchat/server/android/service/OpenchatServerService.kt"
        var sourceFile: File? = null
        while (sourceFile == null) {
            val cand = File(dir, relative)
            if (cand.isFile) sourceFile = cand
            else dir = dir.parentFile ?: error("cannot locate $relative")
        }
        val text = sourceFile.readText(Charsets.UTF_8)
        assertTrue(text.contains("override fun onTimeout("), "missing onTimeout override")
        val body = text.substringAfter("override fun onTimeout(").substringBefore("private fun handleStart")
        assertTrue(body.contains("stopSelf("), "onTimeout must call stopSelf")
        assertTrue(body.contains("ServerLiveState.markStopped()"), "onTimeout must clear live state")
    }
}
