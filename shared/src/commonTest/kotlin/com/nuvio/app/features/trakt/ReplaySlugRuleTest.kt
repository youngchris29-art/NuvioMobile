package com.nuvio.app.features.trakt

import kotlin.test.Test
import kotlin.test.assertEquals

/** O2 B2 (2.4.5, 2.5.5): the replay's account check, every case of entry slug × read × refresh tried. */
class ReplaySlugRuleTest {
    private val entrySlugs = listOf<String?>(null, "Alice", "bob")
    private val reads = listOf(SlugRead.Refused, SlugRead.Issued(null), SlugRead.Issued("alice"))

    private fun expected(entry: String?, read: SlugRead, tried: Boolean): ReplaySlugVerdict = when {
        read == SlugRead.Refused -> ReplaySlugVerdict.StopKept
        entry == null -> ReplaySlugVerdict.SkipCompare
        (read as SlugRead.Issued).slug == null -> if (tried) ReplaySlugVerdict.StopKept else ReplaySlugVerdict.Refresh
        entry == "Alice" -> ReplaySlugVerdict.Continue
        else -> ReplaySlugVerdict.Drop
    }

    @Test
    fun everyCaseOfTheDomain() {
        var cases = 0
        for (entry in entrySlugs) for (read in reads) for (tried in listOf(false, true)) {
            assertEquals(expected(entry, read, tried), ReplaySlugRule.decide(entry, read, tried), "entry=$entry read=$read tried=$tried")
            cases += 1
        }
        assertEquals(18, cases)
    }

    @Test
    fun refusedWinsOverANullEntrySlug() {
        assertEquals(ReplaySlugVerdict.StopKept, ReplaySlugRule.decide(null, SlugRead.Refused, refreshTried = false))
        assertEquals(ReplaySlugVerdict.StopKept, ReplaySlugRule.decide(null, SlugRead.Refused, refreshTried = true))
    }

    @Test
    fun theCompareIgnoresCase() = assertEquals(ReplaySlugVerdict.Continue, ReplaySlugRule.decide("ALICE", SlugRead.Issued("alice"), false))

    @Test
    fun anUnknownSlugRefreshesOnceThenKeeps() {
        assertEquals(ReplaySlugVerdict.Refresh, ReplaySlugRule.decide("alice", SlugRead.Issued(null), refreshTried = false))
        assertEquals(ReplaySlugVerdict.StopKept, ReplaySlugRule.decide("alice", SlugRead.Issued(null), refreshTried = true))
    }

    @Test
    fun anotherAccountIsDropped() = assertEquals(ReplaySlugVerdict.Drop, ReplaySlugRule.decide("bob", SlugRead.Issued("alice"), false))

    @Test
    fun aNullEntrySlugSkipsTheCompare() =
        assertEquals(ReplaySlugVerdict.SkipCompare, ReplaySlugRule.decide(null, SlugRead.Issued("alice"), false))
}
