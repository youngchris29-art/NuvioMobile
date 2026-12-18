import XCTest
import SharedCore
import class SharedCore.LibraryItem
@testable import NuvioTV

/// O1s S-T9 (L1's stronger form): the same saved title in two profiles, progress only in A. After
/// the session of A ends and B's frame lands, B's card never carries A's progress.
@MainActor
final class LibrarySharedTitleSessionTests: XCTestCase {
    private static let account: AccountKey = AccountKeyAccount(userId: "u")
    private static let token = AccountToken(account: account, authSerial: 1)
    /// A fixture title with no canned progress.
    private static let titleId = "fx-4"

    private static func profile(slot: Int32, id: String) -> NuvioProfile {
        NuvioProfile(id: id, userId: "u", profileIndex: slot, name: "P\(id)", avatarColorHex: "#E53935",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: false, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    private static let a = profile(slot: 1, id: "A")
    private static let b = profile(slot: 2, id: "B")

    private static func entry(positionMs: Int64) -> WatchProgressEntry {
        WatchProgressEntry(
            contentType: "movie", parentMetaId: titleId, parentMetaType: "movie", videoId: titleId, title: titleId,
            logo: nil, poster: nil, background: nil, seasonNumber: nil, episodeNumber: nil,
            episodeTitle: nil, episodeThumbnail: nil,
            lastPositionMs: positionMs, durationMs: 3_600_000, lastUpdatedEpochMs: 0,
            providerName: nil, providerAddonId: nil, lastStreamTitle: nil, lastStreamSubtitle: nil,
            pauseDescription: nil, lastSourceUrl: nil, isCompleted: false,
            progressPercent: nil, source: "local",
            trackingProviderId: nil, trackingProviderItemId: nil, trackingSourceUrl: nil,
            progressKey: nil, excludedNextUpSeasons: [], trackingEpisodeKey: nil, excludedNextUpEpisodeKeys: []
        )
    }

    private let frames = ProfileFrameModel(watchesKotlin: false)

    private func frame(active: NuvioProfile, seq: Int64, rows: [WatchProgressEntry]) throws -> CurrentProfileFrame {
        frames.receive(state: ProfileState(profiles: [Self.a, Self.b], activeProfile: active, isLoaded: true,
                                           hasEverSelectedProfile: true, rememberLastProfileEnabled: false,
                                           listToken: Self.token, activeRowRevision: 0))
        let progress = WatchProgressUiState(source: .nuvioSync, entries: rows, hiddenContentIds: [], hasLoadedRemoteProgress: true)
        let ref = ProfileRef(account: Self.account, slot: active.profileIndex, incarnation: IncarnationServer(id: active.id))
        frames.receive(view: WatchView(ref: ref, seq: seq, progress: progress, baseMode: false))
        return try XCTUnwrap(frames.frame)
    }

    /// A's frame whose view carries [watched] (the owner's view keeps that object across progress-only publishes).
    private func frame(seq: Int64, rows: [WatchProgressEntry], watched: WatchedUiState) throws -> CurrentProfileFrame {
        frames.receive(state: ProfileState(profiles: [Self.a, Self.b], activeProfile: Self.a, isLoaded: true,
                                           hasEverSelectedProfile: true, rememberLastProfileEnabled: false,
                                           listToken: Self.token, activeRowRevision: 0))
        let progress = WatchProgressUiState(source: .nuvioSync, entries: rows, hiddenContentIds: [], hasLoadedRemoteProgress: true)
        let ref = ProfileRef(account: Self.account, slot: 1, incarnation: IncarnationServer(id: Self.a.id))
        frames.receive(view: WatchView(ref: ref, seq: seq, progress: progress, baseMode: false, watched: watched))
        return try XCTUnwrap(frames.frame)
    }

    /// W7b: Library's per-title watched cache survives a progress-only frame (the same watched object,
    /// as a playback save publishes) and drops on a new watched part, with no set bridged to compare.
    /// The fixture reads canned watch states and never fills the cache, so the test seeds it.
    func testAProgressOnlyFrameKeepsTheWatchedCacheAndAWatchedChangeDropsIt() throws {
        let model = LibraryViewModel(fixture: .local, pickStore: .discard, frameSource: frames)
        model.start()
        let session = SessionFixtures.session(1, profile: "A")
        session.start()
        let marks = WatchedUiState(items: [], watchedKeys: [], isLoaded: true, hasLoadedRemoteItems: true, fullyWatchedSeriesKeys: [])
        model.applyProgressFrame(try frame(seq: 1, rows: [], watched: marks))
        model.watchedByEntryID = ["seeded": true]

        model.applyProgressFrame(try frame(seq: 1, rows: [Self.entry(positionMs: 360_000)], watched: marks))
        XCTAssertEqual(model.watchedByEntryID, ["seeded": true], "a progress-only frame (the same watched object) keeps the cache")

        // Equal contents, a new object: what the owner publishes when the watched part changes.
        let changed = WatchedUiState(items: [], watchedKeys: [], isLoaded: true, hasLoadedRemoteItems: true, fullyWatchedSeriesKeys: [])
        model.applyProgressFrame(try frame(seq: 1, rows: [Self.entry(positionMs: 360_000)], watched: changed))
        XCTAssertTrue(model.watchedByEntryID.isEmpty, "a new watched part drops the cache")
        session.end()
    }

    private func progress(_ model: LibraryViewModel) throws -> Double? {
        try XCTUnwrap(model.entries.first { $0.item.id == Self.titleId }).state.progress
    }

    func testSharedTitleCarriesOnlyItsOwnProgress() async throws {
        let model = LibraryViewModel(fixture: .local, pickStore: .discard, frameSource: frames)
        model.start()
        let sessionA = SessionFixtures.session(1, profile: "A")
        sessionA.start()
        let frameA = try frame(active: Self.a, seq: 1, rows: [Self.entry(positionMs: 1_440_000)])
        model.applyProgressFrame(frameA)
        XCTAssertEqual(try XCTUnwrap(progress(model)), 0.4, accuracy: 0.001, "A's bar")

        sessionA.end()
        let sessionB = SessionFixtures.session(2, profile: "B")
        sessionB.start()
        model.applyProgressFrame(try frame(active: Self.b, seq: 2, rows: []))
        XCTAssertNil(try progress(model), "B saved the same title with no progress: A's bar is gone in the same turn")

        // B then saves its own progress: the card shows B's, never A's.
        model.applyProgressFrame(try frame(active: Self.b, seq: 3, rows: [Self.entry(positionMs: 360_000)]))
        await Task.yield()   // the same identity's re-emission republishes on the next turn
        XCTAssertEqual(try XCTUnwrap(progress(model)), 0.1, accuracy: 0.001, "B's own progress, not A's 0.4")
        sessionB.end()
    }
}
