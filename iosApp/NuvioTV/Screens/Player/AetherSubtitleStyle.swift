import CoreGraphics
import CoreText
import SharedCore
import SwiftUI
import UIKit

/// Aether (Phase 1), plan section 5: the app's subtitle style (Settings › Subtitles, the shared
/// `SubtitleStyleState`) mapped onto the text style `AetherSubtitleOverlay` draws. Pure, so it unit-tests
/// without a player (`AetherSubtitleStyleTests`).
///
/// It builds on `NativeSubtitleStyle` rather than copying it: the text colour, background, outline switch,
/// bold and size come through `NativeSubtitleStyle.Input`, and the size goes through the same
/// `NativeSubtitleStyle.relativeSize(sp:)` clamp (65…222 %). Because this overlay draws the text itself,
/// the three values CMTextMarkup has no key for apply here too: the outline colour, the outline width and
/// the bottom offset.
///
/// Mapping, for a drawing area `height` points tall (the full player view, 1080 on Apple TV):
/// - font: mpv's base `sub-font-size` 55 on its 720-line scale, times the relative size, so 18 sp at
///   1080 is 82.5 pt, the size the mpv route draws (mpv clamps 36…122 on that scale, which is the same
///   65…222 % band);
/// - outline: mpv's `sub-outline-size` (`max(1, Int(width × 1.5))` on the 720 scale, truncated as the
///   Android and tvOS mpv routes do), 0 when the outline is off, in `outlineARGB`;
/// - background: a box behind each cue whenever its alpha is not 0, outline on or off (the native
///   route's per-glyph box and the Android overlay's caption background; mpv's libass only boxes with the
///   outline off);
/// - bottom offset: the Android overlay rule (`PlayerEngine.android` `applySubtitleStyle`): a base
///   padding of 8 % × 2/3 of the height plus `bottomOffset / 1000` clamped to 0…0.2, the sum clamped to
///   0…0.4, and never less than the safe-area bottom inset. (The tvOS mpv route places the line with
///   `sub-pos` instead, about 20 pt lower at the default offset; the overlay follows the phone's own
///   overlay rule on purpose, and the safe-area floor dominates at small offsets on both.)
///
/// With Settings › Player › "Use Apple TV caption style" on (off by default, `AetherTuning`), `Input.system`
/// carries the Apple TV's own style (`SystemCaptionStyle`, Settings › Accessibility › Subtitles and
/// Captioning › Style) and it replaces the app's style; only the bottom offset stays the app's. That path:
/// - font: the style's face at 5 % of the picture height times its text size (the WebVTT base size AVKit
///   draws captions at), so 54 pt for a full-height 1080 picture at 100 %;
/// - edge: uniform draws a black outline ring 5 % of the font size wide (at least 1 pt); raised and
///   depressed draw a white and a black shadow on opposite sides (raised lit from the top left, depressed
///   the reverse, as ExoPlayer draws them); drop shadow draws one black shadow below;
/// - background: a box behind each line, a wrapped row included (`SystemLook.visualLines`); window: a
///   rounded box behind the whole cue, each only when its alpha is not 0.
/// - bitmap cues (PGS, DVB, DVD): scaled from their authored size by the text size, and on a picture
///   shorter than the disc's 16:9 canvas by the picture's share of it, so they come out as big as this
///   style's text (`AetherSubtitleLayout.bitmapScale`). On the app's style they keep their authored size.
nonisolated struct AetherSubtitleStyle: Equatable, Sendable {
    /// The settings the overlay needs: the native input plus what only a self-drawn overlay can apply.
    struct Input: Equatable, Sendable {
        var base: NativeSubtitleStyle.Input
        var outlineARGB: Int64
        var outlineWidth: Int
        var bottomOffset: Int
        /// The Apple TV caption style, set only while "Use Apple TV caption style" is on; it replaces
        /// every field above except `bottomOffset`. nil = the app's style.
        var system: SystemCaptionStyle? = nil

        static let `default` = Input(base: .default, outlineARGB: 0xFF00_0000, outlineWidth: 2, bottomOffset: 20)
    }

    /// One shadow copy of the glyphs, in points: an ARGB colour, an offset and a blur radius.
    struct Shadow: Equatable, Sendable {
        var argb: Int64
        var x: CGFloat
        var y: CGFloat
        var radius: CGFloat
    }

    /// What only the Apple TV caption style draws (`Input.system` set). nil on the app's style.
    struct SystemLook: Equatable, Sendable {
        var face: SystemCaptionStyle.Face
        /// The rounded box behind the whole cue; alpha 0 draws none.
        var windowARGB: Int64
        var windowCornerRadius: CGFloat
        /// Raised, depressed and drop shadow edges; empty for none and uniform.
        var shadows: [Shadow]

        var showsWindow: Bool { AetherSubtitleStyle.alpha(windowARGB) != 0 }
    }

    /// The WebVTT base font size on the Apple TV style: 5 % of the picture height.
    static let systemBaseFontFraction: Double = 0.05
    /// The uniform edge's width per point of font size, on the Apple TV style.
    static let systemOutlineFraction: Double = 0.05

    /// mpv's `sub-font-size` default on its 720-line scale.
    static let mpvBaseFontSize: Double = 55
    /// mpv's scale: subtitle sizes are given for a 720-line window.
    static let mpvScaleHeight: Double = 720
    /// `MPV_SUBTITLE_OUTLINE_SIZE_SCALE` (Android) and `MPVPlayerView.subtitleOutlineSize`.
    static let outlineWidthScale: Double = 1.5
    /// ExoPlayer's `SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION` (0.08) × 2/3, as the Android overlay.
    static let baseBottomPaddingFraction: Double = 0.08 * 2.0 / 3.0
    static let maxOffsetFraction: Double = 0.2
    static let maxBottomPaddingFraction: Double = 0.4

    var textARGB: Int64
    var backgroundARGB: Int64
    var outlineARGB: Int64
    var bold: Bool
    var fontPoints: CGFloat
    /// 0 = no outline.
    var outlinePoints: CGFloat
    /// From the bottom of the drawing area to the bottom of the lowest text cue.
    var bottomPadding: CGFloat
    /// Set when the Apple TV caption style is in charge (`Input.system`).
    var system: SystemLook? = nil
    /// The Apple TV text size (1 = 100 %) while its caption style is in charge; bitmap cues scale with it
    /// (`AetherSubtitleLayout.bitmapRects`). nil on the app's style: they keep their authored size.
    var textSize: CGFloat? = nil

    var showsBackground: Bool { Self.alpha(backgroundARGB) != 0 }

    static func input(from s: SubtitleStyleState) -> Input {
        Input(base: NativeSubtitleStyle.input(from: s), outlineARGB: s.outlineColor,
              outlineWidth: Int(s.outlineWidth), bottomOffset: Int(s.bottomOffset))
    }

    /// `pictureHeight` (the displayed video's height) sizes the Apple TV style only, clamped to `height`
    /// (a picture cropped by Fill or Zoom counts as the screen); nil or not positive = `height`. The app's
    /// style keeps mpv's scale, which follows the drawing area.
    static func resolve(_ i: Input, height: CGFloat, pictureHeight: CGFloat? = nil,
                        safeAreaBottom: CGFloat = 0) -> AetherSubtitleStyle {
        let h = max(0, Double(height))
        if let system = i.system {
            return resolveSystem(system, bottomOffset: i.bottomOffset, height: h, pictureHeight: pictureHeight,
                                 safeAreaBottom: safeAreaBottom)
        }
        return AetherSubtitleStyle(
            textARGB: i.base.textARGB,
            backgroundARGB: i.base.backgroundARGB,
            outlineARGB: i.outlineARGB,
            bold: i.base.bold,
            fontPoints: CGFloat(fontPoints(sp: i.base.fontSizeSp, height: h)),
            outlinePoints: CGFloat(outlinePoints(enabled: i.base.outlineEnabled, width: i.outlineWidth, height: h)),
            bottomPadding: max(max(0, safeAreaBottom), CGFloat(bottomPaddingFraction(bottomOffset: i.bottomOffset) * h))
        )
    }

    /// The Apple TV caption style's text style (see the type's comment). The bottom padding follows the
    /// same rule as the app's style.
    private static func resolveSystem(_ system: SystemCaptionStyle, bottomOffset: Int, height h: Double,
                                      pictureHeight: CGFloat?, safeAreaBottom: CGFloat) -> AetherSubtitleStyle {
        let picture = pictureHeight.map { min(h, Double($0)) }.flatMap { $0 > 0 && $0.isFinite ? $0 : nil } ?? h
        let font = systemFontPoints(relativeSize: system.relativeSize, pictureHeight: picture)
        return AetherSubtitleStyle(
            textARGB: system.textARGB,
            backgroundARGB: system.backgroundARGB,
            outlineARGB: 0xFF00_0000,
            bold: false,
            fontPoints: CGFloat(font),
            outlinePoints: CGFloat(systemOutlinePoints(edge: system.edge, fontPoints: font)),
            bottomPadding: max(max(0, safeAreaBottom), CGFloat(bottomPaddingFraction(bottomOffset: bottomOffset) * h)),
            system: SystemLook(
                face: system.face,
                windowARGB: system.windowARGB,
                windowCornerRadius: CGFloat(min(system.windowCornerRadius, font / 2)),
                shadows: edgeShadows(edge: system.edge, fontPoints: font)),
            textSize: CGFloat(SystemCaptionStyle.relativeSize(system.relativeSize)))
    }

    /// Font size on the Apple TV style: 5 % of the picture height times the text size.
    static func systemFontPoints(relativeSize: Double, pictureHeight: Double) -> Double {
        systemBaseFontFraction * max(0, pictureHeight) * SystemCaptionStyle.relativeSize(relativeSize)
    }

    /// The uniform edge's outline width on the Apple TV style: 5 % of the font size, at least 1 pt; 0 for
    /// every other edge.
    static func systemOutlinePoints(edge: SystemCaptionStyle.Edge, fontPoints: Double) -> Double {
        edge == .uniform ? max(1, fontPoints * systemOutlineFraction) : 0
    }

    /// The shadow copies of the raised, depressed and drop shadow edges for a font `f` points tall.
    /// Raised: white up and left, black down and right; depressed: the reverse; drop shadow: black below.
    static func edgeShadows(edge: SystemCaptionStyle.Edge, fontPoints f: Double) -> [Shadow] {
        let offset = CGFloat(f * 0.05), blur = CGFloat(f * 0.03)
        let white: Int64 = 0xFFFF_FFFF, black: Int64 = 0xFF00_0000
        switch edge {
        case .raised:
            return [Shadow(argb: white, x: -offset, y: -offset, radius: blur),
                    Shadow(argb: black, x: offset, y: offset, radius: blur)]
        case .depressed:
            return [Shadow(argb: black, x: -offset, y: -offset, radius: blur),
                    Shadow(argb: white, x: offset, y: offset, radius: blur)]
        case .dropShadow:
            return [Shadow(argb: black, x: 0, y: CGFloat(f * 0.08), radius: CGFloat(f * 0.06))]
        case .none, .uniform:
            return []
        }
    }

    /// Font size in points: 55 / 720 × height × the native relative size (65…222 %).
    static func fontPoints(sp: Int, height: Double) -> Double {
        mpvBaseFontSize / mpvScaleHeight * height * NativeSubtitleStyle.relativeSize(sp: sp) / 100
    }

    /// Outline width in points, 0 when off: mpv's truncated `max(1, Int(width × 1.5))` on the 720 scale.
    static func outlinePoints(enabled: Bool, width: Int, height: Double) -> Double {
        guard enabled else { return 0 }
        let mpvSize = Double(max(1, Int(Double(max(0, width)) * outlineWidthScale)))
        return mpvSize / mpvScaleHeight * height
    }

    /// The Android overlay's bottom padding fraction for a `bottomOffset` (0…200 on the phone).
    static func bottomPaddingFraction(bottomOffset: Int) -> Double {
        let offset = min(maxOffsetFraction, max(0, Double(bottomOffset) / 1000))
        return min(maxBottomPaddingFraction, max(0, baseBottomPaddingFraction + offset))
    }

    /// The offsets at which the outline copies of a glyph run are drawn: a ring at `width` points, dense
    /// enough that neighbouring copies sit at most about 1.5 pt apart (8 to 24 copies). Empty at width 0.
    static func outlineOffsets(width: CGFloat) -> [CGSize] {
        guard width > 0, width.isFinite else { return [] }
        let count = min(24, max(8, Int((2 * Double.pi * Double(width) / 1.5).rounded(.up))))
        return (0..<count).map { k in
            let angle = 2 * Double.pi * Double(k) / Double(count)
            return CGSize(width: Double(width) * cos(angle), height: Double(width) * sin(angle))
        }
    }

    static func alpha(_ argb: Int64) -> Int64 { (argb >> 24) & 0xFF }

    /// A SwiftUI colour from a `SubtitleColor` ARGB long, in sRGB.
    static func color(_ argb: Int64) -> Color {
        let c = NativeSubtitleStyle.argbComponents(argb)
        return Color(.sRGB, red: c[1], green: c[2], blue: c[3], opacity: c[0])
    }

    var textColor: Color { Self.color(textARGB) }
    var backgroundColor: Color { Self.color(backgroundARGB) }
    var outlineColor: Color { Self.color(outlineARGB) }
    /// The outline colour at full opacity; the ring's copies overlap, so the alpha is applied once to the
    /// composited ring (`outlineOpacity`), not to each copy.
    var opaqueOutlineColor: Color { Self.color(outlineARGB | 0xFF00_0000) }
    var outlineOpacity: Double { Double(Self.alpha(outlineARGB)) / 255 }
    /// The text colour at full opacity and its opacity, applied once to the text and its edge together
    /// on the Apple TV style, so the outline copies under a see-through fill do not show through it.
    var opaqueTextColor: Color { Self.color(textARGB | 0xFF00_0000) }
    var textOpacity: Double { Double(Self.alpha(textARGB)) / 255 }
}

