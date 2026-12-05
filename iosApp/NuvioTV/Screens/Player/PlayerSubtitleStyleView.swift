import SharedCore
import SwiftUI

// Spec S5 3.1 (layout A, chosen 2026-12-05): the Style view pushed inside the Subtitles popover on mpv
// and Aether. Every value, the summary and the capability are computed on each render from the panel
// model (the repository's latest published style and the selected track); none is stored here. A press
// never changes the screen itself: it writes through `PlayerTopPanelModel.styleEdit` (→
// `SubtitleStyleEdits.apply`) and the view follows when the repository publishes.

/// The Style view's decisions, pure so `PlayerSubtitleStyleViewTests` pins them: which rows are
/// enabled, the status line, the mpv background hint, the row summary and where focus opens.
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

    /// Whether the control `focus` is enabled: its row's flag (`enabled(_:_:)`), Back always. Every
    /// control in the view takes its `.disabled` from here, so the tests below cover what is drawn.
    static func controlEnabled(_ focus: Focus, _ capability: SubtitleStyleCapability) -> Bool {
        guard let row = row(for: focus) else { return true }
        return enabled(row, capability)
    }

    /// The delayed default focus (0.35 s after the view opens) applies only while the view is still
    /// open and the user has not moved: focus unset, or still where the focus engine first put it
    /// (sim: the engine's own pick is the header's Back target, which is why the delayed default
    /// exists). A user who already moved (Size to Background) keeps the control they are on.
    static func delayedDefaultApplies(viewStillOpen: Bool, userMoved: Bool) -> Bool {
        viewStillOpen && !userMoved
    }

    /// Whether a focus change is the user's move rather than the engine's first landing: there was a
    /// landing, the focus is on a control, and it is a different one. Pure; the view latches it.
    static func isUserMove(landing: Focus?, now: Focus?) -> Bool {
        guard let landing, let now else { return false }
        return now != landing
    }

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
    /// line (PGS, VobSub, DVB); a codec the badge table does not know is shown as given.
    static func status(_ capability: SubtitleStyleCapability, codec: String) -> String {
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

    /// Spec 2.4 / S5-D: mpv draws the background box only with the outline off
    /// (`MPVSubtitleStyleProps.borderStyle`), so with the outline on and a visible background the view
    /// says so. Never on Aether or the Apple player (both draw the box with the outline on), and not
    /// while the background control is disabled.
    static func showsBackgroundHint(engine: SubtitlePlayer, capability: SubtitleStyleCapability,
                                    outlineEnabled: Bool, backgroundARGB: Int64) -> Bool {
        engine == .mpv && capability.backgroundEnabled && outlineEnabled
            && SubtitleBackgroundOpacity.shared.alpha(argb: backgroundARGB) > 0
    }

    /// Where the focus opens: Size "+" when Size is enabled, else the header's Back target (a picture
    /// track, where every control is disabled and cannot take focus).
    static func defaultFocus(_ capability: SubtitleStyleCapability) -> Focus {
        capability.sizeEnabled ? .sizePlus : .back
    }

    /// The Subtitle Style row's one-line summary: "100% · White · Background Off". The colour part is
    /// left out for a stored colour none of the swatches is.
    static func summary(_ style: SubtitleStyleState) -> String {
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
    @FocusState private var focus: PlayerSubtitleStyleRules.Focus?
    /// The delayed default focus; cancelled when the view closes.
    @State private var defaultFocusTask: Task<Void, Never>?
    /// The first control the focus landed on after the view opened (the engine's pick), and whether
    /// the focus has since moved to another one (latched).
    @State private var focusLanding: PlayerSubtitleStyleRules.Focus?
    @State private var focusMoved = false
    #if DEBUG
    @Environment(\.subtitleStyleProbe) private var probe
    #endif

    /// The label column (spec 3.1).
    static let labelWidth: CGFloat = 240

    var body: some View {
        let capability = model.styleCapability
            ?? SubtitleStyleCapabilityRule.shared.resolve(player: .mpv, kind: .unknown, routedToMpv: false,
                                                         assSizeAvailable: false)
        let style = model.subtitleStyle ?? SubtitleStyleState.companion.DEFAULT
        VStack(alignment: .leading, spacing: Theme.Spacing.sm) {
            header(capability, style: style)
            sizeRow(capability, style: style)
            backgroundRow(capability, style: style)
            colorRow(capability, style: style)
            toggleRow(capability, style: style)
            resetRow(capability)
                #if DEBUG
                .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).maxY } action: { probe?.lastRowMaxY = $0 }
                #endif
        }
        .frame(maxWidth: 1100, alignment: .leading)
        .frame(maxWidth: .infinity, alignment: .topLeading)
        .fixedSize(horizontal: false, vertical: true)
        #if DEBUG
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { probe?.styleView = $0 }
        #endif
        .defaultFocus($focus, PlayerSubtitleStyleRules.defaultFocus(capability))
        .onAppear {
            // The row that opened this view leaves the tree in the same pass; park the focus on the
            // default control once SwiftUI has drawn it (the Sync Line list's pattern), unless the
            // user has already moved inside the view.
            let target = PlayerSubtitleStyleRules.defaultFocus(capability)
            focusLanding = focus
            focusMoved = false
            defaultFocusTask?.cancel()
            defaultFocusTask = Task { @MainActor in
                try? await Task.sleep(nanoseconds: 350_000_000)
                guard !Task.isCancelled,
                      PlayerSubtitleStyleRules.delayedDefaultApplies(
                          viewStillOpen: model.subtitlesSubview?.kind == .style, userMoved: focusMoved)
                else { return }
                focus = target
            }
        }
        .onChange(of: focus) { _, now in
            if focusLanding == nil {
                focusLanding = now
            } else if PlayerSubtitleStyleRules.isUserMove(landing: focusLanding, now: now) {
                focusMoved = true
            }
        }
        .onDisappear {
            defaultFocusTask?.cancel()
            defaultFocusTask = nil
            #if DEBUG
            probe?.styleView = nil
            probe?.lastRowMaxY = nil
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
                    Text(String(localized: "‹ Subtitles")).font(Theme.Font.meta).lineLimit(1).fixedSize()
                }
                .focused($focus, equals: .back)
                .playerOverlayDefaultFocus(PlayerSubtitleStyleRules.defaultFocus(capability) == .back)
                .accessibilityIdentifier("player.panel.style.back")
                PlayerPanelSectionCaption(text: String(localized: "Style"))
                    .padding(.bottom, 0)
            }
            Text(PlayerSubtitleStyleRules.status(capability, codec: model.selectedSubtitleCodec))
                .font(Theme.Font.meta)
                .foregroundStyle(Theme.Palette.textSecondary)
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("player.panel.style.status")
            if let engine = model.styleEngine,
               PlayerSubtitleStyleRules.showsBackgroundHint(engine: engine, capability: capability,
                                                            outlineEnabled: style.outlineEnabled,
                                                            backgroundARGB: style.backgroundColor) {
                Text(String(localized: "On this player the background shows when Outline is off."))
                    .font(Theme.Font.meta)
                    .foregroundStyle(Theme.Palette.textSecondary)
                    .lineLimit(1)
                    .accessibilityIdentifier("player.panel.style.hint")
            }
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
        let value = SubtitleStyleLabels.background(argb: style.backgroundColor)
        let title = String(localized: "Background")
        return labelled(title) {
            stepper(title: title, value: value, capability: capability,
                    minus: .backgroundMinus, plus: .backgroundPlus, id: "background",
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
                    .disabled(!PlayerSubtitleStyleRules.controlEnabled(.color(index), capability))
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
                    model.styleEdit(SubtitleStyleEdit.SetBold(enabled: !style.bold))
                }
                Text(String(localized: "Outline"))
                    .font(Theme.Font.body)
                    .foregroundStyle(PlayerSubtitleStyleRules.enabled(.outline, capability)
                                     ? Theme.Palette.textPrimary : Theme.Palette.textSecondary)
                    .lineLimit(1)
                    .accessibilityHidden(true)
                toggle(on: style.outlineEnabled, capability: capability, focusValue: .outline,
                       title: String(localized: "Outline"), id: "outline") {
                    model.styleEdit(SubtitleStyleEdit.SetOutline(enabled: !style.outlineEnabled))
                }
            }
        }
    }

    private func resetRow(_ capability: SubtitleStyleCapability) -> some View {
        HStack(spacing: 0) {
            Spacer().frame(width: Self.labelWidth)
            Button { model.styleEdit(SubtitleStyleEdit.ResetFive()) } label: {
                Text(String(localized: "Reset to Default")).font(Theme.Font.meta).lineLimit(1).fixedSize()
            }
            .disabled(!PlayerSubtitleStyleRules.controlEnabled(.reset, capability))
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
    /// platter), so the focused chip is visible on the solid popover surface.
    private func stepper(title: String, value: String, capability: SubtitleStyleCapability,
                         minus: PlayerSubtitleStyleRules.Focus, plus: PlayerSubtitleStyleRules.Focus, id: String,
                         onMinus: @escaping () -> Void, onPlus: @escaping () -> Void) -> some View {
        let minusEnabled = PlayerSubtitleStyleRules.controlEnabled(minus, capability)
        let plusEnabled = PlayerSubtitleStyleRules.controlEnabled(plus, capability)
        return HStack(spacing: Theme.Spacing.xs) {
            Button(action: onMinus) { Text(verbatim: "\u{2212}").font(Theme.Font.meta).lineLimit(1).frame(minWidth: 30) }
                .disabled(!minusEnabled)
                .focused($focus, equals: minus)
                .accessibilityLabel(Text(String(localized: "Decrease \(title)")))
                .accessibilityValue(Text(value))
                .accessibilityIdentifier("player.panel.style.\(id).minus")
            Text(value)
                .font(Theme.Font.body.monospacedDigit())
                .foregroundStyle(minusEnabled || plusEnabled ? Theme.Palette.textPrimary : Theme.Palette.textSecondary)
                .lineLimit(1)
                .fixedSize()
                .frame(minWidth: 220)
                .accessibilityIdentifier("player.panel.style.\(id).value")
            Button(action: onPlus) { Text(verbatim: "+").font(Theme.Font.meta).lineLimit(1).frame(minWidth: 30) }
                .disabled(!plusEnabled)
                .focused($focus, equals: plus)
                .playerOverlayDefaultFocus(PlayerSubtitleStyleRules.defaultFocus(capability) == plus)
                .accessibilityLabel(Text(String(localized: "Increase \(title)")))
                .accessibilityValue(Text(value))
                .accessibilityIdentifier("player.panel.style.\(id).plus")
        }
    }

    private func toggle(on: Bool, capability: SubtitleStyleCapability, focusValue: PlayerSubtitleStyleRules.Focus,
                        title: String, id: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(PlayerSubtitleStyleRules.onOff(on)).font(Theme.Font.meta).lineLimit(1).frame(minWidth: 90)
        }
        .disabled(!PlayerSubtitleStyleRules.controlEnabled(focusValue, capability))
        .focused($focus, equals: focusValue)
        .accessibilityLabel(Text(title))
        .accessibilityValue(Text(PlayerSubtitleStyleRules.onOff(on)))
        .accessibilityIdentifier("player.panel.style.\(id)")
    }
}
