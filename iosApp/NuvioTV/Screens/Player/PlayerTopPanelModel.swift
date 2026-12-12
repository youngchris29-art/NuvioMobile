import Combine
import SharedCore
import SwiftUI

// Engine-agnostic backing model for the player's pills (Info · Cast · Chapters · Up Next) and tool
// popovers (Subtitles · Audio · Playback). The native screen fills it through
// `NativePlayerPanelAdapter`, the mpv screen through `MPVPlayerPanelAdapter`; Cast comes from
// `PlayerInsightsLoader`. Closures rather than a protocol keep it a plain ObservableObject the
// SwiftUI views observe directly. (The swipe-down top panel it was built for is gone, 2026-11-01.)

/// One selectable row in the Subtitles or Audio tab.
struct PlayerPanelOption: Identifiable, Equatable {
    enum Group: Equatable { case off, embedded, addon, audio, chapter }
    /// Stable id: the rendition NAME on the native path (AVPlayer keys options by name), the mpv
    /// track id on the mpv path. `"off"` for the Off row.
    let id: String
    let title: String
    /// Secondary line ("Forced", "SDH", addon name…); nil = none.
    var detail: String? = nil
    let group: Group
    var isSelected: Bool
    /// Spec S5 W4: the subtitle format badge drawn after the title ("ASS", "PGS", "VobSub", "DVB",
    /// verbatim); nil = none. Set on mpv and Aether subtitle rows only.
    var badge: String? = nil

    /// Spec S5 W4: what VoiceOver reads for a badged row, as ONE element: the full title (never the
    /// truncated text), then the badge name, then the detail line, comma-separated ("en · Signs,
    /// ASS"). The accessibility value stays "selected" / "", so the badge is part of the label, not
    /// the value. nil when the row has no badge: the button's own merged label is kept.
    var spokenLabel: String? {
        guard let badge else { return nil }
        return ([title, badge] + [detail].compactMap { $0 }).joined(separator: ", ")
    }
}

/// One capsule in the Info tab's metadata row ("53 min", "4K", "Dolby Vision"…).
struct PlayerPanelChip: Identifiable, Hashable {
    let text: String
    var symbol: String? = nil
    /// Marks the runtime chip so the catalog runtime can stand in until playback reports one.
    var isRuntime = false
    var id: String { text }
}

/// One row of the Chapters tab (both engines). `id` is the chapter's index in the list.
struct PlayerPanelChapter: Identifiable, Equatable {
    let id: Int
    let title: String
    let sec: Double
    var isCurrent: Bool
}

/// Info tab content: what's-playing header, metadata chips, live stream rows.
struct PlayerPanelInfo: Equatable {
    var header: NativeInfoHeader
    var chips: [PlayerPanelChip] = []
    var rows: [NativeInfoRow] = []
    /// Badge-pack chips for what is playing (upstream 344117e73), under the title; empty hides the
    /// row. Fed by `PlayerTopPanelModel.setBadgeFacts` / `setBadgeSettings`.
    var badges: [StreamBadgeInfo] = []
}

// MARK: - Insights contracts (2026-11-01)

/// The text pills under the timeline (Rivulet / AVKit tvOS 26 layout), in display order. Native
/// hosts them as `customInfoViewControllers`; mpv draws its own row and content shelf. Both show
/// the same content views (`PlayerInfoTab`, `PlayerCastContent`, `PlayerChaptersTab`,
/// `PlayerUpNextContent`).
enum PlayerInfoPill: String, CaseIterable, Identifiable {
    case info, cast, chapters, upNext
    var id: String { rawValue }

    var title: String {
        switch self {
        case .info: return String(localized: "Info")
        case .cast: return String(localized: "Cast")
        case .chapters: return String(localized: "Chapters")
        case .upNext: return String(localized: "Up Next")
        }
    }

    /// Info always; Cast when the setting is on and someone is known; Chapters when the file has
    /// any; Up Next when there is a next episode.
    @MainActor
    static func visible(for model: PlayerTopPanelModel) -> [PlayerInfoPill] {
        var out: [PlayerInfoPill] = [.info]
        if model.castEnabled, !model.people.isEmpty { out.append(.cast) }
        if !model.chapters.isEmpty { out.append(.chapters) }
        if model.upNext != nil { out.append(.upNext) }
        return out
    }
}

/// One card in the Cast pill. `id` is the TMDB person id.
struct PlayerPanelPerson: Identifiable, Equatable {
    let id: Int
    let name: String
    /// Character (cast) or job(s) (crew); nil = unknown.
    let role: String?
    let photo: URL?
    let isCrew: Bool
    var isGuest = false

    /// Unique per card: the credits builder emits a person twice when they are both cast and key crew.
    var cardKey: String { isCrew ? "\(id)-crew" : "\(id)" }
}

