import Combine
import SwiftUI
import SharedCore

/// FEAT-89 (Reddit, u/dclimaxb; decision C0 (a), 2026-10-30): the Library tab's two rows for a
/// connected Trakt or Simkl account, "Resume Watching" and "Watchlist", above the grid.
///
/// The data is the shared `LibraryProviderRowsRepository.observeRows()`: Home's Continue Watching
/// entries (in-progress plus the FEAT-85 Up Next cards, most recent first) and the connected
/// providers' watchlists merged and de-duplicated, most recently added first. With no Trakt or
/// Simkl account both lists are empty and the rows are not drawn. No setting, no stored state.
@MainActor
final class LibraryProviderRowsModel: ObservableObject, ContinueWatchingMarkRecord {
    @Published private(set) var resumeWatching: [WatchProgressEntry] = []
    /// O1b review round 2 (2b5-1): the mark context of the frame `resumeWatching` was last decided
    /// against (`publishResume`), read once per body build by `ContinueWatchingMark.press(from:)`. Not
    /// published: the view re-emits on every playback save; a changed mark republishes the row instead.
    private(set) var continueWatchingMark: FrameAction<Never?> = .noFrame(nil)
    /// The mark `resumeWatching` last published with (round 3, 3b1-2).
    private var publishedMark: FrameAction<Never?>?
    /// The Watchlist row in the shape `CatalogRowView` takes; nil while the merged list is empty.
    @Published private(set) var watchlistSection: HomeCatalogSection?
    /// Parent ids of series with Episode Shuffle on (the Continue Watching cards' badge, as Home).
    @Published private(set) var shuffleParentIds: Set<String> = []
    /// The Continue Watching screen's custom poster pattern (blank = none), as Home reads it.
    @Published private(set) var posterPattern = ""

    private var watchers: [FlowWatcher] = []
    /// The last rows applied; the watchlist is compared through it. (`LibraryItem` is not named in
    /// this file: SwiftUI's import makes the bare name ambiguous here.)
    private var lastRows: LibraryProviderRows?
    /// Round 4 #1: the frame the Resume Watching row is checked against (the shared one except in tests).
    private let frameSource: ProfileFrameModel
    private var profileContext: CurrentProfileContext?

    init(frameSource: ProfileFrameModel = .shared) {
        self.frameSource = frameSource
    }

    func start() {
        guard watchers.isEmpty else { return }
        let context = CurrentProfileContext(source: frameSource) { [weak self] frame in self?.publishResume(frame) }
        context.start()
        profileContext = context
        watchers.append(FlowWatcherKt.watchFlow(LibraryProviderRowsRepository.shared.observeRows()) { [weak self] emitted in
            guard let self, let rows = emitted as? LibraryProviderRows else { return }
            self.apply(rows)
        })
        // Review r1: the badge and the poster pattern change without the rows changing (a shuffle
        // toggle on a pushed Detail page, a pattern edit in Settings), so they follow their own
        // repositories, as Home's do (`HomeViewModel`'s shuffle and poster-pattern watchers).
        EpisodeShuffleRepository.shared.ensureLoaded()
        watchers.append(FlowWatcherKt.watch(EpisodeShuffleRepository.shared.uiState) { [weak self] _ in
            self?.refreshShuffleParentIds()
        })
        CustomPosterUrlRepository.shared.ensureLoaded()
        watchers.append(FlowWatcherKt.watch(CustomPosterUrlRepository.shared.pattern) { [weak self] _ in
            self?.refreshPosterPattern()
        })
        watchers.append(FlowWatcherKt.watch(CustomPosterUrlRepository.shared.enabledScreens) { [weak self] _ in
            self?.refreshPosterPattern()
        })
    }

    func stop() {
        watchers.forEach { $0.cancel() }
        watchers.removeAll()
        profileContext = nil
    }

