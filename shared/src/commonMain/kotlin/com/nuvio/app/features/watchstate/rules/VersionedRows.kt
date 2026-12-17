package com.nuvio.app.features.watchstate.rules

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * O1s K2 (invariant): a tracker's rows travel with a version that every assignment advances and
 * nothing resets, so equal rows written twice are two unequal values and a `StateFlow` collector
 * never conflates the last assignment away.
 */
interface VersionedRows<S : VersionedRows<S>> {
    val version: Long
    fun withVersion(version: Long): S
}

/**
 * A state flow with `MutableStateFlow`'s `value`/`update` write surface, whose every write passes
 * through [step] inside the same compare-and-set, given the value it replaces. Declaring a state
 * with it converts every write site at once; none can bypass it.
 */
class VersionedStateFlow<S>(initial: S, private val step: (previous: S, next: S) -> S) {
    private val flow = MutableStateFlow(initial)

    var value: S
        get() = flow.value
        set(next) = flow.update { step(it, next) }

    fun update(transform: (S) -> S) = flow.update { step(it, transform(it)) }

    fun asStateFlow(): StateFlow<S> = flow.asStateFlow()
}

/** K2's write path: every write is `transform(current).withVersion(current.version + 1)`. */
fun <S : VersionedRows<S>> versionedRows(initial: S) =
    VersionedStateFlow(initial) { previous, next -> next.withVersion(previous.version + 1) }
