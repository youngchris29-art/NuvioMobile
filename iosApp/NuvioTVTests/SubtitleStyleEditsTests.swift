import XCTest
import SharedCore
@testable import NuvioTV

/// Spec S5 6.1 and 8.2: every subtitle style press reduces from the repository's CURRENT published
/// style through `SubtitleStyleReducer`, and writes only when the result differs. Plus the shown
/// values of the Settings Size and Background rows (`SubtitleStyleLabels`, spec 2.1, 2.2).
@MainActor
final class SubtitleStyleEditsTests: XCTestCase {

    private func style(sp: Int32 = 18, background: Int64 = 0, text: Int64 = 0xFFFF_FFFF, bold: Bool = false,
                       outline: Bool = true, stripSdh: Bool = false) -> SubtitleStyleState {
        SubtitleStyleState(textColor: text, backgroundColor: background, outlineColor: 0xFF00_0000,
                           outlineEnabled: outline, outlineWidth: 2, bold: bold, fontSizeSp: sp,
                           bottomOffset: 20, stripSdh: stripSdh, useForcedSubtitles: false,
                           showOnlyPreferredLanguages: false)
    }

    // MARK: - The seam

    func testPressReducesFromWhatReadReturnsWhenItRuns() {
        var stored = style(sp: 18)
        var writes: [SubtitleStyleState] = []
        func press(_ edit: SubtitleStyleEdit) {
            SubtitleStyleEdits.apply(edit, read: { stored }, write: { stored = $0; writes.append($0) })
        }
        press(SubtitleStyleEdit.SizeStep(delta: 1))
        XCTAssertEqual(stored.fontSizeSp, 19)
        // The store moved on behind the caller's back (a pull's reload): the next press steps from it.
        stored = style(sp: 30)
        press(SubtitleStyleEdit.SizeStep(delta: 1))
        XCTAssertEqual(stored.fontSizeSp, 31, "the press must read the current value, not a cached one")
        XCTAssertEqual(writes.map(\.fontSizeSp), [19, 31])
    }

    func testNoWriteWhenThePressChangesNothing() {
        var writes = 0
        let atMax = style(sp: 40)
        XCTAssertNil(SubtitleStyleEdits.apply(SubtitleStyleEdit.SizeStep(delta: 1), read: { atMax }, write: { _ in writes += 1 }))
        let off = style(background: 0)
        XCTAssertNil(SubtitleStyleEdits.apply(SubtitleStyleEdit.OpacityStep(delta: -1), read: { off }, write: { _ in writes += 1 }))
        XCTAssertNil(SubtitleStyleEdits.apply(SubtitleStyleEdit.SetBold(enabled: false), read: { off }, write: { _ in writes += 1 }))
        XCTAssertNil(SubtitleStyleEdits.apply(SubtitleStyleEdit.SetTextColor(argb: 0xFFFF_FFFF), read: { off }, write: { _ in writes += 1 }))
        XCTAssertNil(SubtitleStyleEdits.apply(SubtitleStyleEdit.SetSize(sp: 18), read: { off }, write: { _ in writes += 1 }))
        XCTAssertEqual(writes, 0)
    }

    func testNoStyleLoadedWritesNothing() {
        var writes = 0
        XCTAssertNil(SubtitleStyleEdits.apply(SubtitleStyleEdit.SizeStep(delta: 1), read: { nil }, write: { _ in writes += 1 }))
        XCTAssertEqual(writes, 0)
    }

    /// The six Settings rows' edits, each through the seam: one write, only its own field changed.
    func testEachSettingsEditChangesOnlyItsField() throws {
        let base = style(sp: 18, background: 0x0011_1827)
        func applied(_ edit: SubtitleStyleEdit) throws -> SubtitleStyleState {
            try XCTUnwrap(SubtitleStyleEdits.apply(edit, read: { base }, write: { _ in }))
        }
        XCTAssertEqual(try applied(SubtitleStyleEdit.SetTextColor(argb: 0xFFFF_FF00)).textColor, 0xFFFF_FF00)
        XCTAssertEqual(try applied(SubtitleStyleEdit.SetSize(sp: 24)).fontSizeSp, 24)
        XCTAssertEqual(try applied(SubtitleStyleEdit.SetSize(sp: 60)).fontSizeSp, 40, "a list size is clamped to 12…40")
        XCTAssertEqual(try applied(SubtitleStyleEdit.SetOpacityMark(k: 1)).backgroundColor, 0x1A11_1827, "10 % keeps the tint")
        XCTAssertEqual(try applied(SubtitleStyleEdit.SetOpacityMark(k: 5)).backgroundColor, 0x8011_1827, "50 % is the old Semi alpha")
        XCTAssertEqual(try applied(SubtitleStyleEdit.SetOpacityMark(k: 10)).backgroundColor, 0xFF11_1827, "100 % is the old Solid alpha")
        XCTAssertTrue(try applied(SubtitleStyleEdit.SetBold(enabled: true)).bold)
        XCTAssertFalse(try applied(SubtitleStyleEdit.SetOutline(enabled: false)).outlineEnabled)
        XCTAssertTrue(try applied(SubtitleStyleEdit.SetStripSdh(enabled: true)).stripSdh)
        let sized = try applied(SubtitleStyleEdit.SetSize(sp: 24))
        XCTAssertEqual(sized.backgroundColor, base.backgroundColor)
        XCTAssertEqual(sized.textColor, base.textColor)
        XCTAssertEqual(sized.outlineEnabled, base.outlineEnabled)
        XCTAssertEqual(sized.bottomOffset, base.bottomOffset)
    }

    // MARK: - Through the real repository (spec 8.2)

