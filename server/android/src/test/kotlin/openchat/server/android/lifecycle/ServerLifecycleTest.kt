package openchat.server.android.lifecycle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerLifecycleTest {
    private val address = ServerAddress("192.168.1.20", 8080)

    private fun running(): ServerLifecycle = ServerLifecycle().apply {
        start(address, userInitiated = true)
        started(address)
    }

    @Test
    fun `background start is refused`() {
        val lifecycle = ServerLifecycle()
        val change = lifecycle.start(address, userInitiated = false)

        assertTrue(change is LifecycleChange.Rejected)
        assertEquals(TransitionRejection.NotUserInitiated, (change as LifecycleChange.Rejected).reason)
        assertEquals(ServerPhase.STOPPED, lifecycle.state.phase)
    }

    @Test
    fun `user start enters starting with requested address`() {
        val lifecycle = ServerLifecycle()
        val change = lifecycle.start(address, userInitiated = true)

        assertTrue(change is LifecycleChange.Applied)
        assertEquals(ServerPhase.STARTING, lifecycle.state.phase)
        assertEquals(address, lifecycle.state.requested)
        assertNull(lifecycle.state.bound)
        assertTrue(lifecycle.state.isActive)
    }

    @Test
    fun `started only applies while starting`() {
        val lifecycle = ServerLifecycle()
        val rejected = lifecycle.started(address) as LifecycleChange.Rejected
        assertEquals(TransitionRejection.UnexpectedPhase(ServerPhase.STOPPED, setOf(ServerPhase.STARTING)), rejected.reason)
    }

    @Test
    fun `running reports bound address`() {
        val lifecycle = running()
        assertEquals(ServerPhase.RUNNING, lifecycle.state.phase)
        assertEquals(address, lifecycle.state.bound)
        assertFalse(lifecycle.state.userStopped)
    }

    @Test
    fun `stop moves running server through stopping`() {
        val lifecycle = running()
        lifecycle.stop()
        assertEquals(ServerPhase.STOPPING, lifecycle.state.phase)
        assertTrue(lifecycle.state.userStopped)

        lifecycle.stopped()
        assertEquals(ServerPhase.STOPPED, lifecycle.state.phase)
        assertNull(lifecycle.state.bound)
    }

    @Test
    fun `stopped only applies while stopping`() {
        val lifecycle = running()
        val rejected = lifecycle.stopped() as LifecycleChange.Rejected
        assertEquals(TransitionRejection.UnexpectedPhase(ServerPhase.RUNNING, setOf(ServerPhase.STOPPING)), rejected.reason)
        assertEquals(ServerPhase.RUNNING, lifecycle.state.phase)
    }

    @Test
    fun `crash leaves failed and never running`() {
        val lifecycle = running()
        lifecycle.crash("引擎异常")

        assertEquals(ServerPhase.FAILED, lifecycle.state.phase)
        assertEquals("引擎异常", lifecycle.state.lastError)
        assertNull(lifecycle.state.bound)
        assertFalse(lifecycle.state.isActive)
        assertFalse(lifecycle.state.userStopped)
    }

    @Test
    fun `crash from stopped is refused`() {
        val lifecycle = ServerLifecycle()
        val change = lifecycle.crash("异常")
        assertTrue(change is LifecycleChange.Rejected)
        assertEquals(ServerPhase.STOPPED, lifecycle.state.phase)
    }

    @Test
    fun `start failure only applies while starting`() {
        val lifecycle = ServerLifecycle()
        lifecycle.start(address, userInitiated = true)
        lifecycle.startFailed("端口被占用")

        assertEquals(ServerPhase.FAILED, lifecycle.state.phase)
        assertEquals("端口被占用", lifecycle.state.lastError)

        val again = lifecycle.startFailed("第二次") as LifecycleChange.Rejected
        assertEquals(TransitionRejection.UnexpectedPhase(ServerPhase.FAILED, setOf(ServerPhase.STARTING)), again.reason)
    }

    @Test
    fun `restart after failure is allowed and advances generation`() {
        val lifecycle = ServerLifecycle()
        lifecycle.start(address, userInitiated = true)
        lifecycle.startFailed("失败")
        val generationBefore = lifecycle.state.generation

        val change = lifecycle.start(address, userInitiated = true)

        assertTrue(change is LifecycleChange.Applied)
        assertEquals(ServerPhase.STARTING, lifecycle.state.phase)
        assertEquals(generationBefore + 1, lifecycle.state.generation)
        assertNull(lifecycle.state.lastError)
    }

    @Test
    fun `second start while active is refused`() {
        val lifecycle = running()
        val change = lifecycle.start(address, userInitiated = true)

        assertTrue(change is LifecycleChange.Rejected)
        assertEquals(TransitionRejection.AlreadyActive, (change as LifecycleChange.Rejected).reason)
        assertEquals(ServerPhase.RUNNING, lifecycle.state.phase)
    }

    @Test
    fun `stop from failed is not stoppable`() {
        val lifecycle = ServerLifecycle()
        lifecycle.start(address, userInitiated = true)
        lifecycle.startFailed("失败")

        val change = lifecycle.stop()
        assertTrue(change is LifecycleChange.Rejected)
        assertEquals(TransitionRejection.NotStoppable, (change as LifecycleChange.Rejected).reason)
    }

    @Test
    fun `rejection does not mutate state`() {
        val lifecycle = running()
        val before = lifecycle.state
        lifecycle.start(address, userInitiated = false)
        assertEquals(before, lifecycle.state)
    }

    @Test
    fun `address parser rejects malformed input`() {
        assertNull(ServerAddress.parse(""))
        assertNull(ServerAddress.parse("192.168.1.20"))
        assertNull(ServerAddress.parse(":8080"))
        assertNull(ServerAddress.parse("host:"))
        assertNull(ServerAddress.parse("host:0"))
        assertNull(ServerAddress.parse("host:70000"))
        assertNull(ServerAddress.parse("host:abc"))
        assertEquals(ServerAddress("192.168.1.20", 8080), ServerAddress.parse(" 192.168.1.20:8080 "))
    }
}
