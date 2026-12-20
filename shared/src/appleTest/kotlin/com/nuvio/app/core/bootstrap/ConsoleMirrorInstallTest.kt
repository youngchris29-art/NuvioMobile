package com.nuvio.app.core.bootstrap

import co.touchlab.kermit.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O3a-log 4.2 (P1, M148): the DEBUG console mirror installs once however often the installer runs
 * (`TvOsProviderInstaller` is documented as repeatable), so no mirrored line is printed twice. The
 * writer list is restored afterwards.
 */
class ConsoleMirrorInstallTest {
    @Test
    fun aSecondInstallAddsNoWriter() {
        val before = Logger.config.logWriterList
        try {
            installConsoleMirror()
            val afterFirst = Logger.config.logWriterList.size
            installConsoleMirror()
            assertEquals(afterFirst, Logger.config.logWriterList.size, "the second install added a writer")
            assertTrue(afterFirst - before.size <= 1, "one install adds at most one writer")
        } finally {
            Logger.setLogWriters(before)
        }
    }
}
