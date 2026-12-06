package openchat.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.AdminAccountAuthDetail
import openchat.contracts.model.AdminAccountPage
import openchat.contracts.model.AdminAccountStatus
import openchat.contracts.model.AdminAccountSummary
import openchat.contracts.model.AdminActorType
import openchat.contracts.model.AdminAgentCredentialStatus
import openchat.contracts.model.AdminAgentCredentialView
import openchat.contracts.model.AdminAuditLogItem
import openchat.contracts.model.AdminAuditLogPage
import openchat.contracts.model.AdminDailyTrendPoint
import openchat.contracts.model.AdminDeviceSessionStatus
import openchat.contracts.model.AdminDeviceSessionView
import openchat.contracts.model.AdminDomainStats
import openchat.contracts.model.AdminGroupPage
import openchat.contracts.model.AdminGroupSummary
import openchat.contracts.model.AdminInviteIssueRequest
import openchat.contracts.model.AdminInviteIssued
import openchat.contracts.model.AdminInviteMethod
import openchat.contracts.model.AdminInvitePage
import openchat.contracts.model.AdminInviteStatus
import openchat.contracts.model.AdminInviteView
import openchat.contracts.model.AdminRevokeAllResult
import openchat.contracts.model.AdminRuntimeInfo
import openchat.contracts.model.AdminRuntimeLimits
import openchat.contracts.model.AdminServerDashboard
import openchat.contracts.model.ClientDisplayConfig
import openchat.contracts.model.ClientDisplayConfigPatchRequest
import openchat.contracts.model.GroupStatus
import openchat.contracts.model.Meta
import openchat.contracts.model.PresenceState
import openchat.contracts.model.RegisterChannel
import openchat.contracts.model.Source
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.carriedErrorCode
import openchat.core.servermeta.FrontendControlStore
import openchat.core.servermeta.FrontendControlValidationException
import openchat.core.servermeta.ServerMetadataService
import openchat.governance.AdminAuthService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import openchat.registration.InviteNotFoundException
import openchat.registration.RegistrationInviteService
import openchat.registration.VerificationMethod
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset

private const val ADMIN_CONTROL_API_VERSION = "v1"
private const val DEFAULT_INVITE_TTL_SECONDS = 604_800L

/**
 * 服务器控制中心管理面 HTTP 路由（D-A-542 CHG-029 / D-A-543 CHG-030 / FG-18 / H08）：
 * - `GET /api/admin/v1/server/dashboard`：运行态、磁盘占用、全站业务统计、运行阈值、前端展示配置与 7 日趋势；
 * - `GET/PATCH /api/admin/v1/server/client-config`：前端内容与展示实时控制（持久化于 `settings/frontend-control.json`）；
 * - `GET /api/admin/v1/accounts`：脱密账号总览；
 * - `GET /api/admin/v1/accounts/{account_id}/sessions`：指定账号脱密设备会话与 Agent 凭证清单；
 * - `POST /api/admin/v1/accounts/{account_id}/revoke-all`：强制全端下线（撤销会话 + 吊销凭证并广播断链）；
 * - `GET /api/admin/v1/groups`：群组全景（群资料与成员数，不读取群消息正文）；
 * - `GET/POST /api/admin/v1/registration/invites` & `DELETE /invites/{invite_id}`：邀请码管理闭环；
 * - `GET /api/admin/v1/audit/logs`：脱密 `api_request` 审计流。
 *
 * 严格遵循 H08：仅接受管理员令牌，任何设备会话与 Agent 凭证均返回 `401 OCH-2001`。
 */