/// One display-only poster in the compact actor view.
struct PlayerPanelKnownFor: Identifiable, Equatable {
    let id: String
    let title: String
    let poster: URL?
}

/// The compact actor view's content (`PlayerPanelPerson` + the TMDB person summary).
struct PlayerPanelPersonDetail: Equatable {
    let id: Int
    let name: String
    let photo: URL?
    let knownForDepartment: String?
    /// "1956 – 2024" / "Born 1974"; nil when unknown.
    let lifeDates: String?
    let biography: String?
    let knownFor: [PlayerPanelKnownFor]
}

/// The Up Next pill's card.
struct PlayerPanelUpNext: Equatable {
    let title: String
    /// "S1 · E5"
    let subtitle: String?
    let still: URL?
}

@MainActor
final class PlayerTopPanelModel: ObservableObject {
    @Published var info: PlayerPanelInfo

    // MARK: Insights (Cast pill)

    /// Cast first, then key crew. Empty hides the Cast pill. Filled by `PlayerInsightsLoader`.
    @Published var people: [PlayerPanelPerson] = []
    /// "Show cast in player" (`PlayerTuning.showCastInPlayer`), read when the model is built.
    @Published var castEnabled: Bool = PlayerTuning.showCastInPlayer
    /// The person whose compact actor view is open; nil = the card row.
    @Published var actorView: PlayerPanelPerson?
    /// The open actor view's detail; nil while it loads (the view draws from `actorView` meanwhile).
    @Published var actorDetail: PlayerPanelPersonDetail?
    /// True when the open actor view's detail fetch finished without a result.
    @Published var actorDetailFailed = false
    /// The card last opened, so focus returns to it when the actor view closes.
    @Published var lastOpenedCardKey: String?
    /// Asked to load the actor view's detail (set by the loader).
    var onOpenPerson: ((PlayerPanelPerson) -> Void)?

    /// Opens the compact actor view for a card.
    func openPerson(_ person: PlayerPanelPerson) {
        lastOpenedCardKey = person.cardKey
        actorDetail = nil
        actorDetailFailed = false
        actorView = person
        onOpenPerson?(person)
    }

    /// The Cast actor view only: closes it and returns true (press consumed), or returns false when
    /// it is not open. The native player's Cast pill calls this (it has no Subtitles sub-view); the
    /// mpv and Aether Menu paths call `menuBack(_:)` with the effective sub-view.
    @discardableResult
    func menuBack() -> Bool { menuBack(.actor) }

    /// Menu, one level at a time (spec S5 3.1): closes `effective` (`OverlaySubviewRule.effective`,
    /// computed by the caller from the open overlay) and returns true, or returns false when there is
    /// nothing to back out of. Focus returns to the row that opened it: the Cast card
    /// (`lastOpenedCardKey`), the Subtitle Style row or the Sync Line button (`PlayerSubtitlesTab`
    /// follows `subtitlesSubview` going nil).
    @discardableResult
    func menuBack(_ effective: OverlaySubviewRule.Effective?) -> Bool {
        switch effective {
        case .actor:
            guard actorView != nil else { return false }
            actorView = nil
            actorDetail = nil
            actorDetailFailed = false
            return true
        case .style, .syncLine:
            guard let open = subtitlesSubview, open.kind == (effective == .style ? .style : .syncLine) else { return false }
            closeSubtitlesSubview()
            return true
        case nil:
            return false
        }
    }

    /// Every sub-view the overlays own goes (an overlay closed or another one opened). `keepActor`:
    /// the Cast shelf is the one opening, which keeps its actor view as before (the shelf-to-shelf
    /// walk).
    func clearSubviews(keepActor: Bool = false) {
        if !keepActor { _ = menuBack(.actor) }
        closeSubtitlesSubview()
    }

    // MARK: Subtitles popover sub-views (spec S5 3.1)

    /// The Subtitles popover's sub-view: the Style view or Sync Line with its session; nil = the
    /// track list. Counts for Menu only while the Subtitles popover is the open overlay
    /// (`OverlaySubviewRule`); every close and open path also sets it to nil.
    @Published var subtitlesSubview: SubtitlesSubview?

    func openStyleView() {
        if subtitlesSubview?.kind != .style { subtitlesSubview = .style }
    }

    func closeSubtitlesSubview() {
        if subtitlesSubview != nil { subtitlesSubview = nil }
    }

    /// Sync Line: the session is stored here so Menu backs out of it one level like the Style view.
    func startSyncLine(_ session: SyncLineSession) {
        subtitlesSubview = .syncLine(session)
    }

    /// Updates the open Sync Line session `id` (its cues arrived, or the load failed); a session that
    /// is no longer open is left alone.
    func updateSyncLine(id: UUID, _ change: (inout SyncLineSession) -> Void) {
        guard case .syncLine(var session) = subtitlesSubview, session.id == id else { return }
        change(&session)
        subtitlesSubview = .syncLine(session)
    }

