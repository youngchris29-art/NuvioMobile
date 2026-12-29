import XCTest
import SharedCore
@testable import NuvioTV

/// Ownership spec 2.15 (I2), wave O1a. T32: no computed frame pairs one profile's header with
/// another profile's rows, whichever of the two emissions (profile state, owner view) lands first.
final class CurrentProfileContextTests: XCTestCase {
    static let account: AccountKey = AccountKeyAccount(userId: "u")
    static let token = AccountToken(account: account, authSerial: 1)

    static func profile(slot: Int32, id: String) -> NuvioProfile {
        NuvioProfile(id: id, userId: "u", profileIndex: slot, name: "P\(id)", avatarColorHex: "#E53935",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: false, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    /// A list of `rows`, the one at `active` selected.
    static func state(active: NuvioProfile, rows: [NuvioProfile]) -> ProfileState {
        ProfileState(profiles: rows, activeProfile: active, isLoaded: true, hasEverSelectedProfile: true,
                     rememberLastProfileEnabled: false, listToken: token, activeRowRevision: 0)
    }

    /// The row tag is the owning profile's id, carried in the entry title.
    private static func entry(_ tag: String) -> WatchProgressEntry {
        WatchProgressEntry(
            contentType: "movie", parentMetaId: "tt1", parentMetaType: "movie", videoId: "tt1", title: tag,
            logo: nil, poster: nil, background: nil, seasonNumber: nil, episodeNumber: nil,
            episodeTitle: nil, episodeThumbnail: nil,
            lastPositionMs: 1_000, durationMs: 3_600_000, lastUpdatedEpochMs: 0,
            providerName: nil, providerAddonId: nil, lastStreamTitle: nil, lastStreamSubtitle: nil,
            pauseDescription: nil, lastSourceUrl: nil, isCompleted: false,
            progressPercent: nil, source: "local",
            trackingProviderId: nil, trackingProviderItemId: nil, trackingSourceUrl: nil,
            progressKey: nil, excludedNextUpSeasons: [], trackingEpisodeKey: nil, excludedNextUpEpisodeKeys: []
        )
    }

    /// O1b D8: the watched part of a view whose rows are `tag`'s: a marked movie `w-<tag>`, a watched
    /// episode of `e-<tag>` and a fully watched series `s-<tag>`.
    static func watched(_ tag: String?) -> WatchedUiState {
        guard let tag else { return WatchedUiState(items: [], watchedKeys: [], isLoaded: false, hasLoadedRemoteItems: false, fullyWatchedSeriesKeys: []) }
        return WatchedUiState(
            items: [],
            watchedKeys: [watchedKey("movie", "w-\(tag)"), watchedKey("series", "e-\(tag)", season: 1, episode: 2)],
            isLoaded: true, hasLoadedRemoteItems: true,
            fullyWatchedSeriesKeys: [watchedKey("series", "s-\(tag)")])
    }

    static func watchedKey(_ type: String, _ id: String, season: Int32? = nil, episode: Int32? = nil) -> String {
        WatchedModelsKt.watchedItemKey(type: type, id: id, season: season.map { KotlinInt(int: $0) },
                                       episode: episode.map { KotlinInt(int: $0) })
    }

    /// A view of `rowsOf`'s rows (ref null: cleared, with stale rows left in to prove they are not shown).
    /// Both parts carry the owning profile's tag; `watchedTag` overrides the watched part's
    /// (`.some(nil)`: an empty watched part, as the owner's interim view during an install).
    static func view(of rowsOf: NuvioProfile?, seq: Int64, staleRowsTag: String? = nil,
                     watchedTag: String?? = nil) -> WatchView {
        let tag = rowsOf?.id ?? staleRowsTag
        let progress = WatchProgressUiState(source: .nuvioSync, entries: tag.map { [entry($0)] } ?? [],
                                            hiddenContentIds: [], hasLoadedRemoteProgress: true)
        let ref = rowsOf.map { ProfileRef(account: account, slot: $0.profileIndex, incarnation: IncarnationServer(id: $0.id)) }
        return WatchView(ref: ref, seq: seq, progress: progress, baseMode: false, watched: watched(watchedTag ?? tag))
    }

    fileprivate enum Order: CaseIterable { case stateFirst, viewFirst }

    fileprivate struct Scenario {
        let name: String
        let state0: ProfileState, view0: WatchView
        let state1: ProfileState, view1: WatchView
        /// The rows the settled frame (both new values in) shows: the tag, or nil for none.
        let settledRows: String?
        /// The rows the frame between the two emissions shows, per order.
        let afterStateOnly: String?
        let afterViewOnly: String?
    }

    static let a = profile(slot: 1, id: "A")
    static let b = profile(slot: 2, id: "B")
    static let aNew = profile(slot: 1, id: "A2")

    private static let scenarios: [Scenario] = [
        // Switch A -> B: both rows stay listed; the active one and the view's profile move.
        Scenario(name: "switch",
                 state0: state(active: a, rows: [a, b]), view0: view(of: a, seq: 1),
                 state1: state(active: b, rows: [a, b]), view1: view(of: b, seq: 2),
                 settledRows: "B", afterStateOnly: nil, afterViewOnly: nil),
        // Replacement: the same slot with a new server profile id.
        Scenario(name: "replacement",
                 state0: state(active: a, rows: [a, b]), view0: view(of: a, seq: 1),
                 state1: state(active: aNew, rows: [aNew, b]), view1: view(of: aNew, seq: 2),
                 settledRows: "A2", afterStateOnly: nil, afterViewOnly: nil),
        // The list is pulled ahead of the owner (the view still holds the old profile's rows).
        Scenario(name: "list pulled ahead",
                 state0: state(active: a, rows: [a, b]), view0: view(of: a, seq: 1),
                 state1: state(active: aNew, rows: [aNew, b]), view1: view(of: a, seq: 1),
                 settledRows: nil, afterStateOnly: nil, afterViewOnly: "A"),
        // Clear: the view's ref goes null (stale rows left in), the list is untouched.
        Scenario(name: "clear",
                 state0: state(active: a, rows: [a, b]), view0: view(of: a, seq: 1),
                 state1: state(active: a, rows: [a, b]), view1: view(of: nil, seq: 2, staleRowsTag: "A"),
                 settledRows: nil, afterStateOnly: "A", afterViewOnly: nil),
    ]

    private func rowTags(_ frame: CurrentProfileFrame) -> [String] { frame.entries.map { $0.title } }

    /// The tags of the marked movies (`w-<tag>`) in the frame's watched part.
    private func watchedTags(_ frame: CurrentProfileFrame) -> [String] {
        frame.watched.watchedKeys.compactMap { key in
            let prefix = "movie:w-", suffix = ":-1:-1"
            guard key.hasPrefix(prefix), key.hasSuffix(suffix) else { return nil }
            return String(key.dropFirst(prefix.count).dropLast(suffix.count))
        }.sorted()
    }

    /// Every frame: shown rows (progress and watched) belong to the header's profile; a mismatch
    /// shows nothing; the two parts always agree.
    private func assertNoCrossProfileFrame(_ frame: CurrentProfileFrame, _ context: String,
                                           file: StaticString = #filePath, line: UInt = #line) {
        let header = frame.headerProfile?.id
        for tag in rowTags(frame) {
            XCTAssertEqual(tag, header, "\(context): rows of \(tag) shown under \(header ?? "no header")", file: file, line: line)
        }
        for tag in watchedTags(frame) {
            XCTAssertEqual(tag, header, "\(context): watched rows of \(tag) shown under \(header ?? "no header")", file: file, line: line)
        }
        XCTAssertEqual(watchedTags(frame), rowTags(frame), "\(context): the watched part shows exactly when the progress part does", file: file, line: line)
    }

    func testNoFramePairsOneProfilesHeaderWithAnothersRows() throws {
        for scenario in Self.scenarios {
            for order in Order.allCases {
                let context = "\(scenario.name) \(order)"
                var pairing = CurrentProfilePairing()
                XCTAssertNil(pairing.receive(state: scenario.state0), "\(context): one half is not a frame")
                let first = try XCTUnwrap(pairing.receive(view: scenario.view0), context)
                assertNoCrossProfileFrame(first, context)
                XCTAssertEqual(rowTags(first), ["A"], "\(context): the settled start shows A's rows")

                let middle: CurrentProfileFrame
                let last: CurrentProfileFrame
                switch order {
                case .stateFirst:
                    middle = try XCTUnwrap(pairing.receive(state: scenario.state1), context)
                    last = try XCTUnwrap(pairing.receive(view: scenario.view1), context)
                case .viewFirst:
                    middle = try XCTUnwrap(pairing.receive(view: scenario.view1), context)
                    last = try XCTUnwrap(pairing.receive(state: scenario.state1), context)
                }
                assertNoCrossProfileFrame(middle, "\(context) (between)")
                assertNoCrossProfileFrame(last, "\(context) (settled)")
                let expectedMiddle = order == .stateFirst ? scenario.afterStateOnly : scenario.afterViewOnly
                XCTAssertEqual(rowTags(middle), expectedMiddle.map { [$0] } ?? [], "\(context): between frame")
                XCTAssertEqual(rowTags(last), scenario.settledRows.map { [$0] } ?? [], "\(context): settled frame")
            }
        }
    }

    /// The same-header, same-rows frame is the only one that shows rows; every other pairing is empty.
    func testMismatchedFramesShowNoRowsAtAll() throws {
        let aState = Self.state(active: Self.a, rows: [Self.a, Self.b])
        let bView = Self.view(of: Self.b, seq: 2)
        var pairing = CurrentProfilePairing()
        _ = pairing.receive(state: aState)
        let frame = try XCTUnwrap(pairing.receive(view: bView))
        XCTAssertEqual(frame.headerProfile?.id, "A")
        XCTAssertTrue(rowTags(frame).isEmpty)
        XCTAssertNil(frame.progressForVideo(videoId: "tt1", parentMetaId: "tt1", seasonNumber: nil, episodeNumber: nil))
    }

    /// O1b D8: the watched part is empty, and both lookups false, whenever the view is not the
    /// displayed profile's: another profile's view, a replaced row (same slot, new id), a cleared ref
    /// with stale rows left in.
    func testWatchedPartIsEmptyWhenTheViewIsNotTheDisplayedProfiles() throws {
        let cases: [(String, ProfileState, WatchView, String)] = [
            ("another profile's view", Self.state(active: Self.a, rows: [Self.a, Self.b]), Self.view(of: Self.b, seq: 2), "B"),
            ("replaced row", Self.state(active: Self.aNew, rows: [Self.aNew, Self.b]), Self.view(of: Self.a, seq: 1), "A"),
            ("cleared ref, stale rows", Self.state(active: Self.a, rows: [Self.a, Self.b]),
             Self.view(of: nil, seq: 3, staleRowsTag: "A"), "A"),
        ]
        for (name, state, view, tag) in cases {
            XCTAssertFalse(view.watched.watchedKeys.isEmpty, "\(name): the view itself carries rows")
            let frame = CurrentProfileFrame(state: state, view: view)
            XCTAssertTrue(frame.watched.watchedKeys.isEmpty, name)
            XCTAssertTrue(frame.watched.fullyWatchedSeriesKeys.isEmpty, name)
            XCTAssertFalse(frame.isWatched(id: "w-\(tag)", type: "movie", season: nil, episode: nil), name)
            XCTAssertFalse(frame.isWatched(id: "e-\(tag)", type: "series", season: KotlinInt(int: 1), episode: KotlinInt(int: 2)), name)
            XCTAssertFalse(frame.isFullyWatchedSeries(id: "s-\(tag)", type: "series"), name)
        }
    }

    /// O1b D8: the frame shows the view's watched part when it is the displayed profile's, and the
    /// lookups follow it (aliases included: `film` is `movie`, `tv` is `series`).
    func testWatchedPartAndLookupsWhenTheViewIsTheDisplayedProfiles() throws {
        let view = Self.view(of: Self.a, seq: 1)
        let frame = CurrentProfileFrame(state: Self.state(active: Self.a, rows: [Self.a, Self.b]), view: view)
        XCTAssertEqual(frame.watched.watchedKeys, view.watched.watchedKeys)
        XCTAssertEqual(frame.watched.fullyWatchedSeriesKeys, view.watched.fullyWatchedSeriesKeys)
        XCTAssertTrue(frame.isWatched(id: "w-A", type: "movie", season: nil, episode: nil))
        XCTAssertTrue(frame.isWatched(id: "w-A", type: "film", season: nil, episode: nil))
        XCTAssertFalse(frame.isWatched(id: "w-B", type: "movie", season: nil, episode: nil))
        XCTAssertTrue(frame.isWatched(id: "e-A", type: "series", season: KotlinInt(int: 1), episode: KotlinInt(int: 2)))
        XCTAssertFalse(frame.isWatched(id: "e-A", type: "series", season: KotlinInt(int: 1), episode: KotlinInt(int: 3)))
        XCTAssertFalse(frame.isWatched(id: "e-A", type: "series", season: nil, episode: nil), "one episode does not mark the show")
        XCTAssertTrue(frame.isFullyWatchedSeries(id: "s-A", type: "series"))
        XCTAssertTrue(frame.isFullyWatchedSeries(id: "s-A", type: "tv"))
        XCTAssertFalse(frame.isFullyWatchedSeries(id: "e-A", type: "series"))
    }

    /// The frame's `ref` is the view's, whether or not the view shows (actions pair it with `shows(builtFor:)`).
    func testRefIsTheViewsRef() throws {
        let aState = Self.state(active: Self.a, rows: [Self.a, Self.b])
        let aView = Self.view(of: Self.a, seq: 1)
        let shown = CurrentProfileFrame(state: aState, view: aView)
        XCTAssertEqual(shown.ref, aView.ref)
        XCTAssertEqual(shown.ref?.slot, 1)
        XCTAssertTrue(shown.shows(builtFor: shown.ref))
        let bView = Self.view(of: Self.b, seq: 2)
        let notShown = CurrentProfileFrame(state: aState, view: bView)
        XCTAssertEqual(notShown.ref, bView.ref, "the view's ref even when the header is another profile's")
        XCTAssertFalse(notShown.shows(builtFor: notShown.ref))
        XCTAssertNil(CurrentProfileFrame(state: aState, view: Self.view(of: nil, seq: 3, staleRowsTag: "A")).ref)
    }

    /// O1b D5, the nil-ref rule: `actionRef` is the view's ref only when the view's rows are the frame's
    /// own profile's. A view of another profile (the list ahead of the owner) and a view under no ref
    /// both give nil, which every action passes as is and Kotlin refuses (`WatchedNilRefActionTest`).
    func testActionRefIsNilUnlessTheViewIsTheFramesOwnProfile() throws {
        let aState = Self.state(active: Self.a, rows: [Self.a, Self.b])
        let own = CurrentProfileFrame(state: aState, view: Self.view(of: Self.a, seq: 1))
        XCTAssertEqual(own.actionRef, own.ref, "the frame's own profile: the view's ref")
        XCTAssertNotNil(own.actionRef)
        let foreign = CurrentProfileFrame(state: aState, view: Self.view(of: Self.b, seq: 2))
        XCTAssertNotNil(foreign.ref, "the view names B")
        XCTAssertNil(foreign.actionRef, "B's ref under A's header is never an action's")
        XCTAssertNil(CurrentProfileFrame(state: aState, view: Self.view(of: nil, seq: 3, staleRowsTag: "A")).actionRef,
                     "no ref: nil")
    }

    /// O1b review round 2 (2b5-1, 2b-3): an action keeps the ref of the frame its label came from. A
    /// `FrameAction` built from A's frame still names A after the pairing has moved on to B's (the press
    /// after a switch passes A's ref, which Kotlin refuses once B is loaded:
    /// WatchedActionsCaptureTest.aSwitchBeforeTheDispatchRefusesTheActionAndChangesNeitherProfile).
    func testAFrameActionKeepsTheRefAndLabelOfTheFrameItWasBuiltFrom() throws {
        var pairing = CurrentProfilePairing()
        _ = pairing.receive(state: Self.state(active: Self.a, rows: [Self.a, Self.b]))
        let aFrame = try XCTUnwrap(pairing.receive(view: Self.view(of: Self.a, seq: 1)))
        let shown = aFrame.action(true)
        XCTAssertEqual(shown.label, true)
        XCTAssertEqual(shown.ref, aFrame.view.ref, "A's own frame: the action names A")
        XCTAssertNotNil(shown.ref)
        _ = pairing.receive(state: Self.state(active: Self.b, rows: [Self.a, Self.b]))
        let bFrame = try XCTUnwrap(pairing.receive(view: Self.view(of: Self.b, seq: 2)))
        XCTAssertNotEqual(bFrame.view.ref, aFrame.view.ref, "the pairing moved on to B")
        XCTAssertEqual(shown.ref, aFrame.view.ref, "the action took B's ref when the frame changed")
        XCTAssertEqual(shown.label, true)
        XCTAssertEqual(bFrame.action(false).ref, bFrame.view.ref)
    }

    /// O1b review round 2 (2b5-1): `action(_:)` takes its ref from its own frame's `actionRef`, so a frame
    /// whose view ran ahead of its header (B's rows under A's header) gives an action with no ref, and no
    /// frame gives none either.
    func testAFrameActionTakesItsRefFromItsOwnFrame() throws {
        let aState = Self.state(active: Self.a, rows: [Self.a, Self.b])
        let ahead = CurrentProfileFrame(state: aState, view: Self.view(of: Self.b, seq: 2))
        XCTAssertNotNil(ahead.ref, "the view names B")
        XCTAssertNil(ahead.action(true).ref, "B's ref under A's header went into an action")
        let own = CurrentProfileFrame(state: aState, view: Self.view(of: Self.a, seq: 1))
        XCTAssertEqual(own.action(Set(["1:1"])).ref, own.actionRef)
        XCTAssertEqual(own.action(Set(["1:1"])).label, Set(["1:1"]))
        let none: CurrentProfileFrame? = nil
        XCTAssertNil(none.action(false).ref, "no frame: no ref")
    }

    /// The metadata of a title can change the ids its episodes are watched under while the same episodes stay
    /// watched. That is another label, or the hold menu would keep passing the old ids.
    func testEpisodeLabelsWithEqualKeysAndOtherIdsDiffer() {
        func label(_ listingId: String?) -> EpisodeWatchLabel {
            EpisodeWatchLabel(keys: ["1:1"], ids: EpisodeWatchIds(resolvedId: "tt1", provenListingId: listingId))
        }
        XCTAssertNotEqual(label("tmdb:1"), label(nil))
        XCTAssertNotEqual(label("tmdb:1"), EpisodeWatchLabel(keys: ["1:1"], ids: nil))
        XCTAssertNotEqual(FrameAction.noFrame(label("tmdb:1")), FrameAction.noFrame(label(nil)), "the published value")
        XCTAssertEqual(label("tmdb:1"), label("tmdb:1"), "equal ids re-published an unchanged label")
    }

    func testMatchingFrameReadsItsRowsThroughProgressForVideo() throws {
        var pairing = CurrentProfilePairing()
        _ = pairing.receive(state: Self.state(active: Self.a, rows: [Self.a]))
        let frame = try XCTUnwrap(pairing.receive(view: Self.view(of: Self.a, seq: 1)))
        let found = frame.progressForVideo(videoId: "tt1", parentMetaId: "tt1", seasonNumber: nil, episodeNumber: nil)
        XCTAssertEqual(found?.title, "A")
    }
}

/// Review finding 4: the rail's header and Home's Continue Watching row come from ONE frame of the
/// shared `ProfileFrameModel`. The real `HomeViewModel` is bound to a model the test feeds itself
/// (`watchesKotlin: false`), the two emissions are scheduled independently in both orders, and after
/// every emission the header the rail would render and the rows Home exposes are checked against the
/// same frame: A's rows never sit under B's header.
@MainActor
extension CurrentProfileContextTests {
    private func homeTags(_ home: HomeViewModel) -> [String] { home.continueWatching.map { $0.title } }

    private func assertSameFrame(_ model: ProfileFrameModel, _ home: HomeViewModel, _ context: String,
                                 file: StaticString = #filePath, line: UInt = #line) throws {
        let frame = try XCTUnwrap(model.frame, context, file: file, line: line)
        XCTAssertEqual(model.header?.id, frame.headerProfile?.id, "\(context): the rail's header is the frame's", file: file, line: line)
        XCTAssertEqual(homeTags(home), rowTags(frame), "\(context): Home's rows are the frame's rows", file: file, line: line)
        for tag in homeTags(home) {
            XCTAssertEqual(tag, model.header?.id, "\(context): rows of \(tag) under header \(model.header?.id ?? "none")", file: file, line: line)
        }
    }

    func testHomeAndRailShareOneFrameUnderIndependentEmissions() throws {
        for scenario in Self.scenarios {
            for order in Order.allCases {
                let context = "\(scenario.name) \(order)"
                let model = ProfileFrameModel(watchesKotlin: false)
                let home = HomeViewModel()
                home.bindProgressFrames(to: model, generation: 0)
                model.receive(state: scenario.state0)
                XCTAssertTrue(homeTags(home).isEmpty, "\(context): one half is not a frame")
                model.receive(view: scenario.view0)
                try assertSameFrame(model, home, "\(context) start")
                XCTAssertEqual(homeTags(home), ["A"], "\(context): the settled start shows A")

                switch order {
                case .stateFirst:
                    model.receive(state: scenario.state1)
                    try assertSameFrame(model, home, "\(context) between")
                    XCTAssertEqual(homeTags(home), scenario.afterStateOnly.map { [$0] } ?? [], "\(context) between")
                    model.receive(view: scenario.view1)
                case .viewFirst:
                    model.receive(view: scenario.view1)
                    try assertSameFrame(model, home, "\(context) between")
                    XCTAssertEqual(homeTags(home), scenario.afterViewOnly.map { [$0] } ?? [], "\(context) between")
                    model.receive(state: scenario.state1)
                }
                try assertSameFrame(model, home, "\(context) settled")
                XCTAssertEqual(homeTags(home), scenario.settledRows.map { [$0] } ?? [], "\(context) settled")
            }
        }
    }

    /// A card for a different series than the progress row (the merge keeps one card per series).
    private func upNext(_ tag: String) -> [WatchProgressEntry] {
        let base = Self.entry("UP-\(tag)")
        return [WatchProgressEntry(
            contentType: "series", parentMetaId: "up-\(tag)", parentMetaType: "series", videoId: "up-\(tag):1:2",
            title: base.title, logo: nil, poster: nil, background: nil, seasonNumber: KotlinInt(int: 1),
            episodeNumber: KotlinInt(int: 2), episodeTitle: nil, episodeThumbnail: nil,
            lastPositionMs: 0, durationMs: 0, lastUpdatedEpochMs: 0,
            providerName: nil, providerAddonId: nil, lastStreamTitle: nil, lastStreamSubtitle: nil,
            pauseDescription: nil, lastSourceUrl: nil, isCompleted: false,
            progressPercent: nil, source: "local",
            trackingProviderId: nil, trackingProviderItemId: nil, trackingSourceUrl: nil,
            progressKey: nil, excludedNextUpSeasons: [], trackingEpisodeKey: nil, excludedNextUpEpisodeKeys: [])]
    }

    private func boundHome(_ model: ProfileFrameModel) -> HomeViewModel {
        let home = HomeViewModel()
        home.bindProgressFrames(to: model, generation: 0)
        return home
    }

    private func feed(_ model: ProfileFrameModel, _ p: NuvioProfile, seq: Int64) {
        model.receive(state: Self.state(active: p, rows: [p, Self.b]))
        model.receive(view: Self.view(of: p, seq: seq))
    }

    /// Up Next resolved for A shows with A's frame; the same profile re-emitting (a playback save) keeps it.
    func testUpNextShowsForItsProfileAndSurvivesAReEmission() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        let home = boundHome(model)
        feed(model, Self.a, seq: 1)
        let identityA = try XCTUnwrap(model.frame?.identity)
        home.acceptNextUp(upNext("A"), resolvedFor: identityA)
        XCTAssertEqual(homeTags(home), ["A", "UP-A"])
        model.receive(view: Self.view(of: Self.a, seq: 2))
        XCTAssertEqual(model.frame?.identity, identityA)
        XCTAssertEqual(homeTags(home), ["A", "UP-A"], "a playback save keeps the held Up Next")
    }

    /// A replacement (same slot, new profile id) drops A's Up Next at once: none beside B's header.
    func testReplacementDropsTheOldProfilesUpNext() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        let home = boundHome(model)
        feed(model, Self.a, seq: 1)
        home.acceptNextUp(upNext("A"), resolvedFor: try XCTUnwrap(model.frame?.identity))
        model.receive(state: Self.state(active: Self.aNew, rows: [Self.aNew, Self.b]))
        XCTAssertFalse(homeTags(home).contains("UP-A"), "list pulled ahead")
        model.receive(view: Self.view(of: Self.aNew, seq: 2))
        XCTAssertEqual(homeTags(home), ["A2"], "settled replacement")
    }

