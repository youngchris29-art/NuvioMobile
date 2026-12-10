import SharedCore

/// Spec S5 3.3: the COMPLETE set of libmpv subtitle style properties for one (style, selected
/// subtitle kind). Pure, so it unit-tests without a player (`MPVSubtitleStylePropsTests`). The mpv
/// controller's `applySubtitleStyle()` sets every property of one result, on the main thread, so the
/// last apply always leaves the set for the latest style, whatever ran before it.
///
/// Wave W2: no track input and no Styled Subtitle Size yet, so every kind gives the same result:
/// `sub-ass-override=no` (styled ASS keeps its authored look, as before), `sub-scale=1.0` and `sub-pos`
/// from the bottom offset. The kind is already a parameter so W5 can add its ASS branch without
/// changing the callers' shape.
///
/// The formulas are the ones `MPVPlayerView` used before this stage, which match
/// `PlayerEngine.android`'s `applySubtitleStyle` (sizes on mpv's 720-line scale):
/// - `sub-font-size` = `Int(sp × 55 / 18)` clamped 36…122 (the 12…40 sp band the three players share;
///   every sp in it maps to a distinct value);
/// - `sub-outline-size` = `sub-border-size` = `max(1, Int(width × 1.5))`, 0 with the outline off;
/// - `sub-border-style` is always `background-box` (S5-fix F1): one box behind the caption, the outline
///   kept; the background alpha alone decides whether a box is seen (alpha 0 draws none), so the style
///   never switches while playing. `sub-shadow-offset` is the box margin, `max(2, round(font / 10))`;
/// - colours as `#AARRGGBB`, the alpha byte included, so a finer background opacity reaches mpv as is;
/// - `sub-pos` = `100 − bottomOffset / 10` clamped 0…100.
nonisolated struct MPVSubtitleStyleProps: Equatable, Sendable {
    /// One property value, in the libmpv format it is set with.
    enum Value: Equatable, Sendable {
        case string(String)
        case int(Int64)
        case double(Double)
    }

    /// Every property one result carries, in the order the controller sets them.
    static let propertyNames: [String] = [
        "sub-ass-override",
        "sub-scale",
        "sub-color",
        "sub-back-color",
        "sub-outline-color",
        "sub-border-color",
        "sub-border-style",
        "sub-shadow-offset",
        "sub-bold",
        "sub-font-size",
        "sub-outline-size",
        "sub-border-size",
        "sub-pos",
        "sub-filter-sdh",
        "sub-filter-sdh-harder",
    ]

    var assOverride: String
    var scale: Double
    var color: String
    var backColor: String
    var outlineColor: String
    var borderColor: String
    var borderStyle: String
    var shadowOffset: Double
    var bold: Bool
    var fontSize: Int64
    var outlineSize: Int64
    var borderSize: Int64
    var pos: Int64
    var filterSdh: Bool
    var filterSdhHarder: Bool

    /// The values as the controller sets them, one entry per `propertyNames` entry, in that order.
    var properties: [(name: String, value: Value)] {
        [
            ("sub-ass-override", .string(assOverride)),
            ("sub-scale", .double(scale)),
            ("sub-color", .string(color)),
            ("sub-back-color", .string(backColor)),
            ("sub-outline-color", .string(outlineColor)),
            ("sub-border-color", .string(borderColor)),
            ("sub-border-style", .string(borderStyle)),
            ("sub-shadow-offset", .double(shadowOffset)),
            ("sub-bold", .string(bold ? "yes" : "no")),
            ("sub-font-size", .int(fontSize)),
            ("sub-outline-size", .int(outlineSize)),
            ("sub-border-size", .int(borderSize)),
            ("sub-pos", .int(pos)),
            ("sub-filter-sdh", .string(filterSdh ? "yes" : "no")),
            ("sub-filter-sdh-harder", .string(filterSdhHarder ? "yes" : "no")),
        ]
    }

    /// The style's values as plain numbers, so the rule is testable without building a shared state.
    struct Input: Equatable, Sendable {
        var textARGB: Int64
        var backgroundARGB: Int64
        var outlineARGB: Int64
        var outlineEnabled: Bool
        var outlineWidth: Int
        var bold: Bool
        var fontSizeSp: Int
        var bottomOffset: Int
        var stripSdh: Bool

        static let `default` = Input(textARGB: 0xFFFF_FFFF, backgroundARGB: 0, outlineARGB: 0xFF00_0000,
                                     outlineEnabled: true, outlineWidth: 2, bold: false, fontSizeSp: 18,
                                     bottomOffset: 20, stripSdh: false)
    }

    static func input(from s: SubtitleStyleState) -> Input {
        Input(textARGB: s.textColor, backgroundARGB: s.backgroundColor, outlineARGB: s.outlineColor,
              outlineEnabled: s.outlineEnabled, outlineWidth: Int(s.outlineWidth), bold: s.bold,
              fontSizeSp: Int(s.fontSizeSp), bottomOffset: Int(s.bottomOffset), stripSdh: s.stripSdh)
    }

    /// The complete property set for `style` with the selected subtitle `kind` (W2: the result is the
    /// same for every kind; `.unknown` is what the controller passes until W5 reads the track).
    static func resolve(_ style: Input, kind: SubtitleTrackKind) -> MPVSubtitleStyleProps {
        let outline = outlineSize(enabled: style.outlineEnabled, width: style.outlineWidth)
        let font = fontSize(sp: style.fontSizeSp)
        return MPVSubtitleStyleProps(
            assOverride: "no",
            scale: 1.0,
            color: colorString(style.textARGB),
            backColor: colorString(style.backgroundARGB),
            outlineColor: colorString(style.outlineARGB),
            borderColor: colorString(style.outlineARGB),
            borderStyle: borderStyle,
            shadowOffset: boxMargin(fontSize: font),
            bold: style.bold,
            fontSize: font,
            outlineSize: outline,
            borderSize: outline,
            pos: pos(bottomOffset: style.bottomOffset),
            filterSdh: style.stripSdh,
            filterSdhHarder: style.stripSdh
        )
    }

    static func resolve(_ style: SubtitleStyleState, kind: SubtitleTrackKind) -> MPVSubtitleStyleProps {
        resolve(input(from: style), kind: kind)
    }

    // MARK: - Formulas

    /// `#AARRGGBB` from the low 32 bits of a `SubtitleColor` long.
    static func colorString(_ argb: Int64) -> String {
        let a = (argb >> 24) & 0xFF, r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF
        return String(format: "#%02X%02X%02X%02X", a, r, g, b)
    }

    /// `Int(sp × 55 / 18)` clamped to 36…122 on mpv's 720-line scale.
    static func fontSize(sp: Int) -> Int64 {
        let scaled = Int(Double(sp) * (55.0 / 18.0))
        return Int64(max(36, min(122, scaled)))
    }

    /// `max(1, Int(width × 1.5))`, or 0 with the outline off.
    static func outlineSize(enabled: Bool, width: Int) -> Int64 {
        guard enabled else { return 0 }
        return Int64(max(1, Int(Double(width) * 1.5)))
    }

    /// The one border style (see the type's notes): `background-box` for every style.
    static let borderStyle = "background-box"

    /// The box margin on all four sides, in mpv's 720-line units: `max(2, round(font / 10))`
    /// (36 gives 4, 55 gives 6, 122 gives 12).
    static func boxMargin(fontSize: Int64) -> Double {
        Double(max(2, Int((Double(fontSize) / 10).rounded())))
    }

    /// `100 − bottomOffset / 10` (integer division), clamped to 0…100.
    static func pos(bottomOffset: Int) -> Int64 {
        Int64(max(0, min(100, 100 - bottomOffset / 10)))
    }
}

