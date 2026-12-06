import XCTest

/// Stage review r1 P2-2: the pure decisions of the one size teardown (`FixtureSizeRestore`), keyed by
/// the captured slot. No app launch: these run in the UI-test bundle because the helper lives there.
final class FixtureSizeRestoreDecisionTests: XCTestCase {
    func testPlanTakesTheCapturedSlotAndSize() {
        XCTAssertEqual(FixtureSizeRestore.plan(probe: ["slot": "2", "sp": "18"]).map { [$0.slot, $0.sp] }, [2, 18])
        XCTAssertEqual(FixtureSizeRestore.plan(probe: ["slot": "1", "sp": "40"]).map { [$0.slot, $0.sp] }, [1, 40])
        XCTAssertEqual(FixtureSizeRestore.plan(probe: ["slot": "5", "sp": "12"]).map { [$0.slot, $0.sp] }, [5, 12])
    }

    func testPlanRefusesWhatCannotBeRestored() {
        for probe in [["sp": "18"], ["slot": "1"], ["slot": "0", "sp": "18"], ["slot": "x", "sp": "18"],
                      ["slot": "1", "sp": "11"], ["slot": "1", "sp": "41"], [:]] {
            XCTAssertNil(FixtureSizeRestore.plan(probe: probe), "\(probe)")
        }
    }

    /// The finding: slot 1 was captured while "Chris" is slot 2. The teardown enters slot 1's tile,
    /// whatever the other tiles are named, and never another slot's.
    func testTheTeardownEntersTheCapturedSlotsOwnTile() {
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [1, 2], slot: 1, entered: false), .enter)
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [1, 2], slot: 2, entered: false), .enter)
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [2, 3], slot: 1, entered: false), .slotNotOnPicker)
    }

    func testTheTeardownWaitsForThePickerAndForTheOutcome() {
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [], slot: 1, entered: false), .wait, "no picker yet")
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [1, 2], slot: 1, entered: true), .wait, "already selected")
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [2], slot: 1, entered: true), .wait,
                       "after the Select the picker is leaving, not missing the slot")
        XCTAssertEqual(FixtureSizeRestore.step(restore: "pending", tiles: [], slot: 1, entered: true), .wait)
        for outcome in ["restored", "refused", "failed"] {
            XCTAssertEqual(FixtureSizeRestore.step(restore: outcome, tiles: [], slot: 1, entered: true), .done, outcome)
        }
        XCTAssertEqual(FixtureSizeRestore.step(restore: "restored", tiles: [], slot: 1, entered: false), .done,
                       "a launch that skipped the picker is judged on the app's own slot check")
    }

    func testOnlyARestoreOfTheWantedSlotAndSizePasses() {
        XCTAssertNil(FixtureSizeRestore.failure(["restore": "restored", "slot": "1", "sp": "18"], sp: 18, slot: 1))
        let bad: [[String: String]] = [
            ["restore": "restored", "slot": "2", "sp": "18"],
            ["restore": "restored", "slot": "1", "sp": "19"],
            ["restore": "refused", "active": "2", "wanted": "1"],
            ["restore": "refused", "active": "1", "transition": "1"],
            ["restore": "failed", "slot": "1", "wanted": "18", "read": "-"],
            ["restore": "noslot", "wanted": "1"],
            [:],
        ]
        for f in bad { XCTAssertNotNil(FixtureSizeRestore.failure(f, sp: 18, slot: 1), "\(f)") }
    }
}
