package com.nuvio.app.features.player.external

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.ProfileRef
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * O2 B1b, T-B29 (d) (spec 2.6.12 item 1): the hand-off's saved owner survives the session's JSON round
 * trip for each account and incarnation shape, a key that does not parse gives no owner, and the
 * record's text shows the slot only. Ids are made up.
 */
class ExternalOwnerRecordTest {
    private val json = Json { ignoreUnknownKeys = true }

    private val owners = listOf(
        PlaybackOwner(ProfileRef(AccountKey.Account("user-fake"), 2, Incarnation.Server("srv-fake-2"))),
        PlaybackOwner(ProfileRef(AccountKey.Account("user-fake"), 3, Incarnation.Guest)),
        PlaybackOwner(ProfileRef(AccountKey.Guest("guest-fake"), 4, Incarnation.Server("srv-fake-4"))),
        PlaybackOwner(ProfileRef(AccountKey.None, 1, Incarnation.Guest)),
    )

    @Test
    fun theOwnerSurvivesTheSessionsJsonRoundTrip() {
        for (owner in owners) {
            val session = ExternalPlaybackSession(
                id = "session-fake", playerId = "infuse", sourceUrl = "https://example.invalid/film.mkv",
                playbackSession = com.nuvio.app.features.watchprogress.WatchProgressPlaybackSession(
                    profileId = owner.ref.slot, contentType = "movie", parentMetaId = "tt1", parentMetaType = "movie",
                    videoId = "tt1", title = "Film",
                ),
                durationMs = 1L, owner = ExternalOwnerRecord.of(owner),
            )
            val back = json.decodeFromString<ExternalPlaybackSession>(json.encodeToString(session))
            assertEquals(owner, back.owner?.toOwner(), "round trip of $owner")
        }
    }

    @Test
    fun aKeyThatDoesNotParseGivesNoOwnerAndANullKeyIsNoAccount() {
        assertNull(ExternalOwnerRecord(accountKey = "not-a-key-fake", slot = 1, serverId = "srv-fake").toOwner())
        assertEquals(AccountKey.None, ExternalOwnerRecord(accountKey = null, slot = 1, serverId = null).toOwner()?.ref?.account)
    }

    @Test
    fun theRecordsTextShowsTheSlotOnly() {
        val record = ExternalOwnerRecord.of(owners.first())
        assertEquals("ExternalOwnerRecord(slot=2)", record.toString())
        assertFalse("user-fake" in record.toString() || "srv-fake" in record.toString())
    }
}
