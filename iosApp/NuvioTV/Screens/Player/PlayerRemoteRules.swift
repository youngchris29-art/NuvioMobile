import Foundation

/// The Subtitles popover's sub-views (spec S5 3.1): the Style view and Sync Line. The panel model
/// stores one `SubtitlesSubview` (Sync Line with its session); `OverlaySubviewRule` reads its `kind`.
enum SubtitlesSubviewKind: Equatable {
    case style
    case syncLine
}

/// Spec S5 3.1: the ONE decision for which sub-view Menu backs out of. A stored sub-view counts only
/// while its owner is the open overlay, so a sub-view left set by a missed clearing path never takes
/// Menu: the Cast actor view only with the Cast shelf open, a Subtitles sub-view only with the
/// Subtitles popover open. Pure.
enum OverlaySubviewRule {
    enum Effective: Equatable {
        case actor      // the Cast shelf's compact actor view
        case style      // the Subtitles popover's Style view
        case syncLine   // the Subtitles popover's Sync Line view
    }

    /// The sub-view Menu backs out of, or nil.
    static func effective(openPopover: PillKind?, openInfoPill: PlayerInfoPill?,
                          actorViewOpen: Bool, subtitlesSubview: SubtitlesSubviewKind?) -> Effective? {
        if openInfoPill == .cast, actorViewOpen { return .actor }
        if openPopover == .subtitles, let subtitlesSubview {
            switch subtitlesSubview {
            case .style: return .style
            case .syncLine: return .syncLine
            }
        }
        return nil
    }

    /// The bar's chrome fades while the Style view is effective (derived, never stored; spec S5 3.1).
    /// Decision AK (2026-12-05, G2): the disc row fades with it, from this same value.
    static func chromeFaded(_ effective: Effective?) -> Bool { effective == .style }

    /// Decision AK (G2): how much shorter the open popover is drawn, its top kept, so a two-line
    /// subtitle at 222 % clears its bottom edge: 24 pt while the Style view is effective, else 0.
    static let styleViewPopoverTrim: CGFloat = 24
    static func popoverBottomTrim(_ effective: Effective?) -> CGFloat {
        chromeFaded(effective) ? styleViewPopoverTrim : 0
    }
}

/// What Menu does on the mpv player, highest precedence first (P1 spec, Insights levels added
/// 2026-11-01, spec S5 3.1): a presented controller takes it, then inside an open shelf or popover one
/// level per press (an effective sub-view (`OverlaySubviewRule`) backs out first: the Cast actor view
/// back to the cards, the Style view or Sync Line back to the track list; then the shelf or popover
/// closes back to its pill),
/// then an active step/scan is cancelled, then the up-next chip is dismissed, then a focused disc
/// hides the bar, a focused text pill only loses its focus (the bar stays: device pass 2026-11-01,
/// the approved levels are shelf → pill row → bar → exit), then the bar hides, and only then the
/// player exits. Pure, so the order has unit-test proof.
enum MenuPrecedence {
    enum Action: Equatable {
        case panel           // a presented controller handles it (it never reaches the player)
        case subviewBack     // the effective sub-view closes back one level (`menuBack()`)
        case closeOverlay    // the open shelf or popover closes; its pill keeps the focus
        case cancelMode      // stepping / scrubbing: nothing committed; scanning: back to the scan origin
        case dismissUpNext
        case hidePill        // a focused disc: hides the bar and clears the pill focus
        case unfocusInfoPill // a focused text pill: clears its focus, the bar stays up
        case hideBar
        case exit
    }

    /// `subview` is `OverlaySubviewRule.effective(…)`; it counts only while an overlay is open.
    static func resolve(panelOpen: Bool, subview: OverlaySubviewRule.Effective? = nil, overlayOpen: Bool = false,
                        modeActive: Bool, upNextShowing: Bool,
                        pillFocused: Bool, infoPillFocused: Bool = false, barUp: Bool) -> Action {
        if panelOpen { return .panel }
        if overlayOpen {
            return subview != nil ? .subviewBack : .closeOverlay
        }
        if modeActive { return .cancelMode }
        if upNextShowing { return .dismissUpNext }
        if pillFocused { return .hidePill }
        if infoPillFocused { return .unfocusInfoPill }
        if barUp { return .hideBar }
        return .exit
    }

