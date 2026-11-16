package openchat.backup

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份加密（CFG-54 / CFG-58，规格 804）。
 *
 * 形态选择与理由（D-A-142）：
 * - **AES-256-GCM**：AEAD，自带完整性认证——篡改一个字节即解密失败，不需要额外 MAC；
 * - **PBKDF2WithHmacSHA256**：JDK 自带，不引入第三方密码库（CK-08 也不喜欢自造密码学）；
 * - 盐与迭代次数**存清单**（公开参数），口令与派生密钥**只在内存**、绝不落盘 / 不打印；
 * - 每个文件独立随机 96-bit IV，**内嵌在该文件头部**（`IV || ciphertext`），不留 sidecar 文件、
 *   不依赖清单顺序即可解密单个文件（续传 / 抽查都需要这个性质）。
 *
 * 明文摘要与密文摘要分开：清单里的 `sha256` 一律是**明文**摘要（恢复后逐字节复核用），
 * 密文本身不需要单独建档——GCM 的认证标签已经保证密文完整性。
 */
object BackupCrypto {
    const val ALGORITHM = "AES/GCM/NoPadding"
    const val KDF = "PBKDF2WithHmacSHA256"
    const val KDF_ITERATIONS = 210_000
    const val KEY_BITS = 256
    const val IV_BYTES = 12
    const val SALT_BYTES = 16
    const val TAG_BITS = 128

    /** 生成新盐（Base64），存清单。 */
    fun newSalt(): String {
        val raw = ByteArray(SALT_BYTES)
        SecureRandom().nextBytes(raw)
        return Base64.getEncoder().encodeToString(raw)
    }

    fun newIv(): ByteArray {
        val raw = ByteArray(IV_BYTES)
        SecureRandom().nextBytes(raw)
        return raw
    }

    /** 由口令 + 盐派生 256-bit 密钥。派生结果只留在调用方内存里。 */
    fun deriveKey(passphrase: String, saltBase64: String): SecretKeySpec {
        val salt = Base64.getDecoder().decode(saltBase64)
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, KDF_ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance(KDF)
        val derived = factory.generateSecret(spec).encoded
        return SecretKeySpec(derived, "AES")
    }

    /** 加密单块明文；返回密文（含 GCM 认证标签）。 */
    fun encrypt(key: SecretKeySpec, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(plaintext)
    }

    /** 解密单块；认证失败抛 [BackupException]（不返回部分明文）。 */
    fun decrypt(key: SecretKeySpec, iv: ByteArray, ciphertext: ByteArray, context: String): ByteArray =
        try {
            val cipher = Cipher.getInstance(ALGORITHM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (exc: Exception) {
            throw BackupException(
                "OCH-7001",
                "备份解密失败（口令错误或包被篡改）：$context",
                exc,
            )
        }

    /** 加密并把 IV 前置成自描述文件体：`IV(12) || ciphertext`。 */
    fun seal(key: SecretKeySpec, plaintext: ByteArray): ByteArray {
        val iv = newIv()
        val body = encrypt(key, iv, plaintext)
        val out = ByteArray(IV_BYTES + body.size)
        System.arraycopy(iv, 0, out, 0, IV_BYTES)
        System.arraycopy(body, 0, out, IV_BYTES, body.size)
        return out
    }

    /** 解开 [seal] 产出的文件体。 */
    fun open(key: SecretKeySpec, blob: ByteArray, context: String): ByteArray {
        if (blob.size <= IV_BYTES) {
            throw BackupException("OCH-7001", "备份文件过短、不含 IV 与密文：$context")
        }
        val iv = blob.copyOfRange(0, IV_BYTES)
        val body = blob.copyOfRange(IV_BYTES, blob.size)
        return decrypt(key, iv, body, context)
    }

    /** 流的 sha256（十六进制小写）。备份侧逐块 / 逐文件复核都用它。 */
    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun sha256OfFile(path: java.nio.file.Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        java.nio.file.Files.newInputStream(path).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
