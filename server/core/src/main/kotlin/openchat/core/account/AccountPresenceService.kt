package openchat.core.account

import openchat.contracts.OpenchatJson
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock

/**
 * 账号在线状态领域服务（规格 11 / FR-ACC-015 / FR-STS-001 / 002 / T-P6-06）。
 *
 * - online / offline / invisible 仅改变可见状态与推送行为，不删除任何业务数据
 *   （FR-STS-002：资料、关系、消息、动态、媒体一律不动，也不改变任何授权与投递判定）；
 * - 注销中（deactivating）只反映账号真实状态：仅当 account.status = deactivating
 *   时可设置；已注销（deactivated）账号不得再上线上状态（一致性规则，登记进
 *   docs/data/schema.md）；
 * - 每次变更登记 source 与 credential_id（FR-ACC-013）；
 * - 状态变更生成 `account.status_changed` 事件（FR-STS-001「状态变更必须生成事件并记录来源」，
 *   事件类型为既有登记，T-P6-06 起真实发射）；接收面 = 账号自身——在线状态是账号级事实，
 *   向他人广播属未登记的可见性面，白名单硬门禁下不实现（D-A-110）；
 * - 可见性与推送派生：[isVisible] / [isPushable] 单点给出，**不进入任何授权或投递判定**
 *   （投递是授权语义，由 `GroupAccessGuard` 独担，D-A-110）。
 */
class AccountPresenceService(private val db: SqliteDatabase) {

    fun byId(accountId: String): AccountPresence {
        db.connection.prepareStatement(
            "SELECT account_id, presence_state, source, credential_id, updated_at, row_version " +
                "FROM account_presence WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw AccountNotFoundException(accountId)
                return AccountPresence(
                    accountId = rs.getString("account_id"),
                    presenceState = PresenceState.fromWire(rs.getString("presence_state"))
                        ?: throw AccountFieldException("presence_state 非法"),
                    source = rs.getString("source"),
                    credentialId = rs.getString("credential_id"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                )
            }
        }
    }

    fun setPresence(
        accountId: String,
        state: PresenceState,
        source: String,
        credentialId: String?,
        now: String = UtcClock.now(),
    ): AccountPresence {
        if (source !in AccountService.SOURCE_ENUM) {
            throw AccountFieldException("source 取值非法（契约登记枚举）: $source")
        }
        val account = AccountService(db).byId(accountId)
        when {
            account.status == AccountStatus.DEACTIVATED ->
                throw AccountStateException("已注销账号不得设置在线状态: $accountId")
            state == PresenceState.DEACTIVATING && account.status != AccountStatus.DEACTIVATING ->
                throw AccountStateException(
                    "presence=deactivating 仅在账号进入注销流程时可用: $accountId")
            else -> {}
        }
        db.connection.prepareStatement(
            "UPDATE account_presence SET presence_state = ?, source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, state.wire)
            statement.setString(2, source)
            statement.setString(3, credentialId)
            statement.setString(4, now)
            statement.setString(5, accountId)
            statement.executeUpdate()
        }
        return byId(accountId)
    }

    /**
     * 标准写管线内的状态变更（T-P6-06）：状态行更新与 `account.status_changed` 事件
     * **同事务**（计划书 4.2 第 6—7 步）。
     *
     * - 事件接收面 = 账号自身（D-A-110）：状态是账号级事实，不广播他人；
     * - 载荷 = `{ status, visible, source, changed_at }`——`visible` 为 FR-STS-002 可见性派生，
     *   接收方无需自行实现同一套判定；
     * - 幂等 / 限流 / 审计 / 序号由调用方的标准写管线承担，本方法只负责业务写与事实发射，
     *   不自行开事务、不自行分配序号（`writeServerSeq` 继承写序号）。
     */
    fun setPresenceInWrite(
        connection: java.sql.Connection,
        accountId: String,
        state: PresenceState,
        source: Source,
        credentialId: String?,
        writeServerSeq: Long,
        traceId: String,
        now: String,
    ): AccountPresence {
        val account = AccountService(db).byId(accountId)
        when {
            account.status == AccountStatus.DEACTIVATED ->
                throw AccountStateException("已注销账号不得设置在线状态: $accountId")
            state == PresenceState.DEACTIVATING && account.status != AccountStatus.DEACTIVATING ->
                throw AccountStateException(
                    "presence=deactivating 仅在账号进入注销流程时可用: $accountId")
            else -> {}
        }
        connection.prepareStatement(
            "UPDATE account_presence SET presence_state = ?, source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, state.wire)
            statement.setString(2, source.wire())
            statement.setString(3, credentialId)
            statement.setString(4, now)
            statement.setString(5, accountId)
            statement.executeUpdate()
        }
        val changed = byId(accountId)
        val payload = OpenchatJson.encodeToString(
            AccountStatusChangedPayload.serializer(),
            AccountStatusChangedPayload(
                accountId = accountId,
                status = changed.presenceState.wire,
                visible = isVisible(changed.presenceState),
                source = source.wire(),
                changedAt = changed.updatedAt,
            ),
        )
        EventService(db).append(
            connection = connection,
            type = EventType.ACCOUNT_STATUS_CHANGED,
            actorAccountId = accountId,
            source = source,
            resourceType = "account",
            resourceId = accountId,
            recipientAccountIds = listOf(accountId),
            traceId = traceId,
            serverSeq = writeServerSeq,
            payload = payload,
            now = now,
        )
        return changed
    }

    /**
     * 在线可见性派生（FR-STS-002）：只有 `online` 对外可见为在线；
     * `offline` 与 `invisible` 对外**同形**（同为不可见）——不暴露「隐身中」这一事实。
     */
    fun isVisible(state: PresenceState): Boolean = state == PresenceState.ONLINE

    /**
     * 推送行为派生（FR-STS-002「离线 / 隐身只改变在线可见性与推送行为」）：
     * 只有 `online` 接收系统通知。**不进入消息 / 事件投递与任何授权判定**——
     * 离线不代表停止接收，事件照常落库、照常补投（D-A-110）。
     */
    fun isPushable(accountId: String): Boolean = isVisible(byId(accountId).presenceState)
}

/** `account.status_changed` 载荷（events.yaml 既有登记类型，载荷为附录 D 开式载荷）。 */
@kotlinx.serialization.Serializable
data class AccountStatusChangedPayload(
    @kotlinx.serialization.SerialName("account_id")
    val accountId: String,
    @kotlinx.serialization.SerialName("status")
    val status: String,
    @kotlinx.serialization.SerialName("visible")
    val visible: Boolean,
    @kotlinx.serialization.SerialName("source")
    val source: String,
    @kotlinx.serialization.SerialName("changed_at")
    val changedAt: String,
)
