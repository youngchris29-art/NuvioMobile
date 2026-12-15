import SharedCore
import SwiftUI

// Spec S5 3.1 (layout A, chosen 2026-12-05): the Style view pushed inside the Subtitles popover on mpv
// and Aether. Every value, the summary and the capability are computed on each render from the panel
// model (the repository's latest published style and the selected track); none is stored here. A press
// never changes the screen itself: it writes through `PlayerTopPanelModel.styleEdit` (→
// `SubtitleStyleEdits.apply`) and the view follows when the repository publishes.

/// The Style view's decisions, pure so `PlayerSubtitleStyleViewTests` pins them: which rows are
/// enabled, the status line, the row summary and where focus opens.
enum PlayerSubtitleStyleRules {
    /// The view's controls, top to bottom.
    enum Row: CaseIterable, Equatable {
        case size, background, textColor, bold, outline, reset
    }

    /// The focusable controls.
    enum Focus: Hashable {
        case back
        case sizeMinus, sizePlus
        case backgroundMinus, backgroundPlus
        case color(Int)
        case bold, outline
        case reset
    }

    /// The row a focusable control belongs to; nil for the header's Back target, which is never
    /// disabled.
    static func row(for focus: Focus) -> Row? {
        switch focus {
        case .back: return nil
        case .sizeMinus, .sizePlus: return .size
        case .backgroundMinus, .backgroundPlus: return .background
        case .color: return .textColor
        case .bold: return .bold
        case .outline: return .outline
        case .reset: return .reset
        }
    }

    /// Whether the control `focus` is enabled: its row's flag (`enabled(_:_:)`), Back always; and
    /// Background − / + never while the Apple TV's caption style decides the background
    /// (`backgroundOutcome == .system`, S5-fix F2; nil on mpv and Aether). On Aether with "Use Apple TV
    /// caption style" on (`styleSetByAppleTV`) no row is enabled: the Apple TV's style draws the text, so
    /// a press would change nothing on screen. Every control in the view takes its `.disabled` from here,
    /// so the tests below cover what is drawn.
    static func controlEnabled(_ focus: Focus, _ capability: SubtitleStyleCapability,
                               backgroundOutcome: AppleCaptionBackgroundRule.Outcome?,
                               styleSetByAppleTV: Bool = false) -> Bool {
        guard let row = row(for: focus) else { return true }
        if styleSetByAppleTV { return false }
        if row == .background, backgroundOutcome == .system { return false }
        return enabled(row, capability)
    }

    /// The status line while "Use Apple TV caption style" is on (Aether): where the style comes from.
    static var setByAppleTVStatus: String {
        String(localized: "These subtitles use the Apple TV caption style. To style them here, turn it off in Settings › Player.")
    }

    /// The Subtitle Style row's summary while "Use Apple TV caption style" is on.
    static var setByAppleTVSummary: String { String(localized: "Apple TV caption style") }

    /// S5-fix F2: the label in the Background value slot while the system caption style decides the
    /// background (one line, in the slot the percentage uses).
    static var backgroundSetBySystemLabel: String { String(localized: "Set by Apple TV") }

    /// The Background row's value slot: "Set by Apple TV" in the `.system` state, else the stored
    /// opacity ("Off", "50%").
    static func backgroundValue(_ style: SubtitleStyleState, backgroundOutcome: AppleCaptionBackgroundRule.Outcome?) -> String {
        backgroundOutcome == .system ? backgroundSetBySystemLabel
            : SubtitleStyleLabels.background(argb: style.backgroundColor)
    }

    /// The edit Reset to Default sends (S5-fix F2): `ResetKeepingBackground` in the `.system` state, so
    /// the stored background the other players use is never reset from a row the user cannot change;
    /// `ResetFive` otherwise. The shared `SubtitleStyleResetRule` decides.
    static func resetEdit(backgroundOutcome: AppleCaptionBackgroundRule.Outcome?) -> SubtitleStyleEdit {
        SubtitleStyleResetRule.shared.edit(backgroundSetBySystem: backgroundOutcome == .system)
    }

    /// The delayed default focus: 0.35 s after the view opens, one step (sim: the focus engine's own
    /// pick is the header's Back target, which is why the default exists). Whether it may still act
    /// is `FocusLandingRule` (shared with the pushed Settings lists, review r2 P2-1).
    static let delayedDefaultSec: TimeInterval = 0.35

