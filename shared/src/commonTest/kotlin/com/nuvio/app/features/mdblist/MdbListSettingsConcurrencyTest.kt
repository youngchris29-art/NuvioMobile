package com.nuvio.app.features.mdblist

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Scope identity W2 fix round: the profile fan-out reloads MDBList settings on Dispatchers.Default
 * while the Settings setters run on another thread. After every round of racing reloads and
 * toggles, what is published, what a snapshot returns and what is stored must agree. Reloads run
 * from before the round's first toggle until after its last. Few toggles, because each one retries
 * the credential read, which the test simulator refuses with a logged stack trace (about 30 ms).
 */
class MdbListSettingsConcurrencyTest {
    private companion object {
        const val TOGGLES = 10
    }

    @AfterTest
    fun tearDown() {
        MdbListSettingsStorage.saveEnabled(false)
        MdbListSettingsRepository.resetForTest()
    }

    @Test
    fun reloadRacingSetterNeverLeavesPublishedStateBehindStorage() = runTest {
        withContext(Dispatchers.Default) {
            MdbListSettingsRepository.ensureLoaded()
            repeat(20) { round ->
                val reloading = CompletableDeferred<Unit>()
                val toggled = MutableStateFlow(false)
                val reloads = async {
                    var count = 0
                    while (!toggled.value) {
                        MdbListSettingsRepository.onProfileChanged()
                        count++
                        reloading.complete(Unit)
                    }
                    count
                }
                reloading.await()
                repeat(TOGGLES) { i -> MdbListSettingsRepository.setEnabled((i + round) % 2 == 0) }
                toggled.value = true
                assertTrue(reloads.await() > 0, "round $round: no reload ran")
                val stored = MdbListSettingsStorage.loadEnabled() ?: false
                assertEquals(stored, MdbListSettingsRepository.uiState.value.enabled, "round $round: published vs stored")
                assertEquals(stored, MdbListSettingsRepository.snapshot().enabled, "round $round: snapshot vs stored")
            }
        }
    }
}
