package openchat.client.android.moments

import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentAudienceSpec
import openchat.contracts.model.MomentDraftSaveRequest
import openchat.contracts.model.MomentPublishRequest

/** FR-MOM-002 / FR-MOM-009 client-side mirrors of the server limits. */
const val MOMENT_MAX_CONTENT_CHARS: Int = 2_000
const val MOMENT_MAX_IMAGES: Int = 9

enum class MomentComposerError(val message: String) {
    EMPTY("动态内容和图片不能同时为空"),
    CONTENT_TOO_LONG("动态正文不能超过 2000 字"),
    TOO_MANY_IMAGES("最多只能选择 9 张图片"),
    SPECIFIED_NEEDS_TARGET("指定联系人受众至少需要选择一个账号"),
}

enum class MomentImageAddResult { ADDED, DUPLICATE, FULL, INVALID }

/**
 * Audience selection held by the composer. The server never echoes the target
 * account list (only scope + audience_version), so the targets chosen on this
 * device are remembered locally per account and replayed on restore.
 */
data class MomentAudienceChoice(
    val scope: MomentAudienceScope = MomentAudienceScope.ALL_CONTACTS,
    val targetAccountIds: List<String> = emptyList(),
) {
    /** De-duplicates and trims targets; non-specified scopes carry no targets. */
    fun normalized(): MomentAudienceChoice = when (scope) {
        MomentAudienceScope.SPECIFIED -> copy(
            targetAccountIds = targetAccountIds
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct(),
        )
        else -> copy(targetAccountIds = emptyList())
    }

    fun toSpec(): MomentAudienceSpec {
        val normalized = normalized()
        return MomentAudienceSpec(
            scope = normalized.scope,
            targetAccountIds = normalized.targetAccountIds,
        )
    }
}

/** Immutable composer snapshot; every edit returns a new state. */
data class MomentComposerState(
    val content: String = "",
    val mediaIds: List<String> = emptyList(),
    val audience: MomentAudienceChoice = MomentAudienceChoice(),
) {
    /** Character count by code point so CJK and emoji count as the user sees. */
    val contentChars: Int
        get() = content.codePointCount(0, content.length)

    val remainingChars: Int
        get() = (MOMENT_MAX_CONTENT_CHARS - contentChars).coerceAtLeast(0)

    val isEmpty: Boolean
        get() = content.isBlank() && mediaIds.isEmpty()

    /**
     * Caps input at the server limit instead of letting a publish fail later.
     * The counter still shows the remaining budget, so truncation is visible.
     */
    fun withContent(text: String): MomentComposerState =
        copy(content = truncateCodePoints(text, MOMENT_MAX_CONTENT_CHARS))

    fun withAudience(choice: MomentAudienceChoice): MomentComposerState =
        copy(audience = choice.normalized())

    /** Image order is the display order (FR-MOM-009); duplicates are refused. */
    fun addImage(mediaId: String): Pair<MomentComposerState, MomentImageAddResult> {
        val id = mediaId.trim()
        if (id.isEmpty()) return this to MomentImageAddResult.INVALID
        if (id in mediaIds) return this to MomentImageAddResult.DUPLICATE
        if (mediaIds.size >= MOMENT_MAX_IMAGES) return this to MomentImageAddResult.FULL
        return copy(mediaIds = mediaIds + id) to MomentImageAddResult.ADDED
    }

    fun removeImage(mediaId: String): MomentComposerState =
        copy(mediaIds = mediaIds - mediaId)

    fun moveImageUp(mediaId: String): MomentComposerState =
        moveImage(mediaId, -1)

    fun moveImageDown(mediaId: String): MomentComposerState =
        moveImage(mediaId, 1)

    private fun moveImage(mediaId: String, delta: Int): MomentComposerState {
        val index = mediaIds.indexOf(mediaId)
        if (index < 0) return this
        val target = index + delta
        if (target !in mediaIds.indices) return this
        val reordered = mediaIds.toMutableList()
        reordered[index] = reordered[target]
        reordered[target] = mediaId
        return copy(mediaIds = reordered)
    }

    /** Non-null error means publish/save must not proceed (FR-MOM-001 / 012). */
    fun validationError(): MomentComposerError? {
        if (isEmpty) return MomentComposerError.EMPTY
        if (contentChars > MOMENT_MAX_CONTENT_CHARS) return MomentComposerError.CONTENT_TOO_LONG
        if (mediaIds.size > MOMENT_MAX_IMAGES) return MomentComposerError.TOO_MANY_IMAGES
        val audience = audience.normalized()
        if (audience.scope == MomentAudienceScope.SPECIFIED && audience.targetAccountIds.isEmpty()) {
            return MomentComposerError.SPECIFIED_NEEDS_TARGET
        }
        return null
    }

    /**
     * `audience` is omitted for the contract default (all contacts); the
     * server resolves it from the live relation state at publish time.
     */
    fun toPublishRequest(): MomentPublishRequest {
        val normalized = audience.normalized()
        return MomentPublishRequest(
            content = content.takeIf { it.isNotBlank() },
            mediaIds = mediaIds,
            audience = if (normalized.scope == MomentAudienceScope.ALL_CONTACTS) {
                null
            } else {
                normalized.toSpec()
            },
        )
    }

    /** Draft carries no audience field (contract); targets live in local memory. */
    fun toDraftRequest(): MomentDraftSaveRequest =
        MomentDraftSaveRequest(
            content = content.takeIf { it.isNotBlank() },
            mediaIds = mediaIds,
        )

    companion object {
        /** Restores a persisted draft, applying the same limits as fresh input. */
        fun restore(
            content: String,
            mediaIds: List<String>,
            audience: MomentAudienceChoice,
        ): MomentComposerState {
            val unique = mediaIds.map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .take(MOMENT_MAX_IMAGES)
            return MomentComposerState(
                content = truncateCodePoints(content, MOMENT_MAX_CONTENT_CHARS),
                mediaIds = unique,
                audience = audience.normalized(),
            )
        }

        private fun truncateCodePoints(text: String, max: Int): String {
            if (text.codePointCount(0, text.length) <= max) return text
            return text.substring(0, text.offsetByCodePoints(0, max))
        }
    }
}
