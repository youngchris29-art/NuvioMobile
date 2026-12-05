import SwiftUI
import SharedCore

/// "Subtitles & Audio" category content (detail-settings-revamp W2-C): subtitle appearance and
/// the audio/subtitle language preference, split out of `PlaybackSettingsPane` with logic and
/// wiring unchanged. Returns ROWS ONLY; the pane scaffold supplies the List.
struct SubtitlesAudioSettingsPane: View {
    @ObservedObject var model: SettingsViewModel

    private var fallbackAudio: Binding<String> {
        Binding(get: { model.secondaryPreferredAudioLanguage }, set: { model.setSecondaryPreferredAudioLanguage($0) })
    }

    var body: some View {
        SettingsSection(String(localized: "Subtitles"),
                        footer: String(localized: "Changes apply right away, also while a video plays.")) {
            if let style = model.subtitleStyle {
                SubtitleAppearanceControls(
                    style: style,
                    onTextColor: { model.setSubtitleTextColor($0) },
                    onSize: { model.setSubtitleFontSize($0) },
                    onBackgroundMark: { model.setSubtitleBackgroundMark($0) },
                    onBold: { model.setSubtitleBold($0) },
                    onOutline: { model.setSubtitleOutline($0) },
                    onStripSdh: { model.setSubtitleStripSdh($0) }
                )
            } else {
                Text("Loading subtitle settings\u{2026}")
                    .font(Theme.Font.body)
                    .foregroundStyle(Theme.Palette.textSecondary)
            }
        }

        SettingsSection(String(localized: "Audio & Subtitle Language")) {
            Text("When playback starts, auto-select the audio and subtitle tracks in your preferred language (when a matching track exists).")
                .font(Theme.Font.caption)
                .foregroundStyle(Theme.Palette.textSecondary)
                .frame(maxWidth: 1100, alignment: .leading)
            // FEAT-84: the shared 78-language list, A–Z in the app's language, sentinels on top
            // (see `LanguageOptions`). Each primary picker has its fallback row under it. Pushed
            // list pages, not Menus: a tvOS Menu opens on its first entry, not the checked one
            // (see `SettingsListPickerRow`).
            SettingsListPickerRow(
                title: String(localized: "Audio"),
                selection: Binding(get: { model.preferredAudioLanguage }, set: { model.setPreferredAudioLanguage($0) }),
                options: LanguageOptions.codes(LanguageOptions.audioCodes, keeping: model.preferredAudioLanguage, pinned: 2),
                descriptionID: .subtitlesAudioLanguage,
                label: LanguageOptions.name(forCode:)
            )
            SettingsListPickerRow(
                title: String(localized: "Fallback Audio Language"),
                selection: fallbackAudio,
                options: LanguageOptions.codes(LanguageOptions.fallbackAudioCodes, keeping: fallbackAudio.wrappedValue, pinned: 2),
                descriptionID: .subtitlesFallbackAudioLanguage,
                label: LanguageOptions.name(forCode:)
            )
            SettingsListPickerRow(
                title: String(localized: "Subtitles"),
                selection: Binding(get: { model.preferredSubtitleLanguage }, set: { model.setPreferredSubtitleLanguage($0) }),
                options: LanguageOptions.codes(LanguageOptions.subtitleCodes, keeping: model.preferredSubtitleLanguage, pinned: 2),
                descriptionID: .subtitlesSubtitleLanguage,
                label: LanguageOptions.name(forCode:)
            )
            // Off stays Off: with Subtitles = Off the players ignore the fallback
            // (`SubtitleFallbackGuard`), so the row is hidden then, by the guard's own rule (a
            // normalized value, blank counts as Off; review r1 P3-3). Hidden, never disabled (a
            // disabled row is skipped by focus and reads as broken); Off is picked on the pushed
            // page, and the pop returns focus to the Subtitles row, so nothing focused leaves the
            // hierarchy.
            if !SubtitleFallbackGuard.isOff(primary: model.preferredSubtitleLanguage) {
                SettingsListPickerRow(
                    title: String(localized: "Fallback Subtitle Language"),
                    selection: Binding(get: { model.secondaryPreferredSubtitleLanguage }, set: { model.setSecondaryPreferredSubtitleLanguage($0) }),
                    options: LanguageOptions.codes(LanguageOptions.fallbackSubtitleCodes, keeping: model.secondaryPreferredSubtitleLanguage, pinned: 1),
                    descriptionID: .subtitlesFallbackSubtitleLanguage,
                    label: LanguageOptions.name(forCode:)
                )
            }
        }
    }
}

