import XCTest
import SharedCore
@testable import NuvioTV

/// S3 (BUG-248): `HomeViewModel.onAddonsChanged`'s clear, driven through the DEBUG delivery seam
/// with a recording sink in place of the two repositories. The seed is marked done, so case (a)
/// never adds an add-on.
@MainActor
final class HomeViewModelCatalogClearTests: XCTestCase {
    final class RecordingSinks: HomeCatalogSinks {
        enum Call: Equatable, CustomStringConvertible {
            case sync(urls: [String], catalogs: Int, settled: Bool)
            case refresh(urls: [String], force: Bool)
            var description: String {
                switch self {
                case let .sync(urls, catalogs, settled): return "sync(\(urls.count) add-ons, \(catalogs) catalogs, settled: \(settled))"
                case let .refresh(urls, force): return "refresh(\(urls.count) add-ons, force: \(force))"
                }
            }
        }
        var calls: [Call] = []
        func syncCatalogs(addons: [ManagedAddon], settled: Bool) {
            calls.append(.sync(urls: addons.map(\.manifestUrl).sorted(),
                               catalogs: HomeCatalogDefinitionsKt.buildHomeCatalogDefinitions(addons: addons).count,
                               settled: settled))
        }
        func refreshHome(addons: [ManagedAddon], force: Bool) {
            calls.append(.refresh(urls: addons.map(\.manifestUrl).sorted(), force: force))
        }
        func drain() -> [Call] { defer { calls = [] }; return calls }
    }

    private var sinks: RecordingSinks!
    private var vm: HomeViewModel!

    override func setUp() {
        super.setUp()
        sinks = RecordingSinks()
        vm = HomeViewModel(sinks: sinks)
    }

    override func tearDown() {
        vm.stop()
        vm = nil
        sinks = nil
        super.tearDown()
    }

    // MARK: Fixtures

    private let cat = CatalogRowsClearRuleTests.addon("cat", catalogs: CatalogRowsClearRuleTests.catalogs)
    private let s1 = CatalogRowsClearRuleTests.addon("s1")
    private func url(_ addon: ManagedAddon) -> String { addon.manifestUrl }

    private func deliver(_ addons: [ManagedAddon]) {
        vm.debugDeliverAddons(AddonsUiState(addons: addons, isInitialized: true, refreshGenerations: [:]), seedDone: true)
    }

    private var clearCalls: [RecordingSinks.Call] {
        [.sync(urls: [], catalogs: 0, settled: true), .refresh(urls: [], force: true)]
    }

    /// Rows shown from the catalog add-on; the recorder starts empty after it.
    private func showCatalogRows(_ list: [ManagedAddon]) {
        deliver(list)
        let calls = sinks.drain()
        XCTAssertTrue(calls.contains(.refresh(urls: list.map(url).sorted(), force: true)), "no first refresh: \(calls)")
    }

    // MARK: Tests

    /// R2-1: a pending fetch that ends without changing the ready set must still clear.
    func testPendingToSettledWithUnchangedStreamOnlySetClears() {
        showCatalogRows([cat, s1])
        // The catalog add-on removed while a stream-only add-on is re-fetching (manifest kept).
        let s2Pending = CatalogRowsClearRuleTests.addon("s2", refreshing: true)
        deliver([s1, s2Pending])
        let pendingCalls = sinks.drain()
        XCTAssertFalse(pendingCalls.contains { if case .sync(_, _, true) = $0 { return true }; return false },
                       "a pending emission must not clear: \(pendingCalls)")
        XCTAssertEqual(pendingCalls.first, .sync(urls: [url(s1), url(s2Pending)].sorted(), catalogs: 0, settled: false))
        // The fetch fails: it keeps its manifest, the ready set is unchanged, the emission is settled.
        let s2Failed = CatalogRowsClearRuleTests.addon("s2", error: "unreachable")
        deliver([s1, s2Failed])
        let urls = [url(s1), url(s2Failed)].sorted()
        XCTAssertEqual(sinks.drain(), [.sync(urls: urls, catalogs: 0, settled: true), .refresh(urls: urls, force: true)])
    }

