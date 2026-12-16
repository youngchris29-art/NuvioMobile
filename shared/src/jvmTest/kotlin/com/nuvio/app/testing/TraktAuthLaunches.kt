package com.nuvio.app.testing

import com.nuvio.app.features.trakt.TraktAuthRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Test-only (O1a r5, 2026-12-16): waits for every coroutine [TraktAuthRepository] launched
 * on its own scope (profile fan-out loads, connect/disconnect launches). A job a previous class left running reads the NEXT class's seeded
 * expired sign-in and refreshes it (a second /oauth/token); a class that seeds one calls this right
 * after [PersistedSignInKeys.blank] and before it seeds, and a class that selects profiles calls it
 * before it leaves.
 */
fun drainTraktAuthLaunches() {
    val field = TraktAuthRepository::class.java.getDeclaredField("scope").apply { isAccessible = true }
    val job = (field.get(TraktAuthRepository) as CoroutineScope).coroutineContext[Job] ?: return
    runBlocking { withTimeout(30_000) { job.children.toList().forEach { it.join() } } }
}
