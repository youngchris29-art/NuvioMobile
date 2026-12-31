package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When a result may be applied, and what the list looks like afterwards. */
class PluginResultRuleTest {

    private val now = 1_000_000_000_000L
    private val sixHours = 6 * 60 * 60 * 1_000L
    private val key = PluginPullKey(AccountKey.Account("a"), 1, 1)
    private val otherKeys = listOf(
        key.copy(account = AccountKey.Account("b")),
        key.copy(authSerial = 2),
        key.copy(slot = 2),
    )

    private fun repo(name: String, updated: Long = now, count: Int = 0, refreshing: Boolean = false, error: String? = null) =
        PluginRepositoryItem(url(name), name, "about $name", "1.0", count, updated, refreshing, error)

    private fun url(name: String) = "https://$name.test/manifest.json"

    private fun provider(repo: String, id: String, enabled: Boolean = true, shipped: Boolean = true, code: String = "v1") =
        PluginScraper(
            id = "${url(repo)}:$id", repositoryUrl = url(repo), name = id, description = "", version = "1",
            filename = "$id.js", supportedTypes = listOf("movie"), enabled = enabled, manifestEnabled = shipped, code = code,
        )

    // --- may it be applied? ---

    @Test
    fun aPullStartsOnlyForTheOpenProfileOfASignedInAccount() {
        val accounts = listOf(AccountKey.Account("a"), AccountKey.Guest("g"), AccountKey.None)
        for (asked in 1..2) for (stamp in 1..2) for (account in accounts) {
            assertEquals(
                asked == stamp && account == AccountKey.Account("a"),
                PluginResultRule.mayStartPull(asked, stamp, account),
                "asked=$asked stamp=$stamp account=$account",
            )
        }
    }

    @Test
    fun anAddNeedsItsUrlAndAnUnlistedAddress() {
        for (owner in listOf(null, 1L, 2L)) for (listed in listOf(true, false)) {
            assertEquals(owner == 1L && !listed, PluginResultRule.addApplies(1, owner, listed), "owner=$owner listed=$listed")
        }
    }

    @Test
    fun aRefreshNeedsItsInstallationAndItsOwnId() {
        for (install in listOf(null, 1L, 2L)) for (refresh in listOf(null, 5L, 6L)) {
            assertEquals(
                install == 1L && refresh == 5L,
                PluginResultRule.refreshApplies(1, install, 5, refresh),
                "install=$install refresh=$refresh",
            )
        }
    }

    @Test
    fun everyPullEnd() {
        val flags = listOf(true, false)
        var cases = 0
        for (current in listOf(null, 1L, 2L)) for (admitted in flags) for (live in listOf(key, null) + otherKeys)
            for (edited in flags) for (pushAtStart in flags) for (pushNow in listOf(null, key) + otherKeys)
                for (serverEmpty in flags) for (localEmpty in flags) for (pulledBefore in flags) {
                    cases += 1
                    val pulls = PluginPullState(
                        listRevision = if (edited) 4 else 3,
                        currentPull = current?.let { PluginPull(it, key, 3, pushAtStart) },
                        pendingPushes = listOfNotNull(pushNow?.let { PluginPush(9, it.account, it.slot) }),
                    )
                    // A push of an older sign-in of the same account counts; one of another account or slot does not.
                    val blocked = pushNow == key || pushNow == key.copy(authSerial = 2)
                    val expected = when {
                        current != 1L -> PluginPullEnd.Ignored
                        !admitted -> PluginPullEnd.Refused
                        live != key -> PluginPullEnd.Refused
                        edited || pushAtStart || blocked -> PluginPullEnd.Discarded
                        serverEmpty && !localEmpty && !pulledBefore -> PluginPullEnd.UploadLocal
                        else -> PluginPullEnd.Applied
                    }
                    val actual = PluginResultRule.pullEnd(pulls, 1, admitted, live, serverEmpty, localEmpty, pulledBefore)
                    assertEquals(
                        expected, actual,
                        "current=$current admitted=$admitted live=$live edited=$edited atStart=$pushAtStart " +
                            "push=$pushNow serverEmpty=$serverEmpty localEmpty=$localEmpty pulledBefore=$pulledBefore",
                    )
                }
        assertEquals(3 * 2 * 5 * 2 * 2 * 5 * 2 * 2 * 2, cases)
    }

    // --- due ---

    @Test
    fun dueByAgeOrByMissingProviders() {
        val none = emptyList<PluginScraper>()
        assertTrue(PluginResultRule.isDue(repo("a", updated = 0), none, now))
        assertTrue(PluginResultRule.isDue(repo("a", updated = now + 1), none, now))
        assertTrue(PluginResultRule.isDue(repo("a", updated = now - sixHours), none, now), "exactly six hours is due")
        assertFalse(PluginResultRule.isDue(repo("a", updated = now - sixHours + 1), none, now))
        val two = listOf(provider("a", "1"), provider("b", "1"))
        assertTrue(PluginResultRule.isDue(repo("a", count = 2), two, now), "another repository's provider does not count")
        assertFalse(PluginResultRule.isDue(repo("a", count = 1), two, now))
        assertFalse(PluginResultRule.isDue(repo("a", count = 0), two, now), "more than its number is not due")
    }

