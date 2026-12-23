package com.nuvio.app.features.trakt

import com.nuvio.app.features.watchstate.PlaybackOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.math.abs

private const val TRAKT_API_BASE_URL = "https://api.trakt.tv"

/** A Trakt HTTP answer, as far as scrobbling needs it; null from the transport = it never arrived. */
data class TraktHttpReply(
    val status: Int,
    val statusText: String = "",
    val body: String = "",
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
)

/**
 * The scrobble request loop: [attempts] tries, transport failures and 5xx retried in place (502-504
 * after [overloadedRetryDelayMs], others after [retryDelayMs] × attempt). 2xx and 409 are SENT;
 * transport failures to the end are OFFLINE; any other status is classified.
 */
internal suspend fun runTraktScrobbleAttempts(
    attempts: Int,
    retryDelayMs: Long,
    overloadedRetryDelayMs: Long,
    sleep: suspend (Long) -> Unit,
    onReply: (TraktHttpReply) -> Unit = {},
    admit: suspend () -> Boolean = { true },
    send: suspend (attempt: Int) -> TraktHttpReply?,
): TraktScrobbleDelivery {
    for (attempt in 1..attempts) {
        // Codex r4 P2: every attempt, a retry included, is admitted again; a refusal keeps the queued entry.
        if (!admit()) return TraktScrobbleDelivery.NOT_READY
        val reply = send(attempt)
        if (reply == null) {
            if (attempt < attempts) {
                sleep(retryDelayMs * attempt)
                continue
            }
            return TraktScrobbleDelivery.OFFLINE
        }
        onReply(reply)
        if (reply.status in 200..299 || reply.status == 409) return TraktScrobbleDelivery.SENT
        if (reply.status in 500..599 && attempt < attempts) {
            sleep(if (reply.status in 502..504) overloadedRetryDelayMs else retryDelayMs * attempt)
            continue
        }
        return classifyTraktScrobbleFailure(reply.status)
    }
    return TraktScrobbleDelivery.OFFLINE
}

/**
 * O2 B1a (2.4.4 item 6): an owner's Trakt connection, read while it held; [accountSlug] stamps a queued stop (R8).
 * [signIn] is the issuer's sign-in generation (a reconnect, even to the same account, is another): Codex r1 P1
 * binds a live stop's queue write and its credential to the one sign-in read here.
 */
data class TraktOwnerConnection(val accountSlug: String?, val signIn: Long = 0L)

/**
 * O2 B1a (2.4.4 item 4): Trakt's live calls for a viewing's owner. Every one is read for [PlaybackOwner]
 * and refused once it no longer holds. O2 B2: the owned replay's too (B14 ends).
 */
interface TraktOwnerPort {
    /** Whether [owner] still holds; called inside the queue write's commit section (I6). */
    fun holds(owner: PlaybackOwner): Boolean

    /** [owner]'s connection, read while it holds; null when it does not hold or nothing is connected. */
    fun connection(owner: PlaybackOwner): TraktOwnerConnection?

    /** The credential issued for [owner] (`TraktAuthRepository.credentialFor`), or null. */
    suspend fun credential(owner: PlaybackOwner): TraktCredential?

    /** The post-stop progress refresh for [owner] (R3, I13). */
    suspend fun refreshProgress(owner: PlaybackOwner)

    /** O2 B2 (item 6): [owner]'s Trakt user settings, refreshed only while it holds on the sign-in [signIn]. */
    suspend fun refreshAccount(owner: PlaybackOwner, signIn: Long)
}

/**
 * Who a live call is for. [Owned]: the tvOS app's viewing owner, every read and write bound to it.
 * [Slot]: composeApp in base mode (row IT, B26) on beta.30's current-slot path, its replay included.
 */
sealed interface TraktCallOwner {
    val profileId: Int

    data class Owned(val owner: PlaybackOwner) : TraktCallOwner {
        override val profileId: Int get() = owner.ref.slot
    }

    data class Slot(override val profileId: Int) : TraktCallOwner
}

