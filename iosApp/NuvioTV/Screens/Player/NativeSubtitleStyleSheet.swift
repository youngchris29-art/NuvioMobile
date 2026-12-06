import SharedCore
import SwiftUI

/// Spec S5 3.2: where the Apple player's Style sheet sits on the 1920 × 1080 canvas. Anchored to the
/// top so captions in the lower third stay visible: x centred, y 60, 1180 wide, at most 520 tall,
/// so it ends by y 580 (G3).
enum NativeSubtitleStyleSheetLayout {
    static let top: CGFloat = 60
    static let width: CGFloat = 1180
    static let maxHeight: CGFloat = 520
    /// The lowest the sheet may reach (G3): `top + maxHeight`.
    static var maxBottom: CGFloat { top + maxHeight }
    /// Padding inside the sheet around the Style view: 24 at the sides like the Subtitles popover
    /// (so the view gets the same 1132 pt content width it was measured at, G1), 16 above and below
    /// so its 486 pt height fits the 520 pt budget.
    static let horizontalPadding: CGFloat = 24
    static let verticalPadding: CGFloat = 16

    /// The sheet's frame on a canvas `canvasWidth` wide for content `contentHeight` tall (the Style
    /// view plus the vertical padding): centred, at `top`, never taller than `maxHeight`.
    static func frame(canvasWidth: CGFloat, contentHeight: CGFloat) -> CGRect {
        CGRect(x: ((canvasWidth - width) / 2).rounded(), y: top, width: width,
               height: min(max(contentHeight, 0), maxHeight))
    }

    /// Whether a laid-out sheet frame keeps clear of the captions (G3).
    static func clearsCaptions(_ frame: CGRect) -> Bool {
        frame.maxY <= maxBottom + 0.5
    }
}

/// The Apple player's Style sheet: the same `PlayerSubtitleStyleView` mpv and Aether push inside the
/// Subtitles popover, hosted in a `PlayerPanelHostController` over the playing video (presented by
/// `NativePlayerScreen` from the Subtitle Style button). No sample line: the real captions are the
/// preview. The capability is the Apple rule's (every control on, "Changes show now"), set by
/// `NativePlayerPanelAdapter`.
///
/// While it is shown the panel model's Subtitles sub-view is `.style` (the view's own delayed
/// default focus checks it), and the view's "‹ Back" target (decision AN), which clears that sub-view,
/// closes the sheet. Menu is the host controller's (it closes the sheet).
struct NativeSubtitleStyleSheet: View {
    @ObservedObject var model: PlayerTopPanelModel
    let onDone: () -> Void
    /// The sub-view has been `.style` once (`onReceive` delivers the current value first, nil
    /// before `onAppear` sets it).
    @State private var sawStyle = false
    #if DEBUG
    @StateObject private var probe = SubtitleStyleProbe()
    #endif

    var body: some View {
        placed
            #if DEBUG
            .environment(\.subtitleStyleProbe, probe)
            .overlay(alignment: .topLeading) { SubtitleStyleProbeLabel(probe: probe) }
            .onReceive(model.$subtitleStyle) { style in
                if let style { probe.sizeSp = Int(style.fontSizeSp) }
            }
            #endif
            .onAppear { model.openStyleView() }
            .onDisappear { model.closeSubtitlesSubview() }
            .onReceive(model.$subtitlesSubview) { subview in
                let kind: SubtitlesSubviewKind? = subview?.kind
                #if DEBUG
                switch kind {
                case .none: probe.subview = "none"
                case .style: probe.subview = "style"
                case .syncLine: probe.subview = "sync"
                }
                #endif
                // The view's Back target clears the sub-view: the sheet goes with it.
                if kind == nil, sawStyle { onDone() }
                if kind == .style { sawStyle = true }
            }
    }

    /// The sheet on the canvas: top-anchored at y 60, centred.
    private var placed: some View {
        surface
            .padding(.top, NativeSubtitleStyleSheetLayout.top)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .ignoresSafeArea()
    }

    /// The Style view inside the sheet's surface, 1180 wide, at most 520 tall.
    private var surface: some View {
        PlayerSubtitleStyleView(model: model)
            .padding(.horizontal, NativeSubtitleStyleSheetLayout.horizontalPadding)
            .padding(.vertical, NativeSubtitleStyleSheetLayout.verticalPadding)
            .frame(width: NativeSubtitleStyleSheetLayout.width, alignment: .topLeading)
            .frame(maxHeight: NativeSubtitleStyleSheetLayout.maxHeight, alignment: .top)
            .playerSurface(in: RoundedRectangle(cornerRadius: 24, style: .continuous))
            #if DEBUG
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { probe.popover = $0 }
            #endif
    }
}
