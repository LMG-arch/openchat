package openchat.server.android.identity

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class ServerIdentityStoreTest {

    private fun tempDir() = Files.createTempDirectory("openchat-identity").toFile()

    @Test
    fun `identity is created once and stays stable across restarts`() {
        val directory = tempDir()
        val first = ServerIdentityStore(directory).loadOrCreate()
        val second = ServerIdentityStore(directory).loadOrCreate()

        second.serverId shouldBe first.serverId
        second.certFingerprint shouldBe first.certFingerprint
        UUID.fromString(first.serverId).version() shouldBe 7
        first.certFingerprint shouldMatch Regex("[0-9a-f]{64}")
    }

    @Test
    fun `private key, public key and server id are all persisted`() {
        val directory = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        val names = directory.list()?.toSet().orEmpty()
        names.contains("identity-ec-private.pk8") shouldBe true
        names.contains("identity-public.x509") shouldBe true
        names.contains("server_id.txt") shouldBe true
    }

    @Test
    fun `two installations do not share an identity`() {
        val a = ServerIdentityStore(tempDir()).loadOrCreate()
        val b = ServerIdentityStore(tempDir()).loadOrCreate()
        a.serverId shouldNotBe b.serverId
        a.certFingerprint shouldNotBe b.certFingerprint
    }

    @Test
    fun `missing private key fails closed instead of minting a new identity`() {
        val directory = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        val serverIdBefore = File(directory, "server_id.txt").readBytes()
        val publicKeyBefore = File(directory, "identity-public.x509").readBytes()
        File(directory, "identity-ec-private.pk8").delete() shouldBe true

        assertThrows<IdentityStoreException> { ServerIdentityStore(directory).loadOrCreate() }

        File(directory, "identity-ec-private.pk8").exists() shouldBe false
        File(directory, "server_id.txt").readBytes() shouldBe serverIdBefore
        File(directory, "identity-public.x509").readBytes() shouldBe publicKeyBefore
        directory.list()?.size shouldBe 2
    }

    @Test
    fun `blank server id fails closed and leaves every file untouched`() {
        val directory = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        File(directory, "server_id.txt").writeText("")
        val before = snapshot(directory)

        assertThrows<IdentityStoreException> { ServerIdentityStore(directory).loadOrCreate() }

        snapshot(directory) shouldBe before
        directory.list()?.size shouldBe 3
    }

    @Test
    fun `missing public key fails closed and leaves every file untouched`() {
        val directory = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        val serverIdBefore = File(directory, "server_id.txt").readBytes()
        val privateKeyBefore = File(directory, "identity-ec-private.pk8").readBytes()
        File(directory, "identity-public.x509").delete() shouldBe true

        assertThrows<IdentityStoreException> { ServerIdentityStore(directory).loadOrCreate() }

        File(directory, "identity-public.x509").exists() shouldBe false
        File(directory, "server_id.txt").readBytes() shouldBe serverIdBefore
        File(directory, "identity-ec-private.pk8").readBytes() shouldBe privateKeyBefore
        directory.list()?.size shouldBe 2
    }

    @Test
    fun `non-uuid server id text fails closed and leaves every file untouched`() {
        val directory = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        File(directory, "server_id.txt").writeText("手机服务器")
        val before = snapshot(directory)

        assertThrows<IdentityStoreException> { ServerIdentityStore(directory).loadOrCreate() }

        snapshot(directory) shouldBe before
    }

    @Test
    fun `non-v7 uuid server id fails closed and leaves every file untouched`() {
        val directory = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        // A readable UUID that is not version 7 (v4 here) must not be published as the
        // stable server id; the immutable-id rule requires v7 (D-A-457).
        File(directory, "server_id.txt").writeText("f47ac10b-58cc-4372-a567-0e02b2c3d479")
        val before = snapshot(directory)

        assertThrows<IdentityStoreException> { ServerIdentityStore(directory).loadOrCreate() }

        snapshot(directory) shouldBe before
    }

    @Test
    fun `corrupt public key bytes fail closed and leave every file untouched`() {
        val directory = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        // Readable but not a parseable EC key: the store must not publish a fingerprint
        // derived from garbage as if the identity were intact (D-A-458).
        File(directory, "identity-public.x509").writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        val before = snapshot(directory)

        assertThrows<IdentityStoreException> { ServerIdentityStore(directory).loadOrCreate() }

        snapshot(directory) shouldBe before
        directory.list()?.size shouldBe 3
    }

    @Test
    fun `public key from another install fails closed instead of rotating the fingerprint`() {
        val directory = tempDir()
        val foreign = tempDir()
        ServerIdentityStore(directory).loadOrCreate()
        ServerIdentityStore(foreign).loadOrCreate()
        // A well-formed public key that does not match this install's private key would
        // change the published fingerprint, silently rotating the trust root (D-A-458).
        File(directory, "identity-public.x509")
            .writeBytes(File(foreign, "identity-public.x509").readBytes())
        val before = snapshot(directory)

        assertThrows<IdentityStoreException> { ServerIdentityStore(directory).loadOrCreate() }

        snapshot(directory) shouldBe before
    }

    private fun snapshot(directory: File): Map<String, List<Byte>> =
        directory.listFiles().orEmpty().associate { it.name to it.readBytes().toList() }

    @Test
    fun `failed first install rolls back partial identity and can be retried`() {
        val directory = tempDir()
        // A directory where writeAtomically() wants to place "server_id.txt.tmp" makes the
        // third write fail with an IOException after the key pair was already written.
        File(directory, "server_id.txt.tmp").mkdirs() shouldBe true

        assertThrows<IOException> { ServerIdentityStore(directory).loadOrCreate() }

        // The already-written key files must not survive as a partial identity, otherwise
        // every later start fails closed as "identity incomplete" even after the disk is free.
        directory.list()?.toList().orEmpty() shouldBe emptyList()

        val identity = ServerIdentityStore(directory).loadOrCreate()
        UUID.fromString(identity.serverId).version() shouldBe 7
        directory.list()?.toSet() shouldBe setOf(
            "identity-ec-private.pk8",
            "identity-public.x509",
            "server_id.txt",
        )
    }

    @Test
    fun `server id helper produces uuid version 7 and rfc variant`() {
        val id = ServerIdentityStore.newServerId(1_700_000_000_000)
        val uuid = UUID.fromString(id)
        uuid.version() shouldBe 7
        uuid.variant() shouldBe 2
    }

    @Test
    fun `fingerprint is a sha-256 hex digest`() {
        ServerIdentityStore.fingerprint(byteArrayOf(1, 2, 3)) shouldMatch Regex("[0-9a-f]{64}")
    }
}
