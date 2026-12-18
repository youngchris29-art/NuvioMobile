package com.nuvio.app.features.watched

expect object WatchedStorage {
    fun loadPayload(profileId: Int): String?
    fun savePayload(profileId: Int, payload: String)

    /** Ownership spec 2.6.1, 2.10 (tvOS owner): a key in the same store; false on an IO error. */
    fun loadKey(key: String): String?
    fun saveKey(key: String, payload: String): Boolean

    /** 2.6.1 Q13: [saveKey] split at its rename, the temporary file named by [tag]; null on an IO error. */
    internal fun stageKey(key: String, tag: String, payload: String): com.nuvio.app.core.storage.StagedPayload?
    fun removeKey(key: String)
}

/** The live payload key of [profileId] (the key [WatchedStorage.loadPayload] reads). */
internal fun watchedPayloadKey(profileId: Int): String = "watched_payload_$profileId"
