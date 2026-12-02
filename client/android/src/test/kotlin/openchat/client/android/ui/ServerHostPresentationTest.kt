package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import java.io.File
import openchat.client.android.mode.AppRunMode
import openchat.client.android.mode.LoopbackEndpoint
import openchat.client.android.mode.ModeInitStatus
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

    @Test
    fun `a stopped server never keeps a stale ready status`() {
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.SERVER_ONLY.plan(),
                localServerRunning = false,
                modeInit = ModeInitStatus.READY,
            ),
        )

        status shouldBe "未运行"
    }

    @Test
    fun `a running server keeps the ready status`() {
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.SERVER_ONLY.plan(),
                localServerRunning = true,
                modeInit = ModeInitStatus.READY,
            ),
        )

        status shouldBe ModeInitStatus.READY.label
    }

    @Test
    fun `a failed start keeps the failure status`() {
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.SERVER_ONLY.plan(),
                localServerRunning = false,
                modeInit = ModeInitStatus.FAILED,
            ),
        )

        status shouldBe ModeInitStatus.FAILED.label
    }

    @Test
    fun `a live listener outranks a failed probe status`() {
        // D-A-491: D-A-487 keeps the live fact true when only the HTTP probe failed,
        // so the status row must not claim failure next to a live listening address.
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.COMBINED.plan(),
                localServerRunning = true,
                modeInit = ModeInitStatus.FAILED,
            ),
        )

        status shouldBe ModeInitStatus.READY.label
    }

    @Test
    fun `a live server-only listener outranks the permanently starting status`() {
        // D-A-492: SERVER_ONLY has no loopback probe, so modeInit never reaches READY.
        // Once the service reports a bound wildcard listener the status row must not
        // keep saying "初始化中" next to a named listening address.
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.SERVER_ONLY.plan(),
                localServerRunning = true,
                modeInit = ModeInitStatus.STARTING,
            ),
        )

        status shouldBe ModeInitStatus.READY.label
    }

    @Test
    fun `a live listener seeded before any mode init reports ready`() {
        // D-A-492: a cold start seeds the saved serving plan with modeInit IDLE. If the
        // service is already reporting a bound socket, the live fact is the authority.
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.COMBINED.plan(),
                localServerRunning = true,
                modeInit = ModeInitStatus.IDLE,
            ),
        )

        status shouldBe ModeInitStatus.READY.label
    }

    @Test
    fun `a client-only plan never claims a running status`() {
        // D-A-492 guard: serverHostFactsFor names no listener for a client-only plan, so
        // the status row must not pair "就绪" with that "未监听任何端口" address.
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.CLIENT_ONLY.plan(),
                localServerRunning = true,
                modeInit = ModeInitStatus.IDLE,
            ),
        )

        status shouldBe ModeInitStatus.IDLE.label
    }

    @Test
    fun `a client-only state keeps the plain mode-init status`() {
        val status = serverRunStatusFor(
            AppState(
                runModePlan = AppRunMode.CLIENT_ONLY.plan(),
                localServerRunning = false,
                modeInit = ModeInitStatus.IDLE,
            ),
        )

        status shouldBe ModeInitStatus.IDLE.label
    }
}

/**
 * AC-24 source-level wiring guard (D-A-484, hardened by D-A-488). Without Compose UI
 * tests this pins the single UI call site to the shared helper, so the wiring cannot
 * be bypassed by a constant, a whitespace variant, an import alias or a mention that
 * only exists in a comment or string literal.
 */
internal object ServerHostWiring {

    /** Exactly one assignment call to the shared helper, passed the whole state. */
    private val HELPER_CALL = Regex(
        """(?m)^[ \t]*val[ \t]+\w+[ \t]*=[ \t]*serverHostFactsFor\([ \t]*state[ \t]*\)[ \t]*$""",
    )

    /** Exactly two assignment calls: phone-server page and mode-selection page (D-A-490). */
    private val RUN_STATUS_CALL = Regex(
        """(?m)^[ \t]*val[ \t]+\w+[ \t]*=[ \t]*serverRunStatusFor\([ \t]*state[ \t]*\)[ \t]*$""",
    )

