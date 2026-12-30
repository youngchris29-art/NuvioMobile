package com.nuvio.app.features.streams

import com.nuvio.app.core.profile.ProfileTransition
import kotlin.test.Test
import kotlin.test.assertEquals

/** The one decision for a load that wants the state, over every combination of its inputs. */
class StreamTakeoverTest {
    private val settled = ProfileTransition(version = 4L, changing = false)

    private fun decide(
        claim: StreamClaim,
        transition: ProfileTransition = settled,
        forceRefresh: Boolean = false,
        sameRequest: Boolean = true,
        hasContent: Boolean = true,
        served: Boolean = true,
    ) = streamTakeover(claim, CURRENT, transition, forceRefresh, sameRequest, hasContent, served)

    @Test
    fun everyCombinationHasItsDecision() {
        val flags = listOf(false, true)
        val claims = listOf(StreamClaim.Reentry(CURRENT), StreamClaim.Reentry(CURRENT - 1), StreamClaim.Request(settled))
        var rows = 0
        for (claim in claims) for (moved in flags) {
            for (forced in flags) for (same in flags) for (content in flags) for (served in flags) {
                rows++
                val now = if (moved) ProfileTransition(version = 6L, changing = false) else settled
                val expected = when {
                    claim == StreamClaim.Reentry(CURRENT) -> StreamTakeover.TakeOver
                    claim is StreamClaim.Reentry -> StreamTakeover.Refuse
                    moved -> StreamTakeover.Refuse
                    listOf(forced, same, content, served) == listOf(false, true, true, true) -> StreamTakeover.Skip
                    else -> StreamTakeover.TakeOver
                }
                assertEquals(
                    expected,
                    decide(claim, now, forced, same, content, served),
                    "$claim moved=$moved forced=$forced same=$same content=$content served=$served",
                )
            }
        }
        assertEquals(96, rows, "three claims, two transitions and four flags")
    }

    /** A request asked inside a change is refused even while that very change is still the current one. */
    @Test
    fun aRequestAskedInsideAChangeIsRefusedDuringAndAfterIt() {
        val changing = ProfileTransition(version = 5L, changing = true)
        for (now in listOf(changing, ProfileTransition(version = 6L, changing = false))) {
            assertEquals(StreamTakeover.Refuse, decide(StreamClaim.Request(changing), now))
            assertEquals(StreamTakeover.Refuse, decide(StreamClaim.Request(changing), now, forceRefresh = true))
        }
        assertEquals(StreamTakeover.Refuse, decide(StreamClaim.Request(settled), changing), "a change that began since")
    }

    private companion object {
        const val CURRENT = 7L
    }
}
