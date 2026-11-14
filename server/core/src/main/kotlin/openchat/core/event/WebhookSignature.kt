package openchat.core.event

import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import openchat.core.infra.wire

/**
 * Webhook 投递签名（T-P2-06 / 手册 2.11 / 规格 7.8：签名、时间戳、防重放必须齐备）。
 *
 * 机制口径（D-A-047）：
 * - 签名密钥 = 服务器身份私钥（CFG-04 `OCH_SERVER_IDENTITY_KEY_PATH`，附录 I 明文把
 *   「Webhook 签名」列入其生效与影响）；SHA256withECDSA / P-256，与身份证书同一密钥对，
 *   接收方用服务器公开身份（证书指纹 / 元信息）验签，不需要为每个订阅另存密钥
 *   （数据目录不含密钥，CFG-64 / H23）；
 * - 时间戳（Unix 秒）编进 signature 字段值内：`t=<unix秒>,v1=<base64(DER 签名)>`——
 *   信封 schema additionalProperties:false 不新增字段，零结构契约变更；防重放由接收方
 *   校验时间戳新鲜度（[REPLAY_WINDOW_SECONDS] 建议窗口）并以 event_id 去重（H20）；
 * - 签名串 = `t=<unix秒>` + 换行 + 信封身份字段按固定顺序换行拼接（[signedString]）。
 *   payload 与 signature 自身不进签名串：payload 为开式 JSON 无跨语言规范序列化形式，
 *   传输机密性与完整性由 HTTPS 承载，签名承担来源认证与防重放；身份字段全部是系统
 *   生成值（UUID v7 / 登记事件 id / RFC 3339 时间 / 枚举 / 整数），不含换行，拼接无歧义。
 */
object WebhookSignature {

    /** 接收方建议的时间戳新鲜度窗口（防重放）；超出窗口视为重放拒绝验签。 */
    const val REPLAY_WINDOW_SECONDS = 300L

    private const val ALGORITHM = "SHA256withECDSA"

    /**
     * 签名覆盖的事件身份字段（附录 D 信封全集除 payload / signature 外的全部字段，
     * 按信封 schema 字段顺序）。
     */
    data class SignedIdentity(
        val eventId: String,
        val eventType: String,
        val eventVersion: Long,
        val serverId: String,
        val occurredAt: String,
        val serverCursor: Long,
        val recipientAccountId: String,
        val actorAccountId: String,
        val source: String,
        val resourceType: String,
        val resourceId: String,
        val traceId: String,
    )

    /** 事件行 → 签名身份字段（source 用线格式，与 event 表 CHECK 同一值清单）。 */
    fun EventRow.signedIdentity(): SignedIdentity = SignedIdentity(
        eventId = eventId,
        eventType = eventType,
        eventVersion = eventVersion.toLong(),
        serverId = serverId,
        occurredAt = occurredAt,
        serverCursor = serverSeq,
        recipientAccountId = recipientAccountId,
        actorAccountId = actorAccountId,
        source = source.wire(),
        resourceType = resourceType,
        resourceId = resourceId,
        traceId = traceId,
    )

    /**
     * 规范签名串：`t=<unix秒>` 起始，其后身份字段按 [SignedIdentity] 声明顺序逐行拼接。
     * 任何字段被篡改都会导致验签失败（签名错误可测判据）。
     */
    fun signedString(timestampSeconds: Long, identity: SignedIdentity): String = buildString {
        append("t=").append(timestampSeconds)
        append('\n').append(identity.eventId)
        append('\n').append(identity.eventType)
        append('\n').append(identity.eventVersion)
        append('\n').append(identity.serverId)
        append('\n').append(identity.occurredAt)
        append('\n').append(identity.serverCursor)
        append('\n').append(identity.recipientAccountId)
        append('\n').append(identity.actorAccountId)
        append('\n').append(identity.source)
        append('\n').append(identity.resourceType)
        append('\n').append(identity.resourceId)
        append('\n').append(identity.traceId)
    }

    /** 解析 signature 字段值 `t=<unix秒>,v1=<base64>`；格式不符返回 null。 */
    fun parse(signatureField: String): Pair<Long, String>? {
        val match = Regex("^t=(\\d{1,15}),v1=([A-Za-z0-9+/]+=*)$").find(signatureField.trim()) ?: return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return null
        return seconds to match.groupValues[2]
    }

    /** 时间戳新鲜度判定（防重放）：|now - t| 超过窗口即拒绝。 */
    fun isFresh(timestampSeconds: Long, nowSeconds: Long, windowSeconds: Long = REPLAY_WINDOW_SECONDS): Boolean =
        Math.abs(nowSeconds - timestampSeconds) <= windowSeconds

    /**
     * 以服务器身份私钥构造投递签名器（jvm 装配用；测试可用测试密钥对构造）。
     */
    fun signerFor(privateKey: PrivateKey): WebhookEnvelopeSigner = WebhookEnvelopeSigner { timestampSeconds, identity ->
        val signature = Signature.getInstance(ALGORITHM)
        signature.initSign(privateKey)
        signature.update(signedString(timestampSeconds, identity).toByteArray(Charsets.UTF_8))
        "t=$timestampSeconds,v1=" + Base64.getEncoder().encodeToString(signature.sign())
    }

    /**
     * 验签（接收方口径，mock-agent 与测试共用）：解析 signature 字段 → 时间戳新鲜度 →
     * ECDSA 验签。任何一步失败整体 false，不区分失败原因（不向未验证方泄露细节）。
     */
    fun verify(
        publicKey: PublicKey,
        identity: SignedIdentity,
        signatureField: String,
        nowSeconds: Long,
        windowSeconds: Long = REPLAY_WINDOW_SECONDS,
    ): Boolean {
        val (timestampSeconds, base64) = parse(signatureField) ?: return false
        if (!isFresh(timestampSeconds, nowSeconds, windowSeconds)) return false
        return try {
            val signature = Signature.getInstance(ALGORITHM)
            signature.initVerify(publicKey)
            signature.update(signedString(timestampSeconds, identity).toByteArray(Charsets.UTF_8))
            signature.verify(Base64.getDecoder().decode(base64))
        } catch (exc: Exception) {
            false
        }
    }
}

/** 投递签名器接口（core 定义；jvm 以服务器身份私钥实现，测试以测试密钥实现）。 */
fun interface WebhookEnvelopeSigner {
    /** 返回信封 signature 字段值：`t=<unix秒>,v1=<base64(DER)>`。 */
    fun sign(timestampSeconds: Long, identity: WebhookSignature.SignedIdentity): String
}