fun Route.adminControlV1(
    db: SqliteDatabase,
    adminAuth: AdminAuthService,
    metadataService: ServerMetadataService,
    frontendControl: FrontendControlStore,
    deviceSessions: DeviceSessionService,
    agentCredentials: AgentCredentialService,
    registrationInvites: RegistrationInviteService,
    runtimeLimits: AdminRuntimeLimits,
    logLevel: String,
    startedAt: String,
    startedNano: Long,
    cursorCodec: OpaqueCursorCodec,
    readDefaultLimit: Int,
    maxLimit: Int,
) {
    val audit = ApiRequestAuditWriter()

    route("/api/admin/v1") {

        // ---- GET /server/dashboard ----
        get("/server/dashboard") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, emptySet())
                adminAuth.verifyToken(call.request.headers["Authorization"])
                val now = UtcClock.now()
                val dashboard = AdminServerDashboard(
                    generatedAt = now,
                    metadata = metadataService.metadata(),
                    runtime = collectRuntimeInfo(db, logLevel, startedAt, startedNano),
                    stats = queryDomainStats(db, now),
                    limits = runtimeLimits,
                    clientConfig = frontendControl.current(),
                    dailyTrends = queryDailyTrends(db, now, days = 7),
                )
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = resolveRequestId(call), apiVersion = ADMIN_CONTROL_API_VERSION),
                    dashboard,
                    AdminServerDashboard.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /server/client-config ----
        get("/server/client-config") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, emptySet())
                adminAuth.verifyToken(call.request.headers["Authorization"])
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = resolveRequestId(call), apiVersion = ADMIN_CONTROL_API_VERSION),
                    frontendControl.current(),
                    ClientDisplayConfig.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- PATCH /server/client-config ----
        patch("/server/client-config") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, emptySet())
                val requestId = resolveRequestId(call)
                val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                val client = call.request.headers["X-Openchat-Client"]
                val principal = adminAuth.verifyToken(call.request.headers["Authorization"])
                val body = parseJsonBody(call, ClientDisplayConfigPatchRequest.serializer())
                val now = UtcClock.now()
                val (updated, changedFields) = try {
                    frontendControl.patch(body)
                } catch (exc: FrontendControlValidationException) {
                    val mapped = RouteInputException(exc.message ?: "输入校验失败", OchErrorCode.OCH_1007)
                    recordFailureAuditQuietly(
                        db,
                        audit,
                        adminControlAuditRecord(
                            requestId, principal.credentialRef, "PATCH /api/admin/v1/server/client-config",
                            carriedCode(mapped), idempotencyKey, client, emptyList(), now,
                        ),
                    )
                    throw mapped
                }
                recordSuccessAuditQuietly(
                    db,
                    audit,
                    adminControlAuditRecord(
                        requestId, principal.credentialRef, "PATCH /api/admin/v1/server/client-config",
                        "ok", idempotencyKey, client, changedFields, now,
                    ),
                )
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = requestId, apiVersion = ADMIN_CONTROL_API_VERSION),
                    updated,
                    ClientDisplayConfig.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /accounts ----
        get("/accounts") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, setOf("q", "actor_type", "status", "cursor", "limit"))
                adminAuth.verifyToken(call.request.headers["Authorization"])
                val limit = parseLimitParam(call, readDefaultLimit, maxLimit)
                val q = call.request.queryParameters["q"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.also { if (it.length > 64) throw RouteInputException("q 长度不能超过 64", OchErrorCode.OCH_1007) }
                val actorType = call.request.queryParameters["actor_type"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { raw ->
                        when (raw) {
                            "human" -> raw
                            "ai" -> raw
                            else -> throw RouteInputException("actor_type 取值越界: $raw", OchErrorCode.OCH_1007)
                        }
                    }
                val status = call.request.queryParameters["status"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { raw ->
                        when (raw) {
                            "active", "deactivating", "deactivated" -> raw
                            else -> throw RouteInputException("status 取值越界: $raw", OchErrorCode.OCH_1007)
                        }
                    }
                val cursorFields = call.request.queryParameters["cursor"]
                    ?.takeIf { it.isNotBlank() }?.let { cursorCodec.decode(it) }
                val cursorPair = cursorFields?.let { fields ->
                    val ts = fields["created_at"] ?: throw RouteInputException("游标缺少 created_at", OchErrorCode.OCH_4004)
                    val id = fields["account_id"] ?: throw RouteInputException("游标缺少 account_id", OchErrorCode.OCH_4004)
                    ts to id
                }
                val page = queryAccountsPage(db, UtcClock.now(), q, actorType, status, limit, cursorPair, cursorCodec)
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = resolveRequestId(call), apiVersion = ADMIN_CONTROL_API_VERSION),
                    page,
                    AdminAccountPage.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /audit/logs ----
        get("/audit/logs") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, setOf("source", "result", "cursor", "limit"))
                adminAuth.verifyToken(call.request.headers["Authorization"])
                val limit = parseLimitParam(call, readDefaultLimit, maxLimit)
                val source = call.request.queryParameters["source"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { raw ->
                        when (raw) {
                            "app", "agent", "web", "admin" -> raw
                            else -> throw RouteInputException("source 取值越界: $raw", OchErrorCode.OCH_1007)
                        }
                    }
                val resultFilter = call.request.queryParameters["result"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.also { if (it.length > 64) throw RouteInputException("result 长度不能超过 64", OchErrorCode.OCH_1007) }
                val cursorFields = call.request.queryParameters["cursor"]
                    ?.takeIf { it.isNotBlank() }?.let { cursorCodec.decode(it) }
                val cursorPair = cursorFields?.let { fields ->
                    val ts = fields["occurred_at"] ?: throw RouteInputException("游标缺少 occurred_at", OchErrorCode.OCH_4004)
                    val id = fields["request_id"] ?: throw RouteInputException("游标缺少 request_id", OchErrorCode.OCH_4004)
                    ts to id
                }
                val page = queryAuditLogsPage(db, source, resultFilter, limit, cursorPair, cursorCodec)
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = resolveRequestId(call), apiVersion = ADMIN_CONTROL_API_VERSION),
                    page,
                    AdminAuditLogPage.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /groups ----
        get("/groups") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, setOf("q", "status", "cursor", "limit"))
                adminAuth.verifyToken(call.request.headers["Authorization"])
                val limit = parseLimitParam(call, readDefaultLimit, maxLimit)
                val q = call.request.queryParameters["q"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.also { if (it.length > 64) throw RouteInputException("q 长度不能超过 64", OchErrorCode.OCH_1007) }
                val status = call.request.queryParameters["status"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { raw ->
                        when (raw) {
                            "active", "dissolved" -> raw
                            else -> throw RouteInputException("status 取值越界: $raw", OchErrorCode.OCH_1007)
                        }
                    }
                val cursorFields = call.request.queryParameters["cursor"]
                    ?.takeIf { it.isNotBlank() }?.let { cursorCodec.decode(it) }
                val cursorPair = cursorFields?.let { fields ->
                    val ts = fields["created_at"] ?: throw RouteInputException("游标缺少 created_at", OchErrorCode.OCH_4004)
                    val id = fields["conversation_id"] ?: throw RouteInputException("游标缺少 conversation_id", OchErrorCode.OCH_4004)
                    ts to id
                }
                val page = queryGroupsPage(db, q, status, limit, cursorPair, cursorCodec)
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = resolveRequestId(call), apiVersion = ADMIN_CONTROL_API_VERSION),
                    page,
                    AdminGroupPage.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /accounts/{account_id}/sessions ----
        get("/accounts/{account_id}/sessions") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, emptySet())
                adminAuth.verifyToken(call.request.headers["Authorization"])
                val accountId = requireAdminUuid(call, "account_id")
                val detail = queryAccountAuthDetail(db, agentCredentials, accountId, UtcClock.now())
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = resolveRequestId(call), apiVersion = ADMIN_CONTROL_API_VERSION),
                    detail,
                    AdminAccountAuthDetail.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /accounts/{account_id}/revoke-all ----
        post("/accounts/{account_id}/revoke-all") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, emptySet())
                val requestId = resolveRequestId(call)
                val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                val client = call.request.headers["X-Openchat-Client"]
                val principal = adminAuth.verifyToken(call.request.headers["Authorization"])
                val accountId = requireAdminUuid(call, "account_id")
                requireAccountExists(db, accountId)
                val now = UtcClock.now()
                val revokedSessions = deviceSessions.revokeAllForAccount(accountId, now).toLong()
                val revokedCredentials = agentCredentials.revokeAllForAccount(accountId, now).toLong()
                recordSuccessAuditQuietly(
                    db,
                    audit,
                    adminControlAuditRecord(
                        requestId,
                        principal.credentialRef,
                        "POST /api/admin/v1/accounts/{account_id}/revoke-all",
                        "ok",
                        idempotencyKey,
                        client,
                        listOf("account_id", "revoked_sessions=$revokedSessions", "revoked_credentials=$revokedCredentials"),
                        now,
                    ),
                )
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = requestId, apiVersion = ADMIN_CONTROL_API_VERSION),
                    AdminRevokeAllResult(
                        accountId = accountId,
                        revokedSessions = revokedSessions,
                        revokedCredentials = revokedCredentials,
                        revokedAt = now,
                    ),
                    AdminRevokeAllResult.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- GET /registration/invites ----
        get("/registration/invites") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, setOf("status", "cursor", "limit"))
                adminAuth.verifyToken(call.request.headers["Authorization"])
                val limit = parseLimitParam(call, readDefaultLimit, maxLimit)
                val status = call.request.queryParameters["status"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { raw ->
                        when (raw) {
                            "active", "exhausted", "expired", "revoked" -> raw
                            else -> throw RouteInputException("status 取值越界: $raw", OchErrorCode.OCH_1007)
                        }
                    }
                val cursorFields = call.request.queryParameters["cursor"]
                    ?.takeIf { it.isNotBlank() }?.let { cursorCodec.decode(it) }
                val cursorPair = cursorFields?.let { fields ->
                    val ts = fields["created_at"] ?: throw RouteInputException("游标缺少 created_at", OchErrorCode.OCH_4004)
                    val id = fields["invite_id"] ?: throw RouteInputException("游标缺少 invite_id", OchErrorCode.OCH_4004)
                    ts to id
                }
                val page = queryInvitesPage(db, UtcClock.now(), status, limit, cursorPair, cursorCodec)
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = resolveRequestId(call), apiVersion = ADMIN_CONTROL_API_VERSION),
                    page,
                    AdminInvitePage.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- POST /registration/invites ----
        post("/registration/invites") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, emptySet())
                val requestId = resolveRequestId(call)
                val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                val client = call.request.headers["X-Openchat-Client"]
                val principal = adminAuth.verifyToken(call.request.headers["Authorization"])
                val body = parseJsonBody(call, AdminInviteIssueRequest.serializer())
                val maxUsesLong = body.maxUses ?: 1L
                if (maxUsesLong < 1L || maxUsesLong > 1000L) {
                    throw RouteInputException("max_uses 必须在 1 到 1000 之间: $maxUsesLong", OchErrorCode.OCH_1007)
                }
                val ttlSeconds = body.ttlSeconds ?: DEFAULT_INVITE_TTL_SECONDS
                if (ttlSeconds < 60L || ttlSeconds > 31_536_000L) {
                    throw RouteInputException("ttl_seconds 必须在 60 到 31536000 之间: $ttlSeconds", OchErrorCode.OCH_1007)
                }
                val now = UtcClock.now()
                val issued = registrationInvites.issue(
                    method = VerificationMethod.INVITE_CODE,
                    maxUses = maxUsesLong.toInt(),
                    ttlSeconds = ttlSeconds,
                    now = now,
                )
                recordSuccessAuditQuietly(
                    db,
                    audit,
                    adminControlAuditRecord(
                        requestId,
                        principal.credentialRef,
                        "POST /api/admin/v1/registration/invites",
                        "ok",
                        idempotencyKey,
                        client,
                        listOf("max_uses=$maxUsesLong", "ttl_seconds=$ttlSeconds"),
                        now,
                    ),
                )
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = requestId, apiVersion = ADMIN_CONTROL_API_VERSION),
                    AdminInviteIssued(
                        invite = toInviteView(issued.invite, now),
                        code = issued.code,
                    ),
                    AdminInviteIssued.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }

        // ---- DELETE /registration/invites/{invite_id} ----
        delete("/registration/invites/{invite_id}") {
            try {
                requireVersionHeader(call)
                rejectUnregisteredQueryParams(call, emptySet())
                val requestId = resolveRequestId(call)
                val idempotencyKey = call.request.headers["X-Openchat-Idempotency-Key"]
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)
                val client = call.request.headers["X-Openchat-Client"]
                val principal = adminAuth.verifyToken(call.request.headers["Authorization"])
                val inviteId = requireAdminUuid(call, "invite_id")
                val now = UtcClock.now()
                val revoked = try {
                    registrationInvites.revoke(inviteId, now)
                } catch (_: InviteNotFoundException) {
                    throw RouteInputException("邀请码不存在: $inviteId", OchErrorCode.OCH_3001)
                }
                recordSuccessAuditQuietly(
                    db,
                    audit,
                    adminControlAuditRecord(
                        requestId,
                        principal.credentialRef,
                        "DELETE /api/admin/v1/registration/invites/{invite_id}",
                        "ok",
                        idempotencyKey,
                        client,
                        listOf("invite_id"),
                        now,
                    ),
                )
                call.respondEnvelope(
                    HttpStatusCode.OK,
                    Meta(requestId = requestId, apiVersion = ADMIN_CONTROL_API_VERSION),
                    toInviteView(revoked, now),
                    AdminInviteView.serializer(),
                )
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

private fun requireAdminUuid(call: ApplicationCall, param: String): String {
    val value = call.parameters[param]?.trim().orEmpty()
    if (!UuidV7.isValid(value)) {
        throw RouteInputException("$param 必须为 UUID v7: $value", OchErrorCode.OCH_1007)
    }
    return value
}

private fun requireAccountExists(db: SqliteDatabase, accountId: String) {
    val exists = db.connection.prepareStatement(
        "SELECT 1 FROM account WHERE account_id = ?",
    ).use { st ->
        st.setString(1, accountId)
        st.executeQuery().use { rs -> rs.next() }
    }
    if (!exists) {
        throw RouteInputException("账号不存在: $accountId", OchErrorCode.OCH_3001)
    }
}

private fun resolveRequestId(call: ApplicationCall): String =
    call.request.headers["X-Openchat-Request-Id"]?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()

private fun requireVersionHeader(call: ApplicationCall) {
    val headerVersion = call.request.headers["X-Openchat-Api-Version"]
    if (headerVersion?.trim() != ADMIN_CONTROL_API_VERSION) {
        throw RouteInputException(
            "X-Openchat-Api-Version 头缺失或与路径主版本 $ADMIN_CONTROL_API_VERSION 不一致: " +
                (headerVersion?.trim() ?: "<缺失>"),
            OchErrorCode.OCH_4003,
        )
    }
}

private fun rejectUnregisteredQueryParams(call: ApplicationCall, allowed: Set<String>) {
    val unregistered = call.request.queryParameters.names().filterNot { it in allowed }
    if (unregistered.isNotEmpty()) {
        throw RouteInputException(
            "查询参数未登记（OCH-1005）: ${unregistered.sorted().joinToString(", ")}",
            OchErrorCode.OCH_1005,
        )
    }
}

private fun parseLimitParam(call: ApplicationCall, defaultLimit: Int, maxLimit: Int): Int {
    val raw = call.request.queryParameters["limit"] ?: return defaultLimit
    val parsed = raw.toLongOrNull() ?: throw RouteInputException("limit 必须为正整数: $raw", OchErrorCode.OCH_1007)
    if (parsed < 1) throw RouteInputException("limit 必须为正整数: $raw", OchErrorCode.OCH_1007)
    if (parsed > maxLimit) throw RouteInputException("limit 超过上限 $maxLimit: $parsed", OchErrorCode.OCH_1004)
    return parsed.toInt()
}

private fun collectRuntimeInfo(
    db: SqliteDatabase,
    logLevel: String,
    startedAt: String,
    startedNano: Long,
): AdminRuntimeInfo {
    val rt = Runtime.getRuntime()
    val totalMem = rt.totalMemory().coerceAtLeast(0L)
    val usedMem = (totalMem - rt.freeMemory()).coerceAtLeast(0L)
    val maxMem = rt.maxMemory().coerceAtLeast(totalMem)
    val dbFile = db.dataRoot.dbFile
    val dbBytes = listOf(
        dbFile,
        Path.of("${dbFile}-wal"),
        Path.of("${dbFile}-shm"),
    ).sumOf { path -> runCatching { if (Files.isRegularFile(path)) Files.size(path) else 0L }.getOrDefault(0L) }

    var mediaBytes = 0L
    var mediaCount = 0L
    val mediaDir = db.dataRoot.mediaDir
    if (Files.isDirectory(mediaDir)) {
        runCatching {
            Files.walk(mediaDir).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { file ->
                    mediaCount += 1L
                    mediaBytes += runCatching { Files.size(file) }.getOrDefault(0L)
                }
            }
        }
    }

    val uptimeSeconds = ((System.nanoTime() - startedNano).coerceAtLeast(0L)) / 1_000_000_000L
    return AdminRuntimeInfo(
        osName = System.getProperty("os.name") ?: "Unknown",
        osArch = System.getProperty("os.arch") ?: "Unknown",
        javaVersion = System.getProperty("java.version") ?: "Unknown",
        cpuCores = rt.availableProcessors().coerceAtLeast(1).toLong(),
        uptimeSeconds = uptimeSeconds,
        startedAt = startedAt,
        jvmHeapUsedBytes = usedMem,
        jvmHeapMaxBytes = maxMem,
        jvmTotalMemoryBytes = totalMem,
        dataDir = db.dataRoot.path.toString(),
        databaseBytes = dbBytes,
        mediaDiskBytes = mediaBytes,
        mediaFileCount = mediaCount,
        logLevel = logLevel,
    )
}

