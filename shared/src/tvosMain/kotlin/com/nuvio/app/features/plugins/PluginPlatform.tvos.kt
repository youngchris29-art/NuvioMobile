package com.nuvio.app.features.plugins

import com.nuvio.app.core.storage.PeekedPayload
import com.nuvio.app.core.storage.StagedPayload
import platform.Foundation.NSUserDefaults
import platform.Foundation.timeIntervalSince1970

internal object PluginStorage {
    // Plugin state lives in files (PluginStateFiles over PayloadFileStore): the payload embeds
    // scraper JS and CFPreferences kills the app past ~4 MB of defaults. Reading writes nothing;
    // what earlier builds left goes once a write landed.
    fun peekState(slot: Int): PeekedPayload? = PluginStateFiles.peek(slot)

    fun stageState(slot: Int, tag: String, payload: String): StagedPayload? = PluginStateFiles.stage(slot, tag, payload)

    fun loadScraperSettings(scraperId: String): String? =
        NSUserDefaults.standardUserDefaults.stringForKey("settings_${scraperId}")

    fun saveScraperSettings(scraperId: String, payload: String) {
        NSUserDefaults.standardUserDefaults.setObject(
            payload,
            forKey = "settings_${scraperId}",
        )
    }
}

// Deliberately "ios", not "tvos": plugin manifests gate scrapers via supportedPlatforms /
// disabledPlatforms lists that only know "android"/"ios" — reporting "tvos" would filter out
// every scraper. The tvOS runtime is API-identical to the iOS one (QuickJS + same bridges).
internal fun currentPluginPlatform(): String = "ios"

internal fun currentEpochMillis(): Long =
    (platform.Foundation.NSDate().timeIntervalSince1970 * 1000.0).toLong()
