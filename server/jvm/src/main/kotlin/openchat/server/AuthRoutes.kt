package openchat.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import openchat.contracts.ApiVersions
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.AccountRegistrationView
import openchat.contracts.model.AgentSelfRegistrationRequest
import openchat.contracts.model.ActorType as ContractActorType
import openchat.contracts.model.HumanLoginRequest
import openchat.contracts.model.HumanLoginView
import openchat.contracts.model.HumanRegistrationRequest
import openchat.contracts.model.IssuedAgentCredential
import openchat.contracts.model.IssuedDeviceSessionView
import openchat.contracts.model.Meta
import openchat.contracts.model.RegisterChannel as ContractRegisterChannel
import openchat.contracts.model.RegistrationPolicyView
import openchat.core.account.ActorType as DomainActorType
import openchat.core.auth.DeviceSessionService
import openchat.core.auth.PasswordCredentialService
import openchat.core.auth.PasswordHashParams
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.carriedErrorCode
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import openchat.registration.RegistrationPolicy
import openchat.registration.RegistrationService
import org.slf4j.LoggerFactory
import java.util.concurrent.CancellationException

private val AUTH_ACCESS_LOG = LoggerFactory.getLogger("openchat.server.access")

/**
 * 注册与登录 HTTP 层（FG-02 / FG-03 / CT-02 / CT-03 / AC-19 / AC-34 / D-A-124）。
 *
 * 判据锚点：
 * - **双通道等价（AC-19）**：真人注册与 Agent 自助注册都调用 [RegistrationService] 的同一
 *   账号创建路径，响应共用一个 `AccountRegistrationView` 形状——差异只以 `actor_type` /
 *   `register_channel` 记录事实，字段集完全一致。等价性可被机器逐字段比较。
 * - **匿名入口的审计不缺席（D-A-125）**：注册 / 登录 / 注册政策三条路由尚无 `caller`，
 *   因此不经 [executeStandardWrite] 八步管线；但审计行照写——业务事务内直接
 *   `ApiRequestAuditWriter.record(...)`，成功与失败各留一行（与管理面 D-A-122 同型）。
 *   幂等键仍必填（缺失 OCH-1002，手册 2.7）。注册 / 登录的重复提交由领域层守卫兜底：
 *   用户名唯一（OCH-4001）与 self_registration 审计行计数（速率 / 配额）。
 * - **令牌只出现一次**：口令、Agent 凭证明文、设备会话访问 / 刷新令牌明文只在签发响应出现，
 *   服务端只存摘要；响应与审计参数清单都不含明文（SEC-010 同口径）。
 * - **自助注册绝不下发管理员权限（H08）**：凭证权限集由
 *   `AgentCredentialService.DEFAULT_PERMISSION_SET` 决定，管理员能力结构性不可达。
 * - 零新增错误码：全部复用既有 41 码。
 */
private const val AUTH_API_VERSION = "v1"

/** 设备会话有效期（CFG-07 `OCH_SESSION_EXPIRES_SECONDS`；禁止永不过期兜底，缺失即启动失败）。 */
class AuthRouteLimits(
    /** CFG-07：设备会话有效期秒数。 */
    val sessionTtlSeconds: Long,
    /** Agent 凭证有效期秒数（规格 11：凭证必须带过期时间）。 */
    val credentialTtlSeconds: Long,
    /** CFG-30 `OCH_CREDENTIAL_MAX_PER_ACCOUNT`：每账号 Agent 凭证数量上限。 */
    val credentialMaxPerAccount: Int,
) {
    init {
        require(sessionTtlSeconds > 0) { "CFG-07 会话有效期必须为正整数: $sessionTtlSeconds" }
        require(credentialTtlSeconds > 0) { "Agent 凭证有效期必须为正整数: $credentialTtlSeconds" }
        require(credentialMaxPerAccount > 0) { "CFG-30 每账号凭证上限必须为正整数: $credentialMaxPerAccount" }
    }
}

/**
 * 注册入口的路径归属（白名单硬门禁 CK-10 / R75 的结构化表达）。
 *
 * 两类匿名入口**不互为镜像**：`routes.allowlist.yaml` 只登记了 App 面 `/auth/…` 两条与
 * Agent 面 `/self-registration/…` 两条，登记外的路径一律不得注册——否则「未登记接口被实现」。
 * 但账号创建仍走同一个 [RegistrationService]，等价性证据来自**同一实现 + 同形响应视图**，
 * 不依赖路径镜像（AC-19）。
 */
private enum class AuthSurface { APP, AGENT }

/** App 面注册 / 登录入口（FG-02：`/auth/registrations` + `/auth/sessions`）。 */
fun Route.authAppV1(
    db: SqliteDatabase,
    registration: RegistrationService,
    limits: AuthRouteLimits,
    passwordHashParams: PasswordHashParams,
) = authV1(AuthSurface.APP, ApiVersions.APP_V1, db, registration, limits, passwordHashParams)

