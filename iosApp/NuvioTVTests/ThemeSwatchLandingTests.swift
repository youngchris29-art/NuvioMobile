import XCTest
@testable import NuvioTV

/// BUG-258: the pure rule behind the theme row's landing (`ThemeSwatchLanding`). Focus entering the
/// row from outside moves to the selected swatch; nothing else is ever corrected.
final class ThemeSwatchLandingTests: XCTestCase {

    private let names = ["CRIMSON", "OCEAN", "VIOLET", "EMERALD", "AMBER", "ROSE", "WHITE"]

    private func correction(from old: String?, to new: String?, selected: String) -> String? {
        ThemeSwatchLanding.correction(from: old, to: new, selected: selected, names: names)
    }

    func testEntryLandsOnTheSelectedSwatch() {
        for new in names {
            for selected in names {
                XCTAssertEqual(correction(from: nil, to: new, selected: selected),
                               new == selected ? nil : selected,
                               "new=\(new) selected=\(selected)")
            }
        }
    }

    func testMovesBetweenSwatchesAreNeverCorrected() {
        for old in names {
            for new in names {
                for selected in names {
                    XCTAssertNil(correction(from: old, to: new, selected: selected),
                                 "old=\(old) new=\(new) selected=\(selected)")
                }
            }
        }
    }

    func testLeavingTheRowIsNotCorrected() {
        for old in names.map(Optional.some) + [nil] {
            for selected in names {
                XCTAssertNil(correction(from: old, to: nil, selected: selected))
            }
        }
    }

    func testUnknownThemeIsNotCorrected() {
        for new in names {
            XCTAssertNil(correction(from: nil, to: new, selected: "TEAL"))
        }
    }
}