/// Subtitle appearance controls: a preview at true proportion plus text color, size, background,
/// bold and outline. Colors are `SubtitleColor` argb longs (0xAARRGGBB). Every player follows a change
/// live (spec S5): mpv and Aether through their settings watchers, the Apple player through its style
/// watcher. Text Color stays a custom swatch row: the kit has no colour-swatch primitive.
///
/// Size and Background are pushed lists (`SettingsListPickerRow`), not menus: a tvOS Menu opens on
/// its first entry, while the pushed page opens on the checked value, which matters with 29 sizes.
/// The values and their order come from the shared rules (`SubtitleSizeScale`,
/// `SubtitleBackgroundOpacity`) through `SubtitleStyleLabels`.
private struct SubtitleAppearanceControls: View {
    let style: SubtitleStyleState
    let onTextColor: (Int64) -> Void
    /// A size in sp, 12…40.
    let onSize: (Int32) -> Void
    /// A background opacity mark, 0 (Off) … 10 (100 %).
    let onBackgroundMark: (Int32) -> Void
    let onBold: (Bool) -> Void
    let onOutline: (Bool) -> Void
    let onStripSdh: (Bool) -> Void

    private let textColors: [(name: String, argb: Int64)] = [
        ("White", 0xFFFFFFFF), ("Yellow", 0xFFFFFF00), ("Cyan", 0xFF00FFFF), ("Green", 0xFF00FF00)
    ]

    var body: some View {
        preview

        controlRow(String(localized: "Text Color")) {
            ForEach(textColors, id: \.argb) { entry in
                Button { onTextColor(entry.argb) } label: {
                    SubtitleColorSwatch(
                        fill: color(entry.argb),
                        colorHex: UInt32(entry.argb & 0xFFFFFF),
                        isSelected: style.textColor == entry.argb
                    )
                }
                .buttonStyle(.borderless)
            }
        }

        SettingsListPickerRow(
            title: String(localized: "Size"),
            selection: Binding(
                get: { SubtitleStyleLabels.sizeSelection(sp: style.fontSizeSp) },
                set: { option in if let sp = Int32(option) { onSize(sp) } }
            ),
            options: SubtitleStyleLabels.sizeOptions,
            descriptionID: .subtitlesSize,
            label: SubtitleStyleLabels.sizeOptionLabel
        )
        .accessibilityIdentifier("subtitles_row_size")

        SettingsListPickerRow(
            title: String(localized: "Background"),
            selection: Binding(
                get: { SubtitleStyleLabels.backgroundSelection(argb: style.backgroundColor) },
                set: { option in if let mark = SubtitleStyleLabels.backgroundMark(option: option) { onBackgroundMark(mark) } }
            ),
            options: SubtitleStyleLabels.backgroundOptions(argb: style.backgroundColor),
            descriptionID: .subtitlesBackground,
            label: SubtitleStyleLabels.backgroundOptionLabel
        )
        .accessibilityIdentifier("subtitles_row_background")

        SettingsToggleRow(
            title: String(localized: "Bold"),
            subtitle: String(localized: "Use a heavier subtitle font"),
            isOn: Binding(get: { style.bold }, set: { onBold($0) }),
            descriptionID: .subtitlesBold
        )
        SettingsToggleRow(
            title: String(localized: "Outline"),
            subtitle: String(localized: "Draw an outline around text for readability"),
            isOn: Binding(get: { style.outlineEnabled }, set: { onOutline($0) }),
            descriptionID: .subtitlesOutline
        )
        SettingsToggleRow(
            title: String(localized: "Strip SDH Subtitles"),
            subtitle: String(localized: "Hide sound descriptions and speaker labels from text subtitles."),
            isOn: Binding(get: { style.stripSdh }, set: { onStripSdh($0) }),
            descriptionID: .subtitlesStripSdh
        )
    }

    /// The sample line over a neutral dark still, drawn by the Aether overlay's own line view with the
    /// style resolved for a 360-point-tall area: font, outline width and bottom padding at true
    /// proportion (27.5 pt at Medium, 61 pt at 222 %), with the real background, outline and bold.
    private var preview: some View {
        let resolved = SubtitleStylePreviewLayout.resolvedStyle(style)
        return ZStack(alignment: .bottom) {
            LinearGradient(
                colors: [Color(white: 0.30), Color(white: 0.16), Color(white: 0.08)],
                startPoint: .top, endPoint: .bottom
            )
            SubtitleStylePreviewLayout.sampleLine(style: resolved)
                .padding(.horizontal, SubtitleStylePreviewLayout.horizontalInset)
                .padding(.bottom, resolved.bottomPadding)
        }
        .frame(width: SubtitleStylePreviewLayout.size.width, height: SubtitleStylePreviewLayout.size.height)
        .clipShape(RoundedRectangle(cornerRadius: Theme.Radius.card))
        .accessibilityElement(children: .ignore)
        .accessibilityIdentifier("subtitle_style_preview")
    }

