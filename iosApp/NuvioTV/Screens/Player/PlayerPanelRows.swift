import SwiftUI

// Rows shared by the player's popovers and pill content (both engines). They lived in
// PlayerTopPanel.swift until the swipe-down panel was removed (Insights, 2026-11-01).

/// One checkmark row of the Subtitles / Audio tab. DEFAULT tvOS button style on purpose: it draws
/// the white focus platter (the classic panel's focused-row look) and recolors the label itself.
/// `.borderless` would only brighten the label — invisible on an already-bright label (BUG-58
/// lesson) — and no explicit foreground color is set here so the platter's dark text wins.
struct PlayerPanelOptionRow: View {
    let option: PlayerPanelOption
    let identifierPrefix: String
    /// Above 1 the title of an unbadged row wraps, and a longer one is cut in the middle.
    var titleLineLimit: Int = 1
    let action: () -> Void
    #if DEBUG
    @Environment(\.subtitleStyleProbe) private var probe
    @State private var titleIdealWidth: CGFloat = 0
    #endif

    var body: some View {
        Button(action: action) {
            HStack(alignment: .firstTextBaseline, spacing: Theme.Spacing.md) {
                Image(systemName: "checkmark")
                    .font(Theme.Font.body.weight(.semibold))
                    .opacity(option.isSelected ? 1 : 0)
                    .frame(width: 34)
                VStack(alignment: .leading, spacing: 2) {
                    titleLine
                    if let detail = option.detail {
                        Text(detail)
                            .font(Theme.Font.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                Spacer(minLength: 0)
            }
            #if DEBUG
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { if option.badge != nil { report(row: $0) } }
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { if isTrackRow { probe?.audioRows[option.id] = $0 } }
            .background { if isTrackRow { AudioRowStateProbe(id: option.id, isSelected: option.isSelected) } }
            #endif
            .contentShape(Rectangle())
        }
        // The selected row is where the focus lands when an mpv popover opens.
        .playerOverlayDefaultFocus(option.isSelected)
        .modifier(PlayerPanelSpokenLabel(label: option.spokenLabel))
        .accessibilityIdentifier("\(identifierPrefix).\(option.id)")
        .accessibilityValue(Text(verbatim: option.isSelected ? "selected" : ""))
    }

    /// The title, then (spec S5 W4) the format badge. The title truncates first: the badge is fixed
    /// at its own width and has the higher layout priority, so it never truncates and never makes
    /// the row wider than the popover gives it.
    @ViewBuilder
    private var titleLine: some View {
        if let badge = option.badge {
            HStack(alignment: .firstTextBaseline, spacing: Theme.Spacing.sm) {
                Text(option.title)
                    .font(Theme.Font.body)
                    .lineLimit(1)
                    .truncationMode(.tail)
                    #if DEBUG
                    .background(alignment: .leading) {
                        // The title's unconstrained width, for the G5 probe only.
                        Text(option.title).font(Theme.Font.body).lineLimit(1).fixedSize().hidden()
                            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { titleIdealWidth = $0; report() }
                    }
                    .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { report(title: $0) }
                    #endif
                PlayerSubtitleFormatBadge(text: badge)
                    .fixedSize()
                    .layoutPriority(1)
                    #if DEBUG
                    .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { report(badge: $0) }
                    #endif
            }
            #if DEBUG
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { report(line: $0) }
            #endif
        } else {
            Text(option.title)
                .font(Theme.Font.body)
                .lineLimit(titleLineLimit)
                .truncationMode(titleLineLimit > 1 ? .middle : .tail)
                .multilineTextAlignment(.leading)
                .fixedSize(horizontal: false, vertical: titleLineLimit > 1)
                #if DEBUG
                .background(alignment: .topLeading) { if isTrackRow { titleCopies } }
                .onGeometryChange(for: CGSize.self) { $0.size } action: { if isTrackRow { probe?.audioTitles[option.id] = $0 } }
                #endif
        }
    }

    #if DEBUG
    /// The audio tab's track rows are the only ones the audio probe fields describe.
    private var isTrackRow: Bool { identifierPrefix == "player.panel.audio" }

    /// Hidden copies of a track title at its laid-out width: all of it, and one line of it.
    private var titleCopies: some View {
        ZStack(alignment: .topLeading) {
            Text(option.title).font(Theme.Font.body).fixedSize(horizontal: false, vertical: true)
                .onGeometryChange(for: CGSize.self) { $0.size } action: { probe?.audioTitlesFull[option.id] = $0 }
            Text(option.title).font(Theme.Font.body).lineLimit(1)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { probe?.audioLineHeight = $0 }
        }
        .hidden()
    }
    #endif

    #if DEBUG
    /// G5 (spec S5 8.2): the laid-out widths of a badged row's title, badge, title line and whole row
    /// (checkmark column included), plus the title's unconstrained width, keyed by the row's id
    /// (`SubtitleStyleProbe.badgeRows`).
    private func report(title: CGFloat? = nil, badge: CGFloat? = nil, line: CGFloat? = nil, row: CGFloat? = nil) {
        guard let probe else { return }
        var m = probe.badgeRows[option.id] ?? SubtitleStyleProbe.BadgeRow()
        if let title { m.title = title }
        if let badge { m.badge = badge }
        if let line { m.line = line }
        if let row { m.row = row }
        m.titleIdeal = titleIdealWidth
        m.spacing = Theme.Spacing.sm
        probe.badgeRows[option.id] = m
    }
    #endif
}

#if DEBUG
/// Reports an audio track row's selection and focus. A view of its own inside the button's label,
/// because only there does `isFocused` follow the button.
private struct AudioRowStateProbe: View {
    let id: String
    let isSelected: Bool
    @Environment(\.isFocused) private var isFocused
    @Environment(\.subtitleStyleProbe) private var probe

    var body: some View {
        Color.clear
            .onChange(of: isSelected, initial: true) { _, selected in
                if selected { probe?.audioSelected = id } else if probe?.audioSelected == id { probe?.audioSelected = nil }
            }
            .onChange(of: isFocused, initial: true) { _, focused in
                if focused { probe?.audioFocused = id } else if probe?.audioFocused == id { probe?.audioFocused = nil }
            }
    }
}
#endif

/// Spec S5 W4: a badged row's VoiceOver label (`PlayerPanelOption.spokenLabel`); a row without a
/// badge keeps the button's merged label untouched.
private struct PlayerPanelSpokenLabel: ViewModifier {
    let label: String?

    func body(content: Content) -> some View {
        if let label {
            content.accessibilityLabel(Text(verbatim: label))
        } else {
            content
        }
    }
}

/// Spec S5 W4: the subtitle format badge capsule ("ASS", "PGS", "VobSub", "DVB"), the name verbatim
/// (never translated). VoiceOver reads it as part of its row's label (`PlayerPanelOption.spokenLabel`).
struct PlayerSubtitleFormatBadge: View {
    let text: String

    var body: some View {
        Text(verbatim: text)
            .font(Theme.Font.caption.weight(.semibold))
            .lineLimit(1)
            .padding(.horizontal, 10)
            .padding(.vertical, 2)
            .overlay(Capsule().strokeBorder(lineWidth: 1.5).opacity(0.7))
            .opacity(0.85)
    }
}

/// Small uppercase column/section caption ("LANGUAGE", "SPEAKERS & HEADPHONES") — the classic
/// tvOS panel's column headers.
struct PlayerPanelSectionCaption: View {
    let text: String
    var body: some View {
        Text(text.uppercased())
            .font(Theme.Font.caption.weight(.semibold))
            .foregroundStyle(Theme.Palette.textSecondary)
            .padding(.bottom, Theme.Spacing.xxs)
    }
}

// MARK: - Overlay default focus (Insights device pass, 2026-11-01)

private struct PlayerOverlayFocusScopeKey: EnvironmentKey {
    static let defaultValue: Namespace.ID? = nil
}

extension EnvironmentValues {
    /// The focus scope of the mpv player's open popover or shelf (`MPVPlayerOverlay`); nil
    /// everywhere else (the native player's AVKit info panels place their own focus).
    var playerOverlayFocusScope: Namespace.ID? {
        get { self[PlayerOverlayFocusScopeKey.self] }
        set { self[PlayerOverlayFocusScopeKey.self] = newValue }
    }
}

/// Marks the view the focus should land on when an mpv popover or shelf opens (the selected row,
/// the first Cast card). Outside the mpv overlay's scope it does nothing.
private struct PlayerOverlayDefaultFocus: ViewModifier {
    @Environment(\.playerOverlayFocusScope) private var scope
    let preferred: Bool

    @ViewBuilder
    func body(content: Content) -> some View {
        if let scope {
            content.prefersDefaultFocus(preferred, in: scope)
        } else {
            content
        }
    }
}

extension View {
    func playerOverlayDefaultFocus(_ preferred: Bool) -> some View {
        modifier(PlayerOverlayDefaultFocus(preferred: preferred))
    }
}
