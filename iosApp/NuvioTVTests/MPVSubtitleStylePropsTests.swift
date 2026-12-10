import XCTest
import SharedCore
@testable import NuvioTV

/// Spec S5 3.3 and 7 (wave W2 rows): the complete libmpv subtitle property set. Every result carries
/// every property; without track input every kind gives `sub-ass-override=no`, `sub-scale=1.0` and
/// `sub-pos` from the bottom offset; today's stored values give today's values, and only the finer
/// size steps and background alphas are new.
final class MPVSubtitleStylePropsTests: XCTestCase {

    private func input(text: Int64 = 0xFFFF_FFFF, bg: Int64 = 0, outlineARGB: Int64 = 0xFF00_0000,
                       outline: Bool = true, width: Int = 2, bold: Bool = false, sp: Int = 18,
                       offset: Int = 20, sdh: Bool = false) -> MPVSubtitleStyleProps.Input {
        .init(textARGB: text, backgroundARGB: bg, outlineARGB: outlineARGB, outlineEnabled: outline,
              outlineWidth: width, bold: bold, fontSizeSp: sp, bottomOffset: offset, stripSdh: sdh)
    }

    private var allKinds: [SubtitleTrackKind] { [.off, .text, .ass, .image, .unknown] }

    private func value(_ props: MPVSubtitleStyleProps, _ name: String) -> MPVSubtitleStyleProps.Value? {
        props.properties.first { $0.name == name }?.value
    }

    // MARK: - Completeness

    func testEveryResultCarriesEveryPropertyOnceInOrder() {
        XCTAssertEqual(MPVSubtitleStyleProps.propertyNames.count, 15)
        XCTAssertEqual(Set(MPVSubtitleStyleProps.propertyNames).count, 15)
        let styles = [input(), input(bg: 0x8000_0000, outline: false), input(bold: true, sp: 40, offset: 0, sdh: true),
                      input(text: -1, bg: 0x1A11_1827, sp: 6, offset: 2000)]
        for style in styles {
            for kind in allKinds {
                let names = MPVSubtitleStyleProps.resolve(style, kind: kind).properties.map(\.name)
                XCTAssertEqual(names, MPVSubtitleStyleProps.propertyNames, "\(kind)")
            }
        }
    }

    func testTheKindCasesListIsComplete() {
        XCTAssertEqual(Set(SubtitleTrackKind.entries), Set(allKinds), "a new kind needs a row here")
    }

    /// W2: no track input, so text, Off, unknown, image and ASS all give the same set.
    func testEveryKindGivesTheSameSetWithoutTrackInput() {
        for style in [input(), input(bg: 0x8000_0000, outline: false, sp: 24, offset: 120)] {
            let reference = MPVSubtitleStyleProps.resolve(style, kind: .text)
            XCTAssertEqual(reference.assOverride, "no")
            XCTAssertEqual(reference.scale, 1.0)
            XCTAssertEqual(reference.pos, MPVSubtitleStyleProps.pos(bottomOffset: style.bottomOffset))
            for kind in allKinds {
                XCTAssertEqual(MPVSubtitleStyleProps.resolve(style, kind: kind), reference, "\(kind)")
            }
        }
    }

    // MARK: - Today's values

