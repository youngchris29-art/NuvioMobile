package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watchstate.CredentialLoadGate
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/*
 * BUG-220: a write-ahead queue for Trakt `/scrobble/stop`.
 *
 * With Watch Progress Source = Trakt the read side hides every local row Trakt can represent
 * (`WatchProgressSourceProjection`), so after a relaunch a resume position exists only if the
 * session's single `/scrobble/stop` reached Trakt. That request used to be fire-and-forget: no
 * auth yet, a profile change mid-flight, a 5xx after the retries, being offline, or the app being
 * killed before it landed all dropped it silently.
 *
 * Now every stop is persisted BEFORE it is sent, deleted once Trakt answers 2xx/409 (or rejects it
 * for good), and replayed later when it did not land: at profile selection (every launch enters
 * through it) and whenever Trakt auth becomes available. Only stops are ever replayed, never
 * starts. Before replaying, the drain reads what Trakt holds now (`/sync/playback`, and
 * `/sync/history` since the stop was queued) and drops an entry Trakt already has, or that newer
 * activity elsewhere supersedes, so a replay can neither add a duplicate play nor overwrite newer
 * progress. BUG-231: a session that never sends its stop at all (a crash, a force-quit) is covered
 * by a PROVISIONAL stop: while a session plays, its position is written here every
 * [TraktScrobbleStopOutbox.provisionalIntervalMs]; the clean stop supersedes it, and after a kill
 * the next launch's drain sends it like any other pending stop, behind the same checks.
 * The reads are lazy (playback once, history at most once per kind, each when the first
 * entry needs it): an entry that cannot be checked is never sent, and the drain stops there, but
 * entries before the failed read may already have been sent. Entries are bounded per profile and by age (24 h at or above the watched threshold,
 * 48 h below it).
 */

/** Trakt marks an item watched at or above this progress; a stop there adds a history play. */
const val TRAKT_WATCHED_PROGRESS = 80f

/** Serializable snapshot of a [TraktScrobbleItem] (the sealed item itself is not serializable). */
@Serializable
data class TraktPendingScrobbleItem(
    val kind: String,
    val title: String? = null,
    val year: Int? = null,
    val trakt: Int? = null,
    val imdb: String? = null,
    val tmdb: Int? = null,
    val slug: String? = null,
    val season: Int? = null,
    val number: Int? = null,
    val episodeTitle: String? = null,
) {
    fun toScrobbleItem(): TraktScrobbleItem? {
        val ids = TraktExternalIds(trakt = trakt, imdb = imdb, tmdb = tmdb, slug = slug)
        if (!ids.hasAnyId()) return null
        return when (kind) {
            KIND_MOVIE -> TraktScrobbleItem.Movie(title = title, year = year, ids = ids)
            KIND_EPISODE -> TraktScrobbleItem.Episode(
                showTitle = title,
                showYear = year,
                showIds = ids,
                season = season ?: return null,
                number = number ?: return null,
                episodeTitle = episodeTitle,
            )
            else -> null
        }
    }

    /**
     * Whether [remote] (a Trakt playback or history row) is this item: same kind, any shared id
     * (for an episode, the show's ids), and for an episode the same season and number.
     */
    fun matches(remote: TraktRemoteProgress): Boolean {
        if (remote.kind != kind) return false
        val ids = remote.ids
        val sameId = (trakt != null && trakt == ids.trakt) ||
            (!imdb.isNullOrBlank() && imdb.equals(ids.imdb, ignoreCase = true)) ||
            (tmdb != null && tmdb == ids.tmdb) ||
            (!slug.isNullOrBlank() && slug.equals(ids.slug, ignoreCase = true))
        if (!sameId) return false
        return kind == KIND_MOVIE || (season == remote.season && number == remote.number)
    }

    companion object {
        const val KIND_MOVIE = "movie"
        const val KIND_EPISODE = "episode"

        fun from(item: TraktScrobbleItem): TraktPendingScrobbleItem = when (item) {
            is TraktScrobbleItem.Movie -> TraktPendingScrobbleItem(
                kind = KIND_MOVIE,
                title = item.title,
                year = item.year,
                trakt = item.ids.trakt,
                imdb = item.ids.imdb,
                tmdb = item.ids.tmdb,
                slug = item.ids.slug,
            )
            is TraktScrobbleItem.Episode -> TraktPendingScrobbleItem(
                kind = KIND_EPISODE,
                title = item.showTitle,
                year = item.showYear,
                trakt = item.showIds.trakt,
                imdb = item.showIds.imdb,
                tmdb = item.showIds.tmdb,
                slug = item.showIds.slug,
                season = item.season,
                number = item.number,
                episodeTitle = item.episodeTitle,
            )
        }
    }
}

