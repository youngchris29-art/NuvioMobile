package com.nuvio.app.features.plugins

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.PushCapture
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityProfileOps
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.core.identity.TransitionResult
import com.nuvio.app.core.identity.Verdict
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.storage.PeekedPayload
import com.nuvio.app.core.storage.StagedPayload
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/** A point a fake stops at until the test lets it go on. */
internal class Hold {
    private val arrived = CompletableDeferred<Unit>()
    private val open = CompletableDeferred<Unit>()

    suspend fun pass() {
        arrived.complete(Unit)
        open.await()
    }

    suspend fun reached() = withTimeout(20_000) { arrived.await() }
    val isReached: Boolean get() = arrived.isCompleted
    fun release() { open.complete(Unit) }
}

internal data class SentList(val signIn: String, val slot: Int, val urls: List<String>)
internal data class ServerRead(val account: AccountKey, val slot: Int)

/**
 * The real repository, gate, work registry and barrier; fakes only for the download, the server, the
 * sender and the files. Every fake notes a fault if it is called under the commit lock, and [close]
 * fails the test for it. Each rig has its own accounts, because an upload's id outlives a wipe.
 */
internal class PluginRig {
    private val lock = SynchronizedObject()
    private val number = ++made
    private val faults = mutableListOf<String>()
    private val holds = mutableListOf<Hold>()
    private var active = 0

    val a: AccountKey = AccountKey.Account("rig$number-a")
    val b: AccountKey = AccountKey.Account("rig$number-b")
    var serial = 1L
    var slot = 1

    /** Slots that use the primary's plugins. */
    var sharing: Set<Int> = emptySet()
        set(value) { field = value; showProfiles() }

    // ---- The server and the sign-in

    val server = mutableMapOf<Pair<AccountKey, Int>, List<String>>()
    val reads = mutableListOf<ServerRead>()
    val sent = mutableListOf<SentList>()
    val captures = mutableListOf<Boolean>()
    val downloads = mutableListOf<String>()
    var feeds = 0

    /** The sign-in has run out: it is refused until a library read renewed it and the lane was told. */
    var expired = false
    var readRenews = true
    private var renewed = false
    var readFailure: () -> Throwable? = { null }
    var sendFailure: () -> Throwable? = { null }
    var downloadFailure: (String) -> Throwable? = { null }

    /** Taken in order, one per call; no entry: the call goes straight through. */
    val readHolds = ArrayDeque<Hold>()
    val readAnswerHolds = ArrayDeque<Hold>()
    val captureHolds = ArrayDeque<Hold>()
    val sendHolds = ArrayDeque<Hold>()
    val stageHolds = ArrayDeque<Hold>()
    val renameHolds = ArrayDeque<Hold>()
    val peekHolds = ArrayDeque<Hold>()
    val downloadHolds = mutableMapOf<String, Hold>()

    fun hold(into: ArrayDeque<Hold>): Hold = newHold().also { synchronized(lock) { into.addLast(it) } }
    fun holdDownload(url: String): Hold = newHold().also { synchronized(lock) { downloadHolds[url] = it } }
    private fun newHold() = Hold().also { synchronized(lock) { holds += it } }

    /** What an address serves: its version and its providers, by id; a false one is shipped disabled. */
    val manifests = mutableMapOf<String, Pair<String, Map<String, Boolean>>>()

    // ---- The files

    val files = mutableMapOf<Int, String>()
    val oldFiles = mutableMapOf<Int, String>()
    val writes = mutableListOf<Int>()
    var writeFails = false

    private fun <T> call(name: String, block: () -> T): T {
        if (IdentityLocks.commitDepth > 0) synchronized(lock) { faults += "$name under the commit lock" }
        synchronized(lock) { active++ }
        try { return block() } finally { synchronized(lock) { active-- } }
    }

    private suspend fun <T> suspending(name: String, block: suspend () -> T): T {
        if (IdentityLocks.commitDepth > 0) synchronized(lock) { faults += "$name under the commit lock" }
        synchronized(lock) { active++ }
        try { return block() } finally { synchronized(lock) { active-- } }
    }

    private suspend fun ArrayDeque<Hold>.stop() { synchronized(lock) { removeFirstOrNull() }?.pass() }
    private fun ArrayDeque<Hold>.stopBlocking() { synchronized(lock) { removeFirstOrNull() }?.let { runBlocking { it.pass() } } }

    private fun liveAccount(): AccountKey = IdentityRuntime.snapshot().latestAccount

