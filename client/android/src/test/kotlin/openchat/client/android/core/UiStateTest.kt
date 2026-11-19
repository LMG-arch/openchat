package openchat.client.android.core

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class UiStateTest {
    @Test
    fun `all six states are expressible`() {
        val states: List<UiState<*>> = listOf(
            UiState.Loading,
            UiState.Content("x"),
            UiState.Empty,
            UiState.Failure("bad", "OCH-1007"),
            UiState.Offline("no network"),
            UiState.PermissionDenied,
        )
        states.size shouldBe 6
        states.toSet().size shouldBe 6
    }

    @Test
    fun `network failure maps to offline`() {
        ApiFailure.Network("boom").toUiState().shouldBeInstanceOf<UiState.Offline>()
    }

    @Test
    fun `unauthorized and forbidden map to permission denied`() {
        ApiFailure.Unauthorized("expired", "OCH-2001").toUiState() shouldBe UiState.PermissionDenied
        ApiFailure.Forbidden("blocked", "OCH-3004").toUiState() shouldBe UiState.PermissionDenied
    }

    @Test
    fun `version gate and server errors stay visible failures with code`() {
        val gate = ApiFailure.VersionIncompatible("upgrade required", "OCH-4003").toUiState() as UiState.Failure
        gate.code shouldBe "OCH-4003"

        val server = ApiFailure.Server(500, "OCH-9001", "internal").toUiState() as UiState.Failure
        server.code shouldBe "OCH-9001"
    }

    @Test
    fun `decode failure is a failure not a blank page`() {
        ApiFailure.Decode("bad json").toUiState().shouldBeInstanceOf<UiState.Failure>()
    }

    @Test
    fun `submit guard rejects concurrent and repeated submits and releases after`() = runBlocking {
        val guard = SubmitGuard()
        guard.tryBegin() shouldBe true
        guard.tryBegin() shouldBe false
        guard.end()
        guard.tryBegin() shouldBe true
        guard.end()

        var executed = 0
        guard.run { executed++ }
        executed shouldBe 1
        guard.isSubmitting shouldBe false
    }

    @Test
    fun `submit guard rejects duplicate runner while in flight`() = runBlocking {
        val guard = SubmitGuard()
        guard.tryBegin() shouldBe true
        val rejected = runCatching { guard.run { 1 } }.exceptionOrNull()
        rejected.shouldBeInstanceOf<DuplicateSubmitBlocked>()
        guard.end()
    }

    @Test
    fun `uuid v7 has version and variant bits`() {
        val id = UuidV7.newId()
        id.length shouldBe 36
        id[14] shouldBe '7'
        (id[19] in "89ab") shouldBe true
    }
}
