package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.ListedRow
import com.nuvio.app.features.watchstate.LoadState

/*
 * Ownership spec rev 7, section 2.10: a published profile list leaves the load as it is, or shows
 * the loaded profile replaced or gone. Pure; run inside the publishing commit section.
 */

enum class ListChange { None, Replaced, SlotGone, StampedOther }

object ListChangeDecision {
    /**
     * Ordered: not Loaded → None; (O1b2 D11) a load installed under an unstamped list, the list now stamped for
     * another account ([listAccount]) → StampedOther; slot not listed → SlotGone; incarnation differs or became
     * blank → Replaced; otherwise None.
     */
    fun decide(load: LoadState, list: List<ListedRow>, listAccount: AccountKey? = null): ListChange {
        if (load !is LoadState.Loaded) return ListChange.None
        if (!load.listStamped && listAccount != null && listAccount != load.ref.account) return ListChange.StampedOther
        val row = list.firstOrNull { it.slot == load.ref.slot } ?: return ListChange.SlotGone
        return if (row.incarnation != load.ref.incarnation) ListChange.Replaced else ListChange.None
    }
}
