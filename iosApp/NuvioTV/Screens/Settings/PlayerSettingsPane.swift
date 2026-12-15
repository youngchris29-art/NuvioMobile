import SwiftUI
import SharedCore

/// "Player" category content (detail-settings-revamp W2-C): engine choice, intro/outro skipping,
/// video output, buffering and the next-episode preload. Split out of `PlaybackSettingsPane`;
/// bindings and view-model calls are unchanged. "Trailer Sound by Default" now lives in the Detail
/// Page pane (same `trailer_audio_default_on` key), so it is not repeated here. Returns ROWS ONLY;
/// the pane scaffold supplies the List.
struct PlayerSettingsPane: View {
    @ObservedObject var model: SettingsViewModel

    /// The LPCM footnote explains a row that only renders while the engine is on, so it shows only then.
    static func experimentalEngineFooter(engineOn: Bool) -> String? {
        engineOn
            ? String(localized: "Turning Lossless surround (LPCM) off sends TrueHD and DTS as Dolby Digital Plus 5.1, which older soundbars accept.")
            : nil
    }

    var body: some View {
        SettingsSection(String(localized: "Playback")) {
            // Hidden entirely unless an external player (Infuse) is installed.
            DefaultPlayerRow()
            SettingsToggleRow(
                title: String(localized: "Skip Intro"),
                subtitle: String(localized: "Show a Skip button during intros and outros"),
                isOn: Binding(get: { model.skipIntroEnabled }, set: { model.setSkipIntro($0) }),
                descriptionID: .playerSkipIntro
            )
            // Upstream 199c5882: per-segment-type auto-skip. Dependent on Skip Intro (no segments
            // are fetched without it), so hidden while it is off.
            if model.skipIntroEnabled {
                Group {
                    autoSkipRow(.intro, title: String(localized: "Auto-Skip Intros"),
                                subtitle: String(localized: "Skip intros and anime openings automatically."),
                                descriptionID: .playerAutoSkipIntro)
                    autoSkipRow(.recap, title: String(localized: "Auto-Skip Recaps"),
                                subtitle: String(localized: "Skip recap segments automatically."),
                                descriptionID: .playerAutoSkipRecap)
                    autoSkipRow(.outro, title: String(localized: "Auto-Skip Outros"),
                                subtitle: String(localized: "Skip outros and anime endings automatically."),
                                descriptionID: .playerAutoSkipOutro)
                    autoSkipRow(.movieCredits, title: String(localized: "Auto-Skip Movie Credits"),
                                subtitle: String(localized: "Skip movie credits, keeping post-credits scenes."),
                                descriptionID: .playerAutoSkipCredits)
                }
            }
            SettingsToggleRow(
                title: String(localized: "Episode Shuffle"),
                subtitle: String(localized: "Show a Shuffle button on series pages."),
                isOn: Binding(get: { model.episodeShuffleAvailable }, set: { model.setEpisodeShuffleAvailable($0) }),
                descriptionID: .playerEpisodeShuffle
            )
            // Upstream ecb69a88: gates the "metadata card after a sustained pause" overlay. Both
            // engines draw it since P4 B16 (mpv: `MPVPlayerView.swift`; native: `NativePlayerScreen`
            // via `NativePauseCardRule`, once the system bar has hidden).
            SettingsToggleRow(
                title: String(localized: "Pause Info Card"),
                subtitle: String(localized: "Show the title, source and time remaining after a short pause"),
                isOn: Binding(get: { model.pauseOverlayEnabled }, set: { model.setPauseOverlayEnabled($0) }),
                descriptionID: .playerPauseInfoCard
            )
            // P4 B24: the loading screen both engines draw while a video starts. Shared and synced
            // with the phone app's loading overlay setting (`show_loading_overlay`); on by default.
            SettingsToggleRow(
                title: String(localized: "Loading Screen"),
                subtitle: String(localized: "Show the poster and what is happening while a video starts"),
                isOn: Binding(get: { model.showLoadingOverlay }, set: { model.setShowLoadingOverlay($0) }),
                descriptionID: .playerLoadingScreen
            )
            SettingsPickerRow(
                title: String(localized: "Hold Left/Right"),
                selection: Binding(get: { model.holdMode }, set: { model.setHoldMode($0) }),
                options: ["step", "scan"],
                descriptionID: .playerHoldMode,
                label: { $0 == "scan" ? String(localized: "Scan") : String(localized: "Step") }
            )
            SettingsPickerRow(
                title: String(localized: "Left/Right Click"),
                selection: Binding(get: { model.edgeClickMode }, set: { model.setEdgeClickMode($0) }),
                options: ["skip10", "chapter"],
                descriptionID: .playerEdgeClick,
                label: { $0 == "chapter" ? String(localized: "Previous/Next Chapter") : String(localized: "Skip 10 s") }
            )
            // The chapter name above the scrub preview (mpv and Aether draw it; the native player's
            // chapter UI is the system's). Shared and synced; On by default.
            SettingsToggleRow(
                title: String(localized: "Show Chapter Titles"),
                subtitle: String(localized: "Show the chapter's name above the preview while you skip or scrub"),
                isOn: Binding(get: { model.chapterTitleEnabled }, set: { model.setChapterTitleEnabled($0) }),
                descriptionID: .playerChapterTitle
            )
            // GitHub #33: where the seek preview card gets its pictures. Device-wide, both engines;
            // always shown (Aether honours Off, the native player's fast-forward pictures follow it).
            SettingsPickerRow(
                title: String(localized: "Seek Preview Pictures"),
                subtitle: String(localized: "Whole Video can download up to 200 MB more per title"),
                selection: Binding(get: { model.seekPreviewMode }, set: { model.setSeekPreviewMode($0) }),
                options: [SeekPreviewMode.off, .harvest, .decode],
                descriptionID: .playerSeekPreview,
                label: { $0.displayName }
            )
            SettingsToggleRow(
                title: String(localized: "Show Clock"),
                subtitle: String(localized: "Show the time of day while the controls are up (mpv player)"),
                isOn: Binding(get: { model.showClock }, set: { model.setShowClock($0) }),
                descriptionID: .playerShowClock
            )
            SettingsToggleRow(
                title: String(localized: "Show cast in player"),
                subtitle: String(localized: "A Cast pill under the timeline with the cast and crew, and a short bio for each"),
                isOn: Binding(get: { model.showCastInPlayer }, set: { model.setShowCastInPlayer($0) }),
                descriptionID: .playerShowCast
            )
        }

        SettingsSection(String(localized: "Video")) {
            SettingsToggleRow(
                title: String(localized: "Match Content Frame Rate"),
                subtitle: String(localized: "Switch the display mode to the video's native frame rate and dynamic range. Also enable Match Content in tvOS Settings \u{2192} Video and Audio."),
                isOn: Binding(get: { model.matchFrameRate }, set: { model.setMatchFrameRate($0) }),
                descriptionID: .playerMatchFrameRate
            )
            // B10 (BUG-166, Steven's rc4 verdict: DV colours green/magenta): a DV profile 5 stream
            // the router sends to mpv uses gpu-next whatever this toggle says (mpv's `gpu` VO has
            // no RPU processing); the subtitle says so.
            SettingsToggleRow(
                title: String(localized: "Enhanced Video Renderer"),
                subtitle: String(localized: "Use the gpu-next (libplacebo) renderer for better HDR tone-mapping. Experimental \u{2014} Apple TV hardware only (ignored on the Simulator). Applies to the next video. Dolby Vision profile 5 streams that play on mpv always use it."),
                isOn: Binding(get: { model.enhancedRenderer }, set: { model.setEnhancedRenderer($0) }),
                descriptionID: .playerEnhancedRenderer
            )
            SettingsToggleRow(
                title: String(localized: "Native player (Dolby Vision & HDR)"),
                subtitle: String(localized: "Play Dolby Vision, HDR10 and other compatible MKVs through the native AVPlayer engine for true DV output on Apple TV 4K; everything else stays on the mpv player. Profile 7 discs convert to 8.1 on the fly, and TrueHD/DTS-only audio plays as AAC 5.1."),
                isOn: Binding(get: { model.nativeDolbyVision }, set: { model.setNativeDolbyVision($0) }),
                descriptionID: .playerNativeDolbyVision
            )
            if model.nativeDolbyVision && !model.aetherEngine {   // Aether ignores this setting (hidden while it is On)
                SettingsToggleRow(
                    title: String(localized: "Keep Profile 7 FEL on mpv"),
                    subtitle: String(localized: "Profile 7 FEL releases carry enhancement data the 8.1 conversion must discard. Turn on to keep those files on the mpv player (plays as HDR10, nothing discarded) instead of native Dolby Vision. MEL releases convert losslessly and always play native."),
                    isOn: Binding(get: { model.dvP7FelMpv }, set: { model.setDvP7FelMpv($0) }),
                    descriptionID: .playerP7FelMpv
                )
            }
        }

        // MARK: - Aether (Phase 1)
        SettingsSection(
            String(localized: "Experimental Engine"),
            footer: Self.experimentalEngineFooter(engineOn: model.aetherEngine)
        ) {
            SettingsToggleRow(
                title: String(localized: "Experimental engine: Aether"),
                isOn: Binding(get: { model.aetherEngine }, set: { model.setAetherEngine($0) }),
                descriptionID: .playerAetherEngine
            )
            if model.aetherEngine {
                SettingsToggleRow(
                    title: String(localized: "Height channels for TrueHD and DTS:X"),
                    isOn: Binding(get: { model.aetherObjectAudio }, set: { model.setAetherObjectAudio($0) }),
                    descriptionID: .playerAetherObjectAudio
                )
                if model.aetherObjectAudio {
                    SettingsPickerRow(
                        title: String(localized: "Speaker layout"),
                        selection: Binding(get: { model.aetherObjectAudioLayout }, set: { model.setAetherObjectAudioLayout($0) }),
                        options: AetherTuning.layouts,
                        descriptionID: .playerAetherObjectAudioLayout,
                        label: { $0 }
                    )
                }
                SettingsToggleRow(
                    title: String(localized: "Dolby Vision Profile 7 FEL dual-layer"),
                    isOn: Binding(get: { model.aetherDualLayerDV }, set: { model.setAetherDualLayerDV($0) }),
                    descriptionID: .playerAetherDualLayerDV
                )
                SettingsToggleRow(
                    title: String(localized: "Keep styled subtitles on mpv"),
                    isOn: Binding(get: { model.aetherStyledSubsToMpv }, set: { model.setAetherStyledSubsToMpv($0) }),
                    descriptionID: .playerAetherStyledSubsToMpv
                )
                SettingsToggleRow(
                    title: String(localized: "Use Apple TV caption style"),
                    isOn: Binding(get: { model.aetherSystemCaptionStyle }, set: { model.setAetherSystemCaptionStyle($0) }),
                    descriptionID: .playerAetherSystemCaptionStyle
                )
                SettingsToggleRow(
                    title: String(localized: "Lossless surround (LPCM)"),
                    isOn: Binding(get: { model.aetherLosslessBridge }, set: { model.setAetherLosslessBridge($0) }),
                    descriptionID: .playerAetherLosslessBridge
                )
            }
        }

        SettingsSection(String(localized: "Buffering")) {
            SettingsPickerRow(
                title: String(localized: "Streaming Buffer"),
                selection: Binding(get: { model.bufferMB }, set: { model.setBufferMB($0) }),
                options: [0, 64, 150, 512],
                descriptionID: .playerStreamingBuffer,
                label: Self.bufferLabel
            )
            SettingsPickerRow(
                title: String(localized: "Network Readahead"),
                selection: Binding(get: { model.readaheadSec }, set: { model.setReadaheadSec($0) }),
                options: [0, 30, 60, 120],
                descriptionID: .playerNetworkReadahead,
                label: Self.readaheadLabel
            )
            // GitHub #29: the Aether engine's disk cache. Shown only while Aether is On (the stored
            // choice is kept while hidden). Menu items show each choice's name; the closed row shows the
            // resolved value, where "Up to G GB" is the hard limit the next load sends.
            if AetherDiskCachePlan.rowVisible(aetherOn: model.aetherEngine) {
                SettingsPickerRow(
                    title: String(localized: "Disk Cache"),
                    selection: Binding(get: { model.diskCacheChoice }, set: { model.setDiskCache($0) }),
                    options: model.diskCacheOptions,
                    descriptionID: .playerDiskCache,
                    label: model.diskCacheItemName,
                    value: model.diskCacheRowValue
                )
                .accessibilityIdentifier("player_row_disk_cache")
                .onAppear { model.refreshDiskCacheSpace() }
            }
            Text("Buffer changes apply to the next playback. Larger buffers smooth out flaky connections at the cost of memory.")
                .font(Theme.Font.caption)
                .foregroundStyle(Theme.Palette.textSecondary)
                .frame(maxWidth: 1100, alignment: .leading)
        }

        // FEAT-49 (upstream 22c9ab20): start the Up Next source search before the card shows.
        SettingsSection(
            String(localized: "Next Episode"),
            footer: String(localized: "These settings decide when Up Next starts looking for the next episode's sources and, while Auto-Play Best Source is off, which source it picks.")
        ) {
            SettingsToggleRow(
                title: String(localized: "Preload Next Episode Sources"),
                subtitle: String(localized: "Start searching for sources in the background before the next episode card appears."),
                isOn: Binding(get: { model.preloadNextEpisodeSources }, set: { model.setPreloadNextEpisodeSources($0) }),
                descriptionID: .playerPreloadNextEpisode
            )
            // FEAT-88 (#15): how Up Next picks the next episode's source while Auto-Play Best
            // Source is off (MANUAL mode, `NextEpisodeEngine.select`). Either toggle on makes Up
            // Next pick by itself; Prefer Same Source alone keeps it to the playing stream's
            // binge group (the first source when that stream has none, BUG-228). The fallback only
            // matters with both on, so it shows only then.
            SettingsToggleRow(
                title: String(localized: "Auto-Pick Next Episode Source"),
                subtitle: String(localized: "Pick the first source found when Prefer Same Source is off. With it on, Up Next already picks from the same group, and this adds a fallback."),
                isOn: Binding(get: { model.autoPlayNextEpisodeEnabled }, set: { model.setAutoPlayNextEpisodeEnabled($0) }),
                descriptionID: .playerAutoPlayNextEpisode
            )
            SettingsToggleRow(
                title: String(localized: "Prefer Same Source"),
                subtitle: String(localized: "Pick the next episode from the same release or add-on group when it has one."),
                isOn: Binding(get: { model.autoPlayPreferBingeGroup }, set: { model.setAutoPlayPreferBingeGroup($0) }),
                descriptionID: .playerPreferBingeGroup
            )
            if model.autoPlayNextEpisodeEnabled && model.autoPlayPreferBingeGroup {
                SettingsToggleRow(
                    title: String(localized: "Fall Back to Any Source"),
                    subtitle: String(localized: "When the same source has no next episode, use the first one available."),
                    isOn: Binding(get: { model.autoPlayNextEpisodeFallback }, set: { model.setAutoPlayNextEpisodeFallback($0) }),
                    descriptionID: .playerNextEpisodeFallback
                )
            }
        }
    }

