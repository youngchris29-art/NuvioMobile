package com.nuvio.app.features.profiles

import com.nuvio.app.core.identity.CredentialContext

/**
 * Seam that lets the shared (UI-free) [ProfileRepository] fan out profile-lifecycle events
 * to the ~24 feature repositories — most of which still live in composeApp — without
 * ProfileRepository importing them (which would re-introduce the god-object dependency knot
 * and block its move to :shared).
 *
 * composeApp installs an adapter at startup that holds the exact, ordered fan-out. A target
 * with no adapter installed (e.g. tvOS today) gets the no-op default.
 */
interface ProfileLifecycleCoordinator {
    /** Active profile switched to [profileIndex] — refresh every profile-scoped repository. */
    fun onProfileSelected(profileIndex: Int)

    /**
     * Fork (scope identity, W2): the same fan-out for the identity barrier, reporting the names of
     * the must-succeed steps that failed (empty = every one completed). The default runs
     * [onProfileSelected] and reports nothing, so composeApp's adapter compiles unchanged.
     */
    fun onProfileSelectedChecked(profileIndex: Int): List<String> {
        onProfileSelected(profileIndex)
        return emptyList()
    }

    /** Spec 2.6.2 (O1a r5): the barrier's fan-out, with the context its credential steps load under. */
    fun onProfileSelectedChecked(profileIndex: Int, credentials: CredentialContext): List<String> =
        onProfileSelectedChecked(profileIndex)

    /** Cached profiles were loaded from disk before any network pull. */
    fun onProfilesCached()
}

object ProfileLifecycleProvider {
    var coordinator: ProfileLifecycleCoordinator = object : ProfileLifecycleCoordinator {
        override fun onProfileSelected(profileIndex: Int) {}
        override fun onProfilesCached() {}
    }
}
