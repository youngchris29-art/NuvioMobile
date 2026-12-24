import Combine
import NuvioAether
import SharedCore

/// Backs the Settings screen. All settings persist locally (profile-scoped) via the shared
/// repositories — no config/sign-in needed.
///
/// - Playback: `PlayerSettingsRepository.skipIntroEnabled` (gates the in-player Skip pill).
/// - Home Rows: `HomeCatalogSettingsRepository` (enable/disable + reorder). `HomeRepository` already
///   reads these preferences, so changes take effect on Home after a refresh (which we trigger).
@MainActor
final class SettingsViewModel: ObservableObject {
    /// Writes a published value only when it changed. The ~15 watchers in `start()` replay on every
    /// open of Settings and each wrote several values unconditionally; `@Published` fires on equal
    /// writes too, so every one re-rendered Settings and the open pane.
    private func assign<T: Equatable>(_ keyPath: ReferenceWritableKeyPath<SettingsViewModel, T>, _ value: T) {
        if self[keyPath: keyPath] != value { self[keyPath: keyPath] = value }
    }

    @Published private(set) var skipIntroEnabled = true
    @Published private(set) var episodeShuffleAvailable = false
    /// Upstream 199c5882: segment types the player skips automatically, as `AutoSkipSegmentType`
    /// stored values (empty by default — nothing auto-skips until the user opts in).
    @Published private(set) var autoSkipSegmentTypes: Set<String> = []
    /// The selected app theme's enum name ("CRIMSON", "OCEAN", ...). Persisted profile-scoped via
    /// the tvOS ThemeSettingsStore adapter; the root AppThemeModel applies it to the palette.
    @Published private(set) var themeName = "CRIMSON"
    @Published private(set) var catalogs: [HomeCatalogSettingsItem] = []
    /// Whether the Home hero (rotating banner built from up to 2 catalog sources) shows at all.
    @Published private(set) var heroEnabled = true
    /// Home rows append the media type to catalog titles (synced; default on).
    @Published private(set) var showCatalogType = true
    /// TMDB enrichment (cast profiles, studios/networks, collections, artwork). Upstream 60ee0160:
    /// a bundled key (`TmdbConfig.API_KEY`) is the default; an optional personal key overrides it.
    @Published private(set) var tmdbEnabled = false
    @Published private(set) var tmdbUseReleaseDates = false
    /// Whether a personal TMDB key override is stored (blank = the bundled key is in use).
    @Published private(set) var tmdbHasPersonalKey = false
    /// Chip code for the metadata-language row: "device" while no language is stored (the shared
    /// repo derives it from the device language), else the stored code's primary subtag.
    @Published private(set) var tmdbLanguageSelection = "device"
    /// MDBList external ratings (IMDb/RT/Metacritic/Trakt/Letterboxd on Detail). Gated on a user key;
    /// the shared MetaDetailsRepository applies the enrichment itself on every load.
    @Published private(set) var mdbListEnabled = false
    @Published private(set) var mdbListHasKey = false
    @Published private(set) var mdbListHasPersonalKey = false
    @Published private(set) var mdbListAccountConnected = false
    /// Account connected and no personal key: ratings are served through the account.
    @Published private(set) var mdbListUsingAccount = false
    /// Subtitle appearance, for display only (the players follow it live). Nil until settings load.
    /// Presses never edit this copy: they go through `SubtitleStyleEdits` (spec S5 6.1).
    @Published private(set) var subtitleStyle: SubtitleStyleState?
    /// Preferred track languages (player auto-selects a matching track on load).
    @Published private(set) var preferredAudioLanguage = "device"
    @Published private(set) var preferredSubtitleLanguage = "none"
    /// FEAT-84: the fallback track languages (shared `secondaryPreferred*Language`, synced per
    /// profile, the values mobile's dialogs set). "" is None: the shared state carries nil, and the
    /// pane's `SettingsListPickerRow` needs a non-optional value.
    @Published private(set) var secondaryPreferredAudioLanguage = ""
    @Published private(set) var secondaryPreferredSubtitleLanguage = ""
    /// Poster card style (size in dp, corner radius in dp, hide titles, landscape catalog rows).
    @Published private(set) var posterWidthDp: Int32 = 126
    @Published private(set) var posterCornerRadiusDp: Int32 = 12
    @Published private(set) var posterHideLabels = false
    @Published private(set) var posterLandscapeRows = false
    /// Card-depth styling (master toggle + edge/sheen/coverage strengths + per-surface flags).
    @Published private(set) var cardDepth = CardDepthStyle.default
    /// Episode-card rating badge visibility (show all / watched only / hide). rc14 (Steven rc13
    /// verdict, 2026-09-30): a tester asked for an option to disable episode ratings completely.
    /// Read from the shared `MetaScreenSettingsRepository` (same value mobile syncs), so a change
    /// here also reaches Detail through that repository's own watcher.
    @Published private(set) var episodeRatingsVisibility: EpisodeRatingsVisibility = .showAll
    /// FEAT-10: every search-capable catalog across the enabled addons — the rows behind
    /// Settings → Content Sources → Search Sources. Derived from the addon watcher below.
    @Published private(set) var searchSourceOptions: [SearchCatalogOption] = []
    /// FEAT-10: disabled-source keys, mirrored from `SearchViewModel.SearchSourceSettings`
    /// into a published property so the pane's toggles re-render on change.
    @Published private(set) var disabledSearchSourceKeys: Set<String> = SearchViewModel.SearchSourceSettings.disabledKeys
    /// BUG-33 defect 1 instrumentation: passthrough of `SearchUiState.lastFanOut` — watched
    /// directly off `SearchRepository.shared.uiState` (mirroring `searchSourceOptions` above)
    /// rather than through `SearchViewModel`: the Search and Settings tabs hold independent
    /// `@StateObject` instances in `MainTabView`, so there's no shared instance to read from.
    /// Nil until the first search of this app session, or after `SearchViewModel.queryChanged`
    /// clears back to an empty query.
    @Published private(set) var lastSearchFanOut: String?
    /// Which backend owns the Library tab: "local", "trakt", or "simkl". `SettingsPickerRow`
    /// selection key, not the raw Kotlin enum — mirrors `tmdbLanguageSelection`'s string-key
    /// pattern so the Content Sources pane's picker doesn't switch over the bridged enum in the
    /// view. Backed by the provider-neutral `TrackingSettingsRepository` facade (currently
    /// persists through the Trakt settings store — see the Kotlin object's doc comment).
    @Published private(set) var librarySourceMode = "trakt"
    /// Which backend owns Continue Watching / watched history: "trakt", "simkl", or "nuvio_sync".
    @Published private(set) var watchProgressSource = "trakt"
    /// BUG-302: the source actually in use for each pick (the Nuvio option while the picked tracker
    /// is not connected), shown as the row's value. Same keys as the two picks above.
    @Published private(set) var librarySourceInUse = "local"
    @Published private(set) var watchProgressSourceInUse = "nuvio_sync"
    private var storedLibrarySourceMode: LibrarySourceMode?
    private var storedWatchProgressSource: WatchProgressSource?
    private var connectedTrackers: Set<TrackingProviderId> = []
    /// FEAT-38: pure black background for OLED screens. Backed by
    /// `ThemeSettingsRepository.amoledEnabled` (profile-scoped, synced); `AppearanceSettingsPane`
    /// binds directly to this member.
    @Published private(set) var amoledEnabled = false
    /// Upstream 7c1c6578: on/off switch for recent-search history. `SearchViewModel` already
    /// consumes `SearchHistoryRepository`; this mirrors its `enabled` flag for the Settings pane.
    @Published private(set) var recentSearchesEnabled = true
    /// Upstream ecb69a88 (mobile "pause overlay toggle"): gates the mpv player's own
    /// "metadata card after a sustained pause" overlay. Read out of the existing `playerWatcher`.
    @Published private(set) var pauseOverlayEnabled = true
    /// P4 B24: Settings › Playback › Loading Screen (`PlayerSettingsUiState.showLoadingOverlay`,
    /// shared and synced; default on). Read out of the existing `playerWatcher`.
    @Published private(set) var showLoadingOverlay = true
    /// Orivio batch, item 1 (Settings → Playback → Auto-Play Source): whether playing a title
    /// starts the first source in the Sources order by itself (`StreamAutoPlayMode.firstStream`).
    /// `false` covers manual and the synced-from-mobile regex mode (tvOS has no UI for that one).
    /// Read out of the existing `playerWatcher`.
    @Published private(set) var autoPlayBestSource = false
    /// With auto-play on: only start a link the debrid service already has cached, otherwise show
    /// the source list (`PlayerSettingsUiState.streamAutoPlayCachedOnly`). Same watcher.
    @Published private(set) var autoPlayCachedOnly = false
    /// Source fallback (Settings → Sources → Source Fallback): when a source the app picked fails or
    /// does not start in time, play the next matching one (`PlayerSettingsUiState.streamAutoPlayFallback*`).
    /// Same watcher. Defaults match the shared ones: on, 3 further sources, 15 s.
    @Published private(set) var fallbackOnFailure = true
    @Published private(set) var fallbackSourcesToTry = 3
    @Published private(set) var fallbackStartupLimit = 15
    /// FEAT-49 (upstream 22c9ab20, Settings → Playback → Next Episode): start the Up Next source
    /// search ahead of the card's display threshold (`PlayerSettingsUiState.preloadNextEpisodeSources`).
    /// Same watcher.
    @Published private(set) var preloadNextEpisodeSources = false
    /// Settings → Player: the chapter name above the scrub preview
    /// (`PlayerSettingsUiState.chapterTitleEnabled`, shared and synced; default on). Same watcher.
    @Published private(set) var chapterTitleEnabled = true
    /// Settings → Home Screen: Continue Watching On Select, a `ContinueWatchingSelectRoute.keys` key
    /// (`ContinueWatchingPreferencesUiState.clickAction`, synced in the Continue Watching blob;
    /// default "stream" = Play; a stored Details for Upcoming reads as "stream").
    @Published private(set) var continueWatchingClickAction = "stream"
    /// FEAT-88 (#15): Up Next's source choice, shared settings that had no tvOS row
    /// (`PlayerSettingsUiState.streamAutoPlayNextEpisodeEnabled` / `streamAutoPlayPreferBingeGroup`
    /// / `streamAutoPlayNextEpisodeFallbackEnabled`). Same watcher; initial values are the shared
    /// defaults (off / on / on).
    @Published private(set) var autoPlayNextEpisodeEnabled = false
    @Published private(set) var autoPlayPreferBingeGroup = true
    @Published private(set) var autoPlayNextEpisodeFallback = true
    /// Orivio batch (Settings → Playback → Sources): the global source ordering/filter settings,
    /// mirrored from `DebridSettings` by `debridSourcesWatcher`. Pickers bind string keys, not the
    /// bridged Kotlin enums (see `streamSortKey(_:)` and friends below).
    @Published private(set) var streamSortMode = "default"
    @Published private(set) var streamMinimumQuality = "any"
    @Published private(set) var streamDolbyVisionFilter = "any"
    @Published private(set) var streamHdrFilter = "any"
    /// Hide sources the debrid service has not cached. The Settings row only shows while
    /// `debridCanResolvePlayableLinks` is true (a service is connected and enabled).
    @Published private(set) var streamCachedOnly = false
    @Published private(set) var debridCanResolvePlayableLinks = false

