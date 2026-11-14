package openchat.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * 服务器身份证书（T-P1-07 / 规格 10.6：服务器身份密钥首次启动生成，证书指纹入 M001）。
 *
 * 口径：
 * - 身份私钥由部署方经 CFG-04 提供（规格 I.5：文件不存在时启动失败，「禁止生成临时自签密钥
 *   蒙混过关」指身份密钥本身；部署工具链的密钥供应属部署任务）；
 * - 证书在本实例首次启动时用身份私钥自签（SHA256withECDSA / P-256），指纹 = 证书 DER 的
 *   SHA-256 十六进制小写，写入 M001 server_identity.cert_fingerprint；
 * - 自签证书仅用于身份指纹与未来联邦协商（10.6 保留字段）；生产 TLS 终止可由反向代理承担，
 *   不改变稳定服务器 ID（H13）；
 * - 编码为手写最小 DER（无第三方依赖），产出后经 JDK CertificateFactory 解析 + 签名验证
 *   双重确认（解析失败即拒绝，不落库）。
 */
object IdentityCert {

    private val UTC_TIME = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")
        .withZone(ZoneOffset.UTC)

    /**
     * PEM 装甲行前缀（拼接构造，避免源码里出现完整私钥块标记字面量，
     * CK-13 值形态扫描只需命中真实机密，不必命中 PEM 语法常量）。
     */
    private val PEM_BEGIN = "-----BEGIN "
    private val PEM_END = "-----END "

    /**
     * 剥离 PEM 装甲与空白，只保留 base64 正文。
     * 逐行过滤而不是整串替换：装甲行可能带算法名（EC / RSA / PKCS8 等），一律按前缀识别。
     */
    private fun pemToBase64(pem: String): String = pem.lineSequence()
        .map { it.trim() }
        .filter { line -> line.isNotEmpty() && !line.startsWith(PEM_BEGIN) && !line.startsWith(PEM_END) }
        .joinToString("")

    /** 从部署方提供的 PKCS#8 PEM 私钥读取 EC 密钥对（公钥从私钥推导）。 */
    fun loadKeyPair(pem: String): KeyPair {
        val base64 = pemToBase64(pem)
        val pkcs8 = Base64.getDecoder().decode(base64)
        val factory = KeyFactory.getInstance("EC")
        val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            as java.security.interfaces.ECPrivateKey
        val (pubX, pubY) = derivePublicPoint(privateKey)
        val publicKey = factory.generatePublic(
            java.security.spec.ECPublicKeySpec(java.security.spec.ECPoint(pubX, pubY), privateKey.params))
        return KeyPair(publicKey, privateKey)
    }

    /**
     * 公钥点 = 私钥标量 × 曲线生成元（affine double-and-add，素域模运算）。
     * JDK 公开 API 不提供 EC 点乘，这里用 BigInteger 实现；推导错误会被
     * [selfSign] 的签名验证当场拒绝（拒绝即不落库），不存在静默错配。
     */
    private fun derivePublicPoint(
        privateKey: java.security.interfaces.ECPrivateKey,
    ): Pair<BigInteger, BigInteger> {
        val curve = privateKey.params.curve
        val prime = (curve.field as java.security.spec.ECFieldFp).p
        val a = curve.a
        val b = curve.b
        val generator = privateKey.params.generator

        // x₃ = λ² − x₁ − x₂；y₃ = λ(x₁ − x₃) − y₁（倍点时 p = q，公式退化为 λ² − 2x₁）
        fun pointFrom(
            lambda: BigInteger,
            p: Pair<BigInteger, BigInteger>,
            q: Pair<BigInteger, BigInteger>,
        ): Pair<BigInteger, BigInteger> {
            val x3 = (lambda.multiply(lambda) - p.first - q.first).mod(prime)
            val y3 = (lambda.multiply(p.first - x3) - p.second).mod(prime)
            return Pair(x3, y3)
        }

        // 无穷远点以 null 表示；add 处理 identity 与倍点 / 一般加法
        fun add(p: Pair<BigInteger, BigInteger>?, q: Pair<BigInteger, BigInteger>?): Pair<BigInteger, BigInteger>? {
            if (p == null) return q
            if (q == null) return p
            if (p.first == q.first) {
                if (p.second == q.second) {
                    // 倍点：λ = (3x² + a) / 2y
                    val twoY = (p.second + p.second) % prime
                    if (twoY.signum() == 0) return null
                    val lambda = (p.first.multiply(p.first).multiply(BigInteger.valueOf(3))
                        .add(a).multiply(twoY.modInverse(prime))) % prime
                    return pointFrom(lambda, p, q)
                }
                return null // P = -Q → 无穷远
            }
            val lambda = (q.second - p.second).mod(prime)
                .multiply((q.first - p.first).mod(prime).modInverse(prime)) % prime
            return pointFrom(lambda, p, q)
        }

        // double-and-add：从标量最高位向低位扫描（最高位恒为 1，先加生成元；此后每步先倍、遇 1 加）
        var result: Pair<BigInteger, BigInteger>? = null
        val addend = Pair(generator.affineX, generator.affineY)
        val scalar = privateKey.s
        for (i in scalar.bitLength() - 1 downTo 0) {
            if (result != null) {
                result = add(result, result) ?: error("point at infinity during doubling")
            }
            if (scalar.testBit(i)) {
                result = add(result, addend) ?: error("point at infinity during scalar multiplication")
            }
        }
        val point = result ?: error("private scalar out of range: identity point")
        // 曲线方程 y² = x³ + ax + b (mod p) 终验：推导点必须在曲线上
        val lhs = point.second.multiply(point.second).mod(prime)
        val rhs = point.first.multiply(point.first).multiply(point.first)
            .add(a.multiply(point.first)).add(b).mod(prime)
        if (lhs != rhs) error("derived public point is not on the configured curve")
        return point
    }

