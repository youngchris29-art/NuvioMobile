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
        pattern: #"\b(WatchedRepository\.shared\.(?:toggleWatched|markWatched|unmarkWatched)|WatchingActions\.shared\.[A-Za-z_][A-Za-z0-9_]*)\s*\("#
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

    /// The labels of the call's top-level arguments, the call's "(" at `open` (balanced (), [] and {}).
    static func topLevelLabels(in chars: [Character], open: Int) -> [String] {
        var depth = 0, i = open + 1, argStart = i
        var labels: [String] = []
        func label(_ from: Int, _ to: Int) {
            let arg = String(chars[from..<to]).trimmingCharacters(in: .whitespacesAndNewlines)
            if let colon = arg.firstIndex(of: ":") {
                let name = arg[..<colon].trimmingCharacters(in: .whitespaces)
                if !name.isEmpty, name.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "_" }) { labels.append(name) }
            }
        }
        while i < chars.count {
            switch chars[i] {
            case "(", "[", "{": depth += 1
            case ")", "]", "}":
                if depth == 0 { label(argStart, i); return labels }
                depth -= 1
            case "," where depth == 0:
                label(argStart, i); argStart = i + 1
            default: break
            }
            i += 1
        }
        return labels
    }

    /// The action calls in `source` missing a top-level `ref:` (or, for [expectationCalls], `expectWatched:`).
    static func actionOffenses(in source: String) -> [String] {
        let stripped = strippingCommentsAndStrings(source)
        let chars = Array(stripped)
        let ns = stripped as NSString
        var offenses: [String] = []
        for match in refCalls.matches(in: stripped, range: NSRange(location: 0, length: ns.length)) {
            let name = ns.substring(with: match.range(at: 1))
            let open = String(ns.substring(to: match.range.location + match.range.length - 1)).count
            let labels = topLevelLabels(in: chars, open: open)
            if !labels.contains("ref") { offenses.append("\(name)(…) without ref:") }
            if expectationCalls.contains(name), !labels.contains("expectWatched") { offenses.append("\(name)(…) without expectWatched:") }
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
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x, ref: frame.actionRef)"), [], "a valid call failed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions.shared.toggleEpisodesWatched(\n    meta: m,\n    episodes: list.map { $0 },\n    ref: frame?.actionRef\n)"),
                       [], "a multi-line call with a top-level ref: failed")
        XCTAssertEqual(Self.actionOffenses(in: "// WatchedRepository.shared.markWatched(item: x)\nlet s = \"WatchingActions.shared.toggleEpisodeWatched(meta: m)\""),
                       [], "a call in a comment or a string counted as a call")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.markWatched(item: x, note: \")\" /* ) , */, ref: r)"),
                       [], "a ) or , in a string or a comment ended the call early")
        XCTAssertEqual(Self.actionOffenses(in: "WatchedRepository.shared.toggleWatched(item: x, ref: r)"),
                       ["WatchedRepository.shared.toggleWatched(…) without expectWatched:"], "E1: a toggle without its label's state passed")
        XCTAssertEqual(Self.actionOffenses(in: "WatchingActions.shared.togglePosterWatchedAsync(preview: p, ref: r, expectWatched: w)"), [], "E1: a valid toggle failed")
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
        }
        XCTAssertGreaterThan(scanned, 50, "the lint found the sources")
        XCTAssertEqual(offenders, [], "watched read or action outside the profile frame")
    }
}
