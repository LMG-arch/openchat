package openchat.relay

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress

/**
 * 中继控制面：`/api/relay/v1`（规格 1407「注册、连接、端点、心跳、流量状态；不承载业务明文」）。
 *
 * 契约来源 `contracts/openapi/openchat.relay.v1.yaml`（CHG-021），四条操作：
 * `POST /registrations` / `POST /heartbeats` / `GET /endpoints/current` /
 * `DELETE /registrations/current`。响应统一三段封装 `data` / `meta` / `error`（手册 2.5）。
 *
 * 认证：`relay_credential`。本实现的凭证是**中继运营者配置的共享票据**
 * （进程启动时由 `RELAY_*` 环境变量注入，D-A-132），与业务设备会话 / Agent 凭证 / 管理员令牌
 * 完全分离——三类凭证在中继面一律不认，中继票据在业务面也一律不认（规格 1421 / H13）。
 */
class RelayControlPlane(
    private val registry: RelayRegistry,
    private val credential: String,
    private val version: String = "0.1.0",
    private val onTokenIssued: (serverId: String, token: String) -> Unit = { _, _ -> },
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun applicationModule(): Application.() -> Unit = {
        routing {
            post("/api/relay/v1/registrations") {
                guarded(call) {
                    val body = parseBody(call.receiveText())
                    val registration = registry.register(
                        serverId = body.required("server_id"),
                        identityPublicKey = body.required("identity_public_key"),
                        certificateFingerprint = body.required("certificate_fingerprint"),
                        relayType = body.required("relay_type"),
                        endpointHint = body["endpoint_hint"],
                    )
                    // 票据 → 身份绑定：读面 / 注销面因此可以不带 server_id（SEC-012）
                    bindToken(registration.serverId, registration.tunnelToken)
                    call.respondData(
                        buildJsonObject {
                            put("server_id", registration.serverId)
                            put("tunnel_token", registration.tunnelToken)
                            put("data_endpoint", registration.dataEndpoint)
                            put("lease_seconds", registration.leaseSeconds)
                            put("heartbeat_interval_seconds", registration.heartbeatIntervalSeconds)
                        },
                    )
                }
            }

            post("/api/relay/v1/heartbeats") {
                guarded(call) {
                    val body = parseBody(call.receiveText())
                    val heartbeat = registry.heartbeat(body.required("server_id"))
                    call.respondData(
                        buildJsonObject {
                            put("server_id", heartbeat.serverId)
                            put("state", heartbeat.state.wire)
                            put("lease_expires_at", heartbeat.leaseExpiresAt)
                        },
                    )
                }
            }

            get("/api/relay/v1/endpoints/current") {
                guarded(call) {
                    // 中继票据绑定的是「哪个服务器身份」由 query 显式给出？不——
                    // 契约要求路径不带 server_id（杜绝水平越权）。
                    // 因此 server_id 由票据解析得出：[credentialFor] 的绑定表。
                    val serverId = serverIdOf(call.request.headers["Authorization"])
                    val endpoint = registry.endpoint(serverId)
                    call.respondData(
                        buildJsonObject {
                            put("server_id", endpoint.serverId)
                            put("relay_type", endpoint.relayType)
                            endpoint.endpointHint?.let { put("endpoint_hint", it) }
                            put("state", endpoint.state.wire)
                            put("connections", endpoint.connections)
                            put("bytes_in", endpoint.bytesIn)
                            put("bytes_out", endpoint.bytesOut)
                        },
                    )
                }
            }

            delete("/api/relay/v1/registrations/current") {
                guarded(call) {
                    val serverId = serverIdOf(call.request.headers["Authorization"])
                    val ok = registry.deregister(serverId)
                    call.respondData(
                        buildJsonObject {
                            put("server_id", serverId)
                            put("deregistered", ok)
                        },
                    )
                }
            }
        }
    }

    /**
     * 票据 → 服务器身份。中继票据是**每身份一枚**（注册时签发），因此读 / 注销面可以不带
     * `server_id`；这从形状上消灭了「改个 ID 就读别人端点」的水平越权（SEC-012 先例）。
     */
    private fun bindToken(serverId: String, tunnelToken: String) {
        tokenBindings[tunnelToken] = serverId
        onTokenIssued(serverId, tunnelToken)
    }

    private val tokenBindings = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun serverIdOf(authorization: String?): String {
        val raw = authorization?.removePrefix("Bearer ")?.trim().orEmpty()
        return tokenBindings[raw]
            ?: throw RelayException("OCH-2006", "中继凭证无效", 401)
    }

    private fun parseBody(text: String): Map<String, String?> =
        try {
            json.parseToJsonElement(text).jsonObject.mapValues { (_, v) -> v.jsonPrimitive.contentOrNullSafe() }
        } catch (_: Exception) {
            throw RelayException("OCH-1001", "请求体不是合法 JSON 对象", 422)
        }

    private fun kotlinx.serialization.json.JsonElement.contentOrNullSafe(): String? =
        runCatching { jsonPrimitive.content }.getOrNull()

    private fun Map<String, String?>.required(name: String): String =
        this[name]?.takeIf { it.isNotBlank() }
            ?: throw RelayException("OCH-1001", "缺失必填字段：$name", 422)

    /**
     * 统一守卫：认证 + 版本门 + 错误三段封装。
     *
     * 认证顺序刻意是「先认证再版本门」，与主服务端一致：未认证调用方不应通过错误码差异
     * 探测版本支持情况。
     */
    private suspend fun guarded(
        call: io.ktor.server.application.ApplicationCall,
        block: suspend () -> Unit,
    ) {
        try {
            val auth = call.request.headers["Authorization"]
            val presented = auth?.removePrefix("Bearer ")?.trim().orEmpty()
            if (credential.isNotEmpty() && !RelayRegistry.constantTimeEquals(presented, credential)) {
                throw RelayException("OCH-2006", "中继凭证无效", 401)
            }
            val apiVersion = call.request.headers["X-Openchat-Api-Version"]
            if (apiVersion != null && !apiVersion.startsWith("1.")) {
                throw RelayException("OCH-4003", "契约主版本不受支持", 409)
            }
            block()
        } catch (e: RelayException) {
            respondError(call, e)
        } catch (e: Exception) {
            respondError(call, RelayException("OCH-7001", "中继内部错误", 503))
        }
    }

    private suspend fun respondError(
        call: io.ktor.server.application.ApplicationCall,
        e: RelayException,
    ) {
        val body = buildJsonObject {
            put("data", kotlinx.serialization.json.JsonNull)
            put(
                "meta",
                buildJsonObject {
                    put("request_id", call.request.headers["X-Openchat-Request-Id"] ?: java.util.UUID.randomUUID().toString())
                    put("contract_version", version)
                },
            )
            put(
                "error",
                buildJsonObject {
                    put("code", e.code)
                    put("message", e.message)
                    put("retryable", e.httpStatus == 429 || e.httpStatus == 503)
                    put("doc_url", "https://openchat.local/docs/error-codes#$" + "{e.code}")
                },
            )
        }
        call.respondText(
            text = json.encodeToString(JsonObject.serializer(), body),
            contentType = ContentType.Application.Json,
            status = HttpStatusCode.fromValue(e.httpStatus),
        )
    }

    private suspend fun io.ktor.server.application.ApplicationCall.respondData(data: JsonObject) {
        val body = buildJsonObject {
            put("data", data)
            put(
                "meta",
                buildJsonObject {
                    put("request_id", request.headers["X-Openchat-Request-Id"] ?: java.util.UUID.randomUUID().toString())
                    put("contract_version", version)
                },
            )
            put("error", kotlinx.serialization.json.JsonNull)
        }
        respondText(
            text = json.encodeToString(JsonObject.serializer(), body),
            contentType = ContentType.Application.Json,
            status = HttpStatusCode.OK,
        )
    }
}

/** 启动控制面（返回引擎实例，供测试在随机端口拉起后停止）。 */
fun startRelayControlPlane(
    registry: RelayRegistry,
    credential: String,
    port: Int,
    onTokenIssued: (serverId: String, token: String) -> Unit,
): io.ktor.server.engine.EmbeddedServer<*, *> {
    val plane = RelayControlPlane(registry, credential, onTokenIssued = onTokenIssued)
    val server = embeddedServer(Netty, port = port, host = "127.0.0.1") {
        plane.applicationModule().invoke(this)
    }
    server.start()
    return server
}
