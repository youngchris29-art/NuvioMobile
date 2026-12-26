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

        /// A fresh recorder per watch, its sessions opened as `startTrackingIfNeeded` opens them at the first frame.
        private func makeRecorder() -> PlaybackRecording {
            let recorder = PlaybackProgressRecorder(context: context, owner: nil, backend: backend)
            recorder.startTrakt(positionSec: 0, durationSec: duration)
            backend.finishBuild()
            recorder.startTrackers(positionSec: 0, durationSec: duration)
            return recorder
        }

        private func run(_ effects: [Effect]) { PlaybackHandoffLedger.apply(effects, to: recorder, durationSec: duration) }

        /// `handleEnded` after A3: no direct save, only `finishTracking` at the end position.
        func end(at sec: Double) { run(ledger.finishTracking(positionSec: sec, durationSec: duration, everShowedFrame: true)) }
        func playAgain() { if ledger.beginReplay() { recorder = makeRecorder() } }
        func firstFrame() { _ = recorder }
        /// `teardown` (Menu out) and the `deinit` backstop both call `finishTracking`.
        func exit(at sec: Double) { run(ledger.finishTracking(positionSec: sec, durationSec: duration, everShowedFrame: true)) }
        func deinitBackstop(at sec: Double) { exit(at: sec) }
        func handOff(at sec: Double) {
            run(ledger.handOff(positionSec: sec, secondsPlayed: 60, durationSec: duration, everShowedFrame: true))
        }

        var pushesQueued: Int { backend.kinds.filter { $0 == .final }.count }
        var starts: Int { backend.startProfiles.count }
        /// Trakt stops; every Trakt stop here is paired with a tracker stop (asserted).
        var stops: Int {
            XCTAssertEqual(backend.stopProfiles.count, backend.trackerDispatches.filter { $0.0 == .stop }.count)
            return backend.stopProfiles.count
        }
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
        v.firstFrame()
        v.end(at: duration)
        v.exit(at: duration)
        v.deinitBackstop(at: duration)
        XCTAssertEqual(v.backend.kinds, [.final])
        XCTAssertEqual(v.pushesQueued, 1)
        XCTAssertEqual(v.backend.writes.map(\.positionMs), [Int64(duration * 1000)], "the one save is at the end position")
        XCTAssertEqual(v.starts, 1)
        XCTAssertEqual(v.stops, 1)
    }

    func testEndPlayAgainThenMenuOutSavesTwoFinalsAndQueuesTwoPushes() {
        let v = Viewing(duration: duration)
        v.firstFrame()
        v.end(at: duration)
        v.playAgain()
        v.exit(at: 1_200)
        v.deinitBackstop(at: 1_210)
        XCTAssertEqual(v.backend.kinds, [.final, .final])
        XCTAssertEqual(v.backend.writes.map(\.positionMs), [Int64(duration * 1000), 1_200_000])
        XCTAssertEqual(v.pushesQueued, 2)
        XCTAssertEqual(v.starts, 2, "the replay is a new watch")
        XCTAssertEqual(v.stops, 2)
    }

    func testMenuOutMidPlaySavesOneFinal() {
        let v = Viewing(duration: duration)
        v.firstFrame()
        v.exit(at: 900)
        v.deinitBackstop(at: 900)
        XCTAssertEqual(v.backend.kinds, [.final])
        XCTAssertEqual(v.pushesQueued, 1)
        XCTAssertEqual(v.starts, 1)
        XCTAssertEqual(v.stops, 1)
    }

    func testAFallbackToMPVSavesAHandoffThenMPVsOwnFinal() {
        let v = Viewing(duration: duration)
        v.firstFrame()
        v.handOff(at: 400)
        v.exit(at: 400)
        v.deinitBackstop(at: 400)
        XCTAssertEqual(v.backend.kinds, [.handoff], "Aether's part: one handoff, no final")
        XCTAssertEqual(v.pushesQueued, 0)
        XCTAssertEqual(v.starts, 1)
        XCTAssertEqual(v.stops, 1, "Aether's sessions close before mpv opens its own")

        // mpv takes the same viewing (the owner copied) and exits.
        var mpv = MPVTrackingFlow()
        let mpvCalls = mpv.fileLoaded(durationSec: duration, isLive: false) + mpv.viewDidDisappear(livePositionSec: 700, ownerValid: true)
        XCTAssertEqual(mpvCalls.compactMap { call -> PlaybackSaveKind? in if case .save(let kind, _) = call { return kind } else { return nil } },
                       [.final])
        XCTAssertEqual(v.pushesQueued + mpvCalls.filter { $0 == .save(kind: .final, atSec: 700) }.count, 1,
                       "one push for the whole viewing: mpv's")
        XCTAssertEqual(mpvCalls.filter { $0 == .start }.count, 1)
        XCTAssertEqual(mpvCalls.filter { $0 == .stop(atSec: 700) }.count, 1)
    }

    func testDeinitWithoutTeardownSavesOneFinal() {
        let v = Viewing(duration: duration)
        v.firstFrame()
        v.deinitBackstop(at: 650)
        XCTAssertEqual(v.backend.kinds, [.final])
        XCTAssertEqual(v.pushesQueued, 1)
        XCTAssertEqual(v.stops, 1)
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
    /// through `PlaybackHandoffLedger.apply`. Two-sided (the coordinator's ruling): the controller applies the
    /// tested function, AND no recorder save or stop is left in it outside the ledger, the periodic and cover
    /// save of `recordProgress(kind:)` aside; the starts are `startTrackingIfNeeded`'s only.
    func testAethersEndMakesNoDirectSave() throws {
        let aether = try O2Source.text("Screens/Aether/AetherTVPlayerViewController.swift")
        let ended = try O2Source.body(of: "private func handleEnded()", in: aether)
        XCTAssertEqual(O2Source.count("recorder.record(", in: String(ended)), 0, "handleEnded saves directly (A3: deleted)")
        XCTAssertEqual(O2Source.count("finishTracking(positionSec: position)", in: String(ended)), 1, "the end's one save is the ledger's")
        XCTAssertEqual(O2Source.count("PlaybackHandoffLedger.apply(effects, to: recorder,", in: aether), 1,
                       "the controller applies the ledger's effects through the tested function")

        let record = try O2Source.body(of: "func recordProgress(kind: PlaybackSaveKind)", in: aether)
        XCTAssertEqual(O2Source.count("recorder.record(", in: aether), 1, "one direct save in the controller")
        XCTAssertEqual(O2Source.count("recorder.record(", in: String(record)), 1, "and it is recordProgress's")
        XCTAssertEqual(O2Source.count("recordProgress(kind: .cover)", in: aether), 1, "the cover flush")
        XCTAssertEqual(O2Source.count("recordProgress(kind: .periodic)", in: aether), 1, "the periodic save")
        XCTAssertEqual(O2Source.count("recordProgress(kind:", in: aether), 3, "the declaration and those two only")
        XCTAssertEqual(O2Source.count("recorder.stopTrakt(", in: aether), 0, "a Trakt stop outside the ledger")
        XCTAssertEqual(O2Source.count("recorder.stopTrackers(", in: aether), 0, "a tracker stop outside the ledger")
        let starts = try O2Source.body(of: "private func startTrackingIfNeeded()", in: aether)
        for start in ["recorder.startTrakt(", "recorder.startTrackers("] {
            XCTAssertEqual(O2Source.count(start, in: aether), 1, "\(start) once")
            XCTAssertEqual(O2Source.count(start, in: String(starts)), 1, "\(start) in startTrackingIfNeeded")
        }
    }

    /// Each Aether lifecycle site of the audit (section 3) forwards its event to the ledger, from the function the
    /// site is: the first frame (a1), the periodic save (a2), the end (a3), the cover or the exit (a5, a7), Play
    /// Again (a6), the teardown of every exit and swap (a7, a8, a11), the hand-off and the return's (a9) and the
    /// `deinit` backstop (a12); every ledger call's effects reach the recorder through `PlaybackHandoffLedger.apply`.
    /// Exact counts over unwrapped slices: a renamed or missing site fails.
    func testEveryAetherLifecycleSiteForwardsToTheLedger() throws {
        let aether = try O2Source.text("Screens/Aether/AetherTVPlayerViewController.swift")
        let sites: [(signature: String, needles: [String])] = [
            ("private func firstFrameChanged(_ shown: Bool)", ["startTrackingIfNeeded()"]),
            // The start waits for a duration (`AetherTrackingStartGate`): the duration and the load's return ask too.
            ("private func durationChanged(_ sec: Double)", ["startTrackingIfNeeded()"]),
            ("private func loadReturned(_ probe: AetherProbeSummary?)", ["startTrackingIfNeeded()"]),
            ("private func housekeepingTick()", ["recordProgress(kind: .periodic)"]),
            ("private func handleEnded()", ["finishTracking(positionSec: position)"]),
            ("override func viewDidDisappear(_ animated: Bool)", ["teardown(reason: \"leaving\")", "recordProgress(kind: .cover)"]),
            ("private func replay()", ["if handoffLedger.beginReplay() {"]),
            ("private func teardown(reason: String)", ["finishTracking(positionSec: positionMirror)"]),
            ("private func handOff(reason: String, atSec: Double? = nil)", [
                "let effects = handoffLedger.handOff(positionSec: atSec ?? positionMirror,", "apply(effects)"]),
            ("func returnHandOff(atSec: Double, reason: String)", ["handOff(reason: reason, atSec: atSec)"]),
            ("isolated deinit {", ["finishTracking(positionSec: positionMirror)"]),
            ("private func finishTracking(positionSec: Double)", ["apply(handoffLedger.finishTracking(positionSec: positionSec,"]),
            ("private func apply(_ effects: [PlaybackHandoffLedger.Effect])",
             ["PlaybackHandoffLedger.apply(effects, to: recorder, durationSec: transportDurationSec)"]),
        ]
        for site in sites {
            XCTAssertEqual(O2Source.count(site.signature, in: aether), 1, "one \(site.signature)")
            let body = String(try O2Source.body(of: site.signature, in: aether))
            for needle in site.needles {
                XCTAssertEqual(O2Source.count(needle, in: body), 1, "\(site.signature) forwards \(needle)")
            }
        }
        XCTAssertEqual(O2Source.count("finishTracking(positionSec:", in: aether), 5,
                       "the declaration, the end, teardown, deinit, and the declaration's ledger call")
        XCTAssertEqual(O2Source.count("handoffLedger.finishTracking(", in: aether), 1, "finishTracking's only")
        XCTAssertEqual(O2Source.count("handoffLedger.handOff(", in: aether), 1, "handOff's only")
        XCTAssertEqual(O2Source.count("handoffLedger.beginReplay()", in: aether), 1, "replay's only")
        XCTAssertEqual(O2Source.count("apply(effects)", in: aether), 1, "the hand-off applies its effects")
        XCTAssertEqual(O2Source.count("startTrackingIfNeeded()", in: aether), 4,
                       "the declaration, the first frame, the duration and the load's return")
        XCTAssertEqual(O2Source.count("handOff(reason: reason, atSec: atSec)", in: aether), 1)
    }
}
