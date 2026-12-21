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

    /// Every save the calls make, the save-only end of file (HW) included.
    private func saves(_ calls: [MPVTrackingFlow.Call]) -> [PlaybackSaveKind] {
        calls.compactMap {
            switch $0 {
            case .save(let kind, _), .saveOnly(let kind, _): return kind
            default: return nil
            }
        }
    }
    private func notes(_ calls: [MPVTrackingFlow.Call]) -> Int {
        calls.filter { if case .note = $0 { return true } else { return false } }.count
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

    // MARK: mpv HW (audit H3): the end of file under the Up Next card

    /// The flow's states for the end of file, as the events reach them.
    private enum MPVState: CaseIterable {
        case playing, endSaved, done, replaced, endSavedThenReplaced, discard
    }

    private func mpvFlow(_ state: MPVState) -> MPVTrackingFlow {
        var flow = MPVTrackingFlow()
        _ = flow.fileLoaded(durationSec: duration, isLive: false)
        switch state {
        case .playing: break
        case .endSaved:
            XCTAssertEqual(flow.endOfFile(livePositionSec: 2_990, durationSec: duration, isLive: false, underCard: true).count, 1)
        case .done: _ = flow.viewDidDisappear(livePositionSec: 1_000, ownerValid: true)
        case .replaced: flow.prepare(.replaced(positionSec: 120))
        case .endSavedThenReplaced:
            _ = flow.endOfFile(livePositionSec: 2_990, durationSec: duration, isLive: false, underCard: true)
            flow.prepare(.replaced(positionSec: 120))
        case .discard: flow.prepare(.discard)
        }
        XCTAssertEqual(flow.endSaved, state == .endSaved || state == .endSavedThenReplaced, "fixture \(state)")
        return flow
    }

    /// Exhaustive: the end of file (under the card or not), the teardown, `deinit` and a reappearance in every state.
    func testTheMPVEndOfFileTableEveryEventInEveryState() {
        for state in MPVState.allCases {
            for underCard in [true, false] {
                var end = mpvFlow(state)
                let saved = end.endOfFile(livePositionSec: 2_990, durationSec: duration, isLive: false, underCard: underCard)
                XCTAssertEqual(saved, underCard && state == .playing ? [.saveOnly(kind: .final, atSec: duration)] : [],
                               "end, card=\(underCard), \(state): a save-only final at the end (snapped), once, only under the card")
                XCTAssertEqual(end.endSaved, (underCard && state == .playing) || state == .endSaved || state == .endSavedThenReplaced,
                               "end, card=\(underCard), \(state)")
            }

            var exit = mpvFlow(state)
            let teardown: [MPVTrackingFlow.Call]
            switch state {
            case .playing: teardown = [.save(kind: .final, atSec: 2_995), .stop(atSec: 2_995)]
            case .endSaved: teardown = [.note(atSec: 2_995), .stop(atSec: 2_995)]   // no second final; note and stop as before
            case .done, .discard: teardown = []
            case .replaced, .endSavedThenReplaced: teardown = [.save(kind: .replaced, atSec: 120), .stop(atSec: 120)]
            }
            XCTAssertEqual(exit.viewDidDisappear(livePositionSec: 2_995, ownerValid: true), teardown, "disappear, \(state)")
            XCTAssertEqual(exit.endOfFile(livePositionSec: 2_990, durationSec: duration, isLive: false, underCard: true), [],
                           "an end after the teardown, \(state): the session is done")

            var backstop = mpvFlow(state)
            XCTAssertEqual(backstop.deinitialize(livePositionSec: 2_995, ownerValid: true),
                           state == .done || state == .discard ? [] : [.stop(atSec: state == .replaced || state == .endSavedThenReplaced ? 120 : 2_995)],
                           "deinit, \(state): the stop half only")

            var again = mpvFlow(state)
            _ = again.viewDidDisappear(livePositionSec: 2_995, ownerValid: true)
            _ = again.reappear()
            XCTAssertFalse(again.endSaved, "reappear, \(state): re-armed")
            XCTAssertEqual(again.endOfFile(livePositionSec: 2_990, durationSec: duration, isLive: false, underCard: true),
                           state == .playing || state == .endSaved || state == .done ? [.saveOnly(kind: .final, atSec: duration)] : [],
                           "the replay's end, \(state): its own final (never after a replacement or a discard)")
        }
    }

    func testMPVEndUnderTheCardThenTheViewersActionSavesOneFinalAndSendsTheStopOnce() {
        var flow = MPVTrackingFlow()
        var calls = flow.fileLoaded(durationSec: duration, isLive: false)
        calls += flow.endOfFile(livePositionSec: 2_998, durationSec: duration, isLive: false, underCard: true)   // Still watching?
        XCTAssertEqual(calls, [.start, .saveOnly(kind: .final, atSec: duration)], "saved before any action; no tracker call")
        calls += flow.endOfFile(livePositionSec: 2_998, durationSec: duration, isLive: false, underCard: true)   // a second edge
        calls += flow.viewDidDisappear(livePositionSec: 2_998, ownerValid: true)   // Play Next, Menu (then the cover) or exit
        calls += flow.deinitialize(livePositionSec: 2_998, ownerValid: true)
        XCTAssertEqual(saves(calls), [.final], "one final for the end")
        XCTAssertEqual(stops(calls), 1, "the later action's Trakt stop, once")
        XCTAssertEqual(notes(calls), 1, "its note, as at the tip")
        XCTAssertEqual(calls.last, .stop(atSec: 2_998))
    }

    func testMPVEndUnderTheCardThenPlayAgainThenExitSavesTwoFinals() {
        var flow = MPVTrackingFlow()
        var calls = flow.fileLoaded(durationSec: duration, isLive: false)
        calls += flow.endOfFile(livePositionSec: 2_998, durationSec: duration, isLive: false, underCard: true)
        calls += flow.viewDidDisappear(livePositionSec: 2_998, ownerValid: true)   // card dismissed, the cover up
        calls += flow.reappear()                                                   // Play Again
        calls += flow.viewDidDisappear(livePositionSec: 120, ownerValid: true)     // Menu out of the replay
        XCTAssertEqual(calls.filter { if case .start = $0 { return false }; if case .note = $0 { return false }; return true },
                       [.saveOnly(kind: .final, atSec: duration), .stop(atSec: 2_998),
                        .save(kind: .final, atSec: 120), .stop(atSec: 120)])
        XCTAssertEqual(starts(calls), 2)

        var ended = MPVTrackingFlow()
        var replayEnd = ended.fileLoaded(durationSec: duration, isLive: false)
        replayEnd += ended.endOfFile(livePositionSec: 2_998, durationSec: duration, isLive: false, underCard: true)
        replayEnd += ended.viewDidDisappear(livePositionSec: 2_998, ownerValid: true)
        replayEnd += ended.reappear()
        replayEnd += ended.endOfFile(livePositionSec: 2_999, durationSec: duration, isLive: false, underCard: true)
        replayEnd += ended.viewDidDisappear(livePositionSec: 2_999, ownerValid: true)
        XCTAssertEqual(saves(replayEnd), [.final, .final], "the replay's own end saves its own final")
        XCTAssertEqual(stops(replayEnd), 2)
    }

    func testMPVEndWithTheCoverShownIsUnchangedOneFinalFromTheCover() {
        var flow = MPVTrackingFlow()
        var calls = flow.fileLoaded(durationSec: duration, isLive: false)
        calls += flow.endOfFile(livePositionSec: 2_998, durationSec: duration, isLive: false, underCard: false)
        XCTAssertEqual(calls, [.start], "no card: the end saves nothing, the cover will")
        calls += flow.viewDidDisappear(livePositionSec: 2_998, ownerValid: true)   // the cover goes up
        calls += flow.deinitialize(livePositionSec: 2_998, ownerValid: true)       // Exit on the cover
        XCTAssertEqual(calls, [.start, .save(kind: .final, atSec: 2_998), .stop(atSec: 2_998)])
    }

    func testMPVEndUnderTheCardOfALiveOrUnknownDurationStreamSavesNothing() {
        var live = MPVTrackingFlow()
        _ = live.fileLoaded(durationSec: duration, isLive: true)
        XCTAssertEqual(live.endOfFile(livePositionSec: 2_998, durationSec: duration, isLive: true, underCard: true), [])
        XCTAssertFalse(live.endSaved)
        var unknown = MPVTrackingFlow()
        _ = unknown.fileLoaded(durationSec: 0, isLive: false)
        XCTAssertEqual(unknown.endOfFile(livePositionSec: 60, durationSec: 0, isLive: false, underCard: true), [])
        XCTAssertFalse(unknown.endSaved)
        XCTAssertEqual(saves(unknown.viewDidDisappear(livePositionSec: 60, ownerValid: true)), [])
    }

    /// HY (accepted limit, audit H5): Native or Aether hands the viewing to mpv (its save a `handoff`), or a return
    /// replaces the controller (`replaced`), and the receiving mpv never loads (the failure alert, then close). It has
    /// no duration, so its teardown saves nothing: the viewing's last save is one that never sends. Accepted: the
    /// position stays on this TV, and the next viewing's final sends it.
    func testHY_aReceivingMPVThatNeverLoadedSavesNothingAtItsTeardown() {
        var native = NativeTrackingFlow()
        native.handOff()
        XCTAssertEqual(native.stopped(positionSec: 700, durationSec: duration)?.kind, .handoff, "the sender's save does not send")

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
                       "saveProgress(kind: kind, atSec: atSec, notesTrakt: false)",
                       "stopTraktScrobble(atSec: atSec)", "case .start: start()"] {
            XCTAssertEqual(O2Source.count(needle, in: String(runBody)), 1, "run executes \(needle)")
        }
        // Each flow event, once, through run.
        for event in ["run(trackingFlow.fileLoaded(", "run(trackingFlow.reappear()", "run(teardown)",
                      "run(trackingFlow.deinitialize(", "run(trackingFlow.endOfFile("] {
            XCTAssertEqual(O2Source.count(event, in: mpv), 1, "the controller runs \(event)")
        }
        XCTAssertEqual(O2Source.count("let teardown = trackingFlow.viewDidDisappear(", in: mpv), 1)
        XCTAssertEqual(O2Source.count("teardownStop", in: mpv), 0, "the raw latch is driven outside the flow")
        XCTAssertEqual(O2Source.count("MPVTeardownStop()", in: mpv), 0, "a second latch beside the flow")

        let outside = mpv.replacingOccurrences(of: String(runBody), with: "")
        XCTAssertEqual(O2Source.count("saveProgress(", in: outside), 2, "the declaration and the poll's periodic save only")
        XCTAssertEqual(O2Source.count("saveProgress(kind: .periodic)", in: outside), 1, "the poll's save is periodic")
        // HW: the Trakt note is skipped by run's save-only call alone, and only that call.
        XCTAssertEqual(O2Source.count("notesTrakt", in: outside), 2, "the parameter and its gate on the note")
        XCTAssertEqual(O2Source.count("if notesTrakt, let item = traktScrobbleItem {", in: mpv), 1)
        XCTAssertEqual(O2Source.count("notesTrakt: false", in: mpv), 1, "run's save-only call")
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
    /// is: the file's load (m1), the poll (m2, the one direct periodic save; m3, the end of file, HW), every disappearance (m6, m9 to m12,
    /// m15, m18), a reappearance (m7, m8), the replacement and the discard (m15, m16) and `deinit` (m19). Exact
    /// counts over unwrapped slices: a renamed or missing site fails.
    func testEveryMPVLifecycleSiteForwardsToTheFlow() throws {
        let mpv = try O2Source.text("Screens/MPVPlayerView.swift")
        let sites: [(signature: String, needles: [String])] = [
            ("private func onFileLoaded()", ["run(trackingFlow.fileLoaded(durationSec: state.durationSec, isLive: holdsLiveResume)"]),
            ("private func refreshState()", ["saveProgress(kind: .periodic)",
                                              "run(trackingFlow.endOfFile(livePositionSec: reportedOrClockSec, durationSec: state.durationSec,",
                                              "isLive: holdsLiveResume, underCard: state.upNextVisible?() == true))"]),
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
        // HW (m3): the end of file's rising edge forwards it, after `isEnded` is set (not on an early end or a live reconnect).
        let poll = String(try O2Source.body(of: "private func refreshState()", in: mpv))
        let isEnded = try XCTUnwrap(poll.range(of: "                state.isEnded = snap.eof\n                // O2 HW:"), "the end edge")
        let endRun = try XCTUnwrap(poll.range(of: "if snap.eof {\n                    run(trackingFlow.endOfFile("), "forwarded on the rising edge")
        XCTAssertLessThan(isEnded.lowerBound, endRun.lowerBound)
        XCTAssertEqual(O2Source.count("run(trackingFlow.", in: mpv), 4, "the load, a reappearance, deinit, the end of file")
        XCTAssertEqual(O2Source.count("run(", in: mpv), 6, "run's declaration, the four flow runs and the teardown's")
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

    /// Code r2 P2 1: the end's position comes from the ended item's own clock, not the last 3 s tick; the refresh
    /// itself saves nothing and sends nothing. An unavailable clock keeps the last sample (the stated policy).
    func testNativeEndClockReplacesTheLastTickAndAnUnavailableClockKeepsTheSample() {
        let backend = O2RecordingBackend()
        let native = coordinator(backend)
        native.noteTick(positionSec: 1_000, durationSec: duration, paused: false)
        let writesAfterTick = backend.writes
        native.refreshEndClock(currentSec: 2_999, durationSec: duration)
        XCTAssertEqual(native.lastPositionSec, 2_999, "a seek to the end between ticks: the item's own time")
        XCTAssertEqual(backend.writes, writesAfterTick, "the refresh saves nothing")
        XCTAssertEqual(backend.stopProfiles.count, 0, "the refresh sends no Trakt stop")
        XCTAssertEqual(backend.trackerDispatches.map(\.0), [.start], "and no tracker call")
        for (current, total) in [(Double.nan, duration), (2_500, Double.nan), (.infinity, duration), (2_500, 0)] {
            native.refreshEndClock(currentSec: current, durationSec: total)
            XCTAssertEqual(native.lastPositionSec, 2_999, "unavailable clock (\(current), \(total)): the last sample is kept")
        }
        XCTAssertEqual(native.durationSec, duration, "the duration is kept too")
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
