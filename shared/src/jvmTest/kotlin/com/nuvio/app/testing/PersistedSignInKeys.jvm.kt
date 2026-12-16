package com.nuvio.app.testing

/** O1a r6: the JVM's storages live in memory for the test process; the empty saves already blank them. */
actual fun forgetPersistedSignInKeys(slots: List<Int>) = Unit
