package openchat.relay

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 公共中继的滥用控制（规格 10.10「可靠性与滥用控制」段，777—784 行；计划书 T-P7-05）。
 *
 * 规格 782 对**公共中继**提出四项义务：注册或邀请机制、滥用封禁、流量限制、运营者联系方式。
 * 本类的落点是前三项里所有**能机械校验**的部分（联系方式在启动日志与部署文档，D-A-137）：
 *
 * | 规格要求 | 落地形态 |
 * |---|---|
 * | 注册 / 邀请机制 | 运营者签发的中继票据（`RELAY_CREDENTIAL`，恒定时间比较，逐身份一票） |
 * | 滥用封禁 | 运营者显式封禁清单 + 连续认证失败达阈值自动封禁；封禁后一律 `OCH-3005`（403） |
 * | 流量限制 | 累计字节（[RelayLimits.maxBytesPerServer]，CFG-50 语义）+ 每秒速率（[RelayLimits.maxBytesPerSecondPerServer]，CFG-52 语义） |
 *
 * **零新增错误码**：封禁用既有 `OCH-3005`（凭证权限集合不含所需权限），额度与速率用既有
 * `OCH-5003`（连接数超限，语义「拒绝新连接、不踢既有连接」）。**零新增路由 / 表**：本类只在
 * 中继进程内存里工作，不落库（中继不是任何业务事实的权威来源，规格 765）。
 *
 * 封禁与限速全部留**进程内审计流水**（[auditEvents]）：不写业务库、不落盘，运维可从
 * `RelayMain` 启动日志与 `GET /api/relay/v1/endpoints/current` 的流量计数侧面判断。
 */
data class RelayAbuseLimits(
    /** 运营者显式封禁的服务器 ID（`RELAY_BANNED_SERVER_IDS`，逗号分隔）。 */
    val bannedServerIds: Set<String> = emptySet(),
    /** 连续认证失败达此次数即自动封禁；`0` 表示关闭自动封禁（仅用显式清单）。 */
    val authFailureBanThreshold: Int = 5,
    /** 单身份每秒转发字节上限（CFG-52 语义）；`null` 表示不设速率闸（自部署中继默认）。 */
    val maxBytesPerSecondPerServer: Long? = null,
) {
    init {
        require(authFailureBanThreshold >= 0) { "authFailureBanThreshold 不得为负：$authFailureBanThreshold" }
        require(maxBytesPerSecondPerServer == null || maxBytesPerSecondPerServer > 0) {
            "maxBytesPerSecondPerServer 必须为正或 null（禁止设成无限额度的变体）：$maxBytesPerSecondPerServer"
        }
    }
}

/** 滥用控制审计流水的一条（只记连接元数据，**绝不记任何载荷内容**——中继也读不到）。 */
data class RelayAbuseEvent(
    val at: Instant,
    val kind: Kind,
    val serverId: String,
    val detail: String,
) {
    enum class Kind {
        /** 运营者显式封禁。 */
        BANNED,

        /** 连续认证失败达阈值自动封禁。 */
        AUTO_BANNED,

        /** 解封。 */
        UNBANNED,

        /** 封禁态请求被拒（连接元数据级事件，不含业务语义）。 */
        REJECTED_WHILE_BANNED,

        /** 认证失败一次。 */
        AUTH_FAILURE,

        /** 速率超限，显式关闭该逻辑流。 */
        RATE_LIMITED,
    }
}

/** 数据面速率闸的判定结果（显式失败，不静默丢弃——手册 2.10 / 规格 779）。 */
sealed interface RelayRateDecision {
    /** 放行。 */
    data object Allowed : RelayRateDecision

    /** 超限：调用方必须**显式**关闭该流并留审计，不得静默丢字节。 */
    data class Throttled(val retryAfterSeconds: Int, val limitBytesPerSecond: Long) : RelayRateDecision
}

/**
 * 滥用控制中枢（线程安全）。
 *
 * 认证失败计数与封禁集合都是进程内状态：中继重启后重新从 `RELAY_BANNED_SERVER_IDS` 装载，
 * 自动封禁的临时状态清零。这符合「可替换传输组件」定位——中继不是权威来源，不该成为
 * 需要持久化与备份的业务事实（规格 765 / D-A-131）。
 */