    /// A result resolved for A and accepted after the switch to B is dropped; B's own is kept.
    func testLateResultForTheOldProfileIsDropped() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        let home = boundHome(model)
        feed(model, Self.a, seq: 1)
        let identityA = try XCTUnwrap(model.frame?.identity)
        feed(model, Self.b, seq: 2)
        let identityB = try XCTUnwrap(model.frame?.identity)
        XCTAssertNotEqual(identityA, identityB)
        home.acceptNextUp(upNext("A"), resolvedFor: identityA)
        XCTAssertEqual(homeTags(home), ["B"])
        home.acceptNextUp(upNext("B"), resolvedFor: identityB)
        XCTAssertEqual(homeTags(home), ["B", "UP-B"])
    }

    /// O1b whole-stage W9 (P23): the same identity with a view that does not show its rows (held): no held Up Next,
    /// through the frame's own refresh and through an Up Next acceptance; it returns once the view shows again.
    func testHeldUpNextHidesWhileTheFrameDoesNotShowItsRows() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        let home = boundHome(model)
        feed(model, Self.a, seq: 1)
        let identityA = try XCTUnwrap(model.frame?.identity)
        home.acceptNextUp(upNext("A"), resolvedFor: identityA)
        XCTAssertEqual(homeTags(home), ["A", "UP-A"], "the precondition: A's Up Next is held and shown")
        model.receive(view: Self.view(of: nil, seq: 2, staleRowsTag: "A"))
        let held = try XCTUnwrap(model.frame)
        XCTAssertEqual(held.identity, identityA, "the hold kept the frame's identity")
        XCTAssertFalse(held.view.shows(displayed: held.displayed), "the held view shows its rows")
        XCTAssertEqual(homeTags(home), [], "a frame that does not show its rows kept A's held Up Next (frame refresh)")
        home.acceptNextUp(upNext("A"), resolvedFor: identityA)
        XCTAssertEqual(homeTags(home), [], "a frame that does not show its rows showed an accepted Up Next")
        // The preference-driven publish (HomeViewModel :976) reads the same recorded value; it needs the live
        // preferences watcher, which this fixture does not start (Not verified).
        model.receive(view: Self.view(of: Self.a, seq: 3))
        XCTAssertEqual(homeTags(home), ["A", "UP-A"], "the held Up Next did not return when the frame shows again")
    }

    /// W9's control: a frame that shows its rows shows the Up Next held for its identity.
    func testHeldUpNextShowsForTheShownFrame() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        let home = boundHome(model)
        feed(model, Self.a, seq: 1)
        let frame = try XCTUnwrap(model.frame)
        XCTAssertTrue(frame.view.shows(displayed: frame.displayed))
        home.acceptNextUp(upNext("A"), resolvedFor: try XCTUnwrap(frame.identity))
        XCTAssertEqual(homeTags(home), ["A", "UP-A"])
    }

    /// O1b whole-stage W8 (P22): Classic's and the Stage Strip's Remove read Home's recorded mark when the body
    /// builds (`ContinueWatchingMark.press(from:)`); a press after the record moved passes the built frame's ref.
    func testARemovePressCarriesTheRefOfTheFrameItWasBuiltFrom() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        let home = boundHome(model)
        feed(model, Self.a, seq: 1)
        let refA = try XCTUnwrap(home.continueWatchingMark.ref)
        var passed: [FrameAction<Never?>] = []
        let remove = ContinueWatchingMark.press(from: home) { passed.append($1) } // the card's body build under A
        feed(model, Self.b, seq: 2)
        XCTAssertNotEqual(home.continueWatchingMark.ref, refA, "the precondition: the record moved to B")
        remove(home.continueWatching.first ?? Self.entry("A"))
        XCTAssertEqual(passed.map(\.ref), [refA], "the Remove passed the newer frame's ref")
    }

    /// The pure decision over its cases.
    func testHeldNextUpDecision() {
        let held = HeldNextUp(identity: "1:A", entries: upNext("A"))
        XCTAssertEqual(HeldNextUp.entries(held, for: "1:A").count, 1)
        XCTAssertTrue(HeldNextUp.entries(held, for: "1:A2").isEmpty)
        XCTAssertTrue(HeldNextUp.entries(held, for: "2:A").isEmpty)
        XCTAssertTrue(HeldNextUp.entries(held, for: nil).isEmpty)
        XCTAssertTrue(HeldNextUp.entries(nil, for: "1:A").isEmpty)
    }

    /// Exhaustive: displayed profile (none, A, replacement A2, B in another slot) x the identity the
    /// result was resolved for x whether the frame state is held: shown only on an exact match.
    func testHeldNextUpRuleIsExhaustive() {
        let identities: [String?] = [nil, "1:A", "1:A2", "2:B"]
        for current in identities {
            for resolved in identities.compactMap({ $0 }) {
                let shown = HeldNextUp.entries(HeldNextUp(identity: resolved, entries: upNext(resolved)), for: current)
                XCTAssertEqual(shown.isEmpty, current != resolved, "held for \(resolved), frame \(current ?? "none")")
            }
        }
    }

    /// A subscriber sees the frame the model and the rail already hold (same turn, no lag).
    func testSubscriberSeesTheModelsFrameAndHeaderAlreadyAssigned() throws {
        let model = ProfileFrameModel(watchesKotlin: false)
        var seen: [(String?, String?)] = []
        let token = model.subscribe { frame in seen.append((frame.headerProfile?.id, model.header?.id)) }
        model.receive(state: Self.state(active: Self.a, rows: [Self.a, Self.b]))
        model.receive(view: Self.view(of: Self.a, seq: 1))
        model.receive(state: Self.state(active: Self.b, rows: [Self.a, Self.b]))
        model.unsubscribe(token)
        model.receive(view: Self.view(of: Self.b, seq: 2))
        XCTAssertEqual(seen.count, 2)
        for pair in seen { XCTAssertEqual(pair.0, pair.1) }
    }
}