    /// FEAT-10: flip one search source on/off (persists locally + updates the published mirror).
    ///
    /// The new set is computed in shared code (`resolveSearchSourceToggle`), never by inserting or
    /// removing the row's own key here: a row can be disabled by a LEGACY bare base key that
    /// switches off its whole collision group, and dropping only the row's suffixed key would
    /// leave that bare key behind — the row would stay off forever (Codex round-2 finding N1).
    /// The resolver drops the bare key and re-persists the other group members under their own
    /// keys, so only this row changes state. Persisting uses `setAll`, a single UserDefaults write
    /// of the whole resolved set, rather than a remove/add diff loop — a diff loop can be
    /// interrupted by app termination between the two passes and drop the legacy bare key without
    /// having pinned its sibling keys yet, silently re-enabling them.
    func setSearchSource(key: String, disabled: Bool) {
        let current = SearchViewModel.SearchSourceSettings.disabledKeys
        // Kotlin Set<String> arrives as a Swift Set of AnyHashable.
        let resolvedRaw = SearchRepository.shared.resolveSearchSourceToggle(
            optionKey: key,
            disabled: disabled,
            currentDisabledKeys: current,
            addons: enabledAddons
        )
        let resolved = Set(resolvedRaw.compactMap { $0 as? String })

        SearchViewModel.SearchSourceSettings.setAll(resolved)
        disabledSearchSourceKeys = SearchViewModel.SearchSourceSettings.disabledKeys
    }

    private var themeWatcher: FlowWatcher?
    private var playerWatcher: FlowWatcher?
    private var catalogWatcher: FlowWatcher?
    private var addonWatcher: FlowWatcher?
    private var tmdbWatcher: FlowWatcher?
    private var mdbListWatcher: FlowWatcher?
    private var posterStyleWatcher: FlowWatcher?
    private var cardDepthWatcher: FlowWatcher?
    private var metaScreenWatcher: FlowWatcher?
    private var trackingSettingsWatcher: FlowWatcher?
    private var connectedTrackersWatcher: FlowWatcher?
    private var searchStateWatcher: FlowWatcher?
    private var amoledWatcher: FlowWatcher?
    private var recentSearchesWatcher: FlowWatcher?
    private var episodeShuffleWatcher: FlowWatcher?
    private var debridSourcesWatcher: FlowWatcher?
    private var continueWatchingPrefsWatcher: FlowWatcher?
    private var enabledAddons: [ManagedAddon] = []
    /// Add-ons hub C, H4: the display titles of the enabled add-ons in installed order, the same
    /// string the catalog items carry as `addonName` (`HomeCatalogDefinitions`). Set wherever
    /// `enabledAddons` is set.
    @Published private(set) var addonOrder: [String] = []
    /// The same enabled add-ons' manifest ids, in the same order: catalog keys are
    /// `"<manifest.id>:<type>:<catalogId>"`, so this is the reliable match (titles can repeat or
    /// be renamed by the user).
    @Published private(set) var addonIds: [String] = []

