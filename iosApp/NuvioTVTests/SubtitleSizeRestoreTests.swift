#if DEBUG
import SharedCore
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

    /// Stage review r2 P2: the probes' `pin=` field for the active slot.
    func testPinFieldNamesTheActiveSlotsPinState() {
        let pins = [1: false, 2: true]
        XCTAssertEqual(SubtitleSizeRestorePin.field(slot: 1, pins: pins), "0")
        XCTAssertEqual(SubtitleSizeRestorePin.field(slot: 2, pins: pins), "1")
        XCTAssertEqual(SubtitleSizeRestorePin.field(slot: 3, pins: pins), "?", "a slot the list does not have")
        XCTAssertEqual(SubtitleSizeRestorePin.field(slot: 1, pins: [:]), "?", "the list not loaded yet")
    }

    func testProbeTextNamesTheOutcome() {
        XCTAssertEqual(SubtitleSizeRestore.Outcome.restored(slot: 1, sp: 18).probeText, "restore=restored slot=1 sp=18")
        XCTAssertEqual(SubtitleSizeRestore.Outcome.refused(active: 1, wanted: 2).probeText, "restore=refused active=1 wanted=2")
        XCTAssertEqual(SubtitleSizeRestore.Outcome.busy(active: 1).probeText, "restore=refused active=1 transition=1")
        XCTAssertEqual(SubtitleSizeRestore.Outcome.failed(slot: 1, wanted: 18, read: nil).probeText,
                       "restore=failed slot=1 wanted=18 read=-")
    }

    // S5-fix review r1 P2: the style snapshot the restore puts back with the size.

    private func style(text: Int64 = 0xFFFF_FFFF, background: Int64 = 0, bold: Bool = false,
                       outline: Bool = true) -> SubtitleStyleState {
        SubtitleStyleState(textColor: text, backgroundColor: background, outlineColor: 0xFF00_0000,
                           outlineEnabled: outline, outlineWidth: 2, bold: bold, fontSizeSp: 24,
                           bottomOffset: 20, stripSdh: true, useForcedSubtitles: false,
                           showOnlyPreferredLanguages: false)
    }

    func testTheRequestParsesItsFourLaunchArguments() {
        let d = UserDefaults(suiteName: "SubtitleSizeRestoreTests.\(UUID().uuidString)")!
        XCTAssertTrue(SubtitleStyleRestoreRequest(defaults: d).isEmpty)
        d.set("80000000", forKey: SubtitleStyleRestoreRequest.backgroundKey)
        d.set("FFFFFF00", forKey: SubtitleStyleRestoreRequest.textColorKey)
        d.set("1", forKey: SubtitleStyleRestoreRequest.boldKey)
        d.set("0", forKey: SubtitleStyleRestoreRequest.outlineKey)
        XCTAssertEqual(SubtitleStyleRestoreRequest(defaults: d),
                       SubtitleStyleRestoreRequest(background: 0x8000_0000, textColor: 0xFFFF_FF00, bold: true, outline: false))
        for bad in ["8000000", "800000000", "GG000000", ""] { XCTAssertNil(SubtitleStyleRestoreRequest.argb(bad), bad) }
        for bad in ["yes", "2", ""] { XCTAssertNil(SubtitleStyleRestoreRequest.flag(bad), bad) }
    }

    /// S5-fix review r3: the outline's colour and width and the bottom offset, parsed and written.
    func testTheRequestCarriesTheOutlineAndTheBottomOffset() {
        let d = UserDefaults(suiteName: "SubtitleSizeRestoreTests.\(UUID().uuidString)")!
        d.set("FF0000FF", forKey: SubtitleStyleRestoreRequest.outlineColorKey)
        d.set("4", forKey: SubtitleStyleRestoreRequest.outlineWidthKey)
        d.set("150", forKey: SubtitleStyleRestoreRequest.bottomOffsetKey)
        let req = SubtitleStyleRestoreRequest(defaults: d)
        XCTAssertEqual(req, SubtitleStyleRestoreRequest(outlineColor: 0xFF00_00FF, outlineWidth: 4, bottomOffset: 150))
        XCTAssertFalse(req.isEmpty)
        let to = req.applied(to: style())
        XCTAssertEqual(to.outlineColor, 0xFF00_00FF)
        XCTAssertEqual(to.outlineWidth, 4)
        XCTAssertEqual(to.bottomOffset, 150)
        XCTAssertEqual(to.textColor, style().textColor, "fields the request does not name are kept")
        XCTAssertEqual(SubtitleStyleSnapshotText.fields(to), "bg=00000000 tc=FFFFFFFF bold=0 ol=1 oc=FF0000FF ow=4 off=150")
        for bad in ["-1", "1001", "x", ""] { XCTAssertNil(SubtitleStyleRestoreRequest.count(bad), bad) }
        let signed = style()
        XCTAssertEqual(SubtitleStyleRestoreRequest(outlineColor: 0xFF00_0000).applied(to: signed).outlineColor, signed.outlineColor,
                       "a stored outline colour with the same low 32 bits is kept as stored")
    }

    func testTheRequestWritesExactlyItsFieldsAndKeepsTheRest() {
        let from = style(text: 0xFFFF_FFFF, background: 0, bold: false, outline: true)
        let req = SubtitleStyleRestoreRequest(background: 0x8011_2233, textColor: 0xFFFF_FF00, bold: true, outline: false)
        let to = req.applied(to: from)
        XCTAssertEqual(to.backgroundColor, 0x8011_2233, "the whole background colour, not only its alpha")
        XCTAssertEqual(to.textColor, 0xFFFF_FF00)
        XCTAssertTrue(to.bold)
        XCTAssertFalse(to.outlineEnabled)
        XCTAssertEqual(to.fontSizeSp, from.fontSizeSp)
        XCTAssertEqual(to.stripSdh, from.stripSdh)
        XCTAssertEqual(to.outlineWidth, from.outlineWidth)
        XCTAssertEqual(to.outlineColor, from.outlineColor, "fields the request does not name are kept")
        XCTAssertEqual(to.bottomOffset, from.bottomOffset)
        XCTAssertEqual(SubtitleStyleSnapshotText.fields(to), "bg=80112233 tc=FFFFFF00 bold=1 ol=0 oc=FF000000 ow=2 off=20")
        XCTAssertEqual(SubtitleStyleRestoreRequest().applied(to: from), from, "an empty request changes nothing")
    }

    /// A colour already stored in its signed form is kept as stored (same colour on the low 32 bits).
    func testASignedStoredColourIsKept() {
        let signed = style(text: -1)
        let to = SubtitleStyleRestoreRequest(textColor: 0xFFFF_FFFF).applied(to: signed)
        XCTAssertEqual(to.textColor, -1)
        XCTAssertEqual(SubtitleStyleSnapshotText.hex(-1), "FFFFFFFF")
    }
    // S5-fix review r2 P3: the slot decision and the style write in one plan, so a refused restore
    // writes neither the size nor any style field.

    private let fullStyle = SubtitleStyleRestoreRequest(background: 0x8000_0000, textColor: 0xFFFF_FF00, bold: true, outline: false)

    func testAWrongSlotPlansNoWriteEvenWithAFullStyleSnapshot() {
        XCTAssertEqual(SubtitleSizeRestore.plan(activeSlot: 1, transitioning: false, wantedSlot: 2, sp: 24, style: fullStyle),
                       .refuse(.refused(active: 1, wanted: 2)))
        XCTAssertEqual(SubtitleSizeRestore.plan(activeSlot: 3, transitioning: true, wantedSlot: 1, sp: 24, style: fullStyle),
                       .refuse(.refused(active: 3, wanted: 1)))
    }

    func testATransitionPlansNoWriteEvenWithAFullStyleSnapshot() {
        XCTAssertEqual(SubtitleSizeRestore.plan(activeSlot: 1, transitioning: true, wantedSlot: 1, sp: 24, style: fullStyle),
                       .refuse(.busy(active: 1)))
    }

    func testTheRequestedSlotPlansTheSizeAndTheWholeSnapshot() {
        XCTAssertEqual(SubtitleSizeRestore.plan(activeSlot: 2, transitioning: false, wantedSlot: 2, sp: 24, style: fullStyle),
                       .write(sp: 24, style: fullStyle))
        let partial = SubtitleStyleRestoreRequest(bold: false)
        XCTAssertEqual(SubtitleSizeRestore.plan(activeSlot: 2, transitioning: false, wantedSlot: 2, sp: 18, style: partial),
                       .write(sp: 18, style: partial), "a partial snapshot is written as asked")
    }

    func testNoStyleArgumentsPlanTheSizeOnly() {
        XCTAssertEqual(SubtitleSizeRestore.plan(activeSlot: 1, transitioning: false, wantedSlot: 1, sp: 18,
                                                style: SubtitleStyleRestoreRequest()),
                       .write(sp: 18, style: nil))
    }

    /// The size request needs both arguments; the style arguments alone never start a restore.
    func testTheSizeRequestNeedsItsSlotAndSize() {
        let d = UserDefaults(suiteName: "SubtitleSizeRestoreTests.\(UUID().uuidString)")!
        XCTAssertNil(SubtitleSizeRestore.parseRequest(defaults: d))
        d.set("1", forKey: SubtitleStyleRestoreRequest.boldKey)
        XCTAssertNil(SubtitleSizeRestore.parseRequest(defaults: d), "style arguments alone")
        d.set("24", forKey: "debug.subtitleSizeRestoreSp")
        XCTAssertNil(SubtitleSizeRestore.parseRequest(defaults: d), "no slot")
        d.set("x", forKey: "debug.subtitleSizeRestoreSlot")
        XCTAssertNil(SubtitleSizeRestore.parseRequest(defaults: d), "a slot that is not a number")
        d.set("2", forKey: "debug.subtitleSizeRestoreSlot")
        XCTAssertEqual(SubtitleSizeRestore.parseRequest(defaults: d)?.sp, 24)
        XCTAssertEqual(SubtitleSizeRestore.parseRequest(defaults: d)?.slot, 2)
    }
}
#endif
