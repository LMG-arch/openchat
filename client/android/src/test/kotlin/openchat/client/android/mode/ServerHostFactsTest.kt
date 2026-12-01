package openchat.client.android.mode

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * D-A-477 / AC-24: the phone-server page must never name a listener for a plan that
 * starts no local server, and must keep the existing address / reach wording otherwise.
 */
class ServerHostFactsTest {

    @Test
    fun `a client-only plan names no listener and no reach scope`() {
        val facts = ServerHostFacts.of(AppRunMode.CLIENT_ONLY.plan())

        facts.listeningAddress shouldBe ServerHostFacts.NOT_LISTENING
        facts.reach shouldBe ServerHostFacts.NOT_REACHABLE
    }

    @Test
    fun `a server-only plan reports the wildcard as reachable on the LAN`() {
        val facts = ServerHostFacts.of(AppRunMode.SERVER_ONLY.plan())

        facts.listeningAddress shouldBe "$WILDCARD_HOST:${LoopbackEndpoint.DEFAULT_PORT}"
        facts.reach shouldBe "局域网可达（需同一网络）"
    }

    @Test
    fun `a combined plan reports loopback only`() {
        val facts = ServerHostFacts.of(AppRunMode.COMBINED.plan())

        facts.listeningAddress shouldBe "${LoopbackEndpoint.HOST}:${LoopbackEndpoint.DEFAULT_PORT}"
        facts.reach shouldBe "仅本机回环 ${LoopbackEndpoint.HOST}"
    }

    @Test
    fun `a custom port is reflected in the reported address`() {
        val facts = ServerHostFacts.of(AppRunMode.COMBINED.plan(port = 18888), port = 18888)

        facts.listeningAddress shouldBe "${LoopbackEndpoint.HOST}:18888"
    }
}
