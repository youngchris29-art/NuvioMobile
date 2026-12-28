package com.nuvio.app.features.mdblist

import kotlin.test.Test
import kotlin.test.assertEquals

class MdbListCacheActionTest {
    @Test
    fun `every input combination has its action`() {
        assertEquals(MdbListCacheAction.LOAD, mdbListCacheAction(isAuthenticated = true, credentialsUnreadable = false))
        assertEquals(MdbListCacheAction.LOAD, mdbListCacheAction(isAuthenticated = true, credentialsUnreadable = true))
        assertEquals(MdbListCacheAction.HIDE_KEEP, mdbListCacheAction(isAuthenticated = false, credentialsUnreadable = true))
        assertEquals(MdbListCacheAction.REMOVE, mdbListCacheAction(isAuthenticated = false, credentialsUnreadable = false))
    }
}