/// Wave O1a source lint: a screen reaches progress rows only through `CurrentProfileContext`.
final class WatchProgressReadLintTests: XCTestCase {
    /// Player reads (wave O2), Top Shelf (O4) and the debug seeds move or stay outside I2.
    private static let allowlist: Set<String> = [
        "CurrentProfileContext.swift",
        "PlaybackProgressRecorder.swift", "MPVPlayerView.swift", "PlayerPlaybackColumns.swift",
        "TopShelfSnapshot.swift",
        "HomeRowsDebugSeeds.swift", "ContinueWatchingDebugSeed.swift",
    ]
    private static let banned = [
        "WatchProgressRepository.shared.uiState",
        "WatchProgressRepository.shared.progressForVideo",
    ]

    func testNoScreenReadsProgressRowsOutsideTheContext() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("NuvioTV")
        let walker = try XCTUnwrap(FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil))
        var scanned = 0
        var offenders: [String] = []
        for case let file as URL in walker where file.pathExtension == "swift" {
            scanned += 1
            if Self.allowlist.contains(file.lastPathComponent) { continue }
            let source = try String(contentsOf: file, encoding: .utf8)
            for pattern in Self.banned where source.contains(pattern) {
                offenders.append("\(file.lastPathComponent): \(pattern)")
            }
        }
        XCTAssertGreaterThan(scanned, 50, "the lint found the sources")
        XCTAssertEqual(offenders, [], "progress rows read outside CurrentProfileContext")
    }
}

