package com.nuvio.app.features.streams

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.autoreleasepool
import platform.Foundation.NSMakeRange
import platform.Foundation.NSRegularExpression
import platform.Foundation.firstMatchInString

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal actual fun compileBadgeRegex(pattern: String): BadgeRegex? {
    // ICU rejects a few forms Kotlin accepts, such as an unbounded lookbehind; those badges keep working.
    val regex = NSRegularExpression.regularExpressionWithPattern(pattern, options = 0u, error = null)
        ?: return kotlinBadgeRegex(pattern)
    return BadgeRegex { input ->
        // Badges are matched on background threads, which drain no autorelease pool of their own.
        autoreleasepool {
            regex.firstMatchInString(input, options = 0u, range = NSMakeRange(0u, input.length.toULong())) != null
        }
    }
}
