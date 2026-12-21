import XCTest
import SharedCore
@testable import NuvioTV

/// O2 Stage A, A3 and section 4: `PlaybackHandoffLedger` with kinds, as a sequence model over end, Play Again,
/// exit, `deinit` and hand-off, through Aether's call path: the ledger's effects applied by
/// `PlaybackHandoffLedger.apply(_:to:durationSec:)` (what the controller runs) to a REAL
/// `PlaybackProgressRecorder` over a recording backend. "Pushes queued" counts the `final` writes: for a
/// signed-in owner whose save is admitted, with a frame shown and the duration known, each `final` queues one
/// push (A3's table: save-and-queue counts, not network deliveries).
///
/// A source lint pins the other half of A3: `handleEnded` makes no direct save (the mutation "keep Aether's
/// direct call" makes it fail).
@MainActor
final class PlaybackHandoffLedgerKindTests: XCTestCase {
    private typealias Effect = PlaybackHandoffLedger.Effect

    private let duration = 3_000.0

    /// One Aether viewing as the controller drives it (A3): the ledger, a recorder per watch (Play Again takes a
    /// fresh one, AE:1202), and one backend that sees every write.
    @MainActor
    private final class Viewing {
        var ledger = PlaybackHandoffLedger()
        let backend = O2RecordingBackend()
        let context = O2Fixture.context(owner: O2Fixture.owner())
        lazy var recorder: PlaybackRecording = makeRecorder()
        let duration: Double

        init(duration: Double) { self.duration = duration }

        private func makeRecorder() -> PlaybackRecording {
            PlaybackProgressRecorder(context: context, owner: nil, backend: backend)
        }

        private func run(_ effects: [Effect]) { PlaybackHandoffLedger.apply(effects, to: recorder, durationSec: duration) }

        /// `handleEnded` after A3: no direct save, only `finishTracking` at the end position.
        func end(at sec: Double) { run(ledger.finishTracking(positionSec: sec, durationSec: duration, everShowedFrame: true)) }
        func playAgain() { if ledger.beginReplay() { recorder = makeRecorder() } }
        /// `teardown` (Menu out) and the `deinit` backstop both call `finishTracking`.
        func exit(at sec: Double) { run(ledger.finishTracking(positionSec: sec, durationSec: duration, everShowedFrame: true)) }
        func deinitBackstop(at sec: Double) { exit(at: sec) }
        func handOff(at sec: Double) {
            run(ledger.handOff(positionSec: sec, secondsPlayed: 60, durationSec: duration, everShowedFrame: true))
        }

        var pushesQueued: Int { backend.kinds.filter { $0 == .final }.count }
    }

    // MARK: The ledger's kinds

    func testFinishTrackingFlushesAFinalAndAHandOffFlushesAHandoff() {
        var finished = PlaybackHandoffLedger()
        XCTAssertEqual(finished.finishTracking(positionSec: 300, durationSec: duration, everShowedFrame: true), [
            .flushResume(positionSec: 300, kind: .final), .stopTrakt(positionSec: 300), .stopTrackers(positionSec: 300),
        ])
        var handed = PlaybackHandoffLedger()
        XCTAssertEqual(handed.handOff(positionSec: 312.4, secondsPlayed: 95, durationSec: duration, everShowedFrame: true), [
            .flushResume(positionSec: 312.4, kind: .handoff),
            .stopTrakt(positionSec: 312.4),
            .stopTrackers(positionSec: 312.4),
            .handOff(PlaybackHandoff(positionSec: 312.4, secondsPlayed: 95, startedPlaying: true, kind: .local)),
        ])
    }

    func testAHandOffNeverFlushesAFinal() {
        var ledger = PlaybackHandoffLedger()
        let effects = ledger.handOff(positionSec: 100, secondsPlayed: 50, durationSec: duration, everShowedFrame: true)
            + ledger.finishTracking(positionSec: 120, durationSec: duration, everShowedFrame: true)
        XCTAssertFalse(effects.contains(.flushResume(positionSec: 100, kind: .final)))
        XCTAssertFalse(effects.contains(.flushResume(positionSec: 120, kind: .final)), "teardown after the hand-off")
    }

