#if DEBUG
import XCTest
@testable import NuvioTV

/// S5 W4 r1 P2-1: the fixture size restore writes only on the requested slot, outside a profile
/// transition; everything else is a refusal the UI helper fails on.
final class SubtitleSizeRestoreTests: XCTestCase {
    func testWritesOnlyOnTheRequestedSlotOutsideATransition() {
        XCTAssertNil(SubtitleSizeRestore.decide(activeSlot: 1, transitioning: false, wantedSlot: 1))
        XCTAssertEqual(SubtitleSizeRestore.decide(activeSlot: 1, transitioning: false, wantedSlot: 2),
                       .refused(active: 1, wanted: 2))
        XCTAssertEqual(SubtitleSizeRestore.decide(activeSlot: 3, transitioning: true, wantedSlot: 1),
                       .refused(active: 3, wanted: 1), "a slot mismatch is reported as such even mid-transition")
        XCTAssertEqual(SubtitleSizeRestore.decide(activeSlot: 1, transitioning: true, wantedSlot: 1), .busy(active: 1))
    }

    func testProbeTextNamesTheOutcome() {
        XCTAssertEqual(SubtitleSizeRestore.Outcome.restored(slot: 1, sp: 18).probeText, "restore=restored slot=1 sp=18")
        XCTAssertEqual(SubtitleSizeRestore.Outcome.refused(active: 1, wanted: 2).probeText, "restore=refused active=1 wanted=2")
        XCTAssertEqual(SubtitleSizeRestore.Outcome.busy(active: 1).probeText, "restore=refused active=1 transition=1")
        XCTAssertEqual(SubtitleSizeRestore.Outcome.failed(slot: 1, wanted: 18, read: nil).probeText,
                       "restore=failed slot=1 wanted=18 read=-")
    }
}
#endif
