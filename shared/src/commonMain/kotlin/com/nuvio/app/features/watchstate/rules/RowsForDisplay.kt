package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef

/*
 * Ownership spec rev 7, section 2.15 (invariant I2): the rows a screen may show. Pure. The screen
 * passes the profile it renders its header from (one value of ProfileRepository.state); the rows
 * are shown only if the owner's publication names that same profile.
 */

/**
 * The profile a frame displays: the slot and incarnation of its header row, and the account of the
 * list it came from (null when that list carries no token).
 */
data class DisplayedIdentity(val account: AccountKey?, val slot: Int, val incarnation: Incarnation?)

enum class RowsVerdict { Show, Empty }

object RowsForDisplay {
    /**
     * [baseMode]: composeApp, where the view mirrors the base flows with a null ref and every row
     * is returned unfiltered (OW16). In barrier mode, ordered: no published ref, or nothing
     * displayed → Empty; another slot → Empty; another or missing incarnation → Empty (guests:
     * any guest row of the slot matches, AJ); a list token naming another account → Empty;
     * otherwise Show.
     */
    fun decide(baseMode: Boolean, viewRef: ProfileRef?, displayed: DisplayedIdentity?): RowsVerdict {
        if (baseMode) return RowsVerdict.Show
        if (viewRef == null || displayed == null) return RowsVerdict.Empty
        if (displayed.slot != viewRef.slot) return RowsVerdict.Empty
        if (displayed.incarnation == null || displayed.incarnation != viewRef.incarnation) return RowsVerdict.Empty
        if (displayed.account != null && displayed.account != viewRef.account) return RowsVerdict.Empty
        return RowsVerdict.Show
    }
}
