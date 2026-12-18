package com.nuvio.app.testing

import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.simkl.SimklAuthRepository
import com.nuvio.app.features.simkl.SimklAuthStorage
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.trakt.TraktSettingsStorage

/**
 * The one list of persisted sign-in and source keys a test may leave behind (O1a r5, 2026-12-16).
 *
 * On the tvOS simulator these are real NSUserDefaults (the MDBList one the Keychain) and outlive
 * the test process, so a seed a killed run never cleared signs a provider in for every later run;
 * on the JVM they live for the whole test process, across classes. A class that seeds any of them
 * calls [blank] in `@BeforeTest` and `@AfterTest`; a fixture that assumes the defaults (no sign-in,
 * the default watch-progress source) calls it in its own setup before it loads anything.
 *
 * Test-only. Blanks storage first, then drops the in-memory copies so the next load reads the
 * blanked storage.
 */
object PersistedSignInKeys {
    /** The slots the suites use. */
    val ALL_SLOTS: List<Int> = listOf(1, 2, 3, 4)

    /**
     * [owner] names the calling class in the one line printed when a key was not blank on entry,
     * so a leftover names the run that found it.
     */
    fun blank(owner: String, slots: List<Int> = ALL_SLOTS) {
        val saved = ActiveProfileProvider.provider
        try {
            for (slot in slots) {
                ActiveProfileProvider.provider = ActiveProfileIdProvider { slot }
                val leftovers = buildList {
                    if (!TraktAuthStorage.loadPayload(slot).isNullOrBlank()) add("trakt_auth")
                    if (!TraktSettingsStorage.loadPayload().isNullOrBlank()) add("trakt_settings")
                    if (!SimklAuthStorage.loadPayload(slot).isNullOrBlank()) add("simkl_auth")
                }
                if (leftovers.isNotEmpty()) println("[PersistedSignInKeys] $owner found a leftover on slot $slot: $leftovers")
                // Trakt sign-in, per slot.
                TraktAuthStorage.savePayload(slot, "")
                // Trakt settings (the watch-progress source among them): keyed by the active profile.
                TraktSettingsStorage.savePayload("")
                // Simkl sign-in, per slot.
                SimklAuthStorage.removeProfile(slot)
                // MDBList sign-in, per slot. The test simulator's Keychain refuses (-25291): nothing
                // can have been stored there either, so a refusal is not an error here.
                runCatching { PlatformMdbListAuthPersistence.write(slot, null) }
            }
        } finally {
            ActiveProfileProvider.provider = saved
        }
        forgetPersistedSignInKeys(slots)
        TraktAuthRepository.clearLocalState()
        TraktSettingsRepository.clearLocalState()
        SimklAuthRepository.clearLocalState()
    }

    /**
     * O1b (2026-12-18): the stored tracking settings (the watch-progress source among them) blanked
     * on every slot, and the repository's memory reset to its defaults (requested source TRAKT).
     * Sign-ins are untouched, so a class may seed one before calling this. A source an earlier
     * class stored can then never come back through a later load of the settings.
     */
    fun blankTrackingSettings(owner: String, slots: List<Int> = ALL_SLOTS) {
        val saved = ActiveProfileProvider.provider
        try {
            for (slot in slots) {
                ActiveProfileProvider.provider = ActiveProfileIdProvider { slot }
                if (!TraktSettingsStorage.loadPayload().isNullOrBlank()) {
                    println("[PersistedSignInKeys] $owner found a leftover on slot $slot: [trakt_settings]")
                }
                TraktSettingsStorage.savePayload("")
            }
        } finally {
            ActiveProfileProvider.provider = saved
        }
        TraktSettingsRepository.clearLocalState()
    }
}

/** O1a r6: removes the keys [PersistedSignInKeys.blank] emptied and forces the write-back (Apple); no-op on the JVM. */
expect fun forgetPersistedSignInKeys(slots: List<Int>)
