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
            if model.aetherEngine && model.aetherSystemCaptionStyle {
                // Settings › Player › "Use Apple TV caption style": Aether's text subtitles ignore the rows
                // below (`AetherSubtitleStyle.Input.system`); every other player still follows them.
                Text("Use Apple TV caption style is on in Settings › Player, so Aether's text subtitles take their look from tvOS Settings › Accessibility › Subtitles and Captioning. The rows below still style the other players.")
                    .font(Theme.Font.caption)
                    .foregroundStyle(Theme.Palette.textSecondary)
                    .frame(maxWidth: 1100, alignment: .leading)
            }
            if let style = model.subtitleStyle {
                SubtitleAppearanceControls(
                    style: style,
                    onTextColor: { model.setSubtitleTextColor($0) },
                    onSize: { model.setSubtitleFontSize($0) },
                    onBackgroundMark: { model.setSubtitleBackgroundMark($0) },
                    onBold: { model.toggleSubtitleBold() },
                    onOutline: { model.toggleSubtitleOutline() },
                    onStripSdh: { model.toggleSubtitleStripSdh() }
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
    /// A switch press: flips the stored value (the row's own `isOn` is ignored, see
    /// `SettingsViewModel.toggleSubtitleBold`).
    let onBold: () -> Void
    let onOutline: () -> Void
    let onStripSdh: () -> Void
    #if DEBUG
    /// Spec S5 G4: laid-out sizes for `debug_subtitlePreviewProbe` (never accessibility frames).
    @State private var probeRowWidth: CGFloat = 0
    @State private var probeBox: CGSize = .zero
    @State private var probeLine: CGSize = .zero
    @State private var probeOneLine: CGSize = .zero
    #endif

    var body: some View {
        // The preview's list row: full width, the frame leading (the row's own alignment), so the row's
        // content width can be measured for G4 without moving the preview.
        preview
            .frame(maxWidth: .infinity, alignment: .leading)
            #if DEBUG
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { probeRowWidth = $0 }
            .overlay(alignment: .topLeading) { previewProbe }
            #endif

        controlRow(String(localized: "Text Color")) {
            ForEach(SubtitleTextColorSwatch.all) { swatch in
                Button { onTextColor(swatch.argb) } label: {
                    SubtitleColorSwatch(swatch: swatch, isSelected: swatch.matches(style.textColor))
                        .settingsDescription(.subtitlesTextColor, title: String(localized: "Text Color"), systemImage: "textformat")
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
            isOn: Binding(get: { style.bold }, set: { _ in onBold() }),
            descriptionID: .subtitlesBold
        )
        SettingsToggleRow(
            title: String(localized: "Outline"),
            subtitle: String(localized: "Draw an outline around text for readability"),
            isOn: Binding(get: { style.outlineEnabled }, set: { _ in onOutline() }),
            descriptionID: .subtitlesOutline
        )
        SettingsToggleRow(
            title: String(localized: "Strip SDH Subtitles"),
            subtitle: String(localized: "Hide sound descriptions and speaker labels from text subtitles."),
            isOn: Binding(get: { style.stripSdh }, set: { _ in onStripSdh() }),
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
                #if DEBUG
                .onGeometryChange(for: CGSize.self) { $0.size } action: { probeLine = $0 }
                // The same line unwrapped (its ideal one-line size), hidden: a background never
                // changes the layout.
                .background {
                    SubtitleStylePreviewLayout.sampleLine(style: resolved)
                        .fixedSize()
                        .hidden()
                        .onGeometryChange(for: CGSize.self) { $0.size } action: { probeOneLine = $0 }
                }
                #endif
                .padding(.horizontal, SubtitleStylePreviewLayout.horizontalInset)
                .padding(.bottom, resolved.bottomPadding)
        }
        .frame(width: SubtitleStylePreviewLayout.size.width, height: SubtitleStylePreviewLayout.size.height)
        #if DEBUG
        .onGeometryChange(for: CGSize.self) { $0.size } action: { probeBox = $0 }
        #endif
        .clipShape(RoundedRectangle(cornerRadius: Theme.Radius.card))
        .accessibilityElement(children: .ignore)
        .accessibilityIdentifier("subtitle_style_preview")
    }

    #if DEBUG
    /// `row=` the list row's content width, `box=` the preview frame, `line=` the sample line as laid
    /// out, `one=` the same line unwrapped, `sp=` the stored size. One line ⇔ `line` height equals
    /// `one` height. `bg= tc= bold= ol=` are the stored style fields the fixture restore puts back
    /// (S5-fix review r2 P3: the wrong-slot leg checks none of them moved).
    private var previewProbe: some View {
        func size(_ s: CGSize) -> String { String(format: "%.1f,%.1f", s.width, s.height) }
        return Text(verbatim: "row=\(String(format: "%.1f", probeRowWidth)) box=\(size(probeBox)) "
                    + "line=\(size(probeLine)) one=\(size(probeOneLine)) sp=\(style.fontSizeSp) "
                    + "slot=\(ActiveProfileProvider.shared.activeProfileId) pin=\(SubtitleSizeRestorePin.active) "
                    + SubtitleStyleSnapshotText.fields(style))
            .font(.system(size: 8))
            .opacity(0.011)
            .allowsHitTesting(false)
            .accessibilityIdentifier("debug_subtitlePreviewProbe")
    }
    #endif

    @ViewBuilder
    private func controlRow<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.sm) {
            Text(title)
                .font(Theme.Font.caption)
                .foregroundStyle(Theme.Palette.textSecondary)
            HStack(spacing: Theme.Spacing.md) { content() }
        }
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
