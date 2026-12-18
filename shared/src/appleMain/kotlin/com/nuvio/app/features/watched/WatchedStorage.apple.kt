package com.nuvio.app.features.watched

import com.nuvio.app.core.storage.PayloadFileStore

/**
 * File-backed (Trakt-library / BUG-11 defect class — see [PayloadFileStore]): one string holding
 * every watched marker, growing with the full watch history.
 */
actual object WatchedStorage {
    private const val subdirectory = "Watched"


    actual fun loadPayload(profileId: Int): String? =
        PayloadFileStore.load(subdirectory, watchedPayloadKey(profileId))

    actual fun savePayload(profileId: Int, payload: String) {
        PayloadFileStore.save(subdirectory, watchedPayloadKey(profileId), payload)
    }

    actual fun loadKey(key: String): String? = PayloadFileStore.load(subdirectory, key)

    actual fun saveKey(key: String, payload: String): Boolean = PayloadFileStore.save(subdirectory, key, payload)

    internal actual fun stageKey(key: String, tag: String, payload: String): com.nuvio.app.core.storage.StagedPayload? =
        PayloadFileStore.stage(subdirectory, key, tag, payload)

    actual fun removeKey(key: String) = PayloadFileStore.remove(subdirectory, key)

    /** Sign-out cleanup (called by TvOsAccountDataCleaner). */
    fun deleteAll() = PayloadFileStore.deleteAll(subdirectory)
}
