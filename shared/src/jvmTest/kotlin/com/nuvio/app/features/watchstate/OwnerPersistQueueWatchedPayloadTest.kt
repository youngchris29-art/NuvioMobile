package com.nuvio.app.features.watchstate

import com.nuvio.app.core.account.AccountDataStores
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.spinUntil
import com.nuvio.app.core.storage.jvmSharedPreferences
import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.watchedPayloadKey
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * B-T4 (O1b D2): the queue over the watched payload type and the real watched storage. The model and
 * bound suites run the queue over an opaque payload; this pins that a stamped watched payload goes
 * through the same stage-then-rename path to the watched file with its stamp.
 */
class OwnerPersistQueueWatchedPayloadTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val account = AccountKey.Account("wq-queue-a")

    private fun erase() {
        jvmSharedPreferences(AccountDataStores.all.first { it.name == "WatchedStorage" }.androidPreferences!!).edit().clear().apply()
    }

    @BeforeTest fun setUp() {
        IdentityLocks.strictLockOrder = true
        erase()
    }

    @AfterTest fun tearDown() = erase()

    @Test
    fun aStampedWatchedPayloadIsWrittenToTheWatchedFileThroughTheQueue() {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val queue = OwnerPersistQueue<Int, StoredWatchedPayload>(
                "watched-test",
                scope,
                PersistWriter { request, writeId ->
                    WatchedStorage.stageKey(watchedPayloadKey(request.key), "w$writeId", json.encodeToString(request.payload))
                        ?.let(StagedWrite::of)
                },
            )
            val ref = ProfileRef(account, 1, Incarnation.Server("srv"))
            queue.open(1, 1, ref)
            val stamp = StoredOwnerStamp("account:wq-queue-a", "server:srv")
            queue.enqueue(PersistRequest(1, account, 1, StoredWatchedPayload(deltaCursorEventId = 9, owner = stamp), owner = ref))
            spinUntil(15_000) { WatchedStorage.loadKey(watchedPayloadKey(1)) != null && queue.accountsWithWork().isEmpty() }
            val written = json.decodeFromString<StoredWatchedPayload>(WatchedStorage.loadKey(watchedPayloadKey(1))!!)
            assertEquals(stamp, written.owner)
            assertEquals(9L, written.deltaCursorEventId)
            assertTrue(queue.accountsWithWork().isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
