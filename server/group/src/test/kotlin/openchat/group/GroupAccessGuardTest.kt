package openchat.group

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.conversation.ConversationNotMemberException
import openchat.core.conversation.ConversationService
import openchat.core.conversation.GroupAccessGuard
import openchat.core.conversation.GroupMembershipQuery
import openchat.core.event.AgentEventPullService
import openchat.core.event.EventService
import openchat.core.message.MessageLifecycleService
import openchat.core.message.MessageService
import openchat.core.message.ReadPositionService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 群成员资格鉴权中间件测试（T-P6-03 / FR-GRP-006 / AC-20 / H09）。
 *
 * 判据锚点（计划书 7.5 T-P6-03 DoD：「被移除成员立即停止新消息投递」）：
 * - **五面逐项校验**：历史（[MessageService.history]）/ 搜索（[MessageLifecycleService.search]）/
 *   撤回（[MessageLifecycleService.recall]）/ 已读（[ReadPositionService.markRead]）/
 *   投递（[EventService.eventsAfter] 与推拉服务）在成员被移除的那一刻全部立即失效；
 * - **投递面是 DoD 主判据**：被移除成员**即使事件行已写入并指向它**，投递时刻也被过滤
 *   （事件表行不可删，只能在交付时按当前成员资格判别）；
 * - **同形拒绝**：非成员 / 不存在会话 / 群已解散一律 OCH-3001，不暴露存在性；
 * - **H09 无第二套逻辑**：guard 的判定与读面 SQL 谓词
 *   （[GroupMembershipQuery.memberPredicate] / [GroupMembershipQuery.deliverablePredicate]）
 *   对同一状态给出一致结论；
 * - **一对一与会话口径零变化**：guard 对 direct 会话沿用会话行双方列，规则不变。
 */
class GroupAccessGuardTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T10:00:00.000Z"
    private val limits = GroupLimits(maxMembersPerGroup = 10, maxGroupsPerAccount = 10)

    @AfterEach
    fun cleanup() {
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "accessguard-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999")
            statement.setString(2, t0)
            statement.setString(3, t0)
            statement.executeUpdate()
        }
        return db
    }

    private fun account(db: SqliteDatabase, name: String, actorType: ActorType = ActorType.HUMAN): String {
        seq += 1
        return AccountService(db).create(actorType, RegisterChannel.HUMAN, "$name$seq").accountId
    }

    private fun createGroup(db: SqliteDatabase, creator: String, name: String, members: List<String>): String =
        db.transaction { connection ->
            GroupService(db, limits).create(
                connection = connection,
                creatorAccountId = creator,
                name = name,
                initialMemberRefs = members,
                source = Source.APP,
                credentialId = null,
                now = t0,
            ).conversationId
        }

    /** 在群内发一条文本消息（走标准域写路径 + 真实序号分配）。 */
    private fun sendGroupText(db: SqliteDatabase, conversationId: String, sender: String, text: String) =
        db.transaction { connection ->
            val now = UtcClock.now()
            val serverSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, now)
            MessageService(db).sendText(
                connection = connection,
                conversationId = conversationId,
                senderAccountId = sender,
                content = text,
                serverSeq = serverSeq,
                source = Source.APP,
                credentialId = null,
                now = now,
                traceId = openchat.persistence.UuidV7.generate(),
            )

        }

    private fun removeMember(db: SqliteDatabase, conversationId: String, operator: String, target: String) =
        db.transaction { connection ->
            GroupMemberService(db, limits).remove(
                connection = connection,
                conversationId = conversationId,
                operatorAccountId = operator,
                targetAccountId = target,
                source = Source.APP,
                credentialId = null,
                now = UtcClock.now(),
            )
        }

    /** 建立一对一已建立关系并发送一条消息（direct 面口径对照用）。 */
    private fun directMessage(db: SqliteDatabase, a: String, b: String): String {
        openchat.core.relation.RelationService(db).establish(a, b)
        val conversation = ConversationService(db).ensureDirect(a, b, Source.APP)
        db.transaction { connection ->
            val now = UtcClock.now()
            val serverSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, now)
            MessageService(db).sendText(
                connection = connection,
                conversationId = conversation.conversationId,
                senderAccountId = a,
                content = "direct hello",
                serverSeq = serverSeq,
                source = Source.APP,
                credentialId = null,
                now = now,
                traceId = openchat.persistence.UuidV7.generate(),
            )
        }
        return conversation.conversationId
    }

    // ---------- 1. 五面逐项校验：移除后历史 / 搜索 / 撤回 / 已读立即失效（AC-20） ----------

    @Test
    fun `removed member loses history search recall and read access immediately`() {
        openDb().use { db ->
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val conversationId = createGroup(db, alice, "鉴权群", listOf(bob))
            val sent = sendGroupText(db, conversationId, alice, "群内第一句")
            val guard = GroupAccessGuard(db)
            val lifecycle = MessageLifecycleService(db)

            // 移除前：五面全部可用
            guard.canAccess(conversationId, bob) shouldBe true
            MessageService(db).history(conversationId, bob, null, 10).size shouldBe 1
            lifecycle.search(bob, "第一句", null, 10).size shouldBe 1
            db.transaction { connection ->
                ReadPositionService(db).markRead(
                    connection = connection,
                    conversationId = conversationId,
                    accountId = bob,
                    upToSeq = sent.serverSeq,
                    writeServerSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, UtcClock.now()),
                    source = Source.APP,
                    credentialId = null,
                    now = UtcClock.now(),
                )
            }

            removeMember(db, conversationId, alice, bob)

            // 移除后：guard 单点对所有面一致给出「不可访问」，且一律 OCH-3001 同形
            guard.canAccess(conversationId, bob) shouldBe false
            shouldThrow<ConversationNotMemberException> { guard.requireAccess(conversationId, bob) }
                .errorCode shouldBe OchErrorCode.OCH_3001

            // ① 历史读取立即失效
            shouldThrow<ConversationNotMemberException> {
                MessageService(db).history(conversationId, bob, null, 10)
            }.errorCode shouldBe OchErrorCode.OCH_3001
            // ② 搜索立即失效（读面 SQL 谓词即时排除，同一状态同一结论）
            lifecycle.search(bob, "第一句", null, 10) shouldBe emptyList()
            // ③ 撤回立即失效（被移除成员不得再操作群内消息）
            shouldThrow<openchat.core.message.MessageNotMemberException> {
                db.transaction { connection ->
                    lifecycle.recall(
                        connection = connection,
                        messageId = sent.messageId,
                        callerAccountId = bob,
                        writeServerSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, UtcClock.now()),
                        source = Source.APP,
                        credentialId = null,
                        windowSeconds = 120,
                        now = UtcClock.now(),
                    )
                }
            }
            // ④ 已读推进立即失效
            shouldThrow<ConversationNotMemberException> {
                db.transaction { connection ->
                    ReadPositionService(db).markRead(
                        connection = connection,
                        conversationId = conversationId,
                        accountId = bob,
                        upToSeq = sent.serverSeq,
                        writeServerSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, UtcClock.now()),
                        source = Source.APP,
                        credentialId = null,
                        now = UtcClock.now(),
                    )
                }
            }
            // 仍在群的成员不受影响（拒绝只针对被移除者，不是全群降级）
            guard.canAccess(conversationId, alice) shouldBe true
            MessageService(db).history(conversationId, alice, null, 10).size shouldBe 1
        }
    }

    // ---------- 2. 投递面：被移除成员立即停止新消息投递（本任务 DoD 主判据） ----------

    @Test
    fun `removed member stops receiving new group message delivery at delivery time`() {
        openDb().use { db ->
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val carol = account(db, "carol")
            val conversationId = createGroup(db, alice, "投递群", listOf(bob, carol))
            val events = EventService(db)
            val pull = AgentEventPullService(events, pullMaxCount = 100)

            // 移除前：bob 能拉到群消息事件
            val first = sendGroupText(db, conversationId, alice, "移除前")
            pull.pull(bob, 0L).events.any { it.resourceId == first.messageId } shouldBe true

            removeMember(db, conversationId, alice, bob)

            // 被移除后：历史事件行仍在库里（不可变审计），但投递时刻按当前资格过滤——AC-20 的「立即」
            pull.pull(bob, 0L).events.any { it.resourceId == first.messageId } shouldBe false
            // 新消息的接收面在写入时刻就不含 bob（AC-20 地基，T-P6-01 已实现）
            val second = sendGroupText(db, conversationId, alice, "移除后")
            pull.pull(bob, 0L).events.any { it.resourceId == second.messageId } shouldBe false
            // 仍在群成员照常收到（拒绝只针对被移除者）
            pull.pull(carol, 0L).events.any { it.resourceId == second.messageId } shouldBe true
            // 事件行仍在库（审计不可变），只是不再交付给 bob
            storedRow(db, first.messageId) shouldBe true
            storedRow(db, second.messageId) shouldBe true
        }
    }

    /** 事件行是否仍在库（事件不可变：投递过滤只在交付时刻生效，绝不删行）。 */
    private fun storedRow(db: SqliteDatabase, messageId: String): Boolean =
        db.connection.prepareStatement(
            "SELECT 1 FROM event WHERE resource_type = 'message' AND resource_id = ? LIMIT 1",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs -> rs.next() }
        }

    // ---------- 3. 群解散后无人再可访问（终态 fail closed） ----------

    @Test
    fun `dissolved group denies access to every former member`() {
        openDb().use { db ->
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val conversationId = createGroup(db, alice, "待解散群", listOf(bob))
            val sent = sendGroupText(db, conversationId, alice, "解散前一句")
            val guard = GroupAccessGuard(db)
            guard.canAccess(conversationId, alice) shouldBe true

            db.transaction { connection ->
                GroupService(db, limits).dissolve(
                    connection = connection,
                    conversationId = conversationId,
                    operatorAccountId = alice,
                    source = Source.APP,
                    credentialId = null,
                    now = UtcClock.now(),
                )
            }

            // 解散是终态：任何账号（含 owner）都不再可读历史，同形 OCH-3001
            shouldThrow<ConversationNotMemberException> { guard.requireAccess(conversationId, alice) }
                .errorCode shouldBe OchErrorCode.OCH_3001
            shouldThrow<ConversationNotMemberException> { guard.requireAccess(conversationId, bob) }
                .errorCode shouldBe OchErrorCode.OCH_3001
            shouldThrow<ConversationNotMemberException> {
                MessageService(db).history(conversationId, alice, null, 10)
            }.errorCode shouldBe OchErrorCode.OCH_3001
            MessageLifecycleService(db).search(alice, "解散前", null, 10) shouldBe emptyList()
            // 事件投递面同样停止（群已解散 = 不可交付）
            EventService(db).eventsAfter(alice, 0L, 100).any { it.resourceId == sent.messageId } shouldBe false
        }
    }

    // ---------- 4. 一对一与会话口径零变化 + 不存在会话同形 ----------

    @Test
    fun `direct conversation access keeps pair column semantics and unknown ids are indistinguishable`() {
        openDb().use { db ->
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val stranger = account(db, "stranger")
            val guard = GroupAccessGuard(db)
            val directId = directMessage(db, alice, bob)

            // direct 面：双方可访问，第三方不可（M019 会话行两列语义，零变化）
            guard.canAccess(directId, alice) shouldBe true
            guard.canAccess(directId, bob) shouldBe true
            guard.canAccess(directId, stranger) shouldBe false
            shouldThrow<ConversationNotMemberException> { guard.requireAccess(directId, stranger) }
                .errorCode shouldBe OchErrorCode.OCH_3001
            // direct 成员的读面与既有语义一致（不因 guard 引入而改变）
            MessageService(db).history(directId, bob, null, 10).size shouldBe 1

            // 不存在的会话与「存在但非成员」同形（不暴露存在性）
            val unknown = openchat.persistence.UuidV7.generate()
            guard.canAccess(unknown, alice) shouldBe false
            val unknownError = shouldThrow<ConversationNotMemberException> { guard.requireAccess(unknown, alice) }
            val notMemberError = shouldThrow<ConversationNotMemberException> { guard.requireAccess(directId, stranger) }
            unknownError.errorCode shouldBe notMemberError.errorCode
        }
    }

    // ---------- 5. H09：guard 与读面 SQL 谓词对同一状态给出一致结论 ----------

    @Test
    fun `guard verdict agrees with read predicates for every membership state`() {
        openDb().use { db ->
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val carol = account(db, "carol")
            val outsider = account(db, "outsider")
            val conversationId = createGroup(db, alice, "一致性群", listOf(bob, carol))
            val guard = GroupAccessGuard(db)
            val members = GroupMembershipQuery(db)

            fun sqlVerdict(alias: String, accountId: String): Boolean =
                db.connection.prepareStatement(
                    "SELECT 1 FROM conversation $alias WHERE " +
                        "conversation_id = ? AND " + GroupMembershipQuery.memberPredicate(alias),
                ).use { statement ->
                    statement.setString(1, conversationId)
                    repeat(GroupMembershipQuery.MEMBER_PREDICATE_PARAMS) { statement.setString(it + 2, accountId) }
                    statement.executeQuery().use { rs -> rs.next() }
                }

            // 各状态逐一切换后，两种判定必须始终一致（禁止各造一套口径）
            listOf(alice, bob, carol, outsider).forEach { accountId ->
                guard.canAccess(conversationId, accountId) shouldBe sqlVerdict("c", accountId)
            }
            removeMember(db, conversationId, alice, bob)
            listOf(alice, bob, carol, outsider).forEach { accountId ->
                guard.canAccess(conversationId, accountId) shouldBe sqlVerdict("c", accountId)
            }
            db.transaction { connection ->
                GroupMemberService(db, limits).leave(
                    connection = connection,
                    conversationId = conversationId,
                    accountId = carol,
                    source = Source.APP,
                    credentialId = null,
                    now = UtcClock.now(),
                )
            }
            listOf(alice, bob, carol, outsider).forEach { accountId ->
                guard.canAccess(conversationId, accountId) shouldBe sqlVerdict("c", accountId)
            }
            // 主动退出与被移除同样失去访问（两者都不算 active）
            guard.canAccess(conversationId, carol) shouldBe false
            // 未受影响的成员与成员集合口径一致
            members.activeMemberIds(conversationId) shouldBe listOf(alice)
        }
    }

    // ---------- 6. 投递谓词与 guard 形态一致（同一语义的两种表达） ----------

    @Test
    fun `delivery predicate filters exactly the rows guard refuses`() {
        openDb().use { db ->
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val conversationId = createGroup(db, alice, "谓词群", listOf(bob))
            val events = EventService(db)
            val guard = GroupAccessGuard(db)
            val groupMessage = sendGroupText(db, conversationId, alice, "群事件")
            val groupEventId = eventIdOf(db, groupMessage.messageId)
            val directConversationId = directMessage(db, alice, bob)
            val directMessageId = db.connection.prepareStatement(
                "SELECT message_id FROM message WHERE conversation_id = ? ORDER BY server_seq DESC LIMIT 1",
            ).use { statement ->
                statement.setString(1, directConversationId)
                statement.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
            val directEvent = events.eventsAfter(bob, 0L, 1_000)
                .first { it.resourceId == directMessageId }

            removeMember(db, conversationId, alice, bob)

            // 群事件：SQL 谓词过滤（补拉面）+ guard 拒绝（投递面），两者一致
            events.eventsAfter(bob, 0L, 1_000).any { it.eventId == groupEventId } shouldBe false
            guard.deliverableTo(eventRow(db, groupEventId), bob) shouldBe false
            // 一对一事件：两者均放行（口径零变化）
            guard.deliverableTo(directEvent, bob) shouldBe true
            events.eventsAfter(bob, 0L, 1_000).map { it.eventId } shouldContain directEvent.eventId
            // 仍在群成员：群事件仍可交付（拒绝只针对被移除者）
            guard.deliverableTo(eventRow(db, groupEventId), alice) shouldBe true
            // filterDeliverable 对已过滤集合是恒等（只减不增、保持原顺序）
            val all = events.eventsAfter(bob, 0L, 1_000)
            guard.filterDeliverable(all, bob).map { it.eventId } shouldBe all.map { it.eventId }
        }
    }

    /** 消息对应的 message.created 事件 ID（按资源定位，接收账号无关）。 */
    private fun eventIdOf(db: SqliteDatabase, messageId: String): String =
        db.connection.prepareStatement(
            "SELECT event_id FROM event WHERE resource_type = 'message' AND resource_id = ? " +
                "ORDER BY server_seq ASC LIMIT 1",
        ).use { statement ->
            statement.setString(1, messageId)
            statement.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }

    private fun eventRow(db: SqliteDatabase, eventId: String): openchat.core.event.EventRow =
        db.connection.prepareStatement(
            "SELECT event_id, event_type, event_version, server_id, occurred_at, server_seq, " +
                "recipient_account_id, actor_account_id, source, resource_type, resource_id, " +
                "signature, trace_id, payload FROM event WHERE event_id = ? LIMIT 1",
        ).use { statement ->
            statement.setString(1, eventId)
            statement.executeQuery().use { rs ->
                rs.next()
                openchat.core.event.EventRow(
                    eventId = rs.getString("event_id"),
                    eventType = rs.getString("event_type"),
                    eventVersion = rs.getInt("event_version"),
                    serverId = rs.getString("server_id"),
                    occurredAt = rs.getString("occurred_at"),
                    serverSeq = rs.getLong("server_seq"),
                    recipientAccountId = rs.getString("recipient_account_id"),
                    actorAccountId = rs.getString("actor_account_id"),
                    source = Source.APP,
                    resourceType = rs.getString("resource_type"),
                    resourceId = rs.getString("resource_id"),
                    signature = rs.getString("signature"),
                    traceId = rs.getString("trace_id"),
                    payload = rs.getString("payload"),
                )
            }
        }
}
