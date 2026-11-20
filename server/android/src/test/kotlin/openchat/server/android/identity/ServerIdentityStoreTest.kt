package openchat.server.android.identity

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.Test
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
