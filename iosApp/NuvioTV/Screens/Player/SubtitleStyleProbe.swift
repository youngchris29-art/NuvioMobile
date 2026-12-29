#if DEBUG
import Combine
import SharedCore
import SwiftUI

/// DEBUG-only probe for the in-player Style view (spec S5 3.1, 8.2): what the panel model stores,
/// what the bar drew, and the LAID-OUT frames of the Style view, its popover, the disc row and (on
/// Aether) the overlay's text block, all in the global (screen) space, measured with
/// `onGeometryChange`, never accessibility frames. One per player screen (`MPVPlaybackState`), drawn
/// as the 1 pt `debug_subtitleStyleProbe` label beside `debug_seekProbe`.
@MainActor final class SubtitleStyleProbe: ObservableObject {
    /// The panel model's stored Subtitles sub-view: "none", "style" or "sync".
    @Published var subview = "none"
    /// The effective sub-view the bar computed (`OverlaySubviewRule.effective`): "none", "style",
    /// "sync" or "actor".
    @Published var effective = "none"
    /// The bar drew its lockup, track, times and text pills faded (`OverlaySubviewRule.chromeFaded`).
    @Published var faded = false
    /// The profile's stored subtitle size as last published (`subtitle_font_size_sp`).
    @Published var sizeSp = 0
    /// The background alpha byte as last published.
    @Published var backgroundAlpha = 0
    /// S5-fix review r1 P2: the stored fields Reset writes besides the size, as last published
    /// (`SubtitleStyleSnapshotText.fields`: `bg= tc= bold= ol= oc= ow= off=`), for the teardown snapshot.
    @Published var styleFields = "bg=- tc=- bold=- ol=- oc=- ow=- off=-"

    /// Every style field the probe shows, from one published style.
    func note(_ style: SubtitleStyleState) {
        sizeSp = Int(style.fontSizeSp)
        backgroundAlpha = Int(SubtitleBackgroundOpacity.shared.alpha(argb: style.backgroundColor))
        styleFields = SubtitleStyleSnapshotText.fields(style)
    }
    @Published var styleView: CGRect?
    /// The Style view's last row (Reset to Default), its bottom edge.
    @Published var lastRowMaxY: CGFloat?
    @Published var popover: CGRect?
    /// S5-fix F2: the laid-out frames (global) of the Size value, the Background value slot ("Set by
    /// Apple TV" or the percentage) and the Background − / + buttons, for the label's slot check.
    @Published var sizeValue: CGRect?
    @Published var backgroundValue: CGRect?
    @Published var backgroundMinus: CGRect?
    @Published var backgroundPlus: CGRect?
    /// The disc row's frame, and whether the bar drew it faded out (decision AK: it fades with the
    /// rest of the chrome while the Style view is open).
    @Published var discRow: CGRect?
    @Published var discRowHidden = false
    /// Aether: the overlay's resolved font size in points and its bottom text block.
    @Published var aetherFont: CGFloat?
    @Published var aetherText: CGRect?
    /// Aether: the controller's sample-line flag and whether the overlay drew the line.
    @Published var sampleRequested = false
    @Published var sampleDrawn = false
    /// Aether: cues on screen now (text and bitmap).
    @Published var cues = 0

    /// Spec S5 W4 G5: a badged subtitle row's laid-out widths (title, badge, the title line holding
    /// both, the spacing between them) and the title's unconstrained width.
    struct BadgeRow: Equatable {
        var title: CGFloat = 0
        var titleIdeal: CGFloat = 0
        var badge: CGFloat = 0
        var line: CGFloat = 0
        var spacing: CGFloat = 0
        var row: CGFloat = 0
    }
    /// Keyed by the row's option id.
    @Published var badgeRows: [String: BadgeRow] = [:]

    /// The times row's end time and time remaining as laid out, the end time's text, and whether the
    /// row draws it (it is hidden by opacity).
    @Published var timesEnds: CGRect?
    @Published var timesRemaining: CGRect?
    @Published var endsText: String?
    @Published var timesEndsShown = false

    /// The audio tab's track rows as laid out, keyed by the row's option id: the title, a hidden copy of
    /// it with no line limit, and the whole row (global).
    @Published var audioTitles: [String: CGSize] = [:]
    @Published var audioTitlesFull: [String: CGSize] = [:]
    @Published var audioRows: [String: CGRect] = [:]
    /// One line of a track title.
    @Published var audioLineHeight: CGFloat = 0
    /// The track list's scroll area (global).
    @Published var audioViewport: CGRect?
    @Published var audioSelected: String?
    @Published var audioFocused: String?

