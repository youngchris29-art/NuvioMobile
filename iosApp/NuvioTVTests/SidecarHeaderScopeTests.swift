import XCTest
import NuvioAether
import SharedCore
@testable import NuvioTV

/// `SidecarHeaderScope`: which subtitle files may receive the stream's request headers (same origin
/// only), and its Aether wiring (declared sidecars, add-on files, the fresh and reload requests).
/// Evidence: `docs/research/aether-sidecar-headers-2026-12-14/engine-check.md`.
@MainActor
final class SidecarHeaderScopeTests: XCTestCase {
    private func u(_ s: String) -> URL { URL(string: s)! }

    // MARK: sameOrigin

    func testSameOriginTable() {
        let rows: [(stream: String, file: String, same: Bool, why: String)] = [
            ("http://a.example/film.mkv", "http://a.example/subs/en.srt", true, "same scheme, host, default port"),
            ("https://a.example/film.mkv", "https://a.example/en.srt?token=1#x", true, "query and fragment ignored"),
            ("http://a.example/film.mkv", "http://a.example:80/en.srt", true, "explicit default http port"),
            ("https://a.example:443/film.mkv", "https://a.example/en.srt", true, "explicit default https port"),
            ("http://a.example:8080/film.mkv", "http://a.example:8080/en.srt", true, "same explicit port"),
            ("HTTP://A.Example/film.mkv", "http://a.example/en.srt", true, "scheme and host case"),
            ("https://user:pw@a.example/film.mkv", "https://a.example/en.srt", true, "userinfo ignored"),
            ("https://a.example/film.mkv", "https://other@a.example/en.srt", true, "userinfo ignored on the file"),
            ("http://[::1]:8791/film.mkv", "http://[::1]:8791/en.srt", true, "IPv6 literal, same spelling"),
            ("http://127.0.0.1:8791/film.mkv", "http://127.0.0.1:8791/en.srt", true, "IPv4 literal"),
            ("http://a.example:8080/film.mkv", "http://a.example:8081/en.srt", false, "port differs"),
            ("http://a.example/film.mkv", "http://a.example:8080/en.srt", false, "default vs explicit other port"),
            ("https://a.example/film.mkv", "https://a.example:80/en.srt", false, "https default 443 vs 80"),
            ("http://a.example/film.mkv", "https://a.example/en.srt", false, "no http to https upgrade"),
            ("https://a.example/film.mkv", "http://a.example/en.srt", false, "no downgrade"),
            ("https://a.example/film.mkv", "https://b.example/en.srt", false, "host differs"),
            ("https://a.example/film.mkv", "https://sub.a.example/en.srt", false, "subdomain is another host"),
            ("https://sub.a.example/film.mkv", "https://a.example/en.srt", false, "parent domain is another host"),
            ("http://127.0.0.1:8791/film.mkv", "http://localhost:8791/en.srt", false, "two names for one machine"),
            ("http://[::1]:8791/film.mkv", "http://[0:0:0:0:0:0:0:1]:8791/en.srt", false, "IPv6 spellings not normalized"),
            ("https://a.example./film.mkv", "https://a.example/en.srt", false, "trailing dot not normalized"),
            ("file:///var/film.mkv", "file:///var/en.srt", false, "non-http stream"),
            ("https://a.example/film.mkv", "file:///var/en.srt", false, "non-http file"),
            ("ftp://a.example/film.mkv", "ftp://a.example/en.srt", false, "ftp never counts"),
            ("https://a.example/film.mkv", "/en.srt", false, "relative file, no scheme or host"),
            ("https:///film.mkv", "https:///en.srt", false, "missing host on both"),
        ]
        for row in rows {
            XCTAssertEqual(SidecarHeaderScope.sameOrigin(u(row.file), stream: u(row.stream)), row.same, row.why)
        }
    }

    func testSameOriginIsSymmetricOverTheTable() {
        let urls = ["http://a.example/x", "http://a.example:80/x", "https://a.example/x", "https://a.example:8443/x",
                    "http://b.example/x", "http://[::1]/x", "file:///x"].map(u)
        for x in urls {
            for y in urls {
                XCTAssertEqual(SidecarHeaderScope.sameOrigin(x, stream: y), SidecarHeaderScope.sameOrigin(y, stream: x),
                               "\(x) vs \(y)")
            }
        }
    }

