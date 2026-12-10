import XCTest
@testable import NuvioTV

/// S5-fix F2: who decides the caption background on the Apple player, from the MediaAccessibility
/// background-opacity behaviour (both inputs).
@MainActor
final class AppleCaptionBackgroundRuleTests: XCTestCase {
    func testContentDecidesLeavesTheBackgroundToTheApp() {
        XCTAssertEqual(AppleCaptionBackgroundRule.outcome(.init(backgroundOpacityUsesContent: true)), .app)
    }

    func testAPinnedOpacityLeavesTheBackgroundToTheSystem() {
        XCTAssertEqual(AppleCaptionBackgroundRule.outcome(.init(backgroundOpacityUsesContent: false)), .system)
    }
}