    /// Whether `row` is enabled for `capability` (the shared rule decides; this only reads it).
    static func enabled(_ row: Row, _ capability: SubtitleStyleCapability) -> Bool {
        switch row {
        case .size: return capability.sizeEnabled
        case .background: return capability.backgroundEnabled
        case .textColor: return capability.textColorEnabled
        case .bold: return capability.boldEnabled
        case .outline: return capability.outlineEnabled
        case .reset: return capability.resetEnabled
        }
    }

    /// The header's status line for the capability. `codec` names the picture format in the picture
    /// line (PGS, VobSub, DVB); a codec the badge table does not know is shown as given. With
    /// `styleSetByAppleTV` every line but the picture one says the Apple TV's style is in charge (a
    /// picture subtitle is drawn as authored either way).
    static func status(_ capability: SubtitleStyleCapability, codec: String, styleSetByAppleTV: Bool = false) -> String {
        if styleSetByAppleTV, capability.status != .picture { return setByAppleTVStatus }
        switch capability.status {
        case .showsNow:
            return String(localized: "Changes show now and are saved to this profile.")
        case .nextLine:
            return String(localized: "Changes show on the next subtitle line and are saved to this profile.")
        case .noSubtitle:
            return String(localized: "No subtitle is on. Changes apply when you pick one.")
        case .picture:
            let format = SubtitleAudioModelsKt.subtitleFormatBadgeForCodec(codec: codec)?.label
                ?? codec.trimmingCharacters(in: .whitespaces).uppercased()
            return String(localized: "This subtitle is a picture (\(format)), so style settings can't change it.")
        case .assSizeOnly:
            return String(localized: "Styled subtitles (ASS) keep their own colours and outline. Size changes their scale on this Apple TV.")
        case .assKeepsLook:
            return String(localized: "Styled subtitles (ASS) keep their own look. Style applies to plain text subtitles.")
        default:
            return String(localized: "Changes show now and are saved to this profile.")
        }
    }

    /// Decision AN (2026-12-05): the header's Back target. Inside the Subtitles popover (mpv, Aether)
    /// it reads "‹ Subtitles", the level it returns to; on the Apple player the view is its own sheet
    /// opened from the transport bar, so it reads "‹ Back". No engine yet counts as the popover.
    static func backLabel(engine: SubtitlePlayer?) -> String {
        engine == .apple ? "‹ " + String(localized: "Back") : String(localized: "‹ Subtitles")
    }

    /// Where the focus opens: Size "+" when Size is enabled, else the header's Back target (a picture
    /// track or the Apple TV caption style, where every control is disabled and cannot take focus).
    static func defaultFocus(_ capability: SubtitleStyleCapability, styleSetByAppleTV: Bool = false) -> Focus {
        capability.sizeEnabled && !styleSetByAppleTV ? .sizePlus : .back
    }

    /// The Subtitle Style row's one-line summary: "100% · White · Background Off". The colour part is
    /// left out for a stored colour none of the swatches is. "Apple TV caption style" while that style
    /// is in charge.
    static func summary(_ style: SubtitleStyleState, styleSetByAppleTV: Bool = false) -> String {
        if styleSetByAppleTV { return setByAppleTVSummary }
        let size = SubtitleStyleLabels.percent(Int(SubtitleSizeScale.shared.shownPercent(sp: style.fontSizeSp)))
        let background = String(localized: "Background \(SubtitleStyleLabels.background(argb: style.backgroundColor))")
        let parts = [size, SubtitleTextColorSwatch.matching(style.textColor)?.name, background].compactMap { $0 }
        return parts.joined(separator: " \u{00B7} ")
    }

    static func onOff(_ on: Bool) -> String {
        on ? String(localized: "On") : String(localized: "Off")
    }
}

/// The Style view (spec S5 3.1): a header ("STYLE", the "‹ Subtitles" Back target, the status line)
/// and five rows with their labels in a 240 pt column. Every row stays mounted (a control that leaves
/// the tree takes the focus with it, `PlayerSubtitlesTab`'s Reset lesson); a "+" or "−" at its limit
/// stays focusable and does nothing.
///
/// Size budget (G1): it must fit the Subtitles popover's content box, 1180 × 560 less the popover's
/// 24 pt padding on each side (1132 × 512), measured in the sim (see the batch doc).
struct PlayerSubtitleStyleView: View {
    @ObservedObject var model: PlayerTopPanelModel
    /// S5-fix F2: who decides the caption background, read by the Apple player's sheet before it was
    /// built (its own state); nil from the mpv and Aether popover. (Aether's whole-style switch is
    /// `model.styleSetByAppleTV` instead.)
    let backgroundOutcome: AppleCaptionBackgroundRule.Outcome?
    @FocusState private var focus: PlayerSubtitleStyleRules.Focus?
    /// The delayed default focus (one step); ends on the user's first move or when the view closes.
    @StateObject private var landing = FocusLandingSession(budget: 1)
    #if DEBUG
    @Environment(\.subtitleStyleProbe) private var probe
    #endif