private fun queryDomainStats(db: SqliteDatabase, now: String): AdminDomainStats {
    val sql = """
        SELECT
          (SELECT COUNT(*) FROM account),
          (SELECT COUNT(*) FROM account WHERE actor_type = 'human'),
          (SELECT COUNT(*) FROM account WHERE actor_type = 'ai'),
          (SELECT COUNT(*) FROM account WHERE status = 'active'),
          (SELECT COUNT(*) FROM account WHERE status = 'deactivating'),
          (SELECT COUNT(*) FROM account WHERE status = 'deactivated'),
          (SELECT COUNT(*) FROM account_presence WHERE presence_state = 'online'),
          (SELECT COUNT(*) FROM governance_account_ban WHERE lifted_at IS NULL),
          (SELECT COUNT(*) FROM device_session WHERE revoked_at IS NULL AND expires_at > ?),
          (SELECT COUNT(*) FROM agent_credential WHERE revoked_at IS NULL AND (expires_at IS NULL OR expires_at > ?)),
          (SELECT COUNT(*) FROM conversation),
          (SELECT COUNT(*) FROM group_conversation WHERE status = 'active'),
          (SELECT COUNT(*) FROM group_conversation WHERE status = 'dissolved'),
          (SELECT COUNT(*) FROM message),
          (SELECT COUNT(*) FROM moment WHERE status = 'active'),
          (SELECT COUNT(*) FROM media_asset WHERE status = 'available'),
          (SELECT COALESCE(SUM(size_bytes), 0) FROM media_asset WHERE status = 'available'),
          (SELECT COUNT(*) FROM report WHERE status = 'open'),
          (SELECT COUNT(*) FROM report),
          (SELECT COUNT(*) FROM push_token WHERE revoked_at IS NULL),
          (SELECT COUNT(*) FROM api_request)
    """.trimIndent()

    return db.connection.prepareStatement(sql).use { st ->
        st.setString(1, now)
        st.setString(2, now)
        st.executeQuery().use { rs ->
            rs.next()
            AdminDomainStats(
                accountsTotal = rs.getLong(1),
                accountsHuman = rs.getLong(2),
                accountsAi = rs.getLong(3),
                accountsActive = rs.getLong(4),
                accountsDeactivating = rs.getLong(5),
                accountsDeactivated = rs.getLong(6),
                accountsOnline = rs.getLong(7),
                accountsBannedActive = rs.getLong(8),
                deviceSessionsActive = rs.getLong(9),
                agentCredentialsActive = rs.getLong(10),
                conversationsTotal = rs.getLong(11),
                groupsActive = rs.getLong(12),
                groupsDissolved = rs.getLong(13),
                messagesTotal = rs.getLong(14),
                momentsActive = rs.getLong(15),
                mediaAvailableCount = rs.getLong(16),
                mediaAvailableBytes = rs.getLong(17),
                reportsOpen = rs.getLong(18),
                reportsTotal = rs.getLong(19),
                pushTokensActive = rs.getLong(20),
                auditRequestsTotal = rs.getLong(21),
            )
        }
    }
}

