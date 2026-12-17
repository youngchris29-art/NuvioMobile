import XCTest
import SharedCore
@testable import NuvioTV

/// Ownership spec 2.15 (I2), wave O1a. T32: no computed frame pairs one profile's header with
/// another profile's rows, whichever of the two emissions (profile state, owner view) lands first.
final class CurrentProfileContextTests: XCTestCase {
    private static let account: AccountKey = AccountKeyAccount(userId: "u")
    private static let token = AccountToken(account: account, authSerial: 1)

    private static func profile(slot: Int32, id: String) -> NuvioProfile {
        NuvioProfile(id: id, userId: "u", profileIndex: slot, name: "P\(id)", avatarColorHex: "#E53935",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: false, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    /// A list of `rows`, the one at `active` selected.
    private static func state(active: NuvioProfile, rows: [NuvioProfile]) -> ProfileState {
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

    /// A view of `rowsOf`'s rows (ref null: cleared, with stale rows left in to prove they are not shown).
    private static func view(of rowsOf: NuvioProfile?, seq: Int64, staleRowsTag: String? = nil) -> WatchView {
        let tag = rowsOf?.id ?? staleRowsTag
        let progress = WatchProgressUiState(source: .nuvioSync, entries: tag.map { [entry($0)] } ?? [],
                                            hiddenContentIds: [], hasLoadedRemoteProgress: true)
        let ref = rowsOf.map { ProfileRef(account: account, slot: $0.profileIndex, incarnation: IncarnationServer(id: $0.id)) }
        return WatchView(ref: ref, seq: seq, progress: progress, baseMode: false)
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

    private static let a = profile(slot: 1, id: "A")
    private static let b = profile(slot: 2, id: "B")
    private static let aNew = profile(slot: 1, id: "A2")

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

    /// Every frame: shown rows belong to the header's profile; a mismatch shows nothing.
    private func assertNoCrossProfileFrame(_ frame: CurrentProfileFrame, _ context: String,
                                           file: StaticString = #filePath, line: UInt = #line) {
        let header = frame.headerProfile?.id
        for tag in rowTags(frame) {
            XCTAssertEqual(tag, header, "\(context): rows of \(tag) shown under \(header ?? "no header")", file: file, line: line)
        }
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