/// Spec S5 3.3 and 7: the selected subtitle kind, read from a PUBLISHED track snapshot (the rows the
/// track walk assigned to `MPVPlaybackState.subtitleTracks`; Aether's rows have the same shape). Pure.
///
/// - `.off`: the Off row (id -1) is selected, or the snapshot has rows and none of them is selected.
/// - `.unknown`: no snapshot yet (empty list), a selected id the snapshot does not hold, or a selected
///   row whose codec is still empty. Applied as `.text` (`SubtitleStyleCapabilityRule` and, from W5,
///   `MPVSubtitleStyleProps`), which is today's behaviour for every track.
/// - otherwise the selected row's codec through `SubtitleStyleCapabilityRule.kindForCodec`: `ass`/`ssa`
///   → `.ass`; PGS, VobSub and DVB → `.image`; any other name → `.text`.
///
/// Wave W3 part A: the kind only. W5 adds the bounded empty-codec retry and the `sid` observation that
/// re-runs this comparison; nothing here schedules a walk.
enum MPVSubtitleKind {
    /// The kind for the snapshot's own selection flags. The Off row wins over any other flagged row (a
    /// secondary subtitle can carry mpv's `selected` flag while the primary `sid` is `no`); otherwise
    /// the first flagged track row.
    static func selected(in tracks: [PlayerTrack]) -> SubtitleTrackKind {
        guard !tracks.isEmpty else { return .unknown }
        if tracks.contains(where: { $0.id == offRowID && $0.isSelected }) { return .off }
        guard let row = tracks.first(where: { $0.id != offRowID && $0.isSelected }) else { return .off }
        return kind(of: row)
    }

    /// The kind for an engine-reported selected id (W5 reads `sid`): nil or the Off id → `.off`; an id
    /// the snapshot does not hold (the walk has not caught up) → `.unknown`.
    static func kind(selectedID: Int?, in tracks: [PlayerTrack]) -> SubtitleTrackKind {
        guard let selectedID, selectedID != offRowID else { return .off }
        guard let row = tracks.first(where: { $0.id == selectedID }) else { return .unknown }
        return kind(of: row)
    }

    /// The Off row's id in both engines' subtitle lists.
    static let offRowID = -1

    private static func kind(of row: PlayerTrack) -> SubtitleTrackKind {
        SubtitleStyleCapabilityRule.shared.kindForCodec(codec: row.codec)
    }
}
