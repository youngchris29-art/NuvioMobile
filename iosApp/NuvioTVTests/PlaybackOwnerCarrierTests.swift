import XCTest
import SharedCore
@testable import NuvioTV

/// O2 Stage A, A1 and section 9 (NuvioTVTests): who captures the viewing's owner and who carries it.
///
/// - Carriers copy the owner, never capture it: `PlaybackContext.replacingSource` (PM:260, behavioural) and
///   NextEpisodeAutoPlay's two constructions (`switchToSource`, `makeNextContext`: private, so a source lint).
/// - I3 lint: `PlaybackOwner.capture(` appears only at the creation sites (StreamPickerView, CloudLibraryUI,
///   and the DEBUG smoke harnesses), every `PlaybackContext(` construction passes `owner:`, and no player save
///   reads the slot from ActiveProfileProvider.
/// - Picker-route lint (A9): `ProfileSelectionView(` appears once, in ContentView's not-entered branch, so a
///   profile switch always leaves the player first. Green at the tip; it pins the route.
@MainActor
final class PlaybackOwnerCarrierTests: XCTestCase {

    // MARK: Carriers

    private func stream(_ name: String, url: String) -> StreamItem {
        StreamItem(
            name: name, title: nil, description: nil, url: url, infoHash: nil, fileIdx: nil,
            externalUrl: nil, ytId: nil, sources: [], sourceName: nil, addonName: "Add-on \(name)", addonId: "addon:\(name)",
            addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false)
    }

    func testReplacingSourceCopiesTheOwner() {
        let owner = O2Fixture.owner(slot: 2)
        let base = O2Fixture.context(owner: owner)
        let other = stream("other", url: "https://example.invalid/other.mkv")
        let next = base.replacingSource(stream: other, url: URL(string: "https://example.invalid/other.mkv")!,
                                        listed: other, attempt: base.attempt + 1, sourceFallback: nil, resumeAtSec: nil)
        XCTAssertEqual(next.owner, owner, "the replacement keeps the viewing's owner")

        let unowned = O2Fixture.context(owner: nil)
        XCTAssertNil(unowned.replacingSource(stream: other, url: URL(string: "https://example.invalid/other.mkv")!,
                                             listed: other, attempt: 1, sourceFallback: nil, resumeAtSec: nil).owner,
                     "an unowned viewing stays unowned (never re-captured)")
    }

    func testNextEpisodeCopiesTheOwnerAtBothConstructions() throws {
        let nea = try O2Source.text("Screens/NextEpisodeAutoPlay.swift")
        let constructions = O2Source.contextConstructions(in: nea)
        XCTAssertEqual(constructions.count, 2, "switchToSource and makeNextContext")
        for call in constructions {
            XCTAssertTrue(call.contains("owner: context.owner"), "a NextEpisodeAutoPlay context does not copy the owner:\n\(call.prefix(160))")
        }
        XCTAssertEqual(O2Source.count("PlaybackOwner.capture(", in: nea), 0, "a carrier captures")
    }

    func testThePlaybackModelsCarrierCopiesTheOwner() throws {
        let models = try O2Source.text("Screens/PlaybackModels.swift")
        let replacing = try O2Source.body(of: "func replacingSource(", in: models)
        XCTAssertEqual(O2Source.count("owner: owner", in: String(replacing)), 1, "replacingSource passes its own owner on")
        XCTAssertEqual(O2Source.count("let owner: PlaybackOwner?", in: models), 1, "PlaybackContext.owner, no default (A1)")
        XCTAssertEqual(O2Source.count("owner: PlaybackOwner? = nil", in: models), 0, "the owner has no default (A1)")
    }

    // MARK: I3

    /// The capture sites of A1: the creation points only.
    private let captureSites: [String: Int] = [
        "Screens/StreamPickerView.swift": 1,
        "Screens/CloudLibraryUI.swift": 1,
        "Screens/MPVSmokeTest.swift": 2,
        "Screens/RemuxSmokeTest.swift": 1,
    ]

    func testTheOwnerIsCapturedOnlyAtTheCreationSites() throws {
        var found: [String: Int] = [:]
        for (path, text) in try O2Source.all() {
            let n = O2Source.count("PlaybackOwner.capture(", in: text)
            if n > 0 { found[path] = n }
        }
        XCTAssertEqual(found, captureSites)
    }

    func testEveryContextConstructionPassesAnOwner() throws {
        for (path, _) in captureSites.merging(["Screens/NextEpisodeAutoPlay.swift": 0, "Screens/PlaybackModels.swift": 0],
                                              uniquingKeysWith: { a, _ in a }) {
            let text = try O2Source.text(path)
            let calls = O2Source.contextConstructions(in: text)
            XCTAssertFalse(calls.isEmpty, "\(path): no PlaybackContext( found")
            for call in calls {
                XCTAssertTrue(call.contains("owner:"), "\(path): a PlaybackContext( without owner:\n\(call.prefix(160))")
            }
        }
    }

