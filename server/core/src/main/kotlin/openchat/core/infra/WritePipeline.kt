package openchat.core.infra

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import openchat.contracts.OpenchatJson
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.RateLimitInfo
import openchat.contracts.model.Source
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlin.concurrent.withLock

/**
 * 标准写操作执行序列（计划书 4.2 / T-P1-08：审计日志、source 标注、幂等框架、资源保护限流骨架）。
 *
 * 任何写接口必须依次执行，缺一步即视为该任务未完成：
 *  1. 解析接口版本：`X-Openchat-Api-Version` 与路径主版本不一致（含缺失）→ OCH-4003；
 *  2. 认证：统一中间件解析设备会话 / Agent 凭证（校验绑定、过期与吊销）→ OCH-2001—2004；
 *  3. 幂等：幂等键必填（缺失 OCH-1002）；命中同指纹返回首次业务结果与首次 meta；
 *     同键不同参数 → OCH-4001，不执行第二次写入；
 *  4. 资源保护：请求速率（CFG-31）触发 → OCH-5001（retryable）+ 建议退避（CFG-35）+
 *     资源保护事件事实，不静默丢弃；
 *  5. 权限：资源作者、关系状态、受众等逐项校验由领域服务在领域调用内完成
 *     （管线传入 [CallerContext]，不读取 actor_type，计划书 4.2 第 5 步）；
 *  6. 事务：业务表、source、凭证 ID、服务端序号与审计行同一事务原子生效；
 *  7. 事件事实：提交后产出 [Outcome]（事件信封身份 / 主体 / 序号字段的同源事实）；
 *     不可变事件与 EventDelivery 由领域服务经 EventService.append 在第 6 步同一事务内
 *     写入（T-P2-05 接线，D-A-044：事件游标继承本写全局序号；业务回滚不留孤儿事件）；
 *     限流触发经 [ResourceProtectionBus] 产出资源保护事实。
 *  8. 返回稳定机器可读错误码或成功结果；失败事务回滚，不产生部分可见的假状态，
 *     失败本身仍追加一行审计（result = OCH- 错误码）。
 *
 * 审计口径（手册 2.13）：每个到达认证后的请求恰好一行审计；认证前的请求（版本门 /
 * 无凭证）没有可归属的调用方身份，不产生审计行（不写假 source，D-A-026）。
 */
