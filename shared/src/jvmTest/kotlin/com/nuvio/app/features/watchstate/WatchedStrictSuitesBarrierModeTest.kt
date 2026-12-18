package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import java.lang.reflect.InvocationTargetException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * O1b W3, spec 5 "Strict mode": the strict suites in barrier mode under the shared loaded-owner
 * fixture (their own runs are base mode). Each class's tests run here with barrier mode and strict
 * lock order on and slot 1 loaded through the real load step, with its own set-up and tear-down
 * around each test. `WatchedRefusedHeadersTest` and `WatchedRefreshCredentialGuardTest` already run
 * under the fixture, so they are not repeated.
 */
class WatchedStrictSuitesBarrierModeTest {
    private val suites = listOf(
        "com.nuvio.app.features.watched.WatchedRepositoryHelpersTest",
        "com.nuvio.app.features.watched.WatchedItemsStoreTest",
        "com.nuvio.app.features.watched.StoredWatchedPayloadTest",
        "com.nuvio.app.features.watching.application.ContinueWatchingMarkWatchedTest",
        "com.nuvio.app.features.watching.sync.TraktWatchedSyncAdapterTest",
        "com.nuvio.app.features.simkl.SimklAnimeWatchedResolutionTest",
    )

    @AfterTest
    fun leave() {
        if (IdentityGate.barrierMode) OwnerFixture.exit(slot = 1)
    }

    private fun annotated(method: java.lang.reflect.Method, name: String) = method.annotations.any { it.annotationClass.java.name == name }

    @Test
    fun theStrictSuitesPassInBarrierModeUnderTheLoadedOwnerFixture() {
        val failures = mutableListOf<String>()
        var ran = 0
        for (name in suites) {
            val type = Class.forName(name)
            val methods = type.methods.sortedBy { it.name }
            val tests = methods.filter { annotated(it, "org.junit.Test") && !annotated(it, "org.junit.Ignore") }
            assertTrue(tests.isNotEmpty(), "$name has no tests")
            for (test in tests) {
                OwnerFixture.enter(slot = 1)
                try {
                    val instance = type.getDeclaredConstructor().newInstance()
                    methods.filter { annotated(it, "org.junit.Before") }.forEach { it.invoke(instance) }
                    try {
                        check(IdentityGate.barrierMode && IdentityLocks.strictLockOrder) { "the fixture left barrier mode" }
                        test.invoke(instance)
                        ran++
                    } finally {
                        methods.filter { annotated(it, "org.junit.After") }.forEach { it.invoke(instance) }
                    }
                } catch (e: InvocationTargetException) {
                    failures += "${type.simpleName}.${test.name}: ${e.targetException}"
                } catch (e: Throwable) {
                    failures += "${type.simpleName}.${test.name}: $e"
                } finally {
                    if (IdentityGate.barrierMode) OwnerFixture.exit(slot = 1)
                }
            }
        }
        if (failures.isNotEmpty()) fail("strict suites in barrier mode: ${failures.joinToString("\n")}")
        assertTrue(ran > 20, "ran only $ran tests")
    }
}
