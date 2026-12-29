package com.nuvio.app.features.watched

/**
 * What an unmark sends to the trackers. A provider's extra keys are alternate ids it reports beside its
 * records, and an unmark drops them locally, so one that had no stored record of its own is still sent:
 * otherwise the next pull brings the mark back.
 */
internal object UnmarkDeletes {
    /**
     * One item an unmark was asked for: the [stored] record it removed, and whether its key was among the
     * provider's extra keys when the call started ([inExtraKeys]).
     */
    data class Requested(val item: WatchedItem, val stored: WatchedItem?, val inExtraKeys: Boolean)

    /** The records and items to delete, each key once; [isProviderSource] is false for Nuvio Sync. */
    fun decide(requested: List<Requested>, isProviderSource: Boolean): List<WatchedItem> {
        val held = requested.mapNotNull { it.stored ?: it.item.takeIf { _ -> isProviderSource && it.inExtraKeys } }
        // Nothing here knew the title, but the provider still can: ask for all of it, or the unmark reverts.
        val sent = if (held.isEmpty() && isProviderSource) requested.map { it.item } else held
        return sent.distinctBy { watchedItemKey(it.type, it.id, it.season, it.episode) }
    }
}