class WritePipeline(
    private val db: SqliteDatabase,
    private val authResolver: CallerAuthResolver,
    private val idempotency: WriteIdempotencyService,
    private val audit: ApiRequestAuditWriter,
    private val rateLimiter: RateLimiter,
    private val protectionBus: ResourceProtectionBus,
    private val idempotencyTtlSeconds: Long, // CFG-41
    private val retryAfterSeconds: Long, // CFG-35
    private val sourceTagEnabled: Boolean, // CFG-34
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {

    /** 写请求输入（传输层胶水从 Ktor 请求头装配，P2 路由复用同一装配）。 */
    data class WriteRequest(
        val pathVersion: String,
        val headerVersion: String?,
        val requestId: String?,
        val endpoint: String,
        val authorization: String?,
        val idempotencyKey: String?,
        val client: String?,
        /** 已校验参数的字段名清单（审计脱敏：只记字段名，不记值，附录 F）。 */
        val paramFields: List<String>,
        /** 规范化请求参数字符串（指纹源；调用方按契约字段序规范化）。 */
        val paramsDigestSeed: String,
    )

    /** 写事务上下文：领域调用经 [connection] 参与管线事务，序号与审计同事务生效。 */
    class WriteTxContext(
        val connection: java.sql.Connection,
        val caller: CallerContext,
        val requestId: String,
        val idempotencyKey: String?,
        val serverSeq: Long,
        val now: String,
    )

    /** 写操作结果（第 7 步事件事实载体：附录 D 信封身份 / 主体 / 序号字段同源）。 */
    sealed interface Outcome<out T> {
        abstract val result: T
        abstract val requestId: String
        abstract val serverSeq: Long?
        abstract val source: Source

        /**
         * 对外暴露的来源标注（CFG-34）：开启时返回 [source]，关闭时返回 null。
         * 关闭只影响事件信封 / 界面展示，审计行本身的 source 与凭证 ID 一条不少
         * （规格 175 / 176 行：审计记录、幂等、凭证绑定、序号、权限校验均不减少）。
         */
        val sourceTag: Source? get() = if (sourceTagForClients) source else null
        val sourceTagForClients: Boolean
        abstract val accountId: String
        abstract val credentialRef: String
        abstract val endpoint: String
        abstract val idempotencyKey: String?
        abstract val replayed: Boolean
        abstract val paramFields: List<String>

        /** 首次执行成功（幂等未命中路径）。 */
        data class Executed<T>(
            override val result: T,
            override val requestId: String,
            override val serverSeq: Long,
            override val source: Source,
            override val accountId: String,
            override val credentialRef: String,
            override val endpoint: String,
            override val idempotencyKey: String?,
            override val paramFields: List<String>,
            override val sourceTagForClients: Boolean,
        ) : Outcome<T> {
            override val replayed: Boolean get() = false
        }

        /** 幂等命中重放：返回首次业务结果与首次 meta（不再执行领域写入）。 */
        data class Replayed<T>(
            override val result: T,
            override val requestId: String,
            override val serverSeq: Long,
            override val source: Source,
            override val accountId: String,
            override val credentialRef: String,
            override val endpoint: String,
            override val idempotencyKey: String?,
            override val paramFields: List<String>,
            override val sourceTagForClients: Boolean,
        ) : Outcome<T> {
            override val replayed: Boolean get() = true
        }
    }

    /**
     * 管线拒绝：携带契约登记错误码与服务端解析的 request_id（响应 meta 与审计行同源可追踪）；
     * retryAfterSeconds 仅可重试类（OCH-5xxx）提供；rateLimit 携带触发类资源保护的登记限额
     * （meta.rate_limit 回填，手册 2.10 / T-P5-03）。
     */
    class PipelineRejection(
        message: String,
        override val errorCode: OchErrorCode,
        override val retryAfterSeconds: Long? = null,
        override val rateLimit: RateLimitInfo? = null,
        val requestId: String? = null,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause), ErrorCodeCarrier

    /** 稳定错误码载体：领域异常实现它即可被管线与响应层映射（手册 2.5）。 */
    interface ErrorCodeCarrier {
        val errorCode: OchErrorCode
        val retryAfterSeconds: Long? get() = null

        /** 触发类资源保护（OCH-5xxx）携带的登记限额；非资源保护触发为 null。 */
        val rateLimit: RateLimitInfo? get() = null
    }

    fun <T> execute(
        request: WriteRequest,
        resultSerializer: KSerializer<T>,
        domainCall: (WriteTxContext) -> T,
    ): Outcome<T> {
        val now = UtcClock.now()
        val requestId = request.requestId?.trim()?.takeIf { it.isNotEmpty() } ?: UuidV7.generate()

        // ---- 第 1 步：接口版本门（手册 2.3：头与路径主版本不一致拒绝，不静默降级） ----
        if (request.headerVersion?.trim() != request.pathVersion) {
            throw PipelineRejection(
                "X-Openchat-Api-Version 头缺失或与路径主版本 ${request.pathVersion} 不一致: " +
                    (request.headerVersion?.trim() ?: "<缺失>"),
                OchErrorCode.OCH_4003,
                requestId = requestId,
            )
        }

        // ---- 第 2—8 步：认证起进入进程内写临界区（T-P2-04 / H06） ----
        // 认证、幂等查询与写事务都读共享连接：并发请求必须整体按序排队——认证判定
        // 看到的是已提交状态（一键停用后的并发请求被拒绝，13.8）、幂等命中不重复执行
        // 领域写入、序号在事务内单调分配（规格 13.8 / 20.3：冲突以服务端序号为准）。
        return db.writeLock.withLock {
            executeAuthorized(request, resultSerializer, domainCall, now, requestId)
        }
    }

    private fun <T> executeAuthorized(
        request: WriteRequest,
        resultSerializer: KSerializer<T>,
        domainCall: (WriteTxContext) -> T,
        now: String,
        requestId: String,
    ): Outcome<T> {
        // ---- 第 2 步：认证（统一中间件；失败无已认证身份，不产生审计行，D-A-026） ----
        val caller = authResolver.resolve(request.authorization)

        // ---- 第 3 步：幂等（键必填；命中返回首次结果；同键不同参数冲突） ----
        val idempotencyKey = request.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: failWithAudit(
                caller, requestId, request, OchErrorCode.OCH_1002, null, now,
            ) { "X-Openchat-Idempotency-Key 头缺失：全部写接口必填，服务端不自动兜底（手册 2.3 / 2.7）" }
        val fingerprint = sha256Hex(request.paramsDigestSeed)
        when (val lookup = idempotency.lookup(caller.credentialRef, idempotencyKey, fingerprint, now)) {
            is WriteIdempotencyService.Lookup.Hit -> {
                val firstSeq = storedServerSeq(lookup.metaJson, caller, requestId, request, idempotencyKey, now)
                // 重放审计（D-A-440）：调用方可能复用同一 X-Openchat-Request-Id 重试，该值是
                // api_request 主键。审计写失败（含主键被其它请求占用）必须转化为稳定错误码，
                // 不得让原始 SQLException 逃逸、也不得返回未记账的成功结果。
                try {
                    val record = auditRecord(
                        caller, requestId, request, "ok", idempotencyKey, firstSeq, now,
                    )
                    db.transaction { audit.recordReplay(it, record) }
                } catch (exc: Throwable) {
                    if (exc is CancellationException) throw exc
                    System.err.println(
                        "[write-pipeline] replay audit write failed request_id=$requestId " +
                            "endpoint=${request.endpoint}",
                    )
                    exc.printStackTrace()
                    throw PipelineRejection(
                        "平台内部错误（${OchErrorCode.OCH_7002.code}），详情见服务端日志",
                        OchErrorCode.OCH_7002,
                        requestId = requestId,
                        cause = exc,
                    )
                }
                return Outcome.Replayed(
                    result = OpenchatJson.decodeFromString(resultSerializer, lookup.resultJson),
                    requestId = requestId,
                    serverSeq = firstSeq,
                    source = caller.source,
                    accountId = caller.accountId,
                    credentialRef = caller.credentialRef,
                    endpoint = request.endpoint,
                    idempotencyKey = idempotencyKey,
                    paramFields = request.paramFields,
                    sourceTagForClients = sourceTagEnabled,
                )
            }
            WriteIdempotencyService.Lookup.Conflict ->
                failWithAudit(caller, requestId, request, OchErrorCode.OCH_4001, idempotencyKey, now) {
                    "幂等键重用但请求参数不同（OCH-4001），不执行第二次写入"
                }
            WriteIdempotencyService.Lookup.Miss -> Unit
        }

        // ---- 第 4 步：资源保护——请求速率（CFG-31 / CFG-35 / H11，阈值对所有账号一致） ----
        val decision = rateLimiter.consume(caller.accountId, nowMillis())
        if (!decision.allowed) {
            // meta.rate_limit 回填（手册 2.10）：limit / 剩余 / 窗口重置 / 建议退避
            val rateLimitInfo = RateLimitInfo(
                limit = decision.limit,
                remaining = decision.remaining,
                resetAfterSeconds = decision.resetAfterSeconds,
                retryAfterSeconds = retryAfterSeconds,
            )
            val propagation = protectionBus.publish(
                ResourceProtectionBus.ProtectionTriggered(
                    accountId = caller.accountId,
                    kind = "rate_limit",
                    endpoint = request.endpoint,
                    limit = decision.limit,
                    retryAfterSeconds = retryAfterSeconds,
                    source = caller.source,
                    occurredAt = now,
                ),
            )
            val message = buildString {
                append("请求速率超过 OCH_LIMIT_REQUESTS_PER_MINUTE（CFG-31），建议退避 $retryAfterSeconds 秒后重试")
                if (propagation.isNotEmpty()) {
                    append("；资源保护事实投递到 ${propagation.size} 个监听器失败（R13 显式暴露）")
                }
            }
            failWithAudit(
                caller, requestId, request, OchErrorCode.OCH_5001, idempotencyKey, now,
                retryAfterSeconds = retryAfterSeconds,
                rateLimit = rateLimitInfo,
            ) { message }
        }

        // ---- 第 5—6 步：权限（领域调用内逐项校验）+ 事务（业务表、source、序号、审计同事务） ----
        val executed = try {
            db.transaction { connection ->
                val serverSeq = ServerSequenceAllocator.next(connection, now)
                val txContext = WriteTxContext(
                    connection = connection,
                    caller = caller,
                    requestId = requestId,
                    idempotencyKey = idempotencyKey,
                    serverSeq = serverSeq,
                    now = now,
                )
                val result = domainCall(txContext)
                audit(
                    caller, requestId, request, "ok", idempotencyKey,
                    serverSeq = serverSeq, occurredAt = now, connection = connection,
                )
                idempotency.store(
                    connection = connection,
                    callerScope = caller.credentialRef,
                    accountId = caller.accountId,
                    endpoint = request.endpoint,
                    idempotencyKey = idempotencyKey,
                    fingerprint = fingerprint,
                    resultJson = OpenchatJson.encodeToString(resultSerializer, result),
                    metaJson = """{"server_seq":$serverSeq}""",
                    ttlSeconds = idempotencyTtlSeconds,
                    now = now,
                )
                result to serverSeq
            }
        } catch (exc: Throwable) {
            if (exc is CancellationException) throw exc
            // ---- 第 8 步（失败路径）：事务已回滚，无部分可见状态；失败仍留一行审计 ----
            val carried = carriedErrorCode(exc)
            val code = carried ?: OchErrorCode.OCH_7002
            val carrier = exc as? ErrorCodeCarrier
            if (carried != null && carried in CAPACITY_ERROR_CODES) {
                // 资源保护类领域触发（媒体大小 OCH-5002 / 存储上限 OCH-5004 等）：写入资源
                // 保护事实（手册 2.10「写入资源保护事件，不静默丢弃」，T-P5-03 五类接线）。
                protectionBus.publish(
                    ResourceProtectionBus.ProtectionTriggered(
                        accountId = caller.accountId,
                        kind = CAPACITY_KIND_BY_CODE.getValue(carried),
                        endpoint = request.endpoint,
                        limit = carrier?.rateLimit?.limit,
                        retryAfterSeconds = carrier?.retryAfterSeconds,
                        source = caller.source,
                        occurredAt = now,
                    ),
                )
            }
            if (carried == null) {
                // 平台异常必须留服务端日志：稳定文案已向调用方承诺「详情见服务端日志」，
                // 无此行则承诺落空、排障无门（T-P2-10 排障发现）。细节只进日志，
                // 不向 HTTP 响应回显（手册 2.5 不泄露内部细节口径不变）。
                System.err.println(
                    "[write-pipeline] unexpected failure request_id=$requestId endpoint=${request.endpoint}")
                exc.printStackTrace()
            }
            failWithAudit(
                caller, requestId, request, code, idempotencyKey, now,
                // 资源保护类领域触发（OCH-5xxx）：登记限额随拒绝回填 meta.rate_limit（手册 2.10）
                retryAfterSeconds = carrier?.retryAfterSeconds,
                rateLimit = carrier?.rateLimit,
                cause = exc,
            ) {
                // 手册 2.5：已登记错误码的领域异常消息可回显（领域层只写业务语义，不含堆栈 / SQL /
                // 凭证 / 绝对路径）；无登记码的平台异常一律回显稳定文案，原始文本只进 cause 供日志，
                // 经 HTTP 层返回时不会泄露内部细节。
                if (carried != null) exc.message ?: code.code else "平台内部错误（${code.code}），详情见服务端日志"
            }
        }

        // ---- 第 7 步：写结果事实（不可变事件与 EventDelivery 随 T-P2-05 接线） ----
        return Outcome.Executed(
            result = executed.first,
            requestId = requestId,
            serverSeq = executed.second,
            source = caller.source,
            accountId = caller.accountId,
            credentialRef = caller.credentialRef,
            endpoint = request.endpoint,
            idempotencyKey = idempotencyKey,
            paramFields = request.paramFields,
            sourceTagForClients = sourceTagEnabled,
        )
    }

    // ---------- 内部 ----------

    /**
     * 认证后失败统一出口：追加失败审计行（独立事务，业务事务已回滚）后抛出稳定拒绝。
     *
     * 审计行 `request_id` 是主键（M003）：若调用方复用了已被占用的 request_id，失败审计
     * 无法再写一行。此时**不得**让审计写异常覆盖原始稳定错误码（D-A-440）——记录到服务端
     * 日志后仍抛原 [PipelineRejection]；既有审计行只追加不修改，保持不可变。
     */
    private fun failWithAudit(
        caller: CallerContext,
        requestId: String,
        request: WriteRequest,
        code: OchErrorCode,
        idempotencyKey: String?,
        occurredAt: String,
        retryAfterSeconds: Long? = null,
        rateLimit: RateLimitInfo? = null,
        cause: Throwable? = null,
        message: () -> String,
    ): Nothing {
        try {
            audit(caller, requestId, request, code.code, idempotencyKey, serverSeq = null, occurredAt = occurredAt)
        } catch (auditFailure: Throwable) {
            if (auditFailure is CancellationException) throw auditFailure
            System.err.println(
                "[write-pipeline] failure audit write failed request_id=$requestId " +
                    "endpoint=${request.endpoint} result=${code.code}",
            )
            auditFailure.printStackTrace()
        }
        throw PipelineRejection(message(), code, retryAfterSeconds, rateLimit, requestId, cause)
    }

    private fun auditRecord(
        caller: CallerContext,
        requestId: String,
        request: WriteRequest,
        result: String,
        idempotencyKey: String?,
        serverSeq: Long?,
        occurredAt: String,
    ): ApiRequestAuditWriter.Record = ApiRequestAuditWriter.Record(
        requestId = requestId,
        accountId = caller.accountId,
        credentialId = caller.credentialRef,
        source = caller.source,
        endpoint = request.endpoint,
        result = result,
        idempotencyKey = idempotencyKey,
        serverSeq = serverSeq,
        client = request.client,
        paramFields = request.paramFields,
        paramsDigest = sha256Hex(request.paramsDigestSeed),
        occurredAt = occurredAt,
    )

    private fun audit(
        caller: CallerContext,
        requestId: String,
        request: WriteRequest,
        result: String,
        idempotencyKey: String?,
        serverSeq: Long?,
        occurredAt: String,
        connection: java.sql.Connection? = null,
    ) {
        val record = auditRecord(caller, requestId, request, result, idempotencyKey, serverSeq, occurredAt)
        if (connection != null) {
            audit.record(connection, record)
        } else {
            db.transaction { audit.record(it, record) }
        }
    }

    /** 幂等记录 meta 解析（首次 server_seq）；损坏即平台异常 OCH-7002，失败仍留审计。 */
    private fun storedServerSeq(
        metaJson: String,
        caller: CallerContext,
        requestId: String,
        request: WriteRequest,
        idempotencyKey: String?,
        occurredAt: String,
    ): Long {
        return try {
            OpenchatJson.parseToJsonElement(metaJson).jsonObject["server_seq"]?.jsonPrimitive?.long
                ?: throw IllegalStateException("幂等记录 meta 缺少 server_seq")
        } catch (exc: Exception) {
            failWithAudit(caller, requestId, request, OchErrorCode.OCH_7002, idempotencyKey, occurredAt, cause = exc) {
                "幂等记录 meta 无法解析（OCH-7002）"
            }
        }
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        /** 资源保护类登记错误码（手册 2.10 五类：速率 / 媒体大小 / 连接数 / 存储 / 补拉）。 */
        val CAPACITY_ERROR_CODES = setOf(
            OchErrorCode.OCH_5001, OchErrorCode.OCH_5002, OchErrorCode.OCH_5003,
            OchErrorCode.OCH_5004, OchErrorCode.OCH_5005,
        )

        /** 触发类别（snake_case，资源保护事件载荷 kind 字段；T-P5-03 五类接线）。 */
        val CAPACITY_KIND_BY_CODE = mapOf(
            OchErrorCode.OCH_5001 to "rate_limit",
            OchErrorCode.OCH_5002 to "media_size",
            OchErrorCode.OCH_5003 to "ws_connection",
            OchErrorCode.OCH_5004 to "storage",
            OchErrorCode.OCH_5005 to "event_pull",
        )
    }
}