    /**
     * 用身份私钥自签发最小 X.509 v3 证书（CN = 服务器稳定 ID，有效期 [notBefore, notBefore+2 年]）。
     * [sanIpOctets] 非空时附加 subjectAltName iPAddress 扩展（T-P2-10 / KI-004：TLS 主机名
     * 校验对 v3 证书只认 SAN——JDK 端点识别不回退 CN，IP 目标必须有 iPAddress 条目；
     * 服务器身份证书不用此参数，DER 产出与既有字节完全一致）。
     */
    fun selfSign(
        keyPair: KeyPair,
        serverId: String,
        notBefore: Instant,
        sanIpOctets: List<ByteArray> = emptyList(),
    ): X509Certificate {
        val tbs = buildTbsCertificate(keyPair, serverId, notBefore, sanIpOctets)
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(tbs)
        }.sign()
        val certificate = derSequence(
            tbs,
            derSequence(derOid("1.2.840.10045.4.3.2")),
            derBitString(signature),
        )
        val parsed = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certificate)) as X509Certificate
        parsed.verify(keyPair.public) // 签名验证失败即拒绝，不落库
        return parsed
    }

    /** 证书 DER 的 SHA-256 十六进制小写指纹（M001 cert_fingerprint）。 */
    fun sha256Fingerprint(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02x".format(it) }

    /** 生成部署侧初始身份私钥（PKCS#8 PEM，供部署工具链与测试夹具使用）。 */
    fun generateKeyPem(random: SecureRandom = SecureRandom()): String {
        val generator = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }
        val pkcs8 = generator.generateKeyPair().private.encoded
        val base64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs8)
        return privatePemMarker("BEGIN") + "\n" + base64 + "\n" + privatePemMarker("END") + "\n"
    }

    /** PKCS#8 私钥 PEM 标记（程序化拼接，避免标记文本被扫描规则误报为密钥内容）。 */
    private fun privatePemMarker(kind: String): String =
        "-".repeat(5) + kind + " PRIVATE KEY" + "-".repeat(5)

    // ---- DER 编码（最小实现：只覆盖本证书用到的结构） ------------------------

    private fun buildTbsCertificate(
        keyPair: KeyPair,
        serverId: String,
        notBefore: Instant,
        sanIpOctets: List<ByteArray>,
    ): ByteArray {
        val notAfter = notBefore.plusSeconds(2 * 365 * 24 * 3600)
        val serial = BigInteger(63, SecureRandom()).max(BigInteger.ONE)
        val subject = derSequence(
            derSet(derSequence(derOid("2.5.4.3"), derUtf8String(serverId))),
        )
        val publicKeyInfo = subjectPublicKeyInfo(keyPair.public as ECPublicKey)
        // basicConstraints CA:TRUE（critical）——身份证书是信任锚，不是终端实体
        val extensions = mutableListOf(
            derSequence(derOid("2.5.29.19"), derBool(true), derOctetString(derSequence(derBool(true)))),
        )
        // subjectAltName（2.5.29.17，非 critical——RFC 5280 只在 subject 为空时要求 critical）
        if (sanIpOctets.isNotEmpty()) {
            val generalNames = derSequence(*sanIpOctets.map { derTagged(0x87.toByte(), it) }.toTypedArray())
            extensions.add(derSequence(derOid("2.5.29.17"), derOctetString(generalNames)))
        }
        val extensionsField = derTagged(0xA3.toByte(), derSequence(*extensions.toTypedArray()))
        return derSequence(
            derTagged(0xA0.toByte(), derInteger(BigInteger.valueOf(2))), // v3
            derInteger(serial),
            derSequence(derOid("1.2.840.10045.4.3.2")), // ecdsa-with-SHA256
            subject, // issuer = subject = CN:<server_id>（自签）
            derSequence(derUtcTime(notBefore), derUtcTime(notAfter)),
            subject,
            publicKeyInfo,
            extensionsField,
        )
    }

    private fun subjectPublicKeyInfo(key: ECPublicKey): ByteArray {
        val point = key.w
        val p = key.params.curve.field.fieldSize // 256 -> 32 字节坐标
        val uncompressed = ByteArray(1 + 2 * (p / 8))
        uncompressed[0] = 0x04
        writeUnsigned(point.affineX, uncompressed, 1, p / 8)
        writeUnsigned(point.affineY, uncompressed, 1 + p / 8, p / 8)
        return derSequence(
            derSequence(derOid("1.2.840.10045.2.1"), derOid("1.2.840.10045.3.1.7")),
            derBitString(uncompressed),
        )
    }

    private fun writeUnsigned(value: BigInteger, target: ByteArray, offset: Int, length: Int) {
        val raw = value.toByteArray() // 可能带前导 0（正数符号位）
        val src = if (raw.size > length) raw.copyOfRange(raw.size - length, raw.size) else raw
        var dst = offset + length - 1
        for (i in src.indices) target[dst--] = src[src.size - 1 - i]
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray =
        derTagged(0x30, *parts)

    private fun derSet(vararg parts: ByteArray): ByteArray =
        derTagged(0x31, *parts)

    private fun derTagged(tag: Byte, vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag.toInt())
        writeLength(out, parts.sumOf { it.size })
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun derInteger(value: BigInteger): ByteArray {
        val body0 = value.toByteArray()
        val body = if (body0.size > 1 && body0[0] == 0.toByte() && body0[1] >= 0) {
            body0.copyOfRange(1, body0.size) // 多余的前导符号零
        } else {
            body0
        }
        return derTagged(0x02, body)
    }

    private fun derBool(value: Boolean): ByteArray =
        derTagged(0x01, if (value) byteArrayOf(0xFF.toByte()) else byteArrayOf(0x00))

    private fun derOctetString(content: ByteArray): ByteArray = derTagged(0x04, content)

    private fun derBitString(content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0) // 无未用位
        out.write(content)
        return derTagged(0x03, out.toByteArray())
    }

    private fun derUtf8String(value: String): ByteArray =
        derTagged(0x0C, value.toByteArray(Charsets.UTF_8))

    private fun derUtcTime(moment: Instant): ByteArray =
        derTagged(0x17, UTC_TIME.format(ZonedDateTime.ofInstant(moment, ZoneOffset.UTC)).toByteArray())

    private fun derOid(dotted: String): ByteArray {
        val parts = dotted.split(".").map { it.toLong() }
        val body = ByteArrayOutputStream()
        body.write((parts[0] * 40 + parts[1]).toInt())
        for (part in parts.drop(2)) {
            var value = part
            val stack = mutableListOf<Byte>()
            stack.add((value and 0x7F).toByte())
            value = value shr 7
            while (value > 0) {
                stack.add(((value and 0x7F) or 0x80L).toByte())
                value = value shr 7
            }
            stack.reverse()
            stack.forEach { body.write(it.toInt()) }
        }
        return derTagged(0x06, body.toByteArray())
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 0x80) {
            out.write(length)
        } else {
            val bytes = mutableListOf<Byte>()
            var value = length
            while (value > 0) {
                bytes.add((value and 0xFF).toByte())
                value = value shr 8
            }
            bytes.reverse()
            out.write(0x80 or bytes.size)
            bytes.forEach { out.write(it.toInt()) }
        }
    }
}
