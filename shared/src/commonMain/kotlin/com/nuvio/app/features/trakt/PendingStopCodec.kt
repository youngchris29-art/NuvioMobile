package com.nuvio.app.features.trakt

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/*
 * O2 Stage B, B1a (docs/batch-open-reports-spec-o2.md 2.3 R5, 2.6.5): the Trakt queue's read, pure.
 * It never writes: a corrupt payload is erased only by the profile's next admitted queue write (I11).
 * Fork-only.
 */

/** What one slot's stored payload decodes to. */
sealed interface PendingStopRead {
    data object Empty : PendingStopRead
    data class Decoded(val entries: List<TraktPendingScrobbleStop>) : PendingStopRead
    data object Corrupt : PendingStopRead
}

object PendingStopCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(TraktPendingScrobbleStop.serializer())

    /**
     * [raw] for [profileId]: null or blank is `Empty`; undecodable is `Corrupt`. Rows of another slot
     * are dropped (as at TPS:278), and of entries equal in key the first is kept (2.6.5).
     */
    fun decode(raw: String?, profileId: Int): PendingStopRead {
        if (raw.isNullOrBlank()) return PendingStopRead.Empty
        val entries = try {
            json.decodeFromString(serializer, raw)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return PendingStopRead.Corrupt
        }
        return PendingStopRead.Decoded(entries.filter { it.profileId == profileId }.distinctBy { it.key })
    }

    fun encode(entries: List<TraktPendingScrobbleStop>): String = json.encodeToString(serializer, entries)
}