class RelayAbuseControl(
    private val limits: RelayAbuseLimits = RelayAbuseLimits(),
    private val clock: () -> Instant = { Instant.now() },
) {
    private val failures = ConcurrentHashMap<String, AtomicInteger>()
    private val banned = ConcurrentHashMap.newKeySet<String>().also { it.addAll(limits.bannedServerIds) }
    private val audit = java.util.Collections.synchronizedList(mutableListOf<RelayAbuseEvent>())

    /** 速率窗口：按整秒对齐的固定窗（`floor(epochSecond)`），窗内累计字节。 */
    private data class RateWindow(var epochSecond: Long = -1, var bytes: Long = 0)

    private val rateWindows = ConcurrentHashMap<String, RateWindow>()

    init {
        limits.bannedServerIds.forEach {
            record(RelayAbuseEvent.Kind.BANNED, it, "由运营者封禁清单装载")
        }
    }

    fun isBanned(serverId: String): Boolean = serverId in banned

    fun bannedCount(): Int = banned.size

    /** 封禁态一律拒绝（注册 / 心跳 / 数据面 / 端点读），错误码为既有 `OCH-3005`。 */
    fun requireNotBanned(serverId: String) {
        if (serverId in banned) {
            record(RelayAbuseEvent.Kind.REJECTED_WHILE_BANNED, serverId, "封禁态请求被拒")
            throw RelayException("OCH-3005", "该服务器身份已被中继运营者封禁", 403)
        }
    }

    /**
     * 记一次认证失败。
     *
     * @return 本次失败是否触发了自动封禁
     */
    fun onAuthFailure(serverId: String): Boolean {
        record(RelayAbuseEvent.Kind.AUTH_FAILURE, serverId, "认证失败")
        val count = failures.computeIfAbsent(serverId) { AtomicInteger(0) }.incrementAndGet()
        val threshold = limits.authFailureBanThreshold
        if (threshold > 0 && count >= threshold && banned.add(serverId)) {
            record(
                RelayAbuseEvent.Kind.AUTO_BANNED,
                serverId,
                "连续认证失败 $count 次达阈值 $threshold，自动封禁",
            )
            return true
        }
        return false
    }

    /** 认证成功：清零失败计数（不自动解封——解封是运营者动作）。 */
    fun onAuthSuccess(serverId: String) {
        failures.remove(serverId)
    }

    /** 运营者封禁（运行期）。幂等。 */
    fun ban(serverId: String, reason: String) {
        if (banned.add(serverId)) {
            record(RelayAbuseEvent.Kind.BANNED, serverId, reason)
        }
    }

    /** 运营者解封。幂等；解封后失败计数一并清零。 */
    fun unban(serverId: String) {
        if (banned.remove(serverId)) {
            record(RelayAbuseEvent.Kind.UNBANNED, serverId, "运营者解封")
        }
        failures.remove(serverId)
    }

    /**
     * 速率闸：按秒窗累计字节。
     *
     * 超限返回 [RelayRateDecision.Throttled] 并留审计；调用方必须**显式关闭该逻辑流**
     * （TCP FIN 对端可感知）而不是丢字节——「资源保护触发必须返回可重试错误，不得静默丢弃」。
     */
    fun admitBytes(serverId: String, bytes: Long): RelayRateDecision {
        val limit = limits.maxBytesPerSecondPerServer ?: return RelayRateDecision.Allowed
        if (bytes <= 0) return RelayRateDecision.Allowed
        val second = clock().epochSecond
        val window = rateWindows.computeIfAbsent(serverId) { RateWindow() }
        synchronized(window) {
            if (window.epochSecond != second) {
                window.epochSecond = second
                window.bytes = 0
            }
            if (window.bytes + bytes > limit) {
                record(
                    RelayAbuseEvent.Kind.RATE_LIMITED,
                    serverId,
                    "本秒已转发 ${window.bytes} 字节，再转发 $bytes 将超过上限 $limit",
                )
                return RelayRateDecision.Throttled(retryAfterSeconds = 1, limitBytesPerSecond = limit)
            }
            window.bytes += bytes
            return RelayRateDecision.Allowed
        }
    }

    /** 审计流水快照（只读；仅连接元数据，零载荷）。 */
    fun auditEvents(): List<RelayAbuseEvent> = synchronized(audit) { audit.toList() }

    fun countOf(kind: RelayAbuseEvent.Kind): Int = synchronized(audit) { audit.count { it.kind == kind } }

    private fun record(kind: RelayAbuseEvent.Kind, serverId: String, detail: String) {
        audit.add(RelayAbuseEvent(clock(), kind, serverId, detail))
    }
}

/** 便捷构造：把 [RelayAbuseLimits] 的速率上限与 [RelayLimits] 对齐时的共用口径。 */
fun RelayLimits.abuseLimits(
    bannedServerIds: Set<String> = emptySet(),
    authFailureBanThreshold: Int = 5,
): RelayAbuseLimits = RelayAbuseLimits(
    bannedServerIds = bannedServerIds,
    authFailureBanThreshold = authFailureBanThreshold,
    maxBytesPerSecondPerServer = maxBytesPerSecondPerServer,
)

/** 供启动日志使用的审计计数（不打印 ID 清单，只打印数量——CK-08 不打密钥同理）。 */
fun RelayAbuseControl.summary(): String =
    "banned=${bannedCount()} auto_banned=${countOf(RelayAbuseEvent.Kind.AUTO_BANNED)} " +
        "rate_limited=${countOf(RelayAbuseEvent.Kind.RATE_LIMITED)}"
