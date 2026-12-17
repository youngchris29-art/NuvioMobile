import XCTest
@testable import NuvioTV

/// O1s S-T10 (D2, M1): the session end empties the trailer cache and moves its epoch on; a
/// resolution that began before the end stores nothing after it, one that began after stores.
@MainActor
final class TrailerResolutionCacheSessionTests: XCTestCase {
    private let cache = TrailerResolutionCache.shared
    private let key = TrailerResolutionCache.key(type: "movie", id: "tt-o1s")

    override func setUp() {
        super.setUp()
        cache.sessionEnded()
    }

    override func tearDown() {
        cache.sessionEnded()
        super.tearDown()
    }

    func testTheEndEmptiesTheCacheAndMovesTheEpoch() {
        let before = cache.epoch
        cache.store(.unavailable(Date()), for: key, epoch: before)
        XCTAssertNotNil(cache.entry(for: key))
        cache.sessionEnded()
        XCTAssertNil(cache.entry(for: key))
        XCTAssertEqual(cache.epoch, before + 1)
    }

    func testAResolutionBegunBeforeTheEndStoresNothingAfterIt() {
        let began = cache.epoch
        cache.sessionEnded()
        cache.store(.resolved("https://example.invalid/t.m3u8", Date()), for: key, epoch: began)
        cache.store(.transient(Date()), for: key, epoch: began, causeSite: "late")
        XCTAssertNil(cache.entry(for: key))
    }

    func testAResolutionBegunAfterTheEndStores() {
        cache.sessionEnded()
        cache.store(.unavailable(Date()), for: key, epoch: cache.epoch)
        XCTAssertNotNil(cache.entry(for: key))
    }

    /// Invalidate and clearTransient only remove entries, so they carry no epoch (M1).
    func testRemovalsNeedNoEpoch() {
        cache.store(.transient(Date()), for: key, epoch: cache.epoch)
        cache.clearTransient()
        XCTAssertNil(cache.entry(for: key))
        cache.invalidate(key: key)
    }

    /// Codex r1 P2: the epoch is read once, when the dwell arms its chain (`startDwell`, before its
    /// Task), and handed down; a step queued before a session end and started after it must not read
    /// the next session's epoch. Pins that no other read exists and that the hand-offs take it.
    func testTheEpochIsReadOnlyWhereTheDwellArmsItsChain() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        let text = try String(contentsOf: root.appendingPathComponent("NuvioTV/Screens/InlineTrailerCard.swift"), encoding: .utf8)
        let reads = text.components(separatedBy: "TrailerResolutionCache.shared.epoch").count - 1
        XCTAssertEqual(reads, 1, "one read of the cache epoch, in startDwell")
        let dwell = try XCTUnwrap(text.range(of: "private func startDwell("))
        let task = try XCTUnwrap(text.range(of: "dwellTask = Task", range: dwell.upperBound..<text.endIndex))
        let read = try XCTUnwrap(text.range(of: "TrailerResolutionCache.shared.epoch", range: dwell.upperBound..<text.endIndex))
        XCTAssertLessThan(read.lowerBound, task.lowerBound, "read before the dwell's Task is queued")
        for signature in ["func expand(_ item: MetaPreview, epoch: Int)", "func startResolution(_ item: MetaPreview, key: String, epoch: Int)",
                          "func resolve(_ item: MetaPreview, key: String, epoch: Int)", "func retryNextCandidate(key: String, startIndex: Int, epoch: Int)"] {
            XCTAssertTrue(text.contains(signature), "\(signature) takes the armed epoch")
        }
    }
}