    func testIdenticalIDNSpellingsAreSameOrigin() throws {
        let stream = try XCTUnwrap(URL(string: "https://xn--bcher-kva.example/film.mkv"))
        let file = try XCTUnwrap(URL(string: "https://xn--bcher-kva.example/en.srt"))
        XCTAssertTrue(SidecarHeaderScope.sameOrigin(file, stream: stream))
        XCTAssertFalse(SidecarHeaderScope.sameOrigin(u("https://bcher.example/en.srt"), stream: stream))
    }

    // MARK: isCredentialed

    func testIsCredentialedTable() {
        let rows: [([String: String], Bool)] = [
            ([:], false),
            (["Referer": "https://r.example/"], false),
            (["User-Agent": "x", "X-Plain": "1"], false),
            (["Authorization": "Bearer t"], true),
            (["authorization": "Bearer t"], true),
            (["COOKIE": "a=b"], true),
            (["Proxy-Authorization": "Basic x"], true),
            (["Referer": "r", "Cookie": "a=b"], true),
        ]
        for (headers, expected) in rows {
            XCTAssertEqual(SidecarHeaderScope.isCredentialed(headers), expected, "\(headers)")
        }
    }

    // MARK: aetherHeaders (every row)

    func testAetherHeadersTable() {
        let stream = u("https://media.example/film.mkv")
        let same = u("https://media.example/en.srt")
        let cross = u("https://subs.example/en.srt")
        XCTAssertNil(SidecarHeaderScope.aetherHeaders(file: same, stream: stream, credentialed: false),
                     "same origin: the engine forwards the stream's headers (unchanged)")
        XCTAssertEqual(SidecarHeaderScope.aetherHeaders(file: same, stream: stream, credentialed: true), [:],
                       "same origin, credentialed add-on: none (unchanged)")
        XCTAssertEqual(SidecarHeaderScope.aetherHeaders(file: cross, stream: stream, credentialed: false), [:],
                       "another origin: none")
        XCTAssertEqual(SidecarHeaderScope.aetherHeaders(file: cross, stream: stream, credentialed: true), [:],
                       "another origin, credentialed: none")
    }

    // MARK: Wiring: declared sidecars and add-on files

    func testDeclaredSidecarPlanScopesHeadersAndKeepsOrder() {
        let stream = u("https://media.example/film.mkv")
        let subs = [SubtitleFile(url: "https://subs.example/fr.srt", language: "fre", name: "French"),
                    SubtitleFile(url: "http://[::1", language: "eng", name: nil),
                    SubtitleFile(url: "https://media.example/en.srt", language: "eng", name: nil),
                    SubtitleFile(url: "http://media.example/de.srt", language: "ger", name: "German")]
        let externals = AetherDeclaredSidecarPlan.externals(subs, stream: stream)
        XCTAssertEqual(externals.map(\.url.absoluteString),
                       ["https://subs.example/fr.srt", "https://media.example/en.srt", "http://media.example/de.srt"],
                       "invalid URL dropped, order kept")
        XCTAssertEqual(externals[0].httpHeaders, [:], "another host")
        XCTAssertNil(externals[1].httpHeaders, "same origin keeps nil")
        XCTAssertEqual(externals[2].httpHeaders, [:], "http on an https stream's host")
        XCTAssertEqual(externals.map(\.name), ["French", "eng", "German"], "name falls back to the language")
        XCTAssertEqual(externals.map(\.language), ["fre", "eng", "ger"])
    }

    private func addon(_ url: String) -> AddonSubtitle {
        AddonSubtitle(id: "os-\(url.hashValue)", url: url, language: "eng", display: "English",
                      addonName: "OpenSubtitles", isSelected: false)
    }

    func testAddonPlanScopesHeaders() {
        let stream = u("https://media.example/film.mkv")
        let same = addon("https://media.example/a.srt"), cross = addon("https://subs.example/b.srt")
        XCTAssertNil(AetherAddonSubtitlePlan.external(same, stream: stream, credentialed: false)?.httpHeaders)
        XCTAssertEqual(AetherAddonSubtitlePlan.external(same, stream: stream, credentialed: true)?.httpHeaders, [:])
        XCTAssertEqual(AetherAddonSubtitlePlan.external(cross, stream: stream, credentialed: false)?.httpHeaders, [:])
        XCTAssertEqual(AetherAddonSubtitlePlan.external(cross, stream: stream, credentialed: true)?.httpHeaders, [:])
        XCTAssertNil(AetherAddonSubtitlePlan.external(addon("http://[::1"), stream: stream, credentialed: false))
    }