    @ViewBuilder
    private func controlRow<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.sm) {
            Text(title)
                .font(Theme.Font.caption)
                .foregroundStyle(Theme.Palette.textSecondary)
            HStack(spacing: Theme.Spacing.md) { content() }
        }
    }

    private func color(_ argb: Int64) -> Color {
        Color(
            .sRGB,
            red: Double((argb >> 16) & 0xFF) / 255.0,
            green: Double((argb >> 8) & 0xFF) / 255.0,
            blue: Double(argb & 0xFF) / 255.0,
            opacity: Double((argb >> 24) & 0xFF) / 255.0
        )
    }
}

/// The Settings subtitle preview's geometry and sample line (spec S5 4.1), shared by the pane and by
/// `SubtitleStylePreviewFitTests`, which measures `sampleLine` in every language at the largest size.
enum SubtitleStylePreviewLayout {
    /// A 16:9 frame at a third of the 1080-line screen, so the sample line is drawn at the size the
    /// Aether overlay draws it on the TV, scaled by 360/1080.
    static let size = CGSize(width: 640, height: 360)
    /// The inset on each side of the sample line inside the frame.
    static let horizontalInset: CGFloat = Theme.Spacing.md
    /// The width the sample line must fit in on one line.
    static var innerWidth: CGFloat { size.width - 2 * horizontalInset }

    /// The catalog key of the sample text: short in every language (about 12 characters) so it stays
    /// on one line at 222 % with Bold and Background on.
    static let sampleKey = "Sample text"

    /// The sample text in the app language. The literal is the same as `sampleKey`, written out so the
    /// compiler extracts it.
    static var sampleText: String { String(localized: "Sample text") }

    /// The style the preview draws: the Aether overlay's rule for a `size.height`-tall area.
    static func resolvedStyle(_ style: SubtitleStyleState) -> AetherSubtitleStyle {
        AetherSubtitleStyle.resolve(AetherSubtitleStyle.input(from: style), height: size.height)
    }

    /// The sample line exactly as the preview draws it (the Aether overlay's own line view).
    static func sampleLine(style: AetherSubtitleStyle, text: String = sampleText) -> AetherSubtitleLine {
        AetherSubtitleLine(text: text, style: style)
    }
}

/// A subtitle text-color swatch: selection wears a ring that contrasts with the swatch's own
/// fill; focus wears a slightly lighter ring in the same contrast colour (the Appearance theme
/// swatch's rule, `AppearanceSettingsPane.SwatchLabel`) AND lifts the circle (`SubtitleSwatchFocusLift`).
/// BUG-201 (GitHub #9): this swatch read `\.isFocused` and never used it, so focus was invisible.
/// The ring alone is not enough: `SwatchLabel` checks selection first, so a swatch that is focused
/// AND selected looked the same as one that is only selected, and focus usually lands on the
/// selected swatch. The lift is the cue that holds in every state. Reports "Text Color" to the
/// Settings explainer while focused.
private struct SubtitleColorSwatch: View {
    let fill: Color
    /// Raw RGB backing `fill`, so the selection ring can pick a shade that stays visible against it.
    let colorHex: UInt32
    let isSelected: Bool

    @Environment(\.isFocused) private var isFocused
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// `strokeBorder` (inside the circle), as the Appearance swatch draws it, so the ring never
    /// grows past the 46 pt frame and the lift's scale is the only thing that changes the footprint.
    private var ringColor: Color {
        let contrast = Theme.Palette.onColor(forFillHex: colorHex)
        if isSelected { return contrast }
        return isFocused ? contrast.opacity(0.8) : Theme.Palette.textSecondary.opacity(0.4)
    }

    private var ringWidth: CGFloat {
        if isSelected { return 4 }
        return isFocused ? 3 : 1
    }

    var body: some View {
        Circle()
            .fill(fill)
            .frame(width: 46, height: 46)
            .overlay(Circle().strokeBorder(ringColor, lineWidth: ringWidth))
            .modifier(SubtitleSwatchFocusLift())
            .padding(Theme.Spacing.xs)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: isFocused)
            .settingsDescription(.subtitlesTextColor, title: String(localized: "Text Color"), systemImage: "textformat")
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
