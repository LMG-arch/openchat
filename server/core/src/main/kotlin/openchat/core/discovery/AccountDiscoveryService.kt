package openchat.core.discovery

import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.persistence.SqliteDatabase

/**
 * 发现领域服务（FR-CON-004 / 005 / 10.6 / T-P1-06）。
 *
 * 四种发现方式（FR-CON-005）共用同一解析出口：
 * - 账号 ID（裸 UUID 或 `<uuid>@<serverId>` 全局标识）→ [searchByExactId]；
 * - 二维码（JSON 载荷）/ 邀请码（Base64URL）/ 邀请链接（`<base>/invite/<code>`）
 *   → [resolveInvite]（三种表示同源，[InviteMaterialCodec] 编解码）。
 *
 * 判据：
 * - 只按精确 ID 解析（FR-CON-004：不枚举全平台账号、不做模糊匹配，首版无推荐列表）；
 * - 材料 / 标识必须属于本实例（10.6）：他服 server_id 与他服证书指纹统一拒绝 OCH-3003；
 * - 材料）携带稳定服务器 ID 与证书指纹（10.6 保留字段，未来联邦协商复用）；
 * - 载荷字段集白名单（结构性保证 DoD：二维码不含长期管理员密码——编码器只输出
 *   server_id / account_id / cert_fingerprint / base_url / type 五个键，解析器拒绝一切超集）；
 * - 只有 active 账号可被发现与签发材料（注销中 / 已注销账号不可发现）。
 *
 * [serverBaseUrl] 来自部署配置 CFG-01 `OCH_SERVER_BASE_URL`（缺失或非法由配置层启动失败，
 * 本服务不兜底）；[serverId] / [certFingerprint] 来自 M001 server_identity 稳定身份。
 */
class AccountDiscoveryService(
    private val db: SqliteDatabase,
    private val serverBaseUrl: String,
) {

    private val accounts = AccountService(db)

    /** 精确 ID 发现（FR-CON-001 / 005 / 015）：返回账号公开展示信息，未找到明确拒绝。 */
    fun searchByExactId(accountRef: String): DiscoveredAccount {
        val accountId = resolveDiscoveryAccountId(db, accountRef)
        return discoverable(accountId)
    }

    /**
     * 签发本账号的邀请材料（三种表示同源）。材料无状态不入库：持有者自行分发，
     * 可发现性由账号状态实时判定（注销后旧材料自然失效）。
     */
    fun mintInvite(accountId: String): IssuedAccountInvite {
        val account = discoverable(accountId) // 签发者必须存在且 active
        val identity = serverIdentity()
        val payload = AccountInvitePayload(
            type = AccountInvitePayload.TYPE_ACCOUNT_INVITE,
            serverId = identity.first,
            accountId = account.accountId,
            certFingerprint = identity.second,
            baseUrl = serverBaseUrl,
        )
        return IssuedAccountInvite(
            qrContent = InviteMaterialCodec.encode(payload),
            inviteCode = InviteMaterialCodec.encodeCode(payload),
            inviteLink = InviteMaterialCodec.inviteLink(payload),
            payload = payload,
        )
    }

    /**
     * 解析二维码 / 邀请码 / 邀请链接（FR-CON-005 三种材料表示）：
     * 他服标识 → OCH-3003；材料非法 → [InviteMaterialFormatException]；
     * 本地账号不存在 / 不可发现 → [AccountNotDiscoverableException]。
     */
    fun resolveInvite(representation: String): DiscoveredAccount {
        val payload = InviteMaterialCodec.decodeLinkOrCode(representation)
        val identity = serverIdentity()
        if (payload.serverId != identity.first || payload.certFingerprint != identity.second) {
            throw DiscoveryCrossServerNotSupportedException(representation)
        }
        return discoverable(payload.accountId)
    }

    /** 解析二维码 JSON 载荷（与 [resolveInvite] 同一校验链，供扫码入口直接传 JSON）。 */
    fun resolveQrContent(qrContent: String): DiscoveredAccount {
        val payload = InviteMaterialCodec.decode(qrContent)
        val identity = serverIdentity()
        if (payload.serverId != identity.first || payload.certFingerprint != identity.second) {
            throw DiscoveryCrossServerNotSupportedException(qrContent)
        }
        return discoverable(payload.accountId)
    }

    private fun discoverable(accountId: String): DiscoveredAccount {
        val account = try {
            accounts.byId(accountId)
        } catch (exc: openchat.core.account.AccountNotFoundException) {
            throw AccountNotDiscoverableException(
                "账号不存在于本实例（FR-CON-004：不做模糊匹配与枚举）: $accountId")
        }
        if (account.status != AccountStatus.ACTIVE) {
            throw AccountNotDiscoverableException("账号不在可发现状态（${account.status.wire}）: $accountId")
        }
        val profile = openchat.core.account.AccountProfileService(db).byId(accountId)
        return DiscoveredAccount(
            accountId = account.accountId,
            actorTypeWire = account.actorType.wire,
            displayName = profile.displayName,
            signature = profile.signature,
            avatarMediaId = profile.avatarMediaId,
        )
    }

    /** 稳定身份（server_id, cert_fingerprint）；M001 单行，未初始化即平台级错误。 */
    private fun serverIdentity(): Pair<String, String> {
        db.connection.prepareStatement(
            "SELECT server_id, cert_fingerprint FROM server_identity WHERE id = 1",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw IllegalStateException("服务器身份未初始化（M001 server_identity 无行）")
                return rs.getString(1) to rs.getString(2)
            }
        }
    }
}