    func start() {
        guard playerWatcher == nil else { return }

        ThemeSettingsRepository.shared.ensureLoaded()
        themeWatcher = FlowWatcherKt.watch(ThemeSettingsRepository.shared.selectedTheme) { [weak self] emitted in
            guard let self, let theme = emitted as? AppTheme else { return }
            self.assign(\.themeName, theme.name)
        }
        // FEAT-38: `amoledEnabled` is a bare `StateFlow<Boolean>` with no synchronous
        // `currentThemeName()`-style accessor — the watch callback receives a boxed
        // `KotlinBoolean`, same idiom as `AppThemeModel`'s `oledWatcher`.
        amoledWatcher = FlowWatcherKt.watch(ThemeSettingsRepository.shared.amoledEnabled) { [weak self] emitted in
            guard let self, let boxed = emitted as? KotlinBoolean else { return }
            self.assign(\.amoledEnabled, boxed.boolValue)
        }

        PlayerSettingsRepository.shared.ensureLoaded()
        playerWatcher = FlowWatcherKt.watch(PlayerSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? PlayerSettingsUiState else { return }
            self.assign(\.skipIntroEnabled, state.skipIntroEnabled)
            self.assign(\.autoSkipSegmentTypes, Set(state.autoSkipSegmentTypes.map { $0.storedValue }))
            self.assign(\.subtitleStyle, state.subtitleStyle)
            self.assign(\.preferredAudioLanguage, state.preferredAudioLanguage)
            self.assign(\.preferredSubtitleLanguage, state.preferredSubtitleLanguage)
            self.assign(\.secondaryPreferredAudioLanguage, state.secondaryPreferredAudioLanguage ?? "")
            self.assign(\.secondaryPreferredSubtitleLanguage, state.secondaryPreferredSubtitleLanguage ?? "")
            self.assign(\.pauseOverlayEnabled, state.pauseOverlayEnabled)
            self.assign(\.showLoadingOverlay, state.showLoadingOverlay)
            self.assign(\.autoPlayBestSource, state.streamAutoPlayMode == StreamAutoPlayMode.firstStream)
            self.assign(\.autoPlayCachedOnly, state.streamAutoPlayCachedOnly)
            self.assign(\.fallbackOnFailure, state.streamAutoPlayFallbackOnFailure)
            self.assign(\.fallbackSourcesToTry, Int(state.streamAutoPlayFallbackMaxSources))
            self.assign(\.fallbackStartupLimit, Int(state.streamAutoPlayFallbackStartupTimeoutSeconds))
            self.assign(\.preloadNextEpisodeSources, state.preloadNextEpisodeSources)
            self.assign(\.chapterTitleEnabled, state.chapterTitleEnabled)
            self.assign(\.autoPlayNextEpisodeEnabled, state.streamAutoPlayNextEpisodeEnabled)
            self.assign(\.autoPlayPreferBingeGroup, state.streamAutoPlayPreferBingeGroup)
            self.assign(\.autoPlayNextEpisodeFallback, state.streamAutoPlayNextEpisodeFallbackEnabled)
        }

        ContinueWatchingPreferencesRepository.shared.ensureLoaded()
        continueWatchingPrefsWatcher = FlowWatcherKt.watch(ContinueWatchingPreferencesRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? ContinueWatchingPreferencesUiState else { return }
            self.assign(\.continueWatchingClickAction, ContinueWatchingSelectRoute.key(state.clickAction))
        }

        // Orivio batch: Sources sort / filter settings live in the debrid settings blob (shared
        // with every add-on's streams, not only debrid ones), so this watches that repository.
        DebridSettingsRepository.shared.ensureLoaded()
        debridSourcesWatcher = FlowWatcherKt.watch(DebridSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? DebridSettings else { return }
            self.assign(\.streamSortMode, Self.streamSortKey(state.streamSortMode))
            self.assign(\.streamMinimumQuality, Self.streamMinimumQualityKey(state.streamMinimumQuality))
            self.assign(\.streamDolbyVisionFilter, Self.streamFeatureFilterKey(state.streamDolbyVisionFilter))
            self.assign(\.streamHdrFilter, Self.streamFeatureFilterKey(state.streamHdrFilter))
            self.assign(\.streamCachedOnly, state.streamCachedOnly)
            self.assign(\.debridCanResolvePlayableLinks, state.canResolvePlayableLinks)
        }

        EpisodeShuffleRepository.shared.ensureLoaded()
        episodeShuffleWatcher = FlowWatcherKt.watch(EpisodeShuffleRepository.shared.uiState) { [weak self] emitted in
            guard let self, let profile = emitted as? EpisodeShuffleProfile else { return }
            self.assign(\.episodeShuffleAvailable, profile.available)
        }

        // Upstream 7c1c6578: mirror `SearchHistoryRepository.enabled` (a bare `StateFlow<Boolean>`,
        // same idiom as `amoledWatcher` above) so the Settings pane's toggle stays in step even
        // while the Search tab's own `SearchViewModel` instance is not mounted.
        recentSearchesWatcher = FlowWatcherKt.watch(SearchHistoryRepository.shared.enabled) { [weak self] emitted in
            guard let self, let boxed = emitted as? KotlinBoolean else { return }
            self.assign(\.recentSearchesEnabled, boxed.boolValue)
        }
        SearchHistoryRepository.shared.ensureLoaded()

        TmdbSettingsRepository.shared.ensureLoaded()
        tmdbWatcher = FlowWatcherKt.watch(TmdbSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? TmdbSettings else { return }
            self.assign(\.tmdbEnabled, state.enabled)
            self.assign(\.tmdbUseReleaseDates, state.useReleaseDates)
            self.assign(\.tmdbHasPersonalKey, !state.apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            // Stored languages may carry a region ("de-DE" from the phone's field); the chip row
            // keys on the primary subtag.
            self.assign(\.tmdbLanguageSelection, TmdbSettingsRepository.shared.hasExplicitLanguage()
                ? String(state.language.split(separator: "-").first ?? Substring(state.language))
                : "device")
        }

        MdbListSettingsRepository.shared.ensureLoaded()
        mdbListWatcher = FlowWatcherKt.watch(MdbListSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? MdbListSettings else { return }
            self.assign(\.mdbListEnabled, state.enabled)
            self.assign(\.mdbListHasKey, state.hasApiKey)
            self.assign(\.mdbListHasPersonalKey, state.hasPersonalKey)
            self.assign(\.mdbListAccountConnected, state.isAccountConnected)
            self.assign(\.mdbListUsingAccount, state.usingAccount)
        }

        PosterCardStyleRepository.shared.ensureLoaded()
        posterStyleWatcher = FlowWatcherKt.watch(PosterCardStyleRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? PosterCardStyleUiState else { return }
            self.assign(\.posterWidthDp, state.widthDp)
            self.assign(\.posterCornerRadiusDp, state.cornerRadiusDp)
            self.assign(\.posterHideLabels, state.hideLabelsEnabled)
            self.assign(\.posterLandscapeRows, state.catalogLandscapeModeEnabled)
        }

        CardDepthStyleRepository.shared.ensureLoaded()
        cardDepthWatcher = FlowWatcherKt.watch(CardDepthStyleRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? CardDepthStyleUiState else { return }
            self.assign(\.cardDepth, CardDepthStyle(from: state))
        }

        // rc14 (Steven rc13 verdict, 2026-09-30): episode-ratings visibility (Poster Style pane).
        MetaScreenSettingsRepository.shared.ensureLoaded()
        metaScreenWatcher = FlowWatcherKt.watch(MetaScreenSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? MetaScreenSettingsUiState else { return }
            self.assign(\.episodeRatingsVisibility, state.episodeRatingsVisibility)
        }

        // Library Source / Watch Progress Source (Content Sources pane). `TrackingSettingsRepository`
        // is the provider-neutral facade added alongside Simkl; its uiState is still the Trakt
        // settings type under the hood (`TrackingSettingsUiState` is a Kotlin typealias for
        // `TraktSettingsUiState`), so that's what the watcher casts to.
        TrackingSettingsRepository.shared.ensureLoaded()
        trackingSettingsWatcher = FlowWatcherKt.watch(TrackingSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? TraktSettingsUiState else { return }
            self.assign(\.librarySourceMode, Self.librarySourceModeKey(state.librarySourceMode))
            self.assign(\.watchProgressSource, Self.watchProgressSourceKey(state.watchProgressSource))
            self.storedLibrarySourceMode = state.librarySourceMode
            self.storedWatchProgressSource = state.watchProgressSource
            self.refreshSourcesInUse()
        }
        connectedTrackersWatcher = FlowWatcherKt.watch(TrackingProviderRegistry.shared.connectedProviderIds) { [weak self] emitted in
            guard let self, let ids = emitted as? Set<TrackingProviderId> else { return }
            self.connectedTrackers = ids
            self.refreshSourcesInUse()
        }

        // The catalog list is derived from the installed add-ons; sync it whenever they change so
        // the Home Rows list stays current (tvOS has to call this itself).
        addonWatcher = FlowWatcherKt.watch(AddonRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? AddonsUiState else { return }
            let enabled = AddonModelsKt.enabledAddons(state.addons)
            self.assign(\.enabledAddons, enabled)
            self.assign(\.addonOrder, enabled.map(\.displayTitle))
            self.assign(\.addonIds, enabled.compactMap { $0.manifest?.id })
            // FEAT-10: keep the Search Sources rows in step with the installed addons.
            self.assign(\.searchSourceOptions, SearchRepository.shared.searchCatalogOptions(addons: enabled))
            // "Home Rows blank" bug (docs/steven-batch-plan-2026-08-29.md, "data clobber"):
            // HomeCatalogSettingsRepository derives its published items ONLY from the in-memory
            // `definitions` set here. Feeding it an empty/pending-manifest emission — app start
            // pre-refresh, a server pull publishing addons whose manifests haven't fetched yet,
            // a profile switch, or an addon removal — used to zero `definitions` and blank the
            // Home Rows / catalog selection section. Mirror HomeViewModel.onAddonsChanged's
            // guards (only addons with a loaded manifest can contribute catalogs, and never sync
            // an empty result), which is why Home never blanked from this same emission stream.
            let ready = enabled.filter { $0.manifest != nil }
            guard !ready.isEmpty else { return }
            HomeCatalogSettingsRepository.shared.syncCatalogs(addons: ready, settled: false)
        }
        catalogWatcher = FlowWatcherKt.watch(HomeCatalogSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? HomeCatalogSettingsUiState else { return }
            self.assign(\.catalogs, state.items)
            self.assign(\.showCatalogType, state.showCatalogType)
            self.assign(\.heroEnabled, state.heroEnabled)
        }

        // BUG-33 defect 1 instrumentation: the Search Sources pane's fan-out caption. Watches
        // the same shared `SearchRepository.uiState` the Search tab's `SearchViewModel` watches.
        searchStateWatcher = FlowWatcherKt.watch(SearchRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? SearchUiState else { return }
            self.assign(\.lastSearchFanOut, state.lastFanOut)
        }

        // "Home Rows blank" bug: Settings must not depend on Home/Search having mounted first to
        // hydrate the addon list. Without this call, entering Settings directly — post-wipe or
        // post-profile-switch, before Home ever ran its own `AddonRepository.initialize()` — left
        // `AddonRepository.shared.uiState` at its initial empty state forever, so the addon
        // watcher above never saw a ready addon and the catalog pane stayed permanently blank.
        AddonRepository.shared.initialize()
    }

    func stop() {
        themeWatcher?.cancel(); themeWatcher = nil
        playerWatcher?.cancel(); playerWatcher = nil
        catalogWatcher?.cancel(); catalogWatcher = nil
        addonWatcher?.cancel(); addonWatcher = nil
        tmdbWatcher?.cancel(); tmdbWatcher = nil
        mdbListWatcher?.cancel(); mdbListWatcher = nil
        posterStyleWatcher?.cancel(); posterStyleWatcher = nil
        cardDepthWatcher?.cancel(); cardDepthWatcher = nil
        metaScreenWatcher?.cancel(); metaScreenWatcher = nil
        trackingSettingsWatcher?.cancel(); trackingSettingsWatcher = nil
        connectedTrackersWatcher?.cancel(); connectedTrackersWatcher = nil
        searchStateWatcher?.cancel(); searchStateWatcher = nil
        amoledWatcher?.cancel(); amoledWatcher = nil
        recentSearchesWatcher?.cancel(); recentSearchesWatcher = nil
        episodeShuffleWatcher?.cancel(); episodeShuffleWatcher = nil
        debridSourcesWatcher?.cancel(); debridSourcesWatcher = nil
        continueWatchingPrefsWatcher?.cancel(); continueWatchingPrefsWatcher = nil
    }

    // MARK: - Actions

    func setTheme(_ theme: AppTheme) {
        ThemeSettingsRepository.shared.setTheme(theme: theme)
    }

    /// Persists the Episode Shuffle master switch; a refused write (returns false) leaves the
    /// published value untouched so the toggle snaps back to its stored state.
    func setEpisodeShuffleAvailable(_ available: Bool) {
        if !EpisodeShuffleRepository.shared.setAvailable(available: available) {
            objectWillChange.send()
        }
    }

    func setSkipIntro(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setSkipIntroEnabled(enabled: enabled)
    }

    /// Upstream 199c5882: whether the player auto-skips `type` segments.
    func isAutoSkipEnabled(_ type: AutoSkipSegmentType) -> Bool {
        autoSkipSegmentTypes.contains(type.storedValue)
    }

    func setAutoSkip(_ type: AutoSkipSegmentType, enabled: Bool) {
        PlayerSettingsRepository.shared.setAutoSkipSegmentType(type: type, enabled: enabled)
    }

    /// FEAT-38: pure black background for OLED screens.
    func setAmoled(_ enabled: Bool) {
        ThemeSettingsRepository.shared.setAmoled(enabled: enabled)
    }

    /// Upstream 7c1c6578: on/off switch for recording new recent searches (and showing existing
    /// ones) on the Search screen.
    func setRecentSearchesEnabled(_ enabled: Bool) {
        SearchHistoryRepository.shared.setEnabled(enabled: enabled)
    }

    /// Upstream ecb69a88: gates the mpv player's "metadata card after a sustained pause" overlay.
    func setPauseOverlayEnabled(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setPauseOverlayEnabled(enabled: enabled)
    }

    /// P4 B24: the loading screen both players draw while a video starts.
    func setShowLoadingOverlay(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setShowLoadingOverlay(enabled: enabled)
    }

    // MARK: - Auto-Play Source / Sources (Orivio batch)

    /// On = `firstStream` (Play starts the first source in the Sources order), off = `manual`
    /// (Play opens the source list). Switching off also replaces a regex mode synced from mobile.
    func setAutoPlayBestSource(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setStreamAutoPlayMode(
            mode: enabled ? StreamAutoPlayMode.firstStream : StreamAutoPlayMode.manual
        )
    }

    func setAutoPlayCachedOnly(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setStreamAutoPlayCachedOnly(enabled: enabled)
    }

    func setFallbackOnFailure(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setStreamAutoPlayFallbackOnFailure(enabled: enabled)
    }

    func setFallbackSourcesToTry(_ count: Int) {
        PlayerSettingsRepository.shared.setStreamAutoPlayFallbackMaxSources(count: Int32(count))
    }

    func setFallbackStartupLimit(_ seconds: Int) {
        PlayerSettingsRepository.shared.setStreamAutoPlayFallbackStartupTimeoutSeconds(seconds: Int32(seconds))
    }

    func setPreloadNextEpisodeSources(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setPreloadNextEpisodeSources(enabled: enabled)
    }

    func setChapterTitleEnabled(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setChapterTitleEnabled(enabled: enabled)
    }

    func setContinueWatchingClickAction(_ key: String) {
        ContinueWatchingPreferencesRepository.shared.setClickAction(action: ContinueWatchingSelectRoute.action(forKey: key))
    }

    func setAutoPlayNextEpisodeEnabled(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setStreamAutoPlayNextEpisodeEnabled(enabled: enabled)
    }

    func setAutoPlayPreferBingeGroup(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setStreamAutoPlayPreferBingeGroup(enabled: enabled)
    }

    func setAutoPlayNextEpisodeFallback(_ enabled: Bool) {
        PlayerSettingsRepository.shared.setStreamAutoPlayNextEpisodeFallbackEnabled(enabled: enabled)
    }

    /// "default" | "quality" | "sizeDesc" | "sizeAsc" → `DebridStreamSortMode`.
    func setStreamSortMode(_ key: String) {
        let mode: DebridStreamSortMode
        switch key {
        case "quality": mode = .qualityDesc
        case "sizeDesc": mode = .sizeDesc
        case "sizeAsc": mode = .sizeAsc
        default: mode = .default_
        }
        DebridSettingsRepository.shared.setStreamSortMode(value: mode)
    }

    /// "any" | "720" | "1080" | "2160" → `DebridStreamMinimumQuality`.
    func setStreamMinimumQuality(_ key: String) {
        let quality: DebridStreamMinimumQuality
        switch key {
        case "720": quality = .p720
        case "1080": quality = .p1080
        case "2160": quality = .p2160
        default: quality = DebridStreamMinimumQuality.any
        }
        DebridSettingsRepository.shared.setStreamMinimumQuality(value: quality)
    }

    /// "any" | "only" | "exclude" → `DebridStreamFeatureFilter`.
    func setStreamDolbyVisionFilter(_ key: String) {
        DebridSettingsRepository.shared.setStreamDolbyVisionFilter(value: Self.streamFeatureFilter(forKey: key))
    }

    func setStreamHdrFilter(_ key: String) {
        DebridSettingsRepository.shared.setStreamHdrFilter(value: Self.streamFeatureFilter(forKey: key))
    }

    func setStreamCachedOnly(_ enabled: Bool) {
        DebridSettingsRepository.shared.setStreamCachedOnly(enabled: enabled)
    }

    // Bridged Kotlin enum ↔ picker key. Compared with `==` rather than switched over: Kotlin enum
    // entries do not import as an exhaustively-switchable Swift enum (same caution as
    // `librarySourceModeKey`).
    private static func streamSortKey(_ mode: DebridStreamSortMode) -> String {
        if mode == .qualityDesc { return "quality" }
        if mode == .sizeDesc { return "sizeDesc" }
        if mode == .sizeAsc { return "sizeAsc" }
        return "default"
    }

    private static func streamMinimumQualityKey(_ quality: DebridStreamMinimumQuality) -> String {
        if quality == .p720 { return "720" }
        if quality == .p1080 { return "1080" }
        if quality == .p2160 { return "2160" }
        return "any"
    }

    private static func streamFeatureFilterKey(_ filter: DebridStreamFeatureFilter) -> String {
        if filter == .only { return "only" }
        if filter == .exclude { return "exclude" }
        return "any"
    }

    private static func streamFeatureFilter(forKey key: String) -> DebridStreamFeatureFilter {
        switch key {
        case "only": return .only
        case "exclude": return .exclude
        default: return DebridStreamFeatureFilter.any
        }
    }

    // MARK: - Device-local player tuning (UserDefaults — hardware knobs, deliberately unsynced)

    /// Streaming buffer size in MiB (0 = mpv defaults). Applies to the next playback.
    @Published var bufferMB: Int = UserDefaults.standard.integer(forKey: PlayerTuning.bufferMBKey)
    /// Network readahead in seconds (0 = mpv defaults). Applies to the next playback.
    @Published var readaheadSec: Int = UserDefaults.standard.integer(forKey: PlayerTuning.readaheadSecKey)
    /// Ask tvOS to match the display's refresh rate (and dynamic range) to the content.
    @Published var matchFrameRate: Bool = UserDefaults.standard.bool(forKey: PlayerTuning.matchFrameRateKey)
    /// What holding Left/Right does in the mpv player: "step" or "scan". Device-local.
    @Published var holdMode: String = UserDefaults.standard.string(forKey: PlayerTuning.holdModeKey) ?? "step"
    /// Where the seek preview gets its pictures (`SeekPreviewMode`). Device-wide: not profile-scoped,
    /// not synced. Applies to the next playback.
    @Published var seekPreviewMode: SeekPreviewMode = SeekPreviewMode.current()
    /// What one click on Left/Right does in the mpv player: "skip10" or "chapter". Device-local.
    @Published var edgeClickMode: String = UserDefaults.standard.string(forKey: PlayerTuning.edgeClickModeKey) ?? "skip10"
    /// Show the time of day while the mpv player controls are up. Device-local.
    @Published var showClock: Bool = UserDefaults.standard.bool(forKey: PlayerTuning.showClockKey)
    /// Show the Cast pill under the player timeline. Device-local, default On.
    @Published var showCastInPlayer: Bool = PlayerTuning.showCastInPlayer
    /// Use mpv's `gpu-next` (libplacebo) renderer for better HDR (real Apple TV only).
    @Published var enhancedRenderer: Bool = UserDefaults.standard.bool(forKey: PlayerTuning.enhancedRendererKey)
    /// Route Dolby Vision / native-friendly files to the AVPlayer engine for true DV output (beta).
    @Published var nativeDolbyVision: Bool = UserDefaults.standard.bool(forKey: PlayerTuning.nativeDVKey)
    /// Native-DV sub-setting: keep DV Profile 7 FEL files on mpv (full-fidelity data path) instead
    /// of converting them to Profile 8.1 for the native player.
    @Published var dvP7FelMpv: Bool = UserDefaults.standard.bool(forKey: PlayerTuning.dvP7FelMpvKey)

    // MARK: - Aether (Phase 1)
    /// Experimental Aether engine. Off by default; the rows below show only while it is On.
    @Published var aetherEngine: Bool = AetherTuning.isEngineEnabled()
    /// Height channels for TrueHD and DTS:X (object audio). Off by default.
    @Published var aetherObjectAudio: Bool = AetherTuning.isObjectAudioEnabled()
    /// Speaker layout for height channels: "5.1.2", "5.1.4", "7.1.2", "7.1.4" (default) or "9.1.6".
    @Published var aetherObjectAudioLayout: String = AetherTuning.layout()
    /// Dolby Vision Profile 7 FEL dual-layer rendering. Off by default.
    @Published var aetherDualLayerDV: Bool = AetherTuning.isDualLayerDVEnabled()
    /// Keep files whose first subtitle is styled ASS (with embedded fonts) on mpv. On by default.
    @Published var aetherStyledSubsToMpv: Bool = AetherTuning.keepStyledSubsOnMpv()
    /// Send TrueHD and DTS as lossless LPCM. On by default; Off sends Dolby Digital Plus 5.1.
    @Published var aetherLosslessBridge: Bool = AetherTuning.isLosslessBridgeEnabled()
    @Published var aetherSystemCaptionStyle: Bool = AetherTuning.usesSystemCaptionStyle()
    /// Aether disk cache (GitHub #29). Device-wide: not profile-scoped, not synced. Applies to the next playback.
    @Published var diskCacheChoice: AetherDiskCacheChoice = AetherTuning.diskCacheChoice()
    /// Free bytes on the tmp volume at the last refresh; nil until the first one returns.
    @Published private(set) var diskCacheFreeBytes: Int64?
    /// Only the newest free-space probe publishes.
    private var diskCacheProbeGeneration = 0

    func setDiskCache(_ choice: AetherDiskCacheChoice) {
        diskCacheChoice = choice
        UserDefaults.standard.set(choice.rawValue, forKey: PlayerTuning.diskCacheGBKey)
    }

    /// Reads the tmp volume's free space off the main thread; publishes only if no newer refresh started.
    /// Code review r5: then waits (bounded, suspended) for any leftover deletion still running and reads
    /// once more, so a label shown while leftovers were being deleted catches up when they are gone.
    func refreshDiskCacheSpace() {
        diskCacheProbeGeneration += 1
        let generation = diskCacheProbeGeneration
        Task { [weak self] in
            let free = await Task.detached(priority: .utility) { TemporaryVolumeSpace.availableBytes() }.value
            guard let self, generation == self.diskCacheProbeGeneration else { return }
            self.diskCacheFreeBytes = free
            _ = await AetherLeftoverCache.pendingDeletionFinished()
            let after = await Task.detached(priority: .utility) { TemporaryVolumeSpace.availableBytes() }.value
            guard generation == self.diskCacheProbeGeneration, after != self.diskCacheFreeBytes else { return }
            self.diskCacheFreeBytes = after
        }
    }

    /// The Disk Cache menu: Off, the sizes that fit, Maximum; the stored choice always kept.
    var diskCacheOptions: [AetherDiskCacheChoice] {
        AetherDiskCachePlan.options(stored: diskCacheChoice, freeBytes: diskCacheFreeBytes)
    }

    /// A menu item's text: the choice's own name, so distinct choices never read the same.
    func diskCacheItemName(_ choice: AetherDiskCacheChoice) -> String {
        AetherDiskCachePlan.itemName(choice)
    }

    /// The closed row's value, through `resolve`, so it shows exactly the G the next load would enforce
    /// at this free-space reading.
    func diskCacheRowValue(_ choice: AetherDiskCacheChoice) -> String {
        AetherDiskCachePlan.rowLabel(stored: choice, freeBytes: diskCacheFreeBytes).text
    }

    func setBufferMB(_ value: Int) {
        bufferMB = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.bufferMBKey)
    }

