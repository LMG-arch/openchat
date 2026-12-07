package openchat.server.android.runtime

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.net.URI
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.ApiVersions
import openchat.contracts.OpenchatJson
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.ErrorBody
import openchat.contracts.model.FederationStatus
import openchat.contracts.model.MediaLimits
import openchat.contracts.model.Meta
import openchat.contracts.model.RegistrationPolicy
import openchat.contracts.model.ServerMetadata
import openchat.server.android.identity.ServerIdentity
import openchat.server.android.identity.ServerIdentityStore
import openchat.server.android.lifecycle.ServerAddress

/**
 * Values the phone server publishes at `GET /api/server/v1/metadata` (FG-01 / spec 10.5).
 *
 * The first version of the phone server has no self-registration, no federation and no
 * pluggable adapters, so the conservative constants are part of the contract evidence, not
 * tunables. Media limits mirror the registered CFG defaults (20 MiB / 60 s / 1 GiB).
 */
data class ServerMetadataConfig(
    val displayName: String = "星语手机服务器",
    val serverVersion: String = "0.1.0",
    val contractVersion: String = "0.1.0",
    val mediaMaxFileBytes: Long = 20L * 1024 * 1024,
    val mediaMaxVoiceSeconds: Long = 60,
    val storageBytesPerAccount: Long = 1024L * 1024 * 1024,
    val selfRegistrationEnabled: Boolean = false,
    val federationDisabledNoticeEnabled: Boolean = true,
)

/**
 * The base URL is only known once the foreground service binds an address, so the module
 * reads it through a holder instead of freezing a stale value at process start. Wildcard
 * bindings advertise the loopback alias: it is always reachable from the same device and
 * never claims a LAN address that might not exist.
 */
object ServerMetadataRuntime {
    const val DEFAULT_BASE_URL = "http://127.0.0.1:17650"

    @Volatile
    var baseUrl: String = DEFAULT_BASE_URL

    fun updateFor(address: ServerAddress) {
        baseUrl = when (address.host) {
            "0.0.0.0", "::", "[::]" -> "http://127.0.0.1:${address.port}"
            else -> "http://${address.display}"
        }
    }
}

/**
 * Installs exactly the registered metadata route. No other route, field or error code is
 * introduced here: the route comes from `contracts/routes.allowlist.yaml` (FG-01) and the
 * three-part envelope / version gate mirror manual 2.3 / 2.4.
 */
class MetadataServerModule(
    private val identity: ServerIdentity,
    private val config: ServerMetadataConfig = ServerMetadataConfig(),
    private val baseUrl: () -> String = { ServerMetadataRuntime.baseUrl },
) : ServerModule {

    override fun install(application: Application) {
        application.installAndroidOpenchatCors()
        application.routing {
            route(ApiVersions.SERVER_V1) {
                get("/metadata") {
                    val headerVersion = call.request.headers["X-Openchat-Api-Version"]
                    if (headerVersion != SERVER_API_VERSION) {
                        call.respondError(OchErrorCode.OCH_4003) {
                            "X-Openchat-Api-Version 头缺失或与路径主版本 $SERVER_API_VERSION 不一致: " +
                                (headerVersion ?: "<缺失>")
                        }
                        return@get
                    }
                    val metadata = metadata()
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(
                            requestId = call.request.headers["X-Openchat-Request-Id"]
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?: ServerIdentityStore.newServerId(System.currentTimeMillis()),
                            apiVersion = SERVER_API_VERSION,
                            serverId = metadata.serverId,
                        ),
                        metadata,
                        ServerMetadata.serializer(),
                    )
                }
            }
        }
    }

    fun metadata(): ServerMetadata = ServerMetadata(
        serverId = identity.serverId,
        displayName = config.displayName,
        baseUrl = baseUrl(),
        certFingerprint = identity.certFingerprint,
        serverVersion = config.serverVersion,
        contractVersion = config.contractVersion,
        federation = FederationStatus(
            enabled = false,
            disabledNoticeEnabled = config.federationDisabledNoticeEnabled,
        ),
        registration = RegistrationPolicy(
            selfEnabled = config.selfRegistrationEnabled,
            method = null,
            dailyQuotaPerSource = null,
        ),
        media = MediaLimits(
            maxFileBytes = config.mediaMaxFileBytes,
            maxVoiceSeconds = config.mediaMaxVoiceSeconds,
            storageBytesPerAccount = config.storageBytesPerAccount,
        ),
        transcription = null,
        push = null,
        relay = null,
    )

    private companion object {
        /** Path major version (manual 2.1): the header must carry the same value. */
        const val SERVER_API_VERSION = "v1"
    }
}