    /// The label column (spec 3.1).
    static let labelWidth: CGFloat = 240
    /// The stepper's value slot (S5-fix F2: a fixed width for "Set by Apple TV", so a long translation
    /// shrinks to 0.7 and then truncates instead of pushing "+" right).
    static let valueSlotWidth: CGFloat = 220

    var body: some View {
        let capability = model.styleCapability
            ?? SubtitleStyleCapabilityRule.shared.resolve(player: .mpv, kind: .unknown, routedToMpv: false,
                                                         assSizeAvailable: false)
        let style = model.subtitleStyle ?? SubtitleStyleState.companion.DEFAULT
        VStack(alignment: .leading, spacing: Theme.Spacing.sm) {
            // The header and every row are full-width focus sections (S5-fix F3): the focus engine looks
            // for the next control in the strip straight above or below the focused one, and Back sits
            // in the 240 pt label column left of every control, so without a section per row an Up from
            // Size - or Size + found nothing (Back unreachable) and a control with no neighbour straight
            // above or below (a swatch, Background +) stayed put or skipped a row. The expected moves are
            // `PlayerSubtitleStyleFocusMap`; the UI legs compare the live engine with it.
            header(capability, style: style)
                .frame(maxWidth: .infinity, alignment: .leading)
                .focusSection()
            VStack(alignment: .leading, spacing: Theme.Spacing.sm) {
                sizeRow(capability, style: style).focusSection()
                backgroundRow(capability, style: style).focusSection()
                colorRow(capability, style: style).focusSection()
                toggleRow(capability, style: style).focusSection()
                resetRow(capability)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .focusSection()
                    #if DEBUG
                    .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).maxY } action: { probe?.lastRowMaxY = $0 }
                    #endif
            }
        }
        .frame(maxWidth: 1100, alignment: .leading)
        .frame(maxWidth: .infinity, alignment: .topLeading)
        .fixedSize(horizontal: false, vertical: true)
        #if DEBUG
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { probe?.styleView = $0 }
        #endif
        .defaultFocus($focus, PlayerSubtitleStyleRules.defaultFocus(capability, styleSetByAppleTV: model.styleSetByAppleTV))
        .onAppear {
            // The row that opened this view leaves the tree in the same pass; park the focus on the
            // default control once SwiftUI has drawn it (the Sync Line list's pattern), unless the
            // user has already moved inside the view.
            let target = PlayerSubtitleStyleRules.defaultFocus(capability, styleSetByAppleTV: model.styleSetByAppleTV)
            landing.start { session in
                guard await session.wait(PlayerSubtitleStyleRules.delayedDefaultSec),
                      model.subtitlesSubview?.kind == .style, session.mayAct()
                else { return }
                focus = target
            }
        }
        .onDisappear {
            landing.end()
            #if DEBUG
            probe?.styleView = nil
            probe?.lastRowMaxY = nil
            probe?.sizeValue = nil
            probe?.backgroundValue = nil
            probe?.backgroundMinus = nil
            probe?.backgroundPlus = nil
            #endif
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("player.panel.style")
    }

    // MARK: Header

    private func header(_ capability: SubtitleStyleCapability, style: SubtitleStyleState) -> some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xxs) {
            HStack(alignment: .center, spacing: Theme.Spacing.md) {
                Button { _ = model.menuBack(.style) } label: {
                    Text(PlayerSubtitleStyleRules.backLabel(engine: model.styleEngine)).font(Theme.Font.meta).lineLimit(1).fixedSize()
                }
                .focused($focus, equals: .back)
                .playerOverlayDefaultFocus(PlayerSubtitleStyleRules.defaultFocus(capability, styleSetByAppleTV: model.styleSetByAppleTV) == .back)
                .accessibilityIdentifier("player.panel.style.back")
                PlayerPanelSectionCaption(text: String(localized: "Style"))
                    .padding(.bottom, 0)
            }
            Text(PlayerSubtitleStyleRules.status(capability, codec: model.selectedSubtitleCodec,
                                                 styleSetByAppleTV: model.styleSetByAppleTV))
                .font(Theme.Font.meta)
                .foregroundStyle(Theme.Palette.textSecondary)
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("player.panel.style.status")
        }
    }

    // MARK: Rows

    private func sizeRow(_ capability: SubtitleStyleCapability, style: SubtitleStyleState) -> some View {
        let value = SubtitleStyleLabels.size(sp: style.fontSizeSp)
        let title = String(localized: "Size")
        return labelled(title) {
            stepper(title: title, value: value, capability: capability,
                    minus: .sizeMinus, plus: .sizePlus, id: "size",
                    onMinus: { model.styleEdit(SubtitleStyleEdit.SizeStep(delta: -1)) },
                    onPlus: { model.styleEdit(SubtitleStyleEdit.SizeStep(delta: 1)) })
        }
    }

    private func backgroundRow(_ capability: SubtitleStyleCapability, style: SubtitleStyleState) -> some View {
        let value = PlayerSubtitleStyleRules.backgroundValue(style, backgroundOutcome: backgroundOutcome)
        let title = String(localized: "Background")
        return labelled(title) {
            stepper(title: title, value: value, capability: capability,
                    minus: .backgroundMinus, plus: .backgroundPlus, id: "background",
                    fixedLabel: backgroundOutcome == .system,
                    onMinus: { model.styleEdit(SubtitleStyleEdit.OpacityStep(delta: -1)) },
                    onPlus: { model.styleEdit(SubtitleStyleEdit.OpacityStep(delta: 1)) })
        }
    }

    private func colorRow(_ capability: SubtitleStyleCapability, style: SubtitleStyleState) -> some View {
        labelled(String(localized: "Text Color")) {
            HStack(spacing: Theme.Spacing.md) {
                ForEach(Array(SubtitleTextColorSwatch.all.enumerated()), id: \.element.id) { index, swatch in
                    let selected = swatch.matches(style.textColor)
                    Button { model.styleEdit(SubtitleStyleEdit.SetTextColor(argb: swatch.argb)) } label: {
                        SubtitleColorSwatch(swatch: swatch, isSelected: selected)
                    }
                    .buttonStyle(.borderless)
                    .disabled(!PlayerSubtitleStyleRules.controlEnabled(.color(index), capability,
                                                                       backgroundOutcome: backgroundOutcome,
                                                                       styleSetByAppleTV: model.styleSetByAppleTV))
                    .focused($focus, equals: .color(index))
                    .accessibilityLabel(Text(swatch.name))
                    .accessibilityAddTraits(selected ? .isSelected : [])
                    .accessibilityIdentifier("player.panel.style.color.\(index)")
                }
            }
        }
    }

    private func toggleRow(_ capability: SubtitleStyleCapability, style: SubtitleStyleState) -> some View {
        labelled(String(localized: "Bold")) {
            HStack(spacing: Theme.Spacing.lg) {
                toggle(on: style.bold, capability: capability, focusValue: .bold,
                       title: String(localized: "Bold"), id: "bold") {
                    model.styleEdit(SubtitleStyleEdit.ToggleBold())
                }
                Text(String(localized: "Outline"))
                    .font(Theme.Font.body)
                    .foregroundStyle(PlayerSubtitleStyleRules.controlEnabled(.outline, capability,
                                                                             backgroundOutcome: backgroundOutcome,
                                                                             styleSetByAppleTV: model.styleSetByAppleTV)
                                     ? Theme.Palette.textPrimary : Theme.Palette.textSecondary)
                    .lineLimit(1)
                    .accessibilityHidden(true)
                toggle(on: style.outlineEnabled, capability: capability, focusValue: .outline,
                       title: String(localized: "Outline"), id: "outline") {
                    model.styleEdit(SubtitleStyleEdit.ToggleOutline())
                }
            }
        }
    }

    private func resetRow(_ capability: SubtitleStyleCapability) -> some View {
        HStack(spacing: 0) {
            Spacer().frame(width: Self.labelWidth)
            Button { model.styleEdit(PlayerSubtitleStyleRules.resetEdit(backgroundOutcome: backgroundOutcome)) } label: {
                Text(String(localized: "Reset to Default")).font(Theme.Font.meta).lineLimit(1).fixedSize()
            }
            .disabled(!PlayerSubtitleStyleRules.controlEnabled(.reset, capability, backgroundOutcome: backgroundOutcome,
                                                               styleSetByAppleTV: model.styleSetByAppleTV))
            .focused($focus, equals: .reset)
            .accessibilityIdentifier("player.panel.style.reset")
        }
    }

    // MARK: Pieces

    private func labelled<Content: View>(_ title: String, @ViewBuilder content: () -> Content) -> some View {
        HStack(alignment: .center, spacing: 0) {
            Text(title)
                .font(Theme.Font.body)
                .foregroundStyle(Theme.Palette.textPrimary)
                .lineLimit(1)
                .frame(width: Self.labelWidth, alignment: .leading)
                .accessibilityHidden(true)
            content()
            Spacer(minLength: 0)
        }
    }

    /// [−] value [+], the Subtitle Delay chip pattern. Default tvOS button style (the white focus
    /// platter), so the focused chip is visible on the solid popover surface. `fixedLabel` (S5-fix F2,
    /// "Set by Apple TV"): the value is a label in a fixed 220 pt slot, one line, scaled down to 0.7
    /// and then truncated at the tail, so the row and the view keep their heights and "+" stays put.
    private func stepper(title: String, value: String, capability: SubtitleStyleCapability,
                         minus: PlayerSubtitleStyleRules.Focus, plus: PlayerSubtitleStyleRules.Focus, id: String,
                         fixedLabel: Bool = false,
                         onMinus: @escaping () -> Void, onPlus: @escaping () -> Void) -> some View {
        let minusEnabled = PlayerSubtitleStyleRules.controlEnabled(minus, capability, backgroundOutcome: backgroundOutcome,
                                                                   styleSetByAppleTV: model.styleSetByAppleTV)
        let plusEnabled = PlayerSubtitleStyleRules.controlEnabled(plus, capability, backgroundOutcome: backgroundOutcome,
                                                                  styleSetByAppleTV: model.styleSetByAppleTV)
        return HStack(spacing: Theme.Spacing.xs) {
            Button(action: onMinus) { Text(verbatim: "\u{2212}").font(Theme.Font.meta).lineLimit(1).frame(minWidth: 30) }
                .disabled(!minusEnabled)
                .focused($focus, equals: minus)
                .accessibilityLabel(Text(String(localized: "Decrease \(title)")))
                .accessibilityValue(Text(value))
                .accessibilityIdentifier("player.panel.style.\(id).minus")
                #if DEBUG
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { frame in
                    if id == "background" { probe?.backgroundMinus = frame }
                }
                #endif
            valueText(value, fixedLabel: fixedLabel,
                      color: minusEnabled || plusEnabled ? Theme.Palette.textPrimary : Theme.Palette.textSecondary)
                .accessibilityIdentifier("player.panel.style.\(id).value")
                #if DEBUG
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { frame in
                    if id == "size" { probe?.sizeValue = frame }
                    if id == "background" { probe?.backgroundValue = frame }
                }
                #endif
            Button(action: onPlus) { Text(verbatim: "+").font(Theme.Font.meta).lineLimit(1).frame(minWidth: 30) }
                .disabled(!plusEnabled)
                .focused($focus, equals: plus)
                .playerOverlayDefaultFocus(PlayerSubtitleStyleRules.defaultFocus(capability, styleSetByAppleTV: model.styleSetByAppleTV) == plus)
                .accessibilityLabel(Text(String(localized: "Increase \(title)")))
                .accessibilityValue(Text(value))
                .accessibilityIdentifier("player.panel.style.\(id).plus")
                #if DEBUG
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { frame in
                    if id == "background" { probe?.backgroundPlus = frame }
                }
                #endif
        }
    }

    /// The stepper's value: today's text (at least 220 wide, never truncated) or, for `fixedLabel`,
    /// the fixed 220 pt slot. Same font either way, so the height matches the other values.
    @ViewBuilder
    private func valueText(_ value: String, fixedLabel: Bool, color: Color) -> some View {
        if fixedLabel {
            Text(value)
                .font(Theme.Font.body.monospacedDigit())
                .foregroundStyle(color)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .truncationMode(.tail)
                .frame(width: Self.valueSlotWidth)
        } else {
            Text(value)
                .font(Theme.Font.body.monospacedDigit())
                .foregroundStyle(color)
                .lineLimit(1)
                .fixedSize()
                .frame(minWidth: Self.valueSlotWidth)
        }
    }

    private func toggle(on: Bool, capability: SubtitleStyleCapability, focusValue: PlayerSubtitleStyleRules.Focus,
                        title: String, id: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(PlayerSubtitleStyleRules.onOff(on)).font(Theme.Font.meta).lineLimit(1).frame(minWidth: 90)
        }
        .disabled(!PlayerSubtitleStyleRules.controlEnabled(focusValue, capability, backgroundOutcome: backgroundOutcome,
                                                           styleSetByAppleTV: model.styleSetByAppleTV))
        .focused($focus, equals: focusValue)
        .accessibilityLabel(Text(title))
        .accessibilityValue(Text(PlayerSubtitleStyleRules.onOff(on)))
        .accessibilityIdentifier("player.panel.style.\(id)")
    }
}
