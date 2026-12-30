package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals

/** The one answer every text, count and repeat check reads, over every combination of its inputs. */
class StreamSearchOutcomeTest {
    private val flags = listOf(false, true)
    private val sources = flags.flatMap { loading ->
        flags.flatMap { results -> flags.map { interrupted -> StreamSourceState(loading, results, interrupted) } }
    }

    @Test
    fun everyCombinationOfTwoSourcesHasItsOutcome() {
        var rows = 0
        val lists = listOf(emptyList<StreamSourceState>()) + sources.map { listOf(it) } +
            sources.flatMap { first -> sources.map { listOf(first, it) } }
        for (searching in flags) for (list in lists) {
            rows++
            val loading = searching || list.any { it.isLoading }
            val expected = when (Triple(loading, list.any { it.hasResults }, list.any { it.interrupted })) {
                Triple(false, true, false) -> StreamSearchOutcome.Results
                Triple(false, true, true) -> StreamSearchOutcome.PartialResults
                Triple(false, false, false) -> StreamSearchOutcome.Empty
                Triple(false, false, true) -> StreamSearchOutcome.Unfinished
                else -> StreamSearchOutcome.Loading
            }
            assertEquals(expected, streamSearchOutcome(searching, list), "searching=$searching $list")
        }
        assertEquals(146, rows, "searching or not, with no source, one of eight, or two")
    }

    @Test
    fun onlyTheTwoOutcomesWithAnUnansweredSourceAreUnfinished() {
        assertEquals(
            listOf(StreamSearchOutcome.PartialResults, StreamSearchOutcome.Unfinished),
            StreamSearchOutcome.entries.filter { it.isUnfinished },
        )
    }

    @Test
    fun autoPlayCountsOnlyTheUnansweredSourcesInItsScope() {
        fun unfinished(source: StreamAutoPlaySource, addon: Boolean, plugin: Boolean) = StreamsUiState(
            groups = listOf(group("addon", interrupted = addon), group("plugin", interrupted = plugin)),
            installedAddonIds = setOf("addon"),
        ).autoPlaySearchIsUnfinished(source)
        for (addon in flags) for (plugin in flags) {
            assertEquals(addon || plugin, unfinished(StreamAutoPlaySource.ALL_SOURCES, addon, plugin))
            assertEquals(addon, unfinished(StreamAutoPlaySource.INSTALLED_ADDONS_ONLY, addon, plugin))
            assertEquals(plugin, unfinished(StreamAutoPlaySource.ENABLED_PLUGINS_ONLY, addon, plugin))
        }
    }

    private fun group(id: String, interrupted: Boolean) =
        AddonStreamGroup(addonName = id, addonId = id, streams = emptyList(), interrupted = interrupted)
}
