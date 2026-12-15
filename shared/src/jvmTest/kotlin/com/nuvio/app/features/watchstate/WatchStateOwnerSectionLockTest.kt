package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.BarrierEvent
import com.nuvio.app.core.identity.DrainEnd
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.spinUntil
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Ownership spec T1 (I1): an apply requested while a section holds the commit lock waits for it,
 * and the section's writes are complete and visible to the load step that follows. Real threads
 * (the lock is a monitor), so this lives in the JVM source set.
 */
class WatchStateOwnerSectionLockTest {
    private val h = OwnerHarness()

    @AfterTest
    fun tearDown() = h.stop()

    @Test
    fun t1_anApplyGateWaitsForARunningSectionAndTheLoadSeesItsWrite() {
        h.start()
        val ref = h.load()
        // The apply is requested: Begin moves the phase to Draining, which still admits sections.
        // (DrainEnded moves it to Applying at once, and R3 refuses sections there, so a section can
        // only be running before DrainEnded; the apply's DrainEnded and ApplyGate both need the lock.)
        IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
        assertIs<IdentityPhase.Draining>(IdentityRuntime.state.value.phase)

        val entered = WatchStateLatch()
        val release = WatchStateLatch()
        val sectionResult = AtomicReference<SectionResult<Unit>>()
        val section = thread(name = "t1-section") {
            sectionResult.set(
                WatchStateOwner.sectionCurrent("t1") { txn ->
                    // The section's change: memory, and the file the persist would have landed.
                    h.store.put(txn, "written-in-section")
                    h.store.setFile(1, FakeFile(ref.fileStamp(), h.store.memory, "section"))
                    entered.open()
                    check(release.await(15_000)) { "the section was never released" }
                },
            )
        }
        assertTrue(entered.await(15_000), "the section is running and holds the commit lock")

        val applyStarted = AtomicBoolean(false)
        val applyDone = AtomicBoolean(false)
        val gate = thread(name = "t1-apply") {
            applyStarted.set(true)
            IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
            IdentityRuntime.reduce(BarrierEvent.ApplyGate())
            applyDone.set(true)
        }
        // The apply thread is blocked on the commit monitor, not merely slow: wait for that state.
        spinUntil(15_000) { applyStarted.get() && gate.state == Thread.State.BLOCKED }
        assertFalse(applyDone.get(), "the apply (DrainEnded, then ApplyGate) must not complete while the section runs")
        assertIs<IdentityPhase.Draining>(IdentityRuntime.state.value.phase, "the phase has not moved")

        release.open()
        section.join(15_000)
        gate.join(15_000)
        assertFalse(section.isAlive)
        assertFalse(gate.isAlive)
        assertTrue(applyDone.get())
        assertIs<SectionResult.Done<Unit>>(sectionResult.get())
        assertIs<IdentityPhase.Applying>(IdentityRuntime.state.value.phase)
        assertTrue(IdentityRuntime.snapshot().drained?.gated == true, "ApplyGate passed")

        // The load step that follows reads the section's write.
        IdentityLocks.withApply { WatchStateOwner.load() }
        val loaded = h.loaded()
        assertIs<LoadState.Loaded>(loaded)
        assertEquals(listOf("written-in-section"), h.store.installs.last().rows)
        assertEquals(listOf("written-in-section"), h.store.memory)
    }
}
