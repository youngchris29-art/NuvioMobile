import XCTest
import SharedCore
@testable import NuvioTV

/// O1s S-T7: the watched index is emptied at the session end, seeded from the shared frame at the
/// start (O1b D8: the frame's watched part, no longer the repository's flows), and drops a delivery
/// armed under an earlier session.
@MainActor
final class WatchedBadgeIndexSessionTests: XCTestCase {
    private typealias Fx = CurrentProfileContextTests

    private func key(_ id: String) -> String { Fx.watchedKey("movie", id) }

    /// A view of `profile`'s rows whose watched part marks the movies `ids` (none: an empty watched
    /// part, as the owner's interim view inside an install).
    private func view(of profile: NuvioProfile, seq: Int64, marks ids: [String]) -> WatchView {
        let base = Fx.view(of: profile, seq: seq)
        let watched = WatchedUiState(items: [], watchedKeys: Set(ids.map(key)), isLoaded: !ids.isEmpty,
                                     hasLoadedRemoteItems: !ids.isEmpty, fullyWatchedSeriesKeys: [])
        return WatchView(ref: base.ref, seq: seq, progress: base.progress, baseMode: false, watched: watched)
    }

    private func state(_ active: NuvioProfile) -> ProfileState { Fx.state(active: active, rows: [Fx.a, Fx.b]) }

    private func session(_ profile: NuvioProfile, owning index: WatchedBadgeIndex) -> ProfileSession {
        ProfileSession(key: SessionKey(account: "a", slot: profile.profileIndex, epoch: 1, profileId: profile.id), owned: [index])
    }

    private func ticks(_ index: WatchedBadgeIndex, _ id: String) -> Bool { index.snapshot.isWatched(id: id, type: "movie") }

    func testTheEndEmptiesTheIndex() {
        let model = ProfileFrameModel(watchesKotlin: false)
        let index = WatchedBadgeIndex(source: model)
        model.receive(state: state(Fx.a))
        model.receive(view: view(of: Fx.a, seq: 1, marks: ["tt1"]))
        let a = session(Fx.a, owning: index)
        a.start()
        XCTAssertNotEqual(index.snapshot, .empty)
        a.end()
        XCTAssertEqual(index.snapshot, .empty)
        // The subscription went with the session: a later frame writes nothing.
        model.receive(view: view(of: Fx.a, seq: 1, marks: ["tt1", "tt2"]))
        XCTAssertEqual(index.snapshot, .empty)
    }

