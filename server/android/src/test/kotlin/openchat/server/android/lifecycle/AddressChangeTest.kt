package openchat.server.android.lifecycle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AddressChangeTest {
    private val bound = ServerAddress("192.168.1.20", 8080)

    @Test
    fun `no previous address means no notice`() {
        val notice = AddressChangeDetector.evaluate(
            previous = null,
            snapshot = NetworkSnapshot(bound = bound, localAddresses = setOf("192.168.1.20")),
        )
        assertEquals(AddressNotice.None, notice)
    }

    @Test
    fun `address still present means no notice`() {
        val notice = AddressChangeDetector.evaluate(
            previous = bound,
            snapshot = NetworkSnapshot(bound = bound, localAddresses = setOf("192.168.1.20", "10.0.0.5")),
        )
        assertEquals(AddressNotice.None, notice)
    }

    @Test
    fun `wildcard and loopback bindings never produce a change notice`() {
        listOf("0.0.0.0", "::", "localhost", "127.0.0.1", "::1").forEach { host ->
            val notice = AddressChangeDetector.evaluate(
                previous = ServerAddress(host, 8080),
                snapshot = NetworkSnapshot(null, emptySet()),
            )
            assertEquals(AddressNotice.None, notice, "host $host must be interface-agnostic")
        }
    }

    @Test
    fun `disappeared address reports candidates excluding loopback`() {
        val notice = AddressChangeDetector.evaluate(
            previous = bound,
            snapshot = NetworkSnapshot(
                bound = null,
                localAddresses = setOf("10.0.0.5", "127.0.0.1", "192.168.1.99", "::1"),
            ),
        )

        val changed = notice as AddressNotice.Changed
        assertEquals(bound, changed.previous)
        assertEquals(listOf("10.0.0.5", "192.168.1.99"), changed.candidates)
        assertTrue(changed.message.contains("服务器身份不变"))
        assertTrue(changed.message.contains("192.168.1.20:8080"))
    }

    @Test
    fun `disappeared address without alternatives says so`() {
        val notice = AddressChangeDetector.evaluate(
            previous = bound,
            snapshot = NetworkSnapshot(bound = null, localAddresses = setOf("127.0.0.1")),
        ) as AddressNotice.Changed

        assertTrue(notice.candidates.isEmpty())
        assertTrue(notice.message.contains("没有可用的局域网地址"))
    }

    @Test
    fun `no change clears a previous address notice`() {
        // The service must clear the subtext when the interface recovers on the same
        // address; keeping the old "unavailable" message would misreport the server (D-A-456).
        assertEquals(null, AddressNotice.None.notificationText())
    }

    @Test
    fun `changed notice exposes its message as the notification text`() {
        val changed = AddressChangeDetector.evaluate(
            previous = bound,
            snapshot = NetworkSnapshot(bound = null, localAddresses = emptySet()),
        ) as AddressNotice.Changed

        assertEquals(changed.message, changed.notificationText())
    }

    @Test
    fun `a start only inherits the notice of a previous failed run`() {
        assertEquals(
            "上次运行未正常停止",
            startAddressNotice(ServerLifecycleState(phase = ServerPhase.FAILED, lastError = "上次运行未正常停止")),
        )
        // A stale error carried alongside a non-FAILED phase must not become a notice for
        // this run, which may bind a completely different address (D-A-456).
        assertEquals(
            null,
            startAddressNotice(ServerLifecycleState(phase = ServerPhase.RUNNING, lastError = "旧地址不可用")),
        )
    }

    @Test
    fun `a network callback never erases the failure reason of a failed run`() {
        // FAILED clears the bound address; every connectivity callback then evaluates to
        // None. That must not wipe the only explanation shown in the notification (D-A-460).
        val reason = startAddressNotice(
            ServerLifecycleState(phase = ServerPhase.FAILED, lastError = "上次运行未正常停止"),
        )

        assertEquals(
            "上次运行未正常停止",
            nextAddressNotice(ServerPhase.FAILED, current = reason, evaluated = AddressNotice.None),
        )
    }

    @Test
    fun `a live run clears the notice when the interface recovers`() {
        assertEquals(
            null,
            nextAddressNotice(ServerPhase.RUNNING, current = "网络地址已不可用", evaluated = AddressNotice.None),
        )
    }

    @Test
    fun `a successful start clears the notice inherited from the failed attempt`() {
        // The RUNNING notification must not keep showing why the previous attempt failed;
        // no network callback is guaranteed to arrive and clear it (D-A-462).
        val inherited = startAddressNotice(
            ServerLifecycleState(phase = ServerPhase.FAILED, lastError = "启动失败：端口被占用"),
        )

        assertEquals(null, startedAddressNotice(inherited))
    }

    @Test
    fun `a successful start clears a live address notice`() {
        val changed = AddressChangeDetector.evaluate(
            previous = bound,
            snapshot = NetworkSnapshot(bound = null, localAddresses = setOf("10.0.0.5")),
        )

        assertEquals(null, startedAddressNotice(changed.notificationText()))
    }

    @Test
    fun `a starting run adopts the current address notice`() {
        val changed = AddressChangeDetector.evaluate(
            previous = bound,
            snapshot = NetworkSnapshot(bound = null, localAddresses = setOf("10.0.0.5")),
        )

        assertEquals(
            changed.notificationText(),
            nextAddressNotice(ServerPhase.STARTING, current = null, evaluated = changed),
        )
    }
}
