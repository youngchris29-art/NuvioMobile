package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.AccountKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The window a Trakt 420 or 429 opens, and whom it limits. The clock is injected. */
class TraktRequestLimitsTest {
    /** 2023-11-14T22:13:20Z, a Tuesday. */
    private val start = 1_700_000_000_000L
    private var now = start
    private val limits = TraktRequestLimits { now }

    private val alice = AccountKey.Account("user-a")
    private val bob = AccountKey.Account("user-b")

    private fun credential(slot: Int = 1, account: AccountKey = alice, slug: String? = "slug-a") =
        TraktCredentialFixture.credential(slot = slot, account = account, accountSlug = slug)

    private fun retryAfter(value: String?) = if (value == null) emptyMap() else mapOf("Retry-After" to value)

    /** A fresh window of [millis]: limited up to its last millisecond, free at its end. */
    private fun assertWindow(millis: Long, headers: Map<String, String>, status: Int = 429) {
        val fresh = TraktRequestLimits { now }
        now = start
        fresh.record(credential(), status, headers)
        assertTrue(fresh.isLimited(credential()), "limited at once: $headers")
        now = start + millis - 1
        assertTrue(fresh.isLimited(credential()), "still limited before $millis ms: $headers")
        now = start + millis
        assertFalse(fresh.isLimited(credential()), "free at $millis ms: $headers")
        now = start
    }

    @Test
    fun aMissingEmptyOrMalformedHeaderWaitsFiveMinutes() {
        assertWindow(300_000L, retryAfter(null))
        assertWindow(300_000L, retryAfter(""))
        assertWindow(300_000L, retryAfter("soon"))
    }

    @Test
    fun theWaitIsAtLeastOneMinute() {
        assertWindow(60_000L, retryAfter("0"))
        assertWindow(60_000L, retryAfter("-5"))
        assertWindow(60_000L, retryAfter("30"))
        assertWindow(60_000L, retryAfter("Tue, 14 Nov 2023 22:03:20 GMT"))
    }

    @Test
    fun secondsAndDatesInsideTheBoundsAreHonoured() {
        assertWindow(120_000L, retryAfter("120"))
        assertWindow(600_000L, retryAfter("Tue, 14 Nov 2023 22:23:20 GMT"))
    }

    @Test
    fun theWaitIsAtMostOneHour() {
        assertWindow(3_600_000L, retryAfter("86400"))
        assertWindow(3_600_000L, retryAfter(Long.MAX_VALUE.toString()))
        assertWindow(3_600_000L, retryAfter("99999999999999999999"))
    }

    @Test
    fun theHeaderNameIsReadIgnoringCaseAndA420Counts() {
        assertWindow(120_000L, mapOf("retry-after" to "120"))
        assertWindow(120_000L, mapOf("RETRY-AFTER" to "120"), status = 420)
    }

    @Test
    fun otherStatusesRecordNothing() {
        for (status in listOf(200, 401, 500, 503)) {
            limits.record(credential(), status, retryAfter("120"))
            assertFalse(limits.isLimited(credential()), "status $status")
        }
    }

    @Test
    fun nothingRecordedIsNotLimited() {
        assertFalse(limits.isLimited(credential()))
    }

    @Test
    fun anotherSlotOrNuvioAccountIsNotLimited() {
        limits.record(credential(), 429, emptyMap())
        assertTrue(limits.isLimited(credential()))
        assertFalse(limits.isLimited(credential(slot = 2)))
        assertFalse(limits.isLimited(credential(account = bob)))
    }

    @Test
    fun anotherKnownTraktUserIsNotLimited() {
        limits.record(credential(), 429, emptyMap())
        assertFalse(limits.isLimited(credential(slug = "slug-b")))
        assertTrue(limits.isLimited(credential(slug = null)), "an unknown user may be the limited one")
    }

    @Test
    fun aLateAnswerForTheFirstUserDoesNotFreeTheSecond() {
        limits.record(credential(slug = "slug-b"), 429, retryAfter("600"))
        limits.record(credential(slug = "slug-a"), 429, retryAfter("120"))
        assertTrue(limits.isLimited(credential(slug = "slug-b")))
        assertTrue(limits.isLimited(credential(slug = "slug-a")))
        now = start + 120_000L
        assertTrue(limits.isLimited(credential(slug = "slug-b")))
        assertFalse(limits.isLimited(credential(slug = "slug-a")))
    }

    @Test
    fun anUnknownUsersEntryLimitsEveryUserOfThatSlotAndAccount() {
        limits.record(credential(slug = null), 429, retryAfter("120"))
        assertTrue(limits.isLimited(credential(slug = "slug-a")))
        assertTrue(limits.isLimited(credential(slug = "slug-b")))
        assertFalse(limits.isLimited(credential(slot = 2)))
        assertFalse(limits.isLimited(credential(account = bob)))
        now = start + 120_000L
        assertFalse(limits.isLimited(credential(slug = "slug-a")))
    }

    @Test
    fun aSecondAnswerKeepsTheLongerWindow() {
        limits.record(credential(), 429, retryAfter("600"))
        now = start + 1_000L
        limits.record(credential(), 429, retryAfter("60"))
        now = start + 599_999L
        assertTrue(limits.isLimited(credential()), "the shorter answer did not cut the window")

        now = start
        val other = TraktRequestLimits { now }
        other.record(credential(), 429, retryAfter("60"))
        other.record(credential(), 429, retryAfter("600"))
        now = start + 599_999L
        assertTrue(other.isLimited(credential()), "the longer answer extended it")
    }

    @Test
    fun aClockMovedBackEndsTheWindow() {
        limits.record(credential(), 429, retryAfter("600"))
        now = start - 1
        assertFalse(limits.isLimited(credential()))
        // The next answer is recorded against the moved clock, not lost to the old entry.
        limits.record(credential(), 429, retryAfter("60"))
        assertTrue(limits.isLimited(credential()))
    }

    @Test
    fun theWindowKeyPrintsTheSlotOnly() {
        val key = TraktRequestLimits.Key(3, AccountKey.Account("user-fake"), "slug-fake")
        assertEquals("Key(slot=3)", key.toString())
    }
}
