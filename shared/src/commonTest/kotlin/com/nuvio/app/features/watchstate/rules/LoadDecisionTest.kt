package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals

/** Spec 2.10: rows L1-L5 over every file shape and ref. */
class LoadDecisionTest {

    private val accounts: List<AccountKey> = listOf(AccountKey.Account("a"), AccountKey.Account("b"), AccountKey.Guest("g"), AccountKey.None)
    private val incarnations: List<Incarnation> = listOf(Incarnation.Server("a"), Incarnation.Server("b"), Incarnation.Guest)

    private fun files(): List<FileFound> = buildList {
        add(FileFound.None)
        add(FileFound.Unstamped)
        for (acct in accounts) for (inc in incarnations) add(FileFound.Stamped(FileStamp(acct, inc)))
    }

    /** The independent oracle: L1-L5 as ordered rows. */
    private fun oracle(file: FileFound, ref: ProfileRef, underRecovery: Boolean = false): LoadOutcome = when {
        file is FileFound.Stamped && file.stamp.account != ref.account ->
            if (underRecovery) LoadOutcome.Hold else LoadOutcome.Quarantine // L1 (R-REC: held under recovery)
        file is FileFound.Stamped && file.stamp.incarnation == ref.incarnation -> LoadOutcome.Load // L2
        file is FileFound.Stamped -> if (underRecovery) LoadOutcome.Hold else LoadOutcome.Quarantine // L3 (R-REC)
        file is FileFound.Unstamped -> LoadOutcome.Adopt // L4
        else -> LoadOutcome.LoadEmpty // L5
    }

    private fun forEachCase(block: (FileFound, ProfileRef) -> Unit): Int {
        var n = 0
        for (file in files()) for (acct in accounts) for (inc in incarnations) for (slot in listOf(1, 2)) {
            block(file, ProfileRef(acct, slot, inc))
            n++
        }
        return n
    }

    @Test
    fun matchesTheSpecTableForEveryCombination() {
        val n = forEachCase { file, ref ->
            for (underRecovery in listOf(false, true)) {
                assertEquals(
                    oracle(file, ref, underRecovery),
                    LoadDecision.decide(file, ref, underRecovery),
                    "R-REC/L1-L5: file=$file ref=$ref underRecovery=$underRecovery",
                )
            }
            assertEquals(oracle(file, ref), LoadDecision.decide(file, ref), "default underRecovery must be false: file=$file ref=$ref")
        }
        assertEquals((2 + 4 * 3) * 4 * 3 * 2, n)
    }

    @Test
    fun underRecoveryAnotherAccountsFileIsHeldNotQuarantined() {
        forEachCase { file, ref ->
            if (file is FileFound.Stamped && file.stamp.account != ref.account) {
                assertEquals(LoadOutcome.Hold, LoadDecision.decide(file, ref, underRecovery = true), "R-REC L1: file=$file ref=$ref")
                assertEquals(LoadOutcome.Quarantine, LoadDecision.decide(file, ref, underRecovery = false), "L1 unchanged outside recovery: file=$file ref=$ref")
            }
        }
    }

    @Test
    fun underRecoverySameAccountOtherIncarnationIsHeldNotQuarantined() {
        forEachCase { file, ref ->
            if (file is FileFound.Stamped && file.stamp.account == ref.account && file.stamp.incarnation != ref.incarnation) {
                assertEquals(LoadOutcome.Hold, LoadDecision.decide(file, ref, underRecovery = true), "R-REC L3: file=$file ref=$ref")
                assertEquals(LoadOutcome.Quarantine, LoadDecision.decide(file, ref, underRecovery = false), "L3 unchanged outside recovery: file=$file ref=$ref")
            }
        }
    }

    @Test
    fun underRecoveryRowsL2L4L5AreUnchangedAndNothingEverQuarantines() {
        forEachCase { file, ref ->
            val held = LoadDecision.decide(file, ref, underRecovery = true)
            assertEquals(false, held == LoadOutcome.Quarantine, "R-REC: no quarantine under recovery: file=$file ref=$ref")
            if (file is FileFound.Stamped && file.stamp.account == ref.account && file.stamp.incarnation == ref.incarnation) {
                assertEquals(LoadOutcome.Load, held, "L2 under recovery")
            }
            if (file == FileFound.Unstamped) assertEquals(LoadOutcome.Adopt, held, "L4 under recovery")
            if (file == FileFound.None) assertEquals(LoadOutcome.LoadEmpty, held, "L5 under recovery")
        }
    }

    @Test
    fun onlyAFileStampedWithTheRefsOwnAccountAndIncarnationLoads() {
        forEachCase { file, ref ->
            if (LoadDecision.decide(file, ref) == LoadOutcome.Load) {
                val stamped = file as FileFound.Stamped
                assertEquals(ref.account, stamped.stamp.account)
                assertEquals(ref.incarnation, stamped.stamp.incarnation)
            }
        }
    }

    @Test
    fun anotherAccountsOrIncarnationsFileIsNeverLoaded() {
        forEachCase { file, ref ->
            if (file is FileFound.Stamped && (file.stamp.account != ref.account || file.stamp.incarnation != ref.incarnation)) {
                assertEquals(LoadOutcome.Quarantine, LoadDecision.decide(file, ref), "file=$file ref=$ref")
            }
        }
    }

    @Test
    fun unstampedAndMissingFilesIgnoreTheRef() {
        forEachCase { file, ref ->
            if (file == FileFound.Unstamped) assertEquals(LoadOutcome.Adopt, LoadDecision.decide(file, ref))
            if (file == FileFound.None) assertEquals(LoadOutcome.LoadEmpty, LoadDecision.decide(file, ref))
        }
    }
}