    /// The default style, property by property: what `applySubtitleStyle` set before this stage, plus
    /// `sub-scale` 1.0 (mpv's own default).
    func testDefaultStyleExactSet() {
        let props = MPVSubtitleStyleProps.resolve(SubtitleStyleState.companion.DEFAULT, kind: .unknown)
        let expected: [(String, MPVSubtitleStyleProps.Value)] = [
            ("sub-ass-override", .string("no")),
            ("sub-scale", .double(1.0)),
            ("sub-color", .string("#FFFFFFFF")),
            ("sub-back-color", .string("#00000000")),
            ("sub-outline-color", .string("#FF000000")),
            ("sub-border-color", .string("#FF000000")),
            ("sub-border-style", .string("background-box")),
            ("sub-shadow-offset", .double(6.0)),
            ("sub-bold", .string("no")),
            ("sub-font-size", .int(55)),
            ("sub-outline-size", .int(3)),
            ("sub-border-size", .int(3)),
            ("sub-pos", .int(98)),
            ("sub-filter-sdh", .string("no")),
            ("sub-filter-sdh-harder", .string("no")),
        ]
        XCTAssertEqual(props.properties.map(\.name), expected.map(\.0))
        XCTAssertEqual(props.properties.map(\.value), expected.map(\.1))
        XCTAssertEqual(MPVSubtitleStyleProps.input(from: SubtitleStyleState.companion.DEFAULT), .default)
    }

    func testTheFourNamedSizesKeepTheirMpvSizes() {
        XCTAssertEqual(MPVSubtitleStyleProps.fontSize(sp: 14), 42)
        XCTAssertEqual(MPVSubtitleStyleProps.fontSize(sp: 18), 55)
        XCTAssertEqual(MPVSubtitleStyleProps.fontSize(sp: 24), 73)
        XCTAssertEqual(MPVSubtitleStyleProps.fontSize(sp: 30), 91)
    }

    /// F1: one border style for every style; the background alpha alone decides whether a box is seen.
    func testBackgroundAlwaysUsesTheBackgroundBox() {
        for alpha: Int64 in [0, 1, 26, 128, 255] {
            for outline in [true, false] {
                let props = MPVSubtitleStyleProps.resolve(input(bg: (alpha << 24) | 0x11_1827, outline: outline), kind: .text)
                XCTAssertEqual(props.borderStyle, "background-box", "alpha \(alpha) outline \(outline)")
                XCTAssertEqual(value(props, "sub-border-style"), .string("background-box"))
            }
        }
    }

    func testBoxMarginForEveryFontSize() {
        for sp in 12...40 {
            let font = MPVSubtitleStyleProps.fontSize(sp: sp)
            let expected = Double(max(2, Int((Double(font) / 10).rounded())))
            let props = MPVSubtitleStyleProps.resolve(input(sp: sp), kind: .text)
            XCTAssertEqual(props.shadowOffset, expected, "sp \(sp)")
            XCTAssertEqual(value(props, "sub-shadow-offset"), .double(expected))
        }
        XCTAssertEqual(MPVSubtitleStyleProps.boxMargin(fontSize: 36), 4)
        XCTAssertEqual(MPVSubtitleStyleProps.boxMargin(fontSize: 55), 6)
        XCTAssertEqual(MPVSubtitleStyleProps.boxMargin(fontSize: 122), 12)
    }

    func testBackgroundColourCarriesItsAlpha() {
        for (argb, text) in [(0x8000_0000 as Int64, "#80000000"), (0x1A00_0000, "#1A000000"), (0x0000_0000, "#00000000"),
                             (0xFF11_1827, "#FF111827")] {
            for outline in [true, false] {
                XCTAssertEqual(MPVSubtitleStyleProps.resolve(input(bg: argb, outline: outline), kind: .text).backColor, text)
            }
        }
    }

    func testOutlineOffZeroesOutlineAndBorderOnly() {
        let on = MPVSubtitleStyleProps.resolve(input(bg: 0x8000_0000, outline: true), kind: .text)
        XCTAssertEqual(on.outlineSize, 3)
        XCTAssertEqual(on.borderSize, 3)
        let off = MPVSubtitleStyleProps.resolve(input(bg: 0x8000_0000, outline: false), kind: .text)
        XCTAssertEqual(off.outlineSize, 0)
        XCTAssertEqual(off.borderSize, 0)
        XCTAssertEqual(off.borderStyle, on.borderStyle)
        XCTAssertEqual(off.shadowOffset, on.shadowOffset)
        XCTAssertEqual(off.backColor, on.backColor)
    }

