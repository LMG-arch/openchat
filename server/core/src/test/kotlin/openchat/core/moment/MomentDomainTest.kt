package openchat.core.moment

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.media.MediaService
import openchat.core.relation.RelationService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 空间动态领域服务测试（T-P4-01 / FR-MOM-001—009 / 012 / 014 / 014A / 016 / 附录 11 /
 * 计划书 7.5 DoD「2,000 字 / 9 图；空动态禁止；受众快照版本可追溯」）。
 *
 * 判据锚点：
 * - FR-MOM-001 / 003：空动态禁止 OCH-1007；2,000 字 / 9 图冻结上限边界（超出 OCH-1007
 *   显式报错不静默截断）；动态图片仅限作者自有 available 图片媒体（OCH-3001 / 1006 / 1007）；
 * - FR-MOM-012 / 016：受众三态 + 指定目标必须为本实例账号（OCH-1003 / 跨服 OCH-3003），
 *   账号类型不参与过滤（真人 / AI 同一路径）；
 * - FR-MOM-014：修改受众保存新版本快照（历史版本可追溯），最新版本是唯一鉴权依据；
 *   与最新快照一致的修改幂等返回不产生空版本；
 * - FR-MOM-014A：关系解除或屏蔽后可见性立即失效（实时判定无缓存，D-A-073）；
 * - FR-MOM-006 / 007：删除 / 管理仅限作者，非作者 / 不存在同形 OCH-3001；
 * - FR-MOM-010 / 015：点赞唯一约束（重复 OCH-4001）、取消未点赞 OCH-4001、评论与点赞
 *   可见性继承原动态受众（非受众 OCH-3002）、评论删除仅限评论作者（OCH-3001）。
 */
class MomentDomainTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T10:00:00.000Z"

    /** 19.2 冻结值口径：2,000 字 / 9 图（CFG-36 / 37 默认，部署者可调）。 */
    private val limits = MomentServiceLimits(maxChars = 2000, maxImages = 9)

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "moment-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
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
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun account(db: SqliteDatabase, name: String, actorType: ActorType = ActorType.HUMAN): String {
        seq += 1
        return AccountService(db).create(actorType, RegisterChannel.HUMAN, "$name$seq").accountId
    }

    /** 直接插入 available 图片媒体行（动态媒体引用守卫的被引用面；文件内容不在本域范围）。 */
    private fun availableImage(db: SqliteDatabase, owner: String): String {
        val mediaId = UuidV7.generate()
        db.connection.prepareStatement(
            "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                "created_at, updated_at) " +
                "VALUES (?, ?, 'image', 'png', ?, 100, 320, 240, NULL, ?, 'available', 'app', NULL, ?, ?)",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.setString(2, owner)
            statement.setString(3, "originals/$mediaId")
            statement.setString(4, "a".repeat(64))
            statement.setString(5, t0)
            statement.setString(6, t0)
            statement.executeUpdate()
        }
        return mediaId
    }

    private fun services(db: SqliteDatabase): Pair<MomentService, MomentInteractionService> {
        val media = MediaService(
            db = db,
            mediaDir = Path.of("build", "test-data", "moment-media-${System.nanoTime()}"),
            limits = openchat.core.media.MediaServiceLimits(65536, 2, 131072),
        )
        val moments = MomentService(db = db, limits = limits, media = media)
        return moments to MomentInteractionService(db = db, moments = moments)
    }

    private fun publish(
        db: SqliteDatabase,
        moments: MomentService,
        author: String,
        content: String = "第一条动态",
        mediaIds: List<String> = emptyList(),
        audience: MomentAudienceSpec = MomentAudienceSpec(MomentAudienceScope.SELF_ONLY),
        now: String = t0,
    ): Moment = db.transaction { connection ->
        moments.publish(
            connection = connection,
            authorAccountId = author,
            content = content,
            mediaIds = mediaIds,
            audience = audience,
            source = Source.APP,
            credentialId = null,
            now = now,
        )
    }

    private fun eventRecipients(db: SqliteDatabase, type: String, resourceId: String): List<String> =
        db.connection.prepareStatement(
            "SELECT DISTINCT recipient_account_id FROM event WHERE event_type = ? AND resource_id = ?",
        ).use { statement ->
            statement.setString(1, type)
            statement.setString(2, resourceId)
            statement.executeQuery().use { rs ->
                val ids = mutableListOf<String>()
                while (rs.next()) ids.add(rs.getString(1))
                ids.sorted()
            }
        }

    // ---------- 发布守卫（FR-MOM-001 / 003 / 012 / 016，DoD 前三项） ----------

    @Test
    fun `empty moment is forbidden and frozen limits 2000 chars 9 images hold`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")

        // 空动态禁止：正文空白且无媒体（FR-MOM-001，OCH-1007）
        shouldThrow<MomentFieldException> {
            publish(db, moments, author, content = "   ")
        }.errorCode shouldBe OchErrorCode.OCH_1007

        // 2,000 字边界（CFG-36）：恰好 2,000 可发，2,001 拒绝（不静默截断）
        val boundary = publish(db, moments, author, content = "好".repeat(2000))
        boundary.content.length shouldBe 2000
        shouldThrow<MomentFieldException> {
            publish(db, moments, author, content = "好".repeat(2001))
        }.message shouldContain "2000"

        // 9 图边界（CFG-37）：恰好 9 张可发，10 张拒绝（禁止只取前 9 张还返回成功）
        val images = (1..9).map { availableImage(db, author) }
        val nineImages = publish(db, moments, author, content = "", mediaIds = images)
        moments.mediaIdsFor(nineImages.momentId).size shouldBe 9
        shouldThrow<MomentFieldException> {
            publish(db, moments, author, content = "", mediaIds = images + availableImage(db, author))
        }.errorCode shouldBe OchErrorCode.OCH_1007
    }

    @Test
    fun `moment media refs must exist be owned available and images`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val other = account(db, "乙")

        // 不存在的媒体 → OCH-3001（同形不暴露存在性）
        shouldThrow<MomentAccessException> {
            publish(db, moments, author, content = "", mediaIds = listOf("01948a2b-7c3d-7f21-9d4e-8f0a1b2c0abc"))
        }.errorCode shouldBe OchErrorCode.OCH_3001

        // 非自有媒体 → OCH-3001（D-A-073：动态引用仅限作者自有媒体）
        val foreign = availableImage(db, other)
        shouldThrow<MomentAccessException> {
            publish(db, moments, author, content = "", mediaIds = listOf(foreign))
        }.errorCode shouldBe OchErrorCode.OCH_3001

        // 非图片媒体（voice）→ OCH-1006
        val voiceId = UuidV7.generate()
        db.connection.prepareStatement(
            "INSERT INTO media_asset (media_id, owner_account_id, media_type, format, storage_key, " +
                "size_bytes, width, height, duration_ms, sha256, status, source, credential_id, " +
                "created_at, updated_at) " +
                "VALUES (?, ?, 'voice', 'wav', ?, 100, NULL, NULL, 1500, ?, 'available', 'app', NULL, ?, ?)",
        ).use { statement ->
            statement.setString(1, voiceId)
            statement.setString(2, author)
            statement.setString(3, "originals/$voiceId")
            statement.setString(4, "b".repeat(64))
            statement.setString(5, t0)
            statement.setString(6, t0)
            statement.executeUpdate()
        }
        shouldThrow<openchat.core.media.MediaTypeNotSupportedException> {
            publish(db, moments, author, content = "", mediaIds = listOf(voiceId))
        }.errorCode shouldBe OchErrorCode.OCH_1006

        // 重复引用 → OCH-1007
        val image = availableImage(db, author)
        shouldThrow<MomentFieldException> {
            publish(db, moments, author, content = "", mediaIds = listOf(image, image))
        }.errorCode shouldBe OchErrorCode.OCH_1007
    }

    @Test
    fun `audience spec validation and cross server targets are rejected`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")

        // 指定联系人必须携带目标（OCH-1003）
        shouldThrow<MomentAudienceException> {
            publish(db, moments, author, audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED))
        }.errorCode shouldBe OchErrorCode.OCH_1003

        // 非 specified 范围不接受目标清单（OCH-1003）
        shouldThrow<MomentAudienceException> {
            publish(
                db, moments, author,
                audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS, listOf("x")),
            )
        }.errorCode shouldBe OchErrorCode.OCH_1003

        // 跨服目标 OCH-3003（首版不联邦，不降级）
        shouldThrow<openchat.core.relation.CrossServerNotSupportedException> {
            publish(
                db, moments, author,
                audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf("01948a2b-7c3d-7f21-9d4e-8f0a1b2c0abd@other-server")),
            )
        }.errorCode shouldBe OchErrorCode.OCH_3003

        // 本实例不存在的目标 OCH-1003
        shouldThrow<MomentAudienceException> {
            publish(
                db, moments, author,
                audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf("01948a2b-7c3d-7f21-9d4e-8f0a1b2c0abc")),
            )
        }.errorCode shouldBe OchErrorCode.OCH_1003
    }

    // ---------- 受众快照版本可追溯 + 重新鉴权（DoD 第 4 项 / FR-MOM-014 / 014A） ----------

    @Test
    fun `audience snapshots are versioned traceable and re auth uses latest`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        val outsider = account(db, "丙")
        val specifiedTarget = account(db, "丁")
        RelationService(db).establish(author, contact)

        val moment = publish(
            db, moments, author,
            audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
        )
        moment.audienceVersion shouldBe 1L
        // v1 可追溯：全部联系人快照行（空串哨兵）保留
        moments.audienceSnapshot(moment.momentId, 1).map { it.scope } shouldBe listOf("all_contacts")
        moments.canView(contact, moment.momentId) shouldBe true
        moments.canView(outsider, moment.momentId) shouldBe false

        // 修改受众 → 新版本快照 v2，v1 历史保留（可追溯）
        val updated = db.transaction { connection ->
            moments.updateAudience(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(specifiedTarget)),
                source = Source.APP,
                credentialId = null,
            )
        }
        updated.audienceVersion shouldBe 2L
        moments.audienceSnapshot(moment.momentId, 1).map { it.scope } shouldBe listOf("all_contacts")
        val v2Rows = moments.audienceSnapshot(moment.momentId, 2)
        v2Rows.map { it.targetAccountId } shouldBe listOf(specifiedTarget)

        // 重新鉴权按最新快照：旧联系人失去可见，新指定目标获得可见（FR-MOM-014）
        moments.canView(contact, moment.momentId) shouldBe false
        moments.canView(specifiedTarget, moment.momentId) shouldBe true
        moments.canView(author, moment.momentId) shouldBe true // 作者恒可见

        // 与最新快照一致的修改幂等返回，不产生空版本
        val again = db.transaction { connection ->
            moments.updateAudience(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(specifiedTarget)),
                source = Source.APP,
                credentialId = null,
            )
        }
        again.audienceVersion shouldBe 2L
        moments.audienceSnapshot(moment.momentId, 3).size shouldBe 0
    }

    @Test
    fun `relation dissolution or block revokes visibility immediately`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        val relation = RelationService(db)
        relation.establish(author, contact)

        val moment = publish(
            db, moments, author,
            audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
        )
        moments.canView(contact, moment.momentId) shouldBe true

        // FR-MOM-014A：关系解除后历史动态立即失效（无例外，内容按删除与审计规则保留）
        relation.dissolve(author, contact)
        moments.canView(contact, moment.momentId) shouldBe false

        // 重新建立后屏蔽（任一方向）同样立即失效
        relation.establish(author, contact)
        relation.block(contact, author)
        moments.canView(contact, moment.momentId) shouldBe false
        // 指定联系人受众同样受屏蔽约束（FR-MOM-014A 不提供个别例外）
        val pinned = publish(
            db, moments, author,
            audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(contact)),
        )
        moments.canView(contact, pinned.momentId) shouldBe false
    }

    // ---------- 事件接收面（FR-MOM-011：仅投递可见该动态的账号） ----------

    @Test
    fun `moment events reach only audience visible accounts`() {
        val db = openDb()
        val (moments, interactions) = services(db)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        val aiTarget = account(db, "丙", actorType = ActorType.AI)
        RelationService(db).establish(author, contact)

        // 全部联系人：作者 + 已建立关系的联系人
        val allMoment = publish(db, moments, author, audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS))
        eventRecipients(db, "moment.created", allMoment.momentId) shouldBe listOf(author, contact).sorted()

        // 指定联系人：目标账号类型不参与过滤（FR-MOM-016，AI 账号同样在受众内）
        val specMoment = publish(
            db, moments, author,
            audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(aiTarget)),
        )
        eventRecipients(db, "moment.created", specMoment.momentId) shouldBe listOf(author, aiTarget).sorted()

        // 仅自己：只有作者
        val selfMoment = publish(db, moments, author, audience = MomentAudienceSpec(MomentAudienceScope.SELF_ONLY))
        eventRecipients(db, "moment.created", selfMoment.momentId) shouldBe listOf(author)

        // 互动事件接收面同样取动态可见全集（FR-MOM-015 不泄漏给无权限账号）
        db.transaction { connection ->
            interactions.like(connection, specMoment.momentId, aiTarget, Source.AGENT, null)
        }
        eventRecipients(db, "moment.liked", specMoment.momentId) shouldBe listOf(author, aiTarget).sorted()
    }

    // ---------- 删除 / 个人空间（FR-MOM-005 / 006 / 007 / 004） ----------

    @Test
    fun `delete is author only same shape and idempotent`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val other = account(db, "乙")
        val moment = publish(db, moments, author)

        // 非作者删除 → OCH-3001（与不存在同形同文案，不暴露存在性）
        shouldThrow<MomentAccessException> {
            db.transaction { connection ->
                moments.delete(connection, moment.momentId, other, Source.APP, null)
            }
        }.errorCode shouldBe OchErrorCode.OCH_3001
        shouldThrow<MomentAccessException> {
            db.transaction { connection ->
                moments.delete(connection, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0abc", author, Source.APP, null)
            }
        }.message shouldBe "动态不存在或不可管理: 01948a2b-7c3d-7f21-9d4e-8f0a1b2c0abc（OCH-3001）"

        // 作者删除成功：行保留审计（status='deleted'）、事件一次
        val deleted = db.transaction { connection ->
            moments.delete(connection, moment.momentId, author, Source.APP, null)
        }
        deleted.status shouldBe "deleted"
        eventRecipients(db, "moment.deleted", moment.momentId) shouldBe listOf(author)

        // 幂等：重复删除同形成功，不再重复发事件
        db.transaction { connection ->
            moments.delete(connection, moment.momentId, author, Source.APP, null)
        }
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM event WHERE event_type = 'moment.deleted' AND resource_id = ?",
        ).use { statement ->
            statement.setString(1, moment.momentId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1) shouldBe 1L
            }
        }
        moments.canView(author, moment.momentId) shouldBe false // 已删除对任何人不可见
    }

    @Test
    fun `personal space lists newest first filtered per viewer`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        val outsider = account(db, "丙")
        RelationService(db).establish(author, contact)

        val first = publish(
            db, moments, author, content = "第一",
            audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
            now = "2026-11-14T10:00:01.000Z",
        )
        publish(
            db, moments, author, content = "第二",
            audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
            now = "2026-11-14T10:00:02.000Z",
        )
        publish(
            db, moments, author, content = "私密",
            audience = MomentAudienceSpec(MomentAudienceScope.SELF_ONLY),
            now = "2026-11-14T10:00:03.000Z",
        )

        // 作者视角：全部 3 条，发布时间倒序（FR-MOM-004）
        val own = moments.listPersonalSpace(author, author, limit = 10)
        own.map { it.content } shouldBe listOf("私密", "第二", "第一")

        // 联系人视角：仅可见 2 条（全部联系人），self_only 排除（FR-MOM-005 / 013）
        val visible = moments.listPersonalSpace(author, contact, limit = 10)
        visible.map { it.content } shouldBe listOf("第二", "第一")

        // 无关账号视角：空（不暴露存在性由装配层归一，列表面无条目）
        moments.listPersonalSpace(author, outsider, limit = 10).size shouldBe 0

        // limit 截断 + 游标（复合 keyset 谓词：时间 + ID 决胜）
        moments.listPersonalSpace(author, contact, limit = 1).map { it.content } shouldBe listOf("第二")
        moments.listPersonalSpace(
            author, contact, limit = 10,
            beforeCreatedAt = first.createdAt, beforeMomentId = first.momentId,
        ).map { it.content } shouldBe listOf()
    }

    @Test
    fun `keyset cursor tiebreaks same timestamp by moment id without gap`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        RelationService(db).establish(author, contact)

        // 同一毫秒连续发布两条（UTF 时间戳并列），个人空间与动态流续页均不漏项
        val first = publish(
            db, moments, author, content = "同毫秒甲",
            audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
            now = "2026-11-14T10:00:00.000Z",
        )
        val second = publish(
            db, moments, author, content = "同毫秒乙",
            audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
            now = "2026-11-14T10:00:00.000Z",
        )

        // 全量倒序锚点：ID 大者在前
        val all = moments.listPersonalSpace(author, author, limit = 10)
        all.map { it.momentId } shouldBe listOf(second.momentId, first.momentId)

        // 以首页末条（second）为游标续页：复合谓词命中同毫秒的 first，不漏项
        val nextPage = moments.listPersonalSpace(
            author, author, limit = 10,
            beforeCreatedAt = second.createdAt, beforeMomentId = second.momentId,
        )
        nextPage.map { it.content } shouldBe listOf("同毫秒甲")

        // 动态流同口径
        val feedNext = moments.listFeed(
            contact, limit = 10,
            beforeCreatedAt = second.createdAt, beforeMomentId = second.momentId,
        )
        feedNext.map { it.content } shouldBe listOf("同毫秒甲")

        // 游标两键必须成对出现（守卫失效证明）
        shouldThrow<IllegalArgumentException> {
            moments.listFeed(contact, limit = 10, beforeCreatedAt = second.createdAt)
        }
    }

    // ---------- 草稿（FR-MOM-008） ----------

    @Test
    fun `draft upsert recover and clear with content guard`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val image = availableImage(db, author)

        moments.draftFor(author) shouldBe null
        db.transaction { connection ->
            moments.saveDraft(connection, author, "草稿正文", listOf(image))
        }
        val draft = moments.draftFor(author)!!
        draft.content shouldBe "草稿正文"
        draft.mediaIds shouldBe listOf(image)

        // 覆盖式更新（upsert 单行，附录 11 Draft 无独立 ID）
        db.transaction { connection ->
            moments.saveDraft(connection, author, "草稿正文二", emptyList())
        }
        moments.draftFor(author)!!.content shouldBe "草稿正文二"
        moments.draftFor(author)!!.mediaIds.size shouldBe 0

        // 草稿同样守空动态与字数上限（早期反馈，同 OCH-1007）
        shouldThrow<MomentFieldException> {
            db.transaction { connection -> moments.saveDraft(connection, author, "  ", emptyList()) }
        }.errorCode shouldBe OchErrorCode.OCH_1007
        shouldThrow<MomentFieldException> {
            db.transaction { connection -> moments.saveDraft(connection, author, "好".repeat(2001), emptyList()) }
        }.errorCode shouldBe OchErrorCode.OCH_1007

        db.transaction { connection -> moments.deleteDraft(connection, author) }
        moments.draftFor(author) shouldBe null
    }

    // ---------- 互动（FR-MOM-010 / 015，T-P4-04 域层先就绪） ----------

    @Test
    fun `like unlike and comment inherit moment audience with uniqueness guards`() {
        val db = openDb()
        val (moments, interactions) = services(db)
        val author = account(db, "甲")
        val audience = account(db, "乙")
        val outsider = account(db, "丙")
        val moment = publish(
            db, moments, author,
            audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(audience)),
        )

        // 非受众互动 → OCH-3002（可见性继承原动态受众，404 不暴露存在性）
        shouldThrow<MomentNotVisibleException> {
            db.transaction { connection ->
                interactions.like(connection, moment.momentId, outsider, Source.APP, null)
            }
        }.errorCode shouldBe OchErrorCode.OCH_3002
        shouldThrow<MomentNotVisibleException> {
            db.transaction { connection ->
                interactions.comment(connection, moment.momentId, outsider, "评论", Source.APP, null)
            }
        }.errorCode shouldBe OchErrorCode.OCH_3002

        // 受众点赞成功；重复点赞 OCH-4001（唯一约束）；取消未点赞 OCH-4001
        db.transaction { connection ->
            interactions.like(connection, moment.momentId, audience, Source.APP, null)
        }
        interactions.likedBy(moment.momentId, audience) shouldBe true
        interactions.likeCountFor(moment.momentId) shouldBe 1L
        shouldThrow<MomentConflictException> {
            db.transaction { connection ->
                interactions.like(connection, moment.momentId, audience, Source.APP, null)
            }
        }.errorCode shouldBe OchErrorCode.OCH_4001

        // 受众评论成功；空评论 OCH-1007
        val comment = db.transaction { connection ->
            interactions.comment(connection, moment.momentId, audience, "好文", Source.APP, null)
        }
        comment.status shouldBe "active"
        shouldThrow<MomentFieldException> {
            db.transaction { connection ->
                interactions.comment(connection, moment.momentId, audience, " ", Source.APP, null)
            }
        }.errorCode shouldBe OchErrorCode.OCH_1007

        // 评论删除仅限评论作者（OCH-3001）；删除后行保留 status='deleted'
        shouldThrow<MomentAccessException> {
            db.transaction { connection ->
                interactions.deleteOwnComment(connection, comment.commentId, author, Source.APP, null)
            }
        }.errorCode shouldBe OchErrorCode.OCH_3001
        db.transaction { connection ->
            interactions.deleteOwnComment(connection, comment.commentId, audience, Source.APP, null)
        }
        interactions.commentById(comment.commentId)!!.status shouldBe "deleted"
        interactions.commentsFor(moment.momentId, 10).size shouldBe 0

        // 取消点赞成功；再取消 OCH-4001
        db.transaction { connection ->
            interactions.unlike(connection, moment.momentId, audience, Source.APP, null)
        }
        interactions.likeCountFor(moment.momentId) shouldBe 0L
        shouldThrow<MomentConflictException> {
            db.transaction { connection ->
                interactions.unlike(connection, moment.momentId, audience, Source.APP, null)
            }
        }.errorCode shouldBe OchErrorCode.OCH_4001
    }

    @Test
    fun `audience change events fire and author mutations reject non authors`() {
        val db = openDb()
        val (moments, _) = services(db)
        val author = account(db, "甲")
        val other = account(db, "乙")
        val target = account(db, "丙")
        val moment = publish(db, moments, author, audience = MomentAudienceSpec(MomentAudienceScope.SELF_ONLY))

        // 非作者修改受众 → OCH-3001（FR-MOM-007 不冒用对方身份修改）
        shouldThrow<MomentAccessException> {
            db.transaction { connection ->
                moments.updateAudience(
                    connection = connection,
                    momentId = moment.momentId,
                    byAccountId = other,
                    audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
                    source = Source.APP,
                    credentialId = null,
                )
            }
        }.errorCode shouldBe OchErrorCode.OCH_3001

        // 作者修改受众 → moment.audience_changed 一次，接收面为新可见全集
        db.transaction { connection ->
            moments.updateAudience(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(target)),
                source = Source.APP,
                credentialId = null,
            )
        }
        eventRecipients(db, "moment.audience_changed", moment.momentId) shouldBe
            listOf(author, target).sorted()
    }
}