/**
 * Trakt scrobbling behind [TraktScrobbleRepository], with every collaborator injected so the
 * request path, the write-ahead queue and the replay are unit tested (`TraktScrobbleEngineTest`).
 *
 * Live: `start` is sent once; `stop` goes through [TraktScrobbleStopOutbox.sendStop] (persisted
 * first, three attempts, dedupe, progress refresh on success). Replay: one attempt per entry, no
 * dedupe, entries checked against Trakt's playback/history first, one progress refresh at the end
 * and only when something was sent. Replays run on one worker (requests while it is busy collapse
 * into one), triggered at profile selection and by the auth watcher.
 */
class TraktScrobbleEngine(
    private val activeProfileId: () -> Int,
    /** The Slot path's current-slot credential (base mode, B26). */
    private val currentCredential: suspend () -> TraktCredential?,
    private val isAuthenticated: () -> Boolean,
    private val authenticatedChanges: () -> Flow<Boolean>,
    private val accountSlug: () -> String?,
    private val refreshAccount: suspend () -> Unit,
    /** One Trakt request, carrying the [credential] it was issued (R9); [extraHeaders] are content headers only. */
    private val http: suspend (method: String, url: String, body: String, credential: TraktCredential, extraHeaders: Map<String, String>) -> TraktHttpReply?,
    private val refreshProgress: suspend () -> Unit,
    private val port: TraktOwnerPort,
    /** O2 B2 (item 1): whom a replay of a slot is for; null = nothing runs. Base mode: [TraktCallOwner.Slot]. */
    private val replayOwner: suspend (profileId: Int) -> TraktCallOwner?,
    val queue: TraktPendingScrobbleStopQueue,
    private val now: () -> Long,
    newId: () -> String,
    private val scope: CoroutineScope,
    private val appVersion: String?,
    private val parseIsoMs: (String) -> Long?,
    private val formatIsoMs: (Long) -> String,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val trace: (String) -> Unit = {},
    private val debug: (() -> String) -> Unit = {},
    private val warn: (String) -> Unit = {},
) {
    private data class ScrobbleStamp(
        /** O2 B1a (finding 4): the owner's queue stamp, so a replaced row never inherits a skip (T-B22). */
        val ownerStamp: String,
        val action: String,
        val itemKey: String,
        val progress: Float,
        val timestampMs: Long,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    @Volatile
    private var lastScrobbleStamp: ScrobbleStamp? = null

    val outbox = TraktScrobbleStopOutbox(
        queue = queue,
        activeProfileId = activeProfileId,
        isConnected = { profileId -> activeProfileId() == profileId && isAuthenticated() },
        accountSlug = accountSlug,
        now = now,
        newId = newId,
        log = trace,
        port = port,
    )

    @Volatile
    private var authWatcher: Job? = null

    @Volatile
    private var replayWorker: Job? = null
    private val replayRequests = Channel<Int>(Channel.CONFLATED)

    suspend fun send(owner: TraktCallOwner, action: String, item: TraktScrobbleItem, progressPercent: Float) {
        val clamped = progressPercent.coerceIn(0f, 100f)
        when (action) {
            // BUG-220: persisted before it is sent, replayed later if it does not land.
            "stop" -> {
                // Codex r1 P1: one sign-in from the queue write to the send, the one connected now.
                val bound = (owner as? TraktCallOwner.Owned)?.let { port.connection(it.owner) }
                val binding = if (owner is TraktCallOwner.Owned) TraktScrobbleStopOutbox.Bound.To(bound) else TraktScrobbleStopOutbox.Bound.ReadNow
                outbox.sendStop(owner, item, clamped, binding) { stopItem, progress ->
                    deliver(owner, action, stopItem, progress, replay = false, signIn = bound?.signIn ?: NO_SIGN_IN)
                }
            }
            "start" -> {
                outbox.onSessionStarted(owner, item.itemKey)
                deliver(owner, action, item, clamped, replay = false)
            }
            else -> deliver(owner, action, item, clamped, replay = false)
        }
    }

    /** BUG-231: the open session's position, kept as a provisional pending stop. Sends nothing. */
    suspend fun noteSessionProgress(owner: TraktCallOwner, item: TraktScrobbleItem, progressPercent: Float): Boolean =
        outbox.noteSessionProgress(owner, item, progressPercent.coerceIn(0f, 100f))

    /** The dedupe stamp of [owner]: its queue stamp, or (base mode) its slot. */
    private fun stampOf(owner: TraktCallOwner): String = when (owner) {
        is TraktCallOwner.Owned -> owner.owner.ref.queueStamp()
        is TraktCallOwner.Slot -> "slot:${owner.profileId}"
    }

    /**
     * One scrobble request. A live stop retries in place; a replay sends once and leaves the retry
     * to the next drain. A live stop refreshes Trakt progress on success; a drain refreshes at its end.
     */
    private suspend fun deliver(
        owner: TraktCallOwner,
        action: String,
        item: TraktScrobbleItem,
        clampedProgress: Float,
        replay: Boolean,
        signIn: Long? = null,
    ): TraktScrobbleDelivery {
        // O2 B1a (B4, B6, T-B6 live): an owned send asks for its owner's credential, refused once it
        // no longer holds; its retries reuse it (B15). The Slot path is beta.30's (B14, B26).
        val credential = when (owner) {
            is TraktCallOwner.Owned -> port.credential(owner.owner)?.takeIf { signIn == null || it.generation == signIn } ?: run {
                trace("[WatchState] tracker skipped provider=trakt reason=owner action=$action slot=${owner.profileId}")
                return TraktScrobbleDelivery.NOT_READY
            }
            is TraktCallOwner.Slot -> {
                if (activeProfileId() != owner.profileId) return TraktScrobbleDelivery.NOT_READY
                val current = currentCredential() ?: return TraktScrobbleDelivery.NOT_READY
                if (activeProfileId() != owner.profileId) return TraktScrobbleDelivery.NOT_READY
                current
            }
        }
        val stamp = stampOf(owner)
        if (!replay && shouldSkip(stamp, action, item.itemKey, clampedProgress)) {
            return TraktScrobbleDelivery.SKIPPED
        }

        val url = "$TRAKT_API_BASE_URL/scrobble/$action"
        val requestBody = json.encodeToString(TraktScrobbleRequest.serializer(), buildRequestBody(item, clampedProgress))
        val contentHeaders = mapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
        )
        val requestHeaders = contentHeaders + credential.headers
        debug {
            "Trakt scrobble $action${if (replay) " (replay)" else ""} request\nurl=$url\n" +
                "headers=${requestHeaders.redactedForLogs().formatForLog()}\nbody=${requestBody.ifBlank { "<empty>" }}"
        }

        val attempts = if (action == "stop" && !replay) MAX_STOP_RETRIES + 1 else 1
        val result = runTraktScrobbleAttempts(
            attempts = attempts,
            retryDelayMs = RETRY_DELAY_MS,
            overloadedRetryDelayMs = OVERLOADED_RETRY_DELAY_MS,
            sleep = sleep,
            // The one issuer decides each attempt: the owner holds and it is still the same sign-in.
            admit = { owner !is TraktCallOwner.Owned || port.credential(owner.owner)?.generation == credential.generation },
            send = { attempt ->
                http("POST", url, requestBody, credential, contentHeaders).also { reply ->
                    if (reply == null) warn("Trakt scrobble $action transport failure on attempt $attempt/$attempts")
                }
            },
            onReply = { reply ->
                debug {
                    "Trakt scrobble $action response\nstatus=${reply.status} ${reply.statusText.ifBlank { "<no-status-text>" }}\n" +
                        "url=${reply.url}\nheaders=${reply.headers.formatForLog()}\nbody=${reply.body.ifBlank { "<empty>" }}"
                }
                val line = if (reply.status in 200..299 || reply.status == 409) {
                    "Trakt scrobble $action status=${reply.status}${if (replay) " (replay)" else ""}"
                } else {
                    "Failed Trakt scrobble $action: HTTP ${reply.status} ${reply.statusText.ifBlank { "<no-status-text>" }}"
                }
                if (action == "stop") trace(line) else if (reply.status !in 200..299 && reply.status != 409) warn(line)
            },
        )
        if (result != TraktScrobbleDelivery.SENT) return result

        lastScrobbleStamp = ScrobbleStamp(
            ownerStamp = stamp,
            action = action,
            itemKey = item.itemKey,
            progress = clampedProgress,
            timestampMs = now(),
        )
        if (action == "stop" && !replay) {
            when (owner) {
                is TraktCallOwner.Owned -> port.refreshProgress(owner.owner)
                is TraktCallOwner.Slot -> refreshProgress()
            }
        }
        return TraktScrobbleDelivery.SENT
    }

    private fun shouldSkip(ownerStamp: String, action: String, itemKey: String, progress: Float): Boolean {
        val last = lastScrobbleStamp ?: return false
        val isSameWindow = now() - last.timestampMs < MIN_SEND_INTERVAL_MS
        val isSameProfile = last.ownerStamp == ownerStamp
        val isSameAction = last.action == action
        val isSameItem = last.itemKey == itemKey
        val isNearProgress = abs(last.progress - progress) <= PROGRESS_WINDOW
        if (action == "stop" && last.action == "start" && isSameItem && isSameProfile) return false
        return isSameWindow && isSameProfile && isSameAction && isSameItem && isNearProgress
    }

    // ── Replay triggers ─────────────────────────────────────────────────────────────────────

    /**
     * Profile-selection hook: the launch drain. The first call arms the auth watcher, whose first
     * emission (the current auth state) covers this selection; later calls request a drain.
     */
    fun onProfileChanged(profileId: Int) {
        outbox.onProfileChanged()
        if (!armAuthWatcher()) requestReplay(profileId)
    }

    /** Queues a drain of the active profile's pending stops on the replay worker. */
    fun requestReplay(profileId: Int = activeProfileId()) {
        ensureReplayWorker()
        replayRequests.trySend(profileId)
    }

    /**
     * Arms the auth watcher once; true when this call armed it. The null-check-then-launch here and
     * in [ensureReplayWorker] can race (two callers arm two watchers or two workers); that is
     * harmless: every drain runs under the outbox's drain mutex, so the worst case is one extra,
     * serialised drain.
     */
    private fun armAuthWatcher(): Boolean {
        if (authWatcher != null) return false
        authWatcher = scope.launch {
            authenticatedChanges().distinctUntilChanged().collect { authenticated ->
                if (authenticated) requestReplay(activeProfileId())
            }
        }
        return true
    }

    private fun ensureReplayWorker() {
        if (replayWorker != null) return
        replayWorker = scope.launch {
            for (profileId in replayRequests) {
                // One failed drain must not end the worker, or no later request would ever run.
                try {
                    replay(profileId)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    trace("Trakt pending stop replay failed: ${error::class.simpleName}: ${error.message} (kept)")
                }
            }
        }
    }

    /**
     * Drains [profileId]'s pending stops now (the worker's body; tests call it directly). O2 B2 (items 2
     * and 3): an owned drain reads, writes and sends as its owner, on the sign-in of the credential issued
     * here; a Slot drain is base mode's (B26).
     */
    suspend fun replay(profileId: Int = activeProfileId()): TraktPendingStopDrainResult {
        val owner = replayOwner(profileId) ?: return TraktPendingStopDrainResult()
        val owned = (owner as? TraktCallOwner.Owned)?.owner
        if (owned == null && activeProfileId() != profileId) return TraktPendingStopDrainResult()
        val gate = outbox.writerGate(owner)
        if (queue.pending(profileId, gate).isEmpty()) return TraktPendingStopDrainResult()
        val credential = if (owned != null) port.credential(owned) else currentCredential()
        if (credential == null) {
            trace("Trakt pending stop replay deferred: no Trakt auth for profile $profileId (kept)")
            return TraktPendingStopDrainResult(kept = queue.pending(profileId, gate).size)
        }
        val signIn = credential.generation.takeIf { owned != null }
        val result = outbox.drain(owner, remote(credential), signIn) { item, progress ->
            deliver(owner, "stop", item, progress, replay = true, signIn = signIn)
        }
        trace(
            "Trakt pending stop replay done profile=$profileId sent=${result.sent} kept=${result.kept} " +
                "dropped=${result.dropped} superseded=${result.superseded}",
        )
        if (result.sent > 0) if (owned != null) port.refreshProgress(owned) else refreshProgress()
        return result
    }

    // ── Clearing ────────────────────────────────────────────────────────────────────────────

    /** Trakt disconnect: drops [profileId]'s queue under the queue lock. */
    suspend fun clearPendingStops(profileId: Int) = queue.clearProfile(profileId)

    suspend fun clearPendingStops(profileId: Int, stillOwned: () -> Boolean) = queue.clearProfile(profileId, stillOwned)

    /**
     * Non-suspending callers (profile removal): clears under the lock once any write already
     * holding it has finished, and bumps only that profile's generation.
     */
    fun clearPendingStopsAsync(profileId: Int) {
        scope.launch { queue.clearProfile(profileId) }
    }

    /**
     * Sign-out: the platform cleaner erases the keys (AccountDataStores); this marks every in-flight
     * queue write stale so none is written back, forgets session state, and clears every slot again
     * under the lock once any write already holding it has finished.
     */
    fun onAccountDataWiped(profileIds: Iterable<Int>) {
        queue.invalidate()
        lastScrobbleStamp = null
        scope.launch {
            outbox.reset()
            queue.wipeAll(profileIds)
        }
    }

    // ── Trakt reads for the replay pre-checks ───────────────────────────────────────────────

    private fun remote(credential: TraktCredential): TraktReplayRemote = object : TraktReplayRemote {
        private val readHeaders = mapOf("Accept" to "application/json")

        override fun accountSlug(): String? = this@TraktScrobbleEngine.accountSlug()

        override suspend fun refreshAccount() = this@TraktScrobbleEngine.refreshAccount()

        override suspend fun playback(): List<TraktRemoteProgress>? {
            val movies = get("$TRAKT_API_BASE_URL/sync/playback/movies") ?: return null
            val episodes = get("$TRAKT_API_BASE_URL/sync/playback/episodes") ?: return null
            return (movies + episodes).mapNotNull { row -> row.toRemote(row.pausedAt)?.copy(progress = row.progress) }
        }

        override suspend fun playsSince(kind: String, sinceMs: Long): List<TraktRemoteProgress>? {
            val type = if (kind == TraktPendingScrobbleItem.KIND_MOVIE) "movies" else "episodes"
            val startAt = formatIsoMs(sinceMs)
            val rows = get("$TRAKT_API_BASE_URL/sync/history/$type?start_at=$startAt&limit=$HISTORY_LIMIT") ?: return null
            return rows.mapNotNull { it.toRemote(it.watchedAt) }
        }

        private suspend fun get(url: String): List<PendingStopRemoteRow>? {
            val reply = http("GET", url, "", credential, readHeaders) ?: return null
            if (reply.status !in 200..299) {
                trace("Trakt pending stop check failed: HTTP ${reply.status} for ${url.substringAfter(TRAKT_API_BASE_URL)}")
                return null
            }
            return runCatching { json.decodeFromString(ListSerializer(PendingStopRemoteRow.serializer()), reply.body) }
                .getOrNull()
        }

        private fun PendingStopRemoteRow.toRemote(at: String?): TraktRemoteProgress? {
            val atMs = at?.let(parseIsoMs) ?: return null
            movie?.ids?.let { ids ->
                return TraktRemoteProgress(kind = TraktPendingScrobbleItem.KIND_MOVIE, ids = ids, atMs = atMs)
            }
            val showIds = show?.ids ?: return null
            val episode = episode ?: return null
            return TraktRemoteProgress(
                kind = TraktPendingScrobbleItem.KIND_EPISODE,
                ids = showIds,
                season = episode.season,
                number = episode.number,
                atMs = atMs,
            )
        }
    }

    // ── Request body ────────────────────────────────────────────────────────────────────────

    private fun buildRequestBody(item: TraktScrobbleItem, clampedProgress: Float): TraktScrobbleRequest =
        when (item) {
            is TraktScrobbleItem.Movie -> TraktScrobbleRequest(
                movie = TraktMovieBody(title = item.title, year = item.year, ids = item.ids.toRequestBodyOrNull()),
                progress = clampedProgress,
                appVersion = appVersion,
            )
            is TraktScrobbleItem.Episode -> TraktScrobbleRequest(
                show = TraktShowBody(title = item.showTitle, year = item.showYear, ids = item.showIds.toRequestBodyOrNull()),
                episode = TraktEpisodeBody(title = item.episodeTitle, season = item.season, number = item.number),
                progress = clampedProgress,
                appVersion = appVersion,
            )
        }

    private fun TraktExternalIds.toRequestBodyOrNull(): TraktIdsBody? {
        if (trakt == null && imdb.isNullOrBlank() && tmdb == null) return null
        return TraktIdsBody(trakt = trakt, imdb = imdb, tmdb = tmdb)
    }

    private fun Map<String, String>.redactedForLogs(): Map<String, String> =
        entries.associate { (key, value) ->
            key to when {
                key.equals("authorization", ignoreCase = true) -> redactBearerValue(value)
                key.equals("trakt-api-key", ignoreCase = true) -> "<redacted>"
                else -> value
            }
        }

    private fun Map<String, String>.formatForLog(): String =
        entries
            .sortedBy { it.key.lowercase() }
            .joinToString(prefix = "{", postfix = "}") { (key, value) -> "$key=$value" }

    private fun redactBearerValue(value: String): String {
        val tokenPrefix = "Bearer "
        if (!value.startsWith(tokenPrefix, ignoreCase = true)) return "<redacted>"
        val token = value.removePrefix(tokenPrefix).trim()
        if (token.isBlank()) return "Bearer <redacted>"
        return "Bearer ${token.take(6)}...${token.takeLast(4)}"
    }

    companion object {
        const val MIN_SEND_INTERVAL_MS = 8_000L
        /** An owned stop with no connection bound: no credential matches it. */
        private const val NO_SIGN_IN = -1L
        const val PROGRESS_WINDOW = 1.5f
        const val MAX_STOP_RETRIES = 2
        const val RETRY_DELAY_MS = 1_500L
        const val OVERLOADED_RETRY_DELAY_MS = 5_000L
        const val HISTORY_LIMIT = 100
    }
}

