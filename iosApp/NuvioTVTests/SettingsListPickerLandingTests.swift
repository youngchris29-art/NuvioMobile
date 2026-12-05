import CoreGraphics
import XCTest
@testable import NuvioTV

/// S5 W3 B1 fix round 1: the pushed Settings list's landing decision (`SettingsListPickerLanding`).
/// A first scroll for any row outside the first half-screen, more scrolls while the checked row is
/// not visible, never more than `maxScrolls`, then focus.
final class SettingsListPickerLandingTests: XCTestCase {
    private typealias Landing = SettingsListPickerLanding

    /// Exhaustive over the inputs up to one past the cap.
    func testNextActionTruthTable() {
        for needsScroll in [false, true] {
            for visible in [false, true] {
                for done in 0...(Landing.maxScrolls + 1) {
                    let expected: Landing.Action
                    if done >= Landing.maxScrolls {
                        expected = .focus
                    } else if done == 0 {
                        expected = needsScroll ? .scroll : .focus
                    } else {
                        expected = visible ? .focus : .scroll
                    }
                    XCTAssertEqual(Landing.next(needsScroll: needsScroll, checkedVisible: visible, scrollsDone: done),
                                   expected, "needsScroll=\(needsScroll) visible=\(visible) done=\(done)")
                }
            }
        }
    }

    /// A row that needs a scroll is scrolled at least once even if it reads visible before the first
    /// scroll (a stale reading from the push), and a row that never becomes visible stops at the cap.
    func testScrollsAtLeastOnceAndStopsAtTheCap() {
        XCTAssertEqual(Landing.next(needsScroll: true, checkedVisible: true, scrollsDone: 0), .scroll)
        var done = 0
        while Landing.next(needsScroll: true, checkedVisible: false, scrollsDone: done) == .scroll { done += 1 }
        XCTAssertEqual(done, Landing.maxScrolls)
    }

    /// The sim case: the first scroll falls short (not visible), the second lands.
    func testTheShortFirstScrollIsRepeated() {
        XCTAssertEqual(Landing.next(needsScroll: true, checkedVisible: false, scrollsDone: 0), .scroll)
        XCTAssertEqual(Landing.next(needsScroll: true, checkedVisible: false, scrollsDone: 1), .scroll)
        XCTAssertEqual(Landing.next(needsScroll: true, checkedVisible: true, scrollsDone: 2), .focus)
    }

    /// The budget covers every scroll, the claim and the re-claim (a scroll and a claim); the
    /// re-claim waits for the push transition (0.45 s, FEAT-84).
    func testStepBudgetAndReclaimDelay() {
        XCTAssertEqual(Landing.stepBudget, Landing.maxScrolls + 3)
        XCTAssertEqual(Landing.reclaimAfter, 0.45, accuracy: 0.0001)
    }

    func testVisibility() {
        let row = CGRect(x: 0, y: 0, width: 800, height: 89)
        // The scroll view's visible bounds in the row's coordinates.
        XCTAssertTrue(Landing.isVisible(row: row, in: CGRect(x: 0, y: -400, width: 800, height: 1080)))
        XCTAssertTrue(Landing.isVisible(row: row, in: CGRect(x: 0, y: -991, width: 800, height: 1080)), "flush with the bottom")
        XCTAssertTrue(Landing.isVisible(row: row, in: CGRect(x: 0, y: 0.4, width: 800, height: 1080)), "half a point of slack")
        XCTAssertFalse(Landing.isVisible(row: row, in: CGRect(x: 0, y: 10, width: 800, height: 1080)), "cut at the top")
        XCTAssertFalse(Landing.isVisible(row: row, in: CGRect(x: 0, y: -1000, width: 800, height: 1080)), "cut at the bottom")
        XCTAssertFalse(Landing.isVisible(row: row, in: CGRect(x: 0, y: 2000, width: 800, height: 1080)), "far below")
    }
}
