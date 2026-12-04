package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64

/**
 * 服务器身份引导测试（T-P1-07 / CFG-03 / CFG-04 / M001）：
 * 首次启动播种 UUID v7 身份行并自签证书指纹；重启幂等不换身份；密钥文件缺失启动失败（规格 I.5）。
 */
class ServerIdentityBootstrapTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "identity-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        return db
    }

    private fun writeKeyFile(): Path {
        val file = Path.of("build", "test-data", "identity-key-${System.nanoTime()}.pem").toAbsolutePath()
        Files.createDirectories(file.parent)
        Files.writeString(file, IdentityCert.generateKeyPem())
        roots.add(file)
        return file
    }

    @AfterEach
    fun cleanup() {
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { ServerJvmTestDirs.delete(it) }
        roots.clear()
    }

    @Test
    fun `first start seeds identity row with uuidv7 id and cert fingerprint`() {
        val db = openDb()
        val keyFile = writeKeyFile()

        val identity = ServerIdentityBootstrap.ensure(db, keyFile.toString())
        identity.createdNow shouldBe true
        identity.serverId shouldMatch
            "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"
        identity.certFingerprint shouldMatch "[0-9a-f]{64}"

        db.connection.prepareStatement(
            "SELECT server_id, cert_fingerprint, status FROM server_identity WHERE id = 1",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getString(1) shouldBe identity.serverId
                rs.getString(2) shouldBe identity.certFingerprint
                rs.getString(3) shouldBe "active"
            }
        }
    }

    @Test
    fun `restart is idempotent and keeps the same identity`() {
        val db = openDb()
        val keyFile = writeKeyFile()
        val first = ServerIdentityBootstrap.ensure(db, keyFile.toString())
        val second = ServerIdentityBootstrap.ensure(db, keyFile.toString())
        second.createdNow shouldBe false
        second.serverId shouldBe first.serverId
        second.certFingerprint shouldBe first.certFingerprint
    }

    // ---------- 守卫失效：密钥文件缺失必须启动失败（规格 I.5） ----------

    @Test
    fun `missing identity key file fails startup`() {
        val db = openDb()
        shouldThrow<ConfigValidationException> {
            ServerIdentityBootstrap.ensure(db, "build/test-data/definitely-missing-${System.nanoTime()}.pem")
        }
        db.connection.prepareStatement("SELECT COUNT(*) FROM server_identity").use { statement ->
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1) shouldBe 0 // 不留半截身份行
            }
        }
    }

    @Test
    fun `rsa or corrupt identity key fails startup with config validation naming ec p256`() {
        val db = openDb()
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val encoded = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte()))
            .encodeToString(kpg.generateKeyPair().private.encoded)
        val pem = "-----BEGIN " + "PRIVATE KEY-----\n" + encoded + "\n-----END " + "PRIVATE KEY-----\n"
        val rsaKeyFile = Path.of("build", "test-data", "rsa-identity-${System.nanoTime()}.pem").toAbsolutePath()
        Files.createDirectories(rsaKeyFile.parent)
        Files.writeString(rsaKeyFile, pem)
        roots.add(rsaKeyFile)

        val rsaFailure = shouldThrow<ConfigValidationException> {
            ServerIdentityBootstrap.ensure(db, rsaKeyFile.toString())
        }
        rsaFailure.message shouldContain "OCH_SERVER_IDENTITY_KEY_PATH"
        rsaFailure.message shouldContain "EC P-256"

        val corruptKeyFile = Path.of("build", "test-data", "corrupt-identity-${System.nanoTime()}.pem").toAbsolutePath()
        Files.writeString(corruptKeyFile, "not-a-valid-pem-content!!!")
        roots.add(corruptKeyFile)
        val corruptFailure = shouldThrow<ConfigValidationException> {
            ServerIdentityBootstrap.ensure(db, corruptKeyFile.toString())
        }
        corruptFailure.message shouldContain "OCH_SERVER_IDENTITY_KEY_PATH"
        corruptFailure.message shouldContain "EC P-256"

        db.connection.prepareStatement("SELECT COUNT(*) FROM server_identity").use { statement ->
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1) shouldBe 0
            }
        }
    }
}

/** 与 core 测试相同口径：只允许清理 build/test-data 之下的目录。 */
object ServerJvmTestDirs {
    fun delete(path: Path) {
        val base = Path.of("build", "test-data").toAbsolutePath().normalize()
        val normalized = path.toAbsolutePath().normalize()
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