    // MARK: A3's table, per path

    func testEndThenMenuOutSavesOneFinalAndQueuesOnePush() {
        let v = Viewing(duration: duration)
        v.end(at: duration)
        v.exit(at: duration)
        v.deinitBackstop(at: duration)
        XCTAssertEqual(v.backend.kinds, [.final])
        XCTAssertEqual(v.pushesQueued, 1)
        XCTAssertEqual(v.backend.writes.map(\.positionMs), [Int64(duration * 1000)], "the one save is at the end position")
    }

    func testEndPlayAgainThenMenuOutSavesTwoFinalsAndQueuesTwoPushes() {
        let v = Viewing(duration: duration)
        v.end(at: duration)
        v.playAgain()
        v.exit(at: 1_200)
        v.deinitBackstop(at: 1_210)
        XCTAssertEqual(v.backend.kinds, [.final, .final])
        XCTAssertEqual(v.backend.writes.map(\.positionMs), [Int64(duration * 1000), 1_200_000])
        XCTAssertEqual(v.pushesQueued, 2)
    }

    func testMenuOutMidPlaySavesOneFinal() {
        let v = Viewing(duration: duration)
        v.exit(at: 900)
        v.deinitBackstop(at: 900)
        XCTAssertEqual(v.backend.kinds, [.final])
        XCTAssertEqual(v.pushesQueued, 1)
    }

    func testAFallbackToMPVSavesAHandoffThenMPVsOwnFinal() {
        let v = Viewing(duration: duration)
        v.handOff(at: 400)
        v.exit(at: 400)
        v.deinitBackstop(at: 400)
        XCTAssertEqual(v.backend.kinds, [.handoff], "Aether's part: one handoff, no final")
        XCTAssertEqual(v.pushesQueued, 0)

        // mpv takes the same viewing (the owner copied) and exits.
        var mpv = MPVTrackingFlow()
        let mpvCalls = mpv.fileLoaded(durationSec: duration, isLive: false) + mpv.viewDidDisappear(livePositionSec: 700, ownerValid: true)
        XCTAssertEqual(mpvCalls.compactMap { if case .save(let kind, _) = $0 { return kind } else { return nil } }, [.final])
        XCTAssertEqual(v.pushesQueued + mpvCalls.filter { $0 == .save(kind: .final, atSec: 700) }.count, 1,
                       "one push for the whole viewing: mpv's")
    }

    func testDeinitWithoutTeardownSavesOneFinal() {
        let v = Viewing(duration: duration)
        v.deinitBackstop(at: 650)
        XCTAssertEqual(v.backend.kinds, [.final])
        XCTAssertEqual(v.pushesQueued, 1)
    }

    func testNoFrameOrNoDurationSavesNothingOnEveryPath() {
        var noFrame = PlaybackHandoffLedger()
        XCTAssertFalse(noFrame.finishTracking(positionSec: 30, durationSec: duration, everShowedFrame: false)
            .contains { if case .flushResume = $0 { return true } else { return false } })
        var noDuration = PlaybackHandoffLedger()
        XCTAssertFalse(noDuration.handOff(positionSec: 30, secondsPlayed: 5, durationSec: 0, everShowedFrame: true)
            .contains { if case .flushResume = $0 { return true } else { return false } })
    }

    // MARK: Lint (I4: the direct end save is gone)

    /// A3: `handleEnded` saves only through the ledger (`finishTracking`); the controller's ledger effects run
    /// through `PlaybackHandoffLedger.apply`.
    func testAethersEndMakesNoDirectSave() throws {
        let aether = try O2Source.text("Screens/Aether/AetherTVPlayerViewController.swift")
        let ended = try O2Source.body(of: "private func handleEnded()", in: aether)
        XCTAssertEqual(O2Source.count("recorder.record(", in: String(ended)), 0, "handleEnded saves directly (A3: deleted)")
        XCTAssertEqual(O2Source.count("finishTracking(positionSec: position)", in: String(ended)), 1, "the end's one save is the ledger's")
        XCTAssertGreaterThanOrEqual(O2Source.count("PlaybackHandoffLedger.apply(", in: aether), 1,
                                    "the controller applies the ledger's effects through the tested function")
    }
}
