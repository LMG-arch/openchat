package openchat.server.android.runtime

import openchat.server.android.lifecycle.ServerAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerRuntimeTest {
    private val address = ServerAddress("127.0.0.1", 18080)

    private class FakeEngine(private val failOnStart: Boolean = false) : ServerEngine {
        var started = 0
        var stopped = 0

        override fun start() {
            started++
            if (failOnStart) throw IllegalStateException("端口被占用")
        }

        override fun stop() {
            stopped++
        }
    }

    private val module = ServerModule { _ -> }

    @Test
    fun `successful start marks runtime running`() {
        val engine = FakeEngine()
        val runtime = KtorAndroidServerRuntime { _, _ -> engine }

        val result = runtime.start(address, module)

        assertEquals(ServerStartResult.Started(address), result)
        assertTrue(runtime.running)
        assertEquals(1, engine.started)
    }

    @Test
    fun `engine factory receives requested address and module`() {
        var seenAddress: ServerAddress? = null
        var seenModule: ServerModule? = null
        val runtime = KtorAndroidServerRuntime { requested, supplied ->
            seenAddress = requested
            seenModule = supplied
            FakeEngine()
        }

        runtime.start(address, module)

        assertEquals(address, seenAddress)
        assertEquals(module, seenModule)
    }

    @Test
    fun `second start while running is refused`() {
        val engine = FakeEngine()
        val runtime = KtorAndroidServerRuntime { _, _ -> engine }
        runtime.start(address, module)

        val second = runtime.start(address, module)

        assertTrue(second is ServerStartResult.Failed)
        assertEquals(1, engine.started)
        assertTrue(runtime.running)
    }

    @Test
    fun `startup failure leaves runtime stopped`() {
        val engine = FakeEngine(failOnStart = true)
        val runtime = KtorAndroidServerRuntime { _, _ -> engine }

        val result = runtime.start(address, module)

        assertEquals(ServerStartResult.Failed("端口被占用"), result)
        assertFalse(runtime.running)
    }

    @Test
    fun `failed start releases the partially started engine`() {
        // D-A-459: start() may throw after the engine already acquired the port or
        // threads; the runtime must stop that engine instead of only dropping it.
        val engine = FakeEngine(failOnStart = true)
        val runtime = KtorAndroidServerRuntime { _, _ -> engine }

        val result = runtime.start(address, module)

        assertEquals(ServerStartResult.Failed("端口被占用"), result)
        assertFalse(runtime.running)
        assertEquals(1, engine.stopped)
    }

    @Test
    fun `stop releases the engine and allows a new start`() {
        val first = FakeEngine()
        val second = FakeEngine()
        val engines = ArrayDeque(listOf(first, second))
        val runtime = KtorAndroidServerRuntime { _, _ -> engines.removeFirst() }
        runtime.start(address, module)

        runtime.stop()
        assertFalse(runtime.running)
        assertEquals(1, first.stopped)

        val restarted = runtime.start(address, module)
        assertTrue(restarted is ServerStartResult.Started)
        assertTrue(runtime.running)
        assertEquals(1, second.started)
    }

    @Test
    fun `stop without a running engine is a no-op`() {
        val runtime = KtorAndroidServerRuntime { _, _ -> FakeEngine() }
        runtime.stop()
        assertFalse(runtime.running)
    }

    @Test
    fun `module registry exposes installed provider only`() {
        try {
            ServerModuleRegistry.clear()
            assertTrue(ServerModuleRegistry.current() == null)

            ServerModuleRegistry.install { module }
            assertEquals(module, ServerModuleRegistry.current())
        } finally {
            ServerModuleRegistry.clear()
        }
    }
}
