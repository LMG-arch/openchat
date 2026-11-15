package openchat.core.message

import openchat.contracts.event.EventType
import openchat.contracts.model.MessageCreatedPayload
import openchat.contracts.model.MessageMediaRefView
import openchat.contracts.model.MediaType
import openchat.contracts.model.MediaFormat
import openchat.contracts.model.Source
import openchat.contracts.OpenchatJson
import openchat.core.conversation.Conversation
import openchat.core.conversation.ConversationAccountUnavailableException
import openchat.core.conversation.ConversationBlockedException
import openchat.core.conversation.ConversationNotEstablishedException
import openchat.core.conversation.ConversationService
import openchat.core.conversation.GroupMembershipQuery
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.core.media.MediaAccessDeniedException
import openchat.core.media.MediaService
import openchat.core.media.toRefView
import openchat.core.relation.PairState
import openchat.core.relation.RelationService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.sql.Connection

/**
 * 消息领域服务（FR-MSG-004 / 006 / 012 / 020 / 025 / T-P2-01）。
 *
 * 判据锚点：
 * - FR-MSG-020：真人↔真人、真人↔AI、AI↔AI 与群会话（T-P6-01）共用本服务，无主体类型分支；
 * - FR-MSG-012 / FR-GOV-004 / FR-CON-010：发送时实时判定双方关系（必须已建立）与屏蔽
 *   （任一方向即拒绝），关系解除或屏蔽后新消息立即失效——唯一事实源 relation /
 *   relation_block，不在会话或消息行复制状态；
 * - FR-STS-004：注销中 / 已注销账号不得收发；
 * - FR-MSG-025：source 与凭证 ID 由调用方传入（服务端从凭证推导，不采信客户端自报）；
 *   server_seq 来自 M018 全局序号（与业务写入同事务分配，计划书 4.2 第 6 步）。
 *
 * [sendText] 必须在调用方写事务内执行（标准写管线第 6 步或测试事务）：消息行与会话
 * last_seq 刷新同事务原子生效；失败整体回滚，不产生部分可见状态。
 * 幂等键由标准写管线幂等框架（M018 write_idempotency）在 API 层处理（FR-MSG-005 / 006），
 * 域层不重复实现幂等。
 */
class MessageService(private val db: SqliteDatabase) {

