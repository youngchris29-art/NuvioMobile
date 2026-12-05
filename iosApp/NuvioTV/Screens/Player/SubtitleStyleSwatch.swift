import SwiftUI

// The subtitle text colour swatches, shared by Settings › Subtitles & Audio and the in-player Style
// view (spec S5 3.1: "the Settings swatch with its focus lift, moved to a shared file"). Moved out of
// `SubtitlesAudioSettingsPane.swift` unchanged in look; the Settings explainer hook
// (`settingsDescription`) stays at the Settings call site, so the player never reports to it.

/// One of the four text colours both surfaces offer (Settings' original list, spec 2.3).
struct SubtitleTextColorSwatch: Identifiable, Equatable {
    /// The full `0xAARRGGBB` a press writes (today's behaviour: the swatch's own ARGB).
    let argb: Int64
    /// The catalog key of the colour's name (VoiceOver, the Style row's summary).
    let nameKey: String

    var id: Int64 { argb }

    /// The colour's name in the app language.
    var name: String {
        switch argb {
        case 0xFFFF_FFFF: return String(localized: "White")
        case 0xFFFF_FF00: return String(localized: "Yellow")
        case 0xFF00_FFFF: return String(localized: "Cyan")
        case 0xFF00_FF00: return String(localized: "Green")
        default: return nameKey
        }
    }

    /// True when `stored` is this colour (compared on the low 32 bits, so a signed stored value
    /// matches its unsigned form, as the shared reducer compares).
    func matches(_ stored: Int64) -> Bool {
        (stored & 0xFFFF_FFFF) == (argb & 0xFFFF_FFFF)
    }

    var fill: Color { Self.color(argb) }

    static let all: [SubtitleTextColorSwatch] = [
        SubtitleTextColorSwatch(argb: 0xFFFF_FFFF, nameKey: "White"),
        SubtitleTextColorSwatch(argb: 0xFFFF_FF00, nameKey: "Yellow"),
        SubtitleTextColorSwatch(argb: 0xFF00_FFFF, nameKey: "Cyan"),
        SubtitleTextColorSwatch(argb: 0xFF00_FF00, nameKey: "Green"),
    ]

    /// The swatch `stored` is, or nil for a colour none of them is (drawn as stored, no ring).
    static func matching(_ stored: Int64) -> SubtitleTextColorSwatch? {
        all.first { $0.matches(stored) }
    }

    static func color(_ argb: Int64) -> Color {
        Color(
            .sRGB,
            red: Double((argb >> 16) & 0xFF) / 255.0,
            green: Double((argb >> 8) & 0xFF) / 255.0,
            blue: Double(argb & 0xFF) / 255.0,
            opacity: Double((argb >> 24) & 0xFF) / 255.0
        )
    }
}

/// A subtitle text-color swatch: selection wears a ring that contrasts with the swatch's own
/// fill; focus wears a slightly lighter ring in the same contrast colour (the Appearance theme
/// swatch's rule, `AppearanceSettingsPane.SwatchLabel`) AND lifts the circle (`SubtitleSwatchFocusLift`).
/// BUG-201 (GitHub #9): this swatch read `\.isFocused` and never used it, so focus was invisible.
/// The ring alone is not enough: `SwatchLabel` checks selection first, so a swatch that is focused
/// AND selected looked the same as one that is only selected, and focus usually lands on the
/// selected swatch. The lift is the cue that holds in every state.
struct SubtitleColorSwatch: View {
    let swatch: SubtitleTextColorSwatch
    let isSelected: Bool

    @Environment(\.isFocused) private var isFocused
    @Environment(\.isEnabled) private var isEnabled
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// The swatch's diameter; the lift's x1.2 grows each side by 4.6 pt, inside the 8 pt padding.
    static let diameter: CGFloat = 46

    /// `strokeBorder` (inside the circle), as the Appearance swatch draws it, so the ring never
    /// grows past the 46 pt frame and the lift's scale is the only thing that changes the footprint.
    private var ringColor: Color {
        let contrast = Theme.Palette.onColor(forFillHex: UInt32(swatch.argb & 0xFF_FFFF))
        if isSelected { return contrast }
        return isFocused ? contrast.opacity(0.8) : Theme.Palette.textSecondary.opacity(0.4)
    }

    private var ringWidth: CGFloat {
        if isSelected { return 4 }
        return isFocused ? 3 : 1
    }

    var body: some View {
        Circle()
            .fill(swatch.fill)
            .frame(width: Self.diameter, height: Self.diameter)
            .overlay(Circle().strokeBorder(ringColor, lineWidth: ringWidth))
            .modifier(SubtitleSwatchFocusLift())
            .padding(Theme.Spacing.xs)
            // A disabled swatch (the Style view on a picture track) reads as dimmed.
            .opacity(isEnabled ? 1 : 0.35)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: isFocused)
    }
}

/// Focus lift for the subtitle colour swatches: a private copy of `ProfileSelectionView`'s
/// `SwatchFocusLift` (x1.2 and a shadow). `.borderless` lifts only the IMAGES in a label, so a
/// plain coloured circle gets no system focus indication on the Apple TV (device pass 2026-10-17).
/// At 46 pt the x1.2 scale grows each side by 4.6 pt, inside the swatch's 8 pt padding, so it
/// never reaches the neighbouring swatch (16 pt gap plus its own padding). The animation is
/// dropped under Reduce Motion; the scale and shadow still apply, instantly.
private struct SubtitleSwatchFocusLift: ViewModifier {
    @Environment(\.isFocused) private var isFocused
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .scaleEffect(isFocused ? 1.2 : 1)
            .shadow(color: .black.opacity(isFocused ? 0.55 : 0), radius: isFocused ? 14 : 0, y: isFocused ? 8 : 0)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: isFocused)
    }
}
