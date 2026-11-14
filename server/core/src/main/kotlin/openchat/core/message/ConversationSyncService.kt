package openchat.core.message

import openchat.persistence.SqliteDatabase

/**
 * 多设备同步补拉（FR-MSG-019 / 计划书 7.3 T-P2-02）。
 *
 * 判据锚点：
 * - FR-MSG-019：多设备通过服务端游标和设备会话恢复同步消息与已读位置，不得只在单台
 *   设备本地修改——本服务按全局服务端序号（M018 server_sequence）归并两类变更：
 *   本账号相关会话的新消息（[MessageService.changesForAccount]）与本账号已读位置推进
 *   （[ReadPositionService.changesFor]），两类写入同事务分配全局序号，游标语义统一；
 * - 游标绑定服务端单调序号（手册 2.6）：升序回放变更即与服务器一致，不漏项、不重复；
 *   畸形 / 伪造游标由调用方以 OCH-4004 拒绝；
 * - 排序与限制：多取一条探测 has_more（limit+1 模式），结果按 server_seq 升序截取，
 *   next_cursor 取本页最后一条的 server_seq；
 * - 变更流四类（FR-MSG-019）：新消息、本账号已读推进、撤回标记（双方可见）与本账号的
 *   仅自己删除标记（仅本账号设备），同一游标语义，不另立第二套同步通道。
 */
class ConversationSyncService(private val db: SqliteDatabase) {

    /** 同步变更（kind 与载荷互斥：message / read_position / recall / self_delete 各只在场一种）。 */
    data class SyncChange(
        val kind: String,
        val serverSeq: Long,
        val message: Message?,
        val readPosition: ReadPosition?,
        val recall: RecallRecord? = null,
        val selfDelete: TombstoneRecord? = null,
    )

    data class SyncPage(
        val items: List<SyncChange>,
        val hasMore: Boolean,
        val nextCursor: Long?,
    )

    /**
     * [accountId] 的变更补拉：全局序号 [afterServerSeq] 之后（不含）的消息、已读推进、
     * 撤回标记（双方可见，FR-MSG-013）与本账号的仅自己删除标记（FR-MSG-014），升序最多
     * [limit] 条；[afterServerSeq] 为 0 或负时从头全量同步（首次同步）。
     */
    fun changesAfter(accountId: String, afterServerSeq: Long, limit: Int): SyncPage {
        require(limit > 0) { "同步 limit 必须为正" }
        val from = if (afterServerSeq < 0) 0L else afterServerSeq
        val lifecycle = MessageLifecycleService(db)
        val messages = MessageService(db).changesForAccount(accountId, from, limit + 1)
        val readPositions = ReadPositionService(db).changesFor(accountId, from, limit + 1)
        val recalls = lifecycle.recallChangesFor(accountId, from, limit + 1)
        val tombstones = lifecycle.tombstoneChangesFor(accountId, from, limit + 1)

        data class Raw(val seq: Long, val change: SyncChange)
        val merged = ArrayList<Raw>(messages.size + readPositions.size + recalls.size + tombstones.size)
        messages.forEach { m -> merged.add(Raw(m.serverSeq, SyncChange("message", m.serverSeq, m, null))) }
        readPositions.forEach { r ->
            merged.add(Raw(r.serverSeq, SyncChange("read_position", r.serverSeq, null, r)))
        }
        recalls.forEach { r ->
            merged.add(Raw(r.serverSeq, SyncChange("recall", r.serverSeq, null, null, recall = r)))
        }
        tombstones.forEach { t ->
            merged.add(
                Raw(
                    t.serverSeq,
                    SyncChange("self_delete", t.serverSeq, null, null, selfDelete = t),
                ),
            )
        }
        merged.sortBy { it.seq }

        val hasMore = merged.size > limit
        val page = merged.take(limit)
        return SyncPage(
            items = page.map { it.change },
            hasMore = hasMore,
            nextCursor = page.lastOrNull()?.seq,
        )
    }
}