/**
 * One persisted stop. [attempts] counts HTTP failures only (being offline is not the entry's
 * fault). [accountSlug] is the Trakt user the stop was meant for, when known; a replay into a
 * different account drops it.
 */
@Serializable
data class TraktPendingScrobbleStop(
    val id: String,
    val profileId: Int,
    val itemKey: String,
    val item: TraktPendingScrobbleItem,
    val progress: Float,
    val createdAtMs: Long,
    val attempts: Int = 0,
    val accountSlug: String? = null,
    /** BUG-231: written while the session was still playing (no stop was ever sent for it). */
    val provisional: Boolean = false,
    /**
     * O2 B1a (2.2 B3): the owner's `ProfileRef.queueStamp()`; null only in entries written before O2.
     * Serialised to this TV's queue file only, never logged.
     */
    val ownerStamp: String? = null,
)

/**
 * A row Trakt holds now: a paused playback ([atMs] = `paused_at`, [progress] its percentage) or a
 * history play (`watched_at`, no progress).
 */
data class TraktRemoteProgress(
    val kind: String,
    val ids: TraktExternalIds,
    val season: Int? = null,
    val number: Int? = null,
    val atMs: Long,
    val progress: Float? = null,
)

/**
 * The persisted per-profile list. Every mutation is a fresh read-modify-write under one mutex that
 * touches only entries still present, and is not written back when a wipe of its profile
 * ([clearProfile]) or of every profile ([invalidate], [wipeAll]) happened since it read: a sign-out
 * wipe or a disconnect clear that lands mid-drain is never resurrected. Generations are kept per
 * profile (bumped under the lock) plus one global one (bumped by a sign-out, possibly outside the
 * lock), so clearing one profile never discards another profile's write.
 */