    // MARK: Request flows keep the stored headers

    func testFreshAndReloadRequestsKeepEveryFilesHeaders() {
        let stream = u("https://media.example/film.mkv")
        var base = AetherLoadRequest(url: stream, headers: ["X-Emby-Token": "abcd1234"])
        base.externalSubtitles = AetherDeclaredSidecarPlan.externals(
            [SubtitleFile(url: "https://media.example/same.srt", language: "eng", name: nil),
             SubtitleFile(url: "https://subs.example/cross.srt", language: "eng", name: nil)], stream: stream)
        let added = [AetherAddonSubtitlePlan.external(addon("https://media.example/addon-same.srt"), stream: stream, credentialed: false)!,
                     AetherAddonSubtitlePlan.external(addon("https://media.example/addon-cred.srt"), stream: stream, credentialed: true)!,
                     AetherAddonSubtitlePlan.external(addon("https://subs.example/addon-cross.srt"), stream: stream, credentialed: false)!]
        let expected: [String: [String: String]?] = [
            "https://media.example/same.srt": nil, "https://subs.example/cross.srt": [:],
            "https://media.example/addon-same.srt": nil, "https://media.example/addon-cred.srt": [:],
            "https://subs.example/addon-cross.srt": [:],
        ]
        let fresh = AetherLoadRequestFlow.fresh(
            base: base, inputs: AetherDiskCacheInputs(choice: .off, aetherOn: true, freeBytes: nil))
        let reloaded = AetherLoadRequestFlow.reload(from: fresh, startSec: 600, activeAudioID: nil, activeSubtitleID: nil,
                                                    subtitleDecided: false, addedSubtitles: added)
        let replayed = AetherReloadRequestPlan.request(from: reloaded, startSec: 0, activeAudioID: nil,
                                                       activeSubtitleID: nil, subtitleDecided: true, addedSubtitles: added)
        XCTAssertEqual(fresh.externalSubtitles.count, 2)
        for r in [reloaded, replayed] {
            XCTAssertEqual(r.externalSubtitles.count, 5, "declared then added, no duplicates")
            for e in r.externalSubtitles {
                XCTAssertEqual(e.httpHeaders, expected[e.url.absoluteString] ?? ["missing": "row"], e.url.absoluteString)
            }
        }
        for e in fresh.externalSubtitles {
            XCTAssertEqual(e.httpHeaders, expected[e.url.absoluteString] ?? ["missing": "row"], e.url.absoluteString)
        }
    }

    /// Wiring: the app builds `AetherExternalSubtitle` only in the two plans above, and the controller's
    /// load request takes the declared list from `AetherDeclaredSidecarPlan`.
    func testEverySidecarIsBuiltThroughTheRule() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("NuvioTV")
        let walker = try XCTUnwrap(FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil))
        var builders: [String] = []
        var controller = ""
        for case let file as URL in walker where file.pathExtension == "swift" {
            let source = try String(contentsOf: file, encoding: .utf8)
            if source.contains("AetherExternalSubtitle(") { builders.append(file.lastPathComponent) }
            if file.lastPathComponent == "AetherTVPlayerViewController.swift" { controller = source }
        }
        XCTAssertEqual(builders, ["AetherControllerRules.swift"])
        XCTAssertTrue(controller.contains(
            "r.externalSubtitles = AetherDeclaredSidecarPlan.externals(context.externalSubtitles, stream: context.url)"))
        let rules = try String(contentsOf: root.appendingPathComponent("Screens/Aether/AetherControllerRules.swift"),
                               encoding: .utf8)
        XCTAssertEqual(rules.components(separatedBy: "AetherExternalSubtitle(").count - 1, 2)
        XCTAssertEqual(rules.components(separatedBy: "SidecarHeaderScope.aetherHeaders(").count - 1, 2)
    }
}
