import AVFoundation
import Combine
import SharedCore
import SwiftUI

/// Feeds the panel model (the text pills' content) from the native AVPlayer path: media-selection groups →
/// Subtitles/Audio rows, playback ticks → Info rows/chips, AVAudioSession → output route name.
/// Panel picks go straight back to `NativePlaybackCoordinator.select(...)`, which uses the same
/// `AVPlayerItem.select(_:in:)` path as the native transport-bar popovers, so both UIs stay in step.
@MainActor
final class NativePlayerPanelAdapter {
    private let coordinator: NativePlaybackCoordinator
    private let model: PlayerTopPanelModel
    private let context: PlaybackContext
    private let routingNote: String?
    private var cancellables: Set<AnyCancellable> = []
    private var routeObserver: NSObjectProtocol?
    /// The Cast pill's loader (Insights). Retained here: the model only holds it weakly.
    private var insights: PlayerInsightsLoader?

    /// `upNext` is the screen's `NextEpisodeEngine` when a presenter can swap contexts (series
    /// autoplay); nil keeps the Up Next pill hidden.
    init(coordinator: NativePlaybackCoordinator, model: PlayerTopPanelModel,
         context: PlaybackContext, routingNote: String?, upNext: NextEpisodeEngine? = nil) {
        self.coordinator = coordinator
        self.model = model
        self.context = context
        // Cast pill: credits for what is playing, keyed on the title (never the stream).
        insights = PlayerInsightsLoader.attach(model: model, context: context)
        self.routingNote = routingNote

        model.onSelectSubtitle = { [weak self] option in self?.selectSubtitle(option) }
        model.onSelectAudio = { [weak self] option in self?.selectAudio(option) }
        // Subtitle delay (B3): the native engine re-times the addon WebVTT renditions it serves
        // itself. `supportsSubtitleDelay` is re-derived per selection in `rebuildSelections` — only
        // an addon rendition can be re-timed.
        model.subtitleDelayMs = coordinator.subtitleDelayMs
        model.onSubtitleDelayChange = { [weak self] ms in self?.coordinator.setSubtitleDelay(ms: ms) }
        coordinator.$subtitleDelayMs
            .receive(on: RunLoop.main)
            .sink { [weak model] ms in if model?.subtitleDelayMs != ms { model?.subtitleDelayMs = ms } }
            .store(in: &cancellables)
        // Sync Line (P5 B19): position captured at press time; cues from the server's cached VTT.
        model.syncLineCapturePositionMs = { [weak self] in self?.coordinator.currentPositionMs() ?? 0 }
        model.syncLineCues = { [weak self] in await self?.coordinator.selectedAddonSubtitleCues() }
        // Spec S5 3.2: the Subtitle Style sheet. The Apple rule enables every control and says
        // "Changes show on the next subtitle line" (S5-fix F2; only text renditions are listed here;
        // the sheet itself dims Background when the system caption style decides it); presses go through
        // `SubtitleStyleEdits` like mpv and Aether, and the coordinator's style watcher applies the
        // new value to the playing item (S5-H, wave W2).
        model.styleEngine = .apple
        model.watchSubtitleStyle()
        model.onStyleEdit = { edit in SubtitleStyleEdits.apply(edit) }

        Publishers.MergeMany([
            coordinator.$legibleGroup.map { _ in () }.eraseToAnyPublisher(),
            coordinator.$audibleGroup.map { _ in () }.eraseToAnyPublisher(),
            coordinator.$selectionVersion.map { _ in () }.eraseToAnyPublisher(),
            coordinator.$audioTracks.map { _ in () }.eraseToAnyPublisher(),
            // B17: late add-on renditions and the item rebuild.
            coordinator.$lateSubtitleRows.map { _ in () }.eraseToAnyPublisher(),
            coordinator.$isRebuildingItem.map { _ in () }.eraseToAnyPublisher(),
        ])
        .receive(on: RunLoop.main)
        .sink { [weak self] in self?.rebuildSelections() }
        .store(in: &cancellables)

        // Chapters tab (A6-native), same close-after-select rule as mpv.
        model.onSelectChapter = { [weak coordinator, weak model] chapter in
            coordinator?.seek(toChapter: chapter.sec)
            model?.onClose?()
        }
        coordinator.$chapters
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in self?.rebuildChapters() }
            .store(in: &cancellables)

        // Player badges (upstream 344117e73): `audioTracks` is published when the media is ready and
        // again only when the active audio track changes, so the facts are sampled exactly then; the
        // signaling retry (DV supplemental codecs dropped) re-samples too.
        model.watchBadgeSettings()
        Publishers.Merge(
            coordinator.$audioTracks.map { _ in () }.eraseToAnyPublisher(),
            coordinator.$servedSignaling.dropFirst().map { _ in () }.eraseToAnyPublisher()
        )
        .receive(on: RunLoop.main)
        .sink { [weak self] in
            guard let self else { return }
            self.model.setBadgeFacts(self.coordinator.badgeFacts())
        }
        .store(in: &cancellables)

