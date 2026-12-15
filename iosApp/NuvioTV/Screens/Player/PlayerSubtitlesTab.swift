import SharedCore
import SwiftUI

/// Where the Subtitles tab parks the focus when its sub-view changes (review r3 P2-1), pure: back from
/// the Style view on the Subtitle Style row, back from Sync Line on the Sync Line button, into Sync
/// Line on its list (`syncLineFocus`). nil: nothing to land (the Style view lands its own default),
/// and the tab's pending landing ends.
enum SubtitlesTabLanding: Equatable {
    case styleRow, syncLineButton, syncLineList

    static func target(from old: SubtitlesSubviewKind?, to new: SubtitlesSubviewKind?) -> SubtitlesTabLanding? {
        switch (old, new) {
        case (.style?, nil): return .styleRow
        case (.syncLine?, nil): return .syncLineButton
        case (_, .syncLine?) where old != .syncLine: return .syncLineList
        default: return nil
        }
    }

    enum SyncLineFocus: Equatable { case cancel, cue(Int) }

    /// Review r4 P2-1: where a Sync Line landing step puts the focus, read from the session's state
    /// WHEN the step acts (never from which callback ran first): the anchored cue once the cues are
    /// in and one is anchored, else Cancel.
    static func syncLineFocus(cuesLoaded: Bool, failed: Bool, anchor: Int?) -> SyncLineFocus {
        guard cuesLoaded, !failed, let anchor else { return .cancel }
        return .cue(anchor)
    }

    /// How long after the change the focus is written: the list (or Cancel) must be drawn first.
    static let delaySec: TimeInterval = 0.35
}

/// Subtitles tab: Off, then the file's embedded text tracks, then addon-fetched subtitles — one
/// checkmark row each, plus (when the engine supports it) a "Timing" row to nudge subtitle sync.
/// Sections are labelled only when both embedded and addon rows exist.
struct PlayerSubtitlesTab: View {
    @ObservedObject var model: PlayerTopPanelModel

    /// The tab's own focus targets: the rows that open a sub-view (focus returns to them when it
    /// closes) and the Sync Line list's controls. The sub-view itself is the panel model's
    /// `subtitlesSubview` (spec S5 3.1), so Menu backs out of it one level.
    private enum TabFocus: Hashable { case styleRow, row, cancel, cue(Int) }

    @FocusState private var syncFocus: TabFocus?
    /// The tab's one delayed focus landing (`FocusLandingSession`): the return to the row that opened
    /// a sub-view, Sync Line's Cancel and its anchored cue. It ends when the tab goes, when a sub-view
    /// opens or closes again, on a pick and on the user's first move (review r3 P2-1).
    @StateObject private var landing = FocusLandingSession(budget: 1)

    var body: some View {
        // A stack, not a Group: a Group's modifiers would apply to the switched branch, whose
        // `onDisappear` fires on every sub-view change and would end the landing just started.
        VStack(alignment: .leading, spacing: 0) {
            switch model.subtitlesSubview {
            case .style:
                PlayerSubtitleStyleView(model: model, backgroundOutcome: nil)
            case .syncLine(let session):
                syncLineList(session)
            case nil:
                tabBody
            }
        }
        // Back from a sub-view (Menu, its Back target, a picked cue): the focus goes to the row that
        // opened it, once the list is drawn again. Into Sync Line: Cancel. Every change first ends
        // the landing still pending from the previous one.
        .onChange(of: model.subtitlesSubview?.kind) { old, new in
            guard let target = SubtitlesTabLanding.target(from: old, to: new) else {
                landing.end()
                return
            }
            land(on: target)
        }
        .onDisappear { landing.end() }
    }

    /// The focus for `target`, decided when the step acts (the Sync Line list's from its state then).
    private func focusNow(_ target: SubtitlesTabLanding) -> TabFocus {
        switch target {
        case .styleRow: return .styleRow
        case .syncLineButton: return .row
        case .syncLineList:
            guard case .syncLine(let open) = model.subtitlesSubview else { return .cancel }
            switch SubtitlesTabLanding.syncLineFocus(cuesLoaded: open.cues != nil, failed: open.failed,
                                                     anchor: Self.syncLineAnchor(open)) {
            case .cancel: return .cancel
            case .cue(let index): return .cue(index)
            }
        }
    }

    /// Starts the tab's landing on `target` (any earlier one ends).
    private func land(on target: SubtitlesTabLanding) {
        landing.start { session in
            guard await session.wait(SubtitlesTabLanding.delaySec), session.mayAct() else { return }
            syncFocus = focusNow(target)
        }
    }

