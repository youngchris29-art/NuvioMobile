package com.nuvio.app.features.plugins

import com.nuvio.app.core.storage.PayloadFileStore
import com.nuvio.app.core.storage.PeekedPayload
import com.nuvio.app.core.storage.StagedPayload

/**
 * File-backed storage for per-profile plugin state. The payload embeds every scraper's JS
 * source, and CFPreferences aborts the process outright once an app's defaults plist crosses
 * ~4 MB (`__CFPREFERENCES_HAS_DETECTED_THIS_APP_TRYING_TO_STORE_TOO_MUCH_DATA__`), so this
 * data must never go through NSUserDefaults.
 *
 * One more [PayloadFileStore] subdirectory (`PluginState`, files `plugins_state_<profileId>.json`,
 * the same layout this object wrote on its own before 2026-10-29): the store resolves the
 * tvOS-safe root, drops the legacy `plugins_state_<profileId>` defaults value once a write landed,
 * and logs a failed write once per launch instead of dropping it on the floor.
 */
internal object PluginStateFiles {
    private const val subdirectory = "PluginState"

    private fun key(profileId: Int) = "plugins_state_$profileId"

    fun peek(profileId: Int): PeekedPayload? = PayloadFileStore.peek(subdirectory, key(profileId))

    /** Null when the write did not land; the store has already logged why. The old files go after the rename. */
    fun stage(profileId: Int, tag: String, payload: String): StagedPayload? =
        PayloadFileStore.stage(subdirectory, key(profileId), tag, payload)?.let { staged ->
            StagedPayload(
                rename = { staged.rename().also { if (it) PayloadFileStore.removeOldFiles(subdirectory, key(profileId)) } },
                discard = staged.discard,
            )
        }

    fun deleteAll() = PayloadFileStore.deleteAll(subdirectory)
}
