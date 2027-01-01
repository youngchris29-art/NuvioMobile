package com.nuvio.app.core.sync

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The tvOS wipe stops the old account's full sync directly after the coordinator's clear (no Apple code runs here). */
class SignOutSyncOrderTest {
    @Test
    fun theWipeCancelsTheSyncRightAfterTheCoordinator() {
        val path = "src/appleMain/kotlin/com/nuvio/app/core/bootstrap/TvOsProviderInstaller.kt"
        val source = listOf(File(path), File("shared/$path")).first(File::exists).readText()
        val statements = source.substringAfter("override fun wipe() {").lines().map(String::trim)
            .filterNot { it.isEmpty() || it.startsWith("//") }
        assertEquals(
            listOf(
                "WatchProgressSourceCoordinator.clearLocalState()",
                "SyncManager.cancelAccountSync()",
                "TvOsExtraLifecycleHooks.onClearLocalState()",
            ),
            statements.take(3),
        )
    }
}
