package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.watchstate.HoldCause

/*
 * Spec r8, 2.10 (Codex r8 P2): what a Held install does next. Pure. Only a quarantine that left the
 * live file retries, once per episode; R-REC and list holds keep their own exits. More retries are
 * not taken: each file-changed retry writes another copy and would walk the 16-copy bound.
 */

enum class HoldExitAction { Stay, Retry, Exhausted }

object HoldExit {
    const val MAX_RETRIES = 1

    fun decide(cause: HoldCause, retriesUsed: Int): HoldExitAction = when (cause) {
        HoldCause.List, HoldCause.Recovery -> HoldExitAction.Stay
        HoldCause.QuarantineLeftLive -> if (retriesUsed < MAX_RETRIES) HoldExitAction.Retry else HoldExitAction.Exhausted
    }
}
