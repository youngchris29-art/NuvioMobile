import Foundation

// Aether Phase 1, W3-C: the once-only bookkeeping of the Aether to mpv handoff (W1-B 4.3 / 4.4), as a
// pure reducer the controller drives. It decides which effects run and in what order; the controller
// applies them (`PlaybackProgressRecorder`, `AetherPlaybackSession.stop`, `onFallback`).
//
// Rules (the native to mpv precedent, copied):
// - one resume flush per watch, at the handoff position, only when a frame was shown and the duration
//   is known (a pre-start failure and a live stream write nothing);
// - the Trakt stop and the tracker stop come after the flush and before the handoff reaches mpv, so
//   Aether's sessions are closed before mpv opens its own (never two open at once);
// - everything after the first handoff, or after tracking finished (teardown, `deinit`), emits nothing,
//   until a Play Again after the end reopens tracking for the second viewing (`beginReplay`).

struct PlaybackHandoffLedger: Equatable {
    enum Effect: Equatable {
        /// O2 A3: `.final` from `finishTracking` (end, exit, `deinit`), `.handoff` from `handOff`.
        case flushResume(positionSec: Double, kind: PlaybackSaveKind)
        case stopTrakt(positionSec: Double)
        case stopTrackers(positionSec: Double)
        case handOff(PlaybackHandoff)
    }

    private(set) var trackingFinished = false
    private(set) var handedOff = false

    /// Leaving the player (Menu exit, a context swap, the `deinit` backstop): one flush and the stops,
    /// once per player. A second call, or one after a handoff already closed tracking, emits nothing.
    mutating func finishTracking(positionSec: Double, durationSec: Double, everShowedFrame: Bool,
                                 isLive: Bool = false, fromHandOff: Bool = false) -> [Effect] {
        guard !trackingFinished else { return [] }
        trackingFinished = true
        var effects: [Effect] = []
        if let kind = SaveKindRule.classify(engine: .aether, event: .ledgerFlush(fromHandOff: fromHandOff), isLive: isLive,
                                            everShowedFrame: everShowedFrame, durationSec: durationSec) {
            effects.append(.flushResume(positionSec: positionSec, kind: kind))
        }
        effects.append(.stopTrakt(positionSec: positionSec))
        effects.append(.stopTrackers(positionSec: positionSec))
        return effects
    }

    /// Review r5: Play Again after the end closed tracking starts a new watch, so tracking reopens
    /// (the controller takes a fresh recorder and opens new sessions at the replay's first frame).
    /// Never after a handoff, and a no-op while tracking is still open. Returns whether it reopened.
    mutating func beginReplay() -> Bool {
        guard !handedOff, trackingFinished else { return false }
        trackingFinished = false
        return true
    }

    /// The fallback verdict: the tracking effects, then the handoff. Once only; a second verdict emits
    /// nothing.
    mutating func handOff(positionSec: Double, secondsPlayed: Double, durationSec: Double,
                          everShowedFrame: Bool, isLive: Bool = false) -> [Effect] {
        guard !handedOff else { return [] }
        handedOff = true
        let position = AetherFailurePlan.handoffPosition(positionSec)
        var effects = finishTracking(positionSec: position, durationSec: durationSec,
                                     everShowedFrame: everShowedFrame, isLive: isLive, fromHandOff: true)
        effects.append(.handOff(PlaybackHandoff(positionSec: position, secondsPlayed: secondsPlayed,
                                                startedPlaying: everShowedFrame, kind: .local)))
        return effects
    }

    /// O2 A3: the controller's one way to run the ledger's tracking effects on its recorder (the flush with its
    /// kind, then the Trakt and tracker stops). `.handOff` is the caller's (it stops the session first).
    @MainActor
    static func apply(_ effects: [Effect], to recorder: PlaybackRecording, durationSec: Double) {
        for effect in effects {
            switch effect {
            case .flushResume(let sec, let kind):
                recorder.record(positionSec: sec, durationSec: durationSec, isPaused: true, speed: 1, kind: kind, isLive: false)
            case .stopTrakt(let sec):
                recorder.stopTrakt(positionSec: sec, durationSec: durationSec, isLive: false)
            case .stopTrackers(let sec):
                recorder.stopTrackers(positionSec: sec, durationSec: durationSec, isLive: false)
            case .handOff:
                break
            }
        }
    }
}