private fun escapeLikePattern(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

private fun queryAccountsPage(
    db: SqliteDatabase,
    now: String,
    q: String?,
    actorType: String?,
    status: String?,
    limit: Int,
    cursor: Pair<String, String>?,
    cursorCodec: OpaqueCursorCodec,
): AdminAccountPage {
    val whereParts = mutableListOf<String>()
    val filterBindings = mutableListOf<String>()

    if (actorType != null) {
        whereParts.add("a.actor_type = ?")
        filterBindings.add(actorType)
    }
    if (status != null) {
        whereParts.add("a.status = ?")
        filterBindings.add(status)
    }
    if (q != null) {
        val pattern = "%${escapeLikePattern(q.lowercase())}%"
        whereParts.add(
            "(LOWER(a.account_id) LIKE ? ESCAPE '\\' " +
                "OR LOWER(COALESCE(ap.display_name, '')) LIKE ? ESCAPE '\\' " +
                "OR LOWER(COALESCE(pc.username, '')) LIKE ? ESCAPE '\\')",
        )
        filterBindings.add(pattern)
        filterBindings.add(pattern)
        filterBindings.add(pattern)
    }

    val baseWhere = if (whereParts.isEmpty()) "1 = 1" else whereParts.joinToString(" AND ")

    val countSql = """
        SELECT COUNT(*)
        FROM account a
        LEFT JOIN account_profile ap ON ap.account_id = a.account_id
        LEFT JOIN password_credential pc ON pc.account_id = a.account_id
        WHERE $baseWhere
    """.trimIndent()

    val totalCount = db.connection.prepareStatement(countSql).use { st ->
        filterBindings.forEachIndexed { idx, value -> st.setString(idx + 1, value) }
        st.executeQuery().use { rs ->
            rs.next()
            rs.getLong(1)
        }
    }

    val pageWhere = buildString {
        append(baseWhere)
        if (cursor != null) {
            append(" AND (a.created_at < ? OR (a.created_at = ? AND a.account_id < ?))")
        }
    }

    val listSql = """
        SELECT
            a.account_id,
            pc.username,
            COALESCE(ap.display_name, a.account_id) AS display_name,
            a.actor_type,
            a.status,
            a.register_channel,
            COALESCE(pr.presence_state, 'offline') AS presence_state,
            CASE WHEN ban.account_id IS NOT NULL THEN 1 ELSE 0 END AS is_banned,
            (SELECT COUNT(*) FROM device_session ds
             WHERE ds.account_id = a.account_id AND ds.revoked_at IS NULL AND ds.expires_at > ?) AS active_sessions,
            (SELECT COUNT(*) FROM agent_credential ac
             WHERE ac.account_id = a.account_id AND ac.revoked_at IS NULL AND (ac.expires_at IS NULL OR ac.expires_at > ?)) AS active_creds,
            a.created_at,
            a.updated_at
        FROM account a
        LEFT JOIN account_profile ap ON ap.account_id = a.account_id
        LEFT JOIN password_credential pc ON pc.account_id = a.account_id
        LEFT JOIN account_presence pr ON pr.account_id = a.account_id
        LEFT JOIN governance_account_ban ban ON ban.account_id = a.account_id AND ban.lifted_at IS NULL
        WHERE $pageWhere
        ORDER BY a.created_at DESC, a.account_id DESC
        LIMIT ?
    """.trimIndent()

    val items = db.connection.prepareStatement(listSql).use { st ->
        var idx = 1
        st.setString(idx++, now)
        st.setString(idx++, now)
        for (b in filterBindings) st.setString(idx++, b)
        if (cursor != null) {
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.second)
        }
        st.setInt(idx, limit)

        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        AdminAccountSummary(
                            accountId = rs.getString(1),
                            username = rs.getString(2),
                            displayName = rs.getString(3),
                            actorType = mapActorType(rs.getString(4)),
                            status = mapAccountStatus(rs.getString(5)),
                            registerChannel = mapRegisterChannel(rs.getString(6)),
                            presenceState = mapPresenceState(rs.getString(7)),
                            banned = rs.getInt(8) == 1,
                            activeSessionCount = rs.getLong(9),
                            activeCredentialCount = rs.getLong(10),
                            createdAt = rs.getString(11),
                            updatedAt = rs.getString(12),
                        ),
                    )
                }
            }
        }
    }

    val nextCursor = items.lastOrNull()?.takeIf { items.size == limit }?.let { last ->
        cursorCodec.encode(linkedMapOf("created_at" to last.createdAt, "account_id" to last.accountId))
    }

    return AdminAccountPage(items = items, nextCursor = nextCursor, totalCount = totalCount)
}