    /// Assigned only on change: Kotlin data classes bridge `==` as a structural compare, and an
    /// unchanged row must not re-render (and disturb focus in) its shelf.
    private func apply(_ rows: LibraryProviderRows) {
        let previous = lastRows
        lastRows = rows
        publishResume(frameSource.frame)
        if rows.watchlist != previous?.watchlist {
            watchlistSection = rows.watchlist.isEmpty ? nil : LibraryProviderRowsKt.libraryWatchlistRowSection(
                title: String(localized: "Watchlist"),
                items: rows.watchlist
            )
        }
    }

    /// Ownership 2.15 (round 4 #1): the row shows only beside the profile it was built for, and a
    /// frame of another profile hides it in the frame's own turn, as Home's Up Next does.
    func publishResume(_ frame: CurrentProfileFrame?) {
        let rows = lastRows?.resumeWatching ?? []
        let shown = frame?.shows(builtFor: lastRows?.resumeRef) ?? false
        let next = shown ? rows : []
        continueWatchingMark = ContinueWatchingMark.context(of: frame)
        if ContinueWatchingMark.mustPublish(entriesChanged: next != resumeWatching, mark: continueWatchingMark, published: publishedMark) {
            resumeWatching = next
            publishedMark = continueWatchingMark
        }
        refreshShuffleParentIds()
    }

    #if DEBUG
    /// Tests only: apply rows as the Kotlin flow's emission would.
    func applyForTest(_ rows: LibraryProviderRows) { apply(rows) }
    #endif

    private func refreshShuffleParentIds() {
        let shuffled = Set(resumeWatching.compactMap { entry -> String? in
            ShuffleNextEpisode.shared.isEnabled(contentId: entry.parentMetaId, contentType: entry.parentMetaType)
                && entry.parentMetaType != "movie" ? entry.parentMetaId : nil
        })
        if shuffled != shuffleParentIds { shuffleParentIds = shuffled }
    }

    private func refreshPosterPattern() {
        let repo = CustomPosterUrlRepository.shared
        let pattern = repo.isScreenEnabled(screen: .continueWatching)
            ? repo.patternForScreen(screen: .continueWatching) : ""
        guard pattern != posterPattern else { return }
        posterPattern = pattern
        // As Home: a new pattern makes earlier "this custom URL failed" verdicts meaningless.
        ArtworkStore.clearFailedURLs()
    }
}

/// The two rows, each hidden while empty. Each row is its own full-width focus section (the rows'
/// own `.focusSection()`), so Up and Down move between them and the Library controls below.
struct LibraryProviderRowsView: View {
    @ObservedObject var model: LibraryProviderRowsModel
    /// Opens the stream picker for a Continue Watching card (`LibraryView.resume`).
    let onResume: (ResumeTarget) -> Void
    /// Continue Watching › Go to Details.
    let onGoToDetails: (WatchProgressEntry) -> Void
    /// Home's Remove / Mark Episode Watched, which touch no Home state.
    let cardActions: HomeRowActions

    var body: some View {
        if !model.resumeWatching.isEmpty {
            ContinueWatchingRow(
                entries: model.resumeWatching,
                onSelect: { onResume(ResumeTarget(entry: $0)) },
                onRemove: ContinueWatchingMark.press(from: model) { [cardActions] in cardActions.removeProgress($0, $1) },
                onGoToDetails: onGoToDetails,
                onPlayManually: { onResume(ResumeTarget(entry: $0, forceManual: true)) },
                onStartOver: { onResume(ResumeTarget(entry: $0, startFromBeginning: true)) },
                onMarkWatched: ContinueWatchingMark.press(from: model) { [cardActions] in cardActions.markWatched($0, $1) },
                shuffleParentIds: model.shuffleParentIds,
                posterPattern: model.posterPattern,
                title: "Resume Watching"
            )
            .id("library-resume-watching-row")
        }

        if let section = model.watchlistSection {
            CatalogRowView(section: section)
                .id("library-watchlist-row")
        }
    }
}
