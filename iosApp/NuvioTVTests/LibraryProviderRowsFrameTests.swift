import XCTest
import SharedCore
import class SharedCore.LibraryItem
@testable import NuvioTV

/// Ownership spec 2.15, wave O1a, Codex round 4 finding 1: the Library's Resume Watching row shows
/// only beside the profile it was built for, and another profile's frame hides it in the same
/// main-thread turn (no await). Fixture mode: no Kotlin flow is started; rows go in through
/// `applyForTest` and frames through `publishResume`.
@MainActor
final class LibraryProviderRowsFrameTests: XCTestCase {
    private static let account: AccountKey = AccountKeyAccount(userId: "u")
    private static let token = AccountToken(account: account, authSerial: 1)

    private static func profile(slot: Int32, id: String) -> NuvioProfile {
        NuvioProfile(id: id, userId: "u", profileIndex: slot, name: "P\(id)", avatarColorHex: "#E53935",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: false, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    private static let a = profile(slot: 1, id: "A")
    private static let b = profile(slot: 2, id: "B")

    private static func state(active: NuvioProfile) -> ProfileState {
        ProfileState(profiles: [a, b], activeProfile: active, isLoaded: true, hasEverSelectedProfile: true,
                     rememberLastProfileEnabled: false, listToken: token, activeRowRevision: 0)
    }

    private static func ref(of profile: NuvioProfile) -> ProfileRef {
        ProfileRef(account: account, slot: profile.profileIndex, incarnation: IncarnationServer(id: profile.id))
    }

    private static func entry(_ parentMetaId: String) -> WatchProgressEntry {
        WatchProgressEntry(
            contentType: "movie", parentMetaId: parentMetaId, parentMetaType: "movie", videoId: parentMetaId, title: parentMetaId,
            logo: nil, poster: nil, background: nil, seasonNumber: nil, episodeNumber: nil,
            episodeTitle: nil, episodeThumbnail: nil,
            lastPositionMs: 600_000, durationMs: 3_600_000, lastUpdatedEpochMs: 0,
            providerName: nil, providerAddonId: nil, lastStreamTitle: nil, lastStreamSubtitle: nil,
            pauseDescription: nil, lastSourceUrl: nil, isCompleted: false,
            progressPercent: nil, source: "local",
            trackingProviderId: nil, trackingProviderItemId: nil, trackingSourceUrl: nil,
            progressKey: nil, excludedNextUpSeasons: [], trackingEpisodeKey: nil, excludedNextUpEpisodeKeys: []
        )
    }

    private static func libraryItem(_ id: String) -> LibraryItem {
        LibraryItem(
            id: id, type: "movie", name: id, poster: nil, banner: nil, logo: nil, description: nil,
            releaseInfo: nil, imdbRating: nil, genres: [], posterShape: .poster, addonBaseUrl: nil,
            listKeys: [], traktRank: nil, listRanks: [:], imdbId: nil, tmdbId: nil, traktId: nil,
            mediaCategory: nil, rawPosterUrl: nil, landscapePoster: nil, rawLandscapePosterUrl: nil,
            customPosterApplied: false, trackingProviderId: nil, trackingProviderItemId: nil,
            trackingSourceUrl: nil, savedAtEpochMs: 0
        )
    }

    private let frames = ProfileFrameModel(watchesKotlin: false)

    private func model() -> LibraryProviderRowsModel { LibraryProviderRowsModel(frameSource: frames) }

    /// Feeds the frame model a state and a view for `profile` and returns the paired frame.
    private func frame(_ profile: NuvioProfile, seq: Int64) throws -> CurrentProfileFrame {
        frames.receive(state: Self.state(active: profile))
        let progress = WatchProgressUiState(source: .nuvioSync, entries: [], hiddenContentIds: [], hasLoadedRemoteProgress: true)
        frames.receive(view: WatchView(ref: Self.ref(of: profile), seq: seq, progress: progress, baseMode: false))
        return try XCTUnwrap(frames.frame)
    }

    private func rows(for profile: NuvioProfile, ids: [String], watchlist: [String] = []) -> LibraryProviderRows {
        LibraryProviderRows(resumeWatching: ids.map(Self.entry), watchlist: watchlist.map(Self.libraryItem),
                            resumeRef: Self.ref(of: profile))
    }

    private func ids(_ m: LibraryProviderRowsModel) -> [String] { m.resumeWatching.map { $0.parentMetaId } }

    /// Case 1.
    func testRowsTaggedForTheShownProfileAppear() throws {
        _ = try frame(Self.a, seq: 1)
        let m = model()
        m.applyForTest(rows(for: Self.a, ids: ["x", "y"]))
        XCTAssertEqual(ids(m), ["x", "y"])
    }

    /// Case 2: the switch to B hides the row at once, with no await.
    func testAnotherProfilesFrameEmptiesTheRowInTheSameTurn() throws {
        let frameA = try frame(Self.a, seq: 1)
        let m = model()
        m.applyForTest(rows(for: Self.a, ids: ["x"]))
        XCTAssertEqual(ids(m), ["x"])
        m.publishResume(frameA)
        XCTAssertEqual(ids(m), ["x"])

        let frameB = try frame(Self.b, seq: 2)
        m.publishResume(frameB)
        XCTAssertTrue(m.resumeWatching.isEmpty, "B's frame must hide A's rows with no await")
    }

    /// Case 3: rows built for B while A is shown never appear.
    func testRowsTaggedForAnotherProfileStayHidden() throws {
        _ = try frame(Self.a, seq: 1)
        let m = model()
        m.applyForTest(rows(for: Self.b, ids: ["x"]))
        XCTAssertTrue(m.resumeWatching.isEmpty)
    }

    /// Case 4: back to A, the A rows show again.
    func testFrameReturningToTheRowsProfileShowsThemAgain() throws {
        let frameA = try frame(Self.a, seq: 1)
        let m = model()
        m.applyForTest(rows(for: Self.a, ids: ["x"]))
        m.publishResume(try frame(Self.b, seq: 2))
        XCTAssertTrue(m.resumeWatching.isEmpty)
        m.publishResume(try frame(Self.a, seq: 3))
        XCTAssertEqual(ids(m), ["x"])
        _ = frameA
    }

    /// Case 5: each distinct watchlist updates the section (lastRows must not be assigned before the compare).
    func testWatchlistUpdatesOnEveryChange() throws {
        _ = try frame(Self.a, seq: 1)
        let m = model()
        m.applyForTest(rows(for: Self.a, ids: [], watchlist: ["w1"]))
        XCTAssertEqual(m.watchlistSection?.items.map { $0.id }, ["w1"])
        m.applyForTest(rows(for: Self.a, ids: [], watchlist: ["w1", "w2"]))
        XCTAssertEqual(m.watchlistSection?.items.map { $0.id }, ["w1", "w2"])
        m.applyForTest(rows(for: Self.a, ids: [], watchlist: []))
        XCTAssertNil(m.watchlistSection)
    }

    /// The one rule Home's Upcoming and Library's Resume Watching publish through.
    func testShowsBuiltForRule() throws {
        let frameA = try frame(Self.a, seq: 1)
        XCTAssertTrue(frameA.shows(builtFor: Self.ref(of: Self.a)))
        XCTAssertFalse(frameA.shows(builtFor: Self.ref(of: Self.b)))
        XCTAssertFalse(frameA.shows(builtFor: nil))

        // Displayed B, view A: the view does not show the displayed profile.
        let progress = WatchProgressUiState(source: .nuvioSync, entries: [], hiddenContentIds: [], hasLoadedRemoteProgress: true)
        let viewA = WatchView(ref: Self.ref(of: Self.a), seq: 2, progress: progress, baseMode: false)
        let mismatched = CurrentProfileFrame(state: Self.state(active: Self.b), view: viewA)
        XCTAssertFalse(mismatched.shows(builtFor: Self.ref(of: Self.a)))
    }
}
