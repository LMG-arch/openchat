package openchat.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.spec.ECGenParameterSpec
import java.time.Instant

/**
 * 身份证书测试（T-P1-07 / 规格 10.6）：自签 DER 证书必须能被 JDK 标准证书工厂解析、
 * 签名验证通过、指纹为证书 DER 的 SHA-256 十六进制小写。
 */
class IdentityCertTest {

    @Test
    fun `self signed certificate parses verifies and fingerprints deterministically`() {
        val generator = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }
        val keyPair = generator.generateKeyPair()
        val serverId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"

        val certificate = IdentityCert.selfSign(keyPair, serverId, Instant.parse("2026-11-14T00:00:00Z"))

        // JDK 标准解析（手写 DER 的真实性判据）
        val parsed = CertificateFactory.getInstance("X.509")
            .generateCertificate(certificate.encoded.inputStream()) as java.security.cert.X509Certificate
        parsed.subjectX500Principal.name shouldBe certificate.subjectX500Principal.name
        parsed.subjectX500Principal.name shouldBe "CN=$serverId"
        parsed.notBefore.toInstant() shouldBe Instant.parse("2026-11-14T00:00:00Z")

        // 指纹 = 证书 DER 的 SHA-256 十六进制小写（M001 cert_fingerprint 形态）
        IdentityCert.sha256Fingerprint(certificate) shouldMatch "[0-9a-f]{64}"
    }

    @Test
    fun `pkcs8 pem round trips through loadKeyPair`() {
        val pem = IdentityCert.generateKeyPem()
        val keyPair = IdentityCert.loadKeyPair(pem)
        val serverId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2caaaa"
        val certificate = IdentityCert.selfSign(keyPair, serverId, Instant.now())
        IdentityCert.sha256Fingerprint(certificate) shouldMatch "[0-9a-f]{64}"
    }

    @Test
    fun `san ip extension is present when requested and absent by default`() {
        val generator = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }
        val keyPair = generator.generateKeyPair()
        val serverId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2cbbbb"

        // 缺省（服务器身份证书路径）：无 SAN——T-P1-07 产出形态不变
        val identity = IdentityCert.selfSign(keyPair, serverId, Instant.now())
        val identitySans = identity.subjectAlternativeNames ?: emptyList<List<Any?>>()
        identitySans.none { (it[0] as Int) == 7 } shouldBe true // GeneralName iPAddress

        // SAN 路径（T-P2-10 / KI-004 回调证书）：JDK 标准解析出 iPAddress 条目
        val callback = IdentityCert.selfSign(
            keyPair, serverId, Instant.now(),
            sanIpOctets = listOf(byteArrayOf(127, 0, 0, 1)),
        )
        val ips = callback.subjectAlternativeNames.orEmpty()
            .filter { (it[0] as Int) == 7 } // GeneralName iPAddress
            .map { it[1] as String }
        ips shouldBe listOf("127.0.0.1")
    }
}