    // MARK: Subtitle style (spec S5 3.1)

    /// Which player draws the subtitle, for the Style view's capability; nil hides the Subtitle Style
    /// row (the native panel, whose style button is wave W3 part B).
    @Published var styleEngine: SubtitlePlayer?
    /// The selected subtitle row's engine codec ("" for Off, unknown or not yet named).
    @Published var selectedSubtitleCodec: String = ""
    /// The selected subtitle kind (`MPVSubtitleKind.selected`, for mpv and Aether rows alike).
    @Published var selectedSubtitleKind: SubtitleTrackKind = .unknown
    /// The profile's subtitle style as last published by `PlayerSettingsRepository`; nil before the
    /// first value. Never written by the view: a press writes the repository and this follows.
    @Published private(set) var subtitleStyle: SubtitleStyleState?
    /// Aether with Settings › Player › "Use Apple TV caption style" on: the Apple TV's caption style draws
    /// the text subtitles, so the Style view says so and its rows are off. Set by the Aether controller only.
    @Published var styleSetByAppleTV = false
    /// A Style view press (wired by the engine adapter to `SubtitleStyleEdits.apply`).
    var onStyleEdit: ((SubtitleStyleEdit) -> Void)?
    private var styleWatcher: FlowWatcher?

    /// What the Style view enables and says, from the shared rule; nil while no engine is set.
    var styleCapability: SubtitleStyleCapability? {
        guard let engine = styleEngine else { return nil }
        return SubtitleStyleCapabilityRule.shared.resolve(player: engine, kind: selectedSubtitleKind,
                                                         routedToMpv: false, assSizeAvailable: false)
    }

    func setSubtitleStyle(_ style: SubtitleStyleState?) {
        if style != subtitleStyle { subtitleStyle = style }
    }

    /// The selected track from a published row snapshot (`MPVPlaybackState.subtitleTracks`).
    func setSelectedSubtitle(from tracks: [PlayerTrack]) {
        let kind = MPVSubtitleKind.selected(in: tracks)
        let codec = tracks.first { $0.id != MPVSubtitleKind.offRowID && $0.isSelected }?.codec ?? ""
        if kind != selectedSubtitleKind { selectedSubtitleKind = kind }
        if codec != selectedSubtitleCodec { selectedSubtitleCodec = codec }
    }