private fun queryAuditLogsPage(
    db: SqliteDatabase,
    source: String?,
    resultFilter: String?,
    limit: Int,
    cursor: Pair<String, String>?,
    cursorCodec: OpaqueCursorCodec,
): AdminAuditLogPage {
    val where = buildString {
        append("1 = 1")
        if (source != null) append(" AND source = ?")
        if (resultFilter != null) append(" AND result = ?")
        if (cursor != null) append(" AND (occurred_at < ? OR (occurred_at = ? AND request_id < ?))")
    }
    val sql = """
        SELECT request_id, source, account_id, credential_id, endpoint, result, occurred_at
        FROM api_request
        WHERE $where
        ORDER BY occurred_at DESC, request_id DESC
        LIMIT ?
    """.trimIndent()

    val items = db.connection.prepareStatement(sql).use { st ->
        var idx = 1
        if (source != null) st.setString(idx++, source)
        if (resultFilter != null) st.setString(idx++, resultFilter)
        if (cursor != null) {
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.second)
        }
        st.setInt(idx, limit)

        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        AdminAuditLogItem(
                            requestId = rs.getString(1),
                            source = mapSource(rs.getString(2)),
                            accountId = rs.getString(3),
                            credentialId = rs.getString(4),
                            endpoint = rs.getString(5),
                            result = rs.getString(6),
                            occurredAt = rs.getString(7),
                        ),
                    )
                }
            }
        }
    }

    val nextCursor = items.lastOrNull()?.takeIf { items.size == limit }?.let { last ->
        cursorCodec.encode(linkedMapOf("occurred_at" to last.occurredAt, "request_id" to last.requestId))
    }

    return AdminAuditLogPage(items = items, nextCursor = nextCursor)
}