    /// The windowed index of the cue nearest the captured position, or nil (no cues, none anchored).
    private static func syncLineAnchor(_ session: SyncLineSession) -> Int? {
        guard let cues = session.cues else { return nil }
        let windowed = SubtitleSyncLine.shared.window(cues: cues, capturedPositionMs: session.capturedMs,
                                                      currentDelayMs: Int32(session.delayAtCaptureMs))
        return SubtitleSyncLine.shared.anchorIndex(windowed: windowed, capturedPositionMs: session.capturedMs,
                                                   currentDelayMs: Int32(session.delayAtCaptureMs))
            .map { Int(truncating: $0) }
    }

    /// A press on one of the tab's own controls: the pending landing must not move the focus away
    /// from what the user is using.
    private func picked(_ action: () -> Void) {
        landing.userPicked()
        action()
    }

    @ViewBuilder
    private var tabBody: some View {
        let options = model.subtitles
        let embedded = options.filter { $0.group == .embedded }
        let addon = options.filter { $0.group == .addon }
        let off = options.first { $0.group == .off }
        let labelled = !embedded.isEmpty && !addon.isEmpty

        // Scrolls with focus (addon lists can run to a dozen+ rows); we own the container now, so
        // lazy/scrolling content no longer breaks the panel's height measurement.
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: Theme.Spacing.xxs) {
                if model.styleEngine != nil { styleRow }
                PlayerPanelSectionCaption(text: String(localized: "Subtitles"))
                    .padding(.top, model.styleEngine != nil ? Theme.Spacing.sm : 0)
                if let off { row(off) }
                if labelled { PlayerPanelSectionCaption(text: String(localized: "Embedded")).padding(.top, Theme.Spacing.sm) }
                ForEach(embedded) { row($0) }
                if labelled { PlayerPanelSectionCaption(text: String(localized: "From addons")).padding(.top, Theme.Spacing.sm) }
                ForEach(addon) { row($0) }
                if embedded.isEmpty && addon.isEmpty {
                    HStack(spacing: Theme.Spacing.xs) {
                        if model.subtitlesSearching { ProgressView().scaleEffect(0.6) }
                        Text(model.subtitlesSearching
                             ? String(localized: "Searching addon subtitles…")
                             : String(localized: "No subtitles for this title"))
                            .font(Theme.Font.body)
                            .foregroundStyle(Theme.Palette.textSecondary)
                    }
                    .padding(.top, Theme.Spacing.xs)
                }
                if model.supportsSubtitleDelay {
                    PlayerPanelSectionCaption(text: String(localized: "Timing")).padding(.top, Theme.Spacing.sm)
                    subtitleDelayRow
                    if model.syncLineAvailable { syncLineRow }
                }
            }
            .frame(maxWidth: 1100, alignment: .leading)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .frame(maxHeight: 520, alignment: .top)
    }

    /// Spec S5 3.1: the entry to the Style view, above the track list, with a one-line summary of the
    /// current style. The popover still opens on the selected track; Up reaches this row.
    private var styleRow: some View {
        Button { picked { model.openStyleView() } } label: {
            HStack(alignment: .firstTextBaseline, spacing: Theme.Spacing.md) {
                Image(systemName: "textformat.size")
                    .font(Theme.Font.body.weight(.semibold))
                    .frame(width: 34)
                VStack(alignment: .leading, spacing: 2) {
                    Text(String(localized: "Subtitle Style"))
                        .font(Theme.Font.body)
                        .lineLimit(1)
                    if let style = model.subtitleStyle {
                        Text(PlayerSubtitleStyleRules.summary(style, styleSetByAppleTV: model.styleSetByAppleTV))
                            .font(Theme.Font.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.right")
                    .font(Theme.Font.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
            }
            .contentShape(Rectangle())
        }
        .focused($syncFocus, equals: .styleRow)
        .accessibilityIdentifier("player.panel.subtitleStyle")
    }

    private func row(_ option: PlayerPanelOption) -> some View {
        PlayerPanelOptionRow(option: option, identifierPrefix: "player.panel.subtitle") {
            picked { model.onSelectSubtitle?(option.group == .off ? nil : option) }
        }
    }

    // MARK: - Timing (subtitle delay)

    /// One row: coarse ±1s chips flank fine ±0.1s chips around a monospaced value label, mirroring
    /// mobile's step (`SUBTITLE_DELAY_STEP_MS` = 100ms) with tvOS-friendly ±1s jumps for the remote.
    /// D-pad friendly: five focusable buttons (default tvOS button style, matching every other
    /// panel row — `PlayerPanelOptionRow`'s doc comment explains why a custom style would be
    /// invisible here) plus a conditional Reset.
    private var subtitleDelayRow: some View {
        let delayMs = model.subtitleDelayMs
        let delaySec = Double(delayMs) / 1000.0
        // Device pass 2026-11-01: label above the chips (it used to take a 200 pt column in the
        // same row, which with the chips ran past the popover's right edge). Every chip stays in
        // ONE HStack: Sync Line must remain one Right past Reset (P5 device pass, below).
        return VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            Text(String(localized: "Subtitle Delay"))
                .font(Theme.Font.body)
                .foregroundStyle(Theme.Palette.textPrimary)
                .lineLimit(1)
            subtitleDelayChips(delayMs: delayMs, delaySec: delaySec)
        }
    }

    private func subtitleDelayChips(delayMs: Int, delaySec: Double) -> some View {
        HStack(spacing: Theme.Spacing.xs) {
            delayButton(String(localized: "−1 s")) { applyDelay(delayMs - 1000) }
                .accessibilityIdentifier("player.panel.subtitleDelay.minus1")
            delayButton(String(localized: "−0.1 s")) { applyDelay(delayMs - 100) }
                .accessibilityIdentifier("player.panel.subtitleDelay.minus")
            Text(String(format: "%+.2f s", delaySec))
                .font(Theme.Font.body.monospacedDigit())
                .foregroundStyle(Theme.Palette.textPrimary)
                .lineLimit(1)
                .fixedSize()
                .frame(minWidth: 90)
                .accessibilityIdentifier("player.panel.subtitleDelay.value")
            delayButton(String(localized: "+0.1 s")) { applyDelay(delayMs + 100) }
                .accessibilityIdentifier("player.panel.subtitleDelay.plus")
            delayButton(String(localized: "+1 s")) { applyDelay(delayMs + 1000) }
                .accessibilityIdentifier("player.panel.subtitleDelay.plus1")
            // Always mounted: removing Reset when it reached 0 took the focused control away and
            // the engine dropped focus somewhere else in the panel. At 0 it is a no-op.
            Button { picked { if delayMs != 0 { applyDelay(0) } } } label: { Text(String(localized: "Reset")).font(Theme.Font.meta).lineLimit(1).fixedSize() }
                .accessibilityIdentifier("player.panel.subtitleDelay.reset")
            // P5 device pass (2026-10-20): a Sync Line button on its own row below the chips was
            // unreachable on hardware (Down from any chip went nowhere; the focus engine never
            // crossed into it). In the same HStack it is one Right past Reset.
            if model.syncLineAvailable {
                Button { picked(startSyncLine) } label: { Text(String(localized: "Sync Line")).font(Theme.Font.meta).lineLimit(1).fixedSize() }
                    .focused($syncFocus, equals: .row)
                    .accessibilityIdentifier("player.panel.syncLine")
            }
        }
    }

    private func delayButton(_ label: String, action: @escaping () -> Void) -> some View {
        Button { picked(action) } label: { Text(label).font(Theme.Font.meta).lineLimit(1).fixedSize() }
    }

    private func applyDelay(_ ms: Int) {
        let clamped = min(Int(SubtitleAudioModelsKt.SUBTITLE_DELAY_MAX_MS),
                          max(Int(SubtitleAudioModelsKt.SUBTITLE_DELAY_MIN_MS), ms))
        model.onSubtitleDelayChange?(clamped)
    }

    // MARK: - Sync Line (P5 B19)

    /// The caption under the Timing row; the button itself lives in `subtitleDelayRow`.
    private var syncLineRow: some View {
        Text(String(localized: "Press Sync Line while a line is spoken, then pick that line."))
            .font(Theme.Font.meta)
            .foregroundStyle(Theme.Palette.textSecondary)
            .padding(.top, Theme.Spacing.xxs)
    }

    private func startSyncLine() {
        let captured = model.syncLineCapturePositionMs?() ?? 0
        let delayAtCapture = model.subtitleDelayMs
        let session = SyncLineSession(capturedMs: captured, delayAtCaptureMs: delayAtCapture)
        let sessionID = session.id
        // Cancel exists as soon as the list does; the tab's landing parks focus there (`body`'s
        // `onChange`) so the engine never falls back to the tab row (which selects on focus) while
        // the cues load.
        model.startSyncLine(session)
        Task { @MainActor in
            let loaded = await Self.loadSyncLineCues(model.syncLineCues, deadlineSeconds: Self.syncLineDeadlineSeconds)
            guard case .syncLine(let open) = model.subtitlesSubview, open.id == sessionID else { return }
            if let loaded {
                model.updateSyncLine(id: sessionID) { $0.cues = loaded }
                let anchor = Self.syncLineAnchor(SyncLineSession(capturedMs: captured, delayAtCaptureMs: delayAtCapture, cues: loaded))
                print("[SyncLine] captured=\(captured)ms delay=\(delayAtCapture)ms cues=\(loaded.count) anchor=\(anchor.map { "\($0)" } ?? "-")")
            } else {
                model.updateSyncLine(id: sessionID) { $0.failed = true }
            }
            landOnSyncLineStep()
        }
    }

    /// How long the Sync Line list waits for cues before it shows the failure line.
    static let syncLineDeadlineSeconds: Double = 12

    /// A cue fetch that hangs or fails must not hang the panel: nil once the deadline passes, even
    /// when the loader ignores cancellation (BUG-237: the old task group joined the hung loader,
    /// so the sheet kept spinning past 12 s). Same race as the native sheet's `loadCues`.
    static func loadSyncLineCues(_ loader: (() async -> [SubtitleSyncCue]?)?,
                                 deadlineSeconds: Double) async -> [SubtitleSyncCue]? {
        guard let loader else { return nil }
        return await SyncLineDeadline.value(within: deadlineSeconds) { await loader() }
    }

    /// The cues are in (or failed). If the list's first step has already acted (Cancel), one more step
    /// in the SAME landing moves to where the state now says; if it has not acted yet, or the landing
    /// has not started, `extend` does nothing and that first step reads the loaded state itself.
    /// Stands down if the user moved or picked since the list opened, or the list closed.
    private func landOnSyncLineStep() {
        landing.extend { session in
            guard await session.wait(SubtitlesTabLanding.delaySec),
                  model.subtitlesSubview?.kind == .syncLine, session.mayAct()
            else { return }
            syncFocus = focusNow(.syncLineList)
        }
    }

    private func syncLineList(_ session: SyncLineSession) -> some View {
        let windowed: [SubtitleSyncCue] = session.cues.map {
            SubtitleSyncLine.shared.window(cues: $0, capturedPositionMs: session.capturedMs,
                                           currentDelayMs: Int32(session.delayAtCaptureMs))
        } ?? []
        return ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: Theme.Spacing.xxs) {
                PlayerPanelSectionCaption(text: String(localized: "Sync Line"))
                Button(action: endSyncSession) {
                    Text(String(localized: "Cancel")).font(Theme.Font.body)
                }
                .focused($syncFocus, equals: .cancel)
                .accessibilityIdentifier("player.panel.syncLine.cancel")
                if session.failed {
                    syncMessage(String(localized: "Unable to load subtitle lines"), id: "player.panel.syncLine.unavailable")
                } else if session.cues == nil {
                    HStack(spacing: Theme.Spacing.xs) {
                        ProgressView().scaleEffect(0.6)
                        Text(String(localized: "Loading subtitle lines…"))
                            .font(Theme.Font.body)
                            .foregroundStyle(Theme.Palette.textSecondary)
                    }
                    .padding(.top, Theme.Spacing.xs)
                } else if windowed.isEmpty {
                    syncMessage(String(localized: "No subtitle lines found"), id: "player.panel.syncLine.empty")
                } else {
                    ForEach(Array(windowed.enumerated()), id: \.offset) { index, cue in
                        Button {
                            let delay = Int(SubtitleSyncLine.shared.delayMs(capturedPositionMs: session.capturedMs,
                                                                           cueStartMs: cue.startTimeMs))
                            model.onSubtitleDelayChange?(delay)
                            endSyncSession()
                        } label: {
                            Text(verbatim: "\(Self.clock(cue.startTimeMs))  \(Self.firstLine(cue.text))")
                                .font(Theme.Font.body)
                                .lineLimit(2)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .focused($syncFocus, equals: .cue(index))
                        .accessibilityIdentifier("player.panel.syncLine.cue.\(index)")
                    }
                }
            }
            .frame(maxWidth: 1100, alignment: .leading)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .frame(maxHeight: 520, alignment: .top)
        .defaultFocus($syncFocus, .cancel)
    }

    private func syncMessage(_ text: String, id: String) -> some View {
        Text(text)
            .font(Theme.Font.body)
            .foregroundStyle(Theme.Palette.textSecondary)
            .padding(.top, Theme.Spacing.xs)
            .accessibilityIdentifier(id)
    }

    /// Cancel or a picked cue: back to the track list; the focus returns to the Sync Line button
    /// (`body`'s `onChange`).
    private func endSyncSession() {
        model.closeSubtitlesSubview()
    }

    private static func clock(_ ms: Int64) -> String {
        let total = max(0, Int(ms / 1000))
        let h = total / 3600, m = (total % 3600) / 60, s = total % 60
        return h > 0 ? String(format: "%d:%02d:%02d", h, m, s) : String(format: "%02d:%02d", m, s)
    }

    private static func firstLine(_ text: String) -> String {
        text.split(whereSeparator: \.isNewline).first.map(String.init) ?? text
    }
}
