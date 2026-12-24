import XCTest
import SharedCore
@testable import NuvioTV

/// O2 Stage A, section 9 (NuvioTVTests): the per-engine call paths, kinds and counts.
///
/// - mpv (A4): `MPVTrackingFlow`, the pure tracking session of one mpv controller wrapping
///   `MPVTeardownStop` (start at the file's load, the latch at each disappearance, a fresh session at each
///   reappearance). Cover, reappear, exit: two finals, two starts, two stops. As at the round 1 tip (end-final
///   spec rev 2.1, section 2: no end-of-file save).
/// - Native (end-final spec rev 2.1, section 3): the REAL `NativePlaybackCoordinator` built headless over a
///   recording backend whose ordered trail holds every note, write, start and stop. C1 to C18 assert the whole
///   trail: the end saves nothing, the viewer's act after it (Play Again, the cover dismissed) saves one `final`
///   with no note per set end flag, and every exit is `stop()`'s noted `final` (or `handoff`). A lint pins each
///   Native lifecycle site and that nothing saves or stops beside them.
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

    /// HY (accepted limit, audit H5): Native or Aether hands the viewing to mpv (its save a `handoff`), or a return
    /// replaces the controller (`replaced`), and the receiving mpv never loads (the failure alert, then close). It has
    /// no duration, so its teardown saves nothing: the viewing's last save is one that never sends. Accepted: the
    /// position stays on this TV, and the next viewing's final sends it.
    func testHY_aReceivingMPVThatNeverLoadedSavesNothingAtItsTeardown() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        native.noteTick(positionSec: 700, durationSec: duration, paused: false)
        native.markHandedOff()
        native.stop()
        XCTAssertEqual(backend.trail, [n(700), p(700), n(700), h(700)] + stopsAt(700), "the sender's save does not send")

        var receiver = MPVTrackingFlow()                      // no file-loaded, no duration
        receiver.media(durationSec: 0, isLive: false)         // viewDidDisappear's read
        let calls = receiver.viewDidDisappear(livePositionSec: 700, ownerValid: true)
        XCTAssertEqual(saves(calls), [], "HY: no save")
        XCTAssertEqual(calls, [.note(atSec: 700), .stop(atSec: 700)], "the note and stop as at the tip")
        XCTAssertEqual(receiver.deinitialize(livePositionSec: 700, ownerValid: true), [])

        var backstopOnly = MPVTrackingFlow()
        XCTAssertEqual(backstopOnly.deinitialize(livePositionSec: 700, ownerValid: true), [.stop(atSec: 700)], "deinit: no save")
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
        // Rev 2.1 (HW gone): every save notes Trakt, as at the round 1 tip; no save-only call, no end-of-file save.
        // O2 B1a: the note's gate also needs the viewing's owner (T-B20).
        XCTAssertEqual(O2Source.count("if let item = traktScrobbleItem, let owner = context.owner {", in: mpv), 1, "the note's one gate")
        for gone in ["notesTrakt", "saveOnly", "endOfFile", "upNextVisible?() == true"] {
            XCTAssertEqual(O2Source.count(gone, in: mpv), 0, "HW is gone from the controller: \(gone)")
        }
        XCTAssertEqual(O2Source.count("stopTraktScrobble(", in: outside), 1, "the declaration only: every stop is the flow's")
        // Starts: the flow's two `start:` closures only (the file's load: every tracker; a reappearance: Trakt).
        let loadRun = try XCTUnwrap(O2Source.balanced(mpv, from: try XCTUnwrap(mpv.range(of: "run(trackingFlow.fileLoaded(")).lowerBound))
        let reappearRun = try XCTUnwrap(O2Source.balanced(mpv, from: try XCTUnwrap(mpv.range(of: "run(trackingFlow.reappear()")).lowerBound))
        // O3b-m: the load's start goes through `MPVTrackingStartGate`; the sessions start in one place,
        // `fireTrackingStart` (through the chain), and the gate fires only from the load and its three waits.
        // Every start anchor reads the source as a device Release build compiles it (code r2 P2 2 and r3 P2 1:
        // a DEBUG block's `#endif` moved over the chain call, or a simulator-only wrap, passes a raw count) and
        // matches each gated fire as one whole statement inside its named body (code r2 P2 1, r3 P2 2).
        let release = O2Source.releaseActive(mpv)
        let flat = O2Source.squashed(release)
        XCTAssertEqual(O2Source.count("startTrackingSessions()", in: mpv), 2, "the declaration and the fire's start")
        XCTAssertEqual(O2Source.count("startTrackingSessions()", in: flat), 2, "both compiled in Release")
        XCTAssertEqual(O2Source.squashed(String(try O2Source.body(of: "private func fireTrackingStart() {", in: release))),
                       "private func fireTrackingStart() { chain.whenIdle { [weak self] in self?.startTrackingSessions() } }",
                       "in Release the fire is the chain's start of the sessions and nothing else")
        let releaseLoad = try XCTUnwrap(O2Source.balanced(release,
                                                          from: try XCTUnwrap(release.range(of: "run(trackingFlow.fileLoaded(")).lowerBound))
        XCTAssertEqual(O2Source.squashed(String(releaseLoad)),
                       "run(trackingFlow.fileLoaded(durationSec: state.durationSec, isLive: holdsLiveResume), start: { if trackingStartGate.admit() { fireTrackingStart() } })",
                       "the load's start is the admit and its fire, and nothing else")
        XCTAssertEqual(O2Source.count("trackingStartGate.", in: flat), 4, "the admit and the three waits: no other gate call")
        for call in ["trackingStartGate.admit()", "trackingStartGate.stageStarted(", "self.trackingStartGate.landingWritten()",
                     "trackingStartGate.checkedLandingWritten()"] {
            XCTAssertEqual(O2Source.count(call, in: flat), 1, "one \(call)")
        }
        let stage = O2Source.squashed(String(try O2Source.body(of: "private func publishStartupStage(landingFollows: Bool = false) {",
                                                               in: release)))
        XCTAssertEqual(O2Source.count("if trackingStartGate.stageStarted(landingFollows: landingFollows, checkedLandingPending: returnSeeks.hasLanding && reportedPosition.isHeld) { fireTrackingStart() }",
                                      in: stage), 1, "the stage's fire is the gate's answer, with the stage's own waits")
        XCTAssertEqual(O2Source.count("fireTrackingStart()", in: stage), 1, "the stage's one fire")
        // Code r3 P2 2: the gate hears the stage only once playback has started, so the gated statement sits
        // inside the `isStarted` branch (the branch closes at the function's own indentation plus four).
        let started = O2Source.squashed(String(try O2Source.body(of: "if stage.isStarted {", in: String(try O2Source.body(
            of: "private func publishStartupStage(landingFollows: Bool = false) {", in: release)), indent: "        ")))
        XCTAssertEqual(O2Source.count("if trackingStartGate.stageStarted(landingFollows: landingFollows, checkedLandingPending: returnSeeks.hasLanding && reportedPosition.isHeld) { fireTrackingStart() }",
                                      in: started), 1, "the stage's gated fire is inside the started branch")
        let landedFrom = try XCTUnwrap(release.range(of: "self.returnSeekFinished(generation: generation, result: .landed("))
        let landedTo = try XCTUnwrap(release.range(of: "guard generation == self.seekGeneration else { return }",
                                                   range: landedFrom.upperBound..<release.endIndex))
        let landing = O2Source.squashed(String(release[landedFrom.lowerBound..<landedTo.lowerBound]))
        XCTAssertEqual(O2Source.count("if self.trackingStartGate.landingWritten() { self.fireTrackingStart() }", in: landing), 1,
                       "the landing block's fire is the gate's answer")
        XCTAssertEqual(O2Source.count("fireTrackingStart()", in: landing), 1, "the landing block's one fire")
        let seekLanded = try XCTUnwrap(landing.range(of: "self.reportedPosition.seekLanded(atSec: landed)"))
        let landingFire = try XCTUnwrap(landing.range(of: "if self.trackingStartGate.landingWritten() { self.fireTrackingStart() }"))
        XCTAssertLessThan(seekLanded.lowerBound, landingFire.lowerBound, "the landing is written before the gate hears it")
        let outcome = O2Source.squashed(String(try O2Source.body(of: "fileprivate func applyReturnSeekOutcome(", in: release)))
        XCTAssertEqual(O2Source.count("if trackingStartGate.checkedLandingWritten() { fireTrackingStart() }", in: outcome), 1,
                       "the checked outcome's fire is the gate's answer")
        XCTAssertEqual(O2Source.count("fireTrackingStart()", in: outcome), 1, "the checked outcome's one fire")
        let reached = try XCTUnwrap(outcome.range(of: "case .cancelled: reportedPosition.reached("))
        let checkedFire = try XCTUnwrap(outcome.range(of: "if trackingStartGate.checkedLandingWritten() { fireTrackingStart() }"))
        XCTAssertLessThan(reached.lowerBound, checkedFire.lowerBound, "the outcome is in the position before the gate hears it")
        XCTAssertEqual(O2Source.count("fireTrackingStart()", in: mpv), 5,
                       "the declaration, the load, the stage, the landing block and the checked outcome: no other fire")
        XCTAssertEqual(O2Source.count("fireTrackingStart()", in: flat), 5, "all five compiled in Release")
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
        let poll = String(try O2Source.body(of: "private func refreshState()", in: mpv))
        XCTAssertEqual(O2Source.count("trackingFlow.", in: poll), 0, "the end of file forwards nothing (rev 2.1: HW gone)")
        XCTAssertEqual(O2Source.count("run(trackingFlow.", in: mpv), 3, "the load, a reappearance, deinit")
        XCTAssertEqual(O2Source.count("run(", in: mpv), 5, "run's declaration, the three flow runs and the teardown's")
    }

    /// Rev 2.1: the flow types hold no end-of-file or Native state (HW and `NativeTrackingFlow` are gone), and
    /// `SaveKindRule`'s `.ended` is Native's act alone.
    func testThePlaybackSaveKindFileHoldsNoEndOfFileOrNativeFlow() throws {
        let kinds = try O2Source.text("Screens/Player/PlaybackSaveKind.swift")
        for gone in ["endOfFile", "endSaved", "saveOnly", "NativeTrackingFlow", "(.mpv, .ended)"] {
            XCTAssertEqual(O2Source.count(gone, in: kinds), 0, "gone: \(gone)")
        }
        XCTAssertEqual(O2Source.count("case (.native, .ended): return .final", in: kinds), 1)
        for (path, text) in try O2Source.all() {
            XCTAssertEqual(O2Source.count("NativeTrackingFlow", in: text), 0, "\(path) names the deleted flow")
        }
    }

    // MARK: Native (end-final spec rev 2.1, section 3): the real coordinator, built headless, over the trail

    private typealias Event = O2RecordingBackend.Event

    private func pct(_ sec: Double) -> Double { TrackerScrobblePolicy.percent(positionSec: sec, durationSec: duration) }
    /// A Trakt note at `sec` (the recorder's provisional stop, before a save).
    private func n(_ sec: Double) -> Event { .note(percent: Float(pct(sec))) }
    private func p(_ sec: Double) -> Event { .write(positionMs: Int64(sec * 1000), kind: .periodic) }
    private func f(_ sec: Double) -> Event { .write(positionMs: Int64(sec * 1000), kind: .final) }
    private func h(_ sec: Double) -> Event { .write(positionMs: Int64(sec * 1000), kind: .handoff) }
    /// `stop()`'s Trakt stop, then its tracker stop, at `sec`.
    private func stopsAt(_ sec: Double) -> [Event] { [.traktStop(percent: Float(pct(sec))), .tracker(.stop, percent: pct(sec))] }

    /// The coordinator with its own once-only Trakt and tracker start done; the trail starts empty after them.
    private func coordinator(_ backend: O2RecordingBackend, file: StaticString = #filePath, line: UInt = #line)
        -> NativePlaybackCoordinator {
        let coordinator = NativePlaybackCoordinator(context: O2Fixture.context(owner: O2Fixture.owner()), backend: backend)
        coordinator.restartStartTrackersOnce()
        backend.finishBuild()
        XCTAssertEqual(backend.trail, [.tracker(.start, percent: 0), .traktStart], "the setup: one tracker start, one Trakt start",
                       file: file, line: line)
        backend.trail.removeAll()
        return coordinator
    }

    /// The end observer's two calls: the ended item's clock (`clock` nil: unavailable), then the end itself.
    private func end(_ native: NativePlaybackCoordinator, clock: Double? = 3_000) {
        native.refreshEndClock(currentSec: clock ?? .nan, durationSec: duration)
        native.itemPlayedToEnd()
    }

    private func tick(_ native: NativePlaybackCoordinator, _ sec: Double, paused: Bool = false) {
        native.noteTick(positionSec: sec, durationSec: duration, paused: paused)
    }

    /// Code r2 P2 1: the end's position comes from the ended item's own clock, not the last 3 s tick; the refresh
    /// itself saves nothing and sends nothing. An unavailable clock keeps the last sample (the stated policy).
    func testNativeEndClockReplacesTheLastTickAndAnUnavailableClockKeepsTheSample() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 1_000)
        native.refreshEndClock(currentSec: 2_999, durationSec: duration)
        XCTAssertEqual(native.lastPositionSec, 2_999, "a seek to the end between ticks: the item's own time")
        XCTAssertEqual(backend.trail, [n(1_000), p(1_000)], "the refresh saves, notes and stops nothing")
        for (current, total) in [(Double.nan, duration), (2_500, Double.nan), (.infinity, duration), (2_500, 0)] {
            native.refreshEndClock(currentSec: current, durationSec: total)
            XCTAssertEqual(native.lastPositionSec, 2_999, "unavailable clock (\(current), \(total)): the last sample is kept")
        }
        XCTAssertEqual(native.durationSec, duration, "the duration is kept too")
        XCTAssertEqual(backend.trail, [n(1_000), p(1_000)])
    }

    /// C1: the end saves nothing and notes nothing; the exit saves its noted final at the end, then the stops.
    func testC1_endThenExitSavesTheExitsFinalOnly() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        XCTAssertTrue(native.didPlayToEnd)
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990)], "the end saves nothing and notes nothing")
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), n(3_000), f(3_000)] + stopsAt(3_000))
    }

    /// C2: Play Again fires the cover's binding (`clearEnded`) and `replayFromStart`, in an order reading does not
    /// settle: one act final at the end, with no note, in either order; the replay's exit saves its own final.
    func testC2_endPlayAgainExitSavesOneActFinalInEitherCallbackOrder() {
        for coverFirst in [true, false] {
            let backend = O2RecordingBackend()
            let native = coordinator(backend)
            tick(native, 2_990)
            end(native)
            if coverFirst {
                native.clearEnded(); native.replayFromStart()
            } else {
                native.replayFromStart(); native.clearEnded()
            }
            XCTAssertFalse(native.didPlayToEnd)
            XCTAssertEqual(backend.trail, [n(2_990), p(2_990), f(3_000)], "one act final, no note (coverFirst=\(coverFirst))")
            tick(native, 120)
            native.stop()
            XCTAssertEqual(backend.trail, [n(2_990), p(2_990), f(3_000), n(120), p(120), n(120), f(120)] + stopsAt(120),
                           "coverFirst=\(coverFirst)")
        }
    }

    /// C3: Menu on the cover (back into the player), seek back, a tick lands, exit. Without a tick, the exit keeps
    /// the last sample (the base's 3 s sample): the end's position again.
    func testC3_endMenuDismissSeekBackExit() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        native.clearEnded()
        tick(native, 1_200)
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), f(3_000), n(1_200), p(1_200), n(1_200), f(1_200)] + stopsAt(1_200))

        let noTick = O2RecordingBackend()
        let quick = coordinator(noTick)
        tick(quick, 2_990)
        end(quick)
        quick.clearEnded()
        quick.stop()
        XCTAssertEqual(noTick.trail, [n(2_990), p(2_990), f(3_000), n(3_000), f(3_000)] + stopsAt(3_000), "no tick: the end's sample")
    }

    /// C4: Menu on the cover, then an immediate exit: two identical finals (the accepted shape), the act's without a note.
    func testC4_endMenuDismissImmediateExitSavesTwoIdenticalFinals() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        native.clearEnded()
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), f(3_000), n(3_000), f(3_000)] + stopsAt(3_000))
    }

    /// C5 (corrected, rev 2.1): a seek to the end between ticks. `stop()` writes `lastPositionSec` as it is, so the fake
    /// sees the refreshed RAW position (2999.9 s), not a snapped one; the repository normalizes the stored row
    /// (Kotlin `c5_aNearEndFinalIsStoredCompletedAtTheDuration`).
    func testC5_aSeekToTheEndBetweenTicksExitsAtTheRefreshedRawPosition() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 1_500)
        end(native, clock: 2_999.9)
        native.stop()
        XCTAssertEqual(backend.trail, [n(1_500), p(1_500), n(2_999.9), f(2_999.9)] + stopsAt(2_999.9))
    }

    /// C6: a second end after a consume sets the flag again, and its act sends one more final.
    func testC6_aSecondEndAfterAConsumeGivesASecondActFinal() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        native.clearEnded()
        tick(native, 2_000)
        tick(native, 2_995)
        end(native)
        native.clearEnded()
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), f(3_000), n(2_000), p(2_000), n(2_995), p(2_995), f(3_000),
                                       n(3_000), f(3_000)] + stopsAt(3_000))
    }

    /// C7: a playing tick below the end clears the flag (moved into `noteTick`): the later cover write sends nothing.
    func testC7_aPlayingTickBelowTheEndClearsTheFlag() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        tick(native, 1_200)
        XCTAssertFalse(native.didPlayToEnd, "the playing tick cleared it")
        native.clearEnded()
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), n(1_200), p(1_200), n(1_200), f(1_200)] + stopsAt(1_200), "no act final")
    }

    /// C8: the fallback's Native part saves a handoff (mpv's exit is the final); handed off, an act after an end saves
    /// nothing either.
    func testC8_theFallbackSavesAHandoffAndNoActFinal() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 300)
        native.markHandedOff()
        native.stop()
        XCTAssertEqual(backend.trail, [n(300), p(300), n(300), h(300)] + stopsAt(300), "the fallback's native part: no final")

        var mpv = MPVTrackingFlow()
        let mpvCalls = mpv.fileLoaded(durationSec: duration, isLive: false) + mpv.viewDidDisappear(livePositionSec: 700, ownerValid: true)
        XCTAssertEqual(saves(mpvCalls), [.final], "the whole viewing's one final is mpv's")
        XCTAssertEqual(starts(mpvCalls), 1)
        XCTAssertEqual(stops(mpvCalls), 1)

        let ended = O2RecordingBackend()
        let handed = coordinator(ended)
        tick(handed, 2_990)
        end(handed)
        handed.markHandedOff()
        handed.clearEnded()
        handed.stop()
        XCTAssertEqual(ended.trail, [n(2_990), p(2_990), n(3_000), h(3_000)] + stopsAt(3_000), "handed off: no act final")
    }

    /// C9: Back to Details: `stop()` runs from the screen's `onDisappear`; a cover binding written after it (or Play
    /// Again) saves nothing more.
    func testC9_theCoverWrittenAfterStopSavesNothing() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        native.stop()
        native.clearEnded()
        native.replayFromStart()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), n(3_000), f(3_000)] + stopsAt(3_000))
    }

    /// C10: no known duration: no save, no note; the Trakt and tracker stops still go.
    func testC10_noDurationSavesNothingAndStillStops() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        end(native, clock: nil)
        native.clearEnded()
        native.stop()
        XCTAssertEqual(backend.trail, [.traktStop(percent: 0), .tracker(.stop, percent: 0)])
    }

    /// C11 (the stated limit): a paused scrub back under Up Next's card leaves the flag set; the exit sends the
    /// partial and nothing at the end. With the cover's Menu after the scrub, the act final is at the partial too.
    func testC11_aPausedScrubUnderTheCardSendsOnlyThePartial() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        tick(native, 1_200, paused: true)
        XCTAssertTrue(native.didPlayToEnd, "a paused tick does not clear it")
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), n(1_200), p(1_200), n(1_200), f(1_200)] + stopsAt(1_200))

        let covered = O2RecordingBackend()
        let menu = coordinator(covered)
        tick(menu, 2_990)
        end(menu)
        tick(menu, 1_200, paused: true)
        menu.clearEnded()
        menu.stop()
        XCTAssertEqual(covered.trail, [n(2_990), p(2_990), n(1_200), p(1_200), f(1_200), n(1_200), f(1_200)] + stopsAt(1_200),
                       "the act final at the partial (beyond the end's slack)")
    }

    /// C12 (rev 2.1, coordinator ruling, reversible): the end with its clock unavailable after a stale tick, then Menu
    /// on the cover, then the exit: both writes at the stale sample. No full viewing is guessed from the end event.
    func testC12_anUnavailableEndClockKeepsTheStaleSampleForTheActAndTheExit() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 1_500)
        end(native, clock: nil)
        native.clearEnded()
        native.stop()
        XCTAssertEqual(backend.trail, [n(1_500), p(1_500), f(1_500), n(1_500), f(1_500)] + stopsAt(1_500))
    }

    /// C13 (rev 2.1, the tracker claim): after the end-clock refresh, the stop-time note, the Trakt stop and the tracker
    /// stop carry the refreshed end position, not the earlier sample; their sites and order are the base's.
    func testC13_afterTheRefreshTheStopNoteAndTheStopsCarryTheEndPosition() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 1_500)
        end(native, clock: 2_999.9)
        native.clearEnded()
        native.stop()
        XCTAssertEqual(backend.trail, [n(1_500), p(1_500), f(2_999.9), n(2_999.9), f(2_999.9)] + stopsAt(2_999.9),
                       "the act writes the refreshed position as it is (code r3 P2 1: no snap; Kotlin normalizes)")
        XCTAssertEqual(Array(backend.trail.suffix(2)),
                       [.traktStop(percent: Float(2_999.9 / duration * 100)), .tracker(.stop, percent: 2_999.9 / duration * 100)],
                       "the stops' payload: the refreshed position (about 99.997 %), not the tick's 50 %")
        XCTAssertNotEqual(n(2_999.9), n(1_500))
    }

    /// C14 (rev 2.1): an app-issued seek (chapter pick, skip) clears the flag: no act final.
    func testC14_anAppIssuedSeekClearsTheFlag() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        native.noteUserSeek(to: 600)
        XCTAssertFalse(native.didPlayToEnd)
        native.clearEnded()
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), n(3_000), f(3_000)] + stopsAt(3_000), "no act final")
    }

    /// C15 (rev 2.1): the owner gate refuses the act (the profile changed); the refused act still clears the flag, and
    /// the exit is attempted on its own: written once the owner is current again, nothing for the other profile.
    func testC15_anOwnerRefusalAtTheActStillLetsTheExitTryItsFinal() {
        let mine = PlaybackIdentity(accountKey: "user-fake-o2", profileId: 1)
        let other = PlaybackIdentity(accountKey: "user-fake-o2", profileId: 2)
        let saved = PlaybackIdentity.debugOverride
        defer { PlaybackIdentity.debugOverride = saved }
        for backToTheOwner in [true, false] {
            PlaybackIdentity.debugOverride = mine
            let backend = O2RecordingBackend()
            let native = coordinator(backend)
            tick(native, 2_990)
            end(native)
            PlaybackIdentity.debugOverride = other
            native.clearEnded()
            XCTAssertFalse(native.didPlayToEnd, "the refused act still cleared the flag")
            XCTAssertEqual(backend.trail, [n(2_990), p(2_990)], "nothing for the other profile at the act")
            if backToTheOwner { PlaybackIdentity.debugOverride = mine }
            native.stop()
            XCTAssertEqual(backend.trail, backToTheOwner ? [n(2_990), p(2_990), n(3_000), f(3_000)] + stopsAt(3_000) : [n(2_990), p(2_990)],
                           "backToTheOwner=\(backToTheOwner)")
        }
    }

    /// C16 (rev 2.1): two ends with no consume between them are one flag: one act final.
    func testC16_twoEndsWithNoConsumeBetweenGiveOneActFinal() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 2_990)
        end(native)
        end(native)
        native.clearEnded()
        native.clearEnded()
        native.replayFromStart()
        native.stop()
        XCTAssertEqual(backend.trail, [n(2_990), p(2_990), f(3_000), n(3_000), f(3_000)] + stopsAt(3_000))
    }

    /// C17 (code r3 P2 1): a paused scrub under Up Next's card to inside the old 60 s end slack (2950 s and exactly 2940 s
    /// of 3000 s), then the cover's Menu: the act final is the scrubbed partial as it is, never the end. Just outside the
    /// slack (2939 s) the same. The repository decides completion (Kotlin's threshold), not the act.
    func testC17_aPausedScrubUnderTheCardInsideTheEndSlackIsWrittenAsItIs() {
        for scrub in [2_950.0, 2_940, 2_939] {
            let backend = O2RecordingBackend()
            let native = coordinator(backend)
            tick(native, 2_990)
            end(native)
            tick(native, scrub, paused: true)
            XCTAssertTrue(native.didPlayToEnd, "a paused tick does not clear the flag (scrub=\(scrub))")
            native.clearEnded()
            native.stop()
            XCTAssertEqual(backend.trail, [n(2_990), p(2_990), n(scrub), p(scrub), f(scrub), n(scrub), f(scrub)] + stopsAt(scrub),
                           "the act final at the scrub, not snapped to the end (scrub=\(scrub))")
        }
    }

    /// C18 (code r3 P2 1): the end's clock unavailable, the last sample inside the old 60 s slack (2950 s, 2940 s) or
    /// just outside it (2939 s), then the cover's Menu and the exit: both writes at the last sample as it is.
    func testC18_anUnavailableEndClockWithTheLastSampleInsideTheSlackIsWrittenAsItIs() {
        for sample in [2_950.0, 2_940, 2_939] {
            let backend = O2RecordingBackend()
            let native = coordinator(backend)
            tick(native, sample)
            end(native, clock: nil)
            native.clearEnded()
            native.stop()
            XCTAssertEqual(backend.trail, [n(sample), p(sample), f(sample), n(sample), f(sample)] + stopsAt(sample),
                           "the act final at the last sample, not snapped to the end (sample=\(sample))")
        }
    }

    func testNativeMidPlayExitSavesOneNotedFinal() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        tick(native, 1_500, paused: true)
        native.stop()
        XCTAssertEqual(backend.trail, [n(1_500), p(1_500), n(1_500), f(1_500)] + stopsAt(1_500))
    }

    /// Two-sided lint over the Native sites of the lifecycle audit (rev 2.1): the tick saves `periodic` with its note,
    /// the end saves nothing, the act after it (`consumeEnd`, from Play Again and the cover's binding) writes with no
    /// note, and `stop()` runs `closeRecording`, the only place that saves a final with its note and sends the stops.
    /// Exact counts over unwrapped slices: a renamed or missing site fails.
    func testEveryNativeLifecycleSiteSavesThroughItsOneCall() throws {
        let screen = try O2Source.text("Screens/NativePlayerScreen.swift")
        let fallback = try XCTUnwrap(screen.range(of: "onFallback(coordinator.lastPositionSec"), "the fallback call")
        let mark = try XCTUnwrap(screen.range(of: "coordinator.markHandedOff()"), "the screen marks the hand-off")
        XCTAssertLessThan(mark.lowerBound, fallback.lowerBound, "n10: marked before onFallback, so the stop is a handoff")
        XCTAssertEqual(O2Source.count("coordinator.markHandedOff()", in: screen), 1)
        XCTAssertEqual(O2Source.count("onReplay: { coordinator.replayFromStart() }", in: screen), 1, "n6: Play Again")
        XCTAssertEqual(O2Source.count("coordinator.clearEnded(); coordinator.noteReappeared()", in: screen), 1,
                       "the cover's binding: Menu on the cover and its own dismiss")
        XCTAssertEqual(O2Source.count("coordinator.clearEnded()", in: screen), 1)
        let disappear = try XCTUnwrap(screen.range(of: "        .onDisappear {\n            pauseCardTask?.cancel()"),
                                      "the screen's exit")
        let close = try XCTUnwrap(screen.range(of: "\n        }\n", range: disappear.upperBound..<screen.endIndex))
        let exit = screen[disappear.lowerBound..<close.upperBound]
        XCTAssertEqual(O2Source.count("coordinator.stop()", in: String(exit)), 1, "n7-n12, n14: every exit is stop()")
        XCTAssertEqual(O2Source.count("coordinator.stop()", in: screen), 1)

        let coordinator = try O2Source.text("Screens/NativePlaybackCoordinator.swift")
        XCTAssertEqual(O2Source.count("trackingFlow", in: coordinator), 0, "no flow type beside the end flag (rev 2 section 3.2)")
        XCTAssertEqual(O2Source.count("func markHandedOff() { handedOff = true }", in: coordinator), 1, "n10")
        // stop(): the recorder half, once, with the hand-off mark.
        let stop = try O2Source.body(of: "func stop()", in: coordinator)
        XCTAssertEqual(O2Source.count("Self.closeRecording(recorder, handedOff: handedOff,", in: String(stop)), 1)
        XCTAssertEqual(O2Source.count("Self.closeRecording(", in: coordinator), 1, "stop()'s only")
        let recording = try O2Source.body(of: "static func closeRecording(", in: coordinator)
        for needle in ["recorder.record(", "recorder.stopTrakt(", "recorder.stopTrackers(", ".stop(handedOff: handedOff)"] {
            XCTAssertEqual(O2Source.count(needle, in: String(recording)), 1, "closeRecording makes \(needle) once")
        }
        let save = try XCTUnwrap(recording.range(of: "recorder.record("))
        let traktStop = try XCTUnwrap(recording.range(of: "recorder.stopTrakt("))
        let trackerStop = try XCTUnwrap(recording.range(of: "recorder.stopTrackers("))
        XCTAssertLessThan(save.lowerBound, traktStop.lowerBound, "the save, then the Trakt stop")
        XCTAssertLessThan(traktStop.lowerBound, trackerStop.lowerBound, "then the tracker stop")
        // Outside closeRecording: the tick's noted save and the act's note-free write, and no stop.
        let outside = coordinator.replacingOccurrences(of: String(recording), with: "")
        XCTAssertEqual(O2Source.count("recorder.record(", in: outside), 1, "one direct noted save: the tick")
        XCTAssertEqual(O2Source.count("recorder.write(", in: outside), 1, "one note-free write: the act after an end")
        XCTAssertEqual(O2Source.count("recorder.write(", in: coordinator), 1)
        XCTAssertEqual(O2Source.count("recorder.stopTrakt(", in: outside), 0, "a Trakt stop outside closeRecording")
        XCTAssertEqual(O2Source.count("recorder.stopTrackers(", in: outside), 0, "a tracker stop outside closeRecording")
        // n2: the tick, its periodic save and (rev 2 section 9.4) the flag clear, inside the test seam.
        let observe = try O2Source.body(of: "private func observePlayback(player: AVPlayer, item: AVPlayerItem", in: coordinator)
        XCTAssertEqual(O2Source.count("self.noteTick(positionSec: pos, durationSec: dur, paused: paused)", in: String(observe)), 1)
        XCTAssertEqual(O2Source.count("didPlayToEnd = false", in: String(observe)), 0, "the clear moved into noteTick")
        let tick = try O2Source.body(of: "func noteTick(positionSec: Double, durationSec: Double, paused: Bool)", in: coordinator)
        XCTAssertEqual(O2Source.count("recorder.record(", in: String(tick)), 1)
        XCTAssertEqual(O2Source.count("kind: .periodic", in: String(tick)), 1)
        XCTAssertEqual(O2Source.count("if didPlayToEnd, positionSec < durationSec - 2, !paused { didPlayToEnd = false }",
                                      in: String(tick)), 1, "a playing tick below the end clears the flag")
        // n3: the end observer refreshes the clock, then the end sets the flag; no save, no note, no consume.
        let endObserver = try O2Source.body(of: "private func installEndObserver(for item: AVPlayerItem)", in: coordinator)
        let refresh = try XCTUnwrap(endObserver.range(of:
            "self.refreshEndClock(currentSec: item.currentTime().seconds, durationSec: item.duration.seconds)"), "the clock refresh")
        let ended = try XCTUnwrap(endObserver.range(of: "self.itemPlayedToEnd()"), "the end")
        XCTAssertLessThan(refresh.lowerBound, ended.lowerBound)
        XCTAssertEqual(O2Source.count("self.refreshEndClock(", in: coordinator), 1, "the observer's only")
        let endBody = try O2Source.body(of: "func itemPlayedToEnd()", in: coordinator)
        XCTAssertEqual(O2Source.count("recorder.", in: String(endBody)), 0, "the end saves and notes nothing")
        XCTAssertEqual(O2Source.count("consumeEnd", in: String(endBody)), 0)
        XCTAssertEqual(O2Source.count("didPlayToEnd = true", in: String(endBody)), 1)
        XCTAssertEqual(O2Source.count(#"print("[NativePlayer] item played to end")"#, in: String(endBody)), 1, "the log line, as at the base")
        XCTAssertEqual(O2Source.count(#"print("[NativePlayer] item played to end")"#, in: coordinator), 1)
        // n6 and the cover: one consume, which reads and clears the flag before it writes.
        XCTAssertEqual(O2Source.count("consumeEnd()", in: coordinator), 3, "the declaration, Play Again, the cover's binding")
        let consume = try O2Source.body(of: "private func consumeEnd()", in: coordinator)
        let readFlag = try XCTUnwrap(consume.range(of: "guard didPlayToEnd else { return }"))
        let clearFlag = try XCTUnwrap(consume.range(of: "didPlayToEnd = false"))
        let gates = try XCTUnwrap(consume.range(of: "guard !stopped, !handedOff,"))
        let write = try XCTUnwrap(consume.range(of: "recorder.write("))
        XCTAssertLessThan(readFlag.lowerBound, clearFlag.lowerBound)
        XCTAssertLessThan(clearFlag.lowerBound, gates.lowerBound, "cleared before any gate, so a refused act still consumes")
        XCTAssertLessThan(gates.lowerBound, write.lowerBound)
        XCTAssertEqual(O2Source.count("event: .ended", in: String(consume)), 1)
        XCTAssertEqual(O2Source.count("recorder.write(positionSec: lastPositionSec,", in: String(consume)), 1,
                       "the act writes the last position as it is (code r3 P2 1)")
        XCTAssertEqual(O2Source.count("AetherFailurePlan.endPosition(", in: coordinator), 0, "no end snap anywhere on Native")
        let replay = try O2Source.body(of: "func replayFromStart()", in: coordinator)
        let replayConsume = try XCTUnwrap(replay.range(of: "consumeEnd()"), "Play Again consumes")
        let guardPlayer = try XCTUnwrap(replay.range(of: "guard let player"))
        let seek = try XCTUnwrap(replay.range(of: "noteUserSeek(to: 0)"))
        XCTAssertLessThan(replayConsume.lowerBound, guardPlayer.lowerBound, "first, before the player guard")
        XCTAssertLessThan(replayConsume.lowerBound, seek.lowerBound, "before the seek clears the flag")
        XCTAssertEqual(O2Source.count("didPlayToEnd = false", in: String(replay)), 0)
        let clearEnded = try O2Source.body(of: "func clearEnded()", in: coordinator)
        XCTAssertEqual(O2Source.count("consumeEnd()", in: String(clearEnded)), 1, "the cover's binding consumes")
        XCTAssertEqual(O2Source.count("didPlayToEnd = false", in: String(clearEnded)), 0)
        XCTAssertEqual(O2Source.count("kind: .", in: coordinator), 1, "one literal kind: the tick's periodic")
        XCTAssertEqual(O2Source.count("flush: true", in: coordinator), 0, "no flush flag left (A2: the kind replaces it)")
    }

    /// Rev 2 section 3.1: `write` is `record`'s save half with no Trakt note; it keeps every gate (the snapshot's live
    /// and duration gate, the context's owner, the identity). `record` notes, then writes.
    func testTheRecordersWriteMakesNoNoteAndKeepsEveryGate() throws {
        let backend = O2RecordingBackend()
        let recorder = PlaybackProgressRecorder(context: O2Fixture.context(owner: O2Fixture.owner()), owner: nil, backend: backend)
        recorder.startTrakt(positionSec: 0, durationSec: duration)
        backend.finishBuild()
        backend.trail.removeAll()
        recorder.write(positionSec: 600, durationSec: duration, isPaused: true, speed: 1, kind: .final, isLive: false)
        XCTAssertEqual(backend.trail, [f(600)], "no note")
        recorder.record(positionSec: 700, durationSec: duration, isPaused: false, speed: 1, kind: .periodic, isLive: false)
        XCTAssertEqual(backend.trail, [f(600), n(700), p(700)], "record notes, then writes")
        recorder.write(positionSec: 800, durationSec: duration, isPaused: true, speed: 1, kind: .final, isLive: true)
        recorder.write(positionSec: 800, durationSec: 0, isPaused: true, speed: 1, kind: .final, isLive: false)
        XCTAssertEqual(backend.trail, [f(600), n(700), p(700)], "a live stream or no duration writes nothing")

        let unowned = O2RecordingBackend()
        PlaybackProgressRecorder(context: O2Fixture.context(owner: nil), owner: nil, backend: unowned)
            .write(positionSec: 600, durationSec: duration, isPaused: true, speed: 1, kind: .final, isLive: false)
        XCTAssertEqual(unowned.trail, [], "an unowned viewing writes nothing (A1)")

        final class Current { var identity = PlaybackIdentity(accountKey: "user-fake-o2", profileId: 1) }
        let current = Current()
        let gated = O2RecordingBackend()
        let guarded = PlaybackProgressRecorder(context: O2Fixture.context(owner: O2Fixture.owner()), owner: current.identity,
                                               identity: { current.identity }, backend: gated)
        current.identity = PlaybackIdentity(accountKey: "user-fake-o2", profileId: 2)
        guarded.write(positionSec: 600, durationSec: duration, isPaused: true, speed: 1, kind: .final, isLive: false)
        XCTAssertEqual(gated.trail, [], "the identity gate refuses the write for another profile")

        let source = try O2Source.text("Screens/PlaybackProgressRecorder.swift")
        let record = try O2Source.body(of: "func record(positionSec: Double, durationSec: Double, isPaused: Bool, speed: Double, kind: PlaybackSaveKind, isLive: Bool) {",
                                       in: source)
        let note = try XCTUnwrap(record.range(of: "backend.noteSessionProgress("))
        let call = try XCTUnwrap(record.range(of: "write(positionSec: positionSec, durationSec: durationSec, isPaused: isPaused, speed: speed,"))
        XCTAssertLessThan(note.lowerBound, call.lowerBound, "record: the note, then its write")
        XCTAssertEqual(O2Source.count("backend.writeProgress(", in: String(record)), 0, "record writes only through write")
        XCTAssertEqual(O2Source.count("func write(", in: source), 1)
    }

    // MARK: T-A15 (Swift half), inverted by O2 B1a's T-B20 and B1b's tracker half (IK = A)

    func testAnUnownedViewingWritesNoProgressAndMakesNoTraktCall() {
        let backend = O2RecordingBackend()
        let recorder = PlaybackProgressRecorder(context: O2Fixture.context(owner: nil), owner: nil, backend: backend)

        recorder.startTrakt(positionSec: 60, durationSec: duration)
        backend.finishBuild()
        recorder.startTrackers(positionSec: 60, durationSec: duration)
        for kind in PlaybackSaveKind.allCases {
            recorder.record(positionSec: 600, durationSec: duration, isPaused: false, speed: 1, kind: kind, isLive: false)
        }
        recorder.stopTrakt(positionSec: 900, durationSec: duration, isLive: false)
        recorder.stopTrackers(positionSec: 900, durationSec: duration, isLive: false)

        XCTAssertEqual(backend.writes, [], "an unowned viewing wrote progress")
        XCTAssertEqual(backend.startProfiles, [], "T-B20: no Trakt start for an unowned viewing")
        XCTAssertEqual(backend.stopProfiles, [], "T-B20: no Trakt stop for an unowned viewing")
        XCTAssertFalse(backend.trail.contains { if case .note = $0 { return true }; return false }, "no Trakt note")
        // O2 B1b (B12, IK = A): Simkl and MDBList now refuse an unowned viewing too (B17's row closed).
        XCTAssertEqual(backend.trackerDispatches.count, 0, "T-B20: no tracker start or stop for an unowned viewing")
    }

    func testAnOwnedViewingsTraktCallsCarryItsOwner() {
        let backend = O2RecordingBackend()
        let owner = O2Fixture.owner(slot: 3)
        let recorder = PlaybackProgressRecorder(context: O2Fixture.context(owner: owner), owner: nil, backend: backend)
        recorder.startTrakt(positionSec: 60, durationSec: duration)
        backend.finishBuild()
        recorder.stopTrakt(positionSec: 900, durationSec: duration, isLive: false)
        XCTAssertEqual(backend.startProfiles, [3], "the owner's slot, not ActiveProfileProvider's")
        XCTAssertEqual(backend.stopProfiles, [3])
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
