import Foundation

/// The mpv queue stall (Batch E device pass 2026-10-18): the mpv engine's subtitle side-loads,
/// one at a time and OFF the player's `eventQueue`.
///
/// `sub-add <url>` downloads and parses the file before it returns. It used to run as a
/// synchronous `mpv_command` on `eventQueue`, once per add-on subtitle: Dune came back with 112
/// (OpenSubtitles v3 + an AIOStreams add-on), each about 1.2 s, so the serial queue was busy for
/// 130–150 s after FILE_LOADED. Every block queued behind them waited: the display criteria (HDR
/// arrived late or never), `[MPVStats]`, the seek-preview harvest, the unpause after the display
/// mode hold, the startup aspect, seeks. The controller now issues each `sub-add` through
/// `mpv_command_async` and starts the next one on its `MPV_EVENT_COMMAND_REPLY`.
///
/// Sidecar headers (spec `docs/research/mpv-sidecar-headers-2026-12-14/spec.md` §3): with stream
/// headers set, a file is fetched by the app first (`MPVSidecarRoute`). That download runs INSIDE
/// this queue's one slot, so every job, whatever its route, loads and settles exactly once and in
/// queue order (rank, then arrival), and the auto selection waits for a downloading preferred file
/// as it waits for an in-core one. A live reconnect starts a new generation: pending work goes, the
/// queue holds until the new file loaded, and a `sub-add` already issued keeps the slot (draining)
/// until mpv answers it, so an old command can never land beside a new one.
///
/// Pure bookkeeping (no mpv calls), `eventQueue` only. One job in flight at a time, the same
/// network load as the synchronous chain it replaces, and it keeps the log ring's subtitle
/// attribution window (`MPVLogRing.subtitleLoadBegan` / `subtitleLoadDrained`) one load wide.
nonisolated struct MPVSubtitleSideLoadQueue {
    enum Fetch: Equatable {
        /// `sub-add <source>`: mpv fetches it (no stream headers set, or a local file).
        case core
        /// The app downloads `remote` to `source` first (`MPVSidecarDownloader`).
        case download(remote: URL, sendStreamHeaders: Bool)
        /// Never loaded; settles as failed in its ordered slot.
        case refused(MPVSidecarFetchCheck.Failure)
    }

    struct Job: Equatable {
        let source: String
        let title: String
        let lang: String
        /// Position of the first preferred subtitle language this file matches (0 = the top
        /// language), nil = none. Preferred jobs load ahead of the rest, by rank: a stream's own
        /// external subtitles (rank 0) and add-on subtitles in a preferred language, which is what
        /// the auto selection looks for, and it waits for them (`MPVSubtitleAutoSelectGate`).
        let rank: Int?
        /// spec-mpv-return §3.3: the add-on's own URL when `source` is not it (the download path
        /// hands mpv a local file). A pending return pick matches on `original`.
        var originalSource: String? = nil
        var fetch: Fetch = .core
        /// The controller's side-load generation when the job was handed off (`MPVSideLoadLedger`).
        var generation: Int = 0
        var preferred: Bool { rank != nil }
        var original: String { originalSource ?? source }
    }

    enum Phase: Equatable {
        /// The app is fetching the file; no mpv command is out.
        case downloading
        /// `sub-add` is out; its `MPV_EVENT_COMMAND_REPLY` ends the job.
        case loading
        /// A refused job: the controller settles it at once, no command.
        case settling
    }

    enum Admission: Equatable {
        case admitted
        /// Turned into a refused job in place (it keeps its ordered slot).
        case admittedRefused(MPVSidecarFetchCheck.Failure)
        /// Belongs to an older generation: not queued.
        case dropped
    }

    struct InFlight: Equatable {
        let id: UInt64
        let job: Job
        let startedAt: TimeInterval
        var phase: Phase
        /// Left over from an older generation: the slot stays taken until mpv answers, and the
        /// answer settles nothing.
        var draining = false
    }

    struct Started: Equatable {
        let id: UInt64
        let job: Job
        let phase: Phase
    }

    enum Outcome: Equatable {
        case loaded
        case failed(MPVSidecarFetchCheck.Failure)
    }

    struct Settlement: Equatable {
        let job: Job
        let outcome: Outcome
        let tookSec: TimeInterval
        /// Walk the track list now: a preferred subtitle settled (the auto-selection may be waiting
        /// for it), every `walkEvery` settlements, and when the queue empties.
        let walkTracks: Bool
        var generation: Int { job.generation }
    }
    typealias Finish = Settlement

    /// `reply_userdata` for this queue's async commands: a tag in the high bits keeps them apart
    /// from any other async request on the handle.
    static let replyTag: UInt64 = 0x5355_4200_0000_0000   // "SUB"
    static func isReply(_ userdata: UInt64) -> Bool { userdata & 0xFFFF_FF00_0000_0000 == replyTag }

    /// A track walk after every this many settled jobs while non-preferred jobs run, so the
    /// subtitle picker fills as they land without a 100-track walk per load.
    static let walkEvery = 10

    /// Download jobs one generation may queue; later ones are refused in their slot (best-effort).
    static let maxDownloadsPerGeneration = 300

    private(set) var pending: [Job] = []
    private(set) var inFlight: InFlight?
    private(set) var finished = 0
    private(set) var generation = 0
    /// After a reset: nothing starts until `release()` (the reconnect's FILE_LOADED).
    private(set) var held = false
    /// After `close()`: terminal.
    private(set) var closed = false
    private(set) var downloadsAdmitted = 0
    /// Monotonic across resets: an old reply id can never name a new job.
    private var serial: UInt64 = 0

    private var live: InFlight? { inFlight.flatMap { $0.draining ? nil : $0 } }

    /// Something of this generation is loading or waiting to load.
    var isActive: Bool { live != nil || !pending.isEmpty }

    /// A preferred-language file of this generation is loading or waiting to load.
    var hasPreferredPending: Bool {
        live?.job.preferred == true || pending.contains(where: \.preferred)
    }

    /// The download jobs whose files should be fetching (or fetched and waiting) now: the first
    /// `limit` download jobs in queue order, the live one in flight first. Downloads run ahead of the
    /// one-at-a-time `sub-add` stage, so a stalled host costs its own timeout only once (code r1 P2 #3),
    /// while at most `limit` copies wait on disk. Empty while held or closed.
    func downloadsWanted(limit: Int) -> [Job] {
        guard !closed, !held, limit > 0 else { return [] }
        var wanted: [Job] = []
        if let current = live, current.phase == .downloading { wanted.append(current.job) }
        for job in pending where wanted.count < limit {
            if case .download = job.fetch { wanted.append(job) }
        }
        return Array(wanted.prefix(limit))
    }

    /// Preferred jobs go by rank, ahead of every non-preferred one; equal ranks (and the
    /// non-preferred jobs) keep their order of arrival.
    @discardableResult
    mutating func enqueue(_ job: Job) -> Admission {
        guard !closed, job.generation == generation else { return .dropped }
        var job = job
        var admission = Admission.admitted
        if case .download = job.fetch {
            if downloadsAdmitted >= Self.maxDownloadsPerGeneration {
                job.fetch = .refused(.capped)
                admission = .admittedRefused(.capped)
            } else {
                downloadsAdmitted += 1
            }
        }
        if let rank = job.rank {
            let at = pending.firstIndex { other in other.rank.map { $0 > rank } ?? true } ?? pending.endIndex
            pending.insert(job, at: at)
        } else {
            pending.append(job)
        }
        return admission
    }

    /// The next job to work on, with its id and phase; nil while one is in flight (draining
    /// included), while held, or when nothing waits.
    mutating func start(now: TimeInterval) -> Started? {
        guard inFlight == nil, !held, !pending.isEmpty else { return nil }
        serial += 1
        let id = Self.replyTag | serial
        let job = pending.removeFirst()
        let phase: Phase
        switch job.fetch {
        case .core: phase = .loading
        case .download: phase = .downloading
        case .refused: phase = .settling
        }
        inFlight = InFlight(id: id, job: job, startedAt: now, phase: phase)
        return Started(id: id, job: job, phase: phase)
    }

    /// The download of `id` succeeded: the job moves to `.loading` (issue `sub-add` with the same
    /// id). Nil when `id` is not the live downloading job (stale: delete the file).
    mutating func downloaded(id: UInt64) -> Job? {
        guard var current = inFlight, current.id == id, !current.draining, current.phase == .downloading
        else { return nil }
        current.phase = .loading
        inFlight = current
        return current.job
    }

    /// The download of `id` failed.
    mutating func downloadFailed(id: UInt64, _ failure: MPVSidecarFetchCheck.Failure, now: TimeInterval) -> Settlement? {
        guard let current = inFlight, current.id == id, !current.draining, current.phase == .downloading
        else { return nil }
        return settle(current, .failed(failure), now: now)
    }

    /// A refused job reached the slot: it settles as failed, no command.
    mutating func settleRefused(id: UInt64, now: TimeInterval) -> Settlement? {
        guard let current = inFlight, current.id == id, !current.draining, current.phase == .settling,
              case .refused(let failure) = current.job.fetch else { return nil }
        return settle(current, .failed(failure), now: now)
    }

    /// The `sub-add` for `id` was never issued or mpv refused it at once (no reply will come): the
    /// job settles as failed, exactly once; a draining slot is just freed. Nil for any other id.
    @discardableResult
    mutating func commandRejected(id: UInt64, now: TimeInterval = 0) -> Settlement? {
        guard let current = inFlight, current.id == id, current.phase == .loading else { return nil }
        if current.draining { inFlight = nil; return nil }
        return settle(current, .failed(.loadFailed), now: now)
    }

    /// `MPV_EVENT_COMMAND_REPLY` for `replyId`. Nil when it is not the load in flight (a stale or
    /// foreign reply), and for a draining slot's answer (which frees the slot).
    mutating func finish(replyId: UInt64, now: TimeInterval, error: CInt = 0) -> Settlement? {
        guard let current = inFlight, current.id == replyId, current.phase == .loading else { return nil }
        if current.draining { inFlight = nil; return nil }
        return settle(current, error < 0 ? .failed(.loadFailed) : .loaded, now: now)
    }

    /// A live reconnect: a new generation. Pending work goes and the queue holds until `release()`.
    /// A job downloading or settling ends at once and is returned (cancel its fetch, delete its
    /// file); a `sub-add` already out keeps the slot, draining, until mpv answers it.
    mutating func reset(generation newGeneration: Int) -> InFlight? {
        guard !closed else { return nil }
        generation = newGeneration
        downloadsAdmitted = 0
        return endPendingWork()
    }

    /// The reconnect's file loaded: jobs may start again (never after `close()`).
    mutating func release() {
        if !closed { held = false }
    }

    /// The player is leaving (terminal): nothing is admitted or started again. Same in-flight
    /// handling as `reset`.
    mutating func close() -> InFlight? {
        closed = true
        return endPendingWork()
    }

    private mutating func endPendingWork() -> InFlight? {
        pending.removeAll()
        held = true
        guard let current = inFlight else { return nil }
        if current.phase == .loading {
            inFlight?.draining = true
            return nil
        }
        inFlight = nil
        return current
    }

    private mutating func settle(_ current: InFlight, _ outcome: Outcome, now: TimeInterval) -> Settlement {
        inFlight = nil
        finished += 1
        let walk = current.job.preferred || finished % Self.walkEvery == 0 || pending.isEmpty
        return Settlement(job: current.job, outcome: outcome, tookSec: now - current.startedAt, walkTracks: walk)
    }
}

