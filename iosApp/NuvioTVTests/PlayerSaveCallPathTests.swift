import XCTest
import SharedCore
@testable import NuvioTV

/// O2 Stage A, section 9 (NuvioTVTests): the per-engine call paths, kinds and counts.
///
/// - mpv (A4): `MPVTrackingFlow`, the pure tracking session of one mpv controller wrapping
///   `MPVTeardownStop` (start at the file's load, the latch at each disappearance, a fresh session at each
///   reappearance). Cover, reappear, exit: two finals, two starts, two stops.
/// - Native (A2): a REAL `PlaybackProgressRecorder` over a recording backend, driven as the coordinator's
///   `stop()` drives it, with the kind from `SaveKindRule` on `.stop(handedOff:)`. Fallback: one
///   handoff, then mpv's final; exit: one final. Source lints pin that the screen marks the hand-off before
///   `onFallback(` and that `stop()` classifies by it.
/// - Aether: PlaybackHandoffLedgerKindTests (A3's table).
/// - T-A15 (Swift half): an unowned viewing (`context.owner == nil`) makes no progress write, and its
///   tracker calls still go out as at the tip (ActiveProfileProvider's slot).
@MainActor
final class PlayerSaveCallPathTests: XCTestCase {
    private let duration = 3_000.0

    private func saves(_ calls: [MPVTrackingFlow.Call]) -> [PlaybackSaveKind] {
        calls.compactMap { if case .save(let kind, _) = $0 { return kind } else { return nil } }
    }
    private func starts(_ calls: [MPVTrackingFlow.Call]) -> Int { calls.filter { $0 == .start }.count }
    private func stops(_ calls: [MPVTrackingFlow.Call]) -> Int {
        calls.filter { if case .stop = $0 { return true } else { return false } }.count
    }

    // MARK: mpv (A4)

    func testMPVCoverReappearExitSavesTwoFinalsWithTwoStartsAndTwoStops() {
        var flow = MPVTrackingFlow()
        var calls = flow.fileLoaded(durationSec: duration, isLive: false)
        calls += flow.viewDidDisappear(livePositionSec: 600, ownerValid: true)   // a cover (HE: a normal disappearance)
        calls += flow.reappear()                                                 // a fresh tracking session
        calls += flow.fileLoaded(durationSec: duration, isLive: false)           // no second start for the same session
        calls += flow.viewDidDisappear(livePositionSec: 900, ownerValid: true)   // exit
        calls += flow.deinitialize(livePositionSec: 900, ownerValid: true)       // the backstop: done already
        XCTAssertEqual(saves(calls), [.final, .final])
        XCTAssertEqual(starts(calls), 2)
        XCTAssertEqual(stops(calls), 2)
        XCTAssertEqual(calls.filter { if case .save = $0 { return true } else { return false } },
                       [.save(kind: .final, atSec: 600), .save(kind: .final, atSec: 900)])
    }

    func testMPVReplacementSavesReplacedAtTheHeldPositionAndAnOwnerChangeSavesNothing() {
        var replaced = MPVTrackingFlow()
        _ = replaced.fileLoaded(durationSec: duration, isLive: false)
        replaced.prepare(.replaced(positionSec: 120))
        let calls = replaced.viewDidDisappear(livePositionSec: 500, ownerValid: true)
        XCTAssertEqual(saves(calls), [.replaced])
        XCTAssertTrue(calls.contains(.save(kind: .replaced, atSec: 120)), "the held position")

        var changed = MPVTrackingFlow()
        _ = changed.fileLoaded(durationSec: duration, isLive: false)
        changed.prepare(.replaced(positionSec: 120))
        XCTAssertEqual(changed.viewDidDisappear(livePositionSec: 500, ownerValid: false), [])
        XCTAssertEqual(changed.deinitialize(livePositionSec: 500, ownerValid: true), [], "a discard is final")
    }

    func testMPVLiveOrUnknownDurationStopsWithoutASave() {
        var live = MPVTrackingFlow()
        let calls = live.fileLoaded(durationSec: duration, isLive: true) + live.viewDidDisappear(livePositionSec: 60, ownerValid: true)
        XCTAssertEqual(saves(calls), [])
        var unknown = MPVTrackingFlow()
        XCTAssertEqual(saves(unknown.fileLoaded(durationSec: 0, isLive: false)
                             + unknown.viewDidDisappear(livePositionSec: 60, ownerValid: true)), [])
    }

    func testMPVSavesThroughTheFlowAndTheOwnerBoundRepository() throws {
        let mpv = try O2Source.text("Screens/MPVPlayerView.swift")
        XCTAssertGreaterThanOrEqual(O2Source.count("MPVTrackingFlow", in: mpv), 1, "the controller drives the tested flow")
        XCTAssertGreaterThanOrEqual(O2Source.count("savePlayback(", in: mpv), 1, "mpv saves through the owner-bound save (A5)")
        XCTAssertEqual(O2Source.count("syncRemote: false", in: mpv), 0, "no unbound player save left (A5)")
        XCTAssertEqual(O2Source.count("localEntriesForVideo(videoId:", in: mpv), 0, "the baseline read is owner-bound (A7)")
    }

