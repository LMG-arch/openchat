package openchat.relay

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** 中继侧隧道状态（与契约 `RelayEndpointState` 同形）。 */
enum class RelayState(val wire: String) {
    ONLINE("online"),
    EXPIRED("expired"),
    UNREGISTERED("unregistered"),
    ;

    companion object {
        fun ofWire(value: String): RelayState =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("未登记的中继状态：$value")
    }
}

/** 注册结果（契约 `RelayRegistrationView`）。 */
data class RelayRegistration(
    val serverId: String,
    val tunnelToken: String,
    val dataEndpoint: String,
    val leaseSeconds: Int,
    val heartbeatIntervalSeconds: Int,
)

/** 心跳结果（契约 `RelayHeartbeatView`）。 */
data class RelayHeartbeat(
    val serverId: String,
    val state: RelayState,
    val leaseExpiresAt: String,
)

/** 端点视图（契约 `RelayEndpointView`）。 */
data class RelayEndpoint(
    val serverId: String,
    val relayType: String,
    val endpointHint: String?,
    val state: RelayState,
    val connections: Int,
    val bytesIn: Long,
    val bytesOut: Long,
)

/** 中继侧可声明的错误（映射到既有错误码，零新增）。 */
class RelayException(
    /** 既有 OCH- 错误码（如 OCH-2006 / OCH-4002 / OCH-5003）。 */
    val code: String,
    override val message: String,
    val httpStatus: Int,
) : RuntimeException(message)

/**
 * 中继注册表：**服务器身份的稳定映射**（AC-27 的核心）。
 *
 * 关键判据：`serverId` 是唯一键，`endpointHint`（中继地址）只是可达别名。
 * 换中继地址 = 更新同一行的 `endpointHint`，**不产生第二行、不改 serverId、不改公钥与指纹**。
 * 这一点由 [register] 的 upsert 语义机械保证，测试以「同一身份 + 三个不同地址」断言。
 *
 * 本类不持有任何服务器私钥或 TLS 会话密钥——它只保存公钥与指纹（本来就是要给客户端看的
 * 公开信息），因此即便中继被攻破也读不到业务明文（AC-26）。
 */
