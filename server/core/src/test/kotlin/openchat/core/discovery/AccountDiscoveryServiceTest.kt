package openchat.core.discovery

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
 * 发现领域服务测试（T-P1-06 / FR-CON-001 / 004 / 005 / FR-CON-014 / 10.6 / AC-38）。
 *
 * 判据：四种发现方式同一解析出口（FR-CON-005）；只精确解析不枚举不模糊匹配（FR-CON-004）；
 * 二维码 / 邀请码 / 链接编码服务器来源与账号 ID（10.6）；他服标识 OCH-3003（AC-38 / H12）；
 * 载荷字段集白名单——不含任何口令字段（DoD：二维码不含长期管理员密码）；
 * 注销中 / 已注销账号不可发现。
 */
class AccountDiscoveryServiceTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0

    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val testFingerprint = "aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899"
    private val testBaseUrl = "https://home.example.internal"
    private val foreignServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2cffff"

    private fun openDb(): AccountDiscoveryService {
        val dir = Path.of("build", "test-data", "discovery-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        dbs.add(db)
        // M001 server_identity 只建表，身份行由启动任务播种（T-P1-07）；领域测试显式播种
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', ?, 'active', ?, ?)",
        ).use { statement ->
            val now = UtcClock.now()
            statement.setString(1, testServerId)
            statement.setString(2, testFingerprint)
            statement.setString(3, now)
            statement.setString(4, now)
            statement.executeUpdate()
        }
        return AccountDiscoveryService(db, testBaseUrl)
    }

    @AfterEach
    fun cleanup() {
        // 先关库再删目录（Windows 下 WAL 文件被打开时不可删除，与关系域测试同口径）
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { DiscoveryTestDirs.delete(it) }
        roots.clear()
    }

    private fun account(service: AccountDiscoveryService, type: ActorType, displayName: String): String {
        seq += 1
        return AccountService(serviceDb(service))
            .create(type, openchat.core.account.RegisterChannel.HUMAN, displayName, source = "app")
            .accountId
    }

    private fun serviceDb(service: AccountDiscoveryService): SqliteDatabase = serviceField(service)

    private fun serviceField(service: AccountDiscoveryService): SqliteDatabase {
        val field = AccountDiscoveryService::class.java.getDeclaredField("db")
        field.isAccessible = true
        return field.get(service) as SqliteDatabase
    }

    // ---------- FR-CON-001 / 005：精确 ID 搜索返回公开展示信息 ----------

    @Test
    fun `exact id search returns profile with actor type and no fuzzy or enumeration`() {
        val service = openDb()
        val target = account(service, ActorType.AI, "小星的助手")
        AccountService(serviceDb(service)).let { accounts ->
            // 签名与头像供展示（FR-CON-001）；这里只验证服务读取路径
        }

        val found = service.searchByExactId(target)
        found.accountId shouldBe target
        found.actorTypeWire shouldBe "ai"
        found.displayName shouldBe "小星的助手"

        // 未找到：明确拒绝，不返回近似结果（FR-CON-004 守卫失效用例）
        shouldThrow<AccountNotDiscoverableException> {
            service.searchByExactId("01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e")
        }
        // 非精确形态（携带通配符 / 前缀）：UUID 校验不过同样拒绝，绝不模糊匹配
        shouldThrow<AccountNotDiscoverableException> {
            service.searchByExactId(target.dropLast(2))
        }
    }

    // ---------- FR-CON-005：二维码 / 邀请码 / 邀请链接三表示同源 ----------

    @Test
    fun `invite material round trips through qr code and link representations`() {
        val service = openDb()
        val target = account(service, ActorType.HUMAN, "真人乙")

        val issued = service.mintInvite(target)
        // 三种表示解析到同一账号（FR-CON-005）
        service.resolveQrContent(issued.qrContent).accountId shouldBe target
        service.resolveInvite(issued.inviteCode).accountId shouldBe target
        service.resolveInvite(issued.inviteLink).accountId shouldBe target
        issued.inviteLink shouldContain "$testBaseUrl/invite/"
        // 编码逐字节可复现
        InviteMaterialCodec.encode(issued.payload) shouldBeEqual issued.qrContent

        // 载荷编码服务器来源与账号 ID（10.6）：server_id / cert_fingerprint / account_id 在场
        issued.qrContent shouldContain "\"server_id\":\"$testServerId\""
        issued.qrContent shouldContain "\"cert_fingerprint\":\"$testFingerprint\""
        issued.qrContent shouldContain "\"account_id\":\"$target\""
    }

    // ---------- DoD：二维码不含长期管理员密码（字段集白名单结构性保证） ----------

    @Test
    fun `qr payload carries only whitelisted fields and decoder rejects any superset`() {
        val service = openDb()
        val target = account(service, ActorType.HUMAN, "真人丙")
        val issued = service.mintInvite(target)

        // 白名单键集恰为五个；解析器拒绝任何超集（携带口令 / 密钥 / token 的材料不可构造）
        val expectedKeys = setOf("type", "server_id", "account_id", "cert_fingerprint", "base_url")
        val decoded = InviteMaterialCodec.decode(issued.qrContent)
        decoded shouldBeEqual issued.payload
        // 未知字段（模拟携带口令的伪造材料）必须被拒绝
        val smuggled = issued.qrContent
            .replace("{\"type\":", "{\"admin_password\":\"hunter2\",\"type\":")
        shouldThrow<InviteMaterialFormatException> { InviteMaterialCodec.decode(smuggled) }
        // 缺字段同样拒绝
        val missing = issued.qrContent.replace(",\"cert_fingerprint\":\"$testFingerprint\"", "")
        shouldThrow<InviteMaterialFormatException> { InviteMaterialCodec.decode(missing) }
        // type 不符拒绝
        val wrongType = issued.qrContent.replace("\"type\":\"account_invite\"", "\"type\":\"admin_console\"")
        shouldThrow<InviteMaterialFormatException> { InviteMaterialCodec.decode(wrongType) }
        // 非 JSON 拒绝
        shouldThrow<InviteMaterialFormatException> { InviteMaterialCodec.decode("not-json") }
        shouldThrow<InviteMaterialFormatException> { InviteMaterialCodec.decodeCode("!!!not-base64!!!") }
        shouldThrow<InviteMaterialFormatException> {
            InviteMaterialCodec.decodeLinkOrCode("$testBaseUrl/invite/?evil=1")
        }
    }

    // ---------- AC-38 / FR-CON-014：他服标识返回跨服不支持 ----------

    @Test
    fun `foreign server and fingerprint are refused with OCH-3003 and never matched locally`() {
        val service = openDb()
        val target = account(service, ActorType.HUMAN, "真人丁")

        // 伪造他服载荷（server_id 指向其他服务器）
        val foreignPayload = AccountInvitePayload(
            type = AccountInvitePayload.TYPE_ACCOUNT_INVITE,
            serverId = foreignServerId,
            accountId = target,
            certFingerprint = testFingerprint,
            baseUrl = "https://other.example.internal",
        )
        val foreignCode = InviteMaterialCodec.encodeCode(foreignPayload)
        val failure = shouldThrow<DiscoveryCrossServerNotSupportedException> {
            service.resolveInvite(foreignCode)
        }
        failure.errorCode.code shouldBe "OCH-3003"
        shouldThrow<DiscoveryCrossServerNotSupportedException> {
            service.resolveQrContent(InviteMaterialCodec.encode(foreignPayload))
        }

        // 证书指纹不匹配（他服身份）：同样 OCH-3003，不降级本地解析
        val wrongFingerprint = foreignPayload.copy(
            serverId = testServerId,
            certFingerprint = "00" + testFingerprint.drop(2),
        )
        shouldThrow<DiscoveryCrossServerNotSupportedException> {
            service.resolveInvite(InviteMaterialCodec.encodeCode(wrongFingerprint))
        }

        // 携带他服标识的账号 ID（关系域 AccountRef 同口径）：OCH-3003
        shouldThrow<openchat.core.relation.CrossServerNotSupportedException> {
            service.searchByExactId("$target@$foreignServerId")
        }
        // 携带本实例服务器标识：正常受理
        service.searchByExactId("$target@$testServerId").accountId shouldBe target
    }

    // ---------- 注销中 / 已注销账号不可发现 ----------

    @Test
    fun `inactive accounts are not discoverable and cannot mint invites`() {
        val service = openDb()
        val target = account(service, ActorType.AI, "待注销的助手")
        val issued = service.mintInvite(target)
        service.resolveInvite(issued.inviteCode).accountId shouldBe target

        AccountService(serviceDb(service)).setStatus(target, AccountStatus.DEACTIVATING)
        shouldThrow<AccountNotDiscoverableException> { service.searchByExactId(target) }
        shouldThrow<AccountNotDiscoverableException> { service.resolveInvite(issued.inviteCode) }
        shouldThrow<AccountNotDiscoverableException> { service.mintInvite(target) }
    }
}

/** 与 core 其他测试相同口径：只允许清理 build/test-data 之下的目录。 */
private object DiscoveryTestDirs {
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