    /// Every consumed action swallows its release too, so UIKit never sees a half press.
    /// BUG-165 (rc4 verdict): `.exit` used to let its release run up the responder chain while the
    /// cover's dismissal was in flight; an unhandled Menu at the end of that chain is "leave the
    /// app" on tvOS, which is what Steven's remote and the device rig both hit. Only `.panel` keeps
    /// its release (the presented panel owns the whole press).
    static func swallowsRelease(_ action: Action) -> Bool { action != .panel }
}

/// Who owns a D-pad Down press on the mpv / Aether player: the one decision both the press handler
/// (`PlayerTransportInput.pressesBegan`) and the chip's "Press Down" hint (`reachesChip`) read, so
/// the hint can never promise a press the handler gives to something else (R7, Codex r1 + r2).
/// Insights (2026-11-01): with nothing else to do Down raises the bar with the text pill row
/// focused; the up-next and skip chips keep their place ahead of it. Pure: nothing is performed
/// here, the handler acts on the route.
enum DownPressRule {
    enum Route: Equatable {
        case overlay         // a popover or shelf is open: the overlay's own handler takes it
        case endGesture      // a swipe scrub is cancelled (then the pill row) / a scan ends in place
        case revealChip      // the press only brings an auto-hidden skip chip back
        case discToTrack     // a focused disc hands the focus back to the track
        case stayOnInfoPills // the text pill row keeps the focus
        case upNext          // play the offered next episode (or continue watching)
        case skip
        case focusInfoPills
    }

    struct Input: Equatable {
        var overlayOpen = false
        var mode: TransportPreview.Mode = .idle
        /// This press brought an auto-hidden skip chip back (`SkipSegmentPlanner.noteInput`).
        var chipRevealed = false
        var discFocused = false
        var infoPillFocused = false
        /// An up-next action is offered and drawn (`UpNextAction(phase:)` is non-nil).
        var upNextOffered = false
        var skipChip = false
    }

    static func route(_ input: Input) -> Route {
        if input.overlayOpen { return .overlay }
        switch input.mode {
        case .scrubbing, .scanning: return .endGesture
        case .idle, .stepping: break     // a step is cancelled and the press goes on
        }
        // Codex r2: a drawn up-next chip outranks revealing the (undrawn) skip chip behind it.
        if input.chipRevealed && !input.upNextOffered { return .revealChip }
        if input.discFocused { return .discToTrack }
        if input.infoPillFocused { return .stayOnInfoPills }
        if input.upNextOffered { return .upNext }
        if input.skipChip { return .skip }
        return .focusInfoPills
    }

    /// True when a Down press right now performs the drawn chip's action; its "Press Down" hint is
    /// drawn and spoken only then. `upNextChip`: the drawn chip is the up-next one (else the skip
    /// chip, which is drawn only while not auto-hidden, so no press can be a reveal for it).
    static func reachesChip(upNextChip: Bool, overlayOpen: Bool, discFocused: Bool, infoPillFocused: Bool,
                            mode: TransportPreview.Mode) -> Bool {
        let route = route(Input(overlayOpen: overlayOpen, mode: mode, chipRevealed: false,
                                discFocused: discFocused, infoPillFocused: infoPillFocused,
                                upNextOffered: upNextChip, skipChip: !upNextChip))
        return route == (upNextChip ? .upNext : .skip)
    }
}

/// The Siri Remote's touch surface reports a light tap at touch-up even when the touch was a click
/// (any button, arrows included). The tap is ignored while any press is down and within 0.5 s of
/// the last press beginning or ending.
enum LightTapGuard {
    static let clickWindowSec: TimeInterval = 0.5

    static func allows(now: TimeInterval, lastPressUptime: TimeInterval, pressesDown: Int) -> Bool {
        pressesDown == 0 && now - lastPressUptime >= clickWindowSec
    }
}
