package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.features.watchstate.rules.AdmissionReason
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ownership spec 2.10, T8 and T27: a published profile list that relists the loaded slot with a new
 * server id, or removes it, leaves the owner `Held` inside the publishing section.
 */
class WatchStateOwnerListHeldTest {
    private val h = OwnerHarness()
    private val store get() = h.store

    @AfterTest
    fun tearDown() = h.stop()

    private fun assertEveryEntryRefused(ref: ProfileRef) {
        val writesBefore = store.memoryWrites
        assertEquals(SectionResult.Refused(AdmissionReason.NotLoaded), WatchStateOwner.section(Binding.Profile(ref), "later") { store.put(it, "late") })
        assertEquals(SectionResult.Refused(AdmissionReason.NotLoaded), WatchStateOwner.sectionCurrent("later-current") { store.put(it, "late") })
        assertNull(WatchStateOwner.capture())
        assertNull(WatchStateOwner.pullTicket("later-pull"))
        assertEquals(writesBefore, store.memoryWrites, "no write by a refused section")
        assertTrue(store.memory.none { it == "late" })
        // 2.10: the old rows stay published under the old ref until the reload; 2.15 is what hides
        // them: every frame drops rows whose ref is not the profile its header names.
        assertEquals(ref, WatchStateOwner.view.value.ref)
        assertTrue(WatchStateOwner.view.value.progress.entries.isNotEmpty())
        assertTrue(WatchStateOwner.view.value.progressRows(WatchStateOwner.displayedActive(h.profiles)).entries.isEmpty(), "no frame shows the old rows under the new header")
    }

    @Test
    fun t8_aRelistWithANewServerIdHoldsAtOnceAndReloadsAfterTheUnlock() {
        h.start()
        val ref = h.load()
        store.seedFile(1, ref, listOf("old-1"))
        WatchStateOwner.sectionCurrent("a") { store.put(it, "old-1") }
        val seq = (h.loaded() as LoadState.Loaded).seq

        // The publishing section: the list changes and the hook runs in the same commit hold.
        val replacement = h.row(1, "srv-recreated", "P1 again")
        IdentityLocks.withCommit {
            h.setRows(listOf(replacement), 1)
            WatchStateOwner.onListPublishedLocked()
            assertEquals(LoadState.Held(h.account, 1, seq), h.loaded(), "Held immediately, in the publishing section")
            assertTrue(h.reloads.isEmpty(), "no reload before the outermost unlock")
            // A section joining this hold is already refused.
            assertEquals(SectionResult.Refused(AdmissionReason.NotLoaded), WatchStateOwner.sectionCurrent("inside") { store.put(it, "late") })
        }
        val request = h.reloads.single()
        assertEquals(SelectOrigin.IncarnationChanged, request.origin)
        assertEquals(1, request.slot)
        assertEquals(replacement, request.row)

        assertEveryEntryRefused(ref)
        // Once per row: a later publication of the same list asks again for nothing.
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertEquals(1, h.reloads.size)

        // The reload: the next load reads the old profile's file and quarantines it.
        h.loadInApply(1)
        assertEquals(listOf(1 to ref.fileStamp()), store.quarantined)
        val loaded = h.loaded()
        assertIs<LoadState.Loaded>(loaded)
        assertEquals(Incarnation.Server("srv-recreated"), loaded.ref.incarnation)
        assertEquals(emptyList(), store.memory, "the new profile starts empty, not with the old rows")
        assertTrue(store.installs.last().rows.isEmpty())
    }