class RelayRegistry(
    private val limits: RelayLimits,
    /** 滥用控制（封禁 / 认证失败封禁 / 速率闸）；默认不限不封，测试与自部署可用缺省。 */
    val abuse: RelayAbuseControl = RelayAbuseControl(limits.abuseLimits()),
    private val clock: () -> Instant = { Instant.now() },
    private val tokenSource: () -> String = { defaultToken() },
    private val dataEndpoint: () -> String = { "tcp://127.0.0.1:0" },
) {
    private data class Entry(
        val serverId: String,
        var relayType: String,
        var endpointHint: String?,
        val identityPublicKey: String,
        val certificateFingerprint: String,
        var tunnelToken: String,
        var leaseExpiresAt: Instant,
        var connections: Int = 0,
        var bytesIn: Long = 0,
        var bytesOut: Long = 0,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /**
     * 注册或更新隧道。
     *
     * - 同一 `serverId` 再次注册：更新 `relayType` / `endpointHint` / 租约，**保留身份字段**；
     * - 不同 `serverId` 但公钥与指纹完全相同：判定为「同一身份换了 ID」——保守拒绝而非静默
     *   接受，避免出现两个身份指向同一密钥（会破坏「地址变化不改身份」的可判定性）。
     */
    fun register(
        serverId: String,
        identityPublicKey: String,
        certificateFingerprint: String,
        relayType: String,
        endpointHint: String?,
    ): RelayRegistration {
        abuse.requireNotBanned(serverId)
        requireKnownRelayType(relayType)

        val conflict = entries.values.firstOrNull {
            it.serverId != serverId &&
                it.identityPublicKey == identityPublicKey &&
                it.certificateFingerprint == certificateFingerprint
        }
        if (conflict != null) {
            throw RelayException(
                code = "OCH-4002",
                message = "该身份公钥已绑定到另一服务器 ID；地址变化必须保持同一身份",
                httpStatus = 409,
            )
        }

        val now = clock()
        val token = tokenSource()
        val expiresAt = now.plusSeconds(limits.leaseSeconds.toLong())

        val entry = entries.compute(serverId) { _, existing ->
            if (existing == null) {
                Entry(
                    serverId = serverId,
                    relayType = relayType,
                    endpointHint = endpointHint,
                    identityPublicKey = identityPublicKey,
                    certificateFingerprint = certificateFingerprint,
                    tunnelToken = token,
                    leaseExpiresAt = expiresAt,
                )
            } else {
                // 关键：身份字段一字不改，只更新可达性相关字段。
                existing.relayType = relayType
                existing.endpointHint = endpointHint
                existing.tunnelToken = token
                existing.leaseExpiresAt = expiresAt
                existing
            }
        }!!

        return RelayRegistration(
            serverId = entry.serverId,
            tunnelToken = entry.tunnelToken,
            dataEndpoint = dataEndpoint(),
            leaseSeconds = limits.leaseSeconds,
            heartbeatIntervalSeconds = limits.heartbeatIntervalSeconds,
        )
    }

    /** 心跳续租。未注册身份明确报 OCH-4002（不静默成功）。 */
    fun heartbeat(serverId: String): RelayHeartbeat {
        abuse.requireNotBanned(serverId)
        val entry = entries[serverId]
            ?: throw RelayException("OCH-4002", "服务器身份尚未注册隧道", 409)

        val now = clock()
        val state = if (now.isAfter(entry.leaseExpiresAt)) RelayState.EXPIRED else RelayState.ONLINE
        if (state == RelayState.ONLINE) {
            entry.leaseExpiresAt = now.plusSeconds(limits.leaseSeconds.toLong())
        }
        return RelayHeartbeat(
            serverId = entry.serverId,
            state = state,
            leaseExpiresAt = entry.leaseExpiresAt.toString(),
        )
    }

    /** 端点与流量视图。未注册返回 `unregistered` 同形回执，不泄漏是否存在。 */
    fun endpoint(serverId: String): RelayEndpoint {
        abuse.requireNotBanned(serverId)
        val entry = entries[serverId]
        if (entry == null) {
            return RelayEndpoint(
                serverId = serverId,
                relayType = "self_hosted",
                endpointHint = null,
                state = RelayState.UNREGISTERED,
                connections = 0,
                bytesIn = 0,
                bytesOut = 0,
            )
        }
        val now = clock()
        val state = if (now.isAfter(entry.leaseExpiresAt)) RelayState.EXPIRED else RelayState.ONLINE
        return RelayEndpoint(
            serverId = entry.serverId,
            relayType = entry.relayType,
            endpointHint = entry.endpointHint,
            state = state,
            connections = entry.connections,
            bytesIn = entry.bytesIn,
            bytesOut = entry.bytesOut,
        )
    }

    /** 注销：移除隧道与租约。重复注销幂等（不报错、不产生第二次副作用）。 */
    fun deregister(serverId: String): Boolean {
        abuse.requireNotBanned(serverId)
        entries.remove(serverId)
        return true
    }

    /**
     * 数据面接入：按 `serverId` + `tunnelToken` 认证并占用一个连接槽。
     *
     * 超限（CFG-51 语义）**拒绝新连接，但不踢已有连接**（与 WS 超限先例 D-A-026 同型）；
     * 累计流量达上限（CFG-50 语义）同样只拒新。两者都用既有 OCH-5003，不新增错误码。
     */
    fun openConnection(serverId: String, tunnelToken: String): RelayConnectionHandle {
        abuse.requireNotBanned(serverId)
        val entry = entries[serverId]
            ?: run {
                abuse.onAuthFailure(serverId)
                throw RelayException("OCH-2006", "隧道票据无效：服务器身份未注册", 401)
            }
        if (!constantTimeEquals(entry.tunnelToken, tunnelToken)) {
            abuse.onAuthFailure(serverId)
            throw RelayException("OCH-2006", "隧道票据无效", 401)
        }
        abuse.onAuthSuccess(serverId)
        if (clock().isAfter(entry.leaseExpiresAt)) {
            throw RelayException("OCH-4002", "隧道租约已过期，请先心跳续租", 409)
        }
        synchronized(entry) {
            if (entry.connections >= limits.maxConnectionsPerServer) {
                throw RelayException(
                    "OCH-5003",
                    "连接数超限（上限 ${limits.maxConnectionsPerServer}）；拒绝新连接，既有隧道不受影响",
                    429,
                )
            }
            if (entry.bytesIn + entry.bytesOut >= limits.maxBytesPerServer) {
                throw RelayException(
                    "OCH-5003",
                    "中继流量额度已用尽（上限 ${limits.maxBytesPerServer} 字节）；拒绝新连接，既有隧道不受影响",
                    429,
                )
            }
            entry.connections += 1
        }
        return RelayConnectionHandle(serverId)
    }

    /** 关闭连接：释放连接槽。重复关闭不重复减计数。 */
    fun closeConnection(handle: RelayConnectionHandle) {
        if (!handle.released.compareAndSet(false, true)) return
        entries[handle.serverId]?.let { entry ->
            synchronized(entry) {
                if (entry.connections > 0) entry.connections -= 1
            }
        }
    }

    /** 记账：只计字节数，**不解析内容**（中继读不到明文，也没有解析路径）。 */
    fun accountBytes(serverId: String, bytesIn: Long, bytesOut: Long) {
        val entry = entries[serverId] ?: return
        synchronized(entry) {
            entry.bytesIn += bytesIn
            entry.bytesOut += bytesOut
        }
    }

    /**
     * 速率闸：转发**之前**过一道（CFG-52 语义）。
     *
     * 返回 [RelayRateDecision.Throttled] 时调用方必须显式关闭该逻辑流，不能继续搬运字节。
     * 中继只按字节计数判定，不看内容——速率控制因此不含任何业务语义（规格 773）。
     */
    fun admitBytes(serverId: String, bytes: Long): RelayRateDecision = abuse.admitBytes(serverId, bytes)

    fun stateOf(serverId: String): RelayState {
        val entry = entries[serverId] ?: return RelayState.UNREGISTERED
        return if (clock().isAfter(entry.leaseExpiresAt)) RelayState.EXPIRED else RelayState.ONLINE
    }

    private fun requireKnownRelayType(relayType: String) {
        if (relayType !in KNOWN_RELAY_TYPES) {
            throw RelayException(
                "OCH-1007",
                "未登记的中继类型：$relayType；可用值 ${KNOWN_RELAY_TYPES.joinToString()}（不存在「明文转发」类型）",
                422,
            )
        }
    }

    companion object {
        /** CFG-47 的已登记标识集合（契约 `RelayType` 枚举同源）。 */
        val KNOWN_RELAY_TYPES: Set<String> =
            linkedSetOf("official_public", "self_hosted", "third_party_compatible")

        private fun defaultToken(): String {
            val raw = ByteArray(32)
            SecureRandom().nextBytes(raw)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        }

        /** 恒定时间比较，避免按字节短路泄漏票据前缀。 */
        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
}

/** 数据面连接的句柄；`released` 保证幂等释放。 */
class RelayConnectionHandle internal constructor(val serverId: String) {
    internal val released = java.util.concurrent.atomic.AtomicBoolean(false)
}
