package openchat.core.auth

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 密码强哈希（规格 9.5 / CFG-06 / T-P1-02）：PBKDF2-HMAC-SHA256（JDK 标准库自带，
 * 非通用快速哈希），每账号随机盐，迭代次数等参数显式传入——参数低于算法最低要求时
 * [requireValid] 抛出，禁止静默降级到弱参数。
 *
 * 参数进备份（CFG-06 变更与备份条款），存入 password_credential.hash_params（JSON），
 * 校验时按存储参数执行，调高强度只影响新写入的哈希（渐进升级由调用方在改密时生效）。
 */
data class PasswordHashParams(
    val algorithm: String = "PBKDF2WithHmacSHA256",
    val iterations: Int,
    val saltBytes: Int,
    val keyBits: Int,
) {
    fun requireValid() {
        require(algorithm == "PBKDF2WithHmacSHA256") {
            "密码哈希算法必须是 PBKDF2WithHmacSHA256（CFG-06：不得使用通用快速哈希）: $algorithm"
        }
        require(iterations >= MIN_ITERATIONS) {
            "PBKDF2 迭代次数低于最低要求 $MIN_ITERATIONS（CFG-06：禁止静默降级到弱参数）: $iterations"
        }
        require(saltBytes >= MIN_SALT_BYTES) {
            "盐长度低于最低要求 $MIN_SALT_BYTES 字节（CFG-06）: $saltBytes"
        }
        require(keyBits >= MIN_KEY_BITS) {
            "派生密钥长度低于最低要求 $MIN_KEY_BITS 位（CFG-06）: $keyBits"
        }
    }

    companion object {
        // 算法最低要求（CFG-06：低于最低要求时启动失败；19.2 未规定数值，此处取
        // PBKDF2 行业通行下限：>=100k 迭代、>=16 字节盐、>=256 位派生密钥）。
        const val MIN_ITERATIONS = 100_000
        const val MIN_SALT_BYTES = 16
        const val MIN_KEY_BITS = 256
    }
}

/** 密码哈希领域入口：哈希与常数时间校验。口令以 CharArray 传入，用后清零，不落字符串。 */
object PasswordHasher {
    private val RANDOM = SecureRandom()

    /** 每账号随机盐：每次写入凭据（注册 / 改密）都重新生成。 */
    fun newSalt(params: PasswordHashParams): ByteArray =
        ByteArray(params.saltBytes).also(RANDOM::nextBytes)

    fun hash(password: CharArray, salt: ByteArray, params: PasswordHashParams): ByteArray {
        params.requireValid()
        val spec = PBEKeySpec(password, salt, params.iterations, params.keyBits)
        return try {
            SecretKeyFactory.getInstance(params.algorithm).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** 常数时间比较，避免逐字节提前返回的时序侧信道。 */
    fun verify(
        password: CharArray,
        salt: ByteArray,
        expected: ByteArray,
        params: PasswordHashParams,
    ): Boolean {
        params.requireValid()
        val actual = hash(password, salt, params)
        return MessageDigest.isEqual(actual, expected)
    }
}