    func testBoldStripSdhAndOutlineColour() {
        let props = MPVSubtitleStyleProps.resolve(input(outlineARGB: 0xFF11_2233, width: 4, bold: true, sdh: true), kind: .text)
        XCTAssertEqual(props.bold, true)
        XCTAssertEqual(value(props, "sub-bold"), .string("yes"))
        XCTAssertEqual(value(props, "sub-filter-sdh"), .string("yes"))
        XCTAssertEqual(value(props, "sub-filter-sdh-harder"), .string("yes"))
        XCTAssertEqual(props.outlineColor, "#FF112233")
        XCTAssertEqual(props.borderColor, "#FF112233")
        XCTAssertEqual(props.outlineSize, 6, "4 x 1.5")
        XCTAssertEqual(MPVSubtitleStyleProps.outlineSize(enabled: true, width: 0), 1, "never below 1 with the outline on")
    }

    func testBottomOffsetToSubPos() {
        XCTAssertEqual(MPVSubtitleStyleProps.pos(bottomOffset: 20), 98)
        XCTAssertEqual(MPVSubtitleStyleProps.pos(bottomOffset: 0), 100)
        XCTAssertEqual(MPVSubtitleStyleProps.pos(bottomOffset: 120), 88)
        XCTAssertEqual(MPVSubtitleStyleProps.pos(bottomOffset: 2000), 0)
        XCTAssertEqual(MPVSubtitleStyleProps.pos(bottomOffset: -50), 100)
    }

    // MARK: - Finer values (new in this stage)

    func testEverySizeOnTheScaleGivesADistinctIncreasingMpvSize() {
        let sizes = (12...40).map { MPVSubtitleStyleProps.fontSize(sp: $0) }
        XCTAssertEqual(sizes.first, 36)
        XCTAssertEqual(sizes.last, 122)
        for (a, b) in zip(sizes, sizes.dropFirst()) { XCTAssertLessThan(a, b) }
        XCTAssertEqual(MPVSubtitleStyleProps.fontSize(sp: 6), 36, "clamped below the band")
        XCTAssertEqual(MPVSubtitleStyleProps.fontSize(sp: 60), 122, "clamped above the band")
    }

    func testEveryOpacityMarkReachesMpvWithItsAlphaAndTint() {
        let marks: [Int64] = [0, 26, 51, 77, 102, 128, 153, 179, 204, 230, 255]
        for alpha in marks {
            let argb = (alpha << 24) | 0x11_1827
            let props = MPVSubtitleStyleProps.resolve(input(bg: argb, outline: false), kind: .text)
            XCTAssertEqual(props.backColor, String(format: "#%02llX111827", alpha))
            XCTAssertEqual(props.borderStyle, "background-box", "alpha \(alpha)")
        }
    }

    func testSignedColoursMapLikeTheirUnsignedForm() {
        XCTAssertEqual(MPVSubtitleStyleProps.colorString(-1), "#FFFFFFFF")
        XCTAssertEqual(MPVSubtitleStyleProps.colorString(0xFFFF_FFFF), "#FFFFFFFF")
        XCTAssertEqual(MPVSubtitleStyleProps.colorString(-16_777_216), "#FF000000")
    }

    /// Each result depends only on its inputs: a sequence of styles and kinds, then the first again.
    func testResultsAreIndependentOfThePreviousApply() {
        let a = input(bg: 0x4D00_0000, outline: false, sp: 22)
        let b = input(bold: true, sp: 31, offset: 0)
        let first = MPVSubtitleStyleProps.resolve(a, kind: .ass)
        _ = MPVSubtitleStyleProps.resolve(b, kind: .text)
        _ = MPVSubtitleStyleProps.resolve(a, kind: .off)
        _ = MPVSubtitleStyleProps.resolve(b, kind: .image)
        XCTAssertEqual(MPVSubtitleStyleProps.resolve(a, kind: .ass), first)
    }
}
