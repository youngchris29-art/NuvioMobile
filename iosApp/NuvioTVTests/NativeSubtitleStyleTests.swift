import AVFoundation
import CoreMedia
import XCTest
@testable import NuvioTV

/// P4 (A9): the app subtitle style mapped onto CMTextMarkup attributes for the native engine.
final class NativeSubtitleStyleTests: XCTestCase {
    private let fg = kCMTextMarkupAttribute_ForegroundColorARGB as String
    private let cbg = kCMTextMarkupAttribute_CharacterBackgroundColorARGB as String
    private let edge = kCMTextMarkupAttribute_CharacterEdgeStyle as String
    private let bold = kCMTextMarkupAttribute_BoldStyle as String
    private let size = kCMTextMarkupAttribute_RelativeFontSize as String

    private func input(text: Int64 = 0xFFFF_FFFF, bg: Int64 = 0, outline: Bool = true, bold: Bool = false, sp: Int = 18) -> NativeSubtitleStyle.Input {
        .init(textARGB: text, backgroundARGB: bg, outlineEnabled: outline, bold: bold, fontSizeSp: sp)
    }

    func testDefaults() {
        let a = NativeSubtitleStyle.attributes(input())
        XCTAssertEqual(a[fg] as? [Double], [1, 1, 1, 1])
        XCTAssertNil(a[cbg])
        XCTAssertEqual(a[edge] as? String, kCMTextMarkupCharacterEdgeStyle_Uniform as String)
        XCTAssertNil(a[bold])
        XCTAssertNil(a[size])
    }

    func testOutlineOffWithBackground() {
        let a = NativeSubtitleStyle.attributes(input(bg: 0x8000_0000, outline: false))
        XCTAssertEqual(a[edge] as? String, kCMTextMarkupCharacterEdgeStyle_None as String)
        let c = try! XCTUnwrap(a[cbg] as? [Double])
        XCTAssertEqual(c.count, 4)
        XCTAssertEqual(c[0], 0.502, accuracy: 0.002)
        XCTAssertEqual(c[1], 0); XCTAssertEqual(c[2], 0); XCTAssertEqual(c[3], 0)
    }

    func testSizes() {
        XCTAssertEqual(NativeSubtitleStyle.attributes(input(sp: 36))[size] as? Double, 200)
        XCTAssertEqual(NativeSubtitleStyle.attributes(input(sp: 6))[size] as? Double, 65)
        XCTAssertEqual(NativeSubtitleStyle.attributes(input(sp: 60))[size] as? Double, 222)
        XCTAssertNil(NativeSubtitleStyle.attributes(input(sp: 18))[size])
    }

    func testBold() {
        let a = NativeSubtitleStyle.attributes(input(bold: true))
        XCTAssertEqual((a[bold] as AnyObject) as? NSNumber, kCFBooleanTrue as NSNumber)
    }

    /// Spec S5 2.2, 8.2: a finer background opacity reaches the per-glyph box with its alpha and tint.
    func testBackgroundAlphaIsCarriedAtThirtyPercent() throws {
        let a = NativeSubtitleStyle.attributes(input(bg: 0x4D11_1827))
        let c = try XCTUnwrap(a[cbg] as? [Double])
        XCTAssertEqual(c[0], 77.0 / 255.0, accuracy: 0.0001, "30 % is alpha 77")
        XCTAssertEqual(c[1], 0x11 / 255.0, accuracy: 0.0001)
        XCTAssertEqual(c[2], 0x18 / 255.0, accuracy: 0.0001)
        XCTAssertEqual(c[3], 0x27 / 255.0, accuracy: 0.0001)
        let ten = try XCTUnwrap(NativeSubtitleStyle.attributes(input(bg: 0x1A00_0000))[cbg] as? [Double])
        XCTAssertEqual(ten[0], 26.0 / 255.0, accuracy: 0.0001, "10 % is alpha 26")
        XCTAssertNil(NativeSubtitleStyle.attributes(input(bg: 0x0011_1827))[cbg], "alpha 0 is Off whatever the tint")
    }

    /// Spec S5 2.1: every size on the 12…40 scale gives its own relative size, 67 % to 222 %, and the
    /// four named sizes keep theirs.
    func testEverySizeOnTheScaleIsDistinct() {
        let sizes = (12...40).map { NativeSubtitleStyle.relativeSize(sp: $0) }
        XCTAssertEqual(sizes.first, 67)
        XCTAssertEqual(sizes.last, 222)
        for (a, b) in zip(sizes, sizes.dropFirst()) { XCTAssertLessThan(a, b) }
        XCTAssertEqual(NativeSubtitleStyle.attributes(input(sp: 40))[size] as? Double, 222)
        XCTAssertEqual(NativeSubtitleStyle.attributes(input(sp: 19))[size] as? Double, 106)
        XCTAssertEqual(NativeSubtitleStyle.relativeSize(sp: 14), 78)
        XCTAssertEqual(NativeSubtitleStyle.relativeSize(sp: 24), 133)
        XCTAssertEqual(NativeSubtitleStyle.relativeSize(sp: 30), 167)
        XCTAssertEqual(NativeSubtitleStyle.logLine(input(bg: 0x4D00_0000, sp: 40)),
                       "[Subs] style rule fg=#FFFFFFFF bg=#4D000000 edge=uniform bold=0 size=222%")
    }

    func testRulesAndLog() {
        XCTAssertEqual(NativeSubtitleStyle.rules(input()).count, 1)
        XCTAssertEqual(NativeSubtitleStyle.logLine(input(text: 0xFFFF_FF00, bold: true, sp: 24)),
                       "[Subs] style rule fg=#FFFFFF00 bg=#00000000 edge=uniform bold=1 size=133%")
    }
}