class TraktPendingScrobbleStopQueue(
    private val load: (profileId: Int) -> String?,
    private val save: (profileId: Int, payload: String) -> Unit,
    private val clear: (profileId: Int) -> Unit,
    private val now: () -> Long,
    val maxPerProfile: Int = DEFAULT_MAX_PER_PROFILE,
    val maxWatchedAgeMs: Long = DEFAULT_MAX_WATCHED_AGE_MS,
    val maxPausedAgeMs: Long = DEFAULT_MAX_PAUSED_AGE_MS,
) {
    private val mutex = Mutex()

    @Volatile
    private var globalGeneration = 0L

    // Guarded by [mutex].
    private val profileGenerations = mutableMapOf<Int, Long>()

    /**
     * Marks every profile's in-flight mutation stale without taking the lock (the platform sign-out
     * wipe erases the keys itself, outside this queue). The caller then runs [wipeAll] as well.
     */
    fun invalidate() {
        globalGeneration += 1
    }

    private fun generationOf(profileId: Int): Pair<Long, Long> =
        globalGeneration to (profileGenerations[profileId] ?: 0L)

    fun maxAgeFor(progress: Float): Long =
        if (progress >= TRAKT_WATCHED_PROGRESS) maxWatchedAgeMs else maxPausedAgeMs

    /**
     * Persists [stop] when [gate] holds (I6). An older entry for the same item and profile is
     * superseded (a replayed old stop must never overwrite a newer position), whatever its stamp;
     * expired entries are pruned; at most [maxPerProfile] newest entries are kept. True when written:
     * false when refused, stale, or [stop]'s id is already queued (2.6.5).
     */
    suspend fun enqueue(
        stop: TraktPendingScrobbleStop,
        gate: () -> Boolean,
        atCommit: (TraktPendingScrobbleStop) -> TraktPendingScrobbleStop = { it },
    ): Boolean = mutate(stop.profileId, gate) { stored ->
        // Codex r3 P2: [atCommit] runs in the same commit section, after [gate] (the entry's slug as committed).
        PendingStopListOps.enqueue(stored, atCommit(stop), now(), maxPerProfile, ::maxAgeFor)
    }

    /**
     * The profile's live entries, oldest first. A corrupt payload reads as empty and is left for the next
     * bound write (I11). O2 B2 (I6, I11, T-B11): the pruned list is returned whatever [gate] says; the prune
     * is written only while it holds and no wipe happened since (its own section: `mutate` would skip the read).
     */
    suspend fun pending(profileId: Int, gate: () -> Boolean): List<TraktPendingScrobbleStop> = mutex.withLock {
        val gen = generationOf(profileId)
        IdentityLocks.withCommit {
            val stored = read(profileId)
            val pruned = PendingStopListOps.prune(stored, now(), ::maxAgeFor).sortedBy { it.createdAtMs }
            if (pruned.size != stored.size && gate() && gen == generationOf(profileId)) {
                CredentialLoadGate.timed("trakt", "pendingStops") { write(profileId, pruned) }
            }
            pruned
        }
    }

    suspend fun contains(profileId: Int, key: PendingStopKey): Boolean = mutex.withLock {
        read(profileId).any { it.key == key }
    }

    suspend fun remove(profileId: Int, key: PendingStopKey, gate: () -> Boolean): Boolean = mutate(profileId, gate) { stored ->
        PendingStopListOps.remove(stored, key)
    }

    /**
     * R4 / I10: Trakt answered the entry with [key] and [stamp]: exactly that one is removed. No owner
     * gate (the answer is the owner's whoever is current now); the generation check still applies.
     */
    suspend fun acknowledge(profileId: Int, key: PendingStopKey, stamp: String?): Boolean = mutate(profileId, UNGATED) { stored ->
        PendingStopListOps.acknowledge(stored, key, stamp)
    }

    /** Counts one HTTP failure when [gate] holds; drops the entry once it reaches [maxAttempts]. True when kept. */
    suspend fun recordFailedAttempt(profileId: Int, key: PendingStopKey, maxAttempts: Int, gate: () -> Boolean): Boolean {
        var kept = true // a refused write leaves the entry where it is
        mutate(profileId, gate) { stored ->
            PendingStopListOps.failedAttempt(stored, key, maxAttempts).also { kept = it.kept }.write
        }
        return kept
    }

    /** Erases [profileId]'s queue under the lock and marks in-flight mutations stale. */
    suspend fun clearProfile(profileId: Int) = mutex.withLock {
        profileGenerations[profileId] = (profileGenerations[profileId] ?: 0L) + 1
        clear(profileId)
    }

    /**
     * O1a r6 (R2): [clearProfile] only if [stillOwned], asked in the same commit section as the clear
     * (queue mutex, then commit; commit sections never suspend, so none waits on this mutex). The
     * clear's storage write runs under the identity lock and is timed by the gate's slow-section log.
     */
    suspend fun clearProfile(profileId: Int, stillOwned: () -> Boolean): Boolean = mutex.withLock {
        IdentityLocks.withCommit {
            if (!stillOwned()) return@withCommit false
            CredentialLoadGate.timed("trakt", "clearStops") {
                profileGenerations[profileId] = (profileGenerations[profileId] ?: 0L) + 1
                clear(profileId)
            }
            true
        }
    }

    /** [clearProfile] for every profile slot (sign-out). */
    suspend fun wipeAll(profileIds: Iterable<Int>) = mutex.withLock {
        globalGeneration += 1
        profileIds.forEach(clear)
    }

    /**
     * O2 B1a (B3, I6, I12): the queue mutex, then one commit section that asks [gate], reads, decides
     * and writes, so a switch cannot land between the check and the write. The section never
     * suspends; the generation check keeps a wipe since the call began. True when written.
     */
    private suspend fun mutate(
        profileId: Int,
        gate: () -> Boolean,
        block: (List<TraktPendingScrobbleStop>) -> PendingStopWrite,
    ): Boolean = mutex.withLock {
        val gen = generationOf(profileId)
        IdentityLocks.withCommit {
            if (!gate()) return@withCommit false
            val updated = block(read(profileId)) as? PendingStopWrite.Write ?: return@withCommit false
            if (gen != generationOf(profileId)) return@withCommit false
            CredentialLoadGate.timed("trakt", "pendingStops") { write(profileId, updated.entries) }
            true
        }
    }

    /** R5 / I11: pure; an undecodable payload reads as empty and is overwritten by the next bound write. */
    private fun read(profileId: Int): List<TraktPendingScrobbleStop> =
        (PendingStopCodec.decode(load(profileId), profileId) as? PendingStopRead.Decoded)?.entries.orEmpty()

    private fun write(profileId: Int, entries: List<TraktPendingScrobbleStop>) {
        if (entries.isEmpty()) clear(profileId) else save(profileId, PendingStopCodec.encode(entries))
    }

    companion object {
        /** The Slot path's writes (base mode, beta.30's, B26) and I10's acknowledgement: no owner gate. */
        val UNGATED: () -> Boolean = { true }

        const val DEFAULT_MAX_PER_PROFILE = 10
        const val DEFAULT_MAX_WATCHED_AGE_MS = 24L * 60 * 60 * 1000
        const val DEFAULT_MAX_PAUSED_AGE_MS = 48L * 60 * 60 * 1000
    }
}

/** What one `/scrobble/stop` attempt came to, as far as the queue is concerned. */
enum class TraktScrobbleDelivery {
    /** 2xx or 409 (already scrobbled): delete the entry. */
    SENT,

    /** Deduped against an identical stop that was just delivered: kept for the replay (I10, B24). */
    SKIPPED,

    /** No Trakt auth for the profile yet, or the profile is no longer active: keep, stop draining. */
    NOT_READY,