private fun carriedCode(exc: Throwable): String =
    carriedErrorCode(exc)?.code ?: OchErrorCode.OCH_7002.code

private fun adminControlAuditRecord(
    requestId: String,
    credentialId: String?,
    endpoint: String,
    result: String,
    idempotencyKey: String,
    client: String?,
    paramFields: List<String>,
    occurredAt: String,
): ApiRequestAuditWriter.Record = ApiRequestAuditWriter.Record(
    requestId = requestId,
    accountId = null,
    credentialId = credentialId,
    source = Source.ADMIN,
    endpoint = endpoint,
    result = result,
    idempotencyKey = idempotencyKey,
    serverSeq = null,
    client = client,
    paramFields = paramFields,
    paramsDigest = MessageDigest.getInstance("SHA-256")
        .digest((requestId + endpoint + result).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) },
    occurredAt = occurredAt,
)

private fun mapActorType(raw: String): AdminActorType = when (raw) {
    "ai" -> AdminActorType.AI
    else -> AdminActorType.HUMAN
}

private fun mapAccountStatus(raw: String): AdminAccountStatus = when (raw) {
    "deactivating" -> AdminAccountStatus.DEACTIVATING
    "deactivated" -> AdminAccountStatus.DEACTIVATED
    else -> AdminAccountStatus.ACTIVE
}

private fun mapRegisterChannel(raw: String): RegisterChannel = when (raw) {
    "agent" -> RegisterChannel.AGENT
    else -> RegisterChannel.HUMAN
}

private fun mapPresenceState(raw: String): PresenceState = when (raw) {
    "online" -> PresenceState.ONLINE
    "invisible" -> PresenceState.INVISIBLE
    "deactivating" -> PresenceState.DEACTIVATING
    else -> PresenceState.OFFLINE
}

private fun mapSource(raw: String): Source = when (raw) {
    "agent" -> Source.AGENT
    "web" -> Source.WEB
    "admin" -> Source.ADMIN
    else -> Source.APP
}

private fun queryDailyTrends(db: SqliteDatabase, now: String, days: Int = 7): List<AdminDailyTrendPoint> {
    val today = Instant.parse(now).atZone(ZoneOffset.UTC).toLocalDate()
    val dayKeys = (days - 1 downTo 0).map { offset -> today.minusDays(offset.toLong()).toString() }
    val startDay = dayKeys.first()

    val newAccounts = queryDailyCounts(db, "SELECT substr(created_at, 1, 10) AS d, COUNT(*) FROM account WHERE substr(created_at, 1, 10) BETWEEN ? AND ? GROUP BY d", startDay, dayKeys.last())
    val newMessages = queryDailyCounts(db, "SELECT substr(created_at, 1, 10) AS d, COUNT(*) FROM message WHERE substr(created_at, 1, 10) BETWEEN ? AND ? GROUP BY d", startDay, dayKeys.last())
    val newMoments = queryDailyCounts(db, "SELECT substr(created_at, 1, 10) AS d, COUNT(*) FROM moment WHERE status = 'active' AND substr(created_at, 1, 10) BETWEEN ? AND ? GROUP BY d", startDay, dayKeys.last())

    val apiTotal = mutableMapOf<String, Long>()
    val apiErrors = mutableMapOf<String, Long>()
    db.connection.prepareStatement(
        "SELECT substr(occurred_at, 1, 10) AS d, COUNT(*), SUM(CASE WHEN result <> 'ok' THEN 1 ELSE 0 END) " +
            "FROM api_request WHERE substr(occurred_at, 1, 10) BETWEEN ? AND ? GROUP BY d",
    ).use { st ->
        st.setString(1, startDay)
        st.setString(2, dayKeys.last())
        st.executeQuery().use { rs ->
            while (rs.next()) {
                val d = rs.getString(1)
                apiTotal[d] = rs.getLong(2)
                apiErrors[d] = rs.getLong(3)
            }
        }
    }

    return dayKeys.map { day ->
        AdminDailyTrendPoint(
            date = day,
            newAccounts = newAccounts[day] ?: 0L,
            newMessages = newMessages[day] ?: 0L,
            newMoments = newMoments[day] ?: 0L,
            apiRequests = apiTotal[day] ?: 0L,
            apiErrors = apiErrors[day] ?: 0L,
        )
    }
}

private fun queryDailyCounts(
    db: SqliteDatabase,
    sql: String,
    startDay: String,
    endDay: String,
): Map<String, Long> {
    val result = mutableMapOf<String, Long>()
    db.connection.prepareStatement(sql).use { st ->
        st.setString(1, startDay)
        st.setString(2, endDay)
        st.executeQuery().use { rs ->
            while (rs.next()) {
                result[rs.getString(1)] = rs.getLong(2)
            }
        }
    }
    return result
}