    // MARK: Native (A2)

    /// The coordinator's `stop()` as it drives the recorder: the flush (when the duration is known) with the
    /// kind of `.stop(handedOff:)`, then the stops.
    private func nativeStop(_ recorder: PlaybackRecording, handedOff: Bool, at sec: Double) {
        if let kind = SaveKindRule.classify(engine: .native, event: .stop(handedOff: handedOff), isLive: false,
                                            everShowedFrame: true, durationSec: duration) {
            recorder.record(positionSec: sec, durationSec: duration, isPaused: true, speed: 1, kind: kind, isLive: false)
        }
        recorder.stopTrakt(positionSec: sec, durationSec: duration, isLive: false)
        recorder.stopTrackers(positionSec: sec, durationSec: duration, isLive: false)
    }

    func testNativeFallbackSavesAHandoffThenMPVsFinalAndExitSavesAFinal() {
        let backend = O2RecordingBackend()
        let context = O2Fixture.context(owner: O2Fixture.owner())
        let native = PlaybackProgressRecorder(context: context, owner: nil, backend: backend)
        native.record(positionSec: 300, durationSec: duration, isPaused: false, speed: 1, kind: .periodic, isLive: false)
        nativeStop(native, handedOff: true, at: 320)
        XCTAssertEqual(backend.kinds, [.periodic, .handoff], "the fallback's native part: no final")

        var mpv = MPVTrackingFlow()
        let mpvCalls = mpv.fileLoaded(durationSec: duration, isLive: false) + mpv.viewDidDisappear(livePositionSec: 700, ownerValid: true)
        XCTAssertEqual(saves(mpvCalls), [.final], "the whole viewing's one final is mpv's")

        let exitBackend = O2RecordingBackend()
        let exiting = PlaybackProgressRecorder(context: context, owner: nil, backend: exitBackend)
        nativeStop(exiting, handedOff: false, at: 1_500)
        XCTAssertEqual(exitBackend.kinds, [.final])
    }

    func testTheNativeScreenMarksTheHandOffBeforeOnFallbackAndStopClassifiesByIt() throws {
        let screen = try O2Source.text("Screens/NativePlayerScreen.swift")
        let fallback = try XCTUnwrap(screen.range(of: "onFallback(coordinator.lastPositionSec"), "the fallback call")
        let mark = try XCTUnwrap(screen.range(of: "coordinator.markHandedOff()"), "the screen marks the hand-off")
        XCTAssertLessThan(mark.lowerBound, fallback.lowerBound, "marked before onFallback, so the stop that follows is a handoff")
        let coordinator = try O2Source.text("Screens/NativePlaybackCoordinator.swift")
        let stop = try O2Source.body(of: "func stop()", in: coordinator)
        XCTAssertEqual(O2Source.count(".stop(handedOff: handedOff)", in: String(stop)), 1, "stop() takes its kind from SaveKindRule")
        XCTAssertEqual(O2Source.count("flush: true", in: coordinator), 0, "no flush flag left (A2: the kind replaces it)")
    }

    // MARK: T-A15 (Swift half)

    func testAnUnownedViewingWritesNoProgressAndItsTrackerCallsGoOutAsAtTheTip() {
        let backend = O2RecordingBackend()
        let recorder = PlaybackProgressRecorder(context: O2Fixture.context(owner: nil), owner: nil, backend: backend)
        let slot = ActiveProfileProvider.shared.activeProfileId

        recorder.startTrakt(positionSec: 60, durationSec: duration)
        backend.finishBuild()
        recorder.startTrackers(positionSec: 60, durationSec: duration)
        for kind in PlaybackSaveKind.allCases {
            recorder.record(positionSec: 600, durationSec: duration, isPaused: false, speed: 1, kind: kind, isLive: false)
        }
        recorder.stopTrakt(positionSec: 900, durationSec: duration, isLive: false)
        recorder.stopTrackers(positionSec: 900, durationSec: duration, isLive: false)

        XCTAssertEqual(backend.writes, [], "an unowned viewing wrote progress")
        XCTAssertEqual(backend.startProfiles, [slot], "the Trakt start, ActiveProfileProvider's slot")
        XCTAssertEqual(backend.stopProfiles, [slot], "the Trakt stop, ActiveProfileProvider's slot")
        XCTAssertEqual(backend.trackerDispatches.count, 2, "the tracker start and stop")
        XCTAssertTrue(backend.trackerDispatches.allSatisfy { $0.1 == slot })
    }

    func testAnOwnedViewingWritesEveryKindWithItsKind() {
        let backend = O2RecordingBackend()
        let recorder = PlaybackProgressRecorder(context: O2Fixture.context(owner: O2Fixture.owner()), owner: nil, backend: backend)
        for kind in PlaybackSaveKind.allCases {
            recorder.record(positionSec: 600, durationSec: duration, isPaused: false, speed: 1, kind: kind, isLive: false)
        }
        XCTAssertEqual(backend.kinds, PlaybackSaveKind.allCases)
    }
}
