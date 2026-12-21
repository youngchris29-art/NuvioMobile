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
        /// The item's end, the viewing's `final`: Native's (`AVPlayerItemDidPlayToEndTime`, `NativeTrackingFlow`), and
        /// mpv's end of file under the Up Next card (`MPVTrackingFlow.endOfFile`, HW).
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
        case (.native, .ended), (.mpv, .ended): return .final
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
/// finals (HE: mpv cannot tell a cover from an exit). HW: an end of file under the Up Next card saves the session's
/// `final` at once (no cover comes, and keep-open stops the poll's save); the session's later teardown then saves no
/// second one and still sends its note and stop. A reappearance (Play Again) re-arms it.
nonisolated struct MPVTrackingFlow: Sendable, Equatable {
    enum Call: Sendable, Equatable {
        /// Open the session's tracker sessions (the controller decides which: all at load, Trakt on a reappearance).
        case start
        case save(kind: PlaybackSaveKind, atSec: Double)
        /// A save with no tracker call (no Trakt note): HW's end of file under the card.
        case saveOnly(kind: PlaybackSaveKind, atSec: Double)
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
    /// HW: this session's end of file saved its `final` under the card.
    private(set) var endSaved = false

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
        endSaved = false
        return loaded ? startOnce() : []
    }

    /// HW: the end of file (eof-reached's rising edge; not an early end or a live reconnect). `underCard`: the Up Next
    /// card is up, so the post-play cover (gated on `isEnded && phase == .hidden`) stays shut. Then the session's
    /// `final` at the end (`AetherFailurePlan.endPosition`'s snap, as Native's end), once; otherwise the cover's
    /// disappearance saves it, as before.
    @MainActor mutating func endOfFile(livePositionSec: Double, durationSec: Double, isLive: Bool, underCard: Bool) -> [Call] {
        media(durationSec: durationSec, isLive: isLive)
        guard underCard, !endSaved, latch.disposition == .normal, !latch.done,
              let kind = SaveKindRule.classify(engine: .mpv, event: .ended, isLive: isLive, everShowedFrame: true,
                                               durationSec: durationSec) else { return [] }
        endSaved = true
        return [.saveOnly(kind: kind, atSec: AetherFailurePlan.endPosition(positionSec: livePositionSec, durationSec: durationSec))]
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
        // HW: after the end's `final` under the card, no second one; the note and the stop go out as before.
        let save = kind.flatMap { endSaved && $0 == .final ? nil : Call.save(kind: $0, atSec: atSec) }
        return [save ?? .note(atSec: atSec), .stop(atSec: atSec)]
    }

    private mutating func startOnce() -> [Call] {
        guard !started else { return [] }
        started = true
        return [.start]
    }
}

/// A2 for Native's whole viewing (code r1 P2 1), the Aether-style latch, what `NativePlaybackCoordinator` runs at
/// each lifecycle event. A tick saves `periodic`. The item's end saves the viewing's `final` and closes the latch,
/// so the exit after it saves nothing more (its Trakt and tracker stops stay `stop()`'s, as at the tip); Play Again
/// re-arms it, so the replay's end or exit saves its own `final`. Once handed off, the exit saves a `handoff`
/// (mpv's exit is the `final`) and an end saves nothing. The live gate stays the recorder's. Main actor (the
/// end's slack is `AetherFailurePlan`'s).
struct NativeTrackingFlow: Equatable {
    struct Save: Equatable {
        let kind: PlaybackSaveKind
        let positionSec: Double
        let durationSec: Double
        let isPaused: Bool
    }

    /// This viewing's closing save (the end's `final`, or the exit's) is done.
    private(set) var closed = false
    private(set) var handedOff = false

    init() {}

    /// A tick with a known position and duration (paused or not, also at the end and under the cover).
    func tick(positionSec: Double, durationSec: Double, isPaused: Bool) -> Save? {
        Self.save(.periodic, at: positionSec, durationSec: durationSec, isPaused: isPaused)
    }

    /// The item played to its end: the viewing's `final`, at the end (`AetherFailurePlan.endPosition`'s slack).
    mutating func reachedEnd(positionSec: Double, durationSec: Double) -> Save? {
        guard !closed, !handedOff else { return nil }
        let end = AetherFailurePlan.endPosition(positionSec: positionSec, durationSec: durationSec)
        return close(Self.save(.ended, at: end, durationSec: durationSec))
    }

    /// Post-play Play Again: a new viewing (never after a hand-off).
    mutating func replayFromStart() {
        guard !handedOff else { return }
        closed = false
    }

    /// The screen hands this viewing to mpv (`onFallback`).
    mutating func handOff() { handedOff = true }

    /// `stop()`, every exit (Menu, the cover's Exit, a context swap, a failure, the return's exit).
    mutating func stopped(positionSec: Double, durationSec: Double) -> Save? {
        guard !closed else { return nil }
        return close(Self.save(.stop(handedOff: handedOff), at: positionSec, durationSec: durationSec))
    }

    private mutating func close(_ save: Save?) -> Save? {
        if save != nil { closed = true }
        return save
    }

    private static func save(_ event: SaveKindRule.Event, at positionSec: Double, durationSec: Double,
                             isPaused: Bool = true) -> Save? {
        SaveKindRule.classify(engine: .native, event: event, isLive: false, everShowedFrame: true, durationSec: durationSec)
            .map { Save(kind: $0, positionSec: positionSec, durationSec: durationSec, isPaused: isPaused) }
    }
}