        // Up Next pill (Insights): the engine's next episode; Play goes through the card when one is
        // armed, otherwise it jumps to the episode, which finds a stream and switches.
        if let upNext {
            model.onPlayUpNext = { [weak upNext] in
                guard let upNext, let next = upNext.upNextEpisode else { return }
                if !upNext.playNow() { upNext.jumpToEpisode(next) }
            }
            upNext.$upNextEpisode
                .receive(on: RunLoop.main)
                .sink { [weak model] next in
                    let card = next.map(Self.upNextCard)
                    if model?.upNext != card { model?.upNext = card }
                }
                .store(in: &cancellables)
        }

        refreshRoute()
        routeObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in self?.refreshRoute() }
        }
    }

    deinit {
        if let routeObserver { NotificationCenter.default.removeObserver(routeObserver) }
    }

    /// Called from the coordinator's tick: refresh the Info tab and re-derive the checkmarks (the
    /// media-selection notification is not reliable everywhere).
    func onTick() {
        let rows = coordinator.streamInfoRows(routingNote: routingNote)
        var dynamic = coordinator.infoChips()
        // The catalog runtime stands in until the player reports a real duration.
        if !dynamic.contains(where: { $0.isRuntime }), let runtime = context.meta?.runtime {
            dynamic.insert(PlayerPanelChip(text: runtime, isRuntime: true), at: 0)
        }
        let chips = staticLeadingChips + dynamic + staticTrailingChips
        if model.info.rows != rows { model.info.rows = rows }
        if model.info.chips != chips { model.info.chips = chips }
        rebuildSelections()
        rebuildChapters()
    }

    private func rebuildChapters() {
        let list = coordinator.chapters
        let current = PlayerChapters.index(at: coordinator.lastPositionSec, in: list)
        let rows = list.enumerated().map { i, c in
            PlayerPanelChapter(id: i, title: PlayerChapters.displayTitle(c, index: i), sec: c.sec, isCurrent: i == current)
        }
        if model.chapters != rows { model.chapters = rows }
    }

    // MARK: - Selections

    private func rebuildSelections() {
        rebuildSubtitleRows()
        rebuildAudioRows()
    }

    private func rebuildSubtitleRows() {
        // B17: while the item is being rebuilt its legible group is not loaded yet; keep the list
        // the viewer is looking at instead of flashing an empty one under the focused row.
        if coordinator.isRebuildingItem && coordinator.legibleGroup == nil { return }
        // Subtitles: Off, embedded (rendition order), addon (rendition order), then late add-on
        // renditions not yet in the item (a pick rebuilds it).
        var subtitles: [PlayerPanelOption] = []
        if let group = coordinator.legibleGroup {
            let selected = coordinator.currentSubtitleOption
            // A delay change moves the selection to a twin slot of the same rendition — compare the
            // canonical name so the checkmark stays on the row the viewer picked.
            let selectedName = selected.map {
                NativePlaybackCoordinator.canonicalSubtitleName(NativePlaybackCoordinator.renditionName(of: $0))
            }
            subtitles.append(PlayerPanelOption(id: "off", title: String(localized: "Off"), group: .off,
                                               isSelected: selected == nil))
            let options = group.options
                // The master publishes each addon rendition under several interchangeable delay
                // slots (B3 re-timing); only slot 0 is a real menu entry.
                .filter { NativePlaybackCoordinator.subtitleSlot(ofName: NativePlaybackCoordinator.renditionName(of: $0)) == 0 }
                .filter { coordinator.subtitleOptionAllowed($0) }
                .map { option -> (AVMediaSelectionOption, SubtitleRendition?) in
                    (option, coordinator.subtitleRenditionsByName[
                        NativePlaybackCoordinator.canonicalSubtitleName(NativePlaybackCoordinator.renditionName(of: option))])
                }
                .sorted { a, b in (a.1?.index ?? Int.max) < (b.1?.index ?? Int.max) }
            for (option, rendition) in options {
                let name = NativePlaybackCoordinator.canonicalSubtitleName(NativePlaybackCoordinator.renditionName(of: option))
                var details: [String] = []
                if rendition?.forced == true || option.hasMediaCharacteristic(.containsOnlyForcedSubtitles) {
                    details.append(String(localized: "Forced"))
                }
                if rendition?.hearingImpaired == true || option.hasMediaCharacteristic(.transcribesSpokenDialogForAccessibility) {
                    details.append("SDH")
                }
                subtitles.append(PlayerPanelOption(
                    id: name, title: name,
                    detail: details.isEmpty ? nil : details.joined(separator: " · "),
                    group: rendition?.isEmbedded == true ? .embedded : .addon,
                    isSelected: selectedName == name))
            }
        }
        let late = coordinator.lateSubtitleRows
        if !late.isEmpty {
            if subtitles.isEmpty {
                subtitles.append(PlayerPanelOption(id: "off", title: String(localized: "Off"), group: .off,
                                                   isSelected: true))
            }
            for r in late where !subtitles.contains(where: { $0.id == r.name }) {
                subtitles.append(PlayerPanelOption(id: r.name, title: r.name, group: .addon, isSelected: false))
            }
        }
        if model.subtitles != subtitles { model.subtitles = subtitles }
        // The Timing row is only meaningful for a showing ADDON rendition: the whole file is ours to
        // re-serve. Embedded text tracks are per-segment VTTs the remux writes as it goes and are not
        // re-timed (B3), and with subtitles Off there is nothing to shift.
        // During the coordinator's own Off→restore refetch hop the selection is transiently nil;
        // keep the row mounted so the focused chip survives consecutive presses.
        let canRetime = subtitles.contains { $0.isSelected && $0.group == .addon }
            || (coordinator.isRefetchingSubtitles && model.supportsSubtitleDelay)
        if model.supportsSubtitleDelay != canRetime { model.supportsSubtitleDelay = canRetime }
        if model.syncLineAvailable != canRetime { model.syncLineAvailable = canRetime }
        let searching = !coordinator.addonSubtitlesFetched
        if model.subtitlesSearching != searching { model.subtitlesSearching = searching }
    }

    private func rebuildAudioRows() {
        // Audio: every audible option; the title is the rendition NAME ("English · TrueHD 7.1").
        var audio: [PlayerPanelOption] = []
        if let group = coordinator.audibleGroup {
            let selected = coordinator.currentAudioOption
            for option in group.options {
                let name = NativePlaybackCoordinator.renditionName(of: option)
                audio.append(PlayerPanelOption(id: name, title: name, group: .audio,
                                               isSelected: selected.map { $0 == option } ?? false))
            }
        }
        if model.audio != audio { model.audio = audio }
    }

    private func selectSubtitle(_ option: PlayerPanelOption?) {
        guard let option else { coordinator.select(subtitle: nil); return }
        let target = coordinator.legibleGroup?.options.first(where: {
            let name = NativePlaybackCoordinator.renditionName(of: $0)
            return NativePlaybackCoordinator.subtitleSlot(ofName: name) == 0
                && NativePlaybackCoordinator.canonicalSubtitleName(name) == option.id
        })
        guard let target else {
            // B17: a late rendition the current item does not carry yet.
            if coordinator.lateSubtitleRows.contains(where: { $0.name == option.id }) {
                coordinator.selectLateSubtitle(name: option.id)
            }
            return
        }
        coordinator.select(subtitle: target)
    }

    private func selectAudio(_ option: PlayerPanelOption) {
        guard let group = coordinator.audibleGroup,
              let target = group.options.first(where: { NativePlaybackCoordinator.renditionName(of: $0) == option.id })
        else { return }
        coordinator.select(audio: target)
    }

    // MARK: - Up Next

    /// The Up Next pill's card for an episode: its title, "S1 · E5", its still.
    static func upNextCard(_ video: MetaVideo) -> PlayerPanelUpNext {
        let s = video.season?.value, e = video.episode?.value
        let subtitle: String? = switch (s, e) {
        case let (s?, e?): String(localized: "S\(Int(s)) · E\(Int(e))")   // catalog "S%lld · E%lld"
        case let (nil, e?): String(localized: "E\(Int(e))")   // catalog "E%lld"
        default: nil
        }
        let still = video.thumbnail.flatMap { $0.isEmpty ? nil : URL(string: $0) }
        return PlayerPanelUpNext(title: video.title, subtitle: subtitle, still: still)
    }

    // MARK: - Route

    private func refreshRoute() {
        let names = AVAudioSession.sharedInstance().currentRoute.outputs.map(\.portName).filter { !$0.isEmpty }
        let name = names.isEmpty ? "Apple TV" : names.joined(separator: ", ")
        if model.outputRouteName != name { model.outputRouteName = name }
    }

    // MARK: - Static chips (from the PlaybackContext)

    private var staticLeadingChips: [PlayerPanelChip] {
        var chips: [PlayerPanelChip] = []
        if let year = context.meta?.year { chips.append(PlayerPanelChip(text: year)) }
        if let rating = context.meta?.imdbRating { chips.append(PlayerPanelChip(text: RatingFormat.oneDecimal(rating), symbol: "star.fill")) }
        if let age = context.meta?.ageRating { chips.append(PlayerPanelChip(text: age)) }
        return chips
    }

    private var staticTrailingChips: [PlayerPanelChip] {
        var chips: [PlayerPanelChip] = []
        if let bytes = context.fileSizeBytes, bytes > 0 {
            chips.append(PlayerPanelChip(text: ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)))
        }
        if let genres = context.meta?.genres, !genres.isEmpty {
            chips.append(PlayerPanelChip(text: genres.prefix(3).joined(separator: ", ")))
        }
        return chips
    }
}
