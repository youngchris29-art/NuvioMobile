import SharedCore
import SwiftUI
import UIKit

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
/// preview. The capability is the Apple rule's (every control on, "Changes show on the next subtitle
/// line": AVKit applies a style from the next cue on), set by `NativePlayerPanelAdapter`.
///
/// While it is shown the panel model's Subtitles sub-view is `.style` (the view's own delayed
/// default focus checks it), and the view's "‹ Back" target (decision AN), which clears that sub-view,
/// closes the sheet. Menu is the host controller's (it closes the sheet).
///
/// S5-fix F2: who decides the caption background (`AppleCaptionBackgroundRule`) belongs to this sheet
/// instance. `make` reads MediaAccessibility once, before the sheet exists, and the sheet holds that
/// value as its own state for its whole life (the closing animation included, so the row never flips
/// while dismissing), re-reading it only when the app becomes active again (the system caption style
/// is changed in tvOS Settings, another app). Nothing is stored elsewhere or cleared, so an older
/// sheet can never touch a newer one, and a presentation that was refused wrote nothing.
struct NativeSubtitleStyleSheet: View {
    @ObservedObject var model: PlayerTopPanelModel
    let onDone: () -> Void
    /// Re-reads MediaAccessibility (the same reader `make` used); called when the app becomes active.
    let readBackgroundOutcome: () -> AppleCaptionBackgroundRule.Outcome
    /// The outcome read before this sheet was built (its state starts from it).
    let initialBackgroundOutcome: AppleCaptionBackgroundRule.Outcome
    @State private var backgroundOutcome: AppleCaptionBackgroundRule.Outcome
    /// The sub-view has been `.style` once (`onReceive` delivers the current value first, nil
    /// before `onAppear` sets it).
    @State private var sawStyle = false
    #if DEBUG
    @StateObject private var probe = SubtitleStyleProbe()
    #endif

    init(model: PlayerTopPanelModel, initialBackgroundOutcome: AppleCaptionBackgroundRule.Outcome,
         readBackgroundOutcome: @escaping () -> AppleCaptionBackgroundRule.Outcome, onDone: @escaping () -> Void) {
        self.model = model
        self.onDone = onDone
        self.readBackgroundOutcome = readBackgroundOutcome
        self.initialBackgroundOutcome = initialBackgroundOutcome
        _backgroundOutcome = State(initialValue: initialBackgroundOutcome)
    }

    /// The sheet for `model`, with the outcome from one call of `read` made here, before the sheet is
    /// constructed (so its first frame already shows it). `read` is also the sheet's re-read.
    static func make(model: PlayerTopPanelModel, read: @escaping () -> AppleCaptionBackgroundRule.Input,
                     onDone: @escaping () -> Void) -> NativeSubtitleStyleSheet {
        let outcome = AppleCaptionBackgroundRule.outcome(read())
        return NativeSubtitleStyleSheet(model: model, initialBackgroundOutcome: outcome,
                                        readBackgroundOutcome: { AppleCaptionBackgroundRule.outcome(read()) },
                                        onDone: onDone)
    }

    var body: some View {
        placed
            #if DEBUG
            .environment(\.subtitleStyleProbe, probe)
            .overlay(alignment: .topLeading) { SubtitleStyleProbeLabel(probe: probe) }
            .onReceive(model.$subtitleStyle) { style in
                if let style {
                    probe.sizeSp = Int(style.fontSizeSp)
                    probe.backgroundAlpha = Int(SubtitleBackgroundOpacity.shared.alpha(argb: style.backgroundColor))
                }
            }
            #endif
            // A view-owned subscription, gone with the view: nothing to register or remove.
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
                backgroundOutcome = readBackgroundOutcome()
            }
            .onAppear {
                #if DEBUG
                // The on-demand return-from-background cycle (`com.nuvio.debug.backgroundCycle`), which
                // the mpv and Aether bars install; the Apple player has no such bar.
                TransportDebugDarwinBridge.install()
                #endif
                model.openStyleView()
            }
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
        PlayerSubtitleStyleView(model: model, backgroundOutcome: backgroundOutcome)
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
