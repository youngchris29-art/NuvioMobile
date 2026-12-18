package com.nuvio.app.features.watched

import com.nuvio.app.core.account.AccountDataStores
import com.nuvio.app.core.storage.jvmSharedPreferences
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** B-T3 (O1b D2): the watched store's key access, the rename split and the key `loadPayload` reads. */
class WatchedStorageStageKeyTest {
    private fun erase() {
        jvmSharedPreferences(AccountDataStores.all.first { it.name == "WatchedStorage" }.androidPreferences!!).edit().clear().apply()
    }

    @BeforeTest fun setUp() = erase()

    @AfterTest fun tearDown() = erase()

    @Test
    fun watchedPayloadKey_isTheKeyLoadPayloadReads() {
        WatchedStorage.savePayload(3, "RAW-3")
        assertEquals("RAW-3", WatchedStorage.loadKey(watchedPayloadKey(3)))
        assertTrue(WatchedStorage.saveKey(watchedPayloadKey(4), "RAW-4"))
        assertEquals("RAW-4", WatchedStorage.loadPayload(4))
    }

    @Test
    fun stageKey_writesNothingUntilItsRename_andDiscardLeavesTheOldFile() {
        val key = watchedPayloadKey(1)
        assertTrue(WatchedStorage.saveKey(key, "OLD"))
        val staged = assertNotNull(WatchedStorage.stageKey(key, "w1", "NEW"))
        staged.discard()
        assertEquals("OLD", WatchedStorage.loadKey(key))
        val renamed = assertNotNull(WatchedStorage.stageKey(key, "w2", "NEWER"))
        assertTrue(renamed.rename())
        assertEquals("NEWER", WatchedStorage.loadKey(key))
    }

    @Test
    fun removeKey_removesOnlyThatKey() {
        WatchedStorage.saveKey("a", "1")
        WatchedStorage.saveKey("b", "2")
        WatchedStorage.removeKey("a")
        assertNull(WatchedStorage.loadKey("a"))
        assertEquals("2", WatchedStorage.loadKey("b"))
    }
}
