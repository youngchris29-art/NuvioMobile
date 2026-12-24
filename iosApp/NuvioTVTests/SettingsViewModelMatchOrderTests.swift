import XCTest
import SharedCore
@testable import NuvioTV

/// S3 revision 3a (R3-7): "Match add-on order" over a Home Rows list that shows collections only
/// (every catalog row hidden by a settled clear) plans no move, so it cannot reorder anything.
final class SettingsViewModelMatchOrderTests: XCTestCase {

    private func collection(_ id: String) -> HomeCatalogSettingsItem {
        HomeCatalogSettingsItem(
            key: "collection_\(id)", defaultTitle: id, addonName: "1 folder(s)", customTitle: "", enabled: true,
            heroSourceEnabled: false, order: 0, isCollection: true, collectionId: id, isPinnedToTop: false
        )
    }

    func testCollectionOnlyRowsPlanNoMoves() {
        let items = ["c1", "c2", "c3"].map(collection)
        let current = items.map(\.key)
        let desired = SettingsViewModel.catalogOrderFollowingAddons(
            items: items, addonIds: ["foo:sub", "bar"], addonTitles: ["Foo", "Bar"]
        )
        XCTAssertEqual(desired, current)
        XCTAssertTrue(SettingsViewModel.movesToReach(current: current, desired: desired).isEmpty)
    }
}