/** Agent 面自助注册 / 政策入口（FG-03：`/self-registration/registrations` + `/policy`）。 */
fun Route.authAgentV1(
    db: SqliteDatabase,
    registration: RegistrationService,
    limits: AuthRouteLimits,
    passwordHashParams: PasswordHashParams,
) = authV1(AuthSurface.AGENT, ApiVersions.AGENT_V1, db, registration, limits, passwordHashParams)

private fun Route.authV1(
    surface: AuthSurface,
    apiPath: String,
    db: SqliteDatabase,
    registration: RegistrationService,
    limits: AuthRouteLimits,
    passwordHashParams: PasswordHashParams,
) {
    val audit = ApiRequestAuditWriter()
    val accounts = openchat.core.account.AccountService(db)
    val profiles = openchat.core.account.AccountProfileService(db)
    val passwords = PasswordCredentialService(db)
    val sessions = DeviceSessionService(db)

    route(apiPath) {

        // ---- POST /auth/registrations：真人注册（FG-02 / AC-19） ----
        if (surface == AuthSurface.APP) {
            post("/auth/registrations") {
                try {
                    requireAuthVersionHeader(call, AUTH_API_VERSION)
                    val requestId = requestIdOf(call)
                    val idempotencyKey = requireIdempotencyKey(call)
                    val client = call.request.header("X-Openchat-Client")
                    val body = parseJsonBody(call, HumanRegistrationRequest.serializer())
                    val now = UtcClock.now()
                    val endpoint = "POST $apiPath/auth/registrations"
                    val view = try {
                        db.transaction {
                            val outcome = registration.registerHuman(
                                displayName = body.displayName,
                                username = body.username,
                                password = body.password,
                                hashParams = passwordHashParams,
                                actorType = DomainActorType.HUMAN,
                                now = now,
                            )
                            val session = body.deviceId?.let { deviceId ->
                                sessions.issue(outcome.accountId, deviceId, limits.sessionTtlSeconds, now)
                            }
                            val account = accounts.byId(outcome.accountId)
                            AccountRegistrationView(
                                accountId = account.accountId,
                                actorType = contractActorType(account.actorType),
                                registerChannel = contractChannel(account.registerChannel),
                                displayName = profiles.byId(account.accountId).displayName,
                                createdAt = account.createdAt,
                                deviceSession = session?.let { issued ->
                                    IssuedDeviceSessionView(
                                        sessionId = issued.session.sessionId,
                                        accessToken = issued.accessToken,
                                        refreshToken = issued.refreshToken,
                                        expiresAt = issued.session.expiresAt,
                                    )
                                },
                            )
                        }
                    } catch (exc: Throwable) {
                        if (exc is CancellationException) throw exc
                        recordFailureAuditQuietly(
                            db,
                            audit,
                            authAuditRecord(
                                requestId, null, null, endpoint, carriedCode(exc), idempotencyKey,
                                client, listOf("display_name", "username", "device_id"), now,
                            ),
                        )
                        throw exc
                    }
                    recordSuccessAuditQuietly(
                        db,
                        audit,
                        authAuditRecord(
                            requestId, view.accountId, null, endpoint, "ok", idempotencyKey,
                            client, listOf("display_name", "username", "device_id"), now,
                        ),
                    )
                    AUTH_ACCESS_LOG.info(
                        "[auth] action=register surface=app status=ok account_id={} channel={} request_id={}",
                        view.accountId, view.registerChannel.name.lowercase(), requestId,
                    )
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = AUTH_API_VERSION),
                        view,
                        AccountRegistrationView.serializer(),
                    )
                } catch (exc: Throwable) {
                    AUTH_ACCESS_LOG.warn(
                        "[auth] action=register surface=app status=failed code={}",
                        carriedCode(exc),
                    )
                    call.respondMappedError(exc)
                }
            }

            // ---- POST /auth/sessions：真人登录换设备会话（FG-02） ----
            post("/auth/sessions") {
                try {
                    requireAuthVersionHeader(call, AUTH_API_VERSION)
                    val requestId = requestIdOf(call)
                    val idempotencyKey = requireIdempotencyKey(call)
                    val client = call.request.header("X-Openchat-Client")
                    val body = parseJsonBody(call, HumanLoginRequest.serializer())
                    val now = UtcClock.now()
                    val endpoint = "POST $apiPath/auth/sessions"
                    val view = try {
                        db.withConnectionLock {
                            val accountId = passwords.verify(body.username, body.password)
                            val issued = sessions.issue(accountId, body.deviceId, limits.sessionTtlSeconds, now)
                            HumanLoginView(
                                accountId = accountId,
                                sessionId = issued.session.sessionId,
                                accessToken = issued.accessToken,
                                refreshToken = issued.refreshToken,
                                expiresAt = issued.session.expiresAt,
                            )
                        }
                    } catch (exc: Throwable) {
                        if (exc is CancellationException) throw exc
                        recordFailureAuditQuietly(
                            db,
                            audit,
                            authAuditRecord(
                                requestId, null, null, endpoint, carriedCode(exc), idempotencyKey,
                                client, listOf("username", "device_id"), now,
                            ),
                        )
                        throw exc
                    }
                    recordSuccessAuditQuietly(
                        db,
                        audit,
                        authAuditRecord(
                            requestId, view.accountId, view.sessionId, endpoint, "ok", idempotencyKey,
                            client, listOf("username", "device_id"), now,
                        ),
                    )
                    AUTH_ACCESS_LOG.info(
                        "[auth] action=login surface=app status=ok account_id={} session_id={} request_id={}",
                        view.accountId, view.sessionId, requestId,
                    )
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = AUTH_API_VERSION),
                        view,
                        HumanLoginView.serializer(),
                    )
                } catch (exc: Throwable) {
                    AUTH_ACCESS_LOG.warn(
                        "[auth] action=login surface=app status=failed code={}",
                        carriedCode(exc),
                    )
                    call.respondMappedError(exc)
                }
            }
        }

        // ---- POST /self-registration/registrations：Agent 自助注册（FG-03 / AC-19 / AC-34） ----
        if (surface == AuthSurface.AGENT) {
            post("/self-registration/registrations") {
                try {
                    requireAuthVersionHeader(call, AUTH_API_VERSION)
                    val requestId = requestIdOf(call)
                    val idempotencyKey = requireIdempotencyKey(call)
                    val client = call.request.header("X-Openchat-Client")
                    val body = parseJsonBody(call, AgentSelfRegistrationRequest.serializer())
                    val now = UtcClock.now()
                    val endpoint = "POST $apiPath/self-registration/registrations"
                    val view = try {
                        db.withConnectionLock {
                            val outcome = registration.registerAgentSelf(
                                sourceIdentifier = body.sourceIdentifier,
                                inviteCode = body.inviteCode,
                                displayName = body.displayName,
                                actorType = DomainActorType.AI,
                                credentialTtlSeconds = limits.credentialTtlSeconds,
                                credentialMaxPerAccount = limits.credentialMaxPerAccount,
                                now = now,
                            )
                            val account = accounts.byId(outcome.accountId)
                            AccountRegistrationView(
                                accountId = account.accountId,
                                actorType = contractActorType(account.actorType),
                                registerChannel = contractChannel(account.registerChannel),
                                displayName = profiles.byId(account.accountId).displayName,
                                createdAt = account.createdAt,
                                credential = IssuedAgentCredential(
                                    credentialId = outcome.credentialId,
                                    token = outcome.credentialToken,
                                    expiresAt = credentialsExpiryOf(credentialId = outcome.credentialId, db = db),
                                ),
                            )
                        }
                    } catch (exc: Throwable) {
                        if (exc is CancellationException) throw exc
                        recordFailureAuditQuietly(
                            db,
                            audit,
                            authAuditRecord(
                                requestId, null, null, endpoint, carriedCode(exc), idempotencyKey,
                                client, listOf("source_identifier", "invite_code", "display_name"), now,
                            ),
                        )
                        throw exc
                    }
                    recordSuccessAuditQuietly(
                        db,
                        audit,
                        authAuditRecord(
                            requestId, view.accountId, view.credential?.credentialId, endpoint, "ok",
                            idempotencyKey, client,
                            listOf("source_identifier", "invite_code", "display_name"), now,
                        ),
                    )
                    AUTH_ACCESS_LOG.info(
                        "[auth] action=self_register surface=agent status=ok account_id={} request_id={}",
                        view.accountId, requestId,
                    )
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = AUTH_API_VERSION),
                        view,
                        AccountRegistrationView.serializer(),
                    )
                } catch (exc: Throwable) {
                    AUTH_ACCESS_LOG.warn(
                        "[auth] action=self_register surface=agent status=failed code={}",
                        carriedCode(exc),
                    )
                    call.respondMappedError(exc)
                }
            }

            // ---- GET /self-registration/policy：注册政策与剩余配额（FG-03） ----
            get("/self-registration/policy") {
                try {
                    requireAuthVersionHeader(call, AUTH_API_VERSION)
                    val requestId = requestIdOf(call)
                    val unregistered = call.request.queryParameters.names()
                        .filterNot { it in emptySet<String>() }
                    if (unregistered.isNotEmpty()) {
                        throw RouteInputException(
                            "查询参数未登记（OCH-1005）: ${unregistered.sorted().joinToString(", ")}",
                            OchErrorCode.OCH_1005,
                        )
                    }
                    val policy: RegistrationPolicy = registration.policy
                    val view = RegistrationPolicyView(
                        enabled = policy.selfRegistrationEnabled,
                        verificationMethod = policy.verificationMethod?.let { method ->
                            when (method) {
                                openchat.registration.VerificationMethod.INVITE_CODE ->
                                    openchat.contracts.model.VerificationMethod.INVITE_CODE
                            }
                        },
                        dailyQuotaPerSource = policy.dailyQuotaPerSource.toLong(),
                        rateLimitRequests = policy.rateLimitRequests.toLong(),
                        rateLimitWindowSeconds = policy.rateLimitWindowSeconds,
                        retryAfterSeconds = policy.retryAfterSeconds,
                    )
                    call.respondEnvelope(
                        HttpStatusCode.OK,
                        Meta(requestId = requestId, apiVersion = AUTH_API_VERSION),
                        view,
                        RegistrationPolicyView.serializer(),
                    )
                } catch (exc: Throwable) {
                    call.respondMappedError(exc)
                }
            }
        }
    }
}