private suspend fun ApplicationCall.respondEnvelope(
    status: HttpStatusCode,
    meta: Meta,
    data: ServerMetadata,
    serializer: KSerializer<ServerMetadata>,
) {
    val body = OpenchatJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("data", OpenchatJson.encodeToJsonElement(serializer, data))
            put("meta", OpenchatJson.encodeToJsonElement(Meta.serializer(), meta))
            put("error", JsonNull)
        },
    )
    respondText(body, ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.respondError(
    code: OchErrorCode,
    details: JsonElement? = null,
    message: () -> String,
) {
    val errorBody = ErrorBody(
        code = code.code,
        message = message(),
        details = details,
        retryable = code.retryable,
        retryAfterSeconds = null,
        docUrl = "contracts/generated/docs/api/errors.md#${code.code.lowercase()}",
    )
    val body = OpenchatJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("data", JsonNull)
            put(
                "meta",
                OpenchatJson.encodeToJsonElement(
                    Meta.serializer(),
                    Meta(
                        requestId = request.headers["X-Openchat-Request-Id"]
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: ServerIdentityStore.newServerId(System.currentTimeMillis()),
                        apiVersion = "v1",
                    ),
                ),
            )
            put("error", OpenchatJson.encodeToJsonElement(ErrorBody.serializer(), errorBody))
        },
    )
    respondText(body, ContentType.Application.Json, HttpStatusCode.fromValue(code.httpStatus))
}

private const val ANDROID_ALLOWED_CORS_METHODS = "GET, POST, PUT, PATCH, DELETE, OPTIONS"
private const val ANDROID_ALLOWED_CORS_HEADERS =
    "Authorization, Content-Type, X-Openchat-Api-Version, X-Openchat-Request-Id, X-Openchat-Idempotency-Key, X-Openchat-Client"
private const val ANDROID_EXPOSED_CORS_HEADERS = "X-Openchat-Request-Id, X-Openchat-Api-Version"

/**
 * 校验浏览器请求手机内置服务器时的 CORS `Origin` 头（仅允许合法 `http://` / `https://` 源）。
 */
internal fun isAllowedAndroidCorsOrigin(origin: String?): Boolean {
    if (origin.isNullOrBlank()) return false
    if (origin.any { it == '\r' || it == '\n' || it.isWhitespace() }) return false
    val uri = runCatching { URI(origin) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "http" && scheme != "https") return false
    if (uri.host.isNullOrBlank()) return false
    if (uri.rawUserInfo != null) return false
    if (!uri.rawPath.isNullOrEmpty()) return false
    if (uri.rawQuery != null || uri.rawFragment != null) return false
    return true
}

/**
 * 为手机内置服务器安装零依赖 CORS 支持，允许桌面端通过局域网地址探测并连接手机服务器。
 */
internal fun Application.installAndroidOpenchatCors() {
    intercept(ApplicationCallPipeline.Plugins) {
        val origin = call.request.headers[HttpHeaders.Origin]?.trim()
        if (isAllowedAndroidCorsOrigin(origin) && call.response.headers[HttpHeaders.AccessControlAllowOrigin] == null) {
            call.response.headers.append(HttpHeaders.AccessControlAllowOrigin, origin!!, safeOnly = false)
            call.response.headers.append(HttpHeaders.Vary, HttpHeaders.Origin, safeOnly = false)
            call.response.headers.append(HttpHeaders.AccessControlAllowMethods, ANDROID_ALLOWED_CORS_METHODS, safeOnly = false)
            call.response.headers.append(HttpHeaders.AccessControlAllowHeaders, ANDROID_ALLOWED_CORS_HEADERS, safeOnly = false)
            call.response.headers.append(HttpHeaders.AccessControlExposeHeaders, ANDROID_EXPOSED_CORS_HEADERS, safeOnly = false)
            call.response.headers.append(HttpHeaders.AccessControlMaxAge, "600", safeOnly = false)
        }
        if (call.request.httpMethod == HttpMethod.Options) {
            if (!call.response.isCommitted) {
                call.respond(HttpStatusCode.NoContent)
            }
            finish()
            return@intercept
        }
        proceed()
    }
}