/// The mpv queue stall: the subtitle half of the mpv auto track selection, now that side-loads
/// land in the background instead of before the first track walk.
///
/// The old synchronous `sub-add` chain made the first walk run after every prefetched add-on
/// subtitle had loaded, so the shared matcher saw the whole set at once. The walk now runs
/// straight after FILE_LOADED, so a match on a partial set is taken only when more files cannot
/// change it: a match in the TOP preferred language (the matcher returns that language's first
/// full candidate in track order, and later loads only append; the caller works out `matchIsFinal`,
/// minus the pt/es tie-breaks and a forced candidate a full one could replace). Any other match
/// waits until the preferred-language files have loaded (review r1 P2: an embedded subtitle in the
/// second language must not win before the first language's add-on file arrives). Without a match
/// the decision stays open while anything still loads. Audio is unchanged: decided once, on the
/// first walk.
nonisolated enum MPVSubtitleAutoSelectGate {
    enum Decision: Equatable {
        /// Select this track and stop.
        case select(Int64)
        /// Turn subtitles off and keep watching while loads run, else stop: a forced-only plan
        /// with no forced track yet, or (always final) a plan with no target language at all.
        case off(final: Bool)
        /// Not decidable yet: decide again on the next walk.
        case wait
        /// No match and nothing left to load (or no plan): leave mpv's selection alone and stop.
        case done
    }

    /// `matchId` is the track the shared matcher picked among the tracks loaded so far (nil = none).
    ///
    /// `noTargets` (BUG-171): the plan has no target language ("No subtitles" with no secondary
    /// language). mpv runs with `subs-fallback=yes`, so at load it turns on some embedded
    /// subtitle by itself; this must turn it off, at once and for good, since no file arriving
    /// later can match an empty target list. Upstream's runtime and the native engine both treat
    /// an empty plan as "subtitles off".
    static func decide(matchId: Int64?, matchIsFinal: Bool, forcedOnly: Bool,
                       preferredLoadsPending: Bool, sideLoadActive: Bool,
                       noTargets: Bool = false) -> Decision {
        if noTargets { return .off(final: true) }
        if let matchId { return matchIsFinal || !preferredLoadsPending ? .select(matchId) : .wait }
        if forcedOnly { return .off(final: !sideLoadActive) }
        return sideLoadActive ? .wait : .done
    }
}
