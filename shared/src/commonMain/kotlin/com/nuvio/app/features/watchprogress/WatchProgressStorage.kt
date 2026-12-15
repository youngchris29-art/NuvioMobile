package com.nuvio.app.features.watchprogress

expect object WatchProgressStorage {
    fun loadPayload(profileId: Int): String?
    fun savePayload(profileId: Int, payload: String)

    /** Ownership spec 2.6.1, 2.10 (tvOS owner): a key in the same store; false on an IO error. */
    fun loadKey(key: String): String?
    fun saveKey(key: String, payload: String): Boolean
    fun removeKey(key: String)
}

/** The live payload key of [profileId] (the key [WatchProgressStorage.loadPayload] reads). */
internal fun watchProgressPayloadKey(profileId: Int): String = "watch_progress_payload_$profileId"