    /**
     * 发送文字消息（FR-MSG-001；媒体消息随 P3 以新类型扩展进入同一服务）。
     * 逐项守卫：会话存在且类型 direct（其余形态随对应任务接线）→ 发送者是会话成员
     * （OCH-3001）→ 双方账号 active（FR-STS-004）→ 双方关系仍已建立（FR-CON-010）→
     * 任一方向屏蔽即拒绝（FR-GOV-004）→ 正文非空白（OCH-1007）。
     * 引用（FR-MSG-016）：[quotedMessageId] 与 [quoteSummary]（发送时原消息正文快照）
     * 必须成对在场；转发（FR-MSG-017）：[forwardFromMessageId] 保留来源、正文由服务端
     * 从原消息复制；引用与转发互斥（表级互斥约束无法经 ALTER TABLE 补齐，写入前守卫）。
     */
    fun sendText(
        connection: Connection,
        conversationId: String,
        senderAccountId: String,
        content: String,
        serverSeq: Long,
        source: Source,
        credentialId: String?,
        quotedMessageId: String? = null,
        quoteSummary: String? = null,
        forwardFromMessageId: String? = null,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Message {
        if (content.isBlank()) {
            throw MessageFieldException("消息正文不能为空白（OCH-1007）")
        }
        if (serverSeq < 1) {
            throw MessageFieldException("服务端序号非法（必须为正）: $serverSeq")
        }
        if (quotedMessageId != null && forwardFromMessageId != null) {
            throw MessageFieldException("引用与转发不得并用（OCH-1007）")
        }
        if (quotedMessageId != null && quoteSummary.isNullOrBlank()) {
            throw MessageFieldException("引用必须携带发送时原消息快照（FR-MSG-016，OCH-1007）")
        }
        if (quotedMessageId == null && quoteSummary != null) {
            throw MessageFieldException("quote_summary 只能随 quoted_message_id 在场（OCH-1007）")
        }
        requireSendableConversation(conversationId, senderAccountId, now)
        val messageId = UuidV7.generate()
        insertMessageRow(
            connection, messageId, conversationId, senderAccountId, "text", content, serverSeq,
            source, credentialId, quotedMessageId, quoteSummary, forwardFromMessageId, now,
        )
        // 会话最近消息游标与消息行同事务刷新（FR-MSG-010 会话列表摘要数据源）
        ConversationService(db).touchLastMessage(conversationId, serverSeq, now, now)
        // 计划书 4.2 第 7 步：不可变事件与投递行同事务写入（D-A-044：每接收账号一行，
        // 共享本写全局序号；message.created 发给双方——发送方多设备同步、接收方投递）。
        // 载荷（CHG-011）：标识字段，文字消息无 media 段
        appendCreatedEvent(
            connection, messageId, conversationId, senderAccountId, "text", serverSeq,
            source, recipientsFor(ConversationService(db).byId(conversationId), senderAccountId),
            mediaRefView = null, traceId = traceId, now = now,
        )
        return byId(messageId)
    }

    /**
     * 发送媒体消息（FR-MED-006 / FR-MED-004 第二步「消息引用」/ T-P3-05，App 与 Agent
     * 双入口同一实现 R06——与真人入口同类型消息，平台不自动合成语音 FR-AUD-007）。
     * 在 [sendText] 全部会话与关系守卫之上新增媒体守卫：媒体存在且调用者可引用——
     * 直接发送必须自有（OCH-3001，不暴露他人资源存在性）；转发（[forwardFromMessageId]
     * 在场，FR-MSG-017「必须重新校验媒体访问权限」）按 M026 引用行派生授权放行（转发者
     * 是引用该媒体的消息所在会话参与者即可——转发的正是其可读的既有引用）。两者之外
     * OCH-3001 同形拒绝。已完成内容受理 available（pending / deleted OCH-1007）；
     * 消息类型由媒体类型派生（image / voice），正文恒为空串（附录 F 媒体不写正文），
     * M026 引用行（position=0）与消息行、事件同事务写入——引用行即接收方授权事实源
     * （MediaService.readableByReference）。转发（FR-MSG-017）由服务端复制引用行到新
     * 消息（同一 MediaAsset，不复制文件），[forwardFromMessageId] 保留来源；路由层已
     * 先验原消息可读（readableOriginal），本守卫再次实时校验媒体访问（D-A-068）。
     */
    fun sendMedia(
        connection: Connection,
        conversationId: String,
        senderAccountId: String,
        mediaId: String,
        serverSeq: Long,
        source: Source,
        credentialId: String?,
        forwardFromMessageId: String? = null,
        now: String = UtcClock.now(),
        traceId: String = UuidV7.generate(),
    ): Message {
        if (serverSeq < 1) {
            throw MessageFieldException("服务端序号非法（必须为正）: $serverSeq")
        }
        requireSendableConversation(conversationId, senderAccountId, now)
        val asset = MediaService.rowById(db, mediaId)
            ?: throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        val owned = asset.ownerAccountId == senderAccountId
        val forwardAuthorized = forwardFromMessageId != null &&
            MediaService.readableByReference(db, mediaId, senderAccountId)
        if (!owned && !forwardAuthorized) {
            throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
        }
        if (asset.status != "available") {
            throw MessageFieldException("引用媒体未完成内容受理（仅 available 可引用，OCH-1007）: $mediaId")
        }
        val messageId = UuidV7.generate()
        insertMessageRow(
            connection, messageId, conversationId, senderAccountId, asset.mediaType, "", serverSeq,
            source, credentialId, null, null, forwardFromMessageId, now,
        )
        connection.prepareStatement(
            "INSERT INTO message_media_ref (message_id, media_id, position, created_at) VALUES (?, ?, 0, ?)",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.setString(2, mediaId)
            statement.setString(3, now)
            statement.executeUpdate()
        }
        ConversationService(db).touchLastMessage(conversationId, serverSeq, now, now)
        appendCreatedEvent(
            connection, messageId, conversationId, senderAccountId, asset.mediaType, serverSeq,
            source, recipientsFor(ConversationService(db).byId(conversationId), senderAccountId),
            mediaRefView = asset.toRefView(), traceId = traceId, now = now,
        )
        return byId(messageId)
    }

    /** 发送守卫（sendText / sendMedia 共用）：成员 → 会话类型 → 双方 active → 关系与屏蔽。 */
    /**
     * 发送者可写判定（T-P6-01 群面扩展，FR-GRP-004 / H09：群与一对一共用本服务与同一规则集）：
     * - `direct`（M019 口径，零变化）：参与者之一 → 双方 active → 关系已建立 → 互不屏蔽；
     * - `group`（M028 / M029）：**只看 `group_member.status = 'active'`**（独立授权表）→
     *   群行存在且未解散 → 发送者 active。群内不做关系判定：群成员资格本身就是授权事实
     *   （FR-GRP-001 允许邀请任意本实例账号，含非好友），关系解除不影响群内已授权发言；
     * - 其他登记外的类型 fail closed（不静默当作 direct 处理）。
     */
    private fun requireSendableConversation(conversationId: String, senderAccountId: String, now: String) {
        val conversations = ConversationService(db)
        val conversation = conversations.byId(conversationId)
        if (conversation.type == GroupMembershipQuery.TYPE_GROUP) {
            requireSendableGroup(conversation, senderAccountId)
            return
        }
        if (senderAccountId != conversation.accountAId && senderAccountId != conversation.accountBId) {
            throw MessageNotMemberException("账号不是会话参与者，无权发送消息: $senderAccountId")
        }
        if (conversation.type != GroupMembershipQuery.TYPE_DIRECT) {
            throw MessageConversationTypeException(
                "会话类型 ${conversation.type} 的消息发送未登记（FR-MSG-020 同一服务）",
            )
        }
        val recipient = conversation.otherParticipant(senderAccountId)
        openchat.core.conversation.ConversationAccounts.requireBothActive(db, senderAccountId, recipient)
        when (RelationService(db).statusBetween(senderAccountId, recipient, now = now).state) {
            PairState.ESTABLISHED -> Unit
            PairState.BLOCKED ->
                throw ConversationBlockedException("双方存在屏蔽，不得发送消息（FR-GOV-004）")
            else ->
                throw ConversationNotEstablishedException("双方关系已失效，不得发送消息（FR-CON-010）")
        }
    }

    /**
     * 群会话发送守卫（FR-GRP-004 / 006 / AC-20）：非 active 成员 OCH-3001（含已退出 /
     * 已移出，不区分，避免成员状态探测）；群已解散 OCH-3004（行为拒绝，非权限拒绝）。
     */
    private fun requireSendableGroup(conversation: Conversation, senderAccountId: String) {
        val groups = GroupMembershipQuery(db)
        if (!groups.isActiveMember(conversation.conversationId, senderAccountId)) {
            throw MessageNotMemberException("账号不是该群的有效成员，无权发送消息: $senderAccountId")
        }
        val group = groups.groupById(conversation.conversationId)
            ?: throw MessageConversationTypeException(
                "群会话行缺失，拒绝发送（fail closed）: ${conversation.conversationId}",
            )
        if (!group.active) {
            throw ConversationNotEstablishedException(
                "群已解散，不得发送消息: ${conversation.conversationId}",
            )
        }
        val account = openchat.core.account.AccountService(db).byId(senderAccountId)
        if (account.status != openchat.core.account.AccountStatus.ACTIVE) {
            throw ConversationAccountUnavailableException(
                "账号不在可交互状态（${account.status.wire}）: $senderAccountId",
            )
        }
    }

    /**
     * 事件接收账号集合（H09 / AC-20）：direct = 发送方 + 对方（既有口径，零变化）；
     * group = **当前 active 成员全集（升序，含发送方）** —— 被移出 / 已退出成员不在集合内，
     * 因此收不到新群消息事件（FR-GRP-006）。T-P6-04 起对外可见：HTTP 层推送收件面复用
     * 同一集合（去掉发送者本人），不再自行推导第二套接收面（H09 单点）。
     */
    fun recipientsFor(conversation: Conversation, senderAccountId: String): List<String> =
        when (conversation.type) {
            GroupMembershipQuery.TYPE_GROUP ->
                GroupMembershipQuery(db).activeMemberIds(conversation.conversationId)
                    .ifEmpty { listOf(senderAccountId) }
            else -> listOf(senderAccountId, conversation.otherParticipant(senderAccountId))
        }

    private fun insertMessageRow(
        connection: Connection,
        messageId: String,
        conversationId: String,
        senderAccountId: String,
        type: String,
        content: String,
        serverSeq: Long,
        source: Source,
        credentialId: String?,
        quotedMessageId: String?,
        quoteSummary: String?,
        forwardFromMessageId: String?,
        now: String,
    ) {
        connection.prepareStatement(
            "INSERT INTO message (message_id, conversation_id, sender_account_id, type, content, " +
                "server_seq, status, source, credential_id, quoted_message_id, quote_summary, " +
                "forward_from_message_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, 'sent', ?, ?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.setString(2, conversationId)
            statement.setString(3, senderAccountId)
            statement.setString(4, type)
            statement.setString(5, content)
            statement.setLong(6, serverSeq)
            statement.setString(7, source.wire())
            statement.setString(8, credentialId)
            statement.setString(9, quotedMessageId)
            statement.setString(10, quoteSummary)
            statement.setString(11, forwardFromMessageId)
            statement.setString(12, now)
            statement.setString(13, now)
            statement.executeUpdate()
        }
    }

    /** message.created 事件 + 契约载荷（CHG-011：媒体消息带 media 段，规格 211 行）。 */
    private fun appendCreatedEvent(
        connection: Connection,
        messageId: String,
        conversationId: String,
        senderAccountId: String,
        type: String,
        serverSeq: Long,
        source: Source,
        recipientAccountIds: List<String>,
        mediaRefView: MessageMediaRefView?,
        traceId: String,
        now: String,
    ) {
        val payload = OpenchatJson.encodeToString(
            MessageCreatedPayload.serializer(),
            MessageCreatedPayload(
                messageId = messageId,
                conversationId = conversationId,
                senderAccountId = senderAccountId,
                type = type,
                serverSeq = serverSeq,
                media = mediaRefView,
            ),
        )
        EventService(db).append(
            connection = connection,
            type = EventType.MESSAGE_CREATED,
            actorAccountId = senderAccountId,
            source = source,
            resourceType = "message",
            resourceId = messageId,
            recipientAccountIds = recipientAccountIds,
            traceId = traceId,
            serverSeq = serverSeq,
            payload = payload,
            now = now,
        )
    }

    /** 消息的媒体引用行（首版至多一条；转发媒体消息时由路由层读取以复制引用）。 */
    fun mediaRefFor(messageId: String): openchat.core.media.MessageMediaRef? =
        MediaService.refForMessage(db, messageId)

    /** 按 ID 查询消息；不存在抛 [MessageNotFoundException]。 */
    fun byId(messageId: String): Message {
        db.connection.prepareStatement(
            "SELECT message_id, conversation_id, sender_account_id, type, content, server_seq, " +
                "status, source, credential_id, quoted_message_id, quote_summary, " +
                "forward_from_message_id, created_at, updated_at, row_version FROM message " +
                "WHERE message_id = ?",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw MessageNotFoundException(messageId)
                return mapRow(rs)
            }
        }
    }

