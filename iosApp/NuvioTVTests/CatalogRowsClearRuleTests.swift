import XCTest
import SharedCore
@testable import NuvioTV

/// S3 (BUG-248): the pure rule that decides when an add-on emission clears Home's and Home Rows'
/// catalog rows. `Inputs.from` on composed add-on lists, then `settled` and `clear` over their whole
/// domains.
final class CatalogRowsClearRuleTests: XCTestCase {
    typealias Rule = CatalogRowsClearRule
    typealias Inputs = CatalogRowsClearRule.Inputs

    // MARK: Fixtures

    static func manifest(_ id: String, catalogs: [AddonCatalog]) -> AddonManifest {
        AddonManifest(
            id: id, name: id, description: "", version: "1.0.0", logoUrl: nil,
            resources: [AddonResource(name: catalogs.isEmpty ? "stream" : "catalog", types: ["movie"], idPrefixes: [])],
            types: ["movie"], idPrefixes: [], catalogs: catalogs,
            behaviorHints: AddonBehaviorHints(configurable: false, configurationRequired: false, adult: false, p2p: false),
            transportUrl: "https://\(id).example.com"
        )
    }

    /// Two Home catalogs plus one with a required extra, which `buildHomeCatalogDefinitions` skips.
    static let catalogs = [
        AddonCatalog(type: "movie", id: "top", name: "Top", extra: []),
        AddonCatalog(type: "series", id: "top", name: "Top", extra: []),
        AddonCatalog(type: "movie", id: "search", name: "Search",
                     extra: [AddonExtraProperty(name: "search", isRequired: true, options: [], optionsLimit: nil)]),
    ]

    static func addon(_ id: String, catalogs: [AddonCatalog] = [], hasManifest: Bool = true,
                      enabled: Bool = true, refreshing: Bool = false, error: String? = nil) -> ManagedAddon {
        ManagedAddon(
            manifestUrl: "https://\(id).example.com/manifest.json",
            manifest: hasManifest ? manifest(id, catalogs: catalogs) : nil,
            userSetName: nil, enabled: enabled, isRefreshing: refreshing, errorMessage: error
        )
    }

    private func inputs(_ addons: [ManagedAddon], initialized: Bool = true) -> Inputs {
        Inputs.from(addons: addons, isInitialized: initialized)
    }

    private func expect(_ i: Inputs, enabled: Int, withManifest: Int, pending: Bool, catalogs: Int,
                        initialized: Bool = true, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(i, Inputs(isInitialized: initialized, enabledCount: enabled, enabledWithManifest: withManifest,
                                 manifestsPending: pending, readyCatalogCount: catalogs), file: file, line: line)
    }

    // MARK: Inputs.from

    func testInputsFromEmptyList() {
        expect(inputs([]), enabled: 0, withManifest: 0, pending: false, catalogs: 0)
        expect(inputs([], initialized: false), enabled: 0, withManifest: 0, pending: false, catalogs: 0, initialized: false)
    }

    func testInputsFromAllDisabled() {
        let list = [Self.addon("cat", catalogs: Self.catalogs, enabled: false), Self.addon("s", enabled: false)]
        expect(inputs(list), enabled: 0, withManifest: 0, pending: false, catalogs: 0)
    }

    func testInputsFromOnePending() {
        expect(inputs([Self.addon("p", hasManifest: false, refreshing: true)]),
               enabled: 1, withManifest: 0, pending: true, catalogs: 0)
    }

    /// The failed first fetch (S5): enabled, no manifest, not loading. Not settled.
    func testInputsFromFailedFirstFetch() {
        let i = inputs([Self.addon("f", hasManifest: false, error: "unreachable")])
        expect(i, enabled: 1, withManifest: 0, pending: false, catalogs: 0)
        XCTAssertFalse(Rule.settled(i))
    }

    func testInputsFromStreamOnlyWithManifest() {
        let i = inputs([Self.addon("s")])
        expect(i, enabled: 1, withManifest: 1, pending: false, catalogs: 0)
        XCTAssertTrue(Rule.settled(i))
    }

    /// Counts Home catalog definitions (the required-extra catalog is not one), not `manifest.catalogs`.
    func testInputsFromCatalogAddon() {
        expect(inputs([Self.addon("cat", catalogs: Self.catalogs)]), enabled: 1, withManifest: 1, pending: false, catalogs: 2)
    }

    func testInputsFromStreamOnlyBesidePending() {
        let i = inputs([Self.addon("s"), Self.addon("p", hasManifest: false, refreshing: true)])
        expect(i, enabled: 2, withManifest: 1, pending: true, catalogs: 0)
        XCTAssertFalse(Rule.settled(i))
    }

    // MARK: settled

    /// isInitialized × manifestsPending × (complete or not) × enabledCount = 0 or > 0.
    func testSettledOverItsWholeDomain() {
        // (enabledCount, enabledWithManifest, every enabled add-on has a manifest)
        let shapes: [(Int, Int, Bool)] = [(0, 0, true), (2, 2, true), (2, 1, false), (2, 0, false)]
        var trues = 0
        for initialized in [false, true] {
            for pending in [false, true] {
                for (count, withManifest, complete) in shapes {
                    let i = Inputs(isInitialized: initialized, enabledCount: count, enabledWithManifest: withManifest,
                                   manifestsPending: pending, readyCatalogCount: 0)
                    let expected = initialized && !pending && complete
                    if expected { trues += 1 }
                    XCTAssertEqual(Rule.settled(i), expected,
                                   "initialized=\(initialized) pending=\(pending) enabled=\(count) withManifest=\(withManifest)")
                }
            }
        }
        XCTAssertEqual(trues, 2, "settled only when initialized, nothing loading, every enabled add-on with a manifest")
    }

    // MARK: clear

    /// settled × readyCatalogCount = 0 or > 0 × catalogRowsShown, exhaustive: only one cell clears.
    func testClearOverItsWholeDomain() {
        for settled in [false, true] {
            for catalogs in [0, 3] {
                for shown in [false, true] {
                    // Unsettled by a pending manifest; settled otherwise. Same counts either way.
                    let i = Inputs(isInitialized: true, enabledCount: 1, enabledWithManifest: 1,
                                   manifestsPending: !settled, readyCatalogCount: catalogs)
                    XCTAssertEqual(Rule.settled(i), settled)
                    XCTAssertEqual(Rule.clear(i, catalogRowsShown: shown), settled && catalogs == 0 && shown,
                                   "settled=\(settled) catalogs=\(catalogs) shown=\(shown)")
                    // Codex r1 F3: rows not shown while a ready add-on offers catalogs always rebuild.
                    XCTAssertEqual(Rule.rebuild(i, catalogRowsShown: shown), catalogs > 0 && !shown,
                                   "rebuild settled=\(settled) catalogs=\(catalogs) shown=\(shown)")
                }
            }
        }
    }

    /// Cases a and b: no enabled add-on at all is settled once initialized, so it clears when rows were shown.
    func testClearWithNoEnabledAddonNeedsInitializationAndShownRows() {
        XCTAssertTrue(Rule.clear(inputs([]), catalogRowsShown: true))
        XCTAssertFalse(Rule.clear(inputs([]), catalogRowsShown: false))
        XCTAssertFalse(Rule.clear(inputs([], initialized: false), catalogRowsShown: true))
        XCTAssertTrue(Rule.clear(inputs([Self.addon("cat", catalogs: Self.catalogs, enabled: false)]), catalogRowsShown: true))
    }
}