/// O1b D8 source lint: a screen reads watched marks only from the profile frame and acts only through
/// the ref overloads (no-ref forms are not usable from NuvioTV).
final class WatchedReadLintTests: XCTestCase {
    private static let ensureLoadedReason = "barrier mode: loads the tracking registry and settings the owner's stage reads for the watched source (WR:294-296); removal needs a tvOS fan-out test across a sign-out and sign-in"
    /// File -> the banned forms it may keep (exactly once), each with a reason; `CurrentProfileContext.swift` is skipped whole.
    private static let allowlist: [String: [String: String]] = [
        "WatchedBadgeIndex.swift": ["WatchedRepository.shared.ensureLoaded": ensureLoadedReason],
        "DetailViewModel.swift": ["WatchedRepository.shared.ensureLoaded": ensureLoadedReason],
        "LibraryViewModel.swift": ["WatchedRepository.shared.ensureLoaded": ensureLoadedReason],
        "PlayerPlaybackColumns.swift": ["WatchedRepository.shared.ensureLoaded": ensureLoadedReason],
    ]
    private static let banned = [
        "WatchedRepository.shared.uiState", "WatchedRepository.shared.fullyWatchedSeriesKeys",
        "WatchedRepository.shared.isWatched", "WatchedRepository.shared.isFullyWatchedSeries",
        "WatchedRepository.shared.ensureLoaded",
    ]
    /// The action calls a screen may make only with the frame's ref (a top-level `ref:` argument).
    private static let refCalls = try! NSRegularExpression(
        pattern: #"\b(WatchedRepository\.shared\.(?:toggleWatched|markWatched|unmarkWatched)|WatchingActions\.shared\.[A-Za-z_][A-Za-z0-9_]*|ContinueWatchingNextUp\.shared\.removeFromContinueWatching)\s*\("#
    )
    /// E1 (code round 1): the toggles that decide mark or unmark from the live state also carry the label's state.
    private static let expectationCalls: Set<String> = ["WatchedRepository.shared.toggleWatched", "WatchingActions.shared.togglePosterWatchedAsync"]

