import Observation
import SharedCore
import SwiftUI

// FEAT-64 (Steven, beta.19-rc5 verdict 2026-10-17: "marking a film watched shows no tick"): the
// watched tick on Home and collection rows. Library draws `PosterCard.watchBadge` from its own view
// model; catalog rows had no source for it. This is that source: ONE app-wide index fed by the
// shared frame's watched part (`CurrentProfileFrame.watched`, O1b D8), so no card runs a task or
// calls the repository, and a mark from the hold menu (which writes the owner's view) shows its tick
// with no refresh.

/// The watched state of every title, as two key sets, and the hold menu's rule over them
/// (`TitleHoldMenuPolicy.effectiveWatched`): a movie is watched when its title is marked; a series
/// when its title is marked or it is fully watched (`fullyWatchedSeriesKeys`). A series with some
/// episodes watched is not. Pure, so `WatchedBadgeIndexTests` can feed it the Kotlin key strings.
struct WatchedBadgeSnapshot: Equatable {
    /// Title-level marks (`season`/`episode` unset), as `titleKey`s.
    var marked: Set<String> = []
    /// Fully watched series, as `titleKey`s.
    var fullyWatched: Set<String> = []

    static let empty = WatchedBadgeSnapshot()

    /// From `WatchedUiState.watchedKeys` and `.fullyWatchedSeriesKeys` (the frame's watched part), both in the
    /// shared `watchedKey` form `"<type>:<id>:<season or -1>:<episode or -1>"`. Episode keys are
    /// skipped: one watched episode never ticks its show.
    init(watchedKeys: some Sequence<String>, fullyWatchedSeriesKeys: some Sequence<String>) {
        marked = Set(watchedKeys.compactMap(Self.titleKey(fromWatchedKey:)))
        fullyWatched = Set(fullyWatchedSeriesKeys.compactMap(Self.titleKey(fromWatchedKey:)))
    }

    init() {}

    /// The hold menu's rule (`TitleHoldMenuPolicy.effectiveWatched` + `isSeries`), so the tick and
    /// the menu's "Mark as Watched / Unwatched" label never disagree.
    func isWatched(id: String, type: String) -> Bool {
        let key = Self.titleKey(type: type, id: id)
        if marked.contains(key) { return true }
        return TitleHoldMenuPolicy.isSeries(type: type) && fullyWatched.contains(key)
    }

    // MARK: Keys

    /// The type family the shared `watchedItemTypeAliases` matches across: movie/film are one title,
    /// series/show/tv/tvshow/anime are one title (lowercased); anything else is its trimmed self.
    static func typeFamily(_ type: String) -> String {
        let trimmed = type.trimmingCharacters(in: .whitespacesAndNewlines)
        switch trimmed.lowercased() {
        case "movie", "film": return "movie"
        case "series", "show", "tv", "tvshow", "anime": return "series"
        default: return trimmed
        }
    }

    /// `"<family>|<id>"`: the shared `isWatched(id:type:)` matches any alias of the type with the
    /// trimmed id, which is exactly one family key.
    static func titleKey(type: String, id: String) -> String {
        "\(typeFamily(type))|\(id.trimmingCharacters(in: .whitespacesAndNewlines))"
    }

    /// A title-level shared key (`"movie:tt1:-1:-1"`) → `titleKey`; nil for an episode key or a
    /// malformed one. Ids may contain colons (`"kitsu:123"`), so the type is the text before the
    /// FIRST colon and the id runs up to the `":-1:-1"` suffix.
    static func titleKey(fromWatchedKey raw: String) -> String? {
        let suffix = ":-1:-1"
        guard raw.hasSuffix(suffix) else { return nil }
        let head = raw.dropLast(suffix.count)
        guard let colon = head.firstIndex(of: ":") else { return nil }
        let type = String(head[..<colon])
        let id = String(head[head.index(after: colon)...])
        guard !type.isEmpty, !id.isEmpty else { return nil }
        return titleKey(type: type, id: id)
    }
}

/// The app-wide watched index the catalog rows read (`WatchedBadgeReader`). Injected once at the
/// root (`ContentView`, `.environment(WatchedBadgeIndex.shared)`).
///
/// Observation scope (swiftui-ui-patterns, performance): `snapshot` is the one observed property,
/// read only inside `WatchedBadgeReader`'s body, a leaf per card. A mark replaces it once; the rows
/// around the cards never read it, so they never re-render for it.
///
/// O1b D8: the source is the shared `ProfileFrameModel` frame (the one the rail's header and every
/// progress reader take), never `WatchedRepository`'s flows: the ticks are the frame's watched part,
/// so they are empty whenever the view is not the displayed profile's. Profile switch and sign-out:
/// the session (O1s) empties it at its end and reseeds it from the frame at its start.
@MainActor
@Observable
final class WatchedBadgeIndex: SessionOwned {
    static let shared = WatchedBadgeIndex()

