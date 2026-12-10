package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertSame

/** S5-fix F2: which reset the Style view's Reset to Default sends. */
class SubtitleStyleResetRuleTest {
    @Test
    fun backgroundSetBySystemKeepsTheBackground() {
        assertSame(SubtitleStyleEdit.ResetKeepingBackground, SubtitleStyleResetRule.edit(backgroundSetBySystem = true))
    }

    @Test
    fun otherwiseResetsAllFive() {
        assertSame(SubtitleStyleEdit.ResetFive, SubtitleStyleResetRule.edit(backgroundSetBySystem = false))
    }
}
