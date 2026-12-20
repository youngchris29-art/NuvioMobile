package com.nuvio.app.core.bootstrap

import co.touchlab.kermit.Logger
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * O3a-log 4.2 (P1, M148, M149): the DEBUG console mirror installs exactly once however often the
 * installer runs (`TvOsProviderInstaller` is documented as repeatable), so no mirrored line is
 * printed twice and none is lost. The test starts from a cleared guard and restores both the writer
 * list and the guard afterwards (Codex r1).
 */
class ConsoleMirrorInstallTest {
    @Test
    fun aSecondInstallAddsNoWriter() {
        val before = Logger.config.logWriterList
        val guard = consoleMirrorInstalled
        try {
            consoleMirrorInstalled = false
            installConsoleMirror()
            assertEquals(before.size + 1, Logger.config.logWriterList.size, "the first install adds exactly one writer")
            installConsoleMirror()
            assertEquals(before.size + 1, Logger.config.logWriterList.size, "the second install added a writer")
        } finally {
            Logger.setLogWriters(before)
            consoleMirrorInstalled = guard
        }
    }
}
