import Combine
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
    /// O1b 2b5-1: the row that replaces A in slot 1 (a same-slot row replacement).
    private static let a2 = profile(slot: 1, id: "A2")

    private static func state(active: NuvioProfile, profiles: [NuvioProfile] = [a, b]) -> ProfileState {
        ProfileState(profiles: profiles, activeProfile: active, isLoaded: true, hasEverSelectedProfile: true,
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
    private func frame(_ profile: NuvioProfile, seq: Int64, profiles: [NuvioProfile] = [a, b]) throws -> CurrentProfileFrame {
        frames.receive(state: Self.state(active: profile, profiles: profiles))
        let progress = WatchProgressUiState(source: .nuvioSync, entries: [], hiddenContentIds: [], hasLoadedRemoteProgress: true)
        frames.receive(view: WatchView(ref: Self.ref(of: profile), seq: seq, progress: progress, baseMode: false))
        return try XCTUnwrap(frames.frame)
    }

    private func rows(for profile: NuvioProfile, ids: [String], watchlist: [String] = []) -> LibraryProviderRows {
        LibraryProviderRows(resumeWatching: ids.map(Self.entry), watchlist: watchlist.map(Self.libraryItem),
                            resumeRef: Self.ref(of: profile))
    }

    private func ids(_ m: LibraryProviderRowsModel) -> [String] { m.resumeWatching.map { $0.parentMetaId } }

    /// O1b review round 2 (2b5-1, site 4): a Continue Watching card's Mark Watched passes the ref of the
    /// frame the card was rendered from. The card's press is built under A; the same-slot row
    /// replacement moves the model's record to A2 (loaded, so Kotlin would accept its ref); the press
    /// then passes A's ref (refused by Kotlin as no longer loaded), never A2's. Kotlin's side of the
    /// refusal: WatchedActionsCaptureTest.
    func testAMarkPressedAfterTheRecordMovedPassesTheRenderedFramesRef() throws {
        let m = model()
        m.applyForTest(rows(for: Self.a, ids: ["x"]))
        m.publishResume(try frame(Self.a, seq: 1))
        XCTAssertEqual(ids(m), ["x"])
        var passed: [FrameAction<Never?>] = []
        let press = ContinueWatchingMark.press(from: m) { passed.append($1) } // the card's body build under A
        m.applyForTest(rows(for: Self.a2, ids: ["x"]))
        m.publishResume(try frame(Self.a2, seq: 2, profiles: [Self.a2, Self.b]))
        XCTAssertEqual(m.continueWatchingMark.ref, Self.ref(of: Self.a2), "the record did not move to A2")
        press(Self.entry("x"))
        XCTAssertEqual(passed.count, 1)
        XCTAssertNotEqual(passed.first?.ref, Self.ref(of: Self.a2), "the press passed the newer frame's ref")
        XCTAssertEqual(passed.first?.ref, Self.ref(of: Self.a))
    }

    /// 2b5-1, site 4: a row republishes when its entries change or its record's ref moved, so a body
    /// built after a record reads the entries and the mark of one frame.
    func testARowRepublishesWhenTheMarksRefMoves() throws {
        let aMark = ContinueWatchingMark.context(of: try frame(Self.a, seq: 1))
        let a2Mark = ContinueWatchingMark.context(of: try frame(Self.a2, seq: 2, profiles: [Self.a2, Self.b]))
        XCTAssertFalse(ContinueWatchingMark.mustPublish(entriesChanged: false, mark: aMark, published: aMark))
        XCTAssertTrue(ContinueWatchingMark.mustPublish(entriesChanged: true, mark: aMark, published: aMark))
        XCTAssertTrue(ContinueWatchingMark.mustPublish(entriesChanged: false, mark: a2Mark, published: aMark),
                      "equal entries under a moved ref kept the cards rendered from A")
        XCTAssertTrue(ContinueWatchingMark.mustPublish(entriesChanged: false, mark: aMark, published: nil), "the first mark did not publish")
        // Round 3 (3b1-2), round 4 (4b-1): equal by value across the bridge, not by identity: two marks built
        // separately from the same ref do not republish (identity would republish every row update).
        let aAgain = ContinueWatchingMark.context(of: try frame(Self.a, seq: 1))
        XCTAssertFalse(aMark.ref === aAgain.ref, "the fixture reused one ref instance")
        XCTAssertFalse(ContinueWatchingMark.mustPublish(entriesChanged: false, mark: aAgain, published: aMark),
                       "two equal marks built separately republished the row")
    }

    /// O1b round 4 (4b-1, P21), inverting round 3's 3b1-2: a same-profile reload keeps the ref and moves only
    /// the load seq, which the mark no longer carries (Kotlin seeds Up Next with the mark section's own
    /// load: ContinueWatchingMarkSeedTest), so equal entries do not republish.
    func testARowDoesNotRepublishWhenOnlyTheLoadSeqMoves() throws {
        let s1 = ContinueWatchingMark.context(of: try frame(Self.a, seq: 1))
        let s2 = ContinueWatchingMark.context(of: try frame(Self.a, seq: 2))
        XCTAssertEqual(s1.ref, s2.ref, "the fixture's reload moved the ref")
        XCTAssertFalse(ContinueWatchingMark.mustPublish(entriesChanged: false, mark: s2, published: s1),
                       "equal entries under the same ref republished for a newer load seq")
    }

    /// The same at the row model: an equal-row reload of the same profile does not republish the row, and a
    /// press built by the body that follows passes the profile's ref.
    func testAnEqualRowReloadOfTheSameProfileDoesNotRepublish() throws {
        let m = model()
        m.applyForTest(rows(for: Self.a, ids: ["x"]))
        m.publishResume(try frame(Self.a, seq: 1))
        var publishes = 0
        let sink = m.objectWillChange.sink { publishes += 1 }
        defer { sink.cancel() }
        m.publishResume(try frame(Self.a, seq: 2))
        XCTAssertEqual(ids(m), ["x"])
        XCTAssertEqual(publishes, 0, "an equal-row reload of the same profile republished the row")
        var passed: [FrameAction<Never?>] = []
        let press = ContinueWatchingMark.press(from: m) { passed.append($1) }
        press(Self.entry("x"))
        XCTAssertEqual(passed.first?.ref, Self.ref(of: Self.a), "the press did not pass the profile's ref")
        // O1b round 5 (5c-6), the control: in this same model a moved ref republishes, so the sink counts a
        // republish here and the 0 above is the rule's.
        m.applyForTest(rows(for: Self.a2, ids: ["x"]))
        m.publishResume(try frame(Self.a2, seq: 3, profiles: [Self.a2, Self.b]))
        XCTAssertGreaterThan(publishes, 0, "the sink did not see a republish")
    }

    /// O1b whole-stage W8 (P22): the Library's Remove reads the recorded mark when the body builds, as Mark Watched;
    /// a press after the record moved to another frame passes the built frame's ref.
    func testARemovePressCarriesTheRefOfTheFrameItWasBuiltFrom() throws {
        let m = model()
        m.applyForTest(rows(for: Self.a, ids: ["x"]))
        m.publishResume(try frame(Self.a, seq: 1))
        var passed: [FrameAction<Never?>] = []
        let remove = ContinueWatchingMark.press(from: m) { passed.append($1) } // the card's body build under A
        m.applyForTest(rows(for: Self.b, ids: ["y"]))
        m.publishResume(try frame(Self.b, seq: 2))
        XCTAssertNotEqual(m.continueWatchingMark.ref, Self.ref(of: Self.a), "the precondition: the record moved to B")
        remove(Self.entry("x"))
        XCTAssertEqual(passed.map(\.ref), [Self.ref(of: Self.a)], "the Remove passed the newer frame's ref")
    }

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
