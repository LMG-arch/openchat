package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.LoopbackEndpoint
import openchat.client.android.mode.ServerHostFacts
import openchat.client.android.mode.WILDCARD_HOST
import openchat.client.android.mode.plan
import org.junit.jupiter.api.Test

/**
 * D-A-484 / AC-24: the phone-server page's facts must be derived from the whole
 * [AppState] through one shared helper. These tests exercise the same function the
 * UI calls, so a regression in the state -> facts derivation fails here instead of
 * passing because tests faithfully re-implemented the logic.
 */
class ServerHostPresentationTest {

    @Test
    fun `a client-only state names no listener even when marked running`() {
        val facts = serverHostFactsFor(
            AppState(runModePlan = AppRunMode.CLIENT_ONLY.plan(), localServerRunning = true),
        )

        facts.listeningAddress shouldBe ServerHostFacts.NOT_LISTENING
        facts.reach shouldBe ServerHostFacts.NOT_REACHABLE
    }

    @Test
    fun `a serving plan that has not started this process names no listener`() {
        val facts = serverHostFactsFor(
            AppState(runModePlan = AppRunMode.SERVER_ONLY.plan(), localServerRunning = false),
        )

        facts.listeningAddress shouldBe ServerHostFacts.NOT_STARTED
        facts.reach shouldBe ServerHostFacts.NOT_OPEN
    }

    @Test
    fun `a confirmed server-only start reports the wildcard as LAN reachable`() {
        val facts = serverHostFactsFor(
            AppState(runModePlan = AppRunMode.SERVER_ONLY.plan(), localServerRunning = true),
        )

        facts.listeningAddress shouldBe "$WILDCARD_HOST:${LoopbackEndpoint.DEFAULT_PORT}"
        facts.reach shouldBe "局域网可达（需同一网络）"
    }

    @Test
    fun `a confirmed combined start reports loopback only`() {
        val facts = serverHostFactsFor(
            AppState(runModePlan = AppRunMode.COMBINED.plan(), localServerRunning = true),
        )

        facts.listeningAddress shouldBe "${LoopbackEndpoint.HOST}:${LoopbackEndpoint.DEFAULT_PORT}"
        facts.reach shouldBe "仅本机回环 ${LoopbackEndpoint.HOST}"
    }
}

/**
 * AC-24 source-level wiring guard (D-A-484). Without Compose UI tests this pins the
 * single UI call site to the shared helper, so the wiring cannot be bypassed by a
 * constant or by re-introducing a direct [ServerHostFacts.of] call.
 */
class ServerHostPresentationWiringTest {

    @Test
    fun `the phone server screen derives facts from state through the shared helper`() {
        val source = openchatRootSource()

        source shouldContain "serverHostFactsFor(state)"
        source shouldNotContain "ServerHostFacts.of("
    }

    private fun openchatRootSource(): String {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        val relative = "client/android/src/main/kotlin/openchat/client/android/ui/OpenchatRoot.kt"
        while (true) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: error("cannot locate $relative from ${System.getProperty("user.dir")}")
        }
    }
}
