package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Ownership spec 2.15 and T32 (Kotlin half, I2): a frame renders its header from one value of the
 * profile state and its rows from one value of the owner's view. Every pairing of the two values
 * (that is, every order in which the two flows can deliver) either shows the rows of the header's
 * own profile or shows none. O1b B-T9 (Kotlin half, D8): the same for the watched part and its
 * per-title reads, which are empty or false unless RowsForDisplay says Show.
 */
class WatchViewDisplayTest {
    private val account = AccountKey.Account("user-view")
    private val other = AccountKey.Account("user-other")
    private val token = AccountToken(account, 1)

    private fun row(slot: Int, id: String, name: String) = NuvioProfile(id = id, profileIndex = slot, name = name)

    private fun state(rows: List<NuvioProfile>, active: Int?, listToken: AccountToken? = token) = ProfileState(
        profiles = rows,
        activeProfile = rows.firstOrNull { it.profileIndex == active },
        isLoaded = true,
        listToken = listToken,
    )

    private fun view(ref: ProfileRef?, label: String, seq: Long = 1) =
        WatchView(ref, seq, fakeUi(listOf("v-$label")), baseMode = false, watched = fakeWatched(listOf("w-$label")))

    private fun refOf(row: NuvioProfile, acct: AccountKey = account) = checkNotNull(ProfileRef.of(acct, row))

    /** The oracle, written from the ids alone: the same slot and the same server id (and account, when the list names one). */
    private fun expectedShow(view: WatchView, state: ProfileState): Boolean {
        val ref = view.ref ?: return false
        val active = state.activeProfile ?: return false
        if (active.profileIndex != ref.slot) return false
        state.listToken?.account?.let { if (it != ref.account) return false }
        return when (val incarnation = ref.incarnation) {
            is Incarnation.Server -> active.id.isNotBlank() && incarnation.id == active.id
            Incarnation.Guest -> true // any guest row of the slot matches (AJ)
        }
    }

    private fun checkEveryPairing(scenario: String, states: List<ProfileState>, views: List<WatchView>) {
        for ((si, s) in states.withIndex()) for ((vi, v) in views.withIndex()) {
            val displayed = WatchStateOwner.displayedActive(s)
            val rows = v.progressRows(displayed)
            val expected = expectedShow(v, s)
            val where = "$scenario: state #$si with view #$vi"
            val probe = v.progress.entries.firstOrNull()?.videoId ?: "none"
            assertEquals(expected, v.shows(displayed), where)
            if (expected) {
                assertSame(v.progress, rows, "$where shows the rows of its own profile")
                assertNotNull(v.progressForVideo(displayed, probe), "$where: the per-title read agrees")
            } else {
                assertTrue(rows.entries.isEmpty(), "$where must show no rows")
                assertNull(v.progressForVideo(displayed, probe), "$where: no per-title read either")
            }
            // D8: the watched part follows the same verdict, rows and per-title reads alike.
            val watchedProbe = v.watched.items.firstOrNull()?.id ?: "none"
            val watched = v.watchedRows(displayed)
            if (expected) {
                assertSame(v.watched, watched, "$where shows the watched rows of its own profile")
                assertTrue(v.isWatched(displayed, watchedProbe, "movie"), "$where: isWatched agrees")
                assertTrue(v.isFullyWatchedSeries(displayed, watchedProbe, "series"), "$where: isFullyWatchedSeries agrees")
            } else {
                assertTrue(watched.items.isEmpty() && watched.watchedKeys.isEmpty() && watched.fullyWatchedSeriesKeys.isEmpty(), "$where must show no watched rows")
                assertTrue(!v.isWatched(displayed, watchedProbe, "movie"), "$where: isWatched is false")
                assertTrue(!v.isFullyWatchedSeries(displayed, watchedProbe, "series"), "$where: isFullyWatchedSeries is false")
            }
            // Never one profile's rows under another's header.
            if (rows.entries.isNotEmpty()) {
                val ref = checkNotNull(v.ref)
                val header = checkNotNull(displayed).profile
                assertEquals(ref.slot, header.profileIndex, "$where: slot")
                (ref.incarnation as? Incarnation.Server)?.let { assertEquals(it.id, header.id, "$where: server id") }
            }
        }
    }

    @Test
    fun aSwitchNeverPairsOneProfilesRowsWithTheOthersHeader() {
        val a = row(1, "srv-a", "A")
        val b = row(2, "srv-b", "B")
        val states = listOf(state(listOf(a, b), 1), state(listOf(a, b), 2))
        val views = listOf(view(refOf(a), "a"), view(refOf(b), "b", 2), WatchView.empty(2, baseMode = false))
        checkEveryPairing("switch", states, views)
        // The matched pairs show, the crossed ones do not.
        assertSame(views[0].progress, views[0].progressRows(WatchStateOwner.displayedActive(states[0])))
        assertTrue(views[0].progressRows(WatchStateOwner.displayedActive(states[1])).entries.isEmpty())
        assertTrue(views[1].progressRows(WatchStateOwner.displayedActive(states[0])).entries.isEmpty())
    }