    /// `source` with every comment and string literal replaced by spaces (newlines kept), so a `ref:` in either is not a label.
    static func strippingCommentsAndStrings(_ source: String) -> String {
        let chars = Array(source)
        var out = chars
        var i = 0
        func blank(_ from: Int, _ to: Int) { for k in from..<min(to, chars.count) where chars[k] != "\n" { out[k] = " " } }
        while i < chars.count {
            let next: Character? = i + 1 < chars.count ? chars[i + 1] : nil
            if chars[i] == "/", next == "/" {
                var j = i
                while j < chars.count, chars[j] != "\n" { j += 1 }
                blank(i, j); i = j
            } else if chars[i] == "/", next == "*" {
                var depth = 1, j = i + 2
                while j < chars.count, depth > 0 {
                    if chars[j] == "/", j + 1 < chars.count, chars[j + 1] == "*" { depth += 1; j += 2 }
                    else if chars[j] == "*", j + 1 < chars.count, chars[j + 1] == "/" { depth -= 1; j += 2 }
                    else { j += 1 }
                }
                blank(i, j); i = j
            } else if chars[i] == "\"" {
                let triple = i + 2 < chars.count && chars[i + 1] == "\"" && chars[i + 2] == "\""
                var j = i + (triple ? 3 : 1)
                while j < chars.count {
                    if chars[j] == "\\" { j += 2; continue }
                    if triple, j + 2 < chars.count, chars[j] == "\"", chars[j + 1] == "\"", chars[j + 2] == "\"" { j += 3; break }
                    if !triple, chars[j] == "\"" || chars[j] == "\n" { j += 1; break }
                    j += 1
                }
                blank(i, j); i = j
            } else {
                i += 1
            }
        }
        return String(out)
    }

