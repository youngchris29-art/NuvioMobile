package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSRegularExpression

class BadgeRegexFallbackTest {
    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    @Test
    fun aPatternTheSystemEngineRejectsStillMatches() {
        val pattern = "(?<!DTS.*)\\bAAC\\b"
        assertNull(NSRegularExpression.regularExpressionWithPattern(pattern, options = 0u, error = null))

        val regex = assertNotNull(compileBadgeRegex(pattern))
        assertEquals(true, regex.containsMatchIn("Movie 2026 AAC"))
        assertEquals(false, regex.containsMatchIn("Movie 2026 DTS AAC"))
    }
}