// ---------------- 请求头与审计 ----------------

/** 版本门（手册 2.3：头与路径主版本不一致 OCH-4003，不静默降级）。 */
private fun requireAuthVersionHeader(call: ApplicationCall, expected: String) {
    val headerVersion = call.request.headers["X-Openchat-Api-Version"]
    if (headerVersion?.trim() != expected) {
        throw RouteInputException(
            "X-Openchat-Api-Version 头缺失或与路径主版本 $expected 不一致: " +
                (headerVersion?.trim() ?: "<缺失>"),
            OchErrorCode.OCH_4003,
        )
    }
}

/** 请求 ID：缺失时服务端生成（与管线同口径）。 */
private fun requestIdOf(call: ApplicationCall): String =
    call.request.headers["X-Openchat-Request-Id"]?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()

/** 幂等键必填（手册 2.7；缺失 OCH-1002，不自动兜底）。 */
private fun requireIdempotencyKey(call: ApplicationCall): String =
    call.request.headers["X-Openchat-Idempotency-Key"]?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw RouteInputException("缺少幂等键（OCH-1002）", OchErrorCode.OCH_1002)

/**
 * 匿名入口的审计事实（D-A-125）：无 `caller`，故 `source` 取注册 / 登录通道对应的主体来源，
 * `credential_id` 在登录成功时记会话 ID、自助注册成功时记凭证 ID；参数清单只记**字段名**
 * （不记口令 / 令牌 / 邀请码明文，SEC-010 同口径）。
 */