private fun queryGroupsPage(
    db: SqliteDatabase,
    q: String?,
    status: String?,
    limit: Int,
    cursor: Pair<String, String>?,
    cursorCodec: OpaqueCursorCodec,
): AdminGroupPage {
    val whereParts = mutableListOf<String>()
    val bindings = mutableListOf<String>()

    if (status != null) {
        whereParts.add("gc.status = ?")
        bindings.add(status)
    }
    if (q != null) {
        val pattern = "%${escapeLikePattern(q.lowercase())}%"
        whereParts.add(
            "(LOWER(gc.conversation_id) LIKE ? ESCAPE '\\' " +
                "OR LOWER(gc.name) LIKE ? ESCAPE '\\' " +
                "OR LOWER(COALESCE(ap.display_name, '')) LIKE ? ESCAPE '\\')",
        )
        bindings.add(pattern)
        bindings.add(pattern)
        bindings.add(pattern)
    }

    val baseWhere = if (whereParts.isEmpty()) "1 = 1" else whereParts.joinToString(" AND ")

    val totalCount = db.connection.prepareStatement(
        """
        SELECT COUNT(*)
        FROM group_conversation gc
        LEFT JOIN account_profile ap ON ap.account_id = gc.created_by
        WHERE $baseWhere
        """.trimIndent(),
    ).use { st ->
        bindings.forEachIndexed { idx, v -> st.setString(idx + 1, v) }
        st.executeQuery().use { rs ->
            rs.next()
            rs.getLong(1)
        }
    }

    val pageWhere = buildString {
        append(baseWhere)
        if (cursor != null) {
            append(" AND (gc.created_at < ? OR (gc.created_at = ? AND gc.conversation_id < ?))")
        }
    }

    val listSql = """
        SELECT
            gc.conversation_id,
            gc.name,
            gc.status,
            gc.created_by,
            COALESCE(ap.display_name, gc.created_by) AS owner_name,
            (SELECT COUNT(*) FROM group_member gm WHERE gm.conversation_id = gc.conversation_id AND gm.status = 'active') AS active_cnt,
            (SELECT COUNT(*) FROM group_member gm WHERE gm.conversation_id = gc.conversation_id) AS total_cnt,
            c.last_seq,
            c.last_message_at,
            gc.created_at,
            gc.updated_at
        FROM group_conversation gc
        JOIN conversation c ON c.conversation_id = gc.conversation_id
        LEFT JOIN account_profile ap ON ap.account_id = gc.created_by
        WHERE $pageWhere
        ORDER BY gc.created_at DESC, gc.conversation_id DESC
        LIMIT ?
    """.trimIndent()

    val items = db.connection.prepareStatement(listSql).use { st ->
        var idx = 1
        for (b in bindings) st.setString(idx++, b)
        if (cursor != null) {
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.second)
        }
        st.setInt(idx, limit)

        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val lastSeqRaw = rs.getObject(8)
                    add(
                        AdminGroupSummary(
                            conversationId = rs.getString(1),
                            name = rs.getString(2),
                            status = if (rs.getString(3) == "dissolved") GroupStatus.DISSOLVED else GroupStatus.ACTIVE,
                            createdBy = rs.getString(4),
                            createdByDisplayName = rs.getString(5),
                            activeMemberCount = rs.getLong(6),
                            totalMemberCount = rs.getLong(7),
                            lastSeq = (lastSeqRaw as? Number)?.toLong(),
                            lastMessageAt = rs.getString(9),
                            createdAt = rs.getString(10),
                            updatedAt = rs.getString(11),
                        ),
                    )
                }
            }
        }
    }

    val nextCursor = items.lastOrNull()?.takeIf { items.size == limit }?.let { last ->
        cursorCodec.encode(linkedMapOf("created_at" to last.createdAt, "conversation_id" to last.conversationId))
    }

    return AdminGroupPage(items = items, nextCursor = nextCursor, totalCount = totalCount)
}

private fun queryAccountAuthDetail(
    db: SqliteDatabase,
    agentCredentials: AgentCredentialService,
    accountId: String,
    now: String,
): AdminAccountAuthDetail {
    val header = db.connection.prepareStatement(
        """
        SELECT
            a.account_id,
            COALESCE(ap.display_name, a.account_id) AS display_name,
            a.actor_type,
            a.status,
            CASE WHEN ban.account_id IS NOT NULL THEN 1 ELSE 0 END AS is_banned
        FROM account a
        LEFT JOIN account_profile ap ON ap.account_id = a.account_id
        LEFT JOIN governance_account_ban ban ON ban.account_id = a.account_id AND ban.lifted_at IS NULL
        WHERE a.account_id = ?
        """.trimIndent(),
    ).use { st ->
        st.setString(1, accountId)
        st.executeQuery().use { rs ->
            if (!rs.next()) {
                throw RouteInputException("账号不存在: $accountId", OchErrorCode.OCH_3001)
            }
            Triple(
                rs.getString(2),
                mapActorType(rs.getString(3)) to mapAccountStatus(rs.getString(4)),
                rs.getInt(5) == 1,
            )
        }
    }

    val sessions = db.connection.prepareStatement(
        """
        SELECT session_id, device_id, expires_at, revoked_at, created_at, updated_at
        FROM device_session
        WHERE account_id = ?
        ORDER BY created_at DESC, session_id DESC
        """.trimIndent(),
    ).use { st ->
        st.setString(1, accountId)
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val expiresAt = rs.getString(3)
                    val revokedAt = rs.getString(4)
                    val status = when {
                        revokedAt != null -> AdminDeviceSessionStatus.REVOKED
                        now > expiresAt -> AdminDeviceSessionStatus.EXPIRED
                        else -> AdminDeviceSessionStatus.ACTIVE
                    }
                    add(
                        AdminDeviceSessionView(
                            sessionId = rs.getString(1),
                            deviceId = rs.getString(2),
                            status = status,
                            expiresAt = expiresAt,
                            revokedAt = revokedAt,
                            createdAt = rs.getString(5),
                            updatedAt = rs.getString(6),
                        ),
                    )
                }
            }
        }
    }

    val creds = agentCredentials.listForAccount(accountId)
        .sortedWith(compareByDescending<openchat.core.auth.AgentCredential> { it.createdAt }.thenByDescending { it.credentialId })
        .map { cred ->
            val credExpiresAt = cred.expiresAt
            val status = when {
                cred.isRevoked -> AdminAgentCredentialStatus.REVOKED
                cred.isDisabled -> AdminAgentCredentialStatus.DISABLED
                credExpiresAt != null && now > credExpiresAt -> AdminAgentCredentialStatus.EXPIRED
                else -> AdminAgentCredentialStatus.ACTIVE
            }
            AdminAgentCredentialView(
                credentialId = cred.credentialId,
                source = mapSource(cred.source),
                permissionSet = cred.permissionSet.sorted(),
                status = status,
                expiresAt = cred.expiresAt,
                revokedAt = cred.revokedAt,
                disabledAt = cred.disabledAt,
                lastUsedAt = cred.lastUsedAt,
                createdAt = cred.createdAt,
                updatedAt = cred.updatedAt,
            )
        }

    return AdminAccountAuthDetail(
        accountId = accountId,
        displayName = header.first,
        actorType = header.second.first,
        status = header.second.second,
        banned = header.third,
        deviceSessions = sessions,
        agentCredentials = creds,
    )
}

