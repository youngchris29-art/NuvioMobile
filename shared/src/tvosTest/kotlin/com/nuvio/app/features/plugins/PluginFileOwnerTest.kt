package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import kotlin.test.Test
import kotlin.test.assertEquals

/** Sequences 20, 21 and 33: a file is used only by the owner it names. */
class PluginFileOwnerTest {

    @Test
    fun anotherAccountsFileIsIgnoredAndNotUploaded() = pluginTest { rig ->
        rig.files[1] = rig.file(X, owner = rig.b.storageKey())
        PluginRepository.pullFromServer(1)
        rig.settle()
        assertEquals(emptyList(), rig.urls)
        assertEquals(emptyList(), rig.sent)
    }

    @Test
    fun aFailedEraseShowsNothingToTheNextAccountAndTheListToItsOwner() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        rig.eraseFails = true
        rig.signOut()
        rig.signIn(rig.b)
        PluginRepository.initialize()
        assertEquals(emptyList(), rig.urls)
        rig.signOut()
        rig.signIn(rig.a)
        PluginRepository.initialize()
        assertEquals(listOf(X), rig.urls)
    }

    @Test
    fun aFileThatNamesNobodyIsUsedAndRewrittenOnceWithItsOwner() = pluginTest { rig ->
        rig.files[1] = rig.file(X, owner = null)
        PluginRepository.initialize()
        assertEquals(listOf(X), rig.urls)
        rig.eventually("the rewrite") { rig.stored(1)?.owner == rig.a.storageKey() }
        rig.reload()
        rig.settle()
        assertEquals(listOf(1), rig.writes)
    }

    /** Point 8 as it is: an older file names nobody, so the next account gets it if the erase failed. */
    @Test
    fun anOlderFileThatOutlivesTheEraseIsShownToTheNextAccount() {
        val before = listOf<suspend (PluginRig) -> Unit>(
            { },
            { rig -> rig.hold(rig.stageHolds).let { hold -> PluginRepository.initialize(); hold.reached() } },
            { rig -> rig.writeFails = true; PluginRepository.initialize(); rig.settle() },
        )
        before.forEach { prepare ->
            pluginTest { rig ->
                rig.files[1] = rig.file(X, owner = null)
                prepare(rig)
                rig.eraseFails = true
                rig.signOut()
                rig.signIn(rig.b)
                PluginRepository.initialize()
                assertEquals(listOf(X), rig.urls)
            }
        }
    }

    @Test
    fun aSecondGuestStartKeepsThePlugins() = listOf(true, false).forEach { landed ->
        pluginTest { rig ->
            rig.signOut()
            rig.signIn(AccountKey.Guest("one"))
            val hold = if (landed) null else rig.hold(rig.stageHolds)
            PluginRepository.addRepository(Y)
            if (landed) rig.eventually("the write") { rig.storedUrls(1) == listOf(Y) } else hold!!.reached()
            rig.signIn(AccountKey.Guest("two"))
            PluginRepository.initialize()
            assertEquals(listOf(Y), rig.urls)
            hold?.release()
            rig.eventually("the write") { rig.stored(1)?.owner == "guest" }
        }
    }
}
