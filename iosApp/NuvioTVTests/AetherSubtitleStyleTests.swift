import CoreGraphics
import CoreText
import XCTest
import SharedCore
@testable import NuvioTV

/// Aether (Phase 1), plan section 5: the subtitle style mapped onto the overlay's text style
/// (`AetherSubtitleStyle`) and the overlay geometry (`AetherSubtitleLayout`).
final class AetherSubtitleStyleTests: XCTestCase {

    private func input(text: Int64 = 0xFFFF_FFFF, bg: Int64 = 0, outline: Bool = true, bold: Bool = false,
                       sp: Int = 18, outlineARGB: Int64 = 0xFF00_0000, outlineWidth: Int = 2,
                       bottomOffset: Int = 20) -> AetherSubtitleStyle.Input {
        .init(base: .init(textARGB: text, backgroundARGB: bg, outlineEnabled: outline, bold: bold, fontSizeSp: sp),
              outlineARGB: outlineARGB, outlineWidth: outlineWidth, bottomOffset: bottomOffset)
    }

    // MARK: Mapping

    func testInputFromSharedStateCarriesEveryField() {
        let s = SubtitleStyleState(textColor: 0xFFFF_FF00, backgroundColor: 0x8000_0000, outlineColor: 0xFF11_2233,
                                   outlineEnabled: false, outlineWidth: 4, bold: true, fontSizeSp: 24,
                                   bottomOffset: 120, stripSdh: false, useForcedSubtitles: false,
                                   showOnlyPreferredLanguages: false)
        let i = AetherSubtitleStyle.input(from: s)
        XCTAssertEqual(i.base, NativeSubtitleStyle.input(from: s), "the native input is reused as is")
        XCTAssertEqual(i.outlineARGB, 0xFF11_2233)
        XCTAssertEqual(i.outlineWidth, 4)
        XCTAssertEqual(i.bottomOffset, 120)
        XCTAssertEqual(AetherSubtitleStyle.input(from: SubtitleStyleState.companion.DEFAULT), .default)
    }

    func testDefaultsAt1080() {
        let s = AetherSubtitleStyle.resolve(.default, height: 1080)
        XCTAssertEqual(s.fontPoints, 82.5, accuracy: 0.001, "55 / 720 x 1080 at 100 %")
        XCTAssertEqual(s.outlinePoints, 4.5, accuracy: 0.001, "2 x 1.5 = 3 on the 720 scale")
        XCTAssertEqual(s.bottomPadding, (0.08 * 2 / 3 + 0.02) * 1080, accuracy: 0.001)
        XCTAssertEqual(s.textARGB, 0xFFFF_FFFF)
        XCTAssertEqual(s.outlineARGB, 0xFF00_0000)
        XCTAssertFalse(s.showsBackground)
        XCTAssertFalse(s.bold)
    }