    @Test
    fun t66_aQuarantineCopyFailureHoldsTheSlotAndInstallsNothing() {
        h.start()
        val refA = h.load()
        store.seedFile(1, refA, listOf("a-1"))
        WatchStateOwner.sectionCurrent("seed") { store.put(it, "a-1") }
        // B's profile replaces A's at the slot; the reload meets A's file, whose quarantine copy fails.
        h.relist(1, "srv-b")
        store.quarantineFails = true
        val installsBefore = store.installs.size
        val memoryWritesBefore = store.memoryWrites
        h.loadInApply(1)

        val state = h.loaded()
        assertIs<LoadState.Held>(state, "[T66 owner] a failed quarantine copy must hold the slot, got $state")
        assertEquals(h.account, state.account, "[T66 owner] Held names the ref's account")
        assertEquals(1, state.slot, "[T66 owner] Held names the ref's slot")
        assertEquals(listOf(1), store.quarantineAttempts.map { it.first }, "[T66 owner] the quarantine was tried once for slot 1")
        assertTrue(store.quarantined.isEmpty(), "[T66 owner] nothing was quarantined")
        assertNotNull(store.files[1], "[T66 owner] the live file stays")
        assertEquals(installsBefore, store.installs.size, "[T66 owner] nothing was staged or installed")
        assertEquals(memoryWritesBefore, store.memoryWrites, "[T66 owner] no memory write")
        assertTrue(WatchStateOwner.view.value.progress.entries.isEmpty(), "[T66 owner] the held view has no rows, got ${WatchStateOwner.view.value.progress.entries.map { it.videoId }}")
        assertTrue(WatchStateOwner.view.value.progressRows(WatchStateOwner.displayedActive(h.profiles)).entries.isEmpty(), "[T66 owner] the view is empty")
        assertEquals(SectionResult.Refused(AdmissionReason.NotLoaded), WatchStateOwner.sectionCurrent("late") { store.put(it, "late") }, "[T66 owner] a held slot refuses sections")
    }

    @Test
    fun t27_aPassiveRelistWithNoSectionRunningHoldsTheSameWay() {
        h.start()
        val ref = h.load()
        WatchStateOwner.sectionCurrent("seed") { store.put(it, "old-1") }
        h.relist(1, "srv-passive")
        // No section is running: the list publication is the only commit hold.
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertEquals(1, h.reloads.size)
        assertIs<LoadState.Held>(h.loaded())
        assertEveryEntryRefused(ref)
    }

    @Test
    fun t8_aRelistWithABlankIdHoldsAndTheNextListWithAnIdAsksForTheReload() {
        h.start()
        h.load()
        h.relist(1, "")
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertIs<LoadState.Held>(h.loaded())
        val asked = h.reloads.size
        h.relist(1, "srv-now-has-an-id")
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertEquals(asked + 1, h.reloads.size, "a held slot whose row gains an id requests its reload")
        assertEquals("srv-now-has-an-id", h.reloads.last().row?.id)
    }

    @Test
    fun t27_aRemovedSlotHoldsAndRequestsNoReload() {
        h.start(rows = listOf(h.row(1), h.row(2)))
        val ref = h.load(1)
        WatchStateOwner.sectionCurrent("seed") { store.put(it, "old-1") }
        val seq = (h.loaded() as LoadState.Loaded).seq
        IdentityLocks.withCommit {
            h.setRows(listOf(h.row(2)), 2)
            WatchStateOwner.onListPublishedLocked()
            assertEquals(LoadState.Held(h.account, 1, seq), h.loaded())
        }
        assertTrue(h.reloads.isEmpty(), "a removed slot has no row to reload")
        assertEveryEntryRefused(ref)
        // Another publication does not change that.
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertTrue(h.reloads.isEmpty())
        assertIs<LoadState.Held>(h.loaded())
    }

    @Test
    fun anotherAccountsListAndAnUnchangedListLeaveTheLoadAlone() {
        h.start()
        val ref = h.load()
        // The same row relisted under another account's token: its own window loads it.
        IdentityLocks.withCommit {
            h.setRows(listOf(h.row(1, "srv-other-account")), 1, AccountToken(AccountKey.Account("someone-else"), 1))
            WatchStateOwner.onListPublishedLocked()
        }
        assertEquals(ref, (h.loaded() as LoadState.Loaded).ref)
        // The same row again (a rename changes nothing): still loaded.
        IdentityLocks.withCommit {
            h.setRows(listOf(h.row(1, "srv-h-1", "renamed")), 1)
            WatchStateOwner.onListPublishedLocked()
        }
        assertEquals(ref, (h.loaded() as LoadState.Loaded).ref)
        assertTrue(h.reloads.isEmpty())
        assertNotNull(WatchStateOwner.capture())
    }
}
