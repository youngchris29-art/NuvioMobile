package com.nuvio.app.core.auth

import com.nuvio.app.core.auth.AuthSessionDriverTest.Companion.authenticated
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

/**
 * O3a-log I2 (brief 1.1): the strings the driver hands to `effects.log` carry no id, e-mail, token
 * or exception text. (a) the failed-output line (`AuthSessionDriver` 412) through a failing publish,
 * owner write, guest-id save and wipe; (b) the Drop lines (451) through the same scripts; (c) the
 * validation-failure line (465). Each script first requires its line to occur, then asserts every
 * line the driver logged is clean. All markers are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthDriverLogTest {
    private val user = "user7f3aSECRET"
    private val owner = "owner2c1dSECRET"
    private val guest = "guest91bcSECRET"

    private fun assertLogged(rig: AuthSessionDriverTest.Rig, prefix: String) {
        val logged = rig.effects.logged
        assertTrue(logged.any { it.startsWith(prefix) }, "the driver logged no '$prefix' line; ${logged.size} line(s)")
        logged.forEach { line ->
            listOf("SECRET", "@", "http", "at-").forEach { marker ->
                assertTrue(marker !in line, "a driver log line carries $marker: ${line.take(50).replace("SECRET", "<marker>")}")
            }
        }
    }

    /** (a) A publish that throws: the account state it carried holds a user id and an e-mail. */
    @Test
    fun aFailingPublishLogsNoIdOrEmail() = runTest {
        val rig = AuthSessionDriverTest.Rig(this)
        rig.effects.publishFailure = IllegalStateException("publish $user")
        rig.flow.value = authenticated(user, "rt1SECRET")
        rig.settle()
        assertLogged(rig, "Auth output Publish")
    }

    /** (a) and (b) An owner write that throws: the output names the user; the Drop follows. */
    @Test
    fun aFailingOwnerWriteLogsNoId() = runTest {
        val rig = AuthSessionDriverTest.Rig(this)
        rig.effects.ownerWriteFails = { it == user }
        rig.flow.value = authenticated(user, "rt1SECRET")
        rig.settle()
        assertLogged(rig, "Auth output PersistOwner")
        assertLogged(rig, "durable write failed")
    }

    /** (a) and (b) A guest-id save that throws: the output names the guest. */
    @Test
    fun aFailingGuestIdSaveLogsNoId() = runTest {
        val rig = AuthSessionDriverTest.Rig(this)
        rig.effects.guestIdFails = true
        rig.driver.chooseGuest(guest)
        rig.settle()
        assertLogged(rig, "Auth output SaveGuestId")
        assertLogged(rig, "durable write failed")
    }

    /** (a) and (b) A wipe that throws, before another account's data is replaced. */
    @Test
    fun aFailingWipeLogsNoExceptionText() = runTest {
        val rig = AuthSessionDriverTest.Rig(this, owner = owner)
        rig.effects.wipeFailure = IllegalStateException("disk $user")
        rig.flow.value = authenticated(user, "rt1SECRET")
        rig.settle()
        assertLogged(rig, "Auth output WipeAccountData")
        assertLogged(rig, "wipe: ")
    }

    /** (c) A validation call that throws with text that holds an id. */
    @Test
    fun aFailedValidationLogsNoExceptionText() = runTest {
        val rig = AuthSessionDriverTest.Rig(this)
        rig.effects.checkFailures["at-rt1SECRET"] = RuntimeException("Unable to resolve host $user")
        rig.flow.value = authenticated(user, "rt1SECRET")
        rig.settle()
        assertLogged(rig, "Session validation for serial")
    }
}