    /// I7: the same settled emission again records nothing, on the normal path (c) and the early one (b).
    func testRepeatedSettledEmptyDoesNothing() {
        showCatalogRows([cat, s1])
        deliver([s1])
        XCTAssertEqual(sinks.drain(), [.sync(urls: [url(s1)], catalogs: 0, settled: true), .refresh(urls: [url(s1)], force: true)])
        deliver([s1])
        XCTAssertEqual(sinks.drain(), [], "case c repeated")

        // Case b variant: the catalog add-on back, then disabled twice.
        showCatalogRows([cat])
        let disabled = CatalogRowsClearRuleTests.addon("cat", catalogs: CatalogRowsClearRuleTests.catalogs, enabled: false)
        deliver([disabled])
        XCTAssertEqual(sinks.drain(), clearCalls)
        deliver([disabled])
        XCTAssertEqual(sinks.drain(), [], "case b repeated")
    }

    /// R2-6, case b: disable clears and resets the signatures, so re-enabling the same add-on rebuilds.
    func testEarlyBranchDisableThenReenableRebuilds() {
        showCatalogRows([cat])
        deliver([CatalogRowsClearRuleTests.addon("cat", catalogs: CatalogRowsClearRuleTests.catalogs, enabled: false)])
        XCTAssertEqual(sinks.drain(), clearCalls)
        deliver([CatalogRowsClearRuleTests.addon("cat", hasManifest: false, refreshing: true)])
        XCTAssertEqual(sinks.drain(), [], "a pending re-enable does nothing")
        deliver([cat])
        XCTAssertEqual(sinks.drain(), [.sync(urls: [url(cat)], catalogs: 2, settled: false), .refresh(urls: [url(cat)], force: true)])
    }

    /// Codex r1 F3, case c: the same add-on loses its catalogs (same URL and title) and gets them back.
    func testSameAddonCatalogsGoneThenBackRebuilds() {
        showCatalogRows([cat, s1])
        let catEmpty = CatalogRowsClearRuleTests.addon("cat")
        deliver([catEmpty, s1])
        let urls = [url(cat), url(s1)].sorted()
        XCTAssertEqual(sinks.drain(), [.sync(urls: urls, catalogs: 0, settled: true), .refresh(urls: urls, force: true)])
        deliver([cat, s1])
        XCTAssertEqual(sinks.drain(), [.sync(urls: urls, catalogs: 2, settled: false), .refresh(urls: urls, force: true)],
                       "the catalogs coming back under the same URL must rebuild the rows")
        deliver([catEmpty, s1])
        XCTAssertEqual(sinks.drain().count, 2, "the latch is up again, so a second loss clears again")
    }

    /// Codex r1 F3 follow-up: the latch is set in the same emission as the forced refresh, so
    /// same-signature emissions before any publish (several manifests landing) refresh only once.
    func testRepeatedCatalogEmissionsBeforePublishRefreshOnce() {
        deliver([cat, s1])
        deliver([cat, s1])
        deliver([cat, s1])
        let refreshes = sinks.drain().filter { if case .refresh = $0 { return true }; return false }
        XCTAssertEqual(refreshes, [.refresh(urls: [url(cat), url(s1)].sorted(), force: true)])
    }

    /// Case a: the last add-on removed.
    func testRemoveLastThenSettledClears() {
        showCatalogRows([cat])
        deliver([])
        XCTAssertEqual(sinks.drain(), clearCalls)
    }

    /// I5: after `stop()` (a switch) the latch is down, so a settled empty emission clears nothing.
    func testStopThenSettledEmptyClearsNothing() {
        showCatalogRows([cat])
        vm.stop()
        deliver([CatalogRowsClearRuleTests.addon("cat", catalogs: CatalogRowsClearRuleTests.catalogs, enabled: false)])
        deliver([])
        XCTAssertEqual(sinks.drain(), [])
    }
}