    /** Transport failure (offline, timeout): keep without counting an attempt; stop draining. */
    OFFLINE,

    /** 5xx, 401/403/408/420/423/429: keep and count an attempt; the drain moves on to the next entry. */
    RETRYABLE,

    /** Any other 4xx (400, 404, 422 below 1 %): the request can never succeed; delete it. */
    REJECTED,
}

/** Maps a non-success HTTP status to [TraktScrobbleDelivery.RETRYABLE] or [TraktScrobbleDelivery.REJECTED]. */
fun classifyTraktScrobbleFailure(status: Int): TraktScrobbleDelivery = when (status) {
    in 500..599, 401, 403, 408, 420, 423, 429 -> TraktScrobbleDelivery.RETRYABLE
    else -> TraktScrobbleDelivery.REJECTED
}

/**
 * What a drain reads from Trakt before replaying. Each fetch returns null when it failed; the
 * entry that needed it is never sent, and the drain stops there (entries before it may already
 * have been sent: reads are lazy, see the file header).
 */
interface TraktReplayRemote {
    /** The connected Trakt account's slug, or null when it is not known yet. */
    fun accountSlug(): String?

    /** Fetches the account's user settings (and so its slug); called at most once per drain. */
    suspend fun refreshAccount()

    /** Every paused playback Trakt holds now (`/sync/playback`). */
    suspend fun playback(): List<TraktRemoteProgress>?

    /** History plays of [kind] watched at or after [sinceMs] (`/sync/history/{movies|episodes}`). */
    suspend fun playsSince(kind: String, sinceMs: Long): List<TraktRemoteProgress>?
}

data class TraktPendingStopDrainResult(
    val sent: Int = 0,
    val kept: Int = 0,
    val dropped: Int = 0,
    val superseded: Int = 0,
)

/**
 * The write-ahead send and the replay, free of HTTP and singletons so it is unit tested
 * (`TraktPendingScrobbleStopsTest`). `deliver` is `TraktScrobbleEngine`'s request code.
 */