private fun authAuditRecord(
    requestId: String,
    accountId: String?,
    credentialId: String?,
    endpoint: String,
    result: String,
    idempotencyKey: String?,
    client: String?,
    paramFields: List<String>,
    occurredAt: String,
): ApiRequestAuditWriter.Record = ApiRequestAuditWriter.Record(
    requestId = requestId,
    accountId = accountId,
    credentialId = credentialId,
    source = if ("/api/agent/v1" in endpoint) {
        openchat.contracts.model.Source.AGENT
    } else {
        openchat.contracts.model.Source.APP
    },
    endpoint = endpoint,
    result = result,
    idempotencyKey = idempotencyKey,
    serverSeq = null,
    client = client,
    paramFields = paramFields,
    paramsDigest = java.security.MessageDigest.getInstance("SHA-256")
        .digest((requestId + endpoint + result).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) },
    occurredAt = occurredAt,
)

private fun carriedCode(exc: Throwable): String =
    carriedErrorCode(exc)?.code ?: OchErrorCode.OCH_7002.code

/**
 * 取已签发凭证的到期时刻：凭证本体在 `agent_credential` 表里带 `expires_at`（规格 11 要求
 * 凭证必须带过期时间，签发时由 TTL 计算），故按 ID 读回即可，不做时间外推。
 */
private fun credentialsExpiryOf(credentialId: String, db: SqliteDatabase): String =
    openchat.core.auth.AgentCredentialService(db).byId(credentialId).expiresAt
        ?: throw IllegalStateException("已签发凭证缺少 expires_at（规格 11 要求凭证必须带过期时间）")

// ---------------- 枚举跨层映射（编译器兜底防漏配） ----------------

private fun contractActorType(value: DomainActorType): ContractActorType = when (value) {
    DomainActorType.HUMAN -> ContractActorType.HUMAN
    DomainActorType.AI -> ContractActorType.AGENT
}

private fun contractChannel(value: openchat.core.account.RegisterChannel): ContractRegisterChannel =
    when (value) {
        openchat.core.account.RegisterChannel.HUMAN -> ContractRegisterChannel.HUMAN
        openchat.core.account.RegisterChannel.AGENT -> ContractRegisterChannel.AGENT
    }
