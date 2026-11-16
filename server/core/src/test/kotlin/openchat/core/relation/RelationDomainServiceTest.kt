package openchat.core.relation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.core.account.ActorType
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.nio.file.Files
import java.nio.file.Path

/**
 * 关系领域服务测试（T-P1-05 / FR-CON-002 / 003 / 005—010 / 014 / FR-GOV-004 / FR-PRO-009）。
 *
 * 判据：三种主体组合走同一服务序列且结果一致（FR-CON-006 / H02 同口径）；
 * 申请状态互斥（规格 11 / OCH-4005）；跨服标识明确拒绝（FR-CON-014 / OCH-3003）；
 * 屏蔽方向性阻断（FR-GOV-004）；本地备注 owner 私有（FR-PRO-009 / C40）。
 * 数据目录在 `build/test-data`（D-A-008 口径）。
 */
class RelationDomainServiceTest {

    private val roots = mutableListOf<Path>()
    private var seq = 0

    /** 本实例稳定服务器 ID（测试夹具播种；真实实例由启动任务生成，M001 单行）。 */
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "relation-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        // M001 server_identity 只建表，身份行由启动任务播种（T-P1-07）；领域测试显式播种
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fingerprint', " +
                "'active', ?, ?)",
        ).use { statement ->
            val now = UtcClock.now()
            statement.setString(1, testServerId)
            statement.setString(2, now)
            statement.setString(3, now)
            statement.executeUpdate()
        }
        return db
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { CoreTestDirs.delete(it) }
    }

    /** 创建真实账号（关系服务要求账号存在且 active），名称唯一避免互扰。 */
    private fun account(db: SqliteDatabase, type: ActorType): String {
        seq += 1
        return AccountService(db).create(type, openchat.core.account.RegisterChannel.HUMAN, "账号$seq")
            .accountId
    }

    private val t0 = "2026-11-14T08:00:00.000Z"

    // ---------- FR-CON-006：三种主体组合同一服务序列结果一致 ----------

    @Test
    fun `human-human human-ai and ai-ai combinations produce identical outcomes`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val relations = RelationService(db)

            fun runLifecycle(typeA: ActorType, typeB: ActorType): PairStatus {
                val a = account(db, typeA)
                val b = account(db, typeB)
                val request = requests.send(a, b, idempotencyKey = "key-$a-$b", message = "你好", now = t0)
                requests.accept(request.requestId, b, now = t0)
                val established = relations.statusBetween(a, b, now = t0)
                relations.dissolve(a, b, now = t0)
                return established
            }

            val humanHuman = runLifecycle(ActorType.HUMAN, ActorType.HUMAN)
            val humanAi = runLifecycle(ActorType.HUMAN, ActorType.AI)
            val aiAi = runLifecycle(ActorType.AI, ActorType.AI)

            // 三种组合结果完全一致：状态、无主体类型字段差异（FR-CON-006）
            humanHuman.state shouldBe humanAi.state
            humanAi.state shouldBe aiAi.state
            humanHuman.state shouldBe PairState.ESTABLISHED
            humanHuman.blocks.size shouldBeEqual aiAi.blocks.size
            humanHuman.pendingRequest.shouldBeNull()
            humanAi.relation.shouldNotBeNull()
            humanAi.relation!!.status shouldBe "established"
        }
    }

    @Test
    fun `relation model never exposes actor type and ai identity does not change capability`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val request = requests.send(a, b, idempotencyKey = "k1", now = t0)
            requests.accept(request.requestId, b, now = t0)

            // FR-CON-015：AI 类型在账号实体上明确标识，但关系模型不携带主体类型字段
            AccountService(db).byId(b).actorType shouldBe ActorType.AI
            requests.listForRecipient(b, RelationRequestStatus.PENDING).shouldBeEmpty()
            // 关系行的列集合由 M015 守卫（无 actor_type 列）；AI 账号的接口能力一致：
            // AI 也可发起申请、屏蔽、解除（方向对等）
            val c = account(db, ActorType.HUMAN)
            val request2 = requests.send(b, c, idempotencyKey = "k2", now = t0)
            requests.accept(request2.requestId, c, now = t0)
            RelationService(db).statusBetween(b, c, now = t0).state shouldBe PairState.ESTABLISHED
        }
    }

    // ---------- 申请状态机：互斥、幂等、权限守卫 ----------

    @Test
    fun `request states are mutually exclusive and only participants may resolve`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val outsider = account(db, ActorType.HUMAN)

            val accepted = requests.send(a, b, idempotencyKey = "acc", now = t0)
            // 只有接收方可接受（OCH-3001 守卫失效用例）
            shouldThrow<RelationPermissionException> {
                requests.accept(accepted.requestId, a, now = t0)
            }
            shouldThrow<RelationPermissionException> {
                requests.accept(accepted.requestId, outsider, now = t0)
            }
            requests.accept(accepted.requestId, b, now = t0)
            // 已完结申请不得再次终结（状态互斥）
            shouldThrow<RelationRequestStateException> {
                requests.accept(accepted.requestId, b, now = t0)
            }
            shouldThrow<RelationRequestStateException> {
                requests.reject(accepted.requestId, b, now = t0)
            }
            shouldThrow<RelationRequestStateException> {
                requests.cancel(accepted.requestId, a, now = t0)
            }
            shouldThrow<RelationRequestStateException> {
                requests.expire(accepted.requestId, now = t0)
            }
            requests.byId(accepted.requestId).status shouldBe RelationRequestStatus.ACCEPTED
            requests.byId(accepted.requestId).resolvedAt.shouldNotBeNull()

            // 取消：只有发起方；接收方不得取消（使用独立账号对，避免与已建立关系互扰）
            val cancellable = requests.send(outsider, b, idempotencyKey = "cxl", now = t0)
            shouldThrow<RelationPermissionException> {
                requests.cancel(cancellable.requestId, b, now = t0)
            }
            requests.cancel(cancellable.requestId, outsider, now = t0)

            // 拒绝：仅接收方
            val rejected = requests.send(outsider, b, idempotencyKey = "rjct", now = t0)
            requests.reject(rejected.requestId, b, now = t0)

            // 过期：pending → expired，触发策略（TTL 配置）未登记，由调用方显式触发
            val expired = requests.send(outsider, b, idempotencyKey = "expr", now = t0)
            requests.expire(expired.requestId, now = t0)
            requests.byId(expired.requestId).status shouldBe RelationRequestStatus.EXPIRED
        }
    }

    @Test
    fun `duplicate requests are refused while a pending request exists and after dissolve re-request works`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)

            requests.send(a, b, idempotencyKey = "first", now = t0)
            // 同方向重复（OCH-4005）
            val duplicate = shouldThrow<DuplicateRelationRequestException> {
                requests.send(a, b, idempotencyKey = "dup-same-direction", now = t0)
            }
            duplicate.errorCode.code shouldBe "OCH-4005"
            // 反方向同样互斥（同一双方无序对）
            shouldThrow<DuplicateRelationRequestException> {
                requests.send(b, a, idempotencyKey = "dup-reverse-direction", now = t0)
            }
            // 未完结申请存续期间不能建立新申请，直到取消
            requests.cancel(requests.findPendingBetween(a, b)!!.requestId, a, now = t0)

            // 接受后再次申请被拒（已建立关系，OCH-4005）
            val request = requests.send(a, b, idempotencyKey = "second", now = t0)
            requests.accept(request.requestId, b, now = t0)
            shouldThrow<DuplicateRelationRequestException> {
                requests.send(b, a, idempotencyKey = "after-established", now = t0)
            }

            // 解除后可重新申请并重建（同一双方关系行复用）
            RelationService(db).dissolve(a, b, now = t0)
            val renewed = requests.send(b, a, idempotencyKey = "third", now = t0)
            requests.accept(renewed.requestId, a, now = t0)
            val relation = RelationService(db).relationBetween(a, b)
            relation.shouldNotBeNull()
            relation.status shouldBe "established"
        }
    }

    @Test
    fun `idempotency key reuse returns the same request and mismatched params are refused`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val c = account(db, ActorType.AI)

            val first = requests.send(a, b, idempotencyKey = "idem-1", message = "附言", now = t0)
            // 同键同参：幂等返回既有申请，不产生第二行
            val replay = requests.send(a, b, idempotencyKey = "idem-1", message = "附言", now = t0)
            replay.requestId shouldBe first.requestId
            // 同键异参：OCH-4001（守卫失效用例）
            val conflict = shouldThrow<RelationIdempotencyConflictException> {
                requests.send(a, c, idempotencyKey = "idem-1", now = t0)
            }
            conflict.errorCode.code shouldBe "OCH-4001"
            // 空幂等键拒绝
            shouldThrow<IllegalArgumentException> {
                requests.send(a, b, idempotencyKey = " ", now = t0)
            }
        }
    }

    /**
     * 幂等键作用域 = 发起人（D-A-212 / KI-016）。
     *
     * M016 把 `idempotency_key` 写成表级全局唯一，两个互不相干的账号用同一个键（客户端按
     * 请求体摘要派生键值很常见）时，后发起的一方会被 409 拒绝（跨账号互相顶掉）。
     * 唯一性必须收窄为 `(requester_account_id, idempotency_key)`；同一发起人的同一键
     * 仍严格幂等（重放返回原行），同键异参仍是 OCH-4009 冲突。
     */
    @Test
    fun `same idempotency key from two accounts each create their own request`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val c = account(db, ActorType.HUMAN)
            val d = account(db, ActorType.AI)
            // 两个客户端各自按「同一条文字」派生出的同一键值（真实客户端的常见做法）
            val shared = "sha256-of-body-6f1c"

            val first = requests.send(a, b, idempotencyKey = shared, message = "你好", now = t0)
            // 关键断言：C 尚未发起过任何申请，不能被 A 占用的键顶掉
            val second = requests.send(c, d, idempotencyKey = shared, message = "你好", now = t0)
            (second.requestId != first.requestId) shouldBe true
            requests.listForRequester(a).map { it.requestId } shouldBe listOf(first.requestId)
            requests.listForRequester(c).map { it.requestId } shouldBe listOf(second.requestId)

            // 同一发起人同键重放：仍返回原行，不新增
            requests.send(a, b, idempotencyKey = shared, message = "你好", now = t0)
                .requestId shouldBe first.requestId
            requests.listForRequester(a).size shouldBe 1

            // 同键异参冲突判据不放宽（OCH-4009）
            shouldThrow<RelationIdempotencyConflictException> {
                requests.send(c, d, idempotencyKey = shared, message = "换个说法", now = t0)
            }
        }
    }

    // ---------- FR-CON-014：跨服标识明确拒绝 ----------

    @Test
    fun `cross server identifiers are rejected and unknown local ids are refused`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val relations = RelationService(db)
            val local = account(db, ActorType.HUMAN)
            val localServerId = AccountRef.localServerId(db)
            val foreignServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2cffff"

            // 携带其他服务器标识的账号全局标识：OCH-3003（守卫失效用例：不降级为本地模糊匹配）
            val cross = shouldThrow<CrossServerNotSupportedException> {
                requests.send(local, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e@$foreignServerId", idempotencyKey = "x1", now = t0)
            }
            cross.errorCode.code shouldBe "OCH-3003"
            shouldThrow<CrossServerNotSupportedException> {
                relations.statusBetween(local, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e@$foreignServerId", now = t0)
            }
            shouldThrow<CrossServerNotSupportedException> {
                relations.block(local, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e@$foreignServerId", now = t0)
            }

            // 携带本实例服务器标识：等价于本地 ID，正常受理
            val companion = account(db, ActorType.AI)
            val scoped = requests.send(local, "$companion@$localServerId", idempotencyKey = "x2", now = t0)
            scoped.recipientAccountId shouldBe companion

            // 裸 UUID 但本地不存在：明确拒绝（首版无联邦，不模糊匹配）
            shouldThrow<RelationAccountUnavailableException> {
                requests.send(local, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e", idempotencyKey = "x3", now = t0)
            }
            // 向自己发起申请拒绝
            shouldThrow<RelationFieldException> {
                requests.send(local, local, idempotencyKey = "x4", now = t0)
            }
        }
    }

    @Test
    fun `inactive accounts cannot send or receive requests`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            AccountService(db).setStatus(b, AccountStatus.DEACTIVATING, now = t0)
            shouldThrow<RelationAccountUnavailableException> {
                requests.send(a, b, idempotencyKey = "y1", now = t0)
            }
            shouldThrow<RelationAccountUnavailableException> {
                requests.send(b, a, idempotencyKey = "y2", now = t0)
            }
        }
    }

    // ---------- FR-CON-003：五态判定 + FR-GOV-004 方向性屏蔽 ----------

    @Test
    fun `status between judges all five states and blocking is directional`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val relations = RelationService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val c = account(db, ActorType.HUMAN)

            // 未建立
            relations.statusBetween(a, b, now = t0).state shouldBe PairState.NONE
            // 申请中
            val request = requests.send(a, b, idempotencyKey = "z1", now = t0)
            relations.statusBetween(a, b, now = t0).state shouldBe PairState.PENDING
            // 已建立
            requests.accept(request.requestId, b, now = t0)
            relations.statusBetween(a, b, now = t0).state shouldBe PairState.ESTABLISHED

            // 已屏蔽（任一方向即 BLOCKED；屏蔽不删除关系行，无关第三方屏蔽不影响本对判定）
            relations.block(c, a, now = t0)
            val cBlocked = relations.statusBetween(c, a, now = t0)
            cBlocked.state shouldBe PairState.BLOCKED
            cBlocked.blocks shouldHaveSize 1
            cBlocked.blocks[0].blockerAccountId shouldBe c
            cBlocked.relation.shouldBeNull()
            // c→a 的屏蔽不改变 a-b 的已建立判定（屏蔽只作用于屏蔽行涉及双方）
            relations.statusBetween(a, b, now = t0).state shouldBe PairState.ESTABLISHED
            relations.unblock(c, a, now = t0)
            relations.statusBetween(c, a, now = t0).state shouldBe PairState.NONE

            // a-b 之间产生屏蔽：BLOCKED 且关系行仍在
            relations.block(a, b, now = t0)
            val blockedStatus = relations.statusBetween(a, b, now = t0)
            blockedStatus.state shouldBe PairState.BLOCKED
            blockedStatus.blocks shouldHaveSize 1
            blockedStatus.relation.shouldNotBeNull()
            blockedStatus.relation!!.status shouldBe "established"
            relations.unblock(a, b, now = t0)

            // 已解除
            relations.dissolve(a, b, now = t0)
            val dissolved = relations.statusBetween(a, b, now = t0)
            dissolved.state shouldBe PairState.DISSOLVED
            dissolved.relation!!.dissolvedAt.shouldNotBeNull()

            // 解除屏蔽后回到既有状态；不存在屏蔽行时解除抛守卫
            shouldThrow<RelationRequestStateException> { relations.unblock(c, a, now = t0) }
        }
    }

    @Test
    fun `blocked party cannot initiate requests in either guard direction`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val relations = RelationService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)

            // 接收方屏蔽发起方：申请不可发起（FR-CON-009 接收方限制骚扰）
            relations.block(b, a, now = t0)
            shouldThrow<RelationBlockedException> {
                requests.send(a, b, idempotencyKey = "w1", now = t0)
            }
            relations.unblock(b, a, now = t0)

            // 发起方屏蔽接收方：同样拒绝（屏蔽者不主动重建交互）
            relations.block(a, b, now = t0)
            shouldThrow<RelationBlockedException> {
                requests.send(a, b, idempotencyKey = "w2", now = t0)
            }
        }
    }

    // ---------- FR-PRO-009 / C40：本地备注 owner 私有 ----------

    @Test
    fun `local remarks are owner private and clearable`() {
        openDb().use { db ->
            val relations = RelationService(db)
            val owner = account(db, ActorType.HUMAN)
            val target = account(db, ActorType.AI)
            val stranger = account(db, ActorType.HUMAN)

            relations.remarkFor(owner, target).shouldBeNull()
            relations.setRemark(owner, target, "同事的 AI 助手", now = t0)
            relations.remarkFor(owner, target) shouldBe "同事的 AI 助手"
            // owner 私有：其他账号视角为空，target 不可见任何影响（FR-PRO-009）
            relations.remarkFor(stranger, target).shouldBeNull()
            relations.setRemark(owner, target, "更新备注", now = t0)
            relations.remarkFor(owner, target) shouldBe "更新备注"
            // 清除（空白删除）
            relations.setRemark(owner, target, "  ", now = t0)
            relations.remarkFor(owner, target).shouldBeNull()
            // 不能为自己设置备注
            shouldThrow<RelationFieldException> { relations.setRemark(owner, owner, "x", now = t0) }
        }
    }

    // ---------- FR-CON-004：只可见自己的关系 ----------

    @Test
    fun `established listing only returns own relations`() {
        openDb().use { db ->
            val requests = RelationRequestService(db)
            val relations = RelationService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val c = account(db, ActorType.HUMAN)

            val r1 = requests.send(a, b, idempotencyKey = "l1", now = t0)
            requests.accept(r1.requestId, b, now = t0)
            val r2 = requests.send(b, c, idempotencyKey = "l2", now = t0)
            requests.accept(r2.requestId, c, now = t0)

            relations.listEstablishedFor(a).map { it.relationId } shouldBe
                listOf(relations.relationBetween(a, b)!!.relationId)
            relations.listEstablishedFor(b) shouldHaveSize 2
            relations.listEstablishedFor(c).map { it.relationId } shouldBe
                listOf(relations.relationBetween(b, c)!!.relationId)
        }
    }
}

/** 与 persistence / registration 模块相同口径：只允许清理 build/test-data 之下的目录。 */
private object CoreTestDirs {
    fun delete(dir: Path) {
        val base = Path.of("build", "test-data").toAbsolutePath().normalize()
        val normalized = dir.toAbsolutePath().normalize()
        require(normalized.startsWith(base)) { "refusing to delete outside build/test-data: $normalized" }
        if (!Files.exists(normalized)) return
        for (attempt in 1..5) {
            try {
                Files.walk(normalized).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
                return
            } catch (exc: java.nio.file.FileSystemException) {
                if (attempt == 5) throw exc
                Thread.sleep(100)
            }
        }
    }
}
