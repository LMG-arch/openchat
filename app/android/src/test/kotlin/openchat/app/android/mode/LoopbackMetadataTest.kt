package openchat.app.android.mode

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.client.android.core.ApiResult
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.mode.LoopbackEndpoint
import openchat.server.android.identity.ServerIdentity
import openchat.server.android.lifecycle.ServerAddress
import openchat.server.android.runtime.KtorAndroidServerRuntime
import openchat.server.android.runtime.MetadataServerModule
import openchat.server.android.runtime.ServerMetadataConfig
import openchat.server.android.runtime.ServerStartResult
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI

/**
 * Combined-mode acceptance (T-P7-03): a real Ktor Netty phone server bound to loopback is
 * read back through the production client, proving the same-APK loopback path end to end
 * (spec 10.7). No route other than the registered metadata route is exercised.
 */
class LoopbackMetadataTest {

    private val runtime = KtorAndroidServerRuntime()
    private var baseUrl: String? = null

    @AfterEach
    fun tearDown() {
        runtime.stop()
    }

    private fun startServer(): String {
        val port = ServerSocket(0).use { it.localPort }
        val url = "http://127.0.0.1:$port"
        val identity = ServerIdentity(
            serverId = "0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b",
            certFingerprint = "ab".repeat(32),
        )
        val module = MetadataServerModule(
            identity = identity,
            config = ServerMetadataConfig(),
            baseUrl = { url },
        )
        val result = runtime.start(ServerAddress(LoopbackEndpoint.HOST, port), module)
        (result is ServerStartResult.Started) shouldBe true
        baseUrl = url
        return url
    }

    @Test
    fun `client reads the phone server metadata over loopback`() = kotlinx.coroutines.runBlocking {
        val url = startServer()
        val client = OpenchatApiClient(OpenchatApiClient.defaultHttpClient())

        var last: ApiResult<*>? = null
        repeat(30) {
            val result = client.checkServer(url)
            if (result is ApiResult.Success) {
                result.value.serverId shouldBe "0193a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b"
                result.value.baseUrl shouldBe url
                result.value.certFingerprint shouldBe "ab".repeat(32)
                result.value.contractVersion shouldBe "0.1.0"
                result.value.federation.enabled shouldBe false
                result.value.registration.selfEnabled shouldBe false
                result.value.media.maxFileBytes shouldBe 20L * 1024 * 1024
                return@runBlocking
            }
            last = result
            Thread.sleep(100)
        }
        throw AssertionError("loopback metadata never became readable: $last")
    }

    @Test
    fun `version gate rejects a header that is not the path major`() {
        val url = startServer()
        val response = readWithHeader(url, "0.1.0")
        response.first shouldBe 409
        response.second shouldContain "OCH-4003"
        readWithHeader(url, "v1").first shouldBe 200
    }

    private fun readWithHeader(baseUrl: String, header: String): Pair<Int, String> {
        var last: Throwable? = null
        repeat(30) {
            try {
                val connection = URI("$baseUrl/api/server/v1/metadata").toURL()
                    .openConnection() as HttpURLConnection
                connection.setRequestProperty("X-Openchat-Api-Version", header)
                connection.connectTimeout = 1_000
                connection.readTimeout = 2_000
                val status = connection.responseCode
                val stream = if (status >= 400) connection.errorStream else connection.inputStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                return status to body
            } catch (error: Throwable) {
                last = error
                Thread.sleep(100)
            }
        }
        throw AssertionError("server never answered: $last")
    }
}
