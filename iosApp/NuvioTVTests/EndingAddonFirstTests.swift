import XCTest
import SharedCore
@testable import NuvioTV

/// Up Next's first pick asks the add-on that supplied the ending episode first: order only, and
/// only with Prefer Binge Group on. Picks are read from the hand-off a jump makes at once.
@MainActor
final class EndingAddonFirstTests: XCTestCase {

    private final class Recorder {
        var callback: ((StreamsUiState) -> Void)?
        var played: [PlaybackContext] = []
    }

    private var engines: [NextEpisodeEngine] = []
    private var restore: (() -> Void)?

    override func setUp() async throws {
        let repo = PlayerSettingsRepository.shared
        repo.ensureLoaded()
        let before = try XCTUnwrap(repo.uiState.value_ as? PlayerSettingsUiState)
        let ranking = StreamAutoPlayPlatform.shared.firstStreamRanking
        restore = {
            repo.setStreamAutoPlayPreferBingeGroup(enabled: before.streamAutoPlayPreferBingeGroup)
            repo.setStreamAutoPlayMode(mode: before.streamAutoPlayMode)
            repo.setStreamAutoPlaySource(source: before.streamAutoPlaySource)
            repo.setStreamAutoPlayRegex(regex: before.streamAutoPlayRegex)
            repo.setStreamAutoPlaySelectedAddons(addons: before.streamAutoPlaySelectedAddons)
            repo.setStreamAutoPlaySelectedPlugins(plugins: before.streamAutoPlaySelectedPlugins)
            repo.setStreamAutoPlayNextEpisodeEnabled(enabled: before.streamAutoPlayNextEpisodeEnabled)
            repo.setStreamAutoPlayNextEpisodeFallbackEnabled(enabled: before.streamAutoPlayNextEpisodeFallbackEnabled)
            repo.setStreamAutoPlayCachedOnly(enabled: before.streamAutoPlayCachedOnly)
            StreamAutoPlayPlatform.shared.firstStreamRanking = ranking
        }
        // The tvOS default: Manual with Prefer Binge Group on (first stream in list order).
        configure()
    }

    override func tearDown() async throws {
        engines.forEach { $0.stop() }
        engines = []
        restore?()
        restore = nil
    }

    // MARK: - Fixtures

    private func configure(mode: StreamAutoPlayMode = .manual, source: StreamAutoPlaySource = .allSources,
                           regex: String = "", selectedAddons: Set<String> = []) {
        let repo = PlayerSettingsRepository.shared
        repo.setStreamAutoPlayPreferBingeGroup(enabled: true)
        repo.setStreamAutoPlayMode(mode: mode)
        repo.setStreamAutoPlaySource(source: source)
        repo.setStreamAutoPlayRegex(regex: regex)
        repo.setStreamAutoPlaySelectedAddons(addons: selectedAddons)
        repo.setStreamAutoPlaySelectedPlugins(plugins: [])
        repo.setStreamAutoPlayNextEpisodeEnabled(enabled: true)
        repo.setStreamAutoPlayNextEpisodeFallbackEnabled(enabled: true)
        repo.setStreamAutoPlayCachedOnly(enabled: false)
    }

    private func stream(_ id: String, _ addonName: String, name: String = "1080p", group: String? = nil,
                        filename: String? = nil, infoHash: String? = nil, url: String? = nil,
                        externalUrl: String? = nil) -> StreamItem {
        StreamItem(
            name: name, title: nil, description: nil,
            url: externalUrl == nil ? (url ?? Self.url(id)) : nil,
            infoHash: infoHash, fileIdx: nil, externalUrl: externalUrl, ytId: nil, sources: [], sourceName: nil,
            addonName: addonName, addonId: id, addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: group, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: filename, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false
        )
    }

    private static func url(_ id: String) -> String { "https://cdn.example.com/ending-first/\(id).mkv" }

    private func addon(_ id: String, _ name: String, _ streams: [StreamItem] = [],
                       loading: Bool = false) -> AddonStreamGroup {
        AddonStreamGroup(addonName: name, addonId: id, streams: streams, isLoading: loading, error: nil,
                         cachedOnlyHiddenCount: 0, interrupted: false)
    }

    /// A group with one playable stream.
    private func one(_ id: String, _ name: String, stream label: String = "1080p",
                     group: String? = nil) -> AddonStreamGroup {
        addon(id, name, [stream(id, name, name: label, group: group)])
    }

    private var alpha: AddonStreamGroup { one("addon:a", "Alpha") }
    private var bravo: AddonStreamGroup { one("addon:b", "Bravo") }
    private var charlie: AddonStreamGroup { one("addon:c", "Charlie") }