    /// `row=` and `h=` are the selected row's, `frow=` the focused row's; `-` where unknown.
    var audioRowsText: String {
        func span(_ r: CGRect?) -> String { r.map { String(format: "%.0f-%.0f", $0.minY, $0.maxY) } ?? "-" }
        let h = audioSelected.flatMap { audioTitles[$0]?.height }.map { String(format: "%.0f", $0) } ?? "-"
        return "sel=\(audioSelected ?? "-") foc=\(audioFocused ?? "-") row=\(span(audioSelected.flatMap { audioRows[$0] })) "
            + "view=\(span(audioViewport)) h=\(h) h1=\(String(format: "%.0f", audioLineHeight)) "
            + "frow=\(span(audioFocused.flatMap { audioRows[$0] }))"
    }

    /// `id:title/titleIdeal/badge/line/spacing/row` per badged row, `;`-separated, sorted by id; `-` none.
    var badgeText: String {
        guard !badgeRows.isEmpty else { return "-" }
        return badgeRows.keys.sorted().map { id in
            let r = badgeRows[id]!
            return String(format: "%@:%.1f/%.1f/%.1f/%.1f/%.1f/%.1f", id, r.title, r.titleIdeal, r.badge, r.line, r.spacing, r.row)
        }.joined(separator: ";")
    }

    static func rect(_ r: CGRect?) -> String {
        guard let r else { return "-" }
        return String(format: "%.0f,%.0f,%.0f,%.0f", r.minX, r.minY, r.width, r.height)
    }

    /// `x,y,w,h` to a tenth of a point (the label's slot check compares to 0.5 pt).
    static func rect1(_ r: CGRect?) -> String {
        guard let r else { return "-" }
        return String(format: "%.1f,%.1f,%.1f,%.1f", r.minX, r.minY, r.width, r.height)
    }
}

struct SubtitleStyleProbeLabel: View {
    @ObservedObject var probe: SubtitleStyleProbe

    var body: some View {
        let font = probe.aetherFont.map { String(format: "%.1f", $0) } ?? "-"
        let last = probe.lastRowMaxY.map { String(format: "%.0f", $0) } ?? "-"
        ZStack {
        if probe.audioViewport != nil {
            Text(verbatim: probe.audioRowsText)
                .font(.system(size: 8))
                .opacity(0.011)
                .accessibilityIdentifier("debug_audioRowsProbe")
                .allowsHitTesting(false)
        }
        Text(verbatim: "sub=\(probe.subview) eff=\(probe.effective) fade=\(probe.faded ? 1 : 0) sp=\(probe.sizeSp) "
             + "slot=\(ActiveProfileProvider.shared.activeProfileId) pin=\(SubtitleSizeRestorePin.active) "
             + "bga=\(probe.backgroundAlpha) view=\(SubtitleStyleProbe.rect(probe.styleView)) last=\(last) "
             + "pop=\(SubtitleStyleProbe.rect(probe.popover)) discs=\(SubtitleStyleProbe.rect(probe.discRow)) "
             + "discsHidden=\(probe.discRowHidden ? 1 : 0) "
             + "font=\(font) text=\(SubtitleStyleProbe.rect(probe.aetherText)) req=\(probe.sampleRequested ? 1 : 0) "
             + "sample=\(probe.sampleDrawn ? 1 : 0) cues=\(probe.cues) badges=\(probe.badgeText) "
             + "view1=\(SubtitleStyleProbe.rect1(probe.styleView)) szVal=\(SubtitleStyleProbe.rect1(probe.sizeValue)) "
             + "bgLabel=\(SubtitleStyleProbe.rect1(probe.backgroundValue)) bgMinus=\(SubtitleStyleProbe.rect1(probe.backgroundMinus)) "
             + "bgPlus=\(SubtitleStyleProbe.rect1(probe.backgroundPlus)) ma=\(AppleCaptionAppearanceReader.lastRead) \(probe.styleFields)")
            .font(.system(size: 8))
            .opacity(0.011)
            .accessibilityIdentifier("debug_subtitleStyleProbe")
            .allowsHitTesting(false)
        }
    }
}

private struct SubtitleStyleProbeKey: EnvironmentKey {
    static var defaultValue: SubtitleStyleProbe? { nil }
}

extension EnvironmentValues {
    /// The player screen's Style probe (mpv and Aether); nil elsewhere.
    var subtitleStyleProbe: SubtitleStyleProbe? {
        get { self[SubtitleStyleProbeKey.self] }
        set { self[SubtitleStyleProbeKey.self] = newValue }
    }
}
#endif
