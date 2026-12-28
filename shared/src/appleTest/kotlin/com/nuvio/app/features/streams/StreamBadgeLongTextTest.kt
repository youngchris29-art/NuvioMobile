package com.nuvio.app.features.streams

import kotlin.concurrent.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait

/**
 * Badge packs repeat a lookahead for every character. An engine that recurses on each repeat
 * overflows a background thread's stack, which ends the whole test process rather than one test.
 */
@OptIn(ExperimentalForeignApi::class)
class StreamBadgeLongTextTest {
    private val filters = StreamBadgeMatcher.compile(
        StreamBadgeRules(
            imports = listOf(
                StreamBadgeImport(
                    sourceUrl = "https://example.test/badges.json",
                    filters = listOf(
                        StreamBadgeFilter(
                            name = "REMUX",
                            pattern = "(?is)^(?:(?!(?:\\bweb-?dl\\b|\\bhdtv\\b)).)*?\\bremux\\b",
                            imageURL = "https://example.test/remux.png",
                        ),
                    ),
                ),
            ),
        ),
    )

    // Main has a far larger stack, so the match runs where the app runs it.
    private fun badgeNamesOffMain(description: String): List<String>? {
        val stream = StreamItem(
            name = "Example",
            description = description,
            url = "https://example.test/movie.mkv",
            addonName = "Direct",
            addonId = "direct",
        )
        val names = AtomicReference<List<String>?>(null)
        val done = dispatch_semaphore_create(0)
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) {
            names.value = StreamBadgeMatcher.matchedNames(stream, filters)
            dispatch_semaphore_signal(done)
        }
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
        return names.value
    }

    private val longText = "English Italian TrueHD Atmos 7.1 ".repeat(100)

    @Test
    fun aLongDescriptionIsMatchedOnABackgroundThread() {
        assertEquals(listOf("REMUX"), badgeNamesOffMain(longText + "REMUX"))
    }

    @Test
    fun aLongDescriptionStillRespectsTheLookahead() {
        assertEquals(emptyList(), badgeNamesOffMain(longText + "WEB-DL REMUX"))
    }
}