    /// Jumps to the next episode, delivers `groups` once, and returns the URL handed to the player.
    private func pick(_ groups: [AddonStreamGroup], ending: String? = "addon:a", bingeGroup: String? = nil,
                      listed: StreamItem? = nil, loading: Bool = false,
                      installed: Set<String> = ["addon:a", "addon:b", "addon:c"]) throws -> String? {
        let recorder = Recorder()
        var hooks = NextEpisodeEngine.Hooks(loadStreams: { _, _, _, _ in },
                                            networkSatisfied: { true },
                                            clearStreams: {},
                                            watchStreams: { recorder.callback = $0; return nil })
        hooks.rememberFailedLink = { _, _, _, _ in }
        hooks.furtherSources = { _ in 3 }
        hooks.prefetchSubtitles = { _, _ in }
        let context = NextEpisodeRequestFixtures.context(providerAddonId: ending, bingeGroup: bingeGroup,
                                                         listedStream: listed)
        let engine = NextEpisodeEngine(context: context, onPlayNext: { recorder.played.append($0) }, hooks: hooks)
        engines.append(engine)
        engine.configureForTesting(nextVideo: NextEpisodeRequestFixtures.episode(1, 2),
                                   trigger: NextEpisodeRequestFixtures.trigger)
        let settings = try XCTUnwrap(PlayerSettingsRepository.shared.uiState.value_ as? PlayerSettingsUiState)
        engine.configureSettingsForTesting(settings)
        engine.jumpForTesting(to: NextEpisodeRequestFixtures.episode(1, 2))
        let callback = try XCTUnwrap(recorder.callback, "the search did not subscribe")
        callback(StreamsUiState(
            requestToken: "t", groups: groups, activeAddonIds: [], installedAddonIds: installed, selectedFilter: nil,
            isAnyLoading: loading, emptyStateReason: nil, autoPlayStream: nil, autoPlayCandidates: [],
            isDirectAutoPlayFlow: false, showDirectAutoPlayOverlay: false, overlayMessage: nil))
        return recorder.played.first?.url.absoluteString
    }

    // MARK: - A1 to A9

    func testFinishedSearchPicksTheEndingAddonOverEarlierOnes() throws {
        XCTAssertEqual(try pick([bravo, charlie, alpha]), Self.url("addon:a"))
    }

    /// A third add-on is still loading, so only the binge-group pick can act.
    func testLoadingSearchPicksTheEndingAddonsSameGroupStream() throws {
        let groups = [one("addon:b", "Bravo", group: "g"), one("addon:a", "Alpha", group: "g"),
                      addon("addon:c", "Charlie", loading: true)]
        XCTAssertEqual(try pick(groups, bingeGroup: "g", loading: true), Self.url("addon:a"))
    }

    func testEveryEndingAddonGroupMovesToTheFrontAndBothHalvesKeepTheirOrder() {
        func order(_ groups: [AddonStreamGroup]) -> [String] {
            NextEpisodeEngine.endingAddonFirst(groups, endingAddonId: "addon:a", preferBingeGroup: true)
                .map { $0.addonName }
        }
        XCTAssertEqual(order([bravo, charlie, alpha, addon("addon:d", "Delta")]),
                       ["Alpha", "Bravo", "Charlie", "Delta"])
        XCTAssertEqual(order([bravo, addon("addon:a", "Alpha 1"), charlie, addon("addon:a", "Alpha 2"),
                              addon("addon:d", "Delta")]),
                       ["Alpha 1", "Alpha 2", "Bravo", "Charlie", "Delta"])
    }

    func testOrderIsUnchangedWithoutAUsableEndingAddon() {
        func assertUnchanged(_ groups: [AddonStreamGroup], _ id: String?, prefer: Bool = true,
                             _ message: String, line: UInt = #line) {
            let result = NextEpisodeEngine.endingAddonFirst(groups, endingAddonId: id, preferBingeGroup: prefer)
            XCTAssertEqual(result.map { $0.addonName }, groups.map { $0.addonName }, message, line: line)
        }
        let groups = [bravo, alpha, charlie]
        assertUnchanged(groups, "addon:a", prefer: false, "setting off")
        assertUnchanged(groups, nil, "no id")
        assertUnchanged([bravo, addon("", "Nameless"), charlie], "", "empty id")
        assertUnchanged(groups, "addon:gone", "unknown id")
        assertUnchanged(groups, "cloud:realdebrid", "cloud library")
        assertUnchanged([bravo, addon("embedded", "Embedded"), charlie], "addon:a", "originating id, embedded group")
    }

