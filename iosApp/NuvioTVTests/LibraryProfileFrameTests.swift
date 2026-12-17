import XCTest
import SharedCore
import class SharedCore.LibraryItem
@testable import NuvioTV

/// Ownership spec 2.15, wave O1a, Codex round 3 finding 2: another profile's frame rebuilds the
/// Library's published grid in the same main-thread turn (no await), while the same profile's
/// re-emission keeps the coalesced republish. Fixture mode has no flow subscription, so the tests
/// feed `applyProgressFrame` the frames a `ProfileFrameModel(watchesKotlin: false)` pairs.
@MainActor
final class LibraryProfileFrameTests: XCTestCase {
    private static let account: AccountKey = AccountKeyAccount(userId: "u")
    private static let token = AccountToken(account: account, authSerial: 1)
    /// "Paddington 2": a fixture title with no canned progress (its id has no `fx-p-` prefix).
    private static let titleId = "fx-4"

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

    /// A row for `parentMetaId` at `positionMs` of a one-hour title.
    private static func entry(_ parentMetaId: String, positionMs: Int64) -> WatchProgressEntry {
        WatchProgressEntry(
            contentType: "movie", parentMetaId: parentMetaId, parentMetaType: "movie", videoId: parentMetaId, title: parentMetaId,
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

    private static func view(of profile: NuvioProfile, seq: Int64, rows: [WatchProgressEntry]) -> WatchView {
        let progress = WatchProgressUiState(source: .nuvioSync, entries: rows, hiddenContentIds: [], hasLoadedRemoteProgress: true)
        let ref = ProfileRef(account: account, slot: profile.profileIndex, incarnation: IncarnationServer(id: profile.id))
        return WatchView(ref: ref, seq: seq, progress: progress, baseMode: false)
    }

    private final class PickSpy {
        var store: LibraryPickStore { LibraryPickStore(writeSection: { _, _ in }, writeType: { _, _ in }) }
    }

    private let spy = PickSpy()
    private let frames = ProfileFrameModel(watchesKotlin: false)

    private func library() -> LibraryViewModel {
        let model = LibraryViewModel(fixture: .local, pickStore: spy.store, frameSource: frames)
        model.start()
        return model
    }

    /// Feeds the frame model a state and a view and returns the paired frame.
    private func frame(active: NuvioProfile, seq: Int64, rows: [WatchProgressEntry]) throws -> CurrentProfileFrame {
        frames.receive(state: Self.state(active: active))
        frames.receive(view: Self.view(of: active, seq: seq, rows: rows))
        return try XCTUnwrap(frames.frame)
    }

    private func title(_ model: LibraryViewModel) throws -> LibraryGridEntry {
        try XCTUnwrap(model.entries.first { $0.item.id == Self.titleId }, "\(model.entries.map { $0.item.id })")
    }

    func testFixtureTitleHasNoCannedProgress() throws {
        let m = library()
        XCTAssertNil(try title(m).state.progress)
    }

    /// Cases 1 and 2: profile A's frame shows A's bar at once; profile B's frame, with no row for the
    /// title, drops it in the same turn, from the badge and from the In Progress filter. No await.
    func testAnotherProfilesFrameRebuildsTheGridInTheSameTurn() throws {
        let m = library()
        m.toggleSmartFilter(.inProgress)
        XCTAssertFalse(m.entries.contains { $0.item.id == Self.titleId })

        m.applyProgressFrame(try frame(active: Self.a, seq: 1, rows: [Self.entry(Self.titleId, positionMs: 1_440_000)]))
        let shownForA = try title(m)
        let progressForA = try XCTUnwrap(shownForA.state.progress, "A's bar must show with no await")
        XCTAssertEqual(progressForA, 0.4, accuracy: 0.001)
        XCTAssertTrue(m.entries.contains { $0.item.id == Self.titleId }, "In Progress includes the title for A")

        m.applyProgressFrame(try frame(active: Self.b, seq: 2, rows: []))
        m.toggleSmartFilter(.inProgress)
        XCTAssertNil(try title(m).state.progress, "B has no progress for the title; A's bar must be gone with no await")
        m.toggleSmartFilter(.inProgress)
        XCTAssertFalse(m.entries.contains { $0.item.id == Self.titleId }, "In Progress no longer lists the title for B")
    }

    /// The switch itself, with the In Progress filter left on across it (no toggling between).
    func testInProgressFilterFollowsTheSwitchWithNoAwait() throws {
        let m = library()
        m.applyProgressFrame(try frame(active: Self.a, seq: 1, rows: [Self.entry(Self.titleId, positionMs: 1_440_000)]))
        m.toggleSmartFilter(.inProgress)
        XCTAssertTrue(m.entries.contains { $0.item.id == Self.titleId })
        m.applyProgressFrame(try frame(active: Self.b, seq: 2, rows: []))
        XCTAssertFalse(m.entries.contains { $0.item.id == Self.titleId }, "B's frame drops the title from In Progress in the same turn")
    }

    /// Case 3: the same identity re-emitting changed progress only schedules the coalesced republish.
    func testSameIdentityReEmissionRepublishesOnTheNextTurn() async throws {
        let m = library()
        m.applyProgressFrame(try frame(active: Self.a, seq: 1, rows: [Self.entry(Self.titleId, positionMs: 900_000)]))
        XCTAssertEqual(try XCTUnwrap(try title(m).state.progress), 0.25, accuracy: 0.001)

        m.applyProgressFrame(try frame(active: Self.a, seq: 2, rows: [Self.entry(Self.titleId, positionMs: 2_700_000)]))
        XCTAssertEqual(try XCTUnwrap(try title(m).state.progress), 0.25, accuracy: 0.001,
                       "the same profile's re-emission must not rebuild the grid synchronously")

        await Task.yield()
        XCTAssertEqual(try XCTUnwrap(try title(m).state.progress), 0.75, accuracy: 0.001,
                       "after one main-actor turn the coalesced republish has run")
    }
}