    private(set) var snapshot = WatchedBadgeSnapshot.empty

    @ObservationIgnored private var watchedKeys: Set<String> = []
    @ObservationIgnored private var fullyWatchedKeys: Set<String> = []
    @ObservationIgnored private let source: ProfileFrameModel
    @ObservationIgnored private var frames: CurrentProfileContext?
    @ObservationIgnored var generation = 0

    /// `source` is the shared model except in tests, which hand in one they feed themselves.
    init(source: ProfileFrameModel = .shared) {
        self.source = source
    }

    /// Subscribes to the shared frame. Idempotent; the session starts it. O1s S3: each delivery
    /// carries the generation captured here and is dropped unless that session is current.
    func start() {
        // Review r1 P3: every session start re-arms the repository (idempotent), so a sign-out →
        // sign-in in the same process gets the provider's alternate keys back.
        WatchedRepository.shared.ensureLoaded()
        guard frames == nil else { return }
        let gen = generation
        let context = CurrentProfileContext(source: source) { [weak self] frame in
            self?.receive(frame: frame, generation: gen)
        }
        frames = context
        context.start()
    }

    /// O1s S2: starts empty, seeds synchronously from the shared frame, then watches it. The entry
    /// admission resyncs that frame from both flows just before the session starts
    /// (`ProfilesViewModel.selectAndEnter`, `ports.resyncFrame()`), so the seed is the settled view.
    func sessionStarted(generation: Int) {
        self.generation = generation
        start()
        if let frame = source.frame { receive(frame: frame) } else { reset() }
    }

    func sessionEnded() {
        frames?.stop()
        frames = nil
        reset()
    }

    /// The subscription entry: a delivery armed under an earlier session writes nothing.
    func receive(frame: CurrentProfileFrame, generation gen: Int) {
        guard ProfileSession.isCurrent(gen) else { return SessionLog.dropLate("watchedBadgeIndex") }
        receive(frame: frame)
    }

    /// Both key sets from one frame's watched part: empty when the frame's view is not the displayed
    /// profile's (another profile's view, a cleared or stale ref), so those ticks vanish with it.
    func receive(frame: CurrentProfileFrame) {
        let watched = frame.watched
        receive(watchedKeys: watched.watchedKeys, fullyWatchedSeriesKeys: watched.fullyWatchedSeriesKeys)
    }

    /// One side changed (nil = that side unchanged). Rebuilds the snapshot and publishes it only
    /// when it changed, so a republish of the same marks re-renders nothing.
    func receive(watchedKeys: Set<String>?, fullyWatchedSeriesKeys: Set<String>?) {
        if let watchedKeys { self.watchedKeys = watchedKeys }
        if let fullyWatchedSeriesKeys { self.fullyWatchedKeys = fullyWatchedSeriesKeys }
        let next = WatchedBadgeSnapshot(watchedKeys: self.watchedKeys,
                                        fullyWatchedSeriesKeys: self.fullyWatchedKeys)
        if next != snapshot { snapshot = next }
    }

    func reset() {
        watchedKeys = []
        fullyWatchedKeys = []
        if snapshot != .empty { snapshot = .empty }
    }

    func isWatched(_ item: MetaPreview) -> Bool {
        snapshot.isWatched(id: item.id, type: item.type)
    }

    /// The badge a catalog card draws: the tick, or nil. No progress bar on these rows (Continue
    /// Watching owns progress).
    func badge(for item: MetaPreview) -> PosterWatchBadge? {
        isWatched(item) ? PosterWatchBadge(isWatched: true, progress: nil) : nil
    }
}

/// FEAT-64: the leaf that reads the index for ONE card and hands its badge to the card builder, so
/// a watched change re-renders these leaves and not the row (`CatalogRowView.card(for:)`). With no
/// index in the environment (a preview, a test host) it hands nil.
struct WatchedBadgeReader<Content: View>: View {
    let item: MetaPreview
    @ViewBuilder let content: (PosterWatchBadge?) -> Content
    @Environment(WatchedBadgeIndex.self) private var index: WatchedBadgeIndex?

    var body: some View {
        content(index?.badge(for: item))
    }
}
