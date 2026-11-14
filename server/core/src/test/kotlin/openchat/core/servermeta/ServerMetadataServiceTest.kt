package openchat.core.servermeta

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.nio.file.Files
import java.nio.file.Path

/**
 * 服务器元信息领域服务测试（T-P1-07 / FG-01 / CT-01 / 规格 10.5、10.6 / AC-38）。
 *
 * 判据：稳定身份只来自 M001（不来自域名或中继地址，H13）；联邦恒未启用且可机读（AC-38 / H12）；
 * 注册政策 / 媒体限制 / 适配器 / 中继端点由配置显式提供，未配置项省略不填假值；
 * 身份未初始化或已退役为平台级错误 OCH-7005（守卫失效用例）。
 */
class ServerMetadataServiceTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()

    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val testFingerprint = "aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899"

    private val fullSettings = ServerMetadataSettings(
        baseUrl = "https://home.example.internal",
        displayName = "星语自建实例",
        serverVersion = "0.1.0",
        contractVersion = "0.1.0",
        federationNoticeEnabled = true,
        selfRegistrationEnabled = true,
        registrationMethod = "invite_code",
        registrationDailyQuota = 5L,
        mediaMaxFileBytes = 20L * 1024 * 1024,
        mediaMaxVoiceSeconds = 60L,
        storageBytesPerAccount = 512L * 1024 * 1024,
        transcribeAdapter = null,
        pushAdapter = null,
        relayType = null,
        relayUrl = null,
    )

    private fun openDb(seedIdentity: Boolean = true): ServerMetadataService {
        val dir = Path.of("build", "test-data", "servermeta-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        if (seedIdentity) seedIdentity(db, status = "active")
        return ServerMetadataService(db, fullSettings)
    }

    private fun seedIdentity(db: SqliteDatabase, status: String) {
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', ?, ?, ?, ?)",
        ).use { statement ->
            val now = UtcClock.now()
            statement.setString(1, testServerId)
            statement.setString(2, testFingerprint)
            statement.setString(3, status)
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }

    @AfterEach
    fun cleanup() {
        // 先关库再删目录（Windows 下 WAL 文件被打开时不可删除，与其他域测试同口径）
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { ServerMetaTestDirs.delete(it) }
        roots.clear()
    }

    @Test
    fun `metadata exposes stable identity federation disabled and config-provided capabilities`() {
        val service = openDb()
        val meta = service.metadata()

        meta.serverId shouldBe testServerId
        meta.certFingerprint shouldBe testFingerprint
        meta.baseUrl shouldBe fullSettings.baseUrl
        meta.displayName shouldBe fullSettings.displayName
        meta.serverVersion shouldBe "0.1.0"
        meta.contractVersion shouldBe "0.1.0"

        // AC-38 / H12：联邦未启用，机读字段
        meta.federation.enabled shouldBe false
        meta.federation.disabledNoticeEnabled shouldBe true

        // 注册政策（CFG-25 / 26 / 27）
        meta.registration.selfEnabled shouldBe true
        meta.registration.method shouldBe "invite_code"
        meta.registration.dailyQuotaPerSource shouldBe 5L

        // 媒体限制（CFG-11 / 12 / 32）
        meta.media.maxFileBytes shouldBe 20L * 1024 * 1024
        meta.media.maxVoiceSeconds shouldBe 60L
        meta.media.storageBytesPerAccount shouldBe 512L * 1024 * 1024

        // 未配置的适配器与中继：字段省略，不填假值
        meta.transcription.shouldBeNull()
        meta.push.shouldBeNull()
        meta.relay.shouldBeNull()
    }

    @Test
    fun `disabled self registration omits method and quota`() {
        val service = openDb()
        val disabled = fullSettings.copy(
            selfRegistrationEnabled = false,
            registrationMethod = null,
            registrationDailyQuota = null,
        )
        val meta = ServerMetadataService(
            serviceFieldDb(service),
            disabled,
        ).metadata()
        meta.registration.selfEnabled shouldBe false
        meta.registration.method.shouldBeNull()
        meta.registration.dailyQuotaPerSource.shouldBeNull()
    }

    @Test
    fun `relay endpoint requires paired type and url from configuration`() {
        val service = openDb()
        val withRelay = fullSettings.copy(relayType = "official_public", relayUrl = "wss://relay.example.internal")
        val meta = ServerMetadataService(serviceFieldDb(service), withRelay).metadata()
        val relay = requireNotNull(meta.relay)
        relay.relayType shouldBe "official_public"
        relay.url shouldBe "wss://relay.example.internal"
    }

    // ---------- 守卫失效：身份缺失 / 退役 → OCH-7005 平台错误，不降级 ----------

    @Test
    fun `missing or retired identity is a platform error OCH-7005`() {
        val noIdentity = openDb(seedIdentity = false)
        val failure = shouldThrow<ServerIdentityUnavailableException> { noIdentity.metadata() }
        failure.errorCode.code shouldBe "OCH-7005"

        val retiredDb = openDb()
        serviceFieldDb(retiredDb).connection.prepareStatement(
            "UPDATE server_identity SET status = 'retired' WHERE id = 1",
        ).use { it.executeUpdate() }
        shouldThrow<ServerIdentityUnavailableException> { retiredDb.metadata() }
    }

    @Test
    fun `identity comes from M001 row not from configuration`() {
        val service = openDb()
        // 基础地址 / 显示名是连接别名；身份字段只来自 M001（H13）
        val meta = service.metadata()
        meta.serverId shouldBeEqual testServerId
        meta.certFingerprint shouldBeEqual testFingerprint
    }

    private fun serviceFieldDb(service: ServerMetadataService): SqliteDatabase {
        val field = ServerMetadataService::class.java.getDeclaredField("db")
        field.isAccessible = true
        return field.get(service) as SqliteDatabase
    }
}

/** 与 core 其他测试相同口径：只允许清理 build/test-data 之下的目录。 */
private object ServerMetaTestDirs {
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
