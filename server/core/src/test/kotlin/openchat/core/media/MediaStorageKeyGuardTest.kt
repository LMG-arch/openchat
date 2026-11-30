package openchat.core.media

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.contracts.model.Source
import openchat.core.account.AccountDeletionService
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * 受控存储键边界判据（D-A-428）：库内 `storage_key` 是恢复包里可被外部控制的数据，
 * 任何拼入 `mediaDir.resolve(...)` 的读 / 写 / 删动作都必须拒绝越出受控媒体目录的键。
 */
class MediaStorageKeyGuardTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T08:00:00.000Z"
    private val limits = MediaServiceLimits(
        maxFileBytes = 65536,
        maxVoiceSeconds = 2,
        storageBytesPerAccount = 131072,
    )

    private fun openDb(): Pair<SqliteDatabase, Path> {
        val dir = Path.of("build", "test-data", "media-key-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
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
        return db to dir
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

    private fun account(db: SqliteDatabase): String {
        seq += 1
        return AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号$seq").accountId
    }

    /** 最小合法 PNG（与 MediaServiceTest 同构，33 字节）。 */
    private fun pngBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                0x00, 0x00, 0x00, 0x01,
                0x00, 0x00, 0x00, 0x01,
                0x08, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            ),
        )
        return out.toByteArray()
    }

    private fun request(db: SqliteDatabase, media: MediaService, owner: String, size: Long): MediaAsset =
        media.requestUpload(
            connection = db.connection,
            ownerAccountId = owner,
            mediaType = "image",
            format = "png",
            byteSize = size,
            width = 1,
            height = 1,
            durationMs = null,
            source = Source.APP,
            credentialId = null,
            now = t0,
        )

    private fun tamperKey(db: SqliteDatabase, mediaId: String, key: String) {
        db.connection.prepareStatement("UPDATE media_asset SET storage_key = ? WHERE media_id = ?").use {
            it.setString(1, key)
            it.setString(2, mediaId)
            it.executeUpdate()
        }
    }

    @Test
    fun `pure guard accepts originals keys and rejects traversal absolute and odd forms`() {
        MediaStorageKey.problem("originals/01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000").shouldBeNull()
        MediaStorageKey.problem("originals/m1").shouldBeNull()

        MediaStorageKey.problem("../outside.bin").shouldNotBeNull()
        MediaStorageKey.problem("originals/../outside.bin").shouldNotBeNull()
        MediaStorageKey.problem("originals/a/../../b").shouldNotBeNull()
        MediaStorageKey.problem("/etc/passwd").shouldNotBeNull()
        MediaStorageKey.problem("C:\\evil").shouldNotBeNull()
        MediaStorageKey.problem("originals\\evil").shouldNotBeNull()
        MediaStorageKey.problem("originals//a").shouldNotBeNull()
        MediaStorageKey.problem("originals/").shouldNotBeNull()
        MediaStorageKey.problem("other/a").shouldNotBeNull()
        MediaStorageKey.problem("").shouldNotBeNull()
        MediaStorageKey.problem("   ").shouldNotBeNull()
        MediaStorageKey.problem("originals/" + "a".repeat(600)).shouldNotBeNull()
        MediaStorageKey.problem("originals/a\u0000b").shouldNotBeNull()
        MediaStorageKey.problem("originals/C:stream").shouldNotBeNull()
    }

    @Test
    fun `resolveWithin keeps normal keys inside and rejects escapes`() {
        val base = Path.of("build", "test-data", "key-resolve-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(base)
        try {
            MediaStorageKey.resolveWithin(base, "originals/abc").let {
                it.startsWith(base.toAbsolutePath().normalize()) shouldBe true
                it.fileName.toString() shouldBe "abc"
            }
            shouldThrow<IllegalStateException> {
                MediaStorageKey.resolveWithin(base, "../outside.bin")
            }.message.shouldContain("受控存储键不安全")
            shouldThrow<IllegalStateException> {
                MediaStorageKey.resolveWithin(base, "/etc/passwd")
            }.message.shouldContain("受控存储键不安全")
        } finally {
            Files.walk(base).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @Test
    fun `readContent refuses a tampered storage key instead of reading outside media dir`() {
        val (db, dir) = openDb()
        val media = MediaService(db = db, mediaDir = dir.resolve("media"), limits = limits)
        val owner = account(db)
        val content = pngBytes()
        val asset = request(db, media, owner, content.size.toLong())
        media.completeUpload(db.connection, asset.mediaId, owner, content, Source.APP, null, t0)

        val outside = dir.resolve("outside")
        Files.write(outside, "SECRET-OUTSIDE".toByteArray())
        // 库 schema 的 CHECK 已拦截 `..` / 前导 `/` / 反斜杠；攻击者恢复自造库时尚可携带
        // 盘符绝对路径（不含上述形态），这正是守卫必须独立兜底的残余面。
        tamperKey(db, asset.mediaId, outside.toAbsolutePath().toString().replace('\\', '/'))

        shouldThrow<IllegalStateException> {
            media.readContent(asset.mediaId, owner)
        }.message.shouldContain("受控存储键不安全")
        Files.readAllBytes(outside).decodeToString() shouldBe "SECRET-OUTSIDE"
    }

    @Test
    fun `completeUpload refuses a tampered storage key instead of writing outside media dir`() {
        val (db, dir) = openDb()
        val media = MediaService(db = db, mediaDir = dir.resolve("media"), limits = limits)
        val owner = account(db)
        val content = pngBytes()
        val asset = request(db, media, owner, content.size.toLong())

        val outside = dir.resolve("outside")
        Files.write(outside, "KEEP".toByteArray())
        // 库 schema 的 CHECK 已拦截 `..` / 前导 `/` / 反斜杠；攻击者恢复自造库时尚可携带
        // 盘符绝对路径（不含上述形态），这正是守卫必须独立兜底的残余面。
        tamperKey(db, asset.mediaId, outside.toAbsolutePath().toString().replace('\\', '/'))

        shouldThrow<IllegalStateException> {
            media.completeUpload(db.connection, asset.mediaId, owner, content, Source.APP, null, t0)
        }.message.shouldContain("受控存储键不安全")
        Files.readAllBytes(outside).decodeToString() shouldBe "KEEP"
    }

    @Test
    fun `account deletion skips tampered keys and still removes normal media files`() {
        val (db, dir) = openDb()
        val mediaDir = db.dataRoot.mediaDir
        Files.createDirectories(mediaDir.resolve("originals"))
        val safe = mediaDir.resolve("originals/safe.bin")
        Files.write(safe, "safe".toByteArray())
        val outside = dir.resolve("outside")
        Files.write(outside, "KEEP".toByteArray())

        AccountDeletionService(db, 86400).deleteMediaFiles(
            listOf(
                "originals/safe.bin",
                "../outside.bin",
                "originals/../../outside.bin",
                outside.toAbsolutePath().toString().replace('\\', '/'),
            ),
        )

        Files.exists(safe) shouldBe false
        Files.readAllBytes(outside).decodeToString() shouldBe "KEEP"
    }
}