    /// Set the repository, then `SizeStep(+1)` reads 19; a second press steps from the published 19.
    /// Restores the active profile's style afterwards.
    func testPressThroughTheRepositoryStepsFromThePublishedValue() throws {
        let repo = PlayerSettingsRepository.shared
        repo.ensureLoaded()
        func published() -> SubtitleStyleState? { (repo.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle }
        let original = try XCTUnwrap(published())
        defer { repo.setSubtitleStyle(style: original) }

        repo.setSubtitleStyle(style: original.doCopy(
            textColor: original.textColor, backgroundColor: original.backgroundColor,
            outlineColor: original.outlineColor, outlineEnabled: original.outlineEnabled,
            outlineWidth: original.outlineWidth, bold: original.bold, fontSizeSp: 18,
            bottomOffset: original.bottomOffset, stripSdh: original.stripSdh,
            useForcedSubtitles: original.useForcedSubtitles,
            showOnlyPreferredLanguages: original.showOnlyPreferredLanguages))
        XCTAssertEqual(published()?.fontSizeSp, 18)

        SubtitleStyleEdits.apply(SubtitleStyleEdit.SizeStep(delta: 1))
        XCTAssertEqual(published()?.fontSizeSp, 19)
        SubtitleStyleEdits.apply(SubtitleStyleEdit.SizeStep(delta: 1))
        XCTAssertEqual(published()?.fontSizeSp, 20, "the second press steps from the published 19")
        XCTAssertEqual(published()?.textColor, original.textColor, "a size press keeps the other fields")
    }

    // MARK: - Shown values

    func testSizeLabels() {
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 18), "100% · Medium")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 14), "78% · Small")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 24), "133% · Large")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 30), "167% · X-Large")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 19), "106%")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 12), "67%")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 40), "222%")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 6), "67%", "a stored value below the band shows the drawn size")
        XCTAssertEqual(SubtitleStyleLabels.size(sp: 60), "222%", "a stored value above the band shows the drawn size")
    }

    func testSizeListOptionsAndSelection() {
        let options = SubtitleStyleLabels.sizeOptions
        XCTAssertEqual(options.count, 29)
        XCTAssertEqual(options.first, "12")
        XCTAssertEqual(options.last, "40")
        XCTAssertEqual(Set(options.map(SubtitleStyleLabels.sizeOptionLabel)).count, 29, "every size reads differently")
        XCTAssertEqual(SubtitleStyleLabels.sizeSelection(sp: 18), "18")
        XCTAssertEqual(SubtitleStyleLabels.sizeSelection(sp: 6), "12", "the checked row is the drawn size")
        XCTAssertEqual(SubtitleStyleLabels.sizeSelection(sp: 60), "40")
        XCTAssertEqual(SubtitleStyleLabels.sizeOptionLabel("18"), "100% · Medium")
    }

    func testBackgroundLabels() {
        XCTAssertEqual(SubtitleStyleLabels.background(argb: 0x0000_0000), "Off")
        XCTAssertEqual(SubtitleStyleLabels.background(argb: 0x0011_1827), "Off", "a tinted transparent box is Off")
        XCTAssertEqual(SubtitleStyleLabels.background(argb: 0x8000_0000), "50%", "the old Semi")
        XCTAssertEqual(SubtitleStyleLabels.background(argb: 0xFF00_0000), "100%", "the old Solid")
        XCTAssertEqual(SubtitleStyleLabels.background(argb: 0x8C00_0000), "55%", "a between-marks alpha shows its own value")
        XCTAssertEqual(SubtitleStyleLabels.background(argb: 0x0100_0000), "1%")
        XCTAssertEqual(SubtitleStyleLabels.background(argb: 0x1A00_0000), "10%")
        XCTAssertEqual(SubtitleStyleLabels.background(argb: -16_777_216), "100%", "signed opaque black")
    }

    func testBackgroundListOptionsAndSelection() {
        XCTAssertEqual(SubtitleStyleLabels.backgroundMarks, [0, 26, 51, 77, 102, 128, 153, 179, 204, 230, 255])
        let onMark = SubtitleStyleLabels.backgroundOptions(argb: 0x8000_0000)
        XCTAssertEqual(onMark, ["0", "26", "51", "77", "102", "128", "153", "179", "204", "230", "255"])
        XCTAssertEqual(onMark.map(SubtitleStyleLabels.backgroundOptionLabel),
                       ["Off", "10%", "20%", "30%", "40%", "50%", "60%", "70%", "80%", "90%", "100%"])
        XCTAssertEqual(SubtitleStyleLabels.backgroundSelection(argb: 0x8000_0000), "128")

        let between = SubtitleStyleLabels.backgroundOptions(argb: 0x8C00_0000)
        XCTAssertEqual(between.count, 12, "a between-marks value is kept as its own row")
        XCTAssertEqual(between[6], "140", "sorted between 50 % and 60 %")
        XCTAssertEqual(SubtitleStyleLabels.backgroundSelection(argb: 0x8C00_0000), "140")
        XCTAssertEqual(SubtitleStyleLabels.backgroundOptionLabel("140"), "55%")

        XCTAssertEqual(SubtitleStyleLabels.backgroundMark(option: "0"), 0)
        XCTAssertEqual(SubtitleStyleLabels.backgroundMark(option: "128"), 5)
        XCTAssertEqual(SubtitleStyleLabels.backgroundMark(option: "255"), 10)
        XCTAssertNil(SubtitleStyleLabels.backgroundMark(option: "140"), "the kept row writes nothing")
        XCTAssertNil(SubtitleStyleLabels.backgroundMark(option: "x"))
    }
}