    /// Code review round 2 (2b5-4): `source` (already stripped) with the whitespace and newlines around a
    /// member access's "." removed, so `WatchedRepository.shared\n    .markWatched(` reads as one call.
    /// Every rule below runs on this form.
    static func normalisingMemberAccess(_ stripped: String) -> String {
        let ns = stripped as NSString
        return memberDot.stringByReplacingMatches(in: stripped, range: NSRange(location: 0, length: ns.length), withTemplate: ".")
    }
    /// A whitespace run is matched only from its first character (`(?<=\S)`): stripping blanks comments to
    /// long runs of spaces, and a bare `\s*\.` retried at every position of a run made the lint quadratic
    /// (1 s to 270 s).
    private static let memberDot = try! NSRegularExpression(pattern: #"(?<=\S)\s+\.\s*(?=[A-Za-z_])|\.\s+(?=[A-Za-z_])"#)

    /// The call's top-level arguments as (label, value), the call's "(" at `open` (balanced (), [] and {});
    /// an unlabelled argument is left out.
    static func topLevelArguments(in chars: [Character], open: Int) -> [(label: String, value: String)] {
        var depth = 0, i = open + 1, argStart = i
        var arguments: [(label: String, value: String)] = []
        func argument(_ from: Int, _ to: Int) {
            let arg = String(chars[from..<to]).trimmingCharacters(in: .whitespacesAndNewlines)
            if let colon = arg.firstIndex(of: ":") {
                let name = arg[..<colon].trimmingCharacters(in: .whitespaces)
                let value = arg[arg.index(after: colon)...].trimmingCharacters(in: .whitespacesAndNewlines)
                if !name.isEmpty, name.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "_" }) { arguments.append((name, value)) }
            }
        }
        while i < chars.count {
            switch chars[i] {
            case "(", "[", "{": depth += 1
            case ")", "]", "}":
                if depth == 0 { argument(argStart, i); return arguments }
                depth -= 1
            case "," where depth == 0:
                argument(argStart, i); argStart = i + 1
            default: break
            }
            i += 1
        }
        return arguments
    }

    /// The labels of the call's top-level arguments (`topLevelArguments`).
    static func topLevelLabels(in chars: [Character], open: Int) -> [String] {
        topLevelArguments(in: chars, open: open).map(\.label)
    }

    /// Code review round 2 (2b5-1): an action's `ref:` is a name or one member of one (`watched.ref`, a
    /// `FrameAction`'s), never a chain read when the action runs (`ProfileFrameModel.shared.frame?.ref`). O1b round 5
    /// (5c-5): never `nil` or `self` either, which pass the name shape but carry no frame's ref.
    private static let refValue = try! NSRegularExpression(pattern: #"^(?!(nil|self)$)[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)?$"#)
    /// Code review round 2 (2b-3, area 4): the state a pressed label showed is passed as a bare local name
    /// taken with the label, never a member read or a call at the press (`model.isWatched`). The limit: a
    /// bare name can still be a computed property in scope; this catches the shapes that read live state.
    private static let labelStateArgument = try! NSRegularExpression(pattern: #"\b(labelIsWatched|expectWatched)\s*:\s*([^,)]*)"#)
    private static let bareName = try! NSRegularExpression(pattern: #"^[A-Za-z_][A-Za-z0-9_]*$"#)

    private static func matches(_ regex: NSRegularExpression, _ value: String) -> Bool {
        regex.firstMatch(in: value, range: NSRange(location: 0, length: (value as NSString).length)) != nil
    }

    /// Code review round 2 (2b5-1): `.actionRef` outside `CurrentProfileContext.swift` (a ref read on its own,
    /// apart from the label it should go with). Only `CurrentProfileFrame.action(_:)` reads it.
    static func actionRefOffenses(in source: String) -> [String] {
        normalisingMemberAccess(strippingCommentsAndStrings(source)).contains(".actionRef")
            ? [".actionRef read outside CurrentProfileFrame.action(_:)"] : []
    }

    /// Code review round 2 (2b5-1, site 4): a row or screen model's recorded action context
    /// (`continueWatchingMark`, `watchedAction`, `episodeAction`) is read only where a body builds: as
    /// the whole right side of a `let` (`let watched = model.watchedAction`), or as the whole
    /// `episodeAction:` argument of a view's init. A read anywhere else, inside a press closure above all,
    /// pairs the press with whatever the model recorded since the body was built. Key paths
    /// (`\.watchedAction`) and calls of a same-named function (`TitleHoldMenuPolicy.watchedAction(…)`)
    /// are not reads. The limit: a `let` inside a closure passes too; the rule catches the read passed
    /// straight into the action.
    private static let recordedRead = try! NSRegularExpression(
        pattern: #"(\\)?([A-Za-z_][A-Za-z0-9_]*)?\.(continueWatchingMark|watchedAction|episodeAction)\b(?!\s*\()"#)
    private static let recordedBinding = try! NSRegularExpression(
        pattern: #"(\blet\s+[A-Za-z_][A-Za-z0-9_]*\s*=\s*[A-Za-z_][A-Za-z0-9_]*\.(continueWatchingMark|watchedAction|episodeAction)[ \t]*(\n|;|$))|(\bepisodeAction\s*:\s*[A-Za-z_][A-Za-z0-9_]*\.episodeAction\s*[,)\n])"#)

    static func recordedActionOffenses(in source: String) -> [String] {
        let normalised = normalisingMemberAccess(strippingCommentsAndStrings(source))
        let ns = normalised as NSString
        let all = NSRange(location: 0, length: ns.length)
        let allowed = recordedBinding.matches(in: normalised, range: all).map(\.range)
        var offenses: [String] = []
        for match in recordedRead.matches(in: normalised, range: all) {
            if match.range(at: 1).location != NSNotFound { continue } // a key path
            let read = match.range
            if allowed.contains(where: { NSLocationInRange(read.location, $0) }) { continue }
            offenses.append("\(ns.substring(with: read)) read outside a body binding")
        }
        return offenses
    }

    /// The action calls in `source` missing a top-level `ref:` (or, for [expectationCalls], `expectWatched:`)
    /// or passing a `ref:` that is not a name or one member of one; and any `labelIsWatched:` or
    /// `expectWatched:` argument that is not a bare name.
    static func actionOffenses(in source: String) -> [String] {
        let normalised = normalisingMemberAccess(strippingCommentsAndStrings(source))
        let chars = Array(normalised)
        let ns = normalised as NSString
        var offenses: [String] = []
        for match in refCalls.matches(in: normalised, range: NSRange(location: 0, length: ns.length)) {
            let name = ns.substring(with: match.range(at: 1))
            let open = String(ns.substring(to: match.range.location + match.range.length - 1)).count
            let arguments = topLevelArguments(in: chars, open: open)
            let labels = arguments.map(\.label)
            if !labels.contains("ref") { offenses.append("\(name)(…) without ref:") }
            if expectationCalls.contains(name), !labels.contains("expectWatched") { offenses.append("\(name)(…) without expectWatched:") }
            for argument in arguments where argument.label == "ref" && !matches(refValue, argument.value) {
                offenses.append("\(name)(…) ref: \(argument.value) is not a name or one member of one")
            }
        }
        for match in labelStateArgument.matches(in: normalised, range: NSRange(location: 0, length: ns.length)) {
            let label = ns.substring(with: match.range(at: 1))
            let value = ns.substring(with: match.range(at: 2)).trimmingCharacters(in: .whitespacesAndNewlines)
            if !matches(bareName, value) { offenses.append("\(label): \(value) is not a bare name") }
        }
        return offenses
    }

    /// D1, E2 (code round 1): fixtures for the matcher. A `ref:` nested in an argument, in a comment or
    /// in a string is not the call's; a call in a comment or a string is not a call, and a ")" or ","
    /// there does not end one; whitespace before "(" is still the call; a multi-line call with a
    /// top-level `ref:` on a later line passes.
    func testTheActionMatcherReadsOnlyTopLevelLabels() {
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: wrap(ref: other))"),
                       ["WatchedRepository.shared.markWatched(…) without ref:"], "a nested ref: counted as the call's")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x /* ref: y */)\nWatchedRepository.shared.unmarkWatched(item: x, \"ref: z\") // ref: w"),
                       ["WatchedRepository.shared.markWatched(…) without ref:", "WatchedRepository.shared.unmarkWatched(…) without ref:"],
                       "a ref: in a comment or a string counted")
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions.shared.toggleEpisodeWatched (meta: m, episode: e, isCurrentlyWatched: w)"),
                       ["WatchingActions.shared.toggleEpisodeWatched(…) without ref:"], "whitespace before ( hid the call")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x, ref: watched.ref)"), [], "a valid call failed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions.shared.toggleEpisodesWatched(\n    meta: m,\n    episodes: list.map { $0 },\n    ref: episodeAction.ref\n)"),
                       [], "a multi-line call with a top-level ref: failed")
        XCTAssertEqual(Self.actionOffenses(in: "// WatchedRepository.shared.markWatched(item: x)\nlet s = \"WatchingActions.shared.toggleEpisodeWatched(meta: m)\""),
                       [], "a call in a comment or a string counted as a call")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x, note: \")\" /* ) , */, ref: r)"),
                       [], "a ) or , in a string or a comment ended the call early")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.toggleWatched(item: x, ref: r)"),
                       ["WatchedRepository.shared.toggleWatched(…) without expectWatched:"], "E1: a toggle without its label's state passed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions.shared.togglePosterWatchedAsync(preview: p, ref: r, expectWatched: w)"), [], "E1: a valid toggle failed")
    }

    /// Code review round 2 (2b5-4, area 4): a call whose member access is split across lines is still
    /// the call, so every rule sees it.
    func testTheActionMatcherReadsACallSplitAcrossLines() {
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared\n    .toggleWatched(item: x, ref: r)"),
                       ["WatchedRepository.shared.toggleWatched(…) without expectWatched:"], "a multi-line toggle without expectWatched: passed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository\n    .shared\n    .toggleWatched(item: x, ref: r, expectWatched: w)"),
                       [], "a valid multi-line toggle failed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions . shared\n.markProgressEntryWatched(entry: e, nowEpochMs: n)"),
                       ["WatchingActions.shared.markProgressEntryWatched(…) without ref:"], "spaces around the dots hid the call")
        // O1b 4b-1: the press's one call (`ContinueWatchingMark.perform`), split the same way, passes.
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions . shared\n.markProgressEntryWatched(entry: entry, nowEpochMs: n, ref: mark.ref)"),
                       [], "the press's one call failed")
    }

    /// Code review round 2 (2b-3, area 4): a pressed label's state is a bare local name, never a member read at the press.
    func testTheLabelStateIsABareName() {
        XCTAssertEqual(Self.actionOffenses(in: "model.toggleWatched(labelIsWatched: model.isWatched)"),
                       ["labelIsWatched: model.isWatched is not a bare name"], "the old Detail read at the press passed")
        XCTAssertEqual(Self.actionOffenses(in: "model.toggleWatched(labelIsWatched: shownWatched)"), [], "a bare name failed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions.shared.togglePosterWatchedAsync(preview: p, ref: r, expectWatched: Self.liveWatched(p))"),
                       ["expectWatched: Self.liveWatched(p is not a bare name"], "a live read as the label's state passed")
    }

    /// Code review round 2 (2b5-1): the ref an action passes is the one taken with its label. `.actionRef`
    /// is read only by `CurrentProfileFrame.action(_:)`, and a ref is a name or one member of one.
    func testTheRefIsTakenWithTheLabel() {
        XCTAssertEqual(Self.actionRefOffenses(in: "WatchedRepository.shared.markWatched(item: x, ref: ProfileFrameModel.shared.frame?.actionRef)"),
                       [".actionRef read outside CurrentProfileFrame.action(_:)"], "a ref read at the press passed")
        XCTAssertEqual(Self.actionRefOffenses(in: "let r = frame\n    .actionRef"), [".actionRef read outside CurrentProfileFrame.action(_:)"],
                       "a split member access hid the read")
        XCTAssertEqual(Self.actionRefOffenses(in: "// the frame's actionRef\nlet s = \".actionRef\""), [], "a comment or a string counted")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x, ref: ProfileFrameModel.shared.frame?.ref)"),
                       ["WatchedRepository.shared.markWatched(…) ref: ProfileFrameModel.shared.frame?.ref is not a name or one member of one"],
                       "a ref chain read at the press passed")
        // O1b round 5 (5c-5): `nil` and `self` match the name shape and carry no frame's ref.
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions.shared.markProgressEntryWatched(entry: entry, nowEpochMs: n, ref: nil)"),
                       ["WatchingActions.shared.markProgressEntryWatched(…) ref: nil is not a name or one member of one"], "ref: nil passed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x, ref: self)"),
                       ["WatchedRepository.shared.markWatched(…) ref: self is not a name or one member of one"], "ref: self passed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x, ref: nilRef)"), [], "a name starting with nil failed")
    }

    /// O1b whole-stage W8 (P22): Continue Watching › Remove is an action call too (D5 named WA and WR only, so the
    /// pattern could not see `ContinueWatchingNextUp`).
    func testARemoveWithoutRefIsAnOffense() {
        XCTAssertEqual(Self.actionOffenses(in: "ContinueWatchingNextUp.shared.removeFromContinueWatching(entry: e)"),
                       ["ContinueWatchingNextUp.shared.removeFromContinueWatching(…) without ref:"], "a ref-less Remove passed")
        XCTAssertEqual(Self.actionOffenses(in: "ContinueWatchingNextUp.shared.removeFromContinueWatching(entry: e, ref: mark.ref)"), [],
                       "a Remove with the recorded mark's ref failed")
        XCTAssertEqual(Self.actionOffenses(in: "ContinueWatchingNextUp.shared.removeFromContinueWatching(entry: e, ref: nil)"),
                       ["ContinueWatchingNextUp.shared.removeFromContinueWatching(…) ref: nil is not a name or one member of one"], "ref: nil passed")
    }

    /// Code review round 2 (2b5-1, site 4): a recorded action context is bound where the body builds,
    /// never read inside the press.
    func testARecordedActionContextIsReadOnlyWhereTheBodyBuilds() {
        XCTAssertEqual(Self.recordedActionOffenses(in: "onMarkWatched: { [model] in ContinueWatchingMark.perform($0, model.continueWatchingMark) },"),
                       ["model.continueWatchingMark read outside a body binding"], "site 4's press-time read passed")
        XCTAssertEqual(Self.recordedActionOffenses(in: "Button { model.toggleWatched(model\n    .watchedAction) } label: { x }"),
                       ["model.watchedAction read outside a body binding"], "a read inside the press passed")
        XCTAssertEqual(Self.recordedActionOffenses(in: "let built = record.continueWatchingMark\nreturn { perform($0, built) }"), [], "a body binding failed")
        XCTAssertEqual(Self.recordedActionOffenses(in: "let watched = model.watchedAction\nButton { model.toggleWatched(watched) }"), [], "Detail's binding failed")
        XCTAssertEqual(Self.recordedActionOffenses(in: "EpisodesSection(\n    episodeAction: model.episodeAction,\n    other: 1)"), [], "the init argument failed")
        XCTAssertEqual(Self.recordedActionOffenses(in: "assign(\\.watchedAction, v)\nswitch TitleHoldMenuPolicy.watchedAction(isWatched: w) {}"),
                       [], "a key path or a same-named call counted as a read")
        XCTAssertEqual(Self.recordedActionOffenses(in: "let w = model.watchedAction.label"),
                       ["model.watchedAction read outside a body binding"], "a member of the context taken apart from it passed")
    }

    func testNoScreenReadsOrWritesWatchedOutsideTheFrame() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("NuvioTV")
        let walker = try XCTUnwrap(FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil))
        var scanned = 0
        var offenders: [String] = []
        for case let file as URL in walker where file.pathExtension == "swift" {
            scanned += 1
            let name = file.lastPathComponent
            if name == "CurrentProfileContext.swift" { continue }
            let allowed = Self.allowlist[name] ?? [:]
            let source = try String(contentsOf: file, encoding: .utf8)
            for pattern in Self.banned where allowed[pattern] == nil && source.contains(pattern) {
                offenders.append("\(name): \(pattern)")
            }
            for pattern in Self.banned where allowed[pattern] != nil {
                let count = source.components(separatedBy: pattern).count - 1
                if count != 1 { offenders.append("\(name): \(pattern) allowlisted once, found \(count)") }
            }
            offenders += Self.actionOffenses(in: source).map { "\(name): \($0)" }
            offenders += Self.actionRefOffenses(in: source).map { "\(name): \($0)" }
            offenders += Self.recordedActionOffenses(in: source).map { "\(name): \($0)" }
        }
        XCTAssertGreaterThan(scanned, 50, "the lint found the sources")
        XCTAssertEqual(offenders, [], "watched read or action outside the profile frame")
    }
}
