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
}
