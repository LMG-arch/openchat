package openchat.client.android.moments

import openchat.contracts.model.MomentAudienceScope
import openchat.contracts.model.MomentView

/**
 * Pure feed/list rules for moments (FR-MOM-004 / 005). Lists are ordered by
 * publish time descending; the moment id is the tie-breaker so two pages can
 * never flip relative order between refreshes.
 */
object MomentFeed {
    fun sort(items: List<MomentView>): List<MomentView> =
        items.sortedWith(
            compareByDescending<MomentView> { it.createdAt }
                .thenByDescending { it.momentId },
        )

    /**
     * Merges a server page into the loaded list. The incoming copy wins, so a
     * changed audience_version or edited view replaces the stale row.
     */
    fun merge(current: List<MomentView>, page: List<MomentView>): List<MomentView> {
        val byId = LinkedHashMap<String, MomentView>()
        current.forEach { byId[it.momentId] = it }
        page.forEach { byId[it.momentId] = it }
        return sort(byId.values.toList())
    }

    fun upsert(current: List<MomentView>, moment: MomentView): List<MomentView> {
        val byId = LinkedHashMap<String, MomentView>()
        current.forEach { byId[it.momentId] = it }
        byId[moment.momentId] = moment
        return sort(byId.values.toList())
    }

    fun remove(current: List<MomentView>, momentId: String): List<MomentView> =
        current.filterNot { it.momentId == momentId }

    /** Only the author may change audience or delete (FR-MOM-006 / 014). */
    fun isAuthor(view: MomentView, selfAccountId: String?): Boolean =
        selfAccountId != null && view.authorAccountId == selfAccountId

    /** Audience echo: the server only returns the scope, never the target list. */
    fun audienceLabel(scope: MomentAudienceScope): String = when (scope) {
        MomentAudienceScope.ALL_CONTACTS -> "全部联系人"
        MomentAudienceScope.SPECIFIED -> "指定联系人"
        MomentAudienceScope.SELF_ONLY -> "仅自己"
    }

    fun audienceLabel(view: MomentView): String = audienceLabel(view.audienceScope)

    fun audienceLabel(choice: MomentAudienceChoice): String {
        val normalized = choice.normalized()
        return if (normalized.scope == MomentAudienceScope.SPECIFIED) {
            "指定联系人（${normalized.targetAccountIds.size} 人）"
        } else {
            audienceLabel(normalized.scope)
        }
    }

    /** Image count summary; media refs arrive ordered by position. */
    fun mediaSummary(view: MomentView): String =
        if (view.media.isEmpty()) "" else "图片 ${view.media.size} 张"
}
