package openchat.server

import openchat.contracts.error.OchErrorCode
import openchat.core.infra.WritePipeline
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 不透明分页游标编解码（T-P2-02 / 手册 2.6 / 契约 Cursor）。
 *
 * 判据锚点：
 - 游标绑定服务端单调序号（手册 2.6 禁止 offset / page 分页）：载荷只携带上一页末项
   的排序边界，畸形 / 截断 / 篡改一律拒绝；
 - 「伪造返回 OCH-4004」（契约登记）：载荷带 HMAC-SHA256 签名（密钥为服务器身份私钥
   文件字节，CFG-04 已在启动时保证存在；密钥不出数据目录，只驻进程内存），常量时间
   比较防时序侧信道；
 - 游标不设过期（OCH-4004 的「已过期」留供后续需要时效语义的游标使用；keyset 边界
   指向不可变历史位点，永久有效，过期语义不适用即不填假值）。
 */
class OpaqueCursorCodec(private val secret: ByteArray) {

    /** 游标无效（畸形 / 篡改 / 结构不符）：OCH-4004（409，契约登记）。 */
    class CursorInvalidException(message: String) : RuntimeException(message) {
        val errorCode: OchErrorCode = OchErrorCode.OCH_4004
    }

    fun encode(fields: Map<String, String>): String {
        require(fields.isNotEmpty()) { "游标载荷不能为空" }
        val payload = buildString {
            append('{')
            fields.entries.forEachIndexed { index, (key, value) ->
                if (index > 0) append(',')
                append('"').append(jsonEscape(key)).append('"').append(':')
                    .append('"').append(jsonEscape(value)).append('"')
            }
            append('}')
        }
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        return "$encoded.${mac(encoded)}"
    }

    /** 解码并验签；任何形态异常抛 [CursorInvalidException]（调用方以 OCH-4004 响应）。 */
    fun decode(cursor: String): Map<String, String> {
        val parts = cursor.split('.')
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            throw CursorInvalidException("游标格式非法")
        }
        val expected = mac(parts[0])
        if (!constantTimeEquals(expected.toByteArray(Charsets.ISO_8859_1), parts[1].toByteArray(Charsets.ISO_8859_1))) {
            throw CursorInvalidException("游标签名校验失败（伪造或篡改）")
        }
        val payload = try {
            String(
                java.util.Base64.getUrlDecoder().decode(parts[0]),
                Charsets.UTF_8,
            )
        } catch (_: IllegalArgumentException) {
            throw CursorInvalidException("游标载荷无法解码")
        }
        if (!payload.startsWith("{") || !payload.endsWith("}")) {
            throw CursorInvalidException("游标载荷结构非法")
        }
        // 载荷是我们自己 encode 产出的受限 JSON（键 / 值均经 jsonEscape），交给 JSON 解析器
        // 而非字符串切分，保证拒绝任意畸形输入
        val jsonObject = try {
            openchat.contracts.OpenchatJson.parseToJsonElement(payload)
                as? kotlinx.serialization.json.JsonObject
                ?: throw CursorInvalidException("游标载荷结构非法")
        } catch (exc: CursorInvalidException) {
            throw exc
        } catch (_: Exception) {
            throw CursorInvalidException("游标载荷无法解析")
        }
        if (jsonObject.isEmpty()) {
            throw CursorInvalidException("游标载荷为空")
        }
        return jsonObject.entries.associate { (key, value) ->
            val primitive = value as? kotlinx.serialization.json.JsonPrimitive
            val stringValue = primitive?.takeIf { it.isString }?.content
                ?: throw CursorInvalidException("游标字段类型非法")
            key to stringValue
        }
    }

    private fun mac(input: String): String {
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(secret, "HmacSHA256"))
        return java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(hmac.doFinal(input.toByteArray(Charsets.UTF_8)))
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    private fun jsonEscape(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else ->
                    if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }
}
