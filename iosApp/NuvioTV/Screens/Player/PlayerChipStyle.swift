import SwiftUI

// One look for every transient player affordance ("Skip Intro/Outro/Recap", "Play Next Episode",
// the up-next countdown) on BOTH engines. On the native AVPlayer screen the interactive chips are
// AVPlayerViewController.contextualActions (Apple's own affordance — focusable glass pill, system
// position); the mpv screen can't host focusable UI (libmpv owns the remote), so it draws
// `PlayerActionChip` in the same spot with the same label/symbol and triggers on D-pad Down. The
// countdown/status caption is app-drawn on both engines (`PlayerChipCaption`) because a UIAction
// title that changes every second re-animates the whole transport bar.
enum PlayerChipStyle {
    static let animation: Animation = .easeInOut(duration: 0.25)
    /// Bottom-trailing inset from the screen edge (overscan-safe), both engines.
    static let edgePadding: CGFloat = Theme.Spacing.screen
    /// Chip insets while the mpv transport bar is up: clear of the disc row (top at 273 from the
    /// bottom since the info pill row moved the bar up 60) and aligned with the track end.
    static let barUpBottomInset: CGFloat = 300
    static let barUpTrailingInset: CGFloat = 86
    /// While a swipe scrub's preview card is up: above the card's chapter label (top at 621 on a
    /// 1080 canvas, 1080 − 621 + 21).
    static let scrubCardBottomInset: CGFloat = 480
    /// SF Symbols mirrored on the native contextual actions.
    static let skipSymbol = "forward.frame.fill"
    static let nextSymbol = "forward.end.fill"
    // A prompt is an action, not a selection, so it never wears the brand accent
    // (docs/design/hig-hybrid-contract.md). BUG-180: the chips draw `PlayerSurfaceStyle`, not glass.
    /// Skip window ends this many seconds before the segment end so the affordance disappears
    /// cleanly (both engines' `updateSkipPrompt`).
    static let lastSecondExclusion: Double = 1
}

/// Non-focusable action chip drawn by the mpv screen (the native screen uses contextualActions).
struct PlayerActionChip: View {
    let label: String
    let symbol: String
    /// Trailing D-pad-down glyph — the mpv screen's trigger hint.
    var showsPressHint = false

    var body: some View {
        let base = HStack(spacing: Theme.Spacing.sm) {
            Image(systemName: symbol)
            Text(label)
            if showsPressHint {
                // UX-21 option A: the hint in words (spec batch-open-reports-spec-r7-skip-hint.md).
                Capsule()
                    .fill(Color.white.opacity(0.22))
                    .frame(width: 2, height: 30)
                    .padding(.horizontal, Theme.Spacing.xs)
                Image(systemName: "chevron.down.circle.fill")
                    .foregroundStyle(Theme.Palette.textSecondary)
                Text("Press Down")
                    .font(Theme.Font.meta)
                    .foregroundStyle(Theme.Palette.textSecondary)
                    .lineLimit(1)
                    .fixedSize()
            }
        }
        let styled = base
            .font(Theme.Font.sectionTitle)
            .foregroundStyle(Theme.Palette.textPrimary)
            .padding(.horizontal, Theme.Spacing.lg + Theme.Spacing.xs)
            .padding(.vertical, Theme.Spacing.md)
            // BUG-180 (Steven rc7): solid player surface, not glass + shadow (see PlayerSurfaceStyle).
            .playerSurface(in: Capsule(), fill: PlayerSurfaceStyle.chipFill)
            .accessibilityElement(children: .combine)
        if showsPressHint {
            styled.accessibilityLabel(String(localized: "\(label), press Down"))
        } else {
            styled
        }
    }
}

/// The mpv / Aether screen's action chip: its "Press Down" hint follows the remote, shown only
/// while Down reaches the chip (`DownPressRule.reachesChip`); a focused disc or text pill, an open
/// popover or shelf, a scrub or a scan hides it. Observes the transport model directly so focus
/// moves redraw the chip.
struct MPVActionChip: View {
    @ObservedObject var transport: TransportBarModel
    /// The drawn chip is the up-next one (else the skip chip).
    let upNextChip: Bool
    let label: String
    let symbol: String
    #if DEBUG
    var probe: SeekProbe? = nil
    #endif

    private var hintShown: Bool {
        DownPressRule.reachesChip(upNextChip: upNextChip, overlayOpen: transport.overlayOpen,
                                  discFocused: transport.focusedPill != nil,
                                  infoPillFocused: transport.focusedInfoPill != nil,
                                  mode: transport.mode)
    }

    var body: some View {
        let chip = PlayerActionChip(label: label, symbol: symbol, showsPressHint: hintShown)
        #if DEBUG
        if let probe {
            chip.chipFrameProbe(probe)
                .onAppear { probe.chipHint = hintShown }
                .onChange(of: hintShown) { _, shown in probe.chipHint = shown }
        } else {
            chip
        }
        #else
        chip
        #endif
    }
}

#if DEBUG
extension View {
    /// DEBUG only (R7 geometry leg): reports this view's laid-out global frame into the player's
    /// `SeekProbe` (`chipMinX`/`chipMaxX`/`chipW`/`chipH`). Call sites wrap it in `#if DEBUG`.
    func chipFrameProbe(_ probe: SeekProbe) -> some View {
        background(
            GeometryReader { proxy in
                Color.clear
                    .onAppear { probe.noteChip(frame: proxy.frame(in: .global)) }
                    .onChange(of: proxy.frame(in: .global)) { _, frame in probe.noteChip(frame: frame) }
            }
        )
    }
}
#endif

/// Small status/countdown capsule shown above the action chip(s). Never focusable.
struct PlayerChipCaption: View {
    let text: String
    var symbol: String? = nil
    var showsProgress = false

    var body: some View {
        HStack(spacing: Theme.Spacing.xs) {
            if showsProgress { ProgressView().scaleEffect(0.6) }
            if let symbol { Image(systemName: symbol) }
            Text(text).monospacedDigit().lineLimit(1)
        }
        .font(Theme.Font.meta)
        .foregroundStyle(Theme.Palette.textSecondary)
        .padding(.horizontal, Theme.Spacing.md)
        .padding(.vertical, Theme.Spacing.xs)
        .playerSurface(in: Capsule(), fill: PlayerSurfaceStyle.chipFill)
        .frame(maxWidth: 620, alignment: .trailing)
    }
}

extension NextEpisodeEngine.Phase {
    /// Caption text for the up-next phase (nil = no caption). Shared by both engines.
    func chipCaption(nextTitle: String) -> (text: String, symbol: String?, progress: Bool)? {
        switch self {
        case .hidden: return nil
        case .searching: return (String(localized: "Finding next episode…"), nil, true)
        // No spinner: no search is running until a press, or the path coming back, starts it.
        case .offlineDeferred:
            return (String(localized: "Offline — press to find the next episode"), "wifi.slash", false)
        case .counting(let seconds):
            let title = nextTitle.count > 40 ? String(nextTitle.prefix(38)) + "…" : nextTitle
            return (String(localized: "Up next · \(title) · playing in \(seconds)s"), "forward.end", false)
        case .stillWatching: return (String(localized: "Still watching?"), "questionmark.circle", false)
        case .noStream: return (String(localized: "No stream found for the next episode."), "exclamationmark.circle", false)
        case .searchUnfinished:
            return (String(localized: "The search for the next episode didn\u{2019}t finish."), "exclamationmark.circle", false)
        }
    }
}