    /**
     * 会话历史游标分页（FR-MSG-001 / 010 的领域读能力）：按 server_seq 降序，
     * [beforeServerSeq] 为空时从最新开始，最多 [limit] 条。读者视角合成（T-P2-03）：
     * 排除当前读者已仅自己删除的消息（FR-MSG-014）；撤回标记按读者合成进
     * [MessageRead]（原文不再下发，引用预览按规则降级 FR-MSG-013 / 016）。
     * 成员资格经 [openchat.core.conversation.GroupAccessGuard] 单点判定（T-P6-03）：历史读面
     * 与搜索 / 撤回 / 已读 / 投递面共用同一判定，群面只认 `group_member.status='active'`
     * 且群未解散（AC-20 被移除成员立即失去历史读取权，OCH-3001 同形）。
     */
    fun history(conversationId: String, readerAccountId: String, beforeServerSeq: Long?, limit: Int): List<MessageRead> {
        require(limit > 0) { "分页 limit 必须为正" }
        openchat.core.conversation.GroupAccessGuard(db).requireAccess(conversationId, readerAccountId)
        val sql = buildString {
            append(
                "SELECT m.message_id, m.conversation_id, m.sender_account_id, m.type, m.content, " +
                    "m.server_seq, m.status, m.source, m.credential_id, m.quoted_message_id, " +
                    "m.quote_summary, m.forward_from_message_id, m.created_at, m.updated_at, " +
                    "m.row_version FROM message m WHERE m.conversation_id = ? " +
                    "AND NOT EXISTS (SELECT 1 FROM message_tombstone t " +
                    "WHERE t.message_id = m.message_id AND t.account_id = ?)",
            )
            if (beforeServerSeq != null) append(" AND m.server_seq < ?")
            append(" ORDER BY m.server_seq DESC LIMIT ?")
        }
        val rows = db.connection.prepareStatement(sql).use { statement ->
            statement.setString(1, conversationId)
            statement.setString(2, readerAccountId)
            if (beforeServerSeq != null) {
                statement.setLong(3, beforeServerSeq)
                statement.setInt(4, limit)
            } else {
                statement.setInt(3, limit)
            }
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Message>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
        return decorate(rows, readerAccountId)
    }

    /**
     * 本账号相关会话（direct 参与方）在全局序号之后的新消息（多设备同步数据源，
     * FR-MSG-019 / T-P2-02）：按 server_seq 升序，最多 [limit] 条。
     */
    fun changesForAccount(accountId: String, afterServerSeq: Long, limit: Int): List<Message> {
        require(limit > 0) { "同步 limit 必须为正" }
        if (afterServerSeq < 0) {
            throw MessageFieldException("同步游标非法（不能为负）: $afterServerSeq")
        }
        return db.connection.prepareStatement(
            "SELECT m.message_id, m.conversation_id, m.sender_account_id, m.type, m.content, " +
                "m.server_seq, m.status, m.source, m.credential_id, m.quoted_message_id, " +
                "m.quote_summary, m.forward_from_message_id, m.created_at, m.updated_at, " +
                "m.row_version FROM message m " +
                "JOIN conversation c ON c.conversation_id = m.conversation_id " +
                "WHERE " + GroupMembershipQuery.memberPredicate("c") + " AND m.server_seq > ? " +
                "ORDER BY m.server_seq ASC LIMIT ?",
        ).use { statement ->
            var i = 1
            repeat(GroupMembershipQuery.MEMBER_PREDICATE_PARAMS) { statement.setString(i++, accountId) }
            statement.setLong(i++, afterServerSeq)
            statement.setInt(i, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<Message>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }
    }

    /** 会话内消息数（测试与备份核对辅助）。 */
    fun countFor(conversationId: String): Long {
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM message WHERE conversation_id = ?",
        ).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    /**
     * 读者视角合成（T-P2-03 / FR-MSG-013 / 016）：批量查询撤回标记与当前读者的
     * 仅自己删除标记，产出 [MessageRead]——撤回消息的引用预览降级「已撤回」、被读者
     * 删除的原消息引用预览降级「已删除」，其余引用回放发送时快照。撤回原文不在本层
     * 删除（独立存储不覆盖原记录，附录 F），只在读取视角替换为「已撤回」占位文案。
     */
    fun decorate(rows: List<Message>, readerAccountId: String): List<MessageRead> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.flatMap { row ->
            listOf(row.messageId) + listOfNotNull(row.quotedMessageId)
        }.distinct()
        val placeholders = ids.joinToString(",") { "?" }
        val recalledIds = mutableSetOf<String>()
        db.connection.prepareStatement(
            "SELECT message_id FROM message_recall WHERE message_id IN ($placeholders)",
        ).use { statement ->
            ids.forEachIndexed { index, id -> statement.setString(index + 1, id) }
            statement.executeQuery().use { rs ->
                while (rs.next()) recalledIds.add(rs.getString("message_id"))
            }
        }
        val tombstonedByReader = mutableSetOf<String>()
        db.connection.prepareStatement(
            "SELECT message_id FROM message_tombstone WHERE account_id = ? AND message_id IN ($placeholders)",
        ).use { statement ->
            statement.setString(1, readerAccountId)
            ids.forEachIndexed { index, id -> statement.setString(index + 2, id) }
            statement.executeQuery().use { rs ->
                while (rs.next()) tombstonedByReader.add(rs.getString("message_id"))
            }
        }
        // 媒体引用段批量加载（T-P3-05）：仅行消息 ID（引用原消息的媒体不进预览——预览为
        // 按类型占位文案）；首版每消息至多一条引用，多图随对应任务 additive 扩展
        val mediaByMessage = mutableMapOf<String, openchat.core.media.MessageMediaRef>()
        db.connection.prepareStatement(
            "SELECT m.media_id, m.owner_account_id, m.media_type, m.format, m.storage_key, " +
                "m.size_bytes, m.width, m.height, m.duration_ms, m.sha256, m.status, m.source, " +
                "m.credential_id, m.created_at, m.updated_at, m.row_version, r.message_id AS ref_message_id, " +
                "r.position FROM message_media_ref r JOIN media_asset m ON m.media_id = r.media_id " +
                "WHERE r.message_id IN ($placeholders) ORDER BY r.message_id, r.position",
        ).use { statement ->
            ids.forEachIndexed { index, id -> statement.setString(index + 1, id) }
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    val rowId = rs.getString("ref_message_id")
                    if (mediaByMessage.containsKey(rowId)) continue
                    mediaByMessage[rowId] = openchat.core.media.MessageMediaRef(
                        openchat.core.media.MediaServiceRowMapper.map(rs),
                        rs.getLong("position"),
                    )
                }
            }
        }
        return rows.map { row ->
            MessageRead(
                message = row,
                recalled = row.messageId in recalledIds,
                quoteSummaryForReader = when {
                    row.quotedMessageId == null -> null
                    row.quotedMessageId in recalledIds -> QUOTE_DEGRADED_RECALLED
                    row.quotedMessageId in tombstonedByReader -> QUOTE_DEGRADED_DELETED
                    else -> row.quoteSummary
                },
                media = mediaByMessage[row.messageId],
            )
        }
    }

    private fun mapRow(rs: java.sql.ResultSet): Message = Message(
        messageId = rs.getString("message_id"),
        conversationId = rs.getString("conversation_id"),
        senderAccountId = rs.getString("sender_account_id"),
        type = rs.getString("type"),
        content = rs.getString("content"),
        serverSeq = rs.getLong("server_seq"),
        status = rs.getString("status"),
        source = Source.valueOf(sourceEnumName(rs.getString("source"))),
        credentialId = rs.getString("credential_id"),
        quotedMessageId = rs.getString("quoted_message_id"),
        quoteSummary = rs.getString("quote_summary"),
        forwardFromMessageId = rs.getString("forward_from_message_id"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    private fun sourceEnumName(wire: String): String = when (wire) {
        "app" -> "APP"
        "agent" -> "AGENT"
        "web" -> "WEB"
        "admin" -> "ADMIN"
        else -> throw MessageFieldException("source 枚举非法: $wire")
    }

    companion object {
        /** 撤回占位文案（契约 MessageView 登记：status=recalled 时 content 恒为本值）。 */
        const val RECALLED_PLACEHOLDER = "已撤回"

        /** 引用预览降级文案：原消息已撤回（FR-MSG-013）。 */
        const val QUOTE_DEGRADED_RECALLED = "已撤回"

        /** 引用预览降级文案：原消息已被当前读者仅自己删除（FR-MSG-016 按读者计算）。 */
        const val QUOTE_DEGRADED_DELETED = "已删除"

        /** 媒体消息引用预览占位（FR-MSG-016 发送时快照）：原消息为 image / voice 时快照取本值（服务端稳定文案，与撤回占位同族；媒体本体经 MessageView.media 段受控读取）。 */
        const val QUOTE_PLACEHOLDER_IMAGE = "[图片]"
        const val QUOTE_PLACEHOLDER_VOICE = "[语音]"

        /**
         * 引用快照（FR-MSG-016 发送时保存原消息正文）：文字消息取原正文；媒体消息正文恒为
         * 空串（附录 F 媒体不写正文），快照取按类型的稳定占位文案。
         */
        fun quoteSnapshotFor(original: Message): String = when (original.type) {
            "image" -> QUOTE_PLACEHOLDER_IMAGE
            "voice" -> QUOTE_PLACEHOLDER_VOICE
            else -> original.content
        }
    }
}