    func testNoPlayerSaveReadsTheSlotFromTheActiveProfile() throws {
        let recorder = try O2Source.text("Screens/PlaybackProgressRecorder.swift")
        let session = try O2Source.body(of: "static func playbackSession(for", in: recorder)
        XCTAssertEqual(O2Source.count("ActiveProfileProvider", in: String(session)), 0,
                       "the recorder's session takes its slot from the owner (A5)")
        XCTAssertEqual(O2Source.count("syncRemote: false", in: recorder), 0, "an unbound player save is left in the recorder")
        XCTAssertEqual(O2Source.count("savePlayback(", in: recorder), 1, "the recorder saves through savePlayback, once")
        // The live backend's implementation (the protocol's requirement above it has no body).
        let write = try O2Source.body(of: "func writeProgress(context: PlaybackContext, snapshot: PlayerPlaybackSnapshot, kind: PlaybackSaveKind) {",
                                      in: recorder)
        XCTAssertEqual(O2Source.count("savePlayback(", in: String(write)), 1, "the live backend's write is the save")
        XCTAssertEqual(O2Source.count("guard let owner = context.owner", in: String(write)), 1, "the backend saves only an owned viewing")
        XCTAssertEqual(O2Source.count("PlaybackProgressRecorder.playbackSession(for: context, profileId: owner.ref.slot)", in: String(write)), 1,
                       "the session's slot is the owner's")
        XCTAssertEqual(O2Source.count("flushPlaybackProgress(", in: recorder) + O2Source.count("upsertPlaybackProgress(", in: recorder), 0,
                       "an unbound save is left in the recorder")

        let mpv = try O2Source.text("Screens/MPVPlayerView.swift")
        let lazySession = try XCTUnwrap(mpv.range(of: "private lazy var session = WatchProgressPlaybackSession("),
                                        "mpv's session")
        let initializer = try XCTUnwrap(O2Source.balanced(mpv, from: lazySession.lowerBound))
        XCTAssertEqual(O2Source.count("ActiveProfileProvider", in: String(initializer)), 0,
                       "mpv's session takes its slot from the owner (A5)")
    }

    /// T-A15's tie: the recorder refuses a progress write for an unowned viewing before it reaches the backend.
    func testTheRecorderChecksTheOwnerBeforeItWrites() throws {
        let recorder = try O2Source.text("Screens/PlaybackProgressRecorder.swift")
        // End-final rev 2.1: the save half is `write` (record = the note + write); its implementation holds the check.
        let save = try O2Source.body(of: "func write(positionSec: Double, durationSec: Double, isPaused: Bool, speed: Double, kind: PlaybackSaveKind, isLive: Bool) {",
                                     in: recorder)
        let ownerCheck = try XCTUnwrap(save.range(of: "context.owner"), "write() checks the context's owner")
        let write = try XCTUnwrap(save.range(of: "backend.writeProgress("), "the write")
        XCTAssertLessThan(ownerCheck.lowerBound, write.lowerBound)
        XCTAssertEqual(O2Source.count("backend.writeProgress(", in: recorder), 1, "a second write path beside write()")
    }

    // MARK: Picker route (A9)

    func testTheProfilePickerIsReachedOnlyFromTheNotEnteredBranch() throws {
        var sites: [String] = []
        for (path, text) in try O2Source.all() where text.contains("ProfileSelectionView(") {
            // The view's own declaration and previews are not routes.
            let calls = O2Source.count("ProfileSelectionView(", in: text)
                - O2Source.count("struct ProfileSelectionView(", in: text)
            if calls > 0 && !path.hasSuffix("ProfileSelectionView.swift") { sites.append("\(path)×\(calls)") }
        }
        XCTAssertEqual(sites, ["ContentView.swift×1"], "a second route to the picker could switch profiles under a player")

        let content = try O2Source.text("ContentView.swift")
        let call = try XCTUnwrap(content.range(of: "ProfileSelectionView("))
        let windowStart: String.Index = content.index(call.lowerBound, offsetBy: -400, limitedBy: content.startIndex)
            ?? content.startIndex
        let before: Substring = content[windowStart..<call.lowerBound]
        XCTAssertTrue(before.contains("} else {"), "the picker is the not-entered branch")
        XCTAssertTrue(before.contains("selectAndEnter"), "the branch is the one entered only through selectAndEnter")
    }
}
