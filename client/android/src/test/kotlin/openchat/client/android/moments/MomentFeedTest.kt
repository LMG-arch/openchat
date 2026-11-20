package openchat.client.android.moments

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentView
import org.junit.jupiter.api.Test

class MomentFeedTest {
    private fun moment(
        id: String,
        createdAt: String = "2026-11-20T10:00:00.000Z",
        author: String = "acc-1",
        version: Long = 1,
        scope: MomentAudienceScope = MomentAudienceScope.ALL_CONTACTS,
    ) = MomentView(
        momentId = id,
        authorAccountId = author,
        content = "content-$id",
        audienceScope = scope,
        audienceVersion = version,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    @Test
    fun `lists are ordered newest first with a stable id tie-break`() {
        val sorted = MomentFeed.sort(
            listOf(
                moment("b", "2026-11-20T10:00:00.000Z"),
                moment("a", "2026-11-20T10:00:00.000Z"),
                moment("c", "2026-11-20T12:00:00.000Z"),
            ),
        )
        sorted.map { it.momentId } shouldContainExactly listOf("c", "b", "a")
    }

    @Test
    fun `merging a page de-duplicates and the incoming copy wins`() {
        val current = listOf(moment("a", "2026-11-20T10:00:00.000Z", version = 1))
        val page = listOf(
            moment("a", "2026-11-20T10:00:00.000Z", version = 2),
            moment("b", "2026-11-20T11:00:00.000Z"),
        )
        val merged = MomentFeed.merge(current, page)
        merged.map { it.momentId } shouldContainExactly listOf("b", "a")
        merged.first { it.momentId == "a" }.audienceVersion shouldBe 2
    }

    @Test
    fun `upsert inserts a locally published moment in order`() {
        val current = listOf(moment("a", "2026-11-20T10:00:00.000Z"))
        val next = MomentFeed.upsert(current, moment("b", "2026-11-20T12:00:00.000Z"))
        next.map { it.momentId } shouldContainExactly listOf("b", "a")
    }

    @Test
    fun `deleting removes the row from the loaded list`() {
        val current = listOf(moment("a"), moment("b"))
        MomentFeed.remove(current, "a").map { it.momentId } shouldContainExactly listOf("b")
    }

    @Test
    fun `audience labels echo the scope back to the user`() {
        MomentFeed.audienceLabel(MomentAudienceScope.ALL_CONTACTS) shouldBe "全部联系人"
        MomentFeed.audienceLabel(MomentAudienceScope.SPECIFIED) shouldBe "指定联系人"
        MomentFeed.audienceLabel(MomentAudienceScope.SELF_ONLY) shouldBe "仅自己"
        MomentFeed.audienceLabel(
            MomentAudienceChoice(MomentAudienceScope.SPECIFIED, listOf("a", "b")),
        ) shouldBe "指定联系人（2 人）"
    }

    @Test
    fun `only the author may edit or delete`() {
        val view = moment("a", author = "acc-1")
        MomentFeed.isAuthor(view, "acc-1") shouldBe true
        MomentFeed.isAuthor(view, "acc-2") shouldBe false
        MomentFeed.isAuthor(view, null) shouldBe false
    }

    @Test
    fun `image count summary stays empty for text moments`() {
        MomentFeed.mediaSummary(moment("a")) shouldBe ""
    }
}