extension AetherSubtitleStyle.SystemLook {
    /// The nearest CoreText weight SwiftUI and UIKit name (`UIFont.Weight.rawValue`; regular 0, medium
    /// 0.23, bold 0.4).
    static func snappedWeight(_ w: Double) -> Double {
        let weights: [Double] = [-0.8, -0.6, -0.4, 0, 0.23, 0.3, 0.4, 0.56, 0.62]
        return weights.min { abs($0 - w) < abs($1 - w) } ?? 0
    }

    /// The face at `size` points, one font for drawing and for line breaking, so they agree.
    static func ctFont(_ face: SystemCaptionStyle.Face, size: CGFloat) -> CTFont {
        switch face {
        case .system(let weight):
            return UIFont.systemFont(ofSize: size, weight: UIFont.Weight(rawValue: CGFloat(snappedWeight(weight))))
        case .named(let name):
            return CTFontCreateWithName(name as CFString, size, nil)
        }
    }

    /// The cue's rows (split at its line breaks, blank ones dropped), each broken where CoreText breaks it
    /// at `maxWidth` in `font`, so every line the viewer sees gets its own background box. A width that is
    /// not positive and finite breaks only at the line breaks.
    static func visualLines(_ text: String, font: CTFont, maxWidth: CGFloat) -> [String] {
        let rows = text.split(whereSeparator: \.isNewline).map(String.init)
            .filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }
        guard maxWidth > 0, maxWidth.isFinite else { return rows }
        var lines: [String] = []
        for row in rows {
            let attributed = NSAttributedString(string: row, attributes: [.font: font])
            let typesetter = CTTypesetterCreateWithAttributedString(attributed)
            let ns = attributed.string as NSString
            var start = 0
            while start < ns.length {
                let count = CTTypesetterSuggestLineBreak(typesetter, start, Double(maxWidth))
                guard count > 0 else { break }
                let line = ns.substring(with: NSRange(location: start, length: count))
                    .trimmingCharacters(in: .whitespaces)
                if !line.isEmpty { lines.append(line) }
                start += count
            }
        }
        return lines
    }
}

