package openchat.persistence

import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.Test

/**
 * UUID v7 生成器守卫（手册 2.9 / 计划书 5.1）：格式与迁移 SQL 的 GLOB CHECK
 * 逐位对齐（版本半字节在第 13 位、变体在第 17 位），同毫秒批量生成不重复。
 */
class UuidV7Test {

    @Test
    fun `generated ids match the uuid v7 shape enforced by migrations`() {
        repeat(1000) {
            val id = UuidV7.generate()
            id shouldMatch Regex(
                "^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
            UuidV7.isValid(id) shouldBeEqual true
        }
    }

    @Test
    fun `bulk generation in the same millisecond never collides`() {
        val ids = List(10_000) { UuidV7.generate() }.toSet()
        ids.size shouldBeEqual 10_000
    }

    @Test
    fun `monotonically increasing timestamps produce lexicographically increasing prefixes`() {
        // 同一毫秒内时间戳前缀不变；时间戳推进后前缀字典序变大（v7 索引友好性）
        val first = UuidV7.generate()
        Thread.sleep(2)
        val second = UuidV7.generate()
        (second > first) shouldBeEqual true
    }

    @Test
    fun `isValid rejects v4 shaped ids and bad variants`() {
        UuidV7.isValid("01948a2b-7c3d-4f21-9d4e-8f0a1b2c3d4e") shouldBeEqual false
        UuidV7.isValid("01948a2b-7c3d-7f21-cd4e-8f0a1b2c3d4e") shouldBeEqual false
        UuidV7.isValid("") shouldBeEqual false
    }
}
