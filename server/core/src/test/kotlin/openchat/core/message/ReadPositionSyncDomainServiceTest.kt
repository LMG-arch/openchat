package openchat.core.message

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.conversation.ConversationListReadModel
import openchat.core.conversation.ConversationService
import openchat.core.conversation.ConversationNotMemberException
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 已读位置 / 多设备同步 / 会话列表读模型领域测试（T-P2-02 / FR-MSG-019 / FR-MSG-010）。
 *
 * 判据锚点：
 * - FR-MSG-019：已读位置按（会话, 账号）一行、服务端为唯一事实源——任一设备推进对所有
 *   设备立即生效；单调不回退（回退值被忽略并返回当前状态）；推进与消息共用全局序号，
 *   按 server_seq 升序回放即与服务器一致；
 * - 单调推进把未读数（FR-MSG-010，服务端推导：已读位置之后非本人消息数）清零；
 * - 会话列表 keyset 游标分页不漏项不重复（手册 2.6 禁止 offset）。
 */
class ReadPositionSyncDomainServiceTest {

    private val roots = mutableListOf<Path>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T08:00:00.000Z"

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "readsync-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fingerprint', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, testServerId)
            statement.setString(2, t0)
            statement.setString(3, t0)
            statement.executeUpdate()
        }
        return db
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun account(db: SqliteDatabase): String {
        seq += 1
        return AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号$seq").accountId
    }

    private fun establish(db: SqliteDatabase, requester: String, recipient: String, key: String) {
        val requests = RelationRequestService(db)
        val request = requests.send(requester, recipient, idempotencyKey = key, now = t0)
        requests.accept(request.requestId, recipient, now = t0)
    }

    /** direct 会话（已建立关系为前提）并返回会话 ID。 */
    private fun directConversation(db: SqliteDatabase, a: String, b: String): String =
        ConversationService(db).ensureDirect(a, b, now = t0).conversationId

    /** 与标准写管线第 6 步同口径：序号与写入同事务。 */
    private fun <T> inTx(db: SqliteDatabase, block: (java.sql.Connection, Long) -> T): T =
        db.transaction { connection ->
            val serverSeq = ServerSequenceAllocator.next(connection, t0)
            block(connection, serverSeq)
        }

    private fun send(db: SqliteDatabase, conversationId: String, sender: String, content: String): Message =
        inTx(db) { connection, serverSeq ->
            MessageService(db).sendText(
                connection, conversationId, sender, content, serverSeq, Source.APP, "cred-1", now = t0,
            )
        }

    private fun markRead(db: SqliteDatabase, conversationId: String, accountId: String, upToSeq: Long): ReadPosition =
        inTx(db) { connection, serverSeq ->
            ReadPositionService(db).markRead(
                connection, conversationId, accountId, upToSeq, serverSeq, Source.APP, "cred-1", t0,
            )
        }

    // ---------- FR-MSG-019：已读位置服务端唯一事实源与单调不回退 ----------

    @Test
    fun `read position advances monotonically and rollback values are ignored`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            establish(db, a, b, "rel-$seq")
            val conversationId = directConversation(db, a, b)
            val m1 = send(db, conversationId, b, "第一条")
            val m2 = send(db, conversationId, b, "第二条")

            val first = markRead(db, conversationId, a, m1.serverSeq)
            first.lastReadSeq shouldBe m1.serverSeq
            first.rowVersion shouldBe 1

            // 前进：更新同一行（(会话, 账号) 一行），行版本单调
            val advanced = markRead(db, conversationId, a, m2.serverSeq)
            advanced.lastReadSeq shouldBe m2.serverSeq
            advanced.rowVersion shouldBe 2
            advanced.serverSeq shouldBe first.serverSeq + 1

            // 回退被忽略：返回当前状态，不改行、不推进同步游标
            val rolledBack = markRead(db, conversationId, a, m1.serverSeq)
            rolledBack.lastReadSeq shouldBe m2.serverSeq
            rolledBack.rowVersion shouldBe 2
            rolledBack.serverSeq shouldBe advanced.serverSeq

            // 超过会话最新消息序号拒绝（不能把没收到的消息标记为已读）
            shouldThrow<ReadPositionFieldException> { markRead(db, conversationId, a, m2.serverSeq + 1) }
            shouldThrow<ReadPositionFieldException> { markRead(db, conversationId, a, 0) }
        }
    }

    @Test
    fun `read position is per conversation-account row shared across devices and membership is enforced`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            val outsider = account(db)
            establish(db, a, b, "rel-$seq")
            val conversationId = directConversation(db, a, b)
            val m1 = send(db, conversationId, b, "你好")

            // 「设备二」视角推进：同一（会话, 账号）行——任一设备推进对所有设备立即生效
            markRead(db, conversationId, a, m1.serverSeq)
            ReadPositionService(db).byConversationAndAccount(conversationId, a)
                .shouldNotBeNull().lastReadSeq shouldBe m1.serverSeq

            // 非参与者一律拒绝（OCH-3001）：读与推进同一授权底线
            shouldThrow<ConversationNotMemberException> { markRead(db, conversationId, outsider, m1.serverSeq) }
        }
    }

    // ---------- FR-MSG-010：未读数服务端推导 ----------

    @Test
    fun `unread count derives from read position excluding own messages`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            establish(db, a, b, "rel-$seq")
            val conversationId = directConversation(db, a, b)
            val m1 = send(db, conversationId, b, "b1")
            send(db, conversationId, a, "a1（本人消息不计未读）")
            val m3 = send(db, conversationId, b, "b2")

            val readPositions = ReadPositionService(db)
            // 从未标记已读：按 0 起算全量，排除本人消息
            readPositions.unreadCount(conversationId, a) shouldBe 2
            readPositions.unreadCount(conversationId, b) shouldBe 1

            markRead(db, conversationId, a, m1.serverSeq)
            readPositions.unreadCount(conversationId, a) shouldBe 1

            markRead(db, conversationId, a, m3.serverSeq)
            readPositions.unreadCount(conversationId, a) shouldBe 0
        }
    }

    // ---------- FR-MSG-019：同步补拉数据源与归并 ----------

    @Test
    fun `changesForAccount returns only own conversations messages in ascending seq`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            val other = account(db)
            establish(db, a, b, "rel-a")
            establish(db, other, b, "rel-b")
            val conversationAb = directConversation(db, a, b)
            val conversationOtherB = directConversation(db, other, b)
            val m1 = send(db, conversationAb, a, "ab-1")
            val m2 = send(db, conversationOtherB, other, "与 a 无关")
            val m3 = send(db, conversationAb, b, "ab-2")

            val changes = MessageService(db).changesForAccount(a, 0, 10)
            changes.map { it.serverSeq } shouldBe listOf(m1.serverSeq, m3.serverSeq)

            // 游标之后增量：不含游标本身
            MessageService(db).changesForAccount(a, m1.serverSeq, 10)
                .map { it.serverSeq } shouldBe listOf(m3.serverSeq)
            MessageService(db).changesForAccount(b, 0, 1).let { page ->
                page shouldHaveSize 1
                page.single().serverSeq shouldBe m1.serverSeq
            }
            // 游标非法（负数）拒绝
            shouldThrow<MessageFieldException> { MessageService(db).changesForAccount(a, -1, 10) }
        }
    }

    @Test
    fun `sync merges messages and read advances in global seq order with continuous cursor`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            establish(db, a, b, "rel-$seq")
            val conversationId = directConversation(db, a, b)
            val m1 = send(db, conversationId, b, "第一条")
            val advance = markRead(db, conversationId, a, m1.serverSeq)
            val m2 = send(db, conversationId, b, "第二条")

            val sync = ConversationSyncService(db)
            // 设备视角 a：消息 m1、m2 与本账号已读推进交错归并，全局序号单调
            val full = sync.changesAfter(a, 0, 50)
            full.hasMore shouldBe false
            full.items.map { it.serverSeq } shouldBe listOf(m1.serverSeq, advance.serverSeq, m2.serverSeq)
            full.items.map { it.kind } shouldBe listOf("message", "read_position", "message")
            full.items[1].readPosition.shouldNotBeNull().lastReadSeq shouldBe m1.serverSeq

            // 分页不漏项不重复：a 视角有 3 条变更（消息×2 + 本人已读推进），limit=2 两页拼回全集
            val page1 = sync.changesAfter(a, 0, 2)
            page1.hasMore shouldBe true
            page1.nextCursor.shouldNotBeNull()
            val page2 = sync.changesAfter(a, page1.nextCursor!!, 2)
            (page1.items.map { it.serverSeq } + page2.items.map { it.serverSeq })
                .sorted() shouldBe full.items.map { it.serverSeq }.sorted()

            // 设备视角 b：只回放 b 相关变更——m1 / m2 消息；a 的已读推进不属于 b 的变更流
            val forB = sync.changesAfter(b, 0, 50)
            forB.items.map { it.serverSeq } shouldBe listOf(m1.serverSeq, m2.serverSeq)
            forB.items.filter { it.kind == "read_position" }.shouldBeEmpty()

            // 同步 limit 必须为正
            shouldThrow<IllegalArgumentException> { sync.changesAfter(a, 0, 0) }
        }
    }

    // ---------- FR-MSG-010：会话列表 keyset 游标分页读模型 ----------

    @Test
    fun `conversation list page is keyset paginated without gap or duplication`() {
        openDb().use { db ->
            val a = account(db)
            val others = (1..4).map { account(db) }
            val conversations = others.mapIndexed { index, other ->
                establish(db, a, other, "rel-$index")
                val conversationId = directConversation(db, a, other)
                send(db, conversationId, other, "来自对方$index")
                conversationId
            }

            val listModel = ConversationListReadModel(db)
            val page1 = listModel.pageFor(a, null, null, 2)
            page1.items shouldHaveSize 2
            page1.hasMore shouldBe true
            page1.lastSortKey.shouldNotBeNull()
            page1.lastConversationId shouldBe page1.items.last().conversationId

            val page2 = listModel.pageFor(a, page1.lastSortKey, page1.lastConversationId, 2)
            page2.items shouldHaveSize 2
            page2.hasMore shouldBe false

            // 两页拼接 = 全集（不漏项、不重复）
            (page1.items.map { it.conversationId } + page2.items.map { it.conversationId })
                .toSet() shouldBe conversations.toSet()

            // 未读数与对方参与者随行
            page1.items.all { it.unreadCount == 1L } shouldBe true
            page1.items.all { it.counterpartAccountId in others.toSet() } shouldBe true
            page1.items.all { it.lastMessageContent?.startsWith("来自对方") == true } shouldBe true

            // 无消息会话：last_seq / 摘要字段缺失而非假值
            val freshOther = account(db)
            establish(db, a, freshOther, "rel-fresh")
            val freshConversation = directConversation(db, a, freshOther)
            val summary = listModel.pageFor(a, null, null, 50)
                .items.single { it.conversationId == freshConversation }
            summary.lastSeq.shouldBeNull()
            summary.lastMessageAt.shouldBeNull()
            summary.lastMessageContent.shouldBeNull()
            summary.unreadCount shouldBe 0
        }
    }
}