/// Where the overlay draws, in the overlay's own coordinates. Pure geometry, unit-tested with the style.
nonisolated enum AetherSubtitleLayout {
    /// The rect the picture occupies in a `container` for the picture shape `presentationSize`
    /// (`AetherDiagnostics.presentationSize`, already pixel-aspect corrected) under the Aspect mode:
    /// fit letterboxes, fill crops (the rect overflows the container), zoom sits halfway between (mpv's
    /// `panscan` 0.5), stretch fills the container. An unknown or degenerate shape is the container.
    static func videoRect(container: CGRect, presentationSize: CGSize?, mode: PlayerAspectMode) -> CGRect {
        guard let p = presentationSize, p.width > 0, p.height > 0, p.width.isFinite, p.height.isFinite,
              container.width > 0, container.height > 0 else { return container }
        let fit = min(container.width / p.width, container.height / p.height)
        let fill = max(container.width / p.width, container.height / p.height)
        let scale: CGFloat
        switch mode {
        case .stretch: return container
        case .fit: scale = fit
        case .fill: scale = fill
        case .zoom: scale = fit + (fill - fit) * 0.5
        }
        let w = p.width * scale, h = p.height * scale
        return CGRect(x: container.midX - w / 2, y: container.midY - h / 2, width: w, height: h)
    }

    /// The on-screen rect of a bitmap cue at its authored size. The cue's `normalizedRect` is [0, 1]
    /// against `canvasSize`, the PGS/DVB composition canvas, mapped onto `canvasRect`. When the picture
    /// overflows the container (fill, zoom), the cue is shifted back inside `container` if it fits, never
    /// scaled. The overlay draws `bitmapRects`, which also applies the Apple TV text size.
    static func bitmapRect(normalizedRect n: CGRect, canvasSize: CGSize, videoRect v: CGRect,
                           container: CGRect) -> CGRect {
        keepInside(authoredRect(normalizedRect: n, canvasSize: canvasSize, videoRect: v), container: container)
    }

    /// The on-screen rects of the bitmap cues on screen together. `textSize` nil (the app's style): each
    /// at its authored size, as `bitmapRect`. Otherwise (the Apple TV style) each is scaled from its
    /// authored size by `bitmapScale`. Cues in the lower half of the picture shrink or grow towards the
    /// bottom of the lowest of them and cues in the upper half towards the top of the highest, each half
    /// about its own horizontal centre, so a subtitle stays on the line the disc put it on and its lines
    /// keep their spacing. A half stops growing where it would no longer fit the container. Each rect is
    /// then kept inside the container as `bitmapRect` does.
    static func bitmapRects(_ cues: [(normalizedRect: CGRect, canvasSize: CGSize)], textSize: CGFloat?,
                            videoRect v: CGRect, container: CGRect) -> [CGRect] {
        guard let textSize else {
            return cues.map { bitmapRect(normalizedRect: $0.normalizedRect, canvasSize: $0.canvasSize,
                                         videoRect: v, container: container) }
        }
        let authored = cues.map { authoredRect(normalizedRect: $0.normalizedRect, canvasSize: $0.canvasSize, videoRect: v) }
        let scales = cues.map { bitmapScale(textSize: textSize, canvasSize: $0.canvasSize, videoRect: v, container: container) }
        var rects = authored
        let lower = authored.indices.filter { authored[$0].midY >= v.midY }
        let upper = authored.indices.filter { authored[$0].midY < v.midY }
        for (group, towardsBottom) in [(lower, true), (upper, false)] where !group.isEmpty {
            let bounds = group.dropFirst().reduce(authored[group[0]]) { $0.union(authored[$1]) }
            let fits = min(bounds.width > 0 ? container.width / bounds.width : 1,
                           bounds.height > 0 ? container.height / bounds.height : 1)
            let anchor = CGPoint(x: bounds.midX, y: towardsBottom ? bounds.maxY : bounds.minY)
            for i in group {
                let k = scales[i] > 1 ? max(1, min(scales[i], fits)) : scales[i]
                let r = authored[i]
                rects[i] = CGRect(x: anchor.x + (r.minX - anchor.x) * k, y: anchor.y + (r.minY - anchor.y) * k,
                                  width: r.width * k, height: r.height * k)
            }
        }
        return rects.map { keepInside($0, container: container) }
    }

    /// How much a bitmap cue is scaled from its authored size so it is as big as the same line of text:
    /// the text size times the picture's share of the canvas height. A disc authors its subtitles on a
    /// full 16:9 canvas whatever the film's shape, while a text cue is 5 % of the picture, so on a 2.39:1
    /// film letterboxed to 800 of 1080 lines a PGS line is drawn at 800/1080 of its authored size, the
    /// size its text would have. A picture cropped by Fill or Zoom counts as the container; a canvas no
    /// taller than the picture keeps its size. `textSize` 0 or invalid = 1.
    static func bitmapScale(textSize: CGFloat, canvasSize: CGSize, videoRect v: CGRect, container: CGRect) -> CGFloat {
        let canvas = canvasRect(canvasSize: canvasSize, videoRect: v)
        let picture = min(v.height, container.height)
        let share = canvas.height > 0 && picture > 0 && picture.isFinite ? min(1, picture / canvas.height) : 1
        let size = textSize.isFinite && textSize > 0 ? textSize : 1
        return size * share
    }

    /// The composition canvas on screen: `canvasSize` mapped width-aligned and centre-anchored onto
    /// `videoRect` (W2-A hand-over); a zero or degenerate canvas means canvas == video.
    static func canvasRect(canvasSize: CGSize, videoRect v: CGRect) -> CGRect {
        guard canvasSize.width > 0, canvasSize.height > 0, canvasSize.width.isFinite, canvasSize.height.isFinite
        else { return v }
        let h = canvasSize.height * v.width / canvasSize.width
        return CGRect(x: v.minX, y: v.midY - h / 2, width: v.width, height: h)
    }

    private static func authoredRect(normalizedRect n: CGRect, canvasSize: CGSize, videoRect v: CGRect) -> CGRect {
        let canvas = canvasRect(canvasSize: canvasSize, videoRect: v)
        return CGRect(x: canvas.minX + n.minX * canvas.width,
                      y: canvas.minY + n.minY * canvas.height,
                      width: n.width * canvas.width,
                      height: n.height * canvas.height)
    }

    private static func keepInside(_ rect: CGRect, container: CGRect) -> CGRect {
        var r = rect
        if r.width <= container.width {
            if r.minX < container.minX { r.origin.x = container.minX }
            if r.maxX > container.maxX { r.origin.x = container.maxX - r.width }
        }
        if r.height <= container.height {
            if r.minY < container.minY { r.origin.y = container.minY }
            if r.maxY > container.maxY { r.origin.y = container.maxY - r.height }
        }
        return r
    }
}
