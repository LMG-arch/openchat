package openchat.core.moment

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.media.MediaAccessDeniedException
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.relation.RelationRequestService
import openchat.core.relation.RelationService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 动态受众鉴权中间件测试（T-P4-03 / H18 / AC-06 / FR-MOM-013 / 014 / 014A）。
 *
 * 判据锚点：
 * - [MomentService.requireViewable] 是详情 / 互动单资源读取的统一守卫入口：不可见 /
 *   不存在 / 已删除同形 OCH-3002 异常（读路径映射 404 不暴露存在性）；
 * - [MomentService.canViewMedia] 动态图片受众派生授权（媒体面）：判定复用 canView
 *   （最新快照 + 关系实时，无缓存）——受众修改 / 关系解除 / 动态删除后立即失效（H18 /
 *   FR-MOM-014A 结构性保证）；
 * - [MediaService] 读守卫接线后受众成员可读动态图片元数据；未接线且媒体被动态引用
 *   属装配错误显式失败，不静默降级为拒绝；无动态引用的派生拒绝语义不变（消息引用 /
 *   所有者路径不受影响）。
 */
class MomentAccessGuardTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T10:00:00.000Z"
    private val limits = MomentServiceLimits(maxChars = 2000, maxImages = 9)

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "moment-guard-${System.nanoTime()}").toAbsolutePath()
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

    private fun account(db: SqliteDatabase, name: String): String {
        seq += 1
        return AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "$name$seq").accountId
    }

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

    private fun media(db: SqliteDatabase): MediaService = MediaService(
        db = db,
        mediaDir = Path.of("build", "test-data", "moment-guard-media-${System.nanoTime()}"),
        limits = MediaServiceLimits(65536, 2, 131072),
    )

    private fun publish(
        db: SqliteDatabase,
        moments: MomentService,
        author: String,
        mediaIds: List<String>,
        audience: MomentAudienceSpec,
        content: String = "",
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

    /** 甲—乙建立关系（申请 + 接受，复用 T-P1-05 关系域）。 */
    private fun establish(db: SqliteDatabase, a: String, b: String) {
        val requests = RelationRequestService(db)
        val request = requests.send(a, b, idempotencyKey = "rel-$seq", now = t0)
        requests.accept(request.requestId, b, now = t0)
        seq += 1
    }

    // ---------- requireViewable：单资源读取统一守卫入口 ----------

    @Test
    fun `requireViewable is single guard with same shape exception for all invisibles`() {
        val db = openDb()
        val media = media(db)
        val moments = MomentService(db = db, limits = limits, media = media)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        val outsider = account(db, "丙")
        establish(db, author, contact)

        val moment = publish(
            db, moments, author,
            mediaIds = emptyList(),
            audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
            content = "纯文动态",
        )

        // 作者与受众内账号通过
        moments.requireViewable(author, moment.momentId)
        moments.requireViewable(contact, moment.momentId)

        // 非受众 / 不存在 / 已删除同形 OCH-3002 异常（读路径统一映射 404）
        shouldThrow<MomentNotVisibleException> { moments.requireViewable(outsider, moment.momentId) }
        shouldThrow<MomentNotVisibleException> {
            moments.requireViewable(author, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000")
        }
        db.transaction { connection ->
            moments.delete(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
        }
        shouldThrow<MomentNotVisibleException> { moments.requireViewable(author, moment.momentId) }
    }

    // ---------- canViewMedia：动态图片受众派生授权（媒体面） ----------

    @Test
    fun `canViewMedia derives from moment visibility and revokes immediately on audience change`() {
        val db = openDb()
        val media = media(db)
        val moments = MomentService(db = db, limits = limits, media = media)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        val outsider = account(db, "丙")
        establish(db, author, contact)
        val image = availableImage(db, author)

        val moment = publish(
            db, moments, author,
            mediaIds = listOf(image),
            audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(contact)),
        )

        // 作者 / 指定受众放行；非受众拒绝；未被动态引用的媒体一律拒绝
        moments.canViewMedia(author, image) shouldBe true
        moments.canViewMedia(contact, image) shouldBe true
        moments.canViewMedia(outsider, image) shouldBe false
        moments.canViewMedia(contact, availableImage(db, author)) shouldBe false

        // 受众收窄为仅自己：派生授权立即失效（H18 修改受众重新鉴权 / FR-MOM-014）
        db.transaction { connection ->
            moments.updateAudience(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                audience = MomentAudienceSpec(MomentAudienceScope.SELF_ONLY),
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
        }
        moments.canViewMedia(contact, image) shouldBe false

        // 受众恢复指定后重新放行
        db.transaction { connection ->
            moments.updateAudience(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(contact)),
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
        }
        moments.canViewMedia(contact, image) shouldBe true

        // 关系解除：all_contacts 范围派生授权立即失效（FR-MOM-014A 结构性保证）
        db.transaction { connection ->
            moments.updateAudience(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                audience = MomentAudienceSpec(MomentAudienceScope.ALL_CONTACTS),
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
        }
        moments.canViewMedia(contact, image) shouldBe true
        RelationService(db).dissolve(contact, author, now = t0)
        moments.canViewMedia(contact, image) shouldBe false

        // 动态删除：派生授权随之失效（active 行才承载可见性）
        db.transaction { connection ->
            moments.updateAudience(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(contact)),
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
        }
        moments.canViewMedia(contact, image) shouldBe true
        db.transaction { connection ->
            moments.delete(
                connection = connection,
                momentId = moment.momentId,
                byAccountId = author,
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
        }
        moments.canViewMedia(contact, image) shouldBe false
    }

    @Test
    fun `canViewMedia grants when any referencing moment is visible`() {
        val db = openDb()
        val media = media(db)
        val moments = MomentService(db = db, limits = limits, media = media)
        val author = account(db, "甲")
        val viewer = account(db, "乙")
        val image = availableImage(db, author)

        // 同一媒体被两条动态引用：隐藏（self_only）+ 可见（指定乙）——任一可见即放行
        publish(
            db, moments, author,
            mediaIds = listOf(image),
            audience = MomentAudienceSpec(MomentAudienceScope.SELF_ONLY),
        )
        publish(
            db, moments, author,
            mediaIds = listOf(image),
            audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(viewer)),
        )
        moments.canViewMedia(viewer, image) shouldBe true

        // 仅剩隐藏动态引用时拒绝（定位指定乙可见的那条并删除）
        val visibleId = db.connection.prepareStatement(
            "SELECT mm.moment_id FROM moment_media mm " +
                "JOIN moment mo ON mo.moment_id = mm.moment_id " +
                "WHERE mm.media_id = ? AND mo.audience_scope = 'specified'",
        ).use { statement ->
            statement.setString(1, image)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getString(1)
            }
        }
        db.transaction { connection ->
            moments.delete(
                connection = connection,
                momentId = visibleId,
                byAccountId = author,
                source = Source.APP,
                credentialId = null,
                now = t0,
            )
        }
        moments.canViewMedia(viewer, image) shouldBe false
    }

    // ---------- MediaService 读守卫接线（装配回接） ----------

    @Test
    fun `media read guard honors wired moment derivation and fails loud when unwired`() {
        val db = openDb()
        val media = media(db)
        val moments = MomentService(db = db, limits = limits, media = media)
        val author = account(db, "甲")
        val contact = account(db, "乙")
        val outsider = account(db, "丙")
        establish(db, author, contact)
        val image = availableImage(db, author)
        publish(
            db, moments, author,
            mediaIds = listOf(image),
            audience = MomentAudienceSpec(MomentAudienceScope.SPECIFIED, listOf(contact)),
        )

        // 未接线且媒体被动态引用：装配错误显式失败（不静默降级为 OCH-3001 拒绝）
        shouldThrow<IllegalStateException> { media.metadataFor(image, contact) }
        // 未接线且媒体无动态引用：既有拒绝语义不变（无派生面）
        val orphan = availableImage(db, author)
        shouldThrow<MediaAccessDeniedException> { media.metadataFor(orphan, contact) }

        // 回接后：受众成员可读元数据；非受众同形 OCH-3001 拒绝；owner 不经派生
        media.attachMomentVisibility { viewer, mediaId -> moments.canViewMedia(viewer, mediaId) }
        media.metadataFor(image, contact).mediaId shouldBe image
        shouldThrow<MediaAccessDeniedException> { media.metadataFor(image, outsider) }
        media.metadataFor(image, author).mediaId shouldBe image
    }
}
