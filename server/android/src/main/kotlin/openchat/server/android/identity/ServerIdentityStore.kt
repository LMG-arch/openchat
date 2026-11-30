package openchat.server.android.identity

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID

/**
 * Stable phone-server identity (T-P7-03 / spec 10.6).
 *
 * The private key and the server_id live under `filesDir/identity/`, which is a sibling of
 * the single data root (`filesDir/openchat-data`), so restarting the server keeps the same
 * identity while no key material ever lands inside the backup-scanned data root (rule 6).
 */
data class ServerIdentity(
    val serverId: String,
    /** SHA-256 of the X.509-encoded public key, lowercase hex without separators. */
    val certFingerprint: String,
)

/**
 * Raised when identity material exists but is not usable as a whole (D-A-420).
 *
 * A partially present or unreadable identity must never be treated as "no identity": minting
 * a replacement would silently rotate the trust root and invalidate every fingerprint pinned
 * by a peer. The caller decides availability; this store never overwrites on this path.
 */
class IdentityStoreException(message: String) : IllegalStateException(message)

class ServerIdentityStore(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun loadOrCreate(): ServerIdentity {
        val present = identityFileNames.filter { File(directory, it).exists() }
        if (present.isEmpty()) return create()
        if (present.size != identityFileNames.size) {
            val missing = identityFileNames - present.toSet()
            throw IdentityStoreException(
                "手机服务器身份不完整：${directory.absolutePath} 缺少 ${missing.joinToString()}。" +
                    "为避免轮换信任根，拒绝自动重建；确认无可恢复身份后删除该目录再启动。",
            )
        }
        val existing = load()
        if (existing != null) return existing
        throw IdentityStoreException(
            "手机服务器身份不可读或为空：${directory.absolutePath}。" +
                "为避免轮换信任根，拒绝自动重建；确认无可恢复身份后删除该目录再启动。",
        )
    }

    private fun load(): ServerIdentity? {
        val serverId = readText(serverIdFile) ?: return null
        val publicKey = readBytes(publicKeyFile) ?: return null
        val privateKey = readBytes(privateKeyFile) ?: return null
        if (serverId.isBlank() || privateKey.isEmpty() || publicKey.isEmpty()) return null
        // D-A-457: the published stable server id must be a canonical UUID v7. Disk damage or
        // a hand edit can leave readable but non-v7 text; accepting it would publish an id
        // that violates the immutable-id rule while claiming the identity is intact.
        val canonical = serverId.trim()
        if (!isUuidV7(canonical)) return null
        // D-A-458: usable but damaged key material must not be reported as an intact
        // identity. A corrupt public key would silently change the published fingerprint
        // (rotating the trust root peers pinned), and a corrupt or mismatched private key
        // means the identity cannot sign even though the store claimed it was complete.
        if (!isUsableKeyPair(publicKey, privateKey)) return null
        return ServerIdentity(canonical, fingerprint(publicKey))
    }

    private fun create(): ServerIdentity {
        check(directory.exists() || directory.mkdirs()) { "无法创建身份目录: ${directory.absolutePath}" }
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val serverId = newServerId(clock())
        try {
            writeAtomically(privateKeyFile, pair.private.encoded)
            writeAtomically(publicKeyFile, pair.public.encoded)
            writeAtomically(serverIdFile, serverId.toByteArray(Charsets.UTF_8))
        } catch (failure: Throwable) {
            // This path only runs when no identity file existed before (loadOrCreate checks
            // first), so anything named like identity material or its temp sibling was
            // written by this attempt. Leaving a partial set behind would make every later
            // start fail closed ("identity incomplete") even after the disk is freed.
            rollbackPartialIdentity()
            throw failure
        }
        return ServerIdentity(serverId, fingerprint(pair.public.encoded))
    }

    private fun rollbackPartialIdentity() {
        for (name in identityFileNames) {
            File(directory, name).delete()
            File(directory, "$name.tmp").delete()
        }
    }

    private fun readText(file: File): String? =
        runCatching { file.takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()

    private fun readBytes(file: File): ByteArray? =
        runCatching { file.takeIf { it.isFile }?.readBytes() }.getOrNull()

    /** True only for the canonical lowercase textual form of a version-7 UUID (D-A-457). */
    private fun isUuidV7(text: String): Boolean = runCatching {
        val parsed = UUID.fromString(text)
        parsed.version() == 7 && parsed.toString() == text
    }.getOrDefault(false)

    /**
     * True only when both blobs parse as EC keys and actually belong to the same pair (D-A-458).
     * The probe sign/verify round trip rejects a valid public key copied from another install,
     * which parsing alone cannot detect.
     */
    private fun isUsableKeyPair(publicKey: ByteArray, privateKey: ByteArray): Boolean = runCatching {
        val factory = KeyFactory.getInstance("EC")
        val public = factory.generatePublic(X509EncodedKeySpec(publicKey))
        val private = factory.generatePrivate(PKCS8EncodedKeySpec(privateKey))
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(private)
        signature.update(KEYPAIR_PROBE)
        val signed = signature.sign()
        signature.initVerify(public)
        signature.update(KEYPAIR_PROBE)
        signature.verify(signed)
    }.getOrDefault(false)

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temporary = File(directory, "${target.name}.tmp")
        temporary.writeBytes(bytes)
        try {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private val privateKeyFile get() = File(directory, PRIVATE_KEY_FILE)
    private val publicKeyFile get() = File(directory, PUBLIC_KEY_FILE)
    private val serverIdFile get() = File(directory, SERVER_ID_FILE)

    companion object {
        private const val PRIVATE_KEY_FILE = "identity-" + "ec-private.pk8"
        private const val PUBLIC_KEY_FILE = "identity-public.x509"
        private const val SERVER_ID_FILE = "server_id.txt"

        private val identityFileNames = listOf(PRIVATE_KEY_FILE, PUBLIC_KEY_FILE, SERVER_ID_FILE)

        /** Constant message used only to prove the stored public/private blobs form one pair. */
        private val KEYPAIR_PROBE = "openchat-identity-keypair-probe".toByteArray(Charsets.UTF_8)

        /** UUID v7 (RFC 9562): 48-bit millisecond timestamp, version 7, random tail. */
        fun newServerId(nowMillis: Long, random: ByteArray = randomBytes(10)): String {
            require(random.size >= 10) { "random tail must be at least 10 bytes" }
            val bytes = ByteArray(16)
            bytes[0] = (nowMillis ushr 40).toByte()
            bytes[1] = (nowMillis ushr 32).toByte()
            bytes[2] = (nowMillis ushr 24).toByte()
            bytes[3] = (nowMillis ushr 16).toByte()
            bytes[4] = (nowMillis ushr 8).toByte()
            bytes[5] = nowMillis.toByte()
            System.arraycopy(random, 0, bytes, 6, 10)
            bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x70).toByte()
            bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
            val most = ByteArray(8) { bytes[it] }
            val least = ByteArray(8) { bytes[it + 8] }
            var msb = 0L
            var lsb = 0L
            for (value in most) msb = (msb shl 8) or (value.toLong() and 0xFF)
            for (value in least) lsb = (lsb shl 8) or (value.toLong() and 0xFF)
            return UUID(msb, lsb).toString()
        }

        fun fingerprint(encodedPublicKey: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(encodedPublicKey)
                .joinToString("") { "%02x".format(it) }

        private fun randomBytes(size: Int): ByteArray =
            ByteArray(size).also { SecureRandom().nextBytes(it) }
    }
}
