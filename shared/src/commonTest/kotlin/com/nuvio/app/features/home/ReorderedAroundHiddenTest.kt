package com.nuvio.app.features.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * S3 revision 3a (R3-7): [reorderedAroundHidden], exhaustively. Every list of 0 to 5 distinct keys,
 * crossed with every hidden subset and every permutation of the shown keys, plus a null reorder and
 * two non-permutations (one key dropped, one key added).
 */
class ReorderedAroundHiddenTest {

    private fun permutations(list: List<String>): List<List<String>> =
        if (list.size <= 1) listOf(list)
        else list.indices.flatMap { i ->
            permutations(list.filterIndexed { j, _ -> j != i }).map { listOf(list[i]) + it }
        }

    private fun subsets(list: List<String>): List<Set<String>> =
        (0 until (1 shl list.size)).map { mask ->
            list.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
        }

    /** Every ordering of every key set of size 0 to 5. */
    private val fullLists: List<List<String>> =
        (0..5).flatMap { n -> permutations((0 until n).map { "k$it" }) }

    @Test
    fun everyPermutationKeepsEveryHiddenIndex() {
        for (full in fullLists) {
            for (hidden in subsets(full)) {
                val shown = full.filterNot { it in hidden }
                for (perm in permutations(shown)) {
                    val result = reorderedAroundHidden(full, hidden) { given ->
                        assertEquals(shown, given, "reorder sees the shown keys in order: $full / $hidden")
                        perm
                    }
                    assertNotNull(result, "a permutation is accepted: $full / $hidden / $perm")
                    assertEquals(full.size, result.size)
                    full.forEachIndexed { i, key ->
                        if (key in hidden) assertEquals(key, result[i], "hidden $key keeps index $i: $full / $perm")
                    }
                    assertEquals(perm, result.filterNot { it in hidden }, "shown keys follow the reorder: $full / $hidden")
                    if (hidden.isEmpty()) assertEquals(perm, result, "nothing hidden: exactly reorder(full)")
                }
            }
        }
    }

    @Test
    fun nullAndNonPermutationsGiveNull() {
        for (full in fullLists) {
            for (hidden in subsets(full)) {
                val shown = full.filterNot { it in hidden }
                assertNull(reorderedAroundHidden(full, hidden) { null }, "null reorder: $full / $hidden")
                assertNull(reorderedAroundHidden(full, hidden) { it + "added" }, "a key added: $full / $hidden")
                if (shown.isNotEmpty()) {
                    assertNull(reorderedAroundHidden(full, hidden) { it.drop(1) }, "a key dropped: $full / $hidden")
                }
            }
        }
    }
}