class TraktScrobbleStopOutbox(
    private val queue: TraktPendingScrobbleStopQueue,
    private val activeProfileId: () -> Int,
    private val isConnected: (profileId: Int) -> Boolean,
    private val accountSlug: () -> String?,
    private val now: () -> Long,
    private val newId: () -> String,
    private val log: (String) -> Unit = {},
    val maxReplayAttempts: Int = DEFAULT_MAX_REPLAY_ATTEMPTS,
    /** Tolerance for device/Trakt clock skew when comparing Trakt timestamps with [TraktPendingScrobbleStop.createdAtMs]. */
    val clockSlackMs: Long = DEFAULT_CLOCK_SLACK_MS,
    /** BUG-231: the least time between two provisional writes of one session. */
    val provisionalIntervalMs: Long = DEFAULT_PROVISIONAL_INTERVAL_MS,
    /** O2 B1a: the live calls of an owned viewing (gate, connection); the Slot path uses the lambdas above. */
    private val port: TraktOwnerPort,
) {
    /** O2 B1a: how a live write is made for [owner]: its gate, whether it is connected, its slug and stamp. */
    private class LiveWriter(val gate: () -> Boolean, val connected: Boolean, val accountSlug: String?, val stamp: String?,
                             val slugAtCommit: () -> String? = { accountSlug })

    private fun writerFor(owner: TraktCallOwner, bound: Bound = Bound.ReadNow): LiveWriter = when (owner) {
        is TraktCallOwner.Owned -> {
            // Codex r2 P2: a connection the caller bound, null included, is final; only an unbound call reads now.
            val connection = if (bound is Bound.To) bound.connection else port.connection(owner.owner)
            // Codex r1 P1: the gate re-reads the connection in the write's commit section; another sign-in refuses
            // it. With nothing connected only a removal can run, gated on the owner as at beta.30.
            // Codex r3 P2: one sign-in is compared, not the slug; the slug read in that section stamps the entry.
            var committedSlug = connection?.accountSlug
            LiveWriter({
                if (connection == null) port.holds(owner.owner)
                else port.connection(owner.owner)?.takeIf { it.signIn == connection.signIn }?.also { committedSlug = it.accountSlug } != null
            }, connection != null, connection?.accountSlug, owner.owner.ref.queueStamp(), { committedSlug })
        }
        is TraktCallOwner.Slot ->
            LiveWriter(TraktPendingScrobbleStopQueue.UNGATED, isConnected(owner.profileId), accountSlug(), stamp = null)
    }

    /** The connection a live stop is bound to (Codex r2 P2): [To] is final, null included; [ReadNow] reads it. */
    sealed interface Bound {
        data object ReadNow : Bound
        data class To(val connection: TraktOwnerConnection?) : Bound
    }

    private val drainMutex = Mutex()
    // Orders a session's provisional writes against its closing stop: a write that was already
    // under way when the stop arrives finishes first, so it can never supersede the stop's entry.
    private val sessionMutex = Mutex()

    /** The open session's own provisional entry: whose session, the entry's key, when it was written. */
    private data class ProvisionalWrite(val owner: TraktCallOwner, val key: PendingStopKey, val atMs: Long)

    // Guarded by [sessionMutex]. Only what THIS process wrote: a provisional entry found in
    // storage from an earlier, killed session of the same item is never this session's to drop.
    private var lastProvisional: ProvisionalWrite? = null
    private val inFlightMutex = Mutex()
    private val inFlight = mutableSetOf<PendingStopKey>()

    // The item a live `start` opened and no `stop` closed yet, and whose (O2 B1a: the owner, so a
    // replaced row's session is another's). The drain leaves its old entry alone so a replay cannot
    // end the session that is playing right now; O2 B2 (9c item 4): only the drain owner's own session.
    @Volatile
    private var openSession: Pair<TraktCallOwner, String>? = null

    private fun openFor(owner: TraktCallOwner, itemKey: String): Boolean = openSession == (owner to itemKey)

    /** Codex r1 P2: a start its owner no longer holds opens nothing, so it cannot replace another's session. */
    fun onSessionStarted(owner: TraktCallOwner, itemKey: String) {
        val gate = writerGate(owner)
        IdentityLocks.withCommit { if (gate()) openSession = owner to itemKey }
    }

    /**
     * BUG-231: the open session's position right now. Persists it as a provisional stop, at most
     * once per [provisionalIntervalMs], so a session that is killed before it can send its stop
     * still leaves one for the next launch to replay. Nothing is sent here. Ignored for anything
     * but the open session and without a connected account, exactly as [sendStop] never queues
     * those. Below 1 % (Trakt rejects it; also what a stream reports once it turns out to be live
     * or a placeholder clip) nothing is written and the entry this session wrote earlier is
     * dropped. The drain leaves the open session's entry alone, so it is replayed only once that
     * session is gone. True when an entry was written.
     */
    suspend fun noteSessionProgress(owner: TraktCallOwner, item: TraktScrobbleItem, progress: Float): Boolean =
        sessionMutex.withLock {
            if (openSession != (owner to item.itemKey)) return@withLock false
            val profileId = owner.profileId
            val own = lastProvisional?.takeIf { it.owner == owner && it.key.itemKey == item.itemKey }
            val writer = writerFor(owner)
            if (progress < MIN_QUEUED_PROGRESS) {
                if (own != null) {
                    // O2 B1a (I6): refused once the owner no longer holds; the entry stays for its owner.
                    queue.remove(profileId, own.key, writer.gate)
                    lastProvisional = null
                }
                return@withLock false
            }
            if (!writer.connected) return@withLock false
            val nowMs = now()
            if (own != null && nowMs >= own.atMs && nowMs - own.atMs < provisionalIntervalMs) return@withLock false
            val entry = TraktPendingScrobbleStop(
                id = newId(),
                profileId = profileId,
                itemKey = item.itemKey,
                item = TraktPendingScrobbleItem.from(item),
                progress = progress,
                createdAtMs = nowMs,
                accountSlug = writer.accountSlug,
                provisional = true,
                ownerStamp = writer.stamp,
            )
            // Supersedes any older entry for the item, an earlier killed session's included: this
            // session's position is the newer one.
            if (!queue.enqueue(entry, writer.gate) { it.copy(accountSlug = writer.slugAtCommit()) }) return@withLock false
            lastProvisional = ProvisionalWrite(owner, entry.key, nowMs)
            true
        }

    fun onProfileChanged() {
        openSession = null
    }

    /**
     * Persists the stop, then sends it. Only sent, never queued: a profile with no Trakt account
     * connected (queueing would replay its viewing into whatever account is connected next), and
     * stops below 1 %, which Trakt rejects (422) and which exist to close the "watching" session,
     * something a later replay cannot do. While the live send runs (with its in-place retries) the
     * entry is in flight, and a drain leaves it alone.
     */
    suspend fun sendStop(
        owner: TraktCallOwner,
        item: TraktScrobbleItem,
        progress: Float,
        bound: Bound = Bound.ReadNow,
        deliver: suspend (TraktScrobbleItem, Float) -> TraktScrobbleDelivery,
    ): TraktScrobbleDelivery {
        val profileId = owner.profileId
        var refused = false
        val entry = sessionMutex.withLock {
            if (openSession == (owner to item.itemKey)) openSession = null
            val own = lastProvisional?.takeIf { it.owner == owner && it.key.itemKey == item.itemKey }
            // Codex r1 P2: only this session's own bookkeeping; another viewing's provisional stays its own.
            if (own != null) lastProvisional = null
            val writer = writerFor(owner, bound)
            if (progress < MIN_QUEUED_PROGRESS || !writer.connected) {
                // BUG-231: this stop is the session's real end; the provisional position this
                // session wrote (the placeholder or live stream that closes at 0 % included) must
                // not be replayed. An entry left by an earlier, killed session of the same item is
                // not this session's: it stays for the drain.
                if (own != null) queue.remove(profileId, own.key, writer.gate)
                return@withLock null
            }
            val stop = TraktPendingScrobbleStop(
                id = newId(),
                profileId = profileId,
                itemKey = item.itemKey,
                item = TraktPendingScrobbleItem.from(item),
                progress = progress,
                createdAtMs = now(),
                accountSlug = writer.accountSlug,
                ownerStamp = writer.stamp,
            )
            inFlightMutex.withLock { inFlight += stop.key }
            // Supersedes the session's provisional entry (same item). O2 B1a (I6, T-B1, T-B19): a
            // write its owner no longer holds is refused, and the stop is then neither queued nor sent.
            if (!queue.enqueue(stop, writer.gate) { it.copy(accountSlug = writer.slugAtCommit()) }) {
                inFlightMutex.withLock { inFlight -= stop.key }
                refused = true
                return@withLock null
            }
            stop
        }
        if (refused) {
            log("[WatchState] tracker skipped provider=trakt reason=owner site=stopQueue slot=$profileId")
            return TraktScrobbleDelivery.NOT_READY
        }
        if (entry == null) return deliver(item, progress)
        try {
            log("Trakt pending stop queued id=${entry.id} profile=$profileId item=${entry.itemKey} progress=${formatProgress(progress)}")
            val result = deliver(item, progress)
            resolve(entry, result, owner = owner, replay = false)
            return result
        } finally {
            inFlightMutex.withLock { inFlight -= entry.key }
        }
    }

    /**
     * Replays [owner]'s pending stops, oldest first, while it holds. Each entry is first checked against
     * what Trakt holds now ([remote]); an entry Trakt already has, or that newer activity supersedes, is
     * dropped without a request. An entry that cannot be checked is never sent. A RETRYABLE failure moves
     * on to the next entry; OFFLINE, NOT_READY or a failed check stops the drain. O2 B2: an [Owned]
     * drain's every read, write and send is its owner's, on the one sign-in [signIn] (I6, I7, I8); a
     * [Slot] drain (base mode, B26) is beta.30's, with [signIn] null.
     */
    suspend fun drain(
        owner: TraktCallOwner,
        remote: TraktReplayRemote,
        signIn: Long?,
        deliver: suspend (TraktScrobbleItem, Float) -> TraktScrobbleDelivery,
    ): TraktPendingStopDrainResult {
        val profileId = owner.profileId
        val gate = writerGate(owner)
        val owned = (owner as? TraktCallOwner.Owned)?.owner
        // T-B35: the owned drain asks its owner, never the slot (a row replaced in place keeps the slot).
        val holds = { if (owned != null) port.holds(owned) else activeProfileId() == profileId }
        if (!holds()) return TraktPendingStopDrainResult()
        return drainMutex.withLock {
            var sent = 0
            var dropped = 0
            var superseded = 0
            val entries = queue.pending(profileId, gate)
            if (entries.isEmpty()) return@withLock TraktPendingStopDrainResult()
            log("Trakt pending stop replay: ${entries.size} pending for profile $profileId")
            val checks = RemoteChecks(remote, sinceMs = entries.minOf { it.createdAtMs } - clockSlackMs)
            // B2 item 5: the account read. Owned: the owner's connection on the bound sign-in, else Refused.
            val readSlug = {
                if (owned == null) SlugRead.Issued(remote.accountSlug())
                else port.connection(owned)?.takeIf { it.signIn == signIn }?.let { SlugRead.Issued(it.accountSlug) } ?: SlugRead.Refused
            }
            var accountRefreshed = false
            for (entry in entries) {
                if (!holds()) break
                if (openFor(owner, entry.itemKey)) continue
                if (inFlightMutex.withLock { entry.key in inFlight }) continue
                // A live stop for the same item may have superseded this entry since the snapshot.
                if (!queue.contains(profileId, entry.key)) continue
                // B2 item 4 (I8, HD = A): another owner's entry, or one with no stamp, is dropped while the owner holds.
                if (owned != null) {
                    val ownership = PendingStopOwnerRule.decide(entry.ownerStamp, owned.ref.queueStamp())
                    if (ownership != PendingStopOwnership.Same) {
                        // A refused removal (owner gone, or superseded meanwhile) counts nothing; the loop head ends a lost owner.
                        if (!queue.remove(profileId, entry.key, gate)) continue
                        log("Trakt pending stop dropped reason=${if (ownership == PendingStopOwnership.Other) "owner" else "legacy"} id=${entry.id}")
                        dropped += 1
                        continue
                    }
                }
                val item = entry.item.toScrobbleItem()
                if (item == null) {
                    if (!queue.remove(profileId, entry.key, gate)) continue
                    dropped += 1
                    continue
                }
                var slug = ReplaySlugRule.decide(entry.accountSlug, readSlug(), accountRefreshed)
                if (slug == ReplaySlugVerdict.Refresh) {
                    // The settings fetch at connect time may have failed: try once per drain, then read again.
                    accountRefreshed = true
                    // An owned read with no bound sign-in is Refused, never Refresh, so signIn is set here.
                    if (owned != null) port.refreshAccount(owned, signIn!!) else remote.refreshAccount()
                    slug = ReplaySlugRule.decide(entry.accountSlug, readSlug(), refreshTried = true)
                }
                when (slug) {
                    ReplaySlugVerdict.StopKept, ReplaySlugVerdict.Refresh -> {
                        log("Trakt pending stop replay deferred id=${entry.id}: Trakt account not known yet (kept)")
                        return@withLock result(profileId, gate, sent, dropped, superseded)
                    }
                    ReplaySlugVerdict.Drop -> {
                        if (!queue.remove(profileId, entry.key, gate)) continue
                        log("Trakt pending stop replay dropped id=${entry.id}: queued for another Trakt account")
                        dropped += 1
                        continue
                    }
                    ReplaySlugVerdict.Continue, ReplaySlugVerdict.SkipCompare -> Unit
                }
                when (val verdict = checks.verdict(entry)) {
                    Verdict.UNKNOWN -> {
                        log("Trakt pending stop replay deferred id=${entry.id}: Trakt state could not be read (kept)")
                        return@withLock result(profileId, gate, sent, dropped, superseded)
                    }
                    Verdict.ALREADY_PLAYED, Verdict.ALREADY_PAUSED, Verdict.NEWER_ON_TRAKT -> {
                        if (!queue.remove(profileId, entry.key, gate)) continue
                        log("Trakt pending stop replay skipped id=${entry.id}: ${verdict.reason} (removed)")
                        superseded += 1
                        continue
                    }
                    Verdict.REPLAY -> Unit
                }
                // The checks above read Trakt over the network. A session of this item may have
                // started since, or its clean stop may have superseded this entry (a provisional
                // one especially): look again, ordered against [sendStop] and
                // [noteSessionProgress], right before sending.
                val stillOurs = sessionMutex.withLock {
                    !openFor(owner, entry.itemKey) && queue.contains(profileId, entry.key)
                }
                if (!stillOurs) continue
                val result = deliver(item, entry.progress)
                when (resolve(entry, result, owner = owner)) {
                    Resolution.REMOVED_SENT -> sent += 1
                    Resolution.REMOVED_DROPPED -> dropped += 1
                    Resolution.KEPT -> Unit
                }
                if (result == TraktScrobbleDelivery.NOT_READY || result == TraktScrobbleDelivery.OFFLINE) break
            }
            result(profileId, gate, sent, dropped, superseded)
        }
    }

    private suspend fun result(profileId: Int, gate: () -> Boolean, sent: Int, dropped: Int, superseded: Int) =
        TraktPendingStopDrainResult(
            sent = sent,
            kept = queue.pending(profileId, gate).size,
            dropped = dropped,
            superseded = superseded,
        )

    /** Forgets in-memory session state (sign-out). */
    suspend fun reset() {
        openSession = null
        sessionMutex.withLock { lastProvisional = null }
        inFlightMutex.withLock { inFlight.clear() }
    }

    private enum class Verdict(val reason: String) {
        REPLAY("replay"),
        ALREADY_PLAYED("Trakt already has a play since it was queued"),
        ALREADY_PAUSED("Trakt already holds this position"),
        NEWER_ON_TRAKT("Trakt holds newer progress"),
        UNKNOWN("unknown"),
    }

    /** One drain's reads of Trakt, each fetched at most once and only when an entry needs it. */
    private inner class RemoteChecks(private val remote: TraktReplayRemote, private val sinceMs: Long) {
        private var playbackLoaded = false
        private var playback: List<TraktRemoteProgress>? = null
        private val plays = mutableMapOf<String, List<TraktRemoteProgress>?>()

        private suspend fun playback(): List<TraktRemoteProgress>? {
            if (!playbackLoaded) {
                playback = remote.playback()
                playbackLoaded = true
            }
            return playback
        }

        private suspend fun plays(kind: String): List<TraktRemoteProgress>? =
            if (kind in plays) plays[kind] else remote.playsSince(kind, sinceMs).also { plays[kind] = it }

        suspend fun verdict(entry: TraktPendingScrobbleStop): Verdict {
            val since = entry.createdAtMs - clockSlackMs
            if (entry.progress >= TRAKT_WATCHED_PROGRESS) {
                // A watched stop that reached Trakt (response lost) left a play: never add a second.
                val history = plays(entry.item.kind) ?: return Verdict.UNKNOWN
                return if (history.any { entry.item.matches(it) && it.atMs >= since }) Verdict.ALREADY_PLAYED else Verdict.REPLAY
            }
            val current = playback() ?: return Verdict.UNKNOWN
            val paused = current.filter(entry.item::matches).maxByOrNull { it.atMs }
            if (paused != null) {
                val pausedProgress = paused.progress
                // Ours: the stop landed and only its answer was lost (any timestamp, any clock skew).
                if (pausedProgress != null && abs(pausedProgress - entry.progress) <= SAME_POSITION_PERCENT) {
                    return Verdict.ALREADY_PAUSED
                }
                // Newer: paused after this stop was queued (no slack) at a different position, i.e.
                // another device. An earlier own stop (20 % landed, the final 30 % failed minutes
                // later) is older than createdAtMs and does not count.
                if (paused.atMs > entry.createdAtMs) return Verdict.NEWER_ON_TRAKT
            }
            // No newer paused row: finished elsewhere since (a newer play) means the position is
            // stale, and a stale paused row must not bring Resume back either.
            val history = plays(entry.item.kind) ?: return Verdict.UNKNOWN
            return if (history.any { entry.item.matches(it) && it.atMs >= since }) Verdict.ALREADY_PLAYED else Verdict.REPLAY
        }
    }

    private enum class Resolution { REMOVED_SENT, REMOVED_DROPPED, KEPT }

    /**
     * What Trakt's answer does to [entry]. O2 B1a (R4, I10): an answer removes exactly that entry by
     * key and stamp, with no owner gate; `SKIPPED` is not an answer and keeps it (B24); a counted
     * failure is a write gated by [owner], the replay's included (O2 B2, I6).
     */
    private suspend fun resolve(
        entry: TraktPendingScrobbleStop,
        result: TraktScrobbleDelivery,
        owner: TraktCallOwner,
        replay: Boolean = true,
    ): Resolution {
        val stage = if (replay) "replayed" else "live"
        return when (result) {
            TraktScrobbleDelivery.SENT -> {
                queue.acknowledge(entry.profileId, entry.key, entry.ownerStamp)
                log("Trakt pending stop $stage ok id=${entry.id} result=$result (removed)")
                Resolution.REMOVED_SENT
            }
            TraktScrobbleDelivery.SKIPPED -> {
                log("Trakt pending stop $stage skipped id=${entry.id}: a near-identical stop was just sent (kept)")
                Resolution.KEPT
            }
            TraktScrobbleDelivery.REJECTED -> {
                queue.acknowledge(entry.profileId, entry.key, entry.ownerStamp)
                log("Trakt pending stop $stage rejected id=${entry.id} (dropped)")
                Resolution.REMOVED_DROPPED
            }
            TraktScrobbleDelivery.NOT_READY, TraktScrobbleDelivery.OFFLINE -> {
                log("Trakt pending stop $stage deferred id=${entry.id} result=$result (kept)")
                Resolution.KEPT
            }
            TraktScrobbleDelivery.RETRYABLE -> {
                val kept = queue.recordFailedAttempt(entry.profileId, entry.key, maxReplayAttempts, writerGate(owner))
                log("Trakt pending stop $stage failed id=${entry.id} (${if (kept) "kept" else "dropped after $maxReplayAttempts attempts"})")
                if (kept) Resolution.KEPT else Resolution.REMOVED_DROPPED
            }
        }
    }

    fun writerGate(owner: TraktCallOwner): () -> Boolean = when (owner) {
        is TraktCallOwner.Owned -> { { port.holds(owner.owner) } }
        is TraktCallOwner.Slot -> TraktPendingScrobbleStopQueue.UNGATED
    }

    private fun formatProgress(progress: Float): String {
        val tenths = (progress * 10).toInt()
        return "${tenths / 10}.${tenths % 10}%"
    }

    companion object {
        const val DEFAULT_MAX_REPLAY_ATTEMPTS = 5
        const val MIN_QUEUED_PROGRESS = 1f
        const val DEFAULT_CLOCK_SLACK_MS = 10L * 60 * 1000
        const val DEFAULT_PROVISIONAL_INTERVAL_MS = 30L * 1000

        /** A Trakt paused row within this many percentage points of an entry is the entry itself. */
        const val SAME_POSITION_PERCENT = 1f
    }
}
