import XCTest
import SharedCore
@testable import NuvioTV

/// O2 B1b (docs/batch-open-reports-brief-o2-b1b.md items 5 and 6, section 5):
/// - T-B20's twin: `TrackerScrobbleSession` keeps the viewing's owner and dispatches with it; an unowned
///   viewing opens no tracker targets and dispatches nothing (B12, IK = A).
/// - T-B29 (f): the external hand-off in StreamPickerView passes the hand-off context's `owner` to
///   `prepare`, and builds the playback session from that same context. The capture count is
///   `PlaybackOwnerCarrierTests.testTheOwnerIsCapturedOnlyAtTheCreationSites`, unchanged.
@MainActor
final class O2B1bTrackerSessionTests: XCTestCase {

    @MainActor
    final class Backend: PlaybackRecorderBackend {
        final class Targets: TrackerScrobbleTargets {}

        var opens = 0
        var dispatches: [(action: TrackerScrobbleDispatch, slot: Int32)] = []
        /// D3: hold the completions instead of calling them at once.
        var holds = false
        private var held: [@MainActor () -> Void] = []
        func completeNext() { guard !held.isEmpty else { return }; held.removeFirst()() }

        func noteSessionProgress(owner: PlaybackOwner, item: TraktItemBox, percent: Float) {}
        func writeProgress(context: PlaybackContext, snapshot: PlayerPlaybackSnapshot, kind: PlaybackSaveKind) {}
        func buildTraktItem(context: PlaybackContext, completion: @escaping @MainActor (TraktItemBox?) -> Void) {}
        func scrobbleStart(owner: PlaybackOwner, item: TraktItemBox, percent: Float) {}
        func scrobbleStop(owner: PlaybackOwner, item: TraktItemBox, percent: Float) {}
        func openTrackerTargets(context: PlaybackContext) -> TrackerScrobbleTargets? {
            opens += 1
            return Targets()
        }
        func dispatchTracker(_ action: TrackerScrobbleDispatch, targets: TrackerScrobbleTargets, owner: PlaybackOwner,
                             percent: Double, completion: (@MainActor () -> Void)?) {
            dispatches.append((action, owner.ref.slot))
            if holds, let completion { held.append(completion) } else { completion?() }
        }
    }

    func testTheSessionDispatchesWithTheViewingsOwner() {
        let backend = Backend()
        let session = TrackerScrobbleSession(context: O2Fixture.context(owner: O2Fixture.owner(slot: 3)), backend: backend)
        session.start(positionSec: 600, durationSec: 3600)
        session.stop(positionSec: 620, durationSec: 3600, isLive: false)
        XCTAssertEqual(backend.dispatches.map(\.action), [.start, .stop])
        XCTAssertEqual(backend.dispatches.map(\.slot), [3, 3], "the viewing's owner, not the active profile")
    }

    /// D3: built the way the mpv controller builds it (a creation owner), the session keeps itself alive
    /// until its start completes, sends the deferred stop with the viewing's owner, then is freed.
    func testAReleasedSessionSendsItsDeferredStopAndIsFreedAfterTheStart() {
        let backend = Backend()
        backend.holds = true
        let creationOwner = PlaybackIdentity(accountKey: "user-1", profileId: 3)
        weak var released: TrackerScrobbleSession?
        do {
            let session = TrackerScrobbleSession(context: O2Fixture.context(owner: O2Fixture.owner(slot: 3)),
                                                 owner: creationOwner, identity: { creationOwner }, backend: backend)
            released = session
            session.start(positionSec: 600, durationSec: 3600)
            session.stop(positionSec: 620, durationSec: 3600, isLive: false)
        }
        XCTAssertNotNil(released, "the in-flight start keeps the session")
        XCTAssertEqual(backend.dispatches.map(\.action), [.start])
        backend.completeNext()
        XCTAssertEqual(backend.dispatches.map(\.action), [.start, .stop])
        XCTAssertEqual(backend.dispatches.map(\.slot), [3, 3])
        backend.completeNext()
        XCTAssertNil(released, "freed once the start and the stop completed")
    }

    func testAnUnownedViewingOpensNoTargetsAndDispatchesNothing() {
        let backend = Backend()
        let session = TrackerScrobbleSession(context: O2Fixture.context(owner: nil), backend: backend)
        session.start(positionSec: 600, durationSec: 3600)
        session.stop(positionSec: 620, durationSec: 3600, isLive: false)
        XCTAssertEqual(backend.opens, 0, "no tracker targets are opened for an unowned viewing")
        XCTAssertTrue(backend.dispatches.isEmpty)
    }

    func testTheUnownedSkipLineMatchesTheTraktSites() {
        XCTAssertEqual(TrackerScrobbleSession.unownedSkipLine, "[WatchState] tracker skipped reason=unowned provider=others")
    }

    func testTheExternalHandOffPassesTheContextsOwner() throws {
        let picker = try O2Source.text("Screens/StreamPickerView.swift")
        XCTAssertEqual(O2Source.count("ExternalPlaybackReturn.shared.prepare(", in: picker), 1)
        let start = try XCTUnwrap(picker.range(of: "ExternalPlaybackReturn.shared.prepare("))
        let call = try XCTUnwrap(picker[start.lowerBound...].range(of: "owner: handoff.owner"),
                                 "prepare is not passed the hand-off context's owner")
        let text = picker[start.lowerBound..<call.upperBound]
        XCTAssertTrue(text.contains("playbackSession(\n                    for: handoff") || text.contains("playbackSession(for: handoff"),
                      "the playback session is not built from the same hand-off context")
        XCTAssertFalse(text.contains("PlaybackOwner.capture("), "no capture at the hand-off")
        XCTAssertLessThan(text.count, 600, "owner: handoff.owner belongs to this prepare call")
    }
}