    /// The exact-file and same-torrent matches ignore the add-on filter, and Alpha wins their ties.
    func testEndingAddonWinsFilenameAndInfoHashTiesEvenOutsideTheAddonFilter() throws {
        configure(mode: .firstStream, selectedAddons: ["Bravo"])
        let playedName = "Show.S01E01.1080p.WEB.mkv"
        let nextName = "Show.S01E02.1080p.WEB.mkv"
        let hash = "0123456789abcdef0123456789abcdef01234567"
        let cases: [(label: String, listed: StreamItem, filename: String?, hash: String?)] = [
            ("filename", stream("addon:a", "Alpha", group: "g", filename: playedName), nextName, nil),
            ("info hash", stream("addon:a", "Alpha", group: "g", infoHash: hash), nil, hash),
        ]
        for test in cases {
            func match(_ id: String, _ name: String) -> AddonStreamGroup {
                addon(id, name, [stream(id, name, group: "g", filename: test.filename, infoHash: test.hash)])
            }
            for loading in [true, false] {
                var groups = [match("addon:b", "Bravo"), match("addon:a", "Alpha")]
                if loading { groups.append(addon("addon:c", "Charlie", loading: true)) }
                XCTAssertEqual(try pick(groups, bingeGroup: "g", listed: test.listed, loading: loading),
                               Self.url("addon:a"), "\(test.label), loading: \(loading)")
            }
        }
    }

    /// Nothing matches the regex and no binge group is known, so the file name alone decides.
    func testEndingAddonWinsTheFilenameOnlyRescue() throws {
        configure(mode: .regexMatch, regex: "matches-nothing")
        let listed = stream("addon:a", "Alpha", filename: "Show.S01E01.1080p.WEB.mkv")
        func match(_ id: String, _ name: String) -> AddonStreamGroup {
            addon(id, name, [stream(id, name, filename: "Show.S01E02.1080p.WEB.mkv")])
        }
        XCTAssertEqual(try pick([match("addon:b", "Bravo"), match("addon:a", "Alpha")], listed: listed),
                       Self.url("addon:a"))
    }

    func testAnEndingAddonOutsideTheFiltersIsNotPickedByThePlainRungs() throws {
        // Name filter, on the finished and the loading (binge group) pick.
        configure(mode: .firstStream, selectedAddons: ["Bravo"])
        XCTAssertEqual(try pick([bravo, alpha]), Self.url("addon:b"), "name filter")
        let loadingGroups = [one("addon:b", "Bravo", group: "g"), one("addon:a", "Alpha", group: "g"),
                             addon("addon:c", "Charlie", loading: true)]
        XCTAssertEqual(try pick(loadingGroups, bingeGroup: "g", loading: true), Self.url("addon:b"),
                       "name filter, binge group")
        // A plugin that shares an installed add-on's name is filtered by that name.
        XCTAssertEqual(try pick([bravo, one("plugin:x", "Alpha"), addon("addon:a", "Alpha")], ending: "plugin:x"),
                       Self.url("addon:b"), "plugin with an add-on's name")
        // Source filter: the ending episode came from a plugin and only add-ons may be picked.
        configure(mode: .firstStream, source: .installedAddonsOnly)
        XCTAssertEqual(try pick([bravo, one("plugin:x", "Plugin")], ending: "plugin:x"),
                       Self.url("addon:b"), "source filter")
    }

    func testBestQualityBreaksATieForTheEndingAddonButStillRanksFirst() throws {
        StreamAutoPlayPlatform.shared.firstStreamRanking = .bestQuality
        configure(mode: .firstStream)
        XCTAssertEqual(try pick([bravo, alpha]), Self.url("addon:a"), "equal quality")
        XCTAssertEqual(try pick([one("addon:b", "Bravo", stream: "2160p"), alpha]), Self.url("addon:b"),
                       "the better stream still wins")
    }

    func testRegexPicksTheEndingAddonOnlyWhenItsStreamCanPlay() throws {
        configure(mode: .regexMatch, regex: "1080p")
        XCTAssertEqual(try pick([bravo, alpha]), Self.url("addon:a"), "both match")
        let notReady = addon("addon:a", "Alpha",
                             [stream("addon:a", "Alpha", externalUrl: "https://example.com/open")])
        XCTAssertEqual(try pick([bravo, notReady]), Self.url("addon:b"), "nothing playable from the ending add-on")
    }

    func testEndingAddonGoesAheadOfADirectDebridGroupListedFirst() throws {
        let debrid = one("debrid:torbox", "TorBox")
        XCTAssertEqual(try pick([debrid, alpha]), Self.url("addon:a"))
    }
}
