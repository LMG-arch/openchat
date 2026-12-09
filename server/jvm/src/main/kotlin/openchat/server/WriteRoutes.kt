package openchat.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Meta
import openchat.contracts.model.RateLimitInfo
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.core.infra.carriedErrorCode
import org.slf4j.LoggerFactory

private val WRITE_ACCESS_LOG = LoggerFactory.getLogger("openchat.server.access")

/**
 * 标准写操作 HTTP 胶水（计划书 4.2 / T-P1-08）：把请求头装配为 [WritePipeline.WriteRequest]，
 * 执行 8 步标准序列并把结果映射为统一三段封装（手册 2.4）。
 *
 * P2 起的所有写路由复用本装配：版本门 / 认证 / 幂等 / 限流 / 事务审计在管线内完成，
 * 路由只需提供 endpoint、已校验参数的字段清单与规范化参数指纹源（契约先行：只允许
 * 契约登记的字段进指纹源，未登记过滤参数由路由层拒绝——手册 2.6）。
 */
suspend fun <T> ApplicationCall.executeStandardWrite(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    endpoint: String,
    pathVersion: String = SERVER_API_VERSION,
    paramFields: List<String>,
    paramsDigestSeed: String,
    resultSerializer: KSerializer<T>,
    /**
     * 提交后钩子（T-P5-08）：写事务已提交、响应尚未返回时调用；[Boolean] 参数表示本次是否
     * 为幂等重放（重放不产生新的业务事实，副作用应跳过）。默认空实现，既有调用点零改动。
     * 钩子内抛出的异常不得影响本次写结果（已提交的事实不可回滚），调用方须自行收敛。
     */
    postCommit: (replayed: Boolean) -> Unit = {},
    domainCall: (WritePipeline.WriteTxContext) -> T,
) {
    val request = WritePipeline.WriteRequest(
        pathVersion = pathVersion,
        headerVersion = request.header("X-Openchat-Api-Version"),
        requestId = request.header("X-Openchat-Request-Id"),
        endpoint = endpoint,
        authorization = request.header("Authorization"),
        idempotencyKey = request.header("X-Openchat-Idempotency-Key"),
        client = request.header("X-Openchat-Client"),
        paramFields = paramFields,
        paramsDigestSeed = paramsDigestSeed,
    )
    try {
        val outcome = pipeline.execute(request, resultSerializer, domainCall)
        // 提交后副作用（T-P5-08 推送通知）：写已提交，钩子异常不得改变本次结果
        // （已落库的事实不可撤回，也不因此返回失败给客户端）。
        runCatching { postCommit(outcome.replayed) }
        WRITE_ACCESS_LOG.info(
            "[write] endpoint={} status=ok account_id={} seq={} replayed={} request_id={}",
            endpoint, outcome.accountId, outcome.serverSeq, outcome.replayed, outcome.requestId,
        )
        val remaining = rateLimiter.peek(outcome.accountId, System.currentTimeMillis())
        val meta = Meta(
            requestId = outcome.requestId,
            apiVersion = pathVersion,
            serverSeq = outcome.serverSeq,
            rateLimit = RateLimitInfo(
                limit = remaining.limit,
                remaining = remaining.remaining,
            ),
        )
        respondEnvelope(HttpStatusCode.OK, meta, outcome.result, resultSerializer)
    } catch (exc: Throwable) {
        if (exc is CancellationException) throw exc
        // 手册 2.5：message 由管线统一清洗（已登记码回显领域语义，未登记码回显稳定文案），
        // 传输层不再二次加工，避免两处口径漂移。资源保护触发（OCH-5xxx）时 meta.rate_limit
        // 回填登记限额（手册 2.10，T-P5-03）。
        val code = carriedErrorCode(exc) ?: OchErrorCode.OCH_7002
        WRITE_ACCESS_LOG.warn(
            "[write] endpoint={} status=failed code={} request_id={}",
            endpoint, code.code, (exc as? WritePipeline.PipelineRejection)?.requestId ?: "-",
        )
        respondError(
            code,
            retryAfterSeconds = (exc as? WritePipeline.ErrorCodeCarrier)?.retryAfterSeconds,
            requestIdOverride = (exc as? WritePipeline.PipelineRejection)?.requestId,
            rateLimit = (exc as? WritePipeline.ErrorCodeCarrier)?.rateLimit,
        ) { exc.message ?: code.code }
    }
}
