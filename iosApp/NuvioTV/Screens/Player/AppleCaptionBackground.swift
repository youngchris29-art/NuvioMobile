import Foundation
import MediaAccessibility

/// S5-fix F2: who decides the caption background on the Apple player. Pure.
///
/// AVKit draws the captions itself and the Apple TV's subtitle style (Settings › Accessibility ›
/// Subtitles and Captioning) takes precedence over the app's `textStyleRules`. On the simulator's
/// default style MediaAccessibility reports the background opacity with behaviour `useValue` (pinned
/// to 0): the app's per-glyph background never draws, whatever the setting says. Only a style that
/// lets the video decide (`useContentIfAvailable`, "Video Override" in tvOS Settings) leaves the
/// background to the app. That outcome is inferred from the behaviour value alone (best-effort,
/// checked on the box by hand); the DEBUG override proves only the view's state for it.
enum AppleCaptionBackgroundRule {
    struct Input: Equatable {
        /// `MACaptionAppearanceGetBackgroundOpacity` reported behaviour `.useContentIfAvailable`.
        var backgroundOpacityUsesContent: Bool
    }

    enum Outcome: Equatable {
        /// The app's Background setting applies (the row is as on mpv and Aether).
        case app
        /// The system caption style decides: the row is dimmed and reads "Set by Apple TV".
        case system
    }

    static func outcome(_ input: Input) -> Outcome {
        input.backgroundOpacityUsesContent ? .app : .system
    }
}

/// S5-fix F2: the Apple player's MediaAccessibility caller. Synchronous, the user domain. Read by
/// `NativeSubtitleStyleSheet.make` before the sheet is built and by the sheet when the app becomes
/// active again; never by mpv or Aether. (Aether reads the whole caption style through
/// `SystemCaptionStyle`, only while Settings › Player › "Use Apple TV caption style" is on.)
enum AppleCaptionAppearanceReader {
    #if DEBUG
    /// `-debug.captionBackgroundUsesContent YES`: the read reports `useContentIfAvailable` (the `.app`
    /// outcome), so a UI leg can show the view's state for it. Proves nothing about what AVKit draws.
    static let usesContentOverrideKey = "debug.captionBackgroundUsesContent"
    /// The last read as logged (the Style probe's `ma=` field), so UI legs record what this simulator reports.
    static var lastRead = "-"

    /// S5-fix review r1 P3: a value a UI leg can change while the sheet is open (Darwin notifications
    /// `com.nuvio.debug.captionUsesContent.on` / `.off`; the simulator's caption style cannot be changed
    /// from a leg). When set it decides the read, over the launch argument and MediaAccessibility. The
    /// sheet sees it only on its next read (becoming active), which is what the leg proves.
    static var debugUsesContent: Bool?
    private static var bridgeInstalled = false

    static func installDebugBridge() {
        guard !bridgeInstalled else { return }
        bridgeInstalled = true
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil,
            { _, _, _, _, _ in
                DispatchQueue.main.async { MainActor.assumeIsolated { AppleCaptionAppearanceReader.debugUsesContent = true } }
            },
            "com.nuvio.debug.captionUsesContent.on" as CFString, nil, .deliverImmediately)
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil,
            { _, _, _, _, _ in
                DispatchQueue.main.async { MainActor.assumeIsolated { AppleCaptionAppearanceReader.debugUsesContent = false } }
            },
            "com.nuvio.debug.captionUsesContent.off" as CFString, nil, .deliverImmediately)
    }
    #endif

    static func read() -> AppleCaptionBackgroundRule.Input {
        var behavior = MACaptionAppearanceBehavior.useContentIfAvailable
        let opacity = MACaptionAppearanceGetBackgroundOpacity(.user, &behavior)
        let usesContent = behavior == .useContentIfAvailable
        var windowBehavior = MACaptionAppearanceBehavior.useContentIfAvailable
        let windowOpacity = MACaptionAppearanceGetWindowOpacity(.user, &windowBehavior)
        var input = AppleCaptionBackgroundRule.Input(backgroundOpacityUsesContent: usesContent)
        var note = ""
        #if DEBUG
        if let forced = debugUsesContent {
            input.backgroundOpacityUsesContent = forced
            note = " (DEBUG switch: usesContent=\(forced))"
        } else if UserDefaults.standard.bool(forKey: usesContentOverrideKey) {
            input.backgroundOpacityUsesContent = true
            note = " (DEBUG override: usesContent)"
        }
        #endif
        // Diagnostics only: the window opacity is not an input (the system's window draws regardless).
        let line = "backgroundOpacity=\(opacity)/\(name(behavior)) windowOpacity=\(windowOpacity)/\(name(windowBehavior)) "
            + "-> \(AppleCaptionBackgroundRule.outcome(input))\(note)"
        print("[CaptionAppearance] \(line)")
        #if DEBUG
        lastRead = line.replacingOccurrences(of: " ", with: "_")
        #endif
        return input
    }

    private static func name(_ b: MACaptionAppearanceBehavior) -> String {
        switch b {
        case .useValue: return "useValue"
        case .useContentIfAvailable: return "useContentIfAvailable"
        @unknown default: return "unknown(\(b.rawValue))"
        }
    }
}
