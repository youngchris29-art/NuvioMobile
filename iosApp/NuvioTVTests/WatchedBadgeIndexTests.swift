import XCTest
@testable import NuvioTV
import SharedCore

/// FEAT-64: the watched tick's index (`DesignSystem/WatchedBadgeIndex.swift`) over the shared
/// repository's key strings (`watchedKey`: `"<type>:<id>:<season or -1>:<episode or -1>"`), fed
/// since O1b D8 through the shared frame's watched part (`CurrentProfileFrame.watched`).
@MainActor
final class WatchedBadgeIndexTests: XCTestCase {
    private typealias Fx = CurrentProfileContextTests

    private func preview(id: String, type: String) -> MetaPreview {
        MetaPreview(
            id: id, type: type, name: "Title",
            poster: nil, banner: nil, logo: nil,
            posterShape: .poster,
            description: nil, releaseInfo: nil, rawReleaseDate: nil,
            popularity: nil, voteCount: nil, imdbRating: nil,
            genres: [],
            rawPosterUrl: nil,
            landscapePoster: nil,
            rawLandscapePosterUrl: nil,
            customPosterApplied: false
        )
    }

    /// The test keys are the shared helper's own output, so a format change upstream breaks here.
    private func key(_ type: String, _ id: String, season: Int32? = nil, episode: Int32? = nil) -> String {
        Fx.watchedKey(type, id, season: season, episode: episode)
    }

    /// A frame whose view (profile `viewOf`'s, or a cleared ref) carries these watched keys, under
    /// the header of `displayed`.
    private func frame(_ watchedKeys: Set<String>, _ fullyWatched: Set<String>,
                       displayed: NuvioProfile = Fx.a, viewOf: NuvioProfile? = Fx.a) -> CurrentProfileFrame {
        let base = Fx.view(of: viewOf, seq: 1, staleRowsTag: "A")
        let watched = WatchedUiState(items: [], watchedKeys: watchedKeys, isLoaded: true, hasLoadedRemoteItems: true,
                                     fullyWatchedSeriesKeys: fullyWatched)
        let view = WatchView(ref: base.ref, seq: base.seq, progress: base.progress, baseMode: false, watched: watched)
        // The list holds the displayed row in its slot (a replaced row stands in for A at slot 1).
        let rows = displayed.id == Fx.aNew.id ? [Fx.aNew, Fx.b] : [Fx.a, Fx.b]
        return CurrentProfileFrame(state: Fx.state(active: displayed, rows: rows), view: view)
    }

    func testMovieMarkTicksTheMovie() {
        let index = WatchedBadgeIndex()
        index.receive(frame: frame([key("movie", "tt1")], []))
        XCTAssertTrue(index.isWatched(preview(id: "tt1", type: "movie")))
        XCTAssertEqual(index.badge(for: preview(id: "tt1", type: "movie")),
                       PosterWatchBadge(isWatched: true, progress: nil))
        XCTAssertFalse(index.isWatched(preview(id: "tt2", type: "movie")))
        XCTAssertNil(index.badge(for: preview(id: "tt2", type: "movie")))
        // The shared aliases: a "film" mark is the same title as a "movie" card.
        index.receive(frame: frame([key("movie", "tt1"), key("film", "tt3")], []))
        XCTAssertTrue(index.isWatched(preview(id: " tt3 ", type: "Movie")))
    }

    func testSeriesTicksOnlyWhenFullyWatched() {
        let index = WatchedBadgeIndex()
        // Two episodes watched, not the whole show: no tick.
        let episodes: Set<String> = [key("series", "tt9", season: 1, episode: 1), key("series", "tt9", season: 1, episode: 2)]
        index.receive(frame: frame(episodes, []))
        XCTAssertFalse(index.isWatched(preview(id: "tt9", type: "series")))
        // Fully watched: tick, under any series alias.
        index.receive(frame: frame(episodes, [key("series", "tt9")]))
        XCTAssertTrue(index.isWatched(preview(id: "tt9", type: "series")))
        XCTAssertTrue(index.isWatched(preview(id: "tt9", type: "tv")))
        // The fully-watched set never ticks a movie with the same id.
        XCTAssertFalse(index.isWatched(preview(id: "tt9", type: "movie")))
    }

