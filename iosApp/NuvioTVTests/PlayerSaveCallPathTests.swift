import XCTest
import SharedCore
@testable import NuvioTV

/// O2 Stage A, section 9 (NuvioTVTests): the per-engine call paths, kinds and counts.
///
/// - mpv (A4): `MPVTrackingFlow`, the pure tracking session of one mpv controller wrapping
///   `MPVTeardownStop` (start at the file's load, the latch at each disappearance, a fresh session at each
///   reappearance). Cover, reappear, exit: two finals, two starts, two stops.
/// - Native (A2, code r1 P2 1): `NativeTrackingFlow`, exhaustive over its events and states, and the REAL
///   `NativePlaybackCoordinator` built headless over a recording backend (end, exit: one final at the end;
///   end, Play Again, exit: two; fallback: a handoff, then mpv's final), with the Trakt and tracker counts. A
///   lint pins that each Native lifecycle site of the audit forwards to the flow and nothing saves beside it.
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

    /// Each mpv lifecycle site of the audit (section 1) forwards its event to the flow, from the function the site
    /// is: the file's load (m1), the poll (m2, the one direct periodic save), every disappearance (m6, m9 to m12,
    /// m15, m18), a reappearance (m7, m8), the replacement and the discard (m15, m16) and `deinit` (m19). Exact
    /// counts over unwrapped slices: a renamed or missing site fails.
    func testEveryMPVLifecycleSiteForwardsToTheFlow() throws {
        let mpv = try O2Source.text("Screens/MPVPlayerView.swift")
        let sites: [(signature: String, needles: [String])] = [
            ("private func onFileLoaded()", ["run(trackingFlow.fileLoaded(durationSec: state.durationSec, isLive: holdsLiveResume)"]),
            ("private func refreshState()", ["saveProgress(kind: .periodic)"]),
            ("override func viewDidDisappear(_ animated: Bool)", [
                "trackingFlow.media(durationSec: state.durationSec, isLive: holdsLiveResume)",
                "let teardown = trackingFlow.viewDidDisappear(livePositionSec: reportedOrClockSec,", "run(teardown)"]),
            ("override func viewDidAppear(_ animated: Bool)", ["run(trackingFlow.reappear()"]),
            ("private func prepareForReplacement(heldPositionSec: Double)",
             ["trackingFlow.prepare(.replaced(positionSec: heldPositionSec))"]),
            ("private func abandonAfterReturn()", ["trackingFlow.prepare(.discard)"]),
            ("\n    deinit {", ["run(trackingFlow.deinitialize(livePositionSec: inputs.positionSec, ownerValid: inputs.ownerValid))"]),
        ]
        for site in sites {
            XCTAssertEqual(O2Source.count(site.signature, in: mpv), 1, "one \(site.signature)")
            let body = String(try O2Source.body(of: site.signature, in: mpv))
            for needle in site.needles {
                XCTAssertEqual(O2Source.count(needle, in: body), 1, "\(site.signature) forwards \(needle)")
                XCTAssertEqual(O2Source.count(needle, in: mpv), 1, "\(needle) only at \(site.signature)")
            }
        }
        XCTAssertEqual(O2Source.count("trackingFlow.prepare(", in: mpv), 2, "the replacement and the discard only")
        XCTAssertEqual(O2Source.count("trackingFlow.media(", in: mpv), 1)
        XCTAssertEqual(O2Source.count("run(trackingFlow.", in: mpv), 3, "the load, a reappearance, deinit")
        XCTAssertEqual(O2Source.count("run(", in: mpv), 5, "run's declaration, the three flow runs and the teardown's")
    }

    // MARK: Native (A2, code r1 P2 1)

    private typealias Save = NativeTrackingFlow.Save

    private func save(_ kind: PlaybackSaveKind, _ sec: Double, paused: Bool = true) -> Save {
        Save(kind: kind, positionSec: sec, durationSec: duration, isPaused: paused)
    }

    /// The flow in each of its four states: (closed, handed off) as the events reach them.
    private func flow(closed: Bool, handedOff: Bool) -> NativeTrackingFlow {
        var flow = NativeTrackingFlow()
        if closed { XCTAssertNotNil(flow.reachedEnd(positionSec: duration, durationSec: duration)) }
        if handedOff { flow.handOff() }
        XCTAssertEqual(flow.closed, closed)
        XCTAssertEqual(flow.handedOff, handedOff)
        return flow
    }

    /// Exhaustive: every event in every state, its save and the state after it.
    func testTheNativeFlowTableEveryEventInEveryState() {
        for closed in [false, true] {
            for handedOff in [false, true] {
                let state = "closed=\(closed) handedOff=\(handedOff)"
                XCTAssertEqual(flow(closed: closed, handedOff: handedOff)
                                .tick(positionSec: 300, durationSec: duration, isPaused: false),
                               save(.periodic, 300, paused: false), "tick, \(state): always periodic")

                var end = flow(closed: closed, handedOff: handedOff)
                XCTAssertEqual(end.reachedEnd(positionSec: 2_990, durationSec: duration),
                               closed || handedOff ? nil : save(.final, duration),
                               "end, \(state): the viewing's final at the end (snapped within the slack), once")
                XCTAssertEqual(end.closed, closed || !handedOff, "end, \(state)")

                var replay = flow(closed: closed, handedOff: handedOff)
                replay.replayFromStart()
                XCTAssertEqual(replay.closed, closed && handedOff, "Play Again, \(state): re-armed unless handed off")
                XCTAssertEqual(replay.handedOff, handedOff)

                var mark = flow(closed: closed, handedOff: handedOff)
                mark.handOff()
                XCTAssertEqual(mark.closed, closed, "hand-off, \(state): the latch unchanged")
                XCTAssertTrue(mark.handedOff)

                var exit = flow(closed: closed, handedOff: handedOff)
                XCTAssertEqual(exit.stopped(positionSec: 1_500, durationSec: duration),
                               closed ? nil : save(handedOff ? .handoff : .final, 1_500),
                               "stop, \(state): the exit's save unless the end saved this viewing's final")
                XCTAssertTrue(exit.closed, "stop, \(state)")
                XCTAssertNil(exit.stopped(positionSec: 1_600, durationSec: duration), "a second stop saves nothing")
            }
        }
    }

    func testTheNativeFlowSavesNothingWithoutADurationAndKeepsTheLatchOpen() {
        var flow = NativeTrackingFlow()
        XCTAssertNil(flow.tick(positionSec: 10, durationSec: 0, isPaused: false))
        XCTAssertNil(flow.reachedEnd(positionSec: 10, durationSec: 0))
        XCTAssertFalse(flow.closed, "an end with no duration saved nothing, so the exit still may")
        XCTAssertNil(flow.stopped(positionSec: 10, durationSec: 0))
        XCTAssertFalse(flow.closed)
        XCTAssertEqual(flow.reachedEnd(positionSec: 1_000, durationSec: duration), save(.final, 1_000),
                       "an end beyond the slack saves where the clock stopped")
    }

    // Controller level: the real coordinator, built headless (no player, no remux), over a recording backend.

    private func coordinator(_ backend: O2RecordingBackend) -> NativePlaybackCoordinator {
        let coordinator = NativePlaybackCoordinator(context: O2Fixture.context(owner: O2Fixture.owner()), backend: backend)
        coordinator.restartStartTrackersOnce()   // the coordinator's own once-only Trakt and tracker start
        backend.finishBuild()
        return coordinator
    }

    private func write(_ kind: PlaybackSaveKind, _ sec: Double) -> O2RecordingBackend.Write {
        O2RecordingBackend.Write(positionMs: Int64(sec * 1000), kind: kind)
    }

    private func assertOneStartAndOneStop(_ backend: O2RecordingBackend, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(backend.startProfiles.count, 1, "one Trakt start", file: file, line: line)
        XCTAssertEqual(backend.stopProfiles.count, 1, "one Trakt stop, stop()'s", file: file, line: line)
        XCTAssertEqual(backend.trackerDispatches.map(\.0), [.start, .stop], "one tracker start and stop", file: file, line: line)
    }

    /// H1: the end saves the final before any exit (the cover left up); the exit after it saves no second one.
    func testNativeEndSavesTheFinalAndTheExitAfterItSavesNoSecond() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        native.noteTick(positionSec: 2_990, durationSec: duration, paused: false)
        native.itemPlayedToEnd()
        XCTAssertTrue(native.didPlayToEnd)
        XCTAssertEqual(backend.writes, [write(.periodic, 2_990), write(.final, duration)], "the final at the end, cover up")
        XCTAssertEqual(backend.stopProfiles.count, 0, "the tracker stops stay stop()'s")
        native.noteTick(positionSec: duration, durationSec: duration, paused: true)   // ticks under the cover
        native.stop()
        XCTAssertEqual(backend.writes, [write(.periodic, 2_990), write(.final, duration), write(.periodic, duration)],
                       "no second final at the exit")
        assertOneStartAndOneStop(backend)
    }

    /// H2: Play Again after the end; the first viewing's completion was pushed at the end, the replay's exit
    /// saves its own final at the replay position.
    func testNativeEndPlayAgainExitSavesTwoFinals() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        native.noteTick(positionSec: 2_990, durationSec: duration, paused: false)
        native.itemPlayedToEnd()
        native.replayFromStart()
        XCTAssertFalse(native.didPlayToEnd)
        native.noteTick(positionSec: 120, durationSec: duration, paused: false)
        native.stop()
        XCTAssertEqual(backend.writes, [write(.periodic, 2_990), write(.final, duration), write(.periodic, 120),
                                        write(.final, 120)])
        assertOneStartAndOneStop(backend)
    }

    func testNativePlayAgainThenASecondEndSavesTheReplaysFinalAtTheEnd() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        native.noteTick(positionSec: duration, durationSec: duration, paused: false)
        native.itemPlayedToEnd()
        native.replayFromStart()
        native.noteTick(positionSec: 2_995, durationSec: duration, paused: false)
        native.itemPlayedToEnd()
        native.stop()
        XCTAssertEqual(backend.kinds, [.periodic, .final, .periodic, .final])
        XCTAssertEqual(backend.writes.last, write(.final, duration))
        assertOneStartAndOneStop(backend)
    }

    func testNativeFallbackSavesAHandoffThenMPVsFinal() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        native.noteTick(positionSec: 300, durationSec: duration, paused: false)
        native.markHandedOff()
        native.stop()
        XCTAssertEqual(backend.writes, [write(.periodic, 300), write(.handoff, 300)], "the fallback's native part: no final")
        assertOneStartAndOneStop(backend)

        var mpv = MPVTrackingFlow()
        let mpvCalls = mpv.fileLoaded(durationSec: duration, isLive: false) + mpv.viewDidDisappear(livePositionSec: 700, ownerValid: true)
        XCTAssertEqual(saves(mpvCalls), [.final], "the whole viewing's one final is mpv's")
        XCTAssertEqual(starts(mpvCalls), 1)
        XCTAssertEqual(stops(mpvCalls), 1)
    }

    func testNativeMidPlayExitSavesOneFinalAndAStopBeforeTheDurationSavesNothing() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        native.noteTick(positionSec: 1_500, durationSec: duration, paused: true)
        native.stop()
        XCTAssertEqual(backend.writes, [write(.periodic, 1_500), write(.final, 1_500)])
        assertOneStartAndOneStop(backend)

        let early = O2RecordingBackend()
        let unknown = coordinator(early)
        unknown.itemPlayedToEnd()
        unknown.stop()
        XCTAssertEqual(early.writes, [], "no duration known: no save")
        assertOneStartAndOneStop(early)
    }

    /// Two-sided lint over the Native sites of the lifecycle audit: each forwards its event to the flow, and no
    /// recorder save is made outside `run` (the tracker stops stay in `stop()`, after its save, as at the tip).
    func testEveryNativeLifecycleSiteForwardsToTheFlow() throws {
        let screen = try O2Source.text("Screens/NativePlayerScreen.swift")
        let fallback = try XCTUnwrap(screen.range(of: "onFallback(coordinator.lastPositionSec"), "the fallback call")
        let mark = try XCTUnwrap(screen.range(of: "coordinator.markHandedOff()"), "the screen marks the hand-off")
        XCTAssertLessThan(mark.lowerBound, fallback.lowerBound, "n10: marked before onFallback, so the stop is a handoff")
        XCTAssertEqual(O2Source.count("coordinator.markHandedOff()", in: screen), 1)
        XCTAssertEqual(O2Source.count("onReplay: { coordinator.replayFromStart() }", in: screen), 1, "n6: Play Again")
        let disappear = try XCTUnwrap(screen.range(of: "        .onDisappear {\n            pauseCardTask?.cancel()"),
                                      "the screen's exit")
        let close = try XCTUnwrap(screen.range(of: "\n        }\n", range: disappear.upperBound..<screen.endIndex))
        let exit = screen[disappear.lowerBound..<close.upperBound]
        XCTAssertEqual(O2Source.count("coordinator.stop()", in: String(exit)), 1, "n7-n12, n14: every exit is stop()")
        XCTAssertEqual(O2Source.count("coordinator.stop()", in: screen), 1)

        let coordinator = try O2Source.text("Screens/NativePlaybackCoordinator.swift")
        XCTAssertEqual(O2Source.count("NativeTrackingFlow()", in: coordinator), 1, "one flow per coordinator")
        let endObserver = try O2Source.body(of: "private func installEndObserver(for item: AVPlayerItem)", in: coordinator)
        XCTAssertEqual(O2Source.count("self.itemPlayedToEnd()", in: String(endObserver)), 1, "n3: the end observer")
        let ended = try O2Source.body(of: "func itemPlayedToEnd()", in: coordinator)
        XCTAssertEqual(O2Source.count("run(trackingFlow.reachedEnd(", in: String(ended)), 1)
        let observe = try O2Source.body(of: "private func observePlayback(player: AVPlayer, item: AVPlayerItem", in: coordinator)
        XCTAssertEqual(O2Source.count("self.noteTick(positionSec: pos, durationSec: dur, paused: paused)", in: String(observe)), 1,
                       "n2: the tick")
        let tick = try O2Source.body(of: "func noteTick(positionSec: Double, durationSec: Double, paused: Bool)", in: coordinator)
        XCTAssertEqual(O2Source.count("run(trackingFlow.tick(", in: String(tick)), 1)
        let replay = try O2Source.body(of: "func replayFromStart()", in: coordinator)
        let rearm = try XCTUnwrap(replay.range(of: "trackingFlow.replayFromStart()"), "n6: Play Again re-arms")
        let guardPlayer = try XCTUnwrap(replay.range(of: "guard let player"))
        XCTAssertLessThan(rearm.lowerBound, guardPlayer.lowerBound, "re-armed before the player guard")
        XCTAssertEqual(O2Source.count("func markHandedOff() { trackingFlow.handOff() }", in: coordinator), 1, "n10")
        let stop = try O2Source.body(of: "func stop()", in: coordinator)
        let stopped = try XCTUnwrap(stop.range(of: "run(trackingFlow.stopped(positionSec: lastPositionSec, durationSec: lastDurationSec))"))
        let traktStop = try XCTUnwrap(stop.range(of: "recorder.stopTrakt("))
        let trackerStop = try XCTUnwrap(stop.range(of: "recorder.stopTrackers("))
        XCTAssertLessThan(stopped.lowerBound, traktStop.lowerBound, "the save, then the Trakt stop")
        XCTAssertLessThan(traktStop.lowerBound, trackerStop.lowerBound, "then the tracker stop")
        // Each flow event once in the file, and every save through `run`.
        for event in ["trackingFlow.tick(", "trackingFlow.reachedEnd(", "trackingFlow.replayFromStart()",
                      "trackingFlow.handOff()", "trackingFlow.stopped("] {
            XCTAssertEqual(O2Source.count(event, in: coordinator), 1, "the coordinator runs \(event) once")
        }
        XCTAssertEqual(O2Source.count("run(trackingFlow.", in: coordinator), 3, "tick, end and stop save through run")
        let run = try O2Source.body(of: "private func run(_ save: NativeTrackingFlow.Save?)", in: coordinator)
        XCTAssertEqual(O2Source.count("recorder.record(", in: String(run)), 1)
        XCTAssertEqual(O2Source.count("recorder.record(", in: coordinator), 1, "no recorder save outside run")
        XCTAssertEqual(O2Source.count("recorder.stopTrakt(", in: coordinator), 1, "the Trakt stop is stop()'s only")
        XCTAssertEqual(O2Source.count("recorder.stopTrackers(", in: coordinator), 1, "the tracker stop is stop()'s only")
        XCTAssertEqual(O2Source.count("kind: .", in: coordinator), 0, "no literal kind: the flow decides it")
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