    @Test
    fun aReplacementNeverShowsTheOldProfilesRowsUnderTheNewHeader() {
        val old = row(1, "srv-old", "Kid")
        val recreated = row(1, "srv-new", "Kid")
        val states = listOf(state(listOf(old), 1), state(listOf(recreated), 1))
        val views = listOf(view(refOf(old), "old"), view(refOf(recreated), "new", 2), WatchView.empty(1, baseMode = false))
        checkEveryPairing("replacement", states, views)
        // Same slot, same name, other id: still no rows.
        assertTrue(views[0].progressRows(WatchStateOwner.displayedActive(states[1])).entries.isEmpty())
        assertTrue(views[1].progressRows(WatchStateOwner.displayedActive(states[0])).entries.isEmpty())
    }

    @Test
    fun aListPulledAheadOfTheOwnerShowsNoRowsUntilTheOwnerCatchesUp() {
        val a = row(1, "srv-a", "A")
        val ahead = row(1, "srv-a-recreated", "A")
        val states = listOf(
            state(listOf(a), 1),
            state(listOf(ahead), 1), // the pulled list, before the owner held and reloaded
            state(listOf(a), 1, AccountToken(other, 1)), // another account's list for the same row
            state(listOf(a), 1, listToken = null), // a list with no token (not stamped): the account check is skipped
        )
        val views = listOf(view(refOf(a), "a"), WatchView.empty(2, baseMode = false), view(refOf(ahead), "ahead", 3))
        checkEveryPairing("list ahead", states, views)
        assertTrue(views[0].progressRows(WatchStateOwner.displayedActive(states[1])).entries.isEmpty())
        assertTrue(views[0].progressRows(WatchStateOwner.displayedActive(states[2])).entries.isEmpty(), "another account's list")
        assertSame(views[0].progress, views[0].progressRows(WatchStateOwner.displayedActive(states[3])))
    }

    @Test
    fun aClearShowsNoRowsWhateverTheHeader() {
        val a = row(1, "srv-a", "A")
        val states = listOf(state(listOf(a), 1), state(emptyList(), null), state(listOf(a), null))
        val views = listOf(WatchView.empty(5, baseMode = false), view(refOf(a), "a"))
        checkEveryPairing("clear", states, views)
        // No header at all (null displayed profile): empty rows in barrier mode, for every view.
        views.forEach { assertTrue(it.progressRows(null).entries.isEmpty()) }
        views.forEach { assertTrue(it.watchedRows(null).items.isEmpty()) }
        assertTrue(!views[1].shows(null))
    }

    @Test
    fun guestRowsMatchAnyGuestRowOfTheSlot() {
        val guestToken = AccountToken(AccountKey.None, 0)
        val g1 = row(1, "", "Guest")
        val g1other = row(1, "", "Renamed guest")
        val g2 = row(2, "", "Guest 2")
        val ref = ProfileRef(AccountKey.None, 1, Incarnation.Guest)
        val states = listOf(state(listOf(g1, g2), 1, guestToken), state(listOf(g1other, g2), 1, guestToken), state(listOf(g1, g2), 2, guestToken))
        val views = listOf(view(ref, "guest"), WatchView.empty(1, baseMode = false))
        checkEveryPairing("guest", states, views)
        assertSame(views[0].progress, views[0].progressRows(WatchStateOwner.displayedActive(states[1])))
        assertTrue(views[0].progressRows(WatchStateOwner.displayedActive(states[2])).entries.isEmpty())
    }

    @Test
    fun watchedReadsMatchTheRepositorysKeyShapes() {
        val a = row(1, "srv-a", "A")
        val shown = WatchStateOwner.displayedActive(state(listOf(a), 1))
        val watched = com.nuvio.app.features.watched.WatchedUiState(
            watchedKeys = setOf(
                com.nuvio.app.features.watched.watchedItemKey("movie", "tt1"),
                com.nuvio.app.features.watched.watchedItemKey("series", "tt2", 1, 3),
            ),
            fullyWatchedSeriesKeys = setOf(com.nuvio.app.features.watched.watchedItemKey("series", "tt2")),
        )
        val v = WatchView(refOf(a), 1, fakeUi(emptyList()), baseMode = false, watched = watched)
        // Type aliases resolve as WatchedRepository.isWatched does ("film" is a movie, "show" a series).
        assertTrue(v.isWatched(shown, "tt1", "film"))
        assertTrue(v.isWatched(shown, "tt2", "show", season = 1, episode = 3))
        assertTrue(!v.isWatched(shown, "tt2", "series", season = 1, episode = 4))
        assertTrue(v.isFullyWatchedSeries(shown, "tt2", "tv"))
        assertTrue(!v.isFullyWatchedSeries(shown, "tt1", "movie"))
        // The view of no profile shows nothing; a base-mode view passes the rows unfiltered (OW16).
        assertTrue(!WatchView.empty(1, baseMode = false).isWatched(shown, "tt1", "movie"))
        assertTrue(v.copy(ref = null, baseMode = true).isWatched(null, "tt1", "movie"))
    }
}