    // --- an accepted pull ---

    @Test
    fun anAcceptedPullTakesTheServersListAndKeepsWhatThisTvKnows() {
        val live = PluginsUiState(
            pluginsEnabled = false,
            groupStreamsByRepository = true,
            repositories = listOf(
                repo("gone"),
                repo("fresh", error = "old error"),
                repo("due", updated = 0, error = "old error"),
                repo("running", updated = 0, refreshing = true),
            ),
            scrapers = listOf(
                provider("gone", "1"),
                provider("fresh", "1", enabled = false),
                provider("orphan", "1"),
                provider("due", "1"),
            ),
        )
        val added = "https://new.test/path/manifest.json?key=1"
        val result = PluginResultRule.pulled(
            live,
            listOf(url("running"), added, url("due"), url("fresh"), url("due"), added),
            refreshing = setOf(url("running")),
            nowEpochMs = now,
        )
        val expected = live.copy(
            repositories = listOf(
                live.repositories[3],
                PluginRepositoryItem(added, name = "manifest.json", isRefreshing = true),
                live.repositories[2].copy(isRefreshing = true, errorMessage = null),
                live.repositories[1],
            ),
            scrapers = listOf(live.scrapers[1], live.scrapers[3]),
        )
        assertEquals(expected, result.state)
        assertEquals(listOf(added, url("due")), result.refresh)
    }

    @Test
    fun aPullOfTheSameListChangesNothing() {
        val live = PluginsUiState(repositories = listOf(repo("a", count = 1)), scrapers = listOf(provider("a", "1")))
        assertEquals(PluginListUpdate(live, emptyList()), PluginResultRule.pulled(live, listOf(url("a")), emptySet(), now))
    }

    @Test
    fun anEmptyAcceptedPullEmptiesTheListAndKeepsTheSettings() {
        val live = PluginsUiState(false, true, listOf(repo("a")), listOf(provider("a", "1")))
        val result = PluginResultRule.pulled(live, emptyList(), setOf(url("a")), now)
        assertEquals(PluginListUpdate(PluginsUiState(false, true), emptyList()), result)
    }

    @Test
    fun aMarkWithoutARunningRefreshIsTakenOff() {
        val live = PluginsUiState(repositories = listOf(repo("a", refreshing = true)))
        val result = PluginResultRule.pulled(live, listOf(url("a")), emptySet(), now)
        assertEquals(PluginListUpdate(PluginsUiState(repositories = listOf(repo("a"))), emptyList()), result)
    }

    // --- add and refresh ---

    @Test
    fun anAddGoesToTheEndAndReplacesLeftovers() {
        val live = PluginsUiState(
            repositories = listOf(repo("b")),
            scrapers = listOf(provider("a", "kept", enabled = false), provider("a", "left"), provider("b", "1")),
        )
        val result = PluginResultRule.added(live, repo("a"), listOf(provider("a", "kept", code = "v2"), provider("a", "new")))
        assertEquals(listOf(repo("b"), repo("a")), result.repositories)
        assertEquals(
            listOf(provider("b", "1"), provider("a", "kept", enabled = false, code = "v2"), provider("a", "new")),
            result.scrapers,
        )
    }

    @Test
    fun aRefreshStaysInItsPlaceAndUsesTheLiveSwitches() {
        val live = PluginsUiState(
            repositories = listOf(repo("a", updated = 0, refreshing = true), repo("b")),
            scrapers = listOf(
                provider("a", "off", enabled = false),
                provider("a", "on"),
                provider("a", "dropped"),
                provider("a", "disabledNow"),
                provider("b", "1"),
            ),
        )
        // The download still carries the switches from its start: "off" was turned off meanwhile.
        val result = PluginResultRule.refreshed(
            live,
            repo("a", count = 4),
            listOf(
                provider("a", "off"),
                provider("a", "on", enabled = false),
                provider("a", "disabledNow", shipped = false),
                provider("a", "new"),
            ),
        )
        assertEquals(listOf(repo("a", count = 4), repo("b")), result.state.repositories)
        assertEquals(
            listOf(
                provider("b", "1"),
                provider("a", "off", enabled = false),
                provider("a", "on"),
                provider("a", "disabledNow", enabled = false, shipped = false),
                provider("a", "new"),
            ),
            result.state.scrapers,
        )
        assertTrue(result.providersChanged)
    }

    @Test
    fun aSwitchFlippedDuringARefreshIsNotAChangedProvider() {
        val live = PluginsUiState(
            repositories = listOf(repo("a")),
            scrapers = listOf(provider("a", "1", enabled = false), provider("b", "1")),
        )
        assertFalse(PluginResultRule.refreshed(live, repo("a"), listOf(provider("a", "1"))).providersChanged)
        assertTrue(PluginResultRule.refreshed(live, repo("a"), listOf(provider("a", "1", code = "v2"))).providersChanged)
        assertTrue(PluginResultRule.refreshed(live, repo("a"), emptyList()).providersChanged)
    }
}