    fun ports(pushClockMs: Long = 120_000L) = PluginPorts(
        download = { url ->
            suspending("download") {
                synchronized(lock) { downloads += url }
                onDownload()
                synchronized(lock) { downloadHolds.remove(url) }?.pass()
                downloadFailure(url)?.let { throw it }
                val (version, providers) = synchronized(lock) { manifests[url] } ?: ("" to emptyMap())
                if (url.endsWith(".js")) "code of $url" else manifestText(url, version, providers)
            }
        },
        readList = { slot ->
            suspending("read") {
                readHolds.stop()
                // The live sign-in, as the library uses it.
                val account = liveAccount()
                synchronized(lock) { reads += ServerRead(account, slot) }
                val answer = synchronized(lock) { server[account to slot].orEmpty() }
                if (readRenews) renewed = true
                readAnswerHolds.stop()
                readFailure()?.let { throw it }
                answer
            }
        },
        capture = { token ->
            suspending("capture") {
                captureHolds.stop()
                val allowed = !expired && IdentityGate.check(token, CommitKind.RemoteSend) == Verdict.Commit
                synchronized(lock) { captures += allowed }
                if (allowed) PushCapture("${token.scope.account.storageKey()}#${token.authSerial}", "https://rig.test/rest/v1/", "key") else null
            }
        },
        feedSession = { suspending("feed") { feeds++; if (renewed) expired = false } },
        send = { capture, list ->
            suspending("send") {
                synchronized(lock) { sent += SentList(capture.accessToken, list.profileId, list.items.map { it.url }) }
                sendHolds.stop()
                sendFailure()?.let { throw it }
                val account = AccountKey.parse(capture.accessToken.substringBefore('#'))!!
                synchronized(lock) { server[account to list.profileId] = list.items.map { it.url } }
            }
        },
        peek = { slot ->
            call("peek") {
                peekHolds.stopBlocking()
                synchronized(lock) { files[slot]?.let { PeekedPayload(it, old = false) } ?: oldFiles[slot]?.let { PeekedPayload(it, old = true) } }
            }
        },
        stage = { slot, _, payload ->
            call("stage") {
                stageHolds.stopBlocking()
                if (writeFails) null else StagedPayload(
                    rename = {
                        call("rename") {
                            renameHolds.stopBlocking()
                            synchronized(lock) { files[slot] = payload; oldFiles.remove(slot); writes += slot }
                            true
                        }
                    },
                    discard = {},
                )
            }
        },
        pushClockMs = pushClockMs,
    )

    private fun manifestText(url: String, version: String, providers: Map<String, Boolean>): String {
        val scrapers = providers.entries.joinToString(",") { (id, enabled) ->
            """{"id":"$id","name":"$id","version":"$version","filename":"$id.js","enabled":$enabled}"""
        }
        return """{"name":"${nameOf(url)}","version":"$version","scrapers":[$scrapers]}"""
    }

    // ---- Who is there

    fun enter(pushClockMs: Long = 120_000L): PluginRig {
        resetIdentityForTest(slot = 1, serial = serial, activeSlot = { slot })
        IdentityRuntime.authSerial = { serial }
        IdentityBarrier.profileOps = object : IdentityProfileOps {
            override fun listedRows() = rows()
            override fun writeSelection(slot: Int) { this@PluginRig.slot = slot; showProfiles() }
            override fun fanOut(slot: Int) { beforeHook(); PluginRepository.onProfileChanged(slot); afterHook() }
            override fun applyActiveRemoved() = Unit
            override fun isListed(slot: Int) = rows().any { it.profileIndex == slot }
        }
        IdentityGate.barrierMode = true
        IdentityRuntime.setForTest(
            BarrierState.initial(1).copy(scope = IdentityScope(a, 1), latestAccount = a, epoch = IdentityEpoch(1)),
        )
        PluginRepository.clearLocalState()
        showProfiles()
        PluginRepository.ports = ports(pushClockMs)
        return this
    }

    /** Around the repository's part of a switch, in the wipe before it, and in every download. */
    var beforeHook: () -> Unit = {}
    var afterHook: () -> Unit = {}
    var onWipe: () -> Unit = {}
    var onDownload: suspend () -> Unit = {}

    private fun rows() = (1..3).map { NuvioProfile(id = "srv-$it", profileIndex = it, name = "P$it", usesPrimaryPlugins = it in sharing) }

    private fun showProfiles() {
        val rows = rows()
        ProfileRepository.setStateForTest(ProfileState(profiles = rows, activeProfile = rows.first { it.profileIndex == slot }, isLoaded = true))
    }

    suspend fun switchTo(slot: Int) { assertIs<TransitionResult.Done>(IdentityBarrier.selectProfile(slot)) }

    /** The slot's list as the file has it, read again after a stay on another one. */
    suspend fun reload() {
        switchTo(if (slot == 2) 3 else 2)
        switchTo(1)
        PluginRepository.initialize()
    }

    /** A switch that drains and then applies nothing. */
    suspend fun calledOffSwitch() {
        val request = SelectRequest(2, AccountToken(b, 99), SelectOrigin.PickerTap, rows()[1])
        assertIs<TransitionResult.Preempted>(IdentityBarrier.selectProfile(request))
    }