    func testAPreviousSessionsDeliveryIsDropped() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        let index = WatchedBadgeIndex(source: model)
        model.receive(state: state(Fx.a))
        model.receive(view: view(of: Fx.a, seq: 1, marks: ["tt1"]))
        let frameA = try XCTUnwrap(model.frame)
        let a = SessionFixtures.session()
        a.start()
        index.receive(frame: frameA, generation: a.generation)
        XCTAssertNotEqual(index.snapshot, .empty, "current: written")
        index.sessionEnded()
        a.end()
        let b = SessionFixtures.session(2, profile: "q")
        b.start()
        index.receive(frame: frameA, generation: a.generation)
        XCTAssertEqual(index.snapshot, .empty, "A's delivery under B writes nothing")
        b.end()
    }

    /// The start replaces whatever the index held with the shared frame's watched part, captures the
    /// generation and subscribes.
    func testTheStartSeedsFromTheSharedFrame() {
        let model = ProfileFrameModel(watchesKotlin: false)
        let index = WatchedBadgeIndex(source: model)
        index.receive(watchedKeys: [key("stale")], fullyWatchedSeriesKeys: [Fx.watchedKey("series", "stale")])
        model.receive(state: state(Fx.b))
        model.receive(view: view(of: Fx.b, seq: 2, marks: ["tt1"]))
        let b = session(Fx.b, owning: index)
        b.start()
        XCTAssertEqual(index.generation, b.generation)
        XCTAssertTrue(ticks(index, "tt1"), "seeded from the frame")
        XCTAssertFalse(ticks(index, "stale"))
        XCTAssertFalse(index.snapshot.isWatched(id: "stale", type: "series"))
        // Subscribed: a mark (the owner's view re-emits) ticks with no refresh.
        model.receive(view: view(of: Fx.b, seq: 2, marks: ["tt1", "tt2"]))
        XCTAssertTrue(ticks(index, "tt2"))
        b.end()
    }

    /// No frame yet: the session starts empty, and the first frame seeds it.
    func testTheStartWithNoFrameIsEmpty() {
        let model = ProfileFrameModel(watchesKotlin: false)
        let index = WatchedBadgeIndex(source: model)
        index.receive(watchedKeys: [key("stale")], fullyWatchedSeriesKeys: [])
        let a = session(Fx.a, owning: index)
        a.start()
        XCTAssertEqual(index.snapshot, .empty)
        model.receive(state: state(Fx.a))
        model.receive(view: view(of: Fx.a, seq: 1, marks: ["tt1"]))
        XCTAssertTrue(ticks(index, "tt1"))
        a.end()
    }

    /// A frame for another profile through the subscription (the list ran ahead of the owner)
    /// empties the ticks at once; the settled frame brings that profile's own.
    func testASubscribedFrameForAnotherProfileEmptiesTheTicks() {
        let model = ProfileFrameModel(watchesKotlin: false)
        let index = WatchedBadgeIndex(source: model)
        model.receive(state: state(Fx.a))
        model.receive(view: view(of: Fx.a, seq: 1, marks: ["tt1"]))
        let a = session(Fx.a, owning: index)
        a.start()
        XCTAssertTrue(ticks(index, "tt1"))
        model.receive(state: state(Fx.b))
        XCTAssertEqual(index.snapshot, .empty, "B's header over A's view: no ticks")
        a.end()
    }

    /// The deliberate check (O1b W7a): the switch path, A to B, with the title watched on both. The
    /// Kotlin install publishes an interim view first (B's ref and seq, an EMPTY watched part:
    /// `WatchProgressRepository.installOwnedLocked` → `publish()` → `WatchStateOwner.publishProgress`
    /// → `publishPart`, a different seq so `WatchView.empty(...)`), then assigns the final view with
    /// both parts (`installLocked`). The worst case is fed here: the model publishes that interim.
    /// It lands while no session is current (the switch ended A's), so the index never takes it;
    /// the first frame the index takes after the switch is B's settled view, with the tick.
    func testTheFirstFrameAfterASwitchIsTheSettledViewNotTheInterim() {
        let model = ProfileFrameModel(watchesKotlin: false)
        let index = WatchedBadgeIndex(source: model)
        model.receive(state: state(Fx.a))
        model.receive(view: view(of: Fx.a, seq: 1, marks: ["shared"]))
        let a = session(Fx.a, owning: index)
        a.start()
        XCTAssertTrue(ticks(index, "shared"), "A ticks the title")

        // Switch Profile: the session ends before the apply (`leaveProfile`), the shell unmounts.
        a.end()
        var duringApply: [Bool] = []
        model.receive(state: state(Fx.b))
        duringApply.append(ticks(index, "shared"))
        model.receive(view: view(of: Fx.b, seq: 2, marks: []))         // the interim view
        XCTAssertEqual(model.frame?.watched.watchedKeys.isEmpty, true, "the model did publish the interim")
        duringApply.append(ticks(index, "shared"))
        model.receive(view: view(of: Fx.b, seq: 2, marks: ["shared"]))  // the final view
        duringApply.append(ticks(index, "shared"))
        XCTAssertEqual(duringApply, [false, false, false], "no session: the index takes nothing during the apply")

        // `selectAndEnter`: `resyncFrame()` after the barrier's Done, then the session starts.
        let b = session(Fx.b, owning: index)
        b.start()
        XCTAssertTrue(ticks(index, "shared"), "the first frame after the switch is B's settled view, tick shown")
        model.receive(view: view(of: Fx.b, seq: 2, marks: ["shared"]))
        XCTAssertTrue(ticks(index, "shared"))
        b.end()
    }

    /// The same interim inside a running session (a reinstall of the displayed profile: same ref, a
    /// new seq, e.g. the owner's reload of the same row). The index renders whatever frame the model
    /// publishes, so IF the model publishes the interim, the tick vanishes for that frame and comes
    /// back with the final view. On tvOS the apply runs off Main (`TvOsProviderInstaller`:
    /// `IdentityBarrier.applyDispatcher = Dispatchers.Default`) and `ProfileFrameModel.resync` reads
    /// `WatchStateOwner.shared.view.value_` without the commit lock, so a Main delivery can read the
    /// interim. Kept as an expected failure: it starts failing (an unexpected pass) once fixed.
    func testAnInterimViewInsideASessionFlickersTheTicks() {
        let model = ProfileFrameModel(watchesKotlin: false)
        let index = WatchedBadgeIndex(source: model)
        model.receive(state: state(Fx.b))
        model.receive(view: view(of: Fx.b, seq: 2, marks: ["shared"]))
        let b = session(Fx.b, owning: index)
        b.start()
        XCTAssertTrue(ticks(index, "shared"))
        model.receive(view: view(of: Fx.b, seq: 3, marks: []))          // the reinstall's interim
        XCTExpectFailure("O1b W7a: an interim view (watched part empty) published inside a session flickers the ticks") {
            XCTAssertTrue(ticks(index, "shared"), "the tick holds through the reinstall")
        }
        model.receive(view: view(of: Fx.b, seq: 3, marks: ["shared"]))  // the reinstall's final view
        XCTAssertTrue(ticks(index, "shared"), "back with the final view")
        b.end()
    }
}
