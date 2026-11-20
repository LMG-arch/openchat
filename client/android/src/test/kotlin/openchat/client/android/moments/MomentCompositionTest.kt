package openchat.client.android.moments

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import openchat.contracts.model.MomentAudienceScope
import org.junit.jupiter.api.Test

class MomentCompositionTest {
    @Test
    fun `blank content without images is rejected`() {
        MomentComposerState().validationError() shouldBe MomentComposerError.EMPTY
        MomentComposerState(content = "   ").validationError() shouldBe MomentComposerError.EMPTY
    }

    @Test
    fun `content alone or images alone are both publishable`() {
        MomentComposerState(content = "今天天气不错").validationError() shouldBe null
        MomentComposerState(mediaIds = listOf("m-1")).validationError() shouldBe null
    }

    @Test
    fun `content is capped at two thousand code points`() {
        val exact = "字".repeat(2_000)
        MomentComposerState().withContent(exact).contentChars shouldBe 2_000
        MomentComposerState().withContent(exact + "多余").content shouldBe exact
    }

    @Test
    fun `emoji counts by code point not utf16 unit`() {
        val emojis = "😀".repeat(1_000)
        val state = MomentComposerState().withContent(emojis)
        state.contentChars shouldBe 1_000
        state.remainingChars shouldBe 1_000
    }

    @Test
    fun `images keep selection order and refuse duplicates`() {
        var state = MomentComposerState()
        listOf("a", "b", "c").forEach { id ->
            val (next, result) = state.addImage(id)
            state = next
            result shouldBe MomentImageAddResult.ADDED
        }
        state.mediaIds shouldContainExactly listOf("a", "b", "c")

        val (same, duplicate) = state.addImage("b")
        duplicate shouldBe MomentImageAddResult.DUPLICATE
        same.mediaIds shouldContainExactly listOf("a", "b", "c")
    }

    @Test
    fun `a tenth image is refused`() {
        var state = MomentComposerState()
        repeat(MOMENT_MAX_IMAGES) { index ->
            state = state.addImage("img-$index").first
        }
        val (next, result) = state.addImage("img-9")
        result shouldBe MomentImageAddResult.FULL
        next.mediaIds.size shouldBe MOMENT_MAX_IMAGES
    }

    @Test
    fun `move and remove keep the remaining order`() {
        val state = MomentComposerState(mediaIds = listOf("a", "b", "c"))
        state.moveImageDown("a").mediaIds shouldContainExactly listOf("b", "a", "c")
        state.moveImageUp("c").mediaIds shouldContainExactly listOf("a", "c", "b")
        state.moveImageUp("a").mediaIds shouldContainExactly listOf("a", "b", "c")
        state.removeImage("b").mediaIds shouldContainExactly listOf("a", "c")
    }

    @Test
    fun `specified audience needs at least one target`() {
        val empty = MomentComposerState(
            content = "x",
            audience = MomentAudienceChoice(MomentAudienceScope.SPECIFIED),
        )
        empty.validationError() shouldBe MomentComposerError.SPECIFIED_NEEDS_TARGET

        val filled = empty.withAudience(
            MomentAudienceChoice(MomentAudienceScope.SPECIFIED, listOf("acc-1")),
        )
        filled.validationError() shouldBe null
    }

    @Test
    fun `non specified audiences drop targets and targets are de-duplicated`() {
        MomentAudienceChoice(
            MomentAudienceScope.SELF_ONLY,
            listOf("acc-1"),
        ).normalized().targetAccountIds shouldBe emptyList()

        val specified = MomentAudienceChoice(
            MomentAudienceScope.SPECIFIED,
            listOf(" acc-1 ", "acc-1", "", "acc-2"),
        ).normalized()
        specified.targetAccountIds shouldContainExactly listOf("acc-1", "acc-2")
    }

    @Test
    fun `publish request omits audience for the contract default`() {
        val request = MomentComposerState(content = "hi").toPublishRequest()
        request.audience.shouldBeNull()
        request.content shouldBe "hi"

        val selfOnly = MomentComposerState(
            content = "hi",
            audience = MomentAudienceChoice(MomentAudienceScope.SELF_ONLY),
        ).toPublishRequest()
        selfOnly.audience?.scope shouldBe MomentAudienceScope.SELF_ONLY
    }

    @Test
    fun `draft request carries content and media but never a blank content`() {
        val mediaOnly = MomentComposerState(mediaIds = listOf("m-1")).toDraftRequest()
        mediaOnly.content.shouldBeNull()
        mediaOnly.mediaIds shouldContainExactly listOf("m-1")
    }

    @Test
    fun `restore re-applies limits and de-duplicates media`() {
        val restored = MomentComposerState.restore(
            content = "字".repeat(2_100),
            mediaIds = (0..11).map { "m-$it" } + "m-0",
            audience = MomentAudienceChoice(MomentAudienceScope.SPECIFIED, listOf("acc-1")),
        )
        restored.contentChars shouldBe 2_000
        restored.mediaIds.size shouldBe MOMENT_MAX_IMAGES
        restored.mediaIds.distinct().size shouldBe restored.mediaIds.size
    }
}
