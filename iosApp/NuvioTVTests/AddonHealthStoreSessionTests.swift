import XCTest
import SharedCore
@testable import NuvioTV

/// O1s S-T6 (r1 #4): the add-on health mirror writes nothing a session queued once it ended, and a
/// start seeds the tracker's current map.
@MainActor
final class AddonHealthStoreSessionTests: XCTestCase {
    private let url = "https://a.example.com/manifest.json"

    private func map(_ latency: Int64) -> [String: AddonHealth] {
        [url: AddonHealth(latencyMs: KotlinLong(value: latency), failed: false, checkedAtEpochMs: 1_000)]
    }

    override func tearDown() {
        AddonHealthTracker.shared.clear()
        super.tearDown()
    }

    /// A's task carried A's map; it lands after A ended and after B started: nothing is written.
    func testATaskQueuedWithAsMapWritesNothingAfterTheEnd() {
        let store = AddonHealthStore()
        let a = SessionFixtures.session()
        a.start()
        store.receive(map(210), generation: a.generation)
        XCTAssertNotNil(store.snapshot(for: url), "current: written")
        store.sessionEnded()
        a.end()
        XCTAssertNil(store.snapshot(for: url), "the end empties the mirror")
        store.receive(map(210), generation: a.generation)
        XCTAssertNil(store.snapshot(for: url), "after the end")
        let b = SessionFixtures.session(2, profile: "q")
        b.start()
        store.receive(map(210), generation: a.generation)
        XCTAssertNil(store.snapshot(for: url), "under B (a callback of n writes nothing under n+1)")
        b.end()
    }

    /// The start seeds B's current map before any watcher delivery, and the end cancels the watcher.
    func testTheStartSeedsTheTrackersCurrentMap() {
        let store = AddonHealthStore()
        AddonHealthTracker.shared.record(manifestUrl: url, latencyMs: KotlinLong(value: 90), failed: false, nowEpochMs: 2_000)
        let b = SessionFixtures.session(2, profile: "q")
        b.start()
        store.sessionStarted(generation: b.generation)
        XCTAssertEqual(store.snapshot(for: url)?.latencyMs, 90)
        XCTAssertEqual(store.generation, b.generation)
        store.sessionEnded()
        b.end()
        XCTAssertNil(store.snapshot(for: url))
    }
}