    /// One auto-skip segment-type toggle (upstream 199c5882's selection dialog, as plain rows).
    private func autoSkipRow(
        _ type: AutoSkipSegmentType,
        title: String,
        subtitle: String,
        descriptionID: SettingsDescriptionID
    ) -> some View {
        SettingsToggleRow(
            title: title,
            subtitle: subtitle,
            isOn: Binding(get: { model.isAutoSkipEnabled(type) }, set: { model.setAutoSkip(type, enabled: $0) }),
            descriptionID: descriptionID
        )
    }

    private static func bufferLabel(_ value: Int) -> String {
        switch value {
        case 0: return String(localized: "Default")
        case 64: return String(localized: "64 MB")
        case 150: return String(localized: "150 MB")
        case 512: return String(localized: "512 MB")
        default: return "\(value) MB"
        }
    }

    private static func readaheadLabel(_ value: Int) -> String {
        switch value {
        case 0: return String(localized: "Default")
        case 30: return String(localized: "30 s")
        case 60: return String(localized: "60 s")
        case 120: return String(localized: "120 s")
        default: return "\(value) s"
        }
    }
}

/// "Default Player" chooser (FEAT-5 follow-up): built-in vs. any installed external player
/// (Infuse / VLC / Outplayer / VidHub / SenPlayer — whichever the Info.plist allowlist probe finds). When an
/// external player is the default, plain Select on a stream row hands off to it instead of the
/// in-app player, and the row's long-press menu gains a "Play in NuvioTV Player" escape hatch
/// (StreamPickerView reads the same key).
///
/// Self-contained on purpose: owns its own `availablePlayers()` probe and @AppStorage binding.
/// Renders NOTHING when no external player is installed — a "Default Player" row whose only
/// option is the built-in player is dead UI. The stored id is deliberately device-local
/// (@AppStorage, not synced): which apps are installed differs per Apple TV.
private struct DefaultPlayerRow: View {
    @AppStorage("default_external_player_id") private var defaultExternalPlayerId = ""
    /// Probed at init, NOT in `.onAppear`: with no players this row renders nothing, and
    /// SwiftUI never fires `onAppear` for a view that renders empty (found on a real Apple TV
    /// with Infuse installed). Init runs on the main thread (canOpenURL requirement).
    private let externalPlayers: [ExternalPlayerApp] = ExternalPlayerPlatform.shared.availablePlayers()

