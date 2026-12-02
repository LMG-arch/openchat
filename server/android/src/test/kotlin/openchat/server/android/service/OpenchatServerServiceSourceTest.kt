package openchat.server.android.service

import io.kotest.matchers.shouldBe
import java.io.File
import org.junit.jupiter.api.Test

/**
 * AC-24 / D-A495 source-level guard. Without instrumenting the Android service, this
 * pins the retry contract: every accepted start attempt clears the previously published
 * failure, so an identical retry failure is observable instead of being deduped by the
 * failure StateFlow. The clear must precede the first failure exit, otherwise a retry
 * can still strand the status page on the transient "starting" label.
 */
class OpenchatServerServiceSourceTest {
    @Test
    fun `handleStart clears the previous failure before any failure exit`() {
        val body = handleStartBody(serviceSource())

        val clear = body.indexOf("ServerLiveState.clearFailure()")
        (clear >= 0) shouldBe true
        val firstFailureExit = body.indexOf("enterFailed(")
        if (firstFailureExit >= 0) {
            (clear < firstFailureExit) shouldBe true
        }
    }

    @Test
    fun `a handleStart without the clear is rejected`() {
        val source = """
            private fun handleStart(intent: Intent): Int {
                if (lifecycle.state.phase == ServerPhase.RUNNING) {
                    ServerLiveState.markRunning()
                    return START_NOT_STICKY
                }
                enterFailed("监听地址无效或缺失，无法启动")
                return START_NOT_STICKY
            }
        """.trimIndent()

        val body = handleStartBody(source)

        body.contains("ServerLiveState.clearFailure()") shouldBe false
        body.contains("enterFailed(") shouldBe true
    }

    private fun serviceSource(): String {
        val userDir = System.getProperty("user.dir") ?: error("user.dir is not set")
        var dir = File(userDir).absoluteFile
        val relative =
            "server/android/src/main/kotlin/openchat/server/android/service/OpenchatServerService.kt"
        while (true) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: error("cannot locate $relative from ${System.getProperty("user.dir")}")
        }
    }

    /** Extracts the brace-balanced body of handleStart from the given source text. */
    internal fun handleStartBody(source: String): String {
        val signature = Regex("""fun\s+handleStart\s*\(\s*intent\s*:\s*Intent\s*\)\s*:\s*Int\s*\{""")
        val match = signature.find(source) ?: error("handleStart(intent: Intent): Int not found")
        val open = source.indexOf('{', match.range.first)
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, i)
                }
            }
            i++
        }
        error("unbalanced braces in handleStart")
    }
}