    var eraseFails = false

    /** The wipe as the sign-out chain runs it: the repository's hook, then the files are erased. */
    fun signOut() {
        IdentityImmediate.accountWipe {
            onWipe()
            PluginRepository.clearLocalState()
            afterHook()
            if (!eraseFails) synchronized(lock) { files.clear(); oldFiles.clear() }
        }
        publish(AuthState.Unauthenticated)
        IdentityImmediate.chainEnded()
    }

    /** A sign-in, without a wipe before it. Like the app's, it shows profile 1. */
    fun signIn(account: AccountKey) {
        IdentityImmediate.serialChanging()
        serial++
        publish(
            when (account) {
                is AccountKey.Account -> AuthState.Authenticated(account.userId, null, isAnonymous = false)
                is AccountKey.Guest -> AuthState.Authenticated(account.guestId, null, isAnonymous = true)
                AccountKey.None -> AuthState.Unauthenticated
            },
        )
        IdentityImmediate.chainEnded()
    }

    private fun publish(state: AuthState) {
        if (AccountKey.of(state) != liveAccount()) { slot = 1; showProfiles() }
        IdentityImmediate.publishAuth(state) {}
    }

    /** A new sign-in of the same account: only the serial moves. */
    fun newSerial() {
        IdentityImmediate.serialChanging()
        serial++
        IdentityImmediate.chainEnded()
    }

    // ---- What the test sees

    val urls: List<String> get() = PluginRepository.uiState.value.repositories.map { it.manifestUrl }
    fun repository(url: String) = PluginRepository.uiState.value.repositories.first { it.manifestUrl == url }
    fun switches(): Map<String, Boolean> = PluginRepository.uiState.value.scrapers.associate { it.id.substringAfterLast(':') to it.enabled }

    fun stored(slot: Int): StoredPluginsState? =
        synchronized(lock) { files[slot] }?.let { PluginRepository.json.decodeFromString(it) }

    fun storedUrls(slot: Int): List<String>? = stored(slot)?.repositories?.map { it.manifestUrl }

    /** An account's file as this build writes it; [owner] null is one from before this build. */
    fun file(
        vararg urls: String,
        owner: String? = a.storageKey(),
        updated: Long = currentEpochMillis(),
        providers: Map<String, Boolean> = mapOf("p" to true),
    ): String = PluginRepository.json.encodeToString(
        StoredPluginsState(
            owner = owner,
            repositories = urls.map { StoredPluginRepository(it, nameOf(it), version = "1", scraperCount = providers.size, lastUpdated = updated) },
            scrapers = urls.flatMap { url ->
                providers.map { (id, enabled) ->
                    StoredPluginScraper(
                        "${url.lowercase()}:$id", url, id, "", "1", "$id.js", listOf("movie", "tv"), enabled = enabled, manifestEnabled = true,
                        code = "code of ${url.removeSuffix("manifest.json")}$id.js",
                    )
                }
            },
        ),
    )

    suspend fun eventually(what: String, check: () -> Boolean) {
        withTimeoutOrNull(20_000) { while (!check()) delay(5) } ?: fail("never: $what; urls=$urls reads=$reads sent=$sent writes=$writes")
    }

    /** Long enough for anything already started to be seen; for what must NOT happen. */
    suspend fun settle(ms: Long = 150) {
        delay(ms)
        eventually("the fakes are idle or held") { synchronized(lock) { active <= holds.count { it.isReached } } }
    }

    fun close() = runBlocking {
        synchronized(lock) { holds.toList() }.forEach(Hold::release)
        PluginRepository.clearLocalState()
        withTimeoutOrNull(20_000) { while (synchronized(lock) { active } > 0) delay(5) }
        delay(20)
        IdentityGate.barrierMode = false
        resetIdentityForTest()
        ProfileRepository.setStateForTest(ProfileState())
        PluginRepository.ports = PluginPorts()
        assertEquals(emptyList(), faults)
    }

    companion object {
        private var made = 0
        const val X = "https://x.test/manifest.json"
        const val Y = "https://y.test/manifest.json"
        const val Z = "https://z.test/manifest.json"
        fun nameOf(url: String) = url.removePrefix("https://").substringBefore('.').uppercase()
    }
}

/** One rig, in real time on the test's thread; [PluginRig.close] always runs. */
internal fun pluginTest(pushClockMs: Long = 120_000L, body: suspend CoroutineScope.(PluginRig) -> Unit) {
    val rig = PluginRig().apply {
        listOf(PluginRig.X, PluginRig.Y, PluginRig.Z).forEach { manifests[it] = "1" to mapOf("p" to true) }
    }.enter(pushClockMs)
    try {
        runBlocking { withTimeout(120_000) { body(rig) } }
    } finally {
        rig.close()
    }
}