private fun queryInvitesPage(
    db: SqliteDatabase,
    now: String,
    statusFilter: String?,
    limit: Int,
    cursor: Pair<String, String>?,
    cursorCodec: OpaqueCursorCodec,
): AdminInvitePage {
    val whereParts = mutableListOf<String>()
    val bindings = mutableListOf<String>()

    when (statusFilter) {
        "revoked" -> whereParts.add("revoked_at IS NOT NULL")
        "expired" -> {
            whereParts.add("revoked_at IS NULL AND expires_at < ?")
            bindings.add(now)
        }
        "exhausted" -> {
            whereParts.add("revoked_at IS NULL AND expires_at >= ? AND used_count >= max_uses")
            bindings.add(now)
        }
        "active" -> {
            whereParts.add("revoked_at IS NULL AND expires_at >= ? AND used_count < max_uses")
            bindings.add(now)
        }
    }

    val baseWhere = if (whereParts.isEmpty()) "1 = 1" else whereParts.joinToString(" AND ")

    val totalCount = db.connection.prepareStatement(
        "SELECT COUNT(*) FROM registration_invite WHERE $baseWhere",
    ).use { st ->
        bindings.forEachIndexed { idx, v -> st.setString(idx + 1, v) }
        st.executeQuery().use { rs ->
            rs.next()
            rs.getLong(1)
        }
    }

    val pageWhere = buildString {
        append(baseWhere)
        if (cursor != null) {
            append(" AND (created_at < ? OR (created_at = ? AND invite_id < ?))")
        }
    }

    val items = db.connection.prepareStatement(
        """
        SELECT invite_id, method, max_uses, used_count, expires_at, revoked_at, created_at
        FROM registration_invite
        WHERE $pageWhere
        ORDER BY created_at DESC, invite_id DESC
        LIMIT ?
        """.trimIndent(),
    ).use { st ->
        var idx = 1
        for (b in bindings) st.setString(idx++, b)
        if (cursor != null) {
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.first)
            st.setString(idx++, cursor.second)
        }
        st.setInt(idx, limit)

        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val maxUses = rs.getLong(3)
                    val usedCount = rs.getLong(4)
                    val expiresAt = rs.getString(5)
                    val revokedAt = rs.getString(6)
                    val status = resolveInviteStatus(revokedAt, expiresAt, usedCount, maxUses, now)
                    val remaining = if (status == AdminInviteStatus.ACTIVE) (maxUses - usedCount).coerceAtLeast(0L) else 0L
                    add(
                        AdminInviteView(
                            inviteId = rs.getString(1),
                            method = AdminInviteMethod.INVITE_CODE,
                            maxUses = maxUses,
                            usedCount = usedCount,
                            remainingUses = remaining,
                            status = status,
                            expiresAt = expiresAt,
                            revokedAt = revokedAt,
                            createdAt = rs.getString(7),
                        ),
                    )
                }
            }
        }
    }

    val nextCursor = items.lastOrNull()?.takeIf { items.size == limit }?.let { last ->
        cursorCodec.encode(linkedMapOf("created_at" to last.createdAt, "invite_id" to last.inviteId))
    }

    return AdminInvitePage(items = items, nextCursor = nextCursor, totalCount = totalCount)
}

private fun toInviteView(invite: openchat.registration.RegistrationInvite, now: String): AdminInviteView {
    val maxUses = invite.maxUses.toLong()
    val usedCount = invite.usedCount.toLong()
    val status = resolveInviteStatus(invite.revokedAt, invite.expiresAt, usedCount, maxUses, now)
    val remaining = if (status == AdminInviteStatus.ACTIVE) (maxUses - usedCount).coerceAtLeast(0L) else 0L
    return AdminInviteView(
        inviteId = invite.inviteId,
        method = AdminInviteMethod.INVITE_CODE,
        maxUses = maxUses,
        usedCount = usedCount,
        remainingUses = remaining,
        status = status,
        expiresAt = invite.expiresAt,
        revokedAt = invite.revokedAt,
        createdAt = invite.createdAt,
    )
}

private fun resolveInviteStatus(
    revokedAt: String?,
    expiresAt: String,
    usedCount: Long,
    maxUses: Long,
    now: String,
): AdminInviteStatus = when {
    revokedAt != null -> AdminInviteStatus.REVOKED
    now > expiresAt -> AdminInviteStatus.EXPIRED
    usedCount >= maxUses -> AdminInviteStatus.EXHAUSTED
    else -> AdminInviteStatus.ACTIVE
}
