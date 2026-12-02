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
     * Removes block comments (including Kotlin's nested comments), line comments,
     * single-line string literals and char literals so that a mention in
     * documentation or message text can neither satisfy nor trip the guard.
     * Triple-quoted raw strings are lexed as their own mode (an inner lone quote
     * does not terminate them; only a run of three or more consecutive quotes does,
     * with any surplus leading quotes belonging to the content), and `${...}`
     * template expressions are treated as
     * code because they are evaluated. Code is copied verbatim apart from one
     * separator space wherever a literal or block comment was removed.
     */
    internal fun stripCommentsAndStringLiterals(source: String): String = Lexer(source).run()

    private class Lexer(private val source: String) {
        private val out = StringBuilder()
        private var i = 0

        fun run(): String {
            while (i < source.length) step()
            return out.toString()
        }

        private fun peek(offset: Int): Char? = source.getOrNull(i + offset)

        private fun step() {
            val ch = source[i]
            when {
                ch == '/' && peek(1) == '/' -> lineComment()
                ch == '/' && peek(1) == '*' -> blockComment()
                ch == '"' -> stringLiteral()
                ch == '\'' -> charLiteral()
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }

        private fun lineComment() {
            while (i < source.length && source[i] != '\n') i++
        }

        private fun blockComment() {
            out.append(' ')
            var depth = 0
            while (i < source.length) {
                when {
                    source[i] == '/' && peek(1) == '*' -> {
                        depth++
                        i += 2
                    }
                    source[i] == '*' && peek(1) == '/' -> {
                        depth--
                        i += 2
                        if (depth == 0) return
                    }
                    else -> i++
                }
            }
        }

        private fun stringLiteral() {
            out.append(' ')
            if (peek(1) == '"' && peek(2) == '"') {
                i += 3
                rawStringBody()
                return
            }
            i++
            var escaped = false
            while (i < source.length) {
                val ch = source[i]
                when {
                    escaped -> {
                        escaped = false
                        i++
                    }
                    ch == '\\' -> {
                        escaped = true
                        i++
                    }
                    ch == '"' -> {
                        i++
                        return
                    }
                    ch == '$' && peek(1) == '{' -> {
                        i += 2
                        templateExpression()
                    }
                    else -> i++
                }
            }
        }

        private fun rawStringBody() {
            while (i < source.length) {
                when {
                    source[i] == '"' -> {
                        // Count the whole run of consecutive quotes. A run of three or
                        // more ends the raw string, and when n > 3 the leading n - 3
                        // quotes are content (e.g. `"""abc""""` holds one content quote).
                        var count = 0
                        while (i + count < source.length && source[i + count] == '"') {
                            count++
                        }
                        i += count
                        if (count >= 3) return
                    }
                    source[i] == '$' && peek(1) == '{' -> {
                        i += 2
                        templateExpression()
                    }
                    else -> i++
                }
            }
        }

        private fun templateExpression() {
            var depth = 1
            while (i < source.length && depth > 0) {
                val ch = source[i]
                when {
                    ch == '{' -> {
                        depth++
                        out.append(ch)
                        i++
                    }
                    ch == '}' -> {
                        depth--
                        if (depth > 0) out.append(ch)
                        i++
                    }
                    ch == '"' -> stringLiteral()
                    ch == '\'' -> charLiteral()
                    ch == '/' && peek(1) == '/' -> lineComment()
                    ch == '/' && peek(1) == '*' -> blockComment()
                    else -> {
                        out.append(ch)
                        i++
                    }
                }
            }
        }

        private fun charLiteral() {
            out.append(' ')
            i++
            var escaped = false
            while (i < source.length) {
                val ch = source[i]
                when {
                    escaped -> {
                        escaped = false
                        i++
                    }
                    ch == '\\' -> {
                        escaped = true
                        i++
                    }
                    ch == '\'' -> {
                        i++
                        return
                    }
                    else -> i++
                }
            }
        }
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

        ServerHostWiring.violations(source).any {
            it.contains("must not reference ServerHostFacts directly")
        } shouldBe true
    }

    @Test
    fun `a companion import followed by a bare of call is rejected`() {
        val source = """
            import openchat.client.android.mode.ServerHostFacts.Companion.of
            val facts = of(state.runModePlan, running = state.localServerRunning)
        """.trimIndent()

        ServerHostWiring.violations(source).any {
            it.contains("must not reference ServerHostFacts directly")
        } shouldBe true
    }

    @Test
    fun `a helper mention embedded in a raw string with an inner quote does not satisfy the guard`() {
        val source = """
            val message = ""${'"'}a raw string with an inner quote "
            val facts = serverHostFactsFor(state)
            val left = serverRunStatusFor(state)
            val right = serverRunStatusFor(state)""${'"'}
        """.trimIndent()

        ServerHostWiring.violations(source).any {
            it.contains("serverHostFactsFor(state)")
        } shouldBe true
    }

    @Test
    fun `a raw string whose content ends with a quote does not swallow the real wiring`() {
        // Kotlin's `"""abc""""` is one content quote followed by the closing triple;
        // the lexer must consume the whole trailing run. Leaving the fourth quote
        // behind would open a new string that eats the wiring rows below.
        val source = "val note = \"\"\"abc\"\"\"\"\n" +
            "val facts = serverHostFactsFor(state)\n" +
            "val left = serverRunStatusFor(state)\n" +
            "val right = serverRunStatusFor(state)\n"

        ServerHostWiring.violations(source) shouldBe emptyList()
    }

    @Test
    fun `a helper mention after a nested block comment does not satisfy the guard`() {
        val source = """
            /* outer /* inner */ val facts = serverHostFactsFor(state)
            val left = serverRunStatusFor(state)
            val right = serverRunStatusFor(state) */
        """.trimIndent()

        ServerHostWiring.violations(source).any {
            it.contains("serverHostFactsFor(state)")
        } shouldBe true
    }

    @Test
    fun `a char literal containing a quote does not swallow the real wiring`() {
        val source = """
            val quote = '"'
            val facts = serverHostFactsFor(state)
            val left = serverRunStatusFor(state)
            val right = serverRunStatusFor(state)
        """.trimIndent()

        ServerHostWiring.violations(source) shouldBe emptyList()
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