    func testSizeUsesTheNativeClamp() {
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(sp: 30, height: 720), 55 * NativeSubtitleStyle.relativeSize(sp: 30) / 100,
                       accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(sp: 1, height: 720), 55 * 0.65, accuracy: 0.001, "65 % floor")
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(sp: 200, height: 720), 55 * 2.22, accuracy: 0.001, "222 % ceiling")
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(sp: 18, height: 2160), 165, accuracy: 0.001, "scales with height")
    }

    func testOutlineColourAndWidthApply() {
        let wide = AetherSubtitleStyle.resolve(input(outlineARGB: 0x8033_6699, outlineWidth: 5), height: 720)
        XCTAssertEqual(wide.outlinePoints, 7, accuracy: 0.001, "Int(5 x 1.5) = 7, truncated as mpv")
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(outlineWidth: 3), height: 720).outlinePoints, 4,
                       accuracy: 0.001)
        XCTAssertEqual(wide.outlineOpacity, 128.0 / 255, accuracy: 0.0001, "alpha applied once to the ring")
        XCTAssertEqual(wide.outlineARGB, 0x8033_6699)
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(outlineWidth: 0), height: 720).outlinePoints, 1,
                       accuracy: 0.001, "mpv's minimum of 1 while the outline is on")
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(outline: false, outlineWidth: 5), height: 720).outlinePoints, 0,
                       "off draws no outline")
    }

    func testOutlineOffsetsRingAtTheWidth() {
        XCTAssertTrue(AetherSubtitleStyle.outlineOffsets(width: 0).isEmpty)
        XCTAssertTrue(AetherSubtitleStyle.outlineOffsets(width: .nan).isEmpty)
        let thin = AetherSubtitleStyle.outlineOffsets(width: 1)
        XCTAssertEqual(thin.count, 8, "at least eight copies")
        let wide = AetherSubtitleStyle.outlineOffsets(width: 20)
        XCTAssertEqual(wide.count, 24, "at most twenty-four")
        for o in AetherSubtitleStyle.outlineOffsets(width: 4.5) {
            XCTAssertEqual(hypot(o.width, o.height), 4.5, accuracy: 0.0001)
        }
    }

    func testBottomOffsetFollowsTheAndroidOverlayRuleAndTheSafeArea() {
        let base = 0.08 * 2.0 / 3.0
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: 0), base, accuracy: 1e-9)
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: 100), base + 0.1, accuracy: 1e-9)
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: 500), base + 0.2, accuracy: 1e-9,
                       "offset clamped to 0.2")
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: -50), base, accuracy: 1e-9)
        let s = AetherSubtitleStyle.resolve(input(bottomOffset: 0), height: 1080, safeAreaBottom: 90)
        XCTAssertEqual(s.bottomPadding, 90, "never inside the safe area")
        let raised = AetherSubtitleStyle.resolve(input(bottomOffset: 200), height: 1080, safeAreaBottom: 60)
        XCTAssertEqual(raised.bottomPadding, (base + 0.2) * 1080, accuracy: 0.001)
    }

    func testBackgroundBoxAndColours() {
        let semi = AetherSubtitleStyle.resolve(input(bg: 0x8000_0000), height: 1080)
        XCTAssertTrue(semi.showsBackground)
        XCTAssertTrue(AetherSubtitleStyle.resolve(input(bg: 0xFF00_0000, outline: false), height: 1080).showsBackground)
        XCTAssertFalse(AetherSubtitleStyle.resolve(input(bg: 0x00FF_FFFF), height: 1080).showsBackground,
                       "alpha 0 is no box whatever the colour")
        XCTAssertEqual(AetherSubtitleStyle.alpha(0x80FF_FFFF), 0x80)
        XCTAssertTrue(AetherSubtitleStyle.resolve(input(bold: true), height: 1080).bold)
    }

    // MARK: Apple TV caption style ("Use Apple TV caption style", off by default)

    private func system(text: Int64 = 0xFFFF_FFFF, bg: Int64 = 0, window: Int64 = 0x8000_0000,
                        radius: Double = 8, size: Double = 1, edge: SystemCaptionStyle.Edge = .none,
                        face: SystemCaptionStyle.Face = .system(weight: 0.23)) -> SystemCaptionStyle {
        SystemCaptionStyle(textARGB: text, backgroundARGB: bg, windowARGB: window, windowCornerRadius: radius,
                           relativeSize: size, edge: edge, face: face)
    }

    private func onSystem(_ s: SystemCaptionStyle, bottomOffset: Int = 20) -> AetherSubtitleStyle.Input {
        var i = input(bottomOffset: bottomOffset)
        i.system = s
        return i
    }

    /// Option off: the input carries no system style and resolves exactly as before.
    func testOptionOffKeepsTheAppStyle() {
        XCTAssertNil(AetherSubtitleStyle.Input.default.system)
        XCTAssertNil(AetherSubtitleStyle.input(from: SubtitleStyleState.companion.DEFAULT).system)
        let app = AetherSubtitleStyle.resolve(.default, height: 1080)
        XCTAssertNil(app.system)
        XCTAssertEqual(AetherSubtitleStyle.resolve(.default, height: 1080, pictureHeight: 800), app,
                       "the picture height sizes only the Apple TV style")
    }

    func testSystemStyleReplacesTheAppStyleButKeepsTheOffset() {
        var i = input(text: 0xFFFF_0000, bg: 0xFF00_00FF, bold: true, sp: 40, bottomOffset: 120)
        i.system = system(text: 0xFF00_FF00, bg: 0x8011_2233)
        let s = AetherSubtitleStyle.resolve(i, height: 1080)
        XCTAssertEqual(s.textARGB, 0xFF00_FF00)
        XCTAssertEqual(s.backgroundARGB, 0x8011_2233)
        XCTAssertFalse(s.bold, "the face sets the weight")
        XCTAssertEqual(s.fontPoints, 54, accuracy: 0.001, "the app's size is ignored")
        XCTAssertEqual(s.bottomPadding, AetherSubtitleStyle.resolve(input(bottomOffset: 120), height: 1080).bottomPadding,
                       "the app's bottom offset still places it")
    }

    func testSystemFontIsFivePercentOfThePictureTimesTheTextSize() {
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system()), height: 1080).fontPoints, 54, accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(size: 1.5)), height: 1080).fontPoints, 81,
                       accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system()), height: 1080, pictureHeight: 804).fontPoints,
                       40.2, accuracy: 0.001, "a 2.39:1 picture on a 1080 screen")
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system()), height: 1080, pictureHeight: 1500).fontPoints,
                       54, accuracy: 0.001, "a cropped picture counts as the screen")
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system()), height: 1080, pictureHeight: 0).fontPoints,
                       54, accuracy: 0.001, "no picture yet: the screen")
        XCTAssertEqual(AetherSubtitleStyle.systemFontPoints(relativeSize: 10, pictureHeight: 1080), 216,
                       accuracy: 0.001, "clamped to 400 %")
    }

    func testUniformEdgeIsAnOutlineRing() {
        let uniform = AetherSubtitleStyle.resolve(onSystem(system(edge: .uniform)), height: 1080)
        XCTAssertEqual(uniform.outlinePoints, 2.7, accuracy: 0.001, "5 % of 54 pt")
        XCTAssertEqual(uniform.system?.shadows, [])
        XCTAssertEqual(AetherSubtitleStyle.systemOutlinePoints(edge: .uniform, fontPoints: 10), 1, "at least 1 pt")
        for edge in [SystemCaptionStyle.Edge.none, .raised, .depressed, .dropShadow] {
            XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(edge: edge)), height: 1080).outlinePoints, 0,
                           "\(edge)")
        }
    }

    /// Raised and depressed draw a light and a dark shadow on opposite sides, mirrored between the two.
    func testRaisedAndDepressedAreLitFromOppositeSides() {
        let white: Int64 = 0xFFFF_FFFF, black: Int64 = 0xFF00_0000
        let raised = AetherSubtitleStyle.edgeShadows(edge: .raised, fontPoints: 40)
        let depressed = AetherSubtitleStyle.edgeShadows(edge: .depressed, fontPoints: 40)
        XCTAssertNotEqual(raised, depressed)
        XCTAssertEqual(raised, [.init(argb: white, x: -2, y: -2, radius: 1.2), .init(argb: black, x: 2, y: 2, radius: 1.2)],
                       "raised: light above and left, dark below and right")
        XCTAssertEqual(depressed, [.init(argb: black, x: -2, y: -2, radius: 1.2), .init(argb: white, x: 2, y: 2, radius: 1.2)],
                       "depressed: the reverse")
        XCTAssertEqual(AetherSubtitleStyle.edgeShadows(edge: .dropShadow, fontPoints: 50),
                       [.init(argb: black, x: 0, y: 4, radius: 3)], "one dark shadow straight down")
        XCTAssertEqual(AetherSubtitleStyle.edgeShadows(edge: .none, fontPoints: 50), [])
        XCTAssertEqual(AetherSubtitleStyle.edgeShadows(edge: .uniform, fontPoints: 50), [])
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(edge: .raised)), height: 1080).system?.shadows,
                       AetherSubtitleStyle.edgeShadows(edge: .raised, fontPoints: 54))
    }

    func testSystemBackgroundWindowAndOpacity() {
        XCTAssertTrue(AetherSubtitleStyle.resolve(onSystem(system(bg: 0x8000_0000)), height: 1080).showsBackground)
        XCTAssertFalse(AetherSubtitleStyle.resolve(onSystem(system(bg: 0x00FF_FFFF)), height: 1080).showsBackground,
                       "alpha 0 is no box whatever the colour")
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system()), height: 1080).system?.showsWindow, true)
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(window: 0x00FF_FFFF)), height: 1080).system?.showsWindow,
                       false)
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(radius: 100)), height: 1080)
            .system?.windowCornerRadius ?? 0, 27, accuracy: 0.001, "never rounder than half the font size")
        let faded = AetherSubtitleStyle.resolve(onSystem(system(text: 0x80FF_FF00)), height: 1080)
        XCTAssertEqual(faded.textOpacity, 128.0 / 255, accuracy: 0.0001, "applied once to the text and its edge")
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(face: .named("Courier"))), height: 1080).system?.face,
                       .named("Courier"))
    }

    func testSystemWeightSnapsToTheNearestNamedWeight() {
        typealias Look = AetherSubtitleStyle.SystemLook
        XCTAssertEqual(Look.snappedWeight(0.23), 0.23, "medium")
        XCTAssertEqual(Look.snappedWeight(0.1), 0, "regular")
        XCTAssertEqual(Look.snappedWeight(0.37), 0.4, "nearer bold than semibold")
        XCTAssertEqual(Look.snappedWeight(-1), -0.8, "ultra light")
        XCTAssertEqual(Look.snappedWeight(1), 0.62, "black")
    }

    /// Each line the viewer sees gets its own box: rows split at line breaks, a long row broken where
    /// CoreText breaks it, and nothing lost or added.
    func testVisualLinesBreakWrappedRowsIntoTheirOwnLines() {
        typealias Look = AetherSubtitleStyle.SystemLook
        let font = Look.ctFont(.system(weight: 0.23), size: 54)
        XCTAssertEqual(Look.visualLines("One\nTwo", font: font, maxWidth: 1800), ["One", "Two"])
        XCTAssertEqual(Look.visualLines("A\n\n  \nB", font: font, maxWidth: 1800), ["A", "B"], "blank rows dropped")
        XCTAssertEqual(Look.visualLines("No width given", font: font, maxWidth: .infinity), ["No width given"])
        let row = "I never thought I would see the day when the whole city stood still for one song"
        let wrapped = Look.visualLines(row, font: font, maxWidth: 900)
        XCTAssertGreaterThan(wrapped.count, 1, "too wide for 900 pt at 54 pt")
        XCTAssertEqual(wrapped.joined(separator: " "), row, "every word kept, in order")
        for line in wrapped {
            let width = CTLineGetTypographicBounds(
                CTLineCreateWithAttributedString(NSAttributedString(string: line, attributes: [.font: font])),
                nil, nil, nil)
            XCTAssertLessThanOrEqual(width, 900, "\(line)")
        }
        XCTAssertEqual(Look.visualLines(row + "\nShort", font: font, maxWidth: 900).last, "Short",
                       "a wrapped row and a short row each keep their own lines")
    }

    @MainActor
    func testOverlaySettingsChangeKeepsTheSystemStyle() {
        let model = AetherSubtitleOverlayModel(timeSource: SubtitleOverlayManualClock())
        model.setSystemStyle(system(size: 2))
        model.setStyle(SubtitleStyleState.companion.DEFAULT)
        XCTAssertEqual(model.styleInput.system, system(size: 2), "an app settings change keeps the Apple TV style")
        model.setSystemStyle(nil)
        XCTAssertEqual(model.styleInput, AetherSubtitleStyle.input(from: SubtitleStyleState.companion.DEFAULT),
                       "turning it off goes back to the app's style")
    }

    // MARK: Geometry

    private let screen = CGRect(x: 0, y: 0, width: 1920, height: 1080)

    /// Spec S5 2.2, 8.2: a 10 % box is drawn, with its alpha and tint, outline on or off.
    func testTenPercentBoxIsDrawn() {
        for outline in [true, false] {
            let s = AetherSubtitleStyle.resolve(input(bg: 0x1A11_1827, outline: outline), height: 1080)
            XCTAssertTrue(s.showsBackground, "outline \(outline)")
            XCTAssertEqual(s.backgroundARGB, 0x1A11_1827)
            XCTAssertEqual(AetherSubtitleStyle.alpha(s.backgroundARGB), 26)
        }
        XCTAssertFalse(AetherSubtitleStyle.resolve(input(bg: 0x0011_1827), height: 1080).showsBackground,
                       "alpha 0 is Off whatever the tint")
    }

    /// Spec S5 2.4: the 12…40 scale is 55…183 pt at 1080, every step distinct; the Settings preview
    /// draws the same rule at 360 points tall (27.5 pt at Medium, 61 pt at 222 %).
    func testSizeScaleAt1080AndInThePreview() {
        let points = (12...40).map { AetherSubtitleStyle.fontPoints(sp: $0, height: 1080) }
        XCTAssertEqual(points.first ?? 0, 55.275, accuracy: 0.001, "67 %")
        XCTAssertEqual(points.last ?? 0, 183.15, accuracy: 0.001, "222 %")
        for (a, b) in zip(points, points.dropFirst()) { XCTAssertLessThan(a, b) }
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(sp: 18, height: 360), 27.5, accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(sp: 40, height: 360), 61.05, accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(sp: 40, height: 360),
                       AetherSubtitleStyle.fontPoints(sp: 40, height: 1080) * 360 / 1080, accuracy: 0.001,
                       "true proportion")
    }

    func testVideoRectPerAspectMode() {
        let scope = CGSize(width: 1920, height: 800)
        let fit = AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .fit)
        XCTAssertEqual(fit, CGRect(x: 0, y: 140, width: 1920, height: 800))
        let fill = AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .fill)
        XCTAssertEqual(fill.height, 1080, accuracy: 0.001)
        XCTAssertEqual(fill.width, 2592, accuracy: 0.001)
        XCTAssertEqual(fill.midX, 960, accuracy: 0.001)
        let zoom = AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .zoom)
        XCTAssertEqual(zoom.height, 940, accuracy: 0.001, "halfway between 800 and 1080")
        XCTAssertEqual(AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .stretch), screen)
        XCTAssertEqual(AetherSubtitleLayout.videoRect(container: screen, presentationSize: nil, mode: .fit), screen)
        XCTAssertEqual(AetherSubtitleLayout.videoRect(container: screen, presentationSize: .zero, mode: .fill), screen)
        let fourByThree = AetherSubtitleLayout.videoRect(container: screen, presentationSize: CGSize(width: 4, height: 3),
                                                         mode: .fit)
        XCTAssertEqual(fourByThree, CGRect(x: 240, y: 0, width: 1440, height: 1080), "pillarboxed")
    }

    func testBitmapRectIsWidthAlignedAndCentredOnTheVideo() {
        let video = CGRect(x: 0, y: 140, width: 1920, height: 800)
        // A 1920x1080 PGS canvas on a 1920x800 picture: the canvas overhangs it by 140 each side.
        let n = CGRect(x: 0.25, y: 0.9, width: 0.5, height: 0.05)
        let r = AetherSubtitleLayout.bitmapRect(normalizedRect: n, canvasSize: CGSize(width: 1920, height: 1080),
                                                videoRect: video, container: screen)
        XCTAssertEqual(r.minX, 480, accuracy: 0.001)
        XCTAssertEqual(r.width, 960, accuracy: 0.001)
        XCTAssertEqual(r.minY, 0 + 0.9 * 1080, accuracy: 0.001, "canvas top = 540 - 540")
        XCTAssertEqual(r.height, 54, accuracy: 0.001)
        // Unknown canvas: canvas == video.
        let u = AetherSubtitleLayout.bitmapRect(normalizedRect: n, canvasSize: .zero, videoRect: video, container: screen)
        XCTAssertEqual(u, CGRect(x: 480, y: 140 + 720, width: 960, height: 40))
        // Half-width canvas (720 wide) scales by the video width.
        let small = AetherSubtitleLayout.bitmapRect(normalizedRect: CGRect(x: 0, y: 0, width: 1, height: 1),
                                                    canvasSize: CGSize(width: 960, height: 400),
                                                    videoRect: video, container: screen)
        XCTAssertEqual(small, video)
    }

    func testBitmapRectStaysOnScreenWhenThePictureOverflows() {
        let fill = CGRect(x: -336, y: 0, width: 2592, height: 1080)
        let r = AetherSubtitleLayout.bitmapRect(normalizedRect: CGRect(x: 0.0, y: 0.9, width: 0.3, height: 0.05),
                                                canvasSize: .zero, videoRect: fill, container: screen)
        XCTAssertEqual(r.minX, 0, accuracy: 0.001, "shifted back inside the screen")
        XCTAssertEqual(r.width, 0.3 * 2592, accuracy: 0.001, "never scaled")
        let below = AetherSubtitleLayout.bitmapRect(normalizedRect: CGRect(x: 0.4, y: 0.98, width: 0.2, height: 0.1),
                                                    canvasSize: .zero, videoRect: fill, container: screen)
        XCTAssertEqual(below.maxY, 1080, accuracy: 0.001)
    }


    // MARK: Bitmap size

    private func assertRect(_ r: CGRect, _ e: CGRect, _ message: String = "", line: UInt = #line) {
        XCTAssertEqual(r.minX, e.minX, accuracy: 0.01, message, line: line)
        XCTAssertEqual(r.minY, e.minY, accuracy: 0.01, message, line: line)
        XCTAssertEqual(r.width, e.width, accuracy: 0.01, message, line: line)
        XCTAssertEqual(r.height, e.height, accuracy: 0.01, message, line: line)
    }

    private let canvas1080 = CGSize(width: 1920, height: 1080)

    func testTextSizeComesFromTheSystemStyle() {
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(size: 0.5)), height: 1080).textSize ?? 0, 0.5,
                       accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.resolve(onSystem(system(size: 0)), height: 1080).textSize ?? 0, 1,
                       accuracy: 0.001, "an unset size is 100 %")
        XCTAssertNil(AetherSubtitleStyle.resolve(.default, height: 1080).textSize, "the app's style leaves pictures alone")
        XCTAssertNil(AetherSubtitleStyle.resolve(input(sp: 40), height: 1080).textSize, "the app's Size does not reach pictures")
    }

    /// Option off: picture subtitles are drawn exactly as before, even on a wide picture.
    func testBitmapsKeepTheirAuthoredSizeOnTheAppStyle() {
        let scope = CGRect(x: 0, y: 140, width: 1920, height: 800)
        let cues = [(normalizedRect: CGRect(x: 0.25, y: 0.9, width: 0.5, height: 0.05), canvasSize: canvas1080),
                    (normalizedRect: CGRect(x: 0.4, y: 0.05, width: 0.2, height: 0.05), canvasSize: canvas1080)]
        let r = AetherSubtitleLayout.bitmapRects(cues, textSize: nil, videoRect: scope, container: screen)
        for (i, cue) in cues.enumerated() {
            assertRect(r[i], AetherSubtitleLayout.bitmapRect(normalizedRect: cue.normalizedRect, canvasSize: canvas1080,
                                                             videoRect: scope, container: screen))
        }
    }

    func testBitmapsShrinkWithTheTextSizeTowardsTheirOwnLine() {
        // Two lines of one bottom subtitle and a sign at the top, on a full 16:9 picture, at 50 %.
        let cues = [(normalizedRect: CGRect(x: 0.3, y: 0.80, width: 0.4, height: 0.05), canvasSize: canvas1080),
                    (normalizedRect: CGRect(x: 0.25, y: 0.86, width: 0.5, height: 0.05), canvasSize: canvas1080),
                    (normalizedRect: CGRect(x: 0.4, y: 0.05, width: 0.2, height: 0.05), canvasSize: canvas1080)]
        let r = AetherSubtitleLayout.bitmapRects(cues, textSize: 0.5, videoRect: screen, container: screen)
        assertRect(r[1], CGRect(x: 720, y: 955.8, width: 480, height: 27), "the bottom line keeps its bottom edge")
        XCTAssertEqual(r[1].maxY, 0.91 * 1080, accuracy: 0.01)
        assertRect(r[0], CGRect(x: 768, y: 923.4, width: 384, height: 27), "the line above keeps its place relative to it")
        assertRect(r[2], CGRect(x: 864, y: 54, width: 192, height: 27), "a top cue keeps its top edge")
        // At 100 % on a 16:9 picture nothing moves.
        let same = AetherSubtitleLayout.bitmapRects(cues, textSize: 1, videoRect: screen, container: screen)
        for (i, cue) in cues.enumerated() {
            assertRect(same[i], AetherSubtitleLayout.bitmapRect(normalizedRect: cue.normalizedRect, canvasSize: canvas1080,
                                                                videoRect: screen, container: screen))
        }
    }

    func testBitmapsOnAWidePictureAreAsBigAsItsText() {
        // A 2.39:1 film letterboxed to 800 pt: text is 5 % of 800, so a disc's 16:9 canvas draws at 800/1080.
        let scope = CGRect(x: 0, y: 140, width: 1920, height: 800)
        XCTAssertEqual(AetherSubtitleLayout.bitmapScale(textSize: 1, canvasSize: canvas1080, videoRect: scope,
                                                        container: screen), 800.0 / 1080, accuracy: 0.0001)
        let cue = (normalizedRect: CGRect(x: 0.25, y: 0.9, width: 0.5, height: 0.05), canvasSize: canvas1080)
        let r = AetherSubtitleLayout.bitmapRects([cue], textSize: 1, videoRect: scope, container: screen)[0]
        XCTAssertEqual(r.height, 40, accuracy: 0.01, "54 authored × 800/1080")
        XCTAssertEqual(r.width, 960 * 800 / 1080, accuracy: 0.01)
        XCTAssertEqual(r.midX, 960, accuracy: 0.01)
        XCTAssertEqual(r.maxY, 1026, accuracy: 0.01, "still on the disc's line")
        XCTAssertEqual(AetherSubtitleLayout.bitmapScale(textSize: 0.5, canvasSize: canvas1080, videoRect: scope,
                                                        container: screen), 400.0 / 1080, accuracy: 0.0001)
        XCTAssertEqual(AetherSubtitleLayout.bitmapScale(textSize: 1, canvasSize: .zero, videoRect: scope, container: screen),
                       1, accuracy: 0.0001, "a canvas that is the picture keeps its size")
        XCTAssertEqual(AetherSubtitleLayout.bitmapScale(textSize: 1, canvasSize: CGSize(width: 1920, height: 800),
                                                        videoRect: screen, container: screen),
                       1, accuracy: 0.0001, "a canvas shorter than the picture is not grown")
        let fill = CGRect(x: -336, y: 0, width: 2592, height: 1080)
        XCTAssertEqual(AetherSubtitleLayout.bitmapScale(textSize: 1, canvasSize: canvas1080, videoRect: fill,
                                                        container: screen), 1080.0 / 1458, accuracy: 0.0001,
                       "a cropped picture counts as the screen, as it does for text")
        XCTAssertEqual(AetherSubtitleLayout.bitmapScale(textSize: 0, canvasSize: canvas1080, videoRect: screen,
                                                        container: screen), 1, accuracy: 0.0001, "an unset size is 100 %")
    }

    func testBitmapsGrowOnlyWhileTheyFitTheScreen() {
        let cue = (normalizedRect: CGRect(x: 0.25, y: 0.85, width: 0.5, height: 0.1), canvasSize: canvas1080)
        let r = AetherSubtitleLayout.bitmapRects([cue], textSize: 4, videoRect: screen, container: screen)[0]
        assertRect(r, CGRect(x: 0, y: 810, width: 1920, height: 216), "capped at 2× where it fills the width")
        XCTAssertTrue(AetherSubtitleLayout.bitmapRects([], textSize: 0.5, videoRect: screen, container: screen).isEmpty)
    }
}