    func testTitleMarkedSeriesTicksLikeTheHoldMenu() {
        let index = WatchedBadgeIndex()
        index.receive(frame: frame([key("series", "tt5")], []))
        XCTAssertTrue(index.isWatched(preview(id: "tt5", type: "series")))
        XCTAssertEqual(index.isWatched(preview(id: "tt5", type: "series")),
                       TitleHoldMenuPolicy.effectiveWatched(titleMarked: true, fullyWatchedSeries: false, isSeries: true))
    }

    func testIdsWithColonsAndMalformedKeys() {
        XCTAssertEqual(WatchedBadgeSnapshot.titleKey(fromWatchedKey: key("series", "kitsu:123")), "series|kitsu:123")
        XCTAssertNil(WatchedBadgeSnapshot.titleKey(fromWatchedKey: key("series", "kitsu:123", season: 1, episode: 4)))
        XCTAssertNil(WatchedBadgeSnapshot.titleKey(fromWatchedKey: "garbage"))
        XCTAssertNil(WatchedBadgeSnapshot.titleKey(fromWatchedKey: ":-1:-1"))
        let index = WatchedBadgeIndex()
        index.receive(frame: frame([], [key("anime", "kitsu:123")]))
        XCTAssertTrue(index.isWatched(preview(id: "kitsu:123", type: "series")))
    }

    func testEmptyFramesAndResetClear() {
        let index = WatchedBadgeIndex()
        index.receive(frame: frame([key("movie", "tt1")], [key("series", "tt2")]))
        XCTAssertNotEqual(index.snapshot, .empty)
        // The owner's view under the same profile with both parts empty (an unload, a clear).
        index.receive(frame: frame([], []))
        XCTAssertEqual(index.snapshot, .empty)
        index.receive(frame: frame([key("movie", "tt1")], []))
        index.reset()
        XCTAssertEqual(index.snapshot, .empty)
        XCTAssertFalse(index.isWatched(preview(id: "tt1", type: "movie")))
    }

    func testUnchangedRepublishKeepsTheSnapshot() {
        let index = WatchedBadgeIndex()
        index.receive(frame: frame([key("movie", "tt1")], []))
        let before = index.snapshot
        // An episode mark changes the raw keys but no title-level answer.
        index.receive(frame: frame([key("movie", "tt1"), key("series", "tt4", season: 2, episode: 1)], []))
        XCTAssertEqual(index.snapshot, before)
    }

    /// O1b D8: a frame whose view is not the displayed profile's empties the ticks, though the view
    /// itself still carries the marks: another profile's header, a replaced row, a cleared ref.
    func testAFrameForAnotherProfileEmptiesTheBadges() {
        let marks: Set<String> = [key("movie", "tt1")], fully: Set<String> = [key("series", "tt2")]
        let cases: [(String, CurrentProfileFrame)] = [
            ("another profile's header", frame(marks, fully, displayed: Fx.b, viewOf: Fx.a)),
            ("replaced row", frame(marks, fully, displayed: Fx.aNew, viewOf: Fx.a)),
            ("cleared ref", frame(marks, fully, displayed: Fx.a, viewOf: nil)),
        ]
        for (name, other) in cases {
            let index = WatchedBadgeIndex()
            index.receive(frame: frame(marks, fully))
            XCTAssertTrue(index.isWatched(preview(id: "tt1", type: "movie")), "\(name): A's frame ticks")
            XCTAssertTrue(index.isWatched(preview(id: "tt2", type: "series")), "\(name): A's frame ticks")
            XCTAssertFalse(other.view.watched.watchedKeys.isEmpty, "\(name): the view carries the marks")
            index.receive(frame: other)
            XCTAssertEqual(index.snapshot, .empty, name)
            XCTAssertNil(index.badge(for: preview(id: "tt1", type: "movie")), name)
        }
    }
}