    func setReadaheadSec(_ value: Int) {
        readaheadSec = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.readaheadSecKey)
    }

    func setMatchFrameRate(_ value: Bool) {
        matchFrameRate = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.matchFrameRateKey)
    }

    func setHoldMode(_ value: String) {
        holdMode = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.holdModeKey)
    }

    func setSeekPreviewMode(_ value: SeekPreviewMode) {
        seekPreviewMode = value
        UserDefaults.standard.set(value.rawValue, forKey: SeekPreviewMode.defaultsKey)
    }

    func setEdgeClickMode(_ value: String) {
        edgeClickMode = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.edgeClickModeKey)
    }

    func setShowClock(_ value: Bool) {
        showClock = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.showClockKey)
    }

    func setShowCastInPlayer(_ value: Bool) {
        showCastInPlayer = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.showCastInPlayerKey)
    }

    func setEnhancedRenderer(_ value: Bool) {
        enhancedRenderer = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.enhancedRendererKey)
    }

    func setNativeDolbyVision(_ value: Bool) {
        nativeDolbyVision = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.nativeDVKey)
    }

    func setDvP7FelMpv(_ value: Bool) {
        dvP7FelMpv = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.dvP7FelMpvKey)
    }

    // MARK: - Aether (Phase 1) setters

    func setAetherEngine(_ value: Bool) {
        aetherEngine = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.aetherEngineKey)
    }

    func setAetherObjectAudio(_ value: Bool) {
        aetherObjectAudio = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.aetherObjectAudioKey)
    }

    func setAetherObjectAudioLayout(_ value: String) {
        let layout = AetherTuning.layouts.contains(value) ? value : AetherTuning.defaultLayout
        aetherObjectAudioLayout = layout
        UserDefaults.standard.set(layout, forKey: PlayerTuning.aetherObjectAudioLayoutKey)
    }

    func setAetherDualLayerDV(_ value: Bool) {
        aetherDualLayerDV = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.aetherDualLayerDVKey)
    }

    func setAetherStyledSubsToMpv(_ value: Bool) {
        aetherStyledSubsToMpv = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.aetherStyledSubsToMpvKey)
    }

    func setAetherLosslessBridge(_ value: Bool) {
        aetherLosslessBridge = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.aetherLosslessBridgeKey)
    }

    func setAetherSystemCaptionStyle(_ value: Bool) {
        aetherSystemCaptionStyle = value
        UserDefaults.standard.set(value, forKey: PlayerTuning.aetherSystemCaptionStyleKey)
    }

    // MARK: - TMDB
    // Upstream 60ee0160 + df589078: a bundled key is the default; the optional personal key below
    // overrides it (synced cross-device). Neither gates the enrichment toggle.

    /// Store a personal key override; the shared repo's effective key switches over immediately.
    func saveTmdbKey(_ key: String) {
        TmdbSettingsRepository.shared.setApiKey(value: key.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    /// Blank clears the override and the bundled key is used again.
    func clearTmdbKey() {
        TmdbSettingsRepository.shared.setApiKey(value: "")
    }

    // MARK: - MDBList

    /// Save a key and enable external ratings (provider sub-toggles all default on). Enrichment
    /// applies to titles opened after enabling.
    func saveMdbListKey(_ key: String) {
        MdbListSettingsRepository.shared.setApiKey(value: key)
        MdbListSettingsRepository.shared.setEnabled(value: true)
    }

    func setMdbListEnabled(_ enabled: Bool) {
        MdbListSettingsRepository.shared.setEnabled(value: enabled)
    }

    func clearMdbListKey() {
        // Key-only: ratings stay enabled when a connected account can serve them; the shared
        // `isActive` covers the no-key/no-account case.
        MdbListSettingsRepository.shared.setApiKey(value: "")
    }

    /// Unconditional now that the key is bundled — no more no-op-while-blank gate.
    func setTmdbEnabled(_ enabled: Bool) {
        TmdbSettingsRepository.shared.setEnabled(value: enabled)
    }

    /// TMDB air dates override add-on release dates (upstream v0.3.0 moved this out of
    /// `useDetails` behind its own default-off toggle; surfacing it restores the old behavior
    /// for users who want it).
    func setTmdbUseReleaseDates(_ enabled: Bool) {
        TmdbSettingsRepository.shared.setUseReleaseDates(value: enabled)
    }

    /// "device" clears the stored metadata language (the shared repo then follows this Apple TV's
    /// language); any other code stores it explicitly. Either way the Home hero's TMDB enrichment
    /// refetches. Assigned directly too because clearing to an identical derived language doesn't
    /// re-emit the settings flow.
    func setTmdbLanguage(_ code: String) {
        if code == "device" {
            TmdbSettingsRepository.shared.clearLanguage()
        } else {
            TmdbSettingsRepository.shared.setLanguage(value: code)
        }
        tmdbLanguageSelection = code
    }

    /// Append the media type to catalog row titles ("Popular - Movies" vs just "Popular").
    /// Cross-device synced; the shared HomeRepository composes the titles either way.
    func setShowCatalogType(_ enabled: Bool) {
        HomeCatalogSettingsRepository.shared.setShowCatalogType(enabled: enabled)
    }

    /// UX-8 (u/mrStevenx3, asked three ways): hide the whole Discover section on the Search
    /// screen — the bare search field remains. Per-profile, cross-device synced (shared
    /// home-catalog namespace, same channel as Show Catalog Type).
    func setHideDiscover(_ enabled: Bool) {
        HomeCatalogSettingsRepository.shared.setHideDiscover(enabled: enabled)
    }

    /// Search & Discover batch (A5): where Discover lives. Writes the device-local placement and
    /// mirrors Off into the synced Hide Discover flag (so the phone hides it too, and a profile
    /// that hid it elsewhere reads back as Off here).
    func setDiscoverPlacement(_ choice: DiscoverPlacement) {
        let writes = DiscoverPlacement.writes(for: choice)
        UserDefaults.standard.set(writes.placementRaw, forKey: DiscoverPlacement.defaultsKey)
        setHideDiscover(writes.hideDiscover)
        // Review r1 P2-1: every pick remounts the tab tree, even one that leaves the stored string
        // unchanged (`ContentView`'s `.id` key carries this revision).
        let defaults = UserDefaults.standard
        defaults.set(defaults.integer(forKey: DiscoverPlacement.revisionKey) &+ 1,
                     forKey: DiscoverPlacement.revisionKey)
    }

    // MARK: - Subtitles

    // Spec S5 6.1: every press goes through `SubtitleStyleEdits`, which reduces from the repository's
    // published style at the moment of the press (not from `subtitleStyle`, this model's asynchronous
    // copy) and writes with `setSubtitleStyle` only when the style changed. Colors are argb longs
    // (0xAARRGGBB).

    func setSubtitleTextColor(_ argb: Int64) { SubtitleStyleEdits.apply(SubtitleStyleEdit.SetTextColor(argb: argb)) }

    /// A size from the Size list, in sp (12…40).
    func setSubtitleFontSize(_ sizeSp: Int32) { SubtitleStyleEdits.apply(SubtitleStyleEdit.SetSize(sp: sizeSp)) }

    /// A background opacity mark from the Background list: 0 = Off, 1…10 = 10 %…100 %. RGB is kept.
    func setSubtitleBackgroundMark(_ mark: Int32) { SubtitleStyleEdits.apply(SubtitleStyleEdit.SetOpacityMark(k: mark)) }

    /// The three switches send a flip of the value stored when the press runs, not the value the
    /// row last drew: two presses before the row redraws would otherwise name the same value and the
    /// second would be lost (S5 W3 B2, the Settings side of review r3 P2-2).
    func toggleSubtitleBold() { SubtitleStyleEdits.apply(SubtitleStyleEdit.ToggleBold()) }

    func toggleSubtitleOutline() { SubtitleStyleEdits.apply(SubtitleStyleEdit.ToggleOutline()) }

    func toggleSubtitleStripSdh() { SubtitleStyleEdits.apply(SubtitleStyleEdit.ToggleStripSdh()) }

    // MARK: - Track languages

    func setPreferredAudioLanguage(_ code: String) {
        PlayerSettingsRepository.shared.setPreferredAudioLanguage(language: code)
    }

    func setPreferredSubtitleLanguage(_ code: String) {
        PlayerSettingsRepository.shared.setPreferredSubtitleLanguage(language: code)
    }

    /// FEAT-84 Fallback Audio Language. "" (None) clears it: the shared setter takes nil.
    func setSecondaryPreferredAudioLanguage(_ code: String) {
        PlayerSettingsRepository.shared.setSecondaryPreferredAudioLanguage(language: code.isEmpty ? nil : code)
    }

    /// FEAT-84 Fallback Subtitle Language. "" (None) clears it: the shared setter takes nil.
    func setSecondaryPreferredSubtitleLanguage(_ code: String) {
        PlayerSettingsRepository.shared.setSecondaryPreferredSubtitleLanguage(language: code.isEmpty ? nil : code)
    }

    // MARK: - Poster style

    func setPosterWidth(_ dp: Int32) {
        PosterCardStyleRepository.shared.setWidthDp(widthDp: dp)
    }

    func setPosterCorner(_ dp: Int32) {
        PosterCardStyleRepository.shared.setCornerRadiusDp(cornerRadiusDp: dp)
    }

    func setPosterHideLabels(_ enabled: Bool) {
        PosterCardStyleRepository.shared.setHideLabelsEnabled(enabled: enabled)
    }

    func setPosterLandscapeRows(_ enabled: Bool) {
        PosterCardStyleRepository.shared.setCatalogLandscapeModeEnabled(enabled: enabled)
    }

    func resetPosterStyle() {
        PosterCardStyleRepository.shared.resetToDefaults()
    }

    // MARK: - Episode ratings

    /// rc14 (Steven rc13 verdict, 2026-09-30): persists the episode-rating badge visibility.
    func setEpisodeRatingsVisibility(_ visibility: EpisodeRatingsVisibility) {
        MetaScreenSettingsRepository.shared.setEpisodeRatingsVisibility(visibility: visibility)
    }

    // MARK: - Card depth

    func setCardDepthEnabled(_ enabled: Bool) {
        CardDepthStyleRepository.shared.setEnabled(enabled: enabled)
    }

    func setCardDepthEdge(_ strength: Int32) {
        CardDepthStyleRepository.shared.setEdgeStrength(strength: strength)
    }

    func setCardDepthSheen(_ strength: Int32) {
        CardDepthStyleRepository.shared.setSheenStrength(strength: strength)
    }

    func setCardDepthCoverage(_ coverage: Int32) {
        CardDepthStyleRepository.shared.setEdgeCoverage(coverage: coverage)
    }

    func setCardDepthSurface(_ surface: CardDepthSurface, _ enabled: Bool) {
        // NB: Kotlin/Native lowercases the whole enum-entry name across the ObjC bridge, so the
        // Kotlin `ContinueWatching`/`EpisodeCards` surface here as `.continuewatching`/`.episodecards`.
        let shared: NuvioCardDepthSurface
        switch surface {
        case .posters: shared = .posters
        case .continueWatching: shared = .continuewatching
        case .episodeCards: shared = .episodecards
        case .cast: shared = .cast
        case .trailers: shared = .trailers
        }
        CardDepthStyleRepository.shared.setSurfaceEnabled(surface: shared, enabled: enabled)
    }

    func resetCardDepth() {
        CardDepthStyleRepository.shared.resetToDefaults()
    }

    // MARK: - Library Source / Watch Progress Source

    /// "local", "trakt", "simkl", or "mdblist" → the shared `LibrarySourceMode`. Comparisons use `==` against
    /// the bridged Kotlin enum rather than `switch` (same caution as `setCardDepthSurface`: Kotlin
    /// enum entries are not guaranteed to import as an exhaustively-switchable Swift enum).
    /// BUG-302: recomputes both in-use keys from the stored picks and the connected trackers.
    private func refreshSourcesInUse() {
        if let stored = storedLibrarySourceMode {
            assign(\.librarySourceInUse, Self.librarySourceModeKey(
                TrackingSourcesKt.librarySourceModeInUse(stored: stored, connected: connectedTrackers)))
        }
        if let stored = storedWatchProgressSource {
            assign(\.watchProgressSourceInUse, Self.watchProgressSourceKey(
                TrackingSourcesKt.watchProgressSourceInUse(stored: stored, connected: connectedTrackers)))
        }
    }

    private static func librarySourceModeKey(_ mode: LibrarySourceMode) -> String {
        if mode == .trakt { return "trakt" }
        if mode == .simkl { return "simkl" }
        if mode == .mdblist { return "mdblist" }
        return "local"
    }

    private static func watchProgressSourceKey(_ source: WatchProgressSource) -> String {
        if source == .trakt { return "trakt" }
        if source == .simkl { return "simkl" }
        if source == .mdblist { return "mdblist" }
        return "nuvio_sync"
    }

    /// Falls back to the local Nuvio library (the shared repo's own fallback, `local`) for any
    /// unrecognized key rather than the Trakt default, since a stray key here is a UI bug, not an
    /// unauthenticated-provider condition.
    func setLibrarySourceMode(_ key: String) {
        let mode: LibrarySourceMode
        switch key {
        case "trakt": mode = .trakt
        case "simkl": mode = .simkl
        case "mdblist": mode = .mdblist
        default: mode = .local
        }
        TrackingSettingsRepository.shared.setLibrarySourceMode(source: mode)
    }

    func setWatchProgressSource(_ key: String) {
        let source: WatchProgressSource
        switch key {
        case "trakt": source = .trakt
        case "simkl": source = .simkl
        case "mdblist": source = .mdblist
        default: source = .nuvioSync
        }
        // Route through the repository/coordinator rather than writing the setting directly.
        // TrackingSettingsRepository.setWatchProgressSource only persists the value and updates
        // the chip — WatchProgressRepository and WatchedRepository stay on the previous source
        // until something else happens to refresh them. In guest sessions
        // SyncManager.requestForegroundPull returns early without starting the coordinator, so
        // that refresh may not arrive until relaunch. selectWatchProgressSource sets the value
        // AND runs the source transition.
        WatchProgressRepository.shared.selectWatchProgressSource(
            profileId: ProfileRepository.shared.activeProfileId,
            source: source
        ) { _ in }
    }

    /// Show/hide the Home hero entirely. The shared repo republishes `HomeUiState` from already
    /// -fetched catalog data (`HomeRepository.applyCurrentSettings()`), so no `refreshHome()` call
    /// is needed here — unlike `toggleCatalog`/`moveUp`/`moveDown`, which can add/remove rows.
    func setHeroEnabled(_ enabled: Bool) {
        HomeCatalogSettingsRepository.shared.setHeroEnabled(enabled: enabled)
    }

    /// Enable/disable a catalog as one of the (max 2) sources the Home hero aggregates from.
    /// Deliberately local-only on the Kotlin side (`pushRemote = false` in
    /// `HomeCatalogSettingsRepository.setHeroSourceEnabled`) — do not add sync here. Pass the
    /// item's exact `key`; never construct or split it (BUG-12 class of bug).
    func setHeroSource(key: String, enabled: Bool) {
        HomeCatalogSettingsRepository.shared.setHeroSourceEnabled(key: key, enabled: enabled)
    }

    func toggleCatalog(_ item: HomeCatalogSettingsItem) {
        HomeCatalogSettingsRepository.shared.setEnabled(key: item.key, enabled: !item.enabled)
        refreshHome()
    }

    /// Returns whether the order changed (the repository rechecks atomically; Stage A review).
    @discardableResult
    func moveUp(_ item: HomeCatalogSettingsItem) -> Bool {
        let changed = HomeCatalogSettingsRepository.shared.moveUp(key: item.key)
        if changed { refreshHome() }
        return changed
    }

    /// Returns whether the order changed (the repository rechecks atomically; Stage A review).
    @discardableResult
    func moveDown(_ item: HomeCatalogSettingsItem) -> Bool {
        let changed = HomeCatalogSettingsRepository.shared.moveDown(key: item.key)
        if changed { refreshHome() }
        return changed
    }

    /// Add-ons hub C, H4: one-shot "Match add-ons order". Reorders the catalogs to follow the
    /// installed add-ons' order through `moveByIndex`, which indexes ALL ordered keys, collections
    /// included, so the plan is computed over every key and never moves a collection. Reads the
    /// repository's current items (as `move` does), else this model's. Returns the number of moves
    /// made (0 when Home already follows the add-ons).
    @discardableResult
    func matchCatalogsToAddonOrder() -> Int {
        let repoItems = (HomeCatalogSettingsRepository.shared.uiState.value_ as? HomeCatalogSettingsUiState)?.items ?? []
        let items = repoItems.isEmpty ? catalogs : repoItems
        let current = items.map(\.key)
        let desired = Self.catalogOrderFollowingAddons(items: items, addonIds: addonIds, addonTitles: addonOrder)
        let moves = Self.movesToReach(current: current, desired: desired)
        for (from, to) in moves {
            HomeCatalogSettingsRepository.shared.moveByIndex(fromIndex: Int32(from), toIndex: Int32(to))
        }
        if !moves.isEmpty { refreshHome() }
        return moves.count
    }

    /// Move mode's cancel (Stage A review): puts the catalog `key` back after the last of its
    /// original `predecessors` still on Home, below pinned collections, in ONE atomic repository
    /// update (`restoreKeyAfter`), so a sync landing mid-cancel cannot move a different row.
    func restoreCatalog(key: String, after predecessors: Set<String>) {
        if HomeCatalogSettingsRepository.shared.restoreKeyAfter(key: key, predecessors: predecessors) {
            refreshHome()
        }
    }

    /// The manifest id at the front of a catalog key `"<manifest.id>:<type>:<catalogId>"`: the key
    /// minus its last two components. nil for keys that do not have that shape (collections).
    nonisolated static func idPrefix(of key: String) -> String? {
        let parts = key.components(separatedBy: ":")
        guard parts.count >= 3 else { return nil }
        return parts.dropLast(2).joined(separator: ":")
    }

    /// The keys in the order "follow the add-ons" wants: collections keep their current positions;
    /// the other items are stably sorted by their add-on's position (matched by manifest id, else
    /// by title; unknown add-ons last, ties by current order).
    nonisolated static func catalogOrderFollowingAddons(
        items: [HomeCatalogSettingsItem], addonIds: [String], addonTitles: [String]
    ) -> [String] {
        func rank(_ item: HomeCatalogSettingsItem) -> Int {
            if let id = idPrefix(of: item.key), let byId = addonIds.firstIndex(of: id) { return byId }
            return addonTitles.firstIndex(of: item.addonName) ?? Int.max
        }
        let movable = items.enumerated()
            .filter { !$0.element.isCollection }
            .sorted { lhs, rhs in
                let l = rank(lhs.element)
                let r = rank(rhs.element)
                return l != r ? l < r : lhs.offset < rhs.offset
            }
            .map(\.element.key)
        var queue = movable[...]
        return items.map { item in
            if item.isCollection { return item.key }
            return queue.popFirst() ?? item.key
        }
    }

    /// The `moveByIndex(from, to)` steps that turn `current` into `desired`: a selection pass that,
    /// for each index, moves the wanted key from where it now sits. `[]` when equal or when the key
    /// sets differ.
    nonisolated static func movesToReach(current: [String], desired: [String]) -> [(from: Int, to: Int)] {
        guard current != desired, current.count == desired.count, Set(current) == Set(desired),
              Set(current).count == current.count else { return [] }
        var working = current
        var moves: [(from: Int, to: Int)] = []
        for index in desired.indices where working[index] != desired[index] {
            guard let from = working.firstIndex(of: desired[index]) else { continue }
            working.insert(working.remove(at: from), at: index)
            moves.append((from: from, to: index))
        }
        return moves
    }

    /// Re-apply the new catalog preferences to Home so the change is visible when the user returns.
    private func refreshHome() {
        HomeRepository.shared.refresh(addons: enabledAddons, force: true)
    }

    deinit {
        playerWatcher?.cancel()
        catalogWatcher?.cancel()
        addonWatcher?.cancel()
        tmdbWatcher?.cancel()
        posterStyleWatcher?.cancel()
        cardDepthWatcher?.cancel()
        metaScreenWatcher?.cancel()
        trackingSettingsWatcher?.cancel()
        connectedTrackersWatcher?.cancel()
        searchStateWatcher?.cancel()
        amoledWatcher?.cancel()
        recentSearchesWatcher?.cancel()
        debridSourcesWatcher?.cancel()
        continueWatchingPrefsWatcher?.cancel()
    }
}
