import Foundation
import SharedCore

// O2 Stage A (docs/batch-open-reports-spec-o2.md revision 5, A2 and A4): what a built-in player's save is,
// decided in Swift by one pure rule, and mpv's tracking sessions as the pure piece its controller runs.
// Only a `final` of a signed-in owner sends (`FinalSaveDecision` in shared, A5). Fork-only.

extension PlaybackOwner {
    /// A1: the viewing's owner, captured on main at a fresh pick or open (shared's one owner section, no
    /// `drainOwed`); nil = unowned (nothing loaded, Held, or a transition): no save. Continuations copy it.
    @MainActor static func capture() -> PlaybackOwner? { companion.capture() }
}

/// The kind of one player save (A2). Every kind writes locally; the kind decides whether it may send.
nonisolated enum PlaybackSaveKind: CaseIterable, Hashable, Sendable {
    case periodic, cover, handoff, replaced, final

    /// Shared's twin, for `WatchProgressRepository.savePlayback`.
    var shared: PlayerSaveKind {
        switch self {
        case .periodic: .periodic
        case .cover: .cover
        case .handoff: .handoff
        case .replaced: .replaced
        case .final: .final
        }
    }
}

/// A2's table: (engine, event) → kind, nil = no save. A live stream, no frame shown, or no known duration
/// saves nothing on any row; a pair that is not that engine's is nil too.
nonisolated enum SaveKindRule {
    enum Engine: CaseIterable, Sendable { case mpv, native, aether }

    enum Event: Sendable, Equatable {
        /// A poll or tick save while playing.
        case periodic
        /// Aether's flush under a full-screen cover (the post-play card).
        case cover
        /// mpv's `viewDidDisappear`, by the teardown latch's disposition.
        case disappear(MPVTeardownStop.Disposition)
        /// mpv's `deinit` backstop: the stop half only.
        case deinitialize
        /// Native's `stop()`; `handedOff` once the screen handed the viewing to mpv.
        case stop(handedOff: Bool)
        /// Native's act after an end (Play Again, or the post-play cover dismissed: `consumeEnd`), the completion's
        /// `final` (end-final spec rev 2.1). mpv has no `.ended` row.
        case ended
        /// Aether's ledger `.flushResume`: from `handOff`, or from `finishTracking` (end, exit, `deinit`).
        case ledgerFlush(fromHandOff: Bool)
    }

    static func classify(engine: Engine, event: Event, isLive: Bool, everShowedFrame: Bool,
                         durationSec: Double) -> PlaybackSaveKind? {
        guard !isLive, everShowedFrame, durationSec > 0 else { return nil }
        switch (engine, event) {
        case (_, .periodic): return .periodic
        case (.mpv, .disappear(.normal)): return .final
        case (.mpv, .disappear(.replaced)): return .replaced
        case (.native, .stop(let handedOff)): return handedOff ? .handoff : .final
        case (.native, .ended): return .final
        case (.aether, .cover): return .cover
        case (.aether, .ledgerFlush(let fromHandOff)): return fromHandOff ? .handoff : .final
        default: return nil
        }
    }
}

/// A4: one mpv controller's tracking sessions, what `MPVPlayerView` runs at the file's load, at each
/// disappearance and reappearance, and at `deinit`. It wraps the teardown latch (`MPVTeardownStop`): one save
/// and stop per session, a replacement at its held position, nothing after a discard. Every reappearance after
/// a disappearance is a new session (start again, save and stop again), so cover, reappear, exit gives two
/// finals (HE: mpv cannot tell a cover from an exit).
nonisolated struct MPVTrackingFlow: Sendable, Equatable {
    enum Call: Sendable, Equatable {
        /// Open the session's tracker sessions (the controller decides which: all at load, Trakt on a reappearance).
        case start
        case save(kind: PlaybackSaveKind, atSec: Double)
        /// No save (a live stream, no known duration): only the Trakt progress note the save path makes
        /// before its resume gate (BUG-231), as at the tip.
        case note(atSec: Double)
        case stop(atSec: Double)
    }

    private var latch = MPVTeardownStop()
    private var loaded = false
    private var started = false
    private var durationSec = 0.0
    private var isLive = false

    init() {}

    var disposition: MPVTeardownStop.Disposition { latch.disposition }

    /// The media as the controller reads it now (its live-resume hold and duration), for the next save's kind.
    mutating func media(durationSec: Double, isLive: Bool) {
        self.durationSec = durationSec
        self.isLive = isLive
    }

    /// `FILE_LOADED`: one start per session.
    mutating func fileLoaded(durationSec: Double, isLive: Bool) -> [Call] {
        media(durationSec: durationSec, isLive: isLive)
        loaded = true
        return startOnce()
    }

    /// Back in front after a cover: a new tracking session (its own save and stop), started if the file loaded.
    mutating func reappear() -> [Call] {
        latch.beginSession()
        started = false
        return loaded ? startOnce() : []
    }

    /// `prepareForReplacement` (a fresh controller takes over, or the owner changed).
    mutating func prepare(_ disposition: MPVTeardownStop.Disposition) { latch.prepare(disposition) }

    mutating func viewDidDisappear(livePositionSec: Double, ownerValid: Bool) -> [Call] {
        teardown(.viewDidDisappear, livePositionSec: livePositionSec, ownerValid: ownerValid)
    }

    mutating func deinitialize(livePositionSec: Double, ownerValid: Bool) -> [Call] {
        teardown(.deinitialize, livePositionSec: livePositionSec, ownerValid: ownerValid)
    }

    private mutating func teardown(_ call: MPVTeardownStop.Call, livePositionSec: Double, ownerValid: Bool) -> [Call] {
        guard case .flushAndStop(let atSec) = latch.next(call, livePositionSec: livePositionSec, ownerValid: ownerValid)
        else { return [] }
        // `deinit` writes no progress (SaveKindRule's `.deinitialize` is nil): the stop half only.
        guard call == .viewDidDisappear else { return [.stop(atSec: atSec)] }
        let kind = SaveKindRule.classify(engine: .mpv, event: .disappear(latch.disposition), isLive: isLive,
                                         everShowedFrame: true, durationSec: durationSec)
        return [kind.map { .save(kind: $0, atSec: atSec) } ?? .note(atSec: atSec), .stop(atSec: atSec)]
    }

    private mutating func startOnce() -> [Call] {
        guard !started else { return [] }
        started = true
        return [.start]
    }
}
