package com.nuvio.app.features.watched

import android.content.Context
import android.content.SharedPreferences

actual object WatchedStorage {
    private const val preferencesName = "nuvio_watched"

    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    }

    actual fun loadPayload(profileId: Int): String? =
        preferences?.getString(watchedPayloadKey(profileId), null)

    actual fun savePayload(profileId: Int, payload: String) {
        preferences
            ?.edit()
            ?.putString(watchedPayloadKey(profileId), payload)
            ?.apply()
    }

    actual fun loadKey(key: String): String? = preferences?.getString(key, null)

    actual fun saveKey(key: String, payload: String): Boolean {
        val editor = preferences?.edit() ?: return false
        editor.putString(key, payload).apply()
        return true
    }

    // Never reached: the only caller is the watched queue's writer, every enqueue is barrier-mode only, and
    // barrier mode is set only in appleMain (TvOsProviderInstaller); a reach would be one failed write, logged.
    internal actual fun stageKey(key: String, tag: String, payload: String): com.nuvio.app.core.storage.StagedPayload? =
        throw UnsupportedOperationException("WatchedStorage.stageKey is tvOS barrier mode only")

    actual fun removeKey(key: String) {
        preferences?.edit()?.remove(key)?.apply()
    }
}
