import XCTest
import SharedCore
@testable import NuvioTV

/// O1s S-T7: the watched index is emptied at the session end, seeded from the flows' current
/// values at the start, and drops a delivery armed under an earlier session.
@MainActor
final class WatchedBadgeIndexSessionTests: XCTestCase {
    private func key(_ id: String) -> String {
        WatchedModelsKt.watchedItemKey(type: "movie", id: id, season: nil, episode: nil)
    }

    func testTheEndEmptiesTheIndex() {
        let index = WatchedBadgeIndex()
        index.receive(watchedKeys: [key("tt1")], fullyWatchedSeriesKeys: ["x"])
        XCTAssertNotEqual(index.snapshot, .empty)
        index.sessionEnded()
        XCTAssertEqual(index.snapshot, .empty)
    }

    func testAPreviousSessionsDeliveryIsDropped() {
        let index = WatchedBadgeIndex()
        let a = SessionFixtures.session()
        a.start()
        index.receive(watchedKeys: [key("tt1")], fullyWatchedSeriesKeys: nil, generation: a.generation)
        XCTAssertNotEqual(index.snapshot, .empty, "current: written")
        index.sessionEnded()
        a.end()
        let b = SessionFixtures.session(2, profile: "q")
        b.start()
        index.receive(watchedKeys: [key("tt2")], fullyWatchedSeriesKeys: nil, generation: a.generation)
        XCTAssertEqual(index.snapshot, .empty, "A's delivery under B writes nothing")
        b.end()
    }

    /// The start replaces whatever the index held with the flows' current values, captures the
    /// generation and arms the watchers.
    func testTheStartSeedsFromTheFlowsCurrentValues() {
        let index = WatchedBadgeIndex()
        index.receive(watchedKeys: [key("stale")], fullyWatchedSeriesKeys: ["stale"])
        let b = SessionFixtures.session(2, profile: "q")
        b.start()
        index.sessionStarted(generation: b.generation)
        XCTAssertEqual(index.generation, b.generation)
        XCTAssertFalse(index.snapshot.isWatched(id: "stale", type: "movie"), "seeded from the repository's current values")
        XCTAssertFalse(index.snapshot.isWatched(id: "stale", type: "series"))
        index.sessionEnded()
        b.end()
    }
}
