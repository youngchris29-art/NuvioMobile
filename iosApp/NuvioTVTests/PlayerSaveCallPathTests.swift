import XCTest
import SharedCore
@testable import NuvioTV

/// O2 Stage A, section 9 (NuvioTVTests): the per-engine call paths, kinds and counts.
///
/// - mpv (A4): `MPVTrackingFlow`, the pure tracking session of one mpv controller wrapping
///   `MPVTeardownStop` (start at the file's load, the latch at each disappearance, a fresh session at each
///   reappearance). Cover, reappear, exit: two finals, two starts, two stops.
/// - Native (A2): a REAL `PlaybackProgressRecorder` over a recording backend, driven through
///   `NativePlaybackCoordinator.closeRecording` (the recorder half `stop()` runs, the kind from `SaveKindRule`
///   on `.stop(handedOff:)`). Fallback: one handoff, then mpv's final; exit: one final; one Trakt and one
///   tracker stop each. Source lints pin that the screen marks the hand-off before `onFallback(`, that
///   `stop()` runs `closeRecording` with it, and that no other recorder save or stop is left in the coordinator.
/// - mpv has no recorder (its controller saves through `savePlayback` and drives Trakt itself), so its
///   sequences assert the flow's calls, which the controller's `run` executes one for one; the lints pin that
///   no save, start or stop is made outside `run` (the periodic poll save aside).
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
        XCTAssertEqual(O2Source.count("savePlayback(", in: mpv), 1, "mpv saves through the owner-bound save (A5)")
        XCTAssertEqual(O2Source.count("syncRemote: false", in: mpv), 0, "no unbound player save left (A5)")
        XCTAssertEqual(O2Source.count("localEntriesForVideo(videoId:", in: mpv), 0, "the baseline read is owner-bound (A7)")
        XCTAssertEqual(O2Source.count("localEntriesForVideo(owner: owner", in: mpv), 1, "the baseline read for the owner (A7)")
        XCTAssertEqual(O2Source.count("restoreLocalEntriesForVideo(owner: owner", in: mpv), 1, "the undo for the owner (A7)")
    }

    /// Two-sided (the coordinator's ruling): the controller runs every flow event through `run`, AND no save,
    /// start or stop is made outside it (the poll's periodic save is the one direct save). A rename of an anchor
    /// fails here: every count is exact and every slice is unwrapped.
    func testMPVMakesNoTrackingCallOutsideTheFlow() throws {
        let mpv = try O2Source.text("Screens/MPVPlayerView.swift")
        let runBody = try O2Source.body(of: "private func run(_ calls: [MPVTrackingFlow.Call]", in: mpv)
        for needle in ["saveProgress(kind: kind, atSec: atSec)", "saveProgress(kind: nil, atSec: atSec)",
                       "stopTraktScrobble(atSec: atSec)", "case .start: start()"] {
            XCTAssertEqual(O2Source.count(needle, in: String(runBody)), 1, "run executes \(needle)")
        }
        // Each flow event, once, through run.
        for event in ["run(trackingFlow.fileLoaded(", "run(trackingFlow.reappear()", "run(teardown)",
                      "run(trackingFlow.deinitialize("] {
            XCTAssertEqual(O2Source.count(event, in: mpv), 1, "the controller runs \(event)")
        }
        XCTAssertEqual(O2Source.count("let teardown = trackingFlow.viewDidDisappear(", in: mpv), 1)
        XCTAssertEqual(O2Source.count("teardownStop", in: mpv), 0, "the raw latch is driven outside the flow")
        XCTAssertEqual(O2Source.count("MPVTeardownStop()", in: mpv), 0, "a second latch beside the flow")

        let outside = mpv.replacingOccurrences(of: String(runBody), with: "")
        XCTAssertEqual(O2Source.count("saveProgress(", in: outside), 2, "the declaration and the poll's periodic save only")
        XCTAssertEqual(O2Source.count("saveProgress(kind: .periodic)", in: outside), 1, "the poll's save is periodic")
        XCTAssertEqual(O2Source.count("stopTraktScrobble(", in: outside), 1, "the declaration only: every stop is the flow's")
        // Starts: the flow's two `start:` closures only (the file's load: every tracker; a reappearance: Trakt).
        let loadRun = try XCTUnwrap(O2Source.balanced(mpv, from: try XCTUnwrap(mpv.range(of: "run(trackingFlow.fileLoaded(")).lowerBound))
        let reappearRun = try XCTUnwrap(O2Source.balanced(mpv, from: try XCTUnwrap(mpv.range(of: "run(trackingFlow.reappear()")).lowerBound))
        XCTAssertEqual(O2Source.count("startTrackingSessions()", in: mpv), 2, "the declaration and the load's start")
        XCTAssertEqual(O2Source.count("startTrackingSessions()", in: String(loadRun)), 1)
        let startSessions = try O2Source.body(of: "private func startTrackingSessions()", in: mpv)
        XCTAssertEqual(O2Source.count("startTraktScrobble()", in: mpv), 3, "the declaration, the sessions' start, the reappearance")
        XCTAssertEqual(O2Source.count("startTraktScrobble()", in: String(startSessions)), 1)
        XCTAssertEqual(O2Source.count("startTraktScrobble()", in: String(reappearRun)), 1)
    }

    // MARK: Native (A2)

    /// The coordinator's recorder half of `stop()`, as `stop()` calls it.
    private func nativeStop(_ recorder: PlaybackRecording, handedOff: Bool, at sec: Double, durationSec: Double? = nil) {
        NativePlaybackCoordinator.closeRecording(recorder, handedOff: handedOff, positionSec: sec,
                                                 durationSec: durationSec ?? duration, isLive: false)
    }

    /// The tick's start (`startTrakt` / `startTrackers` at the first frame), with the Trakt build completed.
    private func started(_ backend: O2RecordingBackend, context: PlaybackContext) -> PlaybackProgressRecorder {
        let recorder = PlaybackProgressRecorder(context: context, owner: nil, backend: backend)
        recorder.startTrakt(positionSec: 0, durationSec: duration)
        backend.finishBuild()
        recorder.startTrackers(positionSec: 0, durationSec: duration)
        return recorder
    }

    private func trackerStops(_ backend: O2RecordingBackend) -> Int { backend.trackerDispatches.filter { $0.0 == .stop }.count }

    func testNativeFallbackSavesAHandoffThenMPVsFinalAndExitSavesAFinal() {
        let backend = O2RecordingBackend()
        let context = O2Fixture.context(owner: O2Fixture.owner())
        let native = started(backend, context: context)
        native.record(positionSec: 300, durationSec: duration, isPaused: false, speed: 1, kind: .periodic, isLive: false)
        nativeStop(native, handedOff: true, at: 320)
        XCTAssertEqual(backend.kinds, [.periodic, .handoff], "the fallback's native part: no final")
        XCTAssertEqual(backend.stopProfiles.count, 1, "native's Trakt stop before mpv opens its own")
        XCTAssertEqual(trackerStops(backend), 1)

        var mpv = MPVTrackingFlow()
        let mpvCalls = mpv.fileLoaded(durationSec: duration, isLive: false) + mpv.viewDidDisappear(livePositionSec: 700, ownerValid: true)
        XCTAssertEqual(saves(mpvCalls), [.final], "the whole viewing's one final is mpv's")
        XCTAssertEqual(starts(mpvCalls), 1)
        XCTAssertEqual(stops(mpvCalls), 1)

        let exitBackend = O2RecordingBackend()
        let exiting = started(exitBackend, context: context)
        nativeStop(exiting, handedOff: false, at: 1_500)
        XCTAssertEqual(exitBackend.kinds, [.final])
        XCTAssertEqual(exitBackend.startProfiles.count, 1)
        XCTAssertEqual(exitBackend.stopProfiles.count, 1)
        XCTAssertEqual(trackerStops(exitBackend), 1)
    }

    func testANativeStopBeforeTheDurationIsKnownSavesNothingButStillStops() {
        let backend = O2RecordingBackend()
        let recorder = started(backend, context: O2Fixture.context(owner: O2Fixture.owner()))
        nativeStop(recorder, handedOff: false, at: 0, durationSec: 0)
        XCTAssertEqual(backend.kinds, [])
        XCTAssertEqual(backend.stopProfiles.count, 1)
        XCTAssertEqual(trackerStops(backend), 1)
    }

    func testTheNativeScreenMarksTheHandOffBeforeOnFallbackAndStopClassifiesByIt() throws {
        let screen = try O2Source.text("Screens/NativePlayerScreen.swift")
        let fallback = try XCTUnwrap(screen.range(of: "onFallback(coordinator.lastPositionSec"), "the fallback call")
        let mark = try XCTUnwrap(screen.range(of: "coordinator.markHandedOff()"), "the screen marks the hand-off")
        XCTAssertLessThan(mark.lowerBound, fallback.lowerBound, "marked before onFallback, so the stop that follows is a handoff")
        XCTAssertEqual(O2Source.count("coordinator.markHandedOff()", in: screen), 1)
        let coordinator = try O2Source.text("Screens/NativePlaybackCoordinator.swift")
        let stop = try O2Source.body(of: "func stop()", in: coordinator)
        XCTAssertEqual(O2Source.count("Self.closeRecording(recorder, handedOff: handedOff,", in: String(stop)), 1,
                       "stop() runs the tested recorder half with the hand-off mark")
        let close = try O2Source.body(of: "static func closeRecording(", in: coordinator)
        XCTAssertEqual(O2Source.count(".stop(handedOff: handedOff)", in: String(close)), 1, "the kind comes from SaveKindRule")
        XCTAssertEqual(O2Source.count("flush: true", in: coordinator), 0, "no flush flag left (A2: the kind replaces it)")
        // Two-sided: no recorder save or stop outside closeRecording, the tick's periodic save aside.
        let outside = coordinator.replacingOccurrences(of: String(close), with: "")
        XCTAssertEqual(O2Source.count("recorder.stopTrakt(", in: outside), 0, "a Trakt stop outside closeRecording")
        XCTAssertEqual(O2Source.count("recorder.stopTrackers(", in: outside), 0, "a tracker stop outside closeRecording")
        XCTAssertEqual(O2Source.count("recorder.record(", in: outside), 1, "one direct save: the tick")
        XCTAssertEqual(O2Source.count("kind: .periodic", in: outside), 1, "the tick's save is periodic")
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
