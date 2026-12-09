package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class RouteCancellationPropagationTest {

    @Test
    fun `read route catch-all calling respondMappedError propagates TimeoutCancellationException for OCH-7004`() =
        testApplication {
            application {
                installApiRequestTimeout(timeoutMs = 80L)
                routing {
                    get("/api/test/slow-mapped") {
                        try {
                            delay(500L)
                            call.respondText("too-late")
                        } catch (exc: Throwable) {
                            call.respondMappedError(exc)
                        }
                    }
                }
            }
            val res = createClient { }.get("/api/test/slow-mapped")
            res.status shouldBe HttpStatusCode.ServiceUnavailable
            val code = Json.parseToJsonElement(res.bodyAsText())
                .jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
            code shouldBe "OCH-7004"
        }

    @Test
    fun `respondMappedError rethrows CancellationException instead of returning HTTP 500`() = testApplication {
        var escaped = false
        application {
            routing {
                get("/api/test/cancel-mapped") {
                    try {
                        call.respondMappedError(CancellationException("client aborted"))
                    } catch (_: CancellationException) {
                        escaped = true
                        call.respondText("cancelled", status = HttpStatusCode.RequestTimeout)
                    }
                }
            }
        }
        val res = createClient { }.get("/api/test/cancel-mapped")
        escaped shouldBe true
        res.status shouldBe HttpStatusCode.RequestTimeout
    }

    @Test
    fun `WritePipeline and executeStandardWrite propagate CancellationException instead of mapping OCH-7002`() =
        testApplication {
            val dir = Files.createDirectories(
                Path.of("build", "test-data", "cancel-${System.nanoTime()}").toAbsolutePath(),
            )
            val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
            try {
                val accId = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "取消测试").accountId
                val token = DeviceSessionService(db).issue(accId, "dev-cancel", sessionTtlSeconds = 3600).accessToken
                val rateLimiter = RateLimiter(120)
                val pipeline = WritePipeline(
                    db = db,
                    authResolver = CallerAuthResolver(AgentCredentialService(db), DeviceSessionService(db)),
                    idempotency = WriteIdempotencyService(db),
                    audit = ApiRequestAuditWriter(),
                    rateLimiter = rateLimiter,
                    protectionBus = ResourceProtectionBus(),
                    idempotencyTtlSeconds = 60,
                    retryAfterSeconds = 5,
                    sourceTagEnabled = true,
                )

                shouldThrow<CancellationException> {
                    pipeline.execute(
                        WritePipeline.WriteRequest(
                            pathVersion = SERVER_API_VERSION,
                            headerVersion = SERVER_API_VERSION,
                            requestId = null,
                            endpoint = "POST /api/app/v1/test/cancel",
                            authorization = "Bearer $token",
                            idempotencyKey = "idem-pipe-cancel",
                            client = "test",
                            paramFields = emptyList(),
                            paramsDigestSeed = "",
                        ),
                        String.serializer(),
                    ) {
                        throw CancellationException("pipeline aborted")
                    }
                }

                var routeEscaped = false
                application {
                    routing {
                        post("/api/app/v1/test/write-cancel") {
                            try {
                                call.executeStandardWrite(
                                    pipeline = pipeline,
                                    rateLimiter = rateLimiter,
                                    endpoint = "POST /api/app/v1/test/write-cancel",
                                    paramFields = emptyList(),
                                    paramsDigestSeed = "",
                                    resultSerializer = String.serializer(),
                                ) {
                                    throw CancellationException("write route aborted")
                                }
                            } catch (_: CancellationException) {
                                routeEscaped = true
                                call.respondText("cancelled", status = HttpStatusCode.RequestTimeout)
                            }
                        }
                    }
                }
                val res = createClient { }.post("/api/app/v1/test/write-cancel") {
                    header("Authorization", "Bearer $token")
                    header("X-Openchat-Api-Version", SERVER_API_VERSION)
                    header("X-Openchat-Idempotency-Key", "idem-route-cancel")
                }
                routeEscaped shouldBe true
                res.status shouldBe HttpStatusCode.RequestTimeout
            } finally {
                db.close()
                Files.walk(dir).use { s ->
                    s.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
}
