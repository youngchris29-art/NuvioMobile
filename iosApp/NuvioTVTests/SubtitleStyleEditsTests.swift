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

    /// Review r3 P2-2: the Style view's Bold and Outline switches send a toggle that flips the value
    /// stored when the press runs. Two presses with no view update in between (the view's captured
    /// style never changes here) restore the original value instead of losing the second press.
    func testTwoTogglesWithNoViewUpdateInBetweenRestoreTheOriginal() {
        for (bold, outline) in [(false, true), (true, false), (false, false), (true, true)] {
            let original = style(bold: bold, outline: outline)
            var stored = original
            var writes: [SubtitleStyleState] = []
            for edit in [SubtitleStyleEdit.ToggleBold(), SubtitleStyleEdit.ToggleBold(),
                         SubtitleStyleEdit.ToggleOutline(), SubtitleStyleEdit.ToggleOutline()] as [SubtitleStyleEdit] {
                SubtitleStyleEdits.apply(edit, read: { stored }, write: { stored = $0; writes.append($0) })
            }
            XCTAssertEqual(stored, original)
            XCTAssertEqual(writes.map(\.bold), [!bold, bold, bold, bold])
            XCTAssertEqual(writes.map(\.outlineEnabled), [outline, outline, !outline, outline])
        }
    }

    /// S5 W3 B2: the Settings page's Strip SDH switch sends the same kind of toggle. Two presses
    /// with no row redraw in between restore the original value; neither is lost.
    func testTwoStripSdhTogglesWithNoViewUpdateInBetweenRestoreTheOriginal() {
        for strip in [false, true] {
            let original = style(stripSdh: strip)
            var stored = original
            var writes: [Bool] = []
            for _ in 0..<2 {
                SubtitleStyleEdits.apply(SubtitleStyleEdit.ToggleStripSdh(), read: { stored },
                                         write: { stored = $0; writes.append($0.stripSdh) })
            }
            XCTAssertEqual(stored, original)
            XCTAssertEqual(writes, [!strip, strip])
        }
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

    /// The eleven fields of a style, by name, as plain values.
    private func fields(_ s: SubtitleStyleState) -> [String: AnyHashable] {
        [
            "textColor": s.textColor, "backgroundColor": s.backgroundColor, "outlineColor": s.outlineColor,
            "outlineEnabled": s.outlineEnabled, "outlineWidth": s.outlineWidth, "bold": s.bold,
            "fontSizeSp": s.fontSizeSp, "bottomOffset": s.bottomOffset, "stripSdh": s.stripSdh,
            "useForcedSubtitles": s.useForcedSubtitles, "showOnlyPreferredLanguages": s.showOnlyPreferredLanguages,
        ]
    }

    /// Applies `edit` to `base` through the seam and returns every write.
    private func writes(_ edit: SubtitleStyleEdit, from base: SubtitleStyleState) -> [SubtitleStyleState] {
        var out: [SubtitleStyleState] = []
        SubtitleStyleEdits.apply(edit, read: { base }, write: { out.append($0) })
        return out
    }

    /// The six Settings rows' edits, each through the seam: exactly one write, the changed field holds
    /// the new value, and every one of the other ten fields equals the input. The base uses
    /// non-default values in every field so no edit can match by accident.
    func testEachSettingsEditWritesOnceAndChangesOnlyItsField() {
        let base = SubtitleStyleState(textColor: 0xFF00_FFFF, backgroundColor: 0x0011_1827, outlineColor: 0xFF11_2233,
                                      outlineEnabled: true, outlineWidth: 4, bold: false, fontSizeSp: 21,
                                      bottomOffset: 120, stripSdh: false, useForcedSubtitles: true,
                                      showOnlyPreferredLanguages: true)
        XCTAssertEqual(fields(base).count, 11, "every field of SubtitleStyleState is listed")
        let cases: [(name: String, edit: SubtitleStyleEdit, field: String, value: AnyHashable)] = [
            ("text color", SubtitleStyleEdit.SetTextColor(argb: 0xFFFF_FF00), "textColor", Int64(0xFFFF_FF00)),
            ("size", SubtitleStyleEdit.SetSize(sp: 24), "fontSizeSp", Int32(24)),
            ("size above the band", SubtitleStyleEdit.SetSize(sp: 60), "fontSizeSp", Int32(40)),
            ("background 10 %", SubtitleStyleEdit.SetOpacityMark(k: 1), "backgroundColor", Int64(0x1A11_1827)),
            ("background 50 % (old Semi)", SubtitleStyleEdit.SetOpacityMark(k: 5), "backgroundColor", Int64(0x8011_1827)),
            ("background 100 % (old Solid)", SubtitleStyleEdit.SetOpacityMark(k: 10), "backgroundColor", Int64(0xFF11_1827)),
            ("bold", SubtitleStyleEdit.SetBold(enabled: true), "bold", true),
            ("outline", SubtitleStyleEdit.SetOutline(enabled: false), "outlineEnabled", false),
            ("strip SDH", SubtitleStyleEdit.SetStripSdh(enabled: true), "stripSdh", true),
        ]
        let input = fields(base)
        for c in cases {
            let written = writes(c.edit, from: base)
            XCTAssertEqual(written.count, 1, "\(c.name): exactly one write")
            guard let result = written.first else { continue }
            var expected = input
            expected[c.field] = c.value
            XCTAssertEqual(fields(result), expected, "\(c.name): only \(c.field) changes")
        }
    }

    /// A Settings edit that changes nothing writes nothing: a size or mark that is already stored, the
    /// colour already stored (signed or unsigned), a toggle already in that state.
    func testSettingsEditsThatChangeNothingWriteNothing() {
        let base = SubtitleStyleState(textColor: 0xFFFF_FFFF, backgroundColor: 0x8000_0000, outlineColor: 0xFF00_0000,
                                      outlineEnabled: true, outlineWidth: 2, bold: true, fontSizeSp: 40,
                                      bottomOffset: 20, stripSdh: true, useForcedSubtitles: false,
                                      showOnlyPreferredLanguages: false)
        let noOps: [(String, SubtitleStyleEdit)] = [
            ("same size", SubtitleStyleEdit.SetSize(sp: 40)),
            ("size above the band, already at the top", SubtitleStyleEdit.SetSize(sp: 60)),
            ("size +, at the top", SubtitleStyleEdit.SizeStep(delta: 1)),
            ("same mark", SubtitleStyleEdit.SetOpacityMark(k: 5)),
            ("same colour", SubtitleStyleEdit.SetTextColor(argb: 0xFFFF_FFFF)),
            ("same colour, signed", SubtitleStyleEdit.SetTextColor(argb: -1)),
            ("bold already on", SubtitleStyleEdit.SetBold(enabled: true)),
            ("outline already on", SubtitleStyleEdit.SetOutline(enabled: true)),
            ("strip SDH already on", SubtitleStyleEdit.SetStripSdh(enabled: true)),
        ]
        for (name, edit) in noOps {
            XCTAssertEqual(writes(edit, from: base).count, 0, name)
        }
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