    /** Any direct or aliased use of the facts type is a bypass of the helper. */
    private val FACTS_TYPE = Regex("""\bServerHostFacts\b""")

    /** No page may read the raw mode-init label; both status rows use the helper. */
    private val RAW_MODE_INIT_LABEL = Regex("""\bstate\s*\.\s*modeInit\s*\.\s*label\b""")

    fun violations(source: String): List<String> {
        val code = stripCommentsAndStringLiterals(source)
        val problems = mutableListOf<String>()
        val calls = HELPER_CALL.findAll(code).count()
        if (calls != 1) {
            problems += "expected exactly one 'val <name> = serverHostFactsFor(state)' call, found $calls"
        }
        val statusCalls = RUN_STATUS_CALL.findAll(code).count()
        if (statusCalls != 2) {
            problems += "expected exactly two 'val <name> = serverRunStatusFor(state)' calls, found $statusCalls"
        }
        if (FACTS_TYPE.containsMatchIn(code)) {
            problems += "OpenchatRoot must not reference ServerHostFacts directly (bypasses the helper)"
        }
        val rawLabels = RAW_MODE_INIT_LABEL.findAll(code).count()
        if (rawLabels != 0) {
            problems += "state.modeInit.label must not be read directly (both rows use the helper), found $rawLabels"
        }
        return problems
    }

    /**
     * Removes block comments, line comments and double-quoted literals so that a
     * mention in documentation or message text can neither satisfy nor trip the
     * guard. Handles escaped quotes inside literals.
     */
    internal fun stripCommentsAndStringLiterals(source: String): String {
        val noBlockComments = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL).replace(source, " ")
        val out = StringBuilder()
        var inString = false
        var escaped = false
        var inLineComment = false
        for (ch in noBlockComments) {
            when {
                inLineComment -> if (ch == '\n') {
                    inLineComment = false
                    out.append(ch)
                }
                inString -> when {
                    escaped -> { escaped = false }
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                ch == '"' -> inString = true
                ch == '/' && out.isNotEmpty() && out.last() == '/' -> {
                    inLineComment = true
                    out.setLength(out.length - 1)
                }
                else -> out.append(ch)
            }
        }
        return out.toString()
    }
}

class ServerHostPresentationWiringTest {

    @Test
    fun `the phone server screen derives facts from state through the shared helper`() {
        ServerHostWiring.violations(openchatRootSource()) shouldBe emptyList()
    }

    @Test
    fun `a whitespace variant of a direct facts call is rejected`() {
        val source = "val facts = ServerHostFacts . of (state.runModePlan)\n"

        ServerHostWiring.violations(source).isNotEmpty() shouldBe true
    }

    @Test
    fun `a companion import followed by a bare of call is rejected`() {
        val source = """
            import openchat.client.android.mode.ServerHostFacts.Companion.of
            val facts = of(state.runModePlan, running = state.localServerRunning)
        """.trimIndent()

        ServerHostWiring.violations(source).isNotEmpty() shouldBe true
    }

    @Test
    fun `a helper mention only in a comment does not satisfy the guard`() {
        val source = "// val facts = serverHostFactsFor(state)\nval facts = somethingElse(state)\n"

        ServerHostWiring.violations(source).any { it.contains("serverHostFactsFor(state)") } shouldBe true
    }

    @Test
    fun `a single run-status call site is rejected because both pages must use it`() {
        val source = """
            val facts = serverHostFactsFor(state)
            val status = serverRunStatusFor(state)
        """.trimIndent()

        ServerHostWiring.violations(source).any { it.contains("serverRunStatusFor(state)") } shouldBe true
    }

    @Test
    fun `a helper mention only in a string literal does not satisfy the guard`() {
        val source = "val message = \"val facts = serverHostFactsFor(state)\"\n"

        ServerHostWiring.violations(source).any { it.contains("serverHostFactsFor(state)") } shouldBe true
    }

    private fun openchatRootSource(): String {
        val userDir = System.getProperty("user.dir") ?: error("user.dir is not set")
        var dir = File(userDir).absoluteFile
        val relative = "client/android/src/main/kotlin/openchat/client/android/ui/OpenchatRoot.kt"
        while (true) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: error("cannot locate $relative from ${System.getProperty("user.dir")}")
        }
    }
}
