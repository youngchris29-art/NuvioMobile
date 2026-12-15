import CoreText
import XCTest
@testable import NuvioTV

/// The Apple TV subtitle style read from MediaAccessibility (`SystemCaptionStyle`): the pure mapping, and
/// a live read that must always give something drawable.
final class SystemCaptionStyleTests: XCTestCase {

    func testColourAndOpacityFoldIntoOneARGB() {
        XCTAssertEqual(SystemCaptionStyle.argb(components: [1, 1, 1, 1], opacity: 1), 0xFFFF_FFFF)
        XCTAssertEqual(SystemCaptionStyle.argb(components: [0, 0, 0, 1], opacity: 0.5), 0x8000_0000)
        XCTAssertEqual(SystemCaptionStyle.argb(components: [1, 1, 0, 1], opacity: 0), 0x00FF_FF00,
                       "opacity 0 keeps the colour but draws nothing")
        XCTAssertEqual(SystemCaptionStyle.argb(components: [0, 1, 1, 0.5], opacity: 0.5), 0x4000_FFFF,
                       "colour alpha times opacity")
        XCTAssertEqual(SystemCaptionStyle.argb(components: [1, 0.5], opacity: 1), 0x80FF_FFFF, "grey + alpha")
        XCTAssertEqual(SystemCaptionStyle.argb(components: [0.5], opacity: 1), 0xFF80_8080, "grey only")
        XCTAssertEqual(SystemCaptionStyle.argb(components: [], opacity: 1), 0, "no components: nothing")
        XCTAssertEqual(SystemCaptionStyle.argb(components: [2, -1, .nan, 1], opacity: .infinity), 0xFFFF_0000,
                       "clamped; invalid values count as 0, an invalid opacity as 1")
    }

    func testEdgeRawValues() {
        XCTAssertEqual(SystemCaptionStyle.edge(rawValue: 0), .none, "undefined")
        XCTAssertEqual(SystemCaptionStyle.edge(rawValue: 1), .none)
        XCTAssertEqual(SystemCaptionStyle.edge(rawValue: 2), .raised)
        XCTAssertEqual(SystemCaptionStyle.edge(rawValue: 3), .depressed)
        XCTAssertEqual(SystemCaptionStyle.edge(rawValue: 4), .uniform)
        XCTAssertEqual(SystemCaptionStyle.edge(rawValue: 5), .dropShadow)
        XCTAssertEqual(SystemCaptionStyle.edge(rawValue: 99), .none)
    }

    func testRelativeSizeAndCornerRadius() {
        XCTAssertEqual(SystemCaptionStyle.relativeSize(1.5), 1.5)
        XCTAssertEqual(SystemCaptionStyle.relativeSize(0), 1, "unset")
        XCTAssertEqual(SystemCaptionStyle.relativeSize(-2), 1)
        XCTAssertEqual(SystemCaptionStyle.relativeSize(.nan), 1)
        XCTAssertEqual(SystemCaptionStyle.relativeSize(0.1), 0.25)
        XCTAssertEqual(SystemCaptionStyle.relativeSize(9), 4)
        XCTAssertEqual(SystemCaptionStyle.cornerRadius(8), 8)
        XCTAssertEqual(SystemCaptionStyle.cornerRadius(-3), 0)
        XCTAssertEqual(SystemCaptionStyle.cornerRadius(.infinity), 0)
    }

    func testFaceFromThePostScriptName() {
        XCTAssertEqual(SystemCaptionStyle.face(postScriptName: ".SFUI-Medium", weight: 0.23), .system(weight: 0.23))
        XCTAssertEqual(SystemCaptionStyle.face(postScriptName: "", weight: .nan), .system(weight: 0.23),
                       "no name: the system font, medium when the weight is unreadable")
        XCTAssertEqual(SystemCaptionStyle.face(postScriptName: ".SFUI-Bold", weight: 3), .system(weight: 1))
        XCTAssertEqual(SystemCaptionStyle.face(postScriptName: "Courier", weight: 0), .named("Courier"))
    }

    /// The live read gives values the overlay can draw: sizes clamped and finite, colours in 32 bits, and a
    /// named face CoreText can open. It checks bounds only, never a value worked out from the same read.
    func testLiveReadIsDrawable() {
        let s = SystemCaptionStyle.read()
        XCTAssertTrue(s.relativeSize.isFinite)
        XCTAssertGreaterThanOrEqual(s.relativeSize, 0.25)
        XCTAssertLessThanOrEqual(s.relativeSize, 4)
        XCTAssertTrue(s.windowCornerRadius.isFinite)
        XCTAssertGreaterThanOrEqual(s.windowCornerRadius, 0)
        for argb in [s.textARGB, s.backgroundARGB, s.windowARGB] {
            XCTAssertGreaterThanOrEqual(argb, 0)
            XCTAssertLessThanOrEqual(argb, 0xFFFF_FFFF)
        }
        switch s.face {
        case .system(let weight):
            XCTAssertGreaterThanOrEqual(weight, -1)
            XCTAssertLessThanOrEqual(weight, 1)
        case .named(let name):
            XCTAssertFalse(name.isEmpty)
            let font = AetherSubtitleStyle.SystemLook.ctFont(s.face, size: 54)
            XCTAssertEqual(CTFontGetSize(font), 54, accuracy: 0.001, "the named face opens at the asked size")
        }
    }

    /// The default (what tvOS shows with nothing customised) draws white medium text on a half-black window.
    func testDefaultIsWhiteMediumTextOnAHalfBlackWindow() {
        let d = SystemCaptionStyle.default
        XCTAssertEqual(d.textARGB, 0xFFFF_FFFF)
        XCTAssertEqual(d.windowARGB, 0x8000_0000)
        XCTAssertEqual(d.relativeSize, 1)
        XCTAssertEqual(d.face, .system(weight: 0.23))
    }
}
