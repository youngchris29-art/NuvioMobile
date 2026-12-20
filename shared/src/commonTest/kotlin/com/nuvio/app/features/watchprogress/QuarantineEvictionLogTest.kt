package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * O3a-log I4 (brief 3.5): the quarantine's eviction line reads its entry from a **loaded** index,
 * whose `stamp`, `forRef` and `rule` are free persisted strings; the line prints none of them. The
 * index holds a full slot whose oldest copy carries made-up markers in all three; a new quarantine
 * exceeds the bound and evicts it. A recording writer added to Kermit's global config sees the
 * quarantine's own `withTag` logger (S3, the pattern of ProgressCollectorSurvivesFailedEmissionTest);
 * it is removed in `finally`. The quarantined line is read too: it names a closed rule word.
 */
class QuarantineEvictionLogTest {
    private val files = mutableMapOf<String, String>()
    private val store = QuarantineStore(
        directory = "O3aLogTest",
        indexKey = "o3a_log_quarantine_index",
        liveKey = { "o3a_log_live_$it" },
        load = { files[it] },
        save = { key, raw -> files[key] = raw; true },
        remove = { files.remove(it) },
    )
    private val quarantine = PayloadQuarantine(store)

    private val lines = mutableListOf<String>()
    private val writer = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.startsWith("[WatchState] quarantine")) lines += message
        }
    }

    @Test
    fun theEvictionLinePrintsNoStoredString() {
        val slot = 1
        val now = 40L * 86_400_000
        val index = buildMap {
            put("o3a_log_copy_oldest", QuarantineEntry(slot, stamp = "account:SECRET", forRef = "SECRET", rule = "SECRET", writtenAt = 1_000L, entries = 2))
            for (i in 1 until quarantine.MAX_PER_SLOT) {
                put("o3a_log_copy_$i", QuarantineEntry(slot, stamp = "account/server", forRef = "account", rule = "L1", writtenAt = 2_000L + i, entries = 1))
            }
        }
        index.keys.forEach { files[it] = "{}" }
        files[store.indexKey] = Json.encodeToString(MapSerializer(String.serializer(), QuarantineEntry.serializer()), index)
        files[store.liveKey(slot)] = "{\"entries\":[]}"

        Logger.addLogWriter(writer)
        try {
            val stamp = FileStamp(AccountKey.Account("other7f3aSECRET"), Incarnation.Server("srv5e2aSECRET"))
            val ref = ProfileRef(AccountKey.Account("user7f3aSECRET"), slot, Incarnation.Server("srv9c1bSECRET"))
            assertTrue(quarantine.quarantine(slot, stamp, ref, entries = 0, nowEpochMs = now), "the quarantine ran")
        } finally {
            Logger.setLogWriters(Logger.config.logWriterList.filter { it !== writer })
        }

        assertTrue("o3a_log_copy_oldest" !in files, "the oldest copy was evicted")
        val evicted = lines.filter { it.contains("oldest copy evicted") }
        assertTrue(evicted.size == 1, "the eviction line occurred once; ${evicted.size} seen")
        val quarantined = lines.filter { it.startsWith("[WatchState] quarantined slot=") }
        assertTrue(quarantined.size == 1, "the quarantined line occurred once; ${quarantined.size} seen")
        assertTrue(quarantined.single().contains("(rule L1)"), "the quarantined line names the closed rule word")
        (evicted + quarantined).forEach { line ->
            listOf("SECRET", "account:", "stamp").forEach { marker ->
                assertTrue(marker !in line, "a quarantine line carries $marker: ${line.replace("SECRET", "<marker>")}")
            }
        }
    }
}