    /// Display name for the current selection (row trailing value).
    private var selectedName: String {
        externalPlayers.first { $0.id == defaultExternalPlayerId }?.name ?? String(localized: "NuvioTV (Built-in)")
    }

    var body: some View {
        if !externalPlayers.isEmpty {
            SettingsPickerRow(
                title: String(localized: "Default Player"),
                subtitle: defaultExternalPlayerId.isEmpty
                    ? String(localized: "Streams play in the built-in player. Hold a stream to open it in an external player instead.")
                    : String(localized: "Streams open in \(selectedName). Hold a stream to play it in NuvioTV instead; if \(selectedName) can\u{2019}t open, playback falls back to the built-in player."),
                selection: $defaultExternalPlayerId,
                options: [""] + externalPlayers.map(\.id),
                descriptionID: .playerDefaultPlayer,
                label: { id in
                    id.isEmpty ? String(localized: "NuvioTV (Built-in)") : (externalPlayers.first { $0.id == id }?.name ?? id)
                }
            )
            .onAppear {
                // A stored default whose app was uninstalled silently reverts to built-in.
                if !defaultExternalPlayerId.isEmpty,
                   !externalPlayers.contains(where: { $0.id == defaultExternalPlayerId }) {
                    defaultExternalPlayerId = ""
                }
            }
        }
    }
}
