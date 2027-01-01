import XCTest
@testable import NuvioTV

/// Wave 6c (r2 tests 18 and 19): when the Add-ons tab asks for the list. The pull is a counter, so
/// no test reaches the repository.
@MainActor
final class AddonsTabActivityTests: XCTestCase {
    private var pulls = 0

    private func makeActivity(openDelay: Duration = .milliseconds(50)) -> AddonsTabActivity {
        pulls = 0
        return AddonsTabActivity(openDelay: openDelay, pull: { [unowned self] in self.pulls += 1 })
    }

    /// Waits for the count, then long enough for a pull too many to show.
    private func assertPulls(_ expected: Int, _ why: String, line: UInt = #line) async throws {
        for _ in 0..<200 where pulls < expected { try await Task.sleep(for: .milliseconds(10)) }
        try await Task.sleep(for: .milliseconds(150))
        XCTAssertEqual(pulls, expected, why, line: line)
    }

    func testOpeningPullsOnceAfterTheDelay() async throws {
        let activity = makeActivity()
        activity.isActive = true
        XCTAssertEqual(pulls, 0, "not before the delay")
        try await assertPulls(1, "once")
        activity.isActive = true
        try await assertPulls(1, "the same value again is no opening")
    }

    func testPassingOverTheTabPullsNothing() async throws {
        let activity = makeActivity()
        activity.isActive = true
        activity.isActive = false
        try await assertPulls(0, "left within the delay")
    }

    func testComingBackPullsAgain() async throws {
        let activity = makeActivity()
        activity.isActive = true
        try await assertPulls(1, "the first opening")
        activity.isActive = false
        try await assertPulls(1, "leaving pulls nothing")
        activity.isActive = true
        try await assertPulls(2, "the second opening")
    }

    func testLeavingAndReturningWithinTheDelayPullsOnce() async throws {
        let activity = makeActivity()
        activity.isActive = true
        activity.isActive = false
        activity.isActive = true
        try await assertPulls(1, "only the last opening counts")
    }

    /// The delay is longer than the test, so each pull seen here is the app's return.
    func testReturningToTheAppPullsOnlyWithTheTabOnScreen() {
        let activity = makeActivity(openDelay: .seconds(60))
        activity.appBecameActive()
        XCTAssertEqual(pulls, 0, "another tab is on screen")
        activity.isActive = true
        activity.appBecameActive()
        XCTAssertEqual(pulls, 1, "at once, without the delay")
        activity.isActive = false
        activity.appBecameActive()
        XCTAssertEqual(pulls, 1, "left again")
    }
}
