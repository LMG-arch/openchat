package openchat.server

import openchat.contracts.error.OchErrorCode
import openchat.persistence.PersistenceException
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.time.Instant
import java.util.Base64

/**
 * 服务器身份引导（T-P1-07 / 规格 10.6 / CFG-03 / CFG-04 / M001）。
 *
 * 口径：
 * - 身份私钥由部署方经 CFG-04 提前放置（规格 I.5：文件缺失即启动失败，禁止临时生成密钥蒙混过关；
 *   密钥供应工具属部署任务，不在服务端内联生成）；
 * - M001 单行身份在首次启动时播种：server_id = 新生成 UUID v7（CFG-03：首次生成一次并持久化，
 *   此后读取失败必须停机，禁止重新生成）；
 * - 证书用身份私钥自签（[IdentityCert.selfSign]），指纹写入 cert_fingerprint；
 *   身份行已存在时跳过全部生成步骤（幂等，重启不换身份）。
 */
object ServerIdentityBootstrap {

    /** 引导结果：本实例的稳定身份（已在库中或本次播种）。 */
    data class Identity(
        val serverId: String,
        val certFingerprint: String,
        val createdNow: Boolean,
        /** 身份是否已退役（迁移向导置 retired；退役身份拒绝启动，AC-29 / D-A-156）。 */
        val retired: Boolean = false,
    )

    fun ensure(db: SqliteDatabase, identityKeyPath: String, now: Instant = Instant.now()): Identity {
        // 退役守卫（D-A-156 / AC-29）：保留服务器身份的迁移要求原实例永久停用（规格 807），
        // 因此身份一旦被迁移向导置为 retired，原实例**不得再对外服务**。这不是「重新引导身份」
        // 的许可，而是让「同一 server_id 双实例」在身份层面也不可能同时成立。
        // 守卫必须在返回既有身份之前生效，否则 retired 实例重启后照样对外服务。
        existing(db)?.let { identity ->
            if (identity.retired) {
                throw PersistenceException(
                    OchErrorCode.OCH_7005,
                    "服务器身份已退役（server_identity.status='retired'，server_id=${identity.serverId}）：" +
                        "保留该身份的迁移已生效，原实例必须永久停用（规格 807 / AC-29）。" +
                        "如确需复用该身份，请停掉本实例并从备份恢复到新数据根",
                )
            }
            return identity
        }

        val keyFile = Path.of(identityKeyPath)
        if (!Files.isRegularFile(keyFile) || !Files.isReadable(keyFile)) {
            throw ConfigValidationException(
                "OCH_SERVER_IDENTITY_KEY_PATH 指向的文件不存在或不可读: $identityKeyPath " +
                    "（规格 I.5：身份私钥由部署方提供，禁止生成临时自签密钥蒙混过关）")
        }
        val keyPair = try {
            IdentityCert.loadKeyPair(Files.readString(keyFile))
        } catch (exc: Exception) {
            if (exc is java.security.GeneralSecurityException || exc is IllegalArgumentException) {
                throw ConfigValidationException(
                    "OCH_SERVER_IDENTITY_KEY_PATH 指向的私钥无法作为 EC P-256 PKCS#8 PEM 解析: $identityKeyPath " +
                        "（CFG-04：请使用 openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 生成）: " +
                        (exc.message ?: exc.javaClass.simpleName),
                )
            }
            throw exc
        }
        val serverId = UuidV7.generate()
        val certificate = IdentityCert.selfSign(keyPair, serverId, now)
        val fingerprint = IdentityCert.sha256Fingerprint(certificate)
        insertIdentity(db, serverId, keyPair, fingerprint, UtcClock.now())
        return Identity(serverId, fingerprint, createdNow = true)
    }

    /** 读取已播种身份（幂等依据）；无行返回 null（首次启动）。 */
    private fun existing(db: SqliteDatabase): Identity? =
        db.connection.prepareStatement(
            "SELECT server_id, cert_fingerprint, status FROM server_identity WHERE id = 1",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                if (rs.next()) {
                    Identity(rs.getString(1), rs.getString(2), createdNow = false, retired = rs.getString(3) == "retired")
                } else {
                    null
                }
            }
        }

    private fun insertIdentity(
        db: SqliteDatabase,
        serverId: String,
        keyPair: KeyPair,
        fingerprint: String,
        now: String,
    ) {
        val publicKeySpki = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, ?, ?, 'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, serverId)
            statement.setString(2, publicKeySpki)
            statement.setString(3, fingerprint)
            statement.setString(4, now)
            statement.setString(5, now)
            statement.executeUpdate()
        }
    }
}
