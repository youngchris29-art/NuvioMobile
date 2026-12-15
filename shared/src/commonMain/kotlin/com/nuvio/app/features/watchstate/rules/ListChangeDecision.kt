package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.watchstate.ListedRow
import com.nuvio.app.features.watchstate.LoadState

/*
 * Ownership spec rev 7, section 2.10: a published profile list leaves the load as it is, or shows
 * the loaded profile replaced or gone. Pure; run inside the publishing commit section.
 */

enum class ListChange { None, Replaced, SlotGone }

object ListChangeDecision {
    /** Ordered: not Loaded → None; slot not listed → SlotGone; incarnation differs or became blank → Replaced; otherwise None. */
    fun decide(load: LoadState, list: List<ListedRow>): ListChange {
        if (load !is LoadState.Loaded) return ListChange.None
        val row = list.firstOrNull { it.slot == load.ref.slot } ?: return ListChange.SlotGone
        return if (row.incarnation != load.ref.incarnation) ListChange.Replaced else ListChange.None
    }
}
