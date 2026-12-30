package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals

/** What a search that ended leaves on screen: the reason, and which sources never answered. */
class StreamSettledReasonTest {

    private enum class Source { Streams, Empty, Failed, Pending }

    private fun group(index: Int, source: Source): AddonStreamGroup {
        val id = "addon:$index"
        return AddonStreamGroup(
            addonName = "$index",
            addonId = id,
            streams = if (source == Source.Streams) listOf(SearchFixtures.stream(id, "s$index")) else emptyList(),
            isLoading = source == Source.Pending,
            error = if (source == Source.Failed) "HTTP 502" else null,
        )
    }

    @Test
    fun everyCombinationOfThreeSourcesHasItsReasonAndMarks() {
        var rows = 0
        for (a in Source.entries) for (b in Source.entries) for (c in Source.entries) {
            rows++
            val sources = listOf(a, b, c)
            val groups = sources.mapIndexed(::group)
            val loading = Source.Pending in sources
            // As the accumulator publishes it.
            val before = StreamsUiState(
                groups = groups,
                isAnyLoading = loading,
                emptyStateReason = groups.toEmptyStateReason(anyLoading = loading),
            )
            val expected = when {
                Source.Streams in sources -> null
                loading -> StreamsEmptyStateReason.SearchInterrupted
                sources.all { it == Source.Failed } -> StreamsEmptyStateReason.StreamFetchFailed
                else -> StreamsEmptyStateReason.NoStreamsFound
            }

            val ended = before.withoutPendingGroups()

            assertEquals(expected, ended.emptyStateReason, "$sources")
            assertEquals(sources.map { it == Source.Pending }, ended.groups.map { it.interrupted }, "$sources")
            assertEquals(false, ended.isAnyLoading || ended.groups.any { it.isLoading }, "$sources")
            if (!loading) assertEquals(before, ended, "a finished search is left as it is: $sources")
            assertEquals(ended, ended.withoutPendingGroups(), "settling again changes nothing: $sources")
        }
        assertEquals(64, rows, "three sources over four states")
    }
}