    /// Follows the shared player settings for the life of the model (seeded synchronously, so the
    /// Style view never opens a frame before its values).
    func watchSubtitleStyle() {
        guard styleWatcher == nil else { return }
        PlayerSettingsRepository.shared.ensureLoaded()
        setSubtitleStyle((PlayerSettingsRepository.shared.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle)
        styleWatcher = FlowWatcherKt.watch(PlayerSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let value = emitted as? PlayerSettingsUiState else { return }
            self.setSubtitleStyle(value.subtitleStyle)
        }
    }

    /// One Style view press.
    func styleEdit(_ edit: SubtitleStyleEdit) {
        onStyleEdit?(edit)
    }

    // MARK: Up Next pill

    /// nil hides the Up Next pill. Filled by each engine from its `NextEpisodeEngine`.
    @Published var upNext: PlayerPanelUpNext?
    var onPlayUpNext: (() -> Void)?
    /// Subtitles tab rows in display order: Off first (like the system panel), then the file's own
    /// tracks, then addon-fetched ones. Empty while nothing is known yet.
    @Published var subtitles: [PlayerPanelOption] = []
    /// True until the addon subtitle fetch has finished — drives the "Searching…" empty state.
    @Published var subtitlesSearching = true
    @Published var audio: [PlayerPanelOption] = []
    /// Human name of the current audio output route ("Living Room", "AirPods Pro", "Apple TV").
    @Published var outputRouteName = ""
    /// Whether the Audio tab offers the system route picker (AirPlay/Bluetooth). False on engines
    /// that don't drive AVAudioSession routing.
    @Published var canPickRoute = true
    /// mpv audio effects (P5 B20). nil hides the rows (the native engine).
    @Published var audioEffects: PlayerAudioEffectsState?
    /// Aether: Boost and Dialogue shape the audio as PCM, which turns Dolby Atmos passthrough off
    /// (the Audio tab says so while either is on). Set from `MPVPlaybackState.engine`.
    var audioShapingEndsAtmos = false
    var onAudioBoostChange: ((Int) -> Void)?
    var onAudioModeChange: ((PlayerAudioMode) -> Void)?

    /// Current subtitle delay in milliseconds (0 = none, positive = subtitles later). Meaningless
    /// while `supportsSubtitleDelay` is false.
    @Published var subtitleDelayMs: Int = 0
    /// Whether the current engine can re-time subtitles at all — false hides the Subtitles tab's
    /// "Timing" row entirely. mpv sets this true (`MPVPlayerPanelAdapter`); the native AVPlayer
    /// adapter leaves it false until the delay mechanism lands (beta.15 §B3).
    @Published var supportsSubtitleDelay: Bool = false
    /// Sync Line (P5 B19): an external subtitle is selected and its cues can be loaded.
    @Published var syncLineAvailable = false
    /// Chapters tab rows; empty hides the tab. mpv fills it from `chapter-list`, the native engine
    /// from the remux's libavformat chapters (`NativePlayerPanelAdapter`, P4).
    @Published var chapters: [PlayerPanelChapter] = []

    /// nil = Off.
    var onSelectSubtitle: ((PlayerPanelOption?) -> Void)?
    var onSelectAudio: ((PlayerPanelOption) -> Void)?
    /// New delay in milliseconds, already clamped to ±`SUBTITLE_DELAY_MAX_MS`.
    var onSubtitleDelayChange: ((Int) -> Void)?
    /// Sync Line: the playback position in ms, read when the viewer presses the row.
    var syncLineCapturePositionMs: (() -> Int64)?
    /// Sync Line: loads the selected external subtitle's cues; nil = unavailable (fetch or parse failed).
    var syncLineCues: (() async -> [SubtitleSyncCue]?)?
    var onSelectChapter: ((PlayerPanelChapter) -> Void)?
    var onClose: (() -> Void)?

    init(info: PlayerPanelInfo) {
        self.info = info
    }

    // MARK: - Player badges (upstream 344117e73, 83e528f00)

    /// Last media facts the engine reported; nil until it has sampled the playing media.
    private var badgeFacts: PlayerBadgeFacts?
    /// The badge settings (Show Badges in Player, Player Badge Pack, the imported packs).
    private var badgeSettings: StreamBadgeSettingsUiState?
    private var badgeWatcher: FlowWatcher?
    /// "Show Badges in Player" as last emitted. The mpv adapter hands changes to its controller, so
    /// the track-list walk skips the badge reads while it is off.
    private(set) var badgesShowInPlayer = false
    var onBadgesShowInPlayerChange: ((Bool) -> Void)?

    /// Called by the engine adapter when the media is ready and when the audio track changes.
    func setBadgeFacts(_ facts: PlayerBadgeFacts?) {
        guard facts != badgeFacts else { return }
        badgeFacts = facts
        rebuildBadges()
    }

    func setBadgeSettings(_ settings: StreamBadgeSettingsUiState?) {
        badgeSettings = settings
        let on = settings?.showInPlayer == true
        if on != badgesShowInPlayer {
            badgesShowInPlayer = on
            onBadgesShowInPlayerChange?(on)
        }
        rebuildBadges()
    }

    /// Follows the shared badge settings for the life of the model (both engine adapters call it).
    func watchBadgeSettings() {
        guard badgeWatcher == nil else { return }
        StreamBadgeSettingsRepository.shared.ensureLoaded()
        // Seeded synchronously so a panel opened right away does not draw the row a frame late.
        setBadgeSettings(StreamBadgeSettingsRepository.shared.uiState.value_ as? StreamBadgeSettingsUiState)
        badgeWatcher = FlowWatcherKt.watch(StreamBadgeSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let value = emitted as? StreamBadgeSettingsUiState else { return }
            self.setBadgeSettings(value)
        }
    }

    private func rebuildBadges() {
        let badges = PlayerBadgeMatch.badges(facts: badgeFacts, settings: badgeSettings)
        if info.badges != badges { info.badges = badges }
    }

    deinit {
        badgeWatcher?.cancel()
        styleWatcher?.cancel()
    }
}

/// Sync Line (P5 B19) session: the position is captured when the row is pressed, never when a cue
/// is picked (the panel does not pause playback). Stored on the panel model (spec S5 3.1); the
/// view keeps only its focus state.
struct SyncLineSession {
    let id: UUID
    let capturedMs: Int64
    let delayAtCaptureMs: Int
    var cues: [SubtitleSyncCue]?
    var failed: Bool

    init(id: UUID = UUID(), capturedMs: Int64, delayAtCaptureMs: Int, cues: [SubtitleSyncCue]? = nil,
         failed: Bool = false) {
        self.id = id
        self.capturedMs = capturedMs
        self.delayAtCaptureMs = delayAtCaptureMs
        self.cues = cues
        self.failed = failed
    }
}

/// The Subtitles popover's stored sub-view (spec S5 3.1); `kind` is what `OverlaySubviewRule` reads.
enum SubtitlesSubview {
    case style
    case syncLine(SyncLineSession)

    var kind: SubtitlesSubviewKind {
        switch self {
        case .style: return .style
        case .syncLine: return .syncLine
        }
    }
}