@Serializable
private data class PendingStopRemoteRow(
    @SerialName("paused_at") val pausedAt: String? = null,
    @SerialName("watched_at") val watchedAt: String? = null,
    @SerialName("progress") val progress: Float? = null,
    @SerialName("movie") val movie: PendingStopRemoteMedia? = null,
    @SerialName("show") val show: PendingStopRemoteMedia? = null,
    @SerialName("episode") val episode: PendingStopRemoteEpisode? = null,
)

@Serializable
private data class PendingStopRemoteMedia(
    @SerialName("ids") val ids: TraktExternalIds? = null,
)

@Serializable
private data class PendingStopRemoteEpisode(
    @SerialName("season") val season: Int? = null,
    @SerialName("number") val number: Int? = null,
)

@Serializable
private data class TraktScrobbleRequest(
    @SerialName("movie") val movie: TraktMovieBody? = null,
    @SerialName("show") val show: TraktShowBody? = null,
    @SerialName("episode") val episode: TraktEpisodeBody? = null,
    @SerialName("progress") val progress: Float,
    @SerialName("app_version") val appVersion: String? = null,
)

@Serializable
private data class TraktMovieBody(
    @SerialName("title") val title: String? = null,
    @SerialName("year") val year: Int? = null,
    @SerialName("ids") val ids: TraktIdsBody? = null,
)

@Serializable
private data class TraktShowBody(
    @SerialName("title") val title: String? = null,
    @SerialName("year") val year: Int? = null,
    @SerialName("ids") val ids: TraktIdsBody? = null,
)

@Serializable
private data class TraktEpisodeBody(
    @SerialName("title") val title: String? = null,
    @SerialName("season") val season: Int? = null,
    @SerialName("number") val number: Int? = null,
)

@Serializable
private data class TraktIdsBody(
    @SerialName("trakt") val trakt: Int? = null,
    @SerialName("imdb") val imdb: String? = null,
    @SerialName("tmdb") val tmdb: Int? = null,
)
