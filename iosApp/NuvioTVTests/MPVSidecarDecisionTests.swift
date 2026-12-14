import XCTest
@testable import NuvioTV

/// mpv subtitle files and the stream's headers (spec `docs/research/mpv-sidecar-headers-2026-12-14/spec.md`):
/// the route table (§1), the downloader's checks and redirect policy (§2, §6), the side-load queue's
/// phases, generations and close (§3), the main-side ledger (§4) and the playback marker (design r3).
final class MPVSidecarDecisionTests: XCTestCase {
    private typealias Job = MPVSubtitleSideLoadQueue.Job
    private let stream = URL(string: "https://media.example/films/film.mkv")!

    // MARK: Route

    func testRouteTable() {
        let benign = ["Referer": "http://ref.invalid/"]
        let token = ["X-Emby-Token": "fake-emby", "X-Api-Key": "fake-key"]
        let credentialed = ["Authorization": "Bearer fake", "X-Emby-Token": "fake-emby"]
        let u: (String) -> URL = { URL(string: $0)! }
        let rows: [(headers: [String: String], source: String, route: MPVSidecarRoute, why: String)] = [
            ([:], "https://subs.example/en.srt", .core, "header-free stream: in-core, unchanged"),
            ([:], "ftp://subs.example/en.srt", .core, "header-free: any scheme as today"),
            ([:], "rel/en.srt", .core, "header-free: relative as today"),
            ([:], "https://media.example/en.srt", .core, "header-free same origin"),
            (token, "https://media.example/subs/en.srt", .download(u("https://media.example/subs/en.srt"), sendStreamHeaders: true), "same origin, M2: app fetch with headers"),
            (benign, "https://media.example:443/en.srt", .download(u("https://media.example:443/en.srt"), sendStreamHeaders: true), "explicit default port"),
            (credentialed, "https://media.example/en.srt", .download(u("https://media.example/en.srt"), sendStreamHeaders: false), "M1: credentialed same origin, no headers"),
            (token, "https://subs.example/en.srt", .download(u("https://subs.example/en.srt"), sendStreamHeaders: false), "other host: the fix"),
            (token, "https://media.example:8443/en.srt", .download(u("https://media.example:8443/en.srt"), sendStreamHeaders: false), "other port"),
            (token, "http://media.example/en.srt", .download(u("http://media.example/en.srt"), sendStreamHeaders: false), "scheme differs (no upgrade or downgrade)"),
            (token, "https://sub.media.example/en.srt", .download(u("https://sub.media.example/en.srt"), sendStreamHeaders: false), "subdomain"),
            (token, "https://user:pw@media.example/en.srt", .download(u("https://user:pw@media.example/en.srt"), sendStreamHeaders: true), "userinfo ignored by the origin rule"),
            (token, "https://media.example./en.srt", .download(u("https://media.example./en.srt"), sendStreamHeaders: false), "trailing dot is another spelling"),
            (token, "/var/mobile/tmp/en.srt", .core, "absolute path: no network"),
            (token, "file:///var/tmp/en.srt", .core, "file URL, no host"),
            (token, "file://localhost/var/tmp/en.srt", .core, "file URL, localhost"),
            (token, "FILE:///var/tmp/en.srt", .core, "file scheme case"),
            (token, "file://evil.example/en.srt", .refuse, "file URL with a remote host"),
            (token, "rel/en.srt", .refuse, "relative path"),
            (token, "ftp://subs.example/en.srt", .refuse, "ftp (M3)"),
            (token, "data:text/plain,hi", .refuse, "data (M3)"),
            (token, "dav://subs.example/en.srt", .refuse, "dav (M3)"),
            (token, "https:///en.srt", .refuse, "no host"),
            (token, "http://exa mple/en.srt", .refuse, "unparsable"),
            (token, "", .refuse, "empty"),
        ]
        for row in rows {
            XCTAssertEqual(MPVSidecarRoute.route(source: row.source, stream: stream, headers: row.headers), row.route, row.why)
        }
    }

    func testEachCredentialNameInAnyCaseTurnsSameOriginHeadersOff() {
        for name in ["Authorization", "authorization", "COOKIE", "Proxy-Authorization", "proxy-AUTHORIZATION"] {
            XCTAssertEqual(MPVSidecarRoute.route(source: "https://media.example/en.srt", stream: stream,
                                                 headers: [name: "x", "X-Emby-Token": "fake"]),
                           .download(URL(string: "https://media.example/en.srt")!, sendStreamHeaders: false), name)
        }
    }

    /// The invariant, over a grid: with stream headers, no http(s) source ever goes in-core, and the
    /// headers are sent only to the stream's exact origin.
    func testNoHeaderBearingNetworkSourceGoesInCoreAndHeadersStayOnOrigin() {
        let streams = ["https://media.example/f.mkv", "http://127.0.0.1:8791/f.mkv", "http://[::1]:8791/f.mkv"].map { URL(string: $0)! }
        let sources = ["https://media.example/a.srt", "http://media.example/a.srt", "http://127.0.0.1:8791/a.srt",
                       "http://127.0.0.1:8792/a.srt", "http://localhost:8791/a.srt", "http://[::1]:8791/a.srt",
                       "https://other.example/a.srt", "HTTP://MEDIA.EXAMPLE/a.srt"]
        let headerSets: [[String: String]] = [["X-Emby-Token": "f"], ["Referer": "r"], ["Cookie": "c"]]
        for s in streams {
            for src in sources {
                for h in headerSets {
                    switch MPVSidecarRoute.route(source: src, stream: s, headers: h) {
                    case .core, .refuse:
                        XCTFail("\(src) on \(s) with \(h.keys) did not take the download route")
                    case .download(let url, let send):
                        if send {
                            XCTAssertTrue(SidecarHeaderScope.sameOrigin(url, stream: s), "\(src) on \(s)")
                            XCTAssertFalse(SidecarHeaderScope.isCredentialed(h))
                        }
                    }
                }
            }
        }
    }

    // MARK: Fetch checks

    func testResponseStatusTable() {
        for (status, ok) in [(100, false), (199, false), (200, true), (204, true), (206, true), (299, true),
                             (300, false), (301, false), (304, false), (401, false), (404, false), (500, false)] {
            XCTAssertEqual(MPVSidecarFetchCheck.response(status: status, expectedLength: -1) == nil, ok, "status \(status)")
            XCTAssertEqual(MPVSidecarFetchCheck.completion(status: status, received: 10, transportError: false, onDisk: 0) == nil,
                           ok, "completion status \(status)")
        }
    }

    func testSizeAndBudget() {
        let cap = MPVSidecarFetchCheck.maxBytes
        XCTAssertNil(MPVSidecarFetchCheck.response(status: 200, expectedLength: -1), "unknown length")
        XCTAssertNil(MPVSidecarFetchCheck.response(status: 200, expectedLength: 0))
        XCTAssertNil(MPVSidecarFetchCheck.response(status: 200, expectedLength: cap))
        XCTAssertEqual(MPVSidecarFetchCheck.response(status: 200, expectedLength: cap + 1), .tooLarge)
        XCTAssertNil(MPVSidecarFetchCheck.body(received: cap))
        XCTAssertEqual(MPVSidecarFetchCheck.body(received: cap + 1), .tooLarge)
        XCTAssertEqual(MPVSidecarFetchCheck.completion(status: 200, received: 0, transportError: false, onDisk: 0), .empty)
        XCTAssertEqual(MPVSidecarFetchCheck.completion(status: 200, received: 5, transportError: true, onDisk: 0), .transport)
        XCTAssertEqual(MPVSidecarFetchCheck.completion(status: nil, received: 5, transportError: false, onDisk: 0), .status)
        XCTAssertEqual(MPVSidecarFetchCheck.completion(status: 200, received: cap + 1, transportError: false, onDisk: 0), .tooLarge)
        let budget = MPVSidecarFetchCheck.budgetBytes
        XCTAssertNil(MPVSidecarFetchCheck.completion(status: 200, received: 10, transportError: false, onDisk: budget - 10))
        XCTAssertEqual(MPVSidecarFetchCheck.completion(status: 200, received: 11, transportError: false, onDisk: budget - 10), .budget)
    }

    func testBodyCountsEveryoneElsesBytesAgainstTheBudget() {
        let budget = MPVSidecarFetchCheck.budgetBytes
        XCTAssertGreaterThanOrEqual(MPVSidecarFetchCheck.maxBytes, 64 * 1024 * 1024, "bitmap subtitles fit (code r1 P2 #2)")
        XCTAssertNil(MPVSidecarFetchCheck.body(received: 10, othersOnDisk: budget - 10))
        XCTAssertEqual(MPVSidecarFetchCheck.body(received: 11, othersOnDisk: budget - 10), .budget)
        XCTAssertEqual(MPVSidecarFetchCheck.body(received: MPVSidecarFetchCheck.maxBytes + 1, othersOnDisk: 0), .tooLarge)
    }

    /// Every input of the challenge decision, crossed: answered only for a Basic/Digest, non-proxy
    /// challenge whose protection space AND request are the subtitle URL's own origin, first try, with
    /// a user in the URL (code r1 P2 #1, r2 P2 #1).
    /// Code r4 P2 #2: a pair is judged at commit by the budget only, never by the per-file cap.
    func testCommitChecksOnlyTheBudget() {
        let cap = MPVSidecarFetchCheck.maxBytes, budget = MPVSidecarFetchCheck.budgetBytes
        XCTAssertNil(MPVSidecarFetchCheck.commit(total: cap + 4096, othersOnDisk: 0), "a full-size .sub plus its .idx")
        XCTAssertNil(MPVSidecarFetchCheck.commit(total: 10, othersOnDisk: budget - 10))
        XCTAssertEqual(MPVSidecarFetchCheck.commit(total: 11, othersOnDisk: budget - 10), .budget)
    }

    func testChallengeDecisionIsExhaustive() {
        let u: (String) -> URL = { URL(string: $0)! }
        let remotes = [u("https://user:pw@s.example/a.srt"), u("https://s.example/a.srt"), u("https://:pw@s.example/a.srt")]
        let challengers = [u("https://s.example/b.srt"), u("https://cdn.example/a.srt"), u("http://s.example/a.srt"),
                           u("https://s.example:8443/a.srt")]
        let hosts: [(String, Int, String?)] = [("s.example", 443, "https"), ("S.EXAMPLE", 443, "https"),
                                               ("proxy.example", 443, "https"), ("s.example", 8080, "https"),
                                               ("s.example", 443, "http"), ("s.example", 443, nil), ("s.example", 443, "ftp")]
        let methods = [NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest,
                       NSURLAuthenticationMethodNTLM, NSURLAuthenticationMethodClientCertificate,
                       NSURLAuthenticationMethodDefault]
        var answered = 0
        for remote in remotes {
            for challenger in challengers {
                for (host, port, scheme) in hosts {
                    for proxy in [false, true] {
                        for method in methods {
                            for failures in [0, 1, 2] {
                                let space = MPVSidecarFetchCheck.ChallengeSpace(host: host, port: port, scheme: scheme,
                                                                                isProxy: proxy, method: method)
                                let got = MPVSidecarFetchCheck.answersChallenge(space, challenger: challenger, remote: remote,
                                                                                previousFailures: failures)
                                let expected = remote.user == "user" && challenger.host == "s.example" && challenger.port == nil
                                    && challenger.scheme == "https" && host.lowercased() == "s.example" && port == 443
                                    && scheme == "https" && !proxy && failures == 0
                                    && (method == NSURLAuthenticationMethodHTTPBasic || method == NSURLAuthenticationMethodHTTPDigest)
                                XCTAssertEqual(got, expected, "\(remote) \(challenger) \(host):\(port) \(String(describing: scheme)) proxy=\(proxy) \(method) f=\(failures)")
                                if got { answered += 1 }
                            }
                        }
                    }
                }
            }
        }
        XCTAssertEqual(answered, 4, "Basic/Digest x two spellings of the host")
        XCTAssertFalse(MPVSidecarFetchCheck.answersChallenge(
            .init(host: "proxy.example", port: 3128, scheme: "http", isProxy: true, method: NSURLAuthenticationMethodHTTPBasic),
            challenger: u("http://s.example/a.srt"), remote: u("http://user:pw@s.example/a.srt"), previousFailures: 0),
            "a proxy's challenge never gets the subtitle server's credentials")
        XCTAssertTrue(MPVSidecarFetchCheck.answersChallenge(
            .init(host: "127.0.0.1", port: 8792, scheme: "http", isProxy: false, method: NSURLAuthenticationMethodHTTPBasic),
            challenger: u("http://127.0.0.1:8792/a.srt"), remote: u("http://user:pw@127.0.0.1:8792/a.srt"), previousFailures: 0))
    }

    func testVobSubCompanionTable() {
        let u: (String) -> URL = { URL(string: $0)! }
        let rows: [(String, String?)] = [
            ("https://s.example/m/movie.idx", "https://s.example/m/movie.sub"),
            ("https://s.example/m/movie.IDX?t=1", "https://s.example/m/movie.SUB?t=1"),
            ("https://user:pw@s.example/movie.idx", "https://user:pw@s.example/movie.sub"),
            ("https://s.example/m/my%20movie.idx", "https://s.example/m/my%20movie.sub"),
            ("https://s.example/m/movie.srt", nil), ("https://s.example/m/movie.sub", nil),
            ("https://s.example/idx", nil), ("https://s.example/m/movie.idx2", nil),
        ]
        for (remote, companion) in rows {
            XCTAssertEqual(MPVSidecarFetchCheck.companion(for: u(remote))?.absoluteString, companion, remote)
        }
        XCTAssertEqual(MPVSidecarFetchCheck.companionLocalPath(for: "/tmp/d/0-3.idx"), "/tmp/d/0-3.sub")
        XCTAssertNil(MPVSidecarFetchCheck.companionLocalPath(for: "/tmp/d/0-3.srt"))
        XCTAssertEqual(MPVSidecarFetchCheck.localName(generation: 0, serial: 3, remote: u("https://s.example/movie.idx")), "0-3.idx")
    }

    /// Code r2 P2 #3: every running download counts against the limit; a wanted file without room
    /// stops running downloads that are no longer wanted, newest first.
    func testFetchPlanTable() {
        typealias P = MPVSidecarFetchCheck.FetchPlan
        let rows: [(wanted: [String], running: [String], done: Set<String>, plan: P, why: String)] = [
            (["a", "b", "c"], [], [], P(start: ["a", "b", "c"], cancel: []), "empty: start the three"),
            (["a", "b", "c"], ["a"], [], P(start: ["b", "c"], cancel: []), "one running"),
            (["a", "b", "c"], ["a"], ["b"], P(start: ["c"], cancel: []), "done ones wait, not refetched"),
            (["a", "b", "c"], ["a", "b", "c"], [], P(start: [], cancel: []), "full and all wanted"),
            (["p", "a", "b"], ["a", "b", "c"], [], P(start: ["p"], cancel: ["c"]), "a higher rank displaces the newest unwanted"),
            (["p", "q", "a"], ["a", "b", "c"], [], P(start: ["p", "q"], cancel: ["c", "b"]), "two displaced, newest first"),
            (["p", "q", "r"], ["x", "y", "z"], [], P(start: ["p", "q", "r"], cancel: ["z", "y", "x"]), "all displaced"),
            (["p"], ["x", "y", "z"], [], P(start: ["p"], cancel: ["z"]), "only as many as needed"),
            (["a", "b"], ["x", "y"], ["a"], P(start: ["b"], cancel: []), "room for one: no cancel"),
            (["p", "a"], ["a", "x", "y"], ["p"], P(start: [], cancel: []), "wanted one is done: nothing to start"),
            ([], ["x", "y", "z"], [], P(start: [], cancel: []), "nothing wanted: running ones finish"),
            (["a"], ["x", "y", "z", "w"], [], P(start: ["a"], cancel: ["w", "z"]), "over the limit already"),
        ]
        for row in rows {
            let plan = MPVSidecarFetchCheck.fetchPlan(wanted: row.wanted, running: row.running, done: row.done, limit: 3)
            XCTAssertEqual(plan, row.plan, row.why)
            XCTAssertLessThanOrEqual(row.running.count - plan.cancel.count + plan.start.count, max(3, row.running.count - plan.cancel.count),
                                     "\(row.why): never above the limit by starting")
            XCTAssertTrue(Set(plan.cancel).isDisjoint(with: row.wanted), "\(row.why): a wanted download is never stopped")
        }
    }

    /// Code r3 P2 #2: the largest accepted file fits the transfer deadline on a slow link; a stall
    /// ends far sooner.
    func testTimeoutsFitTheLargestFileOnASlowLink() {
        let needed = Double(MPVSidecarFetchCheck.maxBytes) / Double(MPVSidecarFetchCheck.slowestSupportedBytesPerSec)
        XCTAssertGreaterThanOrEqual(MPVSidecarFetchCheck.resourceTimeoutSec, needed)
        XCTAssertLessThan(MPVSidecarFetchCheck.stallTimeoutSec, 60)
        XCTAssertGreaterThanOrEqual(MPVSidecarFetchCheck.firstByteTimeoutSec, 60, "on-demand extraction (25 s and more)")
        XCTAssertGreaterThan(MPVSidecarFetchCheck.requestTimeoutSec, MPVSidecarFetchCheck.firstByteTimeoutSec,
                             "URLSession's own timeout never fires before the watchdog")
    }

    /// Code r5 P2 #2: one decision for both waits.
    func testTimedOutTable() {
        let rows: [(TimeInterval?, TimeInterval, Bool, String)] = [
            (nil, 10, false, "waiting for the first byte, under the first-byte limit"),
            (nil, 30, false, "extraction at 30 s is still waited for"),
            (nil, 90, false, "at the limit"),
            (nil, 90.5, true, "past the first-byte limit"),
            (20, 30, false, "bytes flowing, 10 s since the last"),
            (20, 35, false, "at the stall limit"),
            (20, 35.5, true, "stalled after the first byte"),
            (400, 410, false, "a long transfer that keeps progressing"),
        ]
        for (lastByte, now, expected, why) in rows {
            XCTAssertEqual(MPVSidecarFetchCheck.timedOut(startedAt: 0, lastByteAt: lastByte, now: now), expected, why)
        }
    }

    /// Code r6 P2 #1: a download's cookies go back only to the exact origin that set them.
    func testCookieJarTable() {
        let u: (String) -> URL = { URL(string: $0)! }
        var jar = MPVSidecarFetchCheck.CookieJar()
        jar.store([("hop", "fake-hop", false), ("b", "2", false)], from: u("https://s.example/a.srt"))
        let rows: [(String, String?, String)] = [
            ("https://s.example/next.srt", "b=2; hop=fake-hop", "same origin, any path, sorted"),
            ("https://S.EXAMPLE:443/next.srt", "b=2; hop=fake-hop", "same origin spelled differently"),
            ("http://s.example/next.srt", nil, "scheme differs"),
            ("https://s.example:8443/next.srt", nil, "port differs"),
            ("https://cdn.s.example/next.srt", nil, "subdomain"),
            ("https://example/next.srt", nil, "parent domain"),
            ("https://other.example/next.srt", nil, "another host"),
            ("ftp://s.example/next.srt", nil, "not http"),
        ]
        for (target, header, why) in rows { XCTAssertEqual(jar.header(for: u(target)), header, why) }
        jar.store([("hop", "", true)], from: u("https://s.example/b.srt"))
        XCTAssertEqual(jar.header(for: u("https://s.example/c.srt")), "b=2", "an expired cookie is removed")
        jar.store([("b", "", true)], from: u("https://s.example/b.srt"))
        XCTAssertNil(jar.header(for: u("https://s.example/c.srt")))
        XCTAssertEqual(jar.byOrigin, [:])
        jar.store([("x", "1", false)], from: u("file:///tmp/a"))
        XCTAssertEqual(jar.byOrigin, [:], "no origin, nothing stored")
        XCTAssertEqual(MPVSidecarFetchCheck.CookieJar(), MPVSidecarFetchCheck.CookieJar(), "every download starts empty")
    }

    /// Code r6 P2 #2: the head keeps room for a full pair whatever speculative work holds.
    func testSpeculativeWorkCannotStarveTheHead() {
        let cap = MPVSidecarFetchCheck.maxBytes, budget = MPVSidecarFetchCheck.budgetBytes
        let reserve = MPVSidecarFetchCheck.reserve(speculative: true)
        XCTAssertEqual(MPVSidecarFetchCheck.reserve(speculative: false), 0)
        XCTAssertLessThanOrEqual((budget - reserve) + 2 * cap, budget, "speculative maximum plus a full head pair fits")
        // The issue's case: two non-preferred ~90 MiB bitmap files run ahead while the slot waits.
        let big: Int64 = 90 * 1024 * 1024
        let first = MPVSidecarFetchCheck.body(received: big, othersOnDisk: 0, reserve: reserve)
        XCTAssertEqual(first, .budget, "a speculative 90 MiB file runs into the head's reserve")
        XCTAssertTrue(MPVSidecarFetchCheck.defers(.failed(first!), speculative: true), "and waits, not fails")
        XCTAssertNil(MPVSidecarFetchCheck.body(received: big, othersOnDisk: budget - reserve, reserve: 0),
                     "the preferred file, at the head, fits next to the most speculative work can hold")
        XCTAssertNil(MPVSidecarFetchCheck.commit(total: 2 * cap, othersOnDisk: budget - reserve, reserve: 0))
        // Deferral is only for speculative budget hits.
        XCTAssertFalse(MPVSidecarFetchCheck.defers(.failed(.budget), speculative: false))
        XCTAssertFalse(MPVSidecarFetchCheck.defers(.failed(.status), speculative: true))
        XCTAssertFalse(MPVSidecarFetchCheck.defers(.saved("/x"), speculative: true))
    }

    /// Code r6 P2 #2: displaced finished copies leave the budget; deferred work restarts only as head.
    func testFetchPlanEvictsAndDefers() {
        typealias P = MPVSidecarFetchCheck.FetchPlan
        let rows: [(wanted: [String], running: [String], done: Set<String>, deferred: Set<String>, head: String?, plan: P, why: String)] = [
            (["p", "a", "b"], [], ["np1", "np2"], [], "p", P(start: ["p", "a", "b"], cancel: [], evict: ["np1", "np2"]),
             "the issue: a preferred file displaced two finished non-preferred copies"),
            (["p", "np1", "a"], [], ["np1", "np2"], [], "p", P(start: ["p", "a"], cancel: [], evict: ["np2"]), "a still-wanted copy stays"),
            (["h", "a", "b"], [], [], ["a"], "h", P(start: ["h", "b"], cancel: [], evict: []), "deferred waits"),
            (["a", "b"], [], [], ["a"], "a", P(start: ["a", "b"], cancel: [], evict: []), "deferred restarts as head"),
            (["a", "b"], [], [], ["a", "b"], nil, P(start: [], cancel: [], evict: []), "no head: all deferred wait"),
        ]
        for row in rows {
            XCTAssertEqual(MPVSidecarFetchCheck.fetchPlan(wanted: row.wanted, running: row.running, done: row.done,
                                                          limit: 3, deferred: row.deferred, head: row.head), row.plan, row.why)
        }
    }

    func testLocalNameTable() {
        let rows: [(String, String)] = [
            ("https://s.example/a/en.srt", "3-7.srt"), ("https://s.example/en.ASS", "3-7.ass"),
            ("https://s.example/en.vtt?token=1", "3-7.vtt"), ("https://s.example/download", "3-7.srt"),
            ("https://s.example/en.subrip1", "3-7.srt"), ("https://s.example/en.s-t", "3-7.srt"),
            ("https://s.example/en.%2e%2e", "3-7.srt"), ("https://s.example/en.ssa", "3-7.ssa"),
            ("https://s.example/en.é", "3-7.srt"),
        ]
        for (remote, name) in rows {
            let url = URL(string: remote) ?? URL(string: remote.addingPercentEncoding(withAllowedCharacters: .urlFragmentAllowed)!)!
            XCTAssertEqual(MPVSidecarFetchCheck.localName(generation: 3, serial: 7, remote: url), name, remote)
        }
    }

    func testRedirectTable() {
        let u: (String) -> URL = { URL(string: $0)! }
        typealias R = MPVSidecarFetchCheck.Redirect
        let rows: [(String, Bool, R, String)] = [
            ("https://media.example/other.srt", true, .follow(keepHeaders: true), "same origin, carrying"),
            ("https://media.example/other.srt", false, .follow(keepHeaders: false), "same origin, already dropped: never re-added"),
            ("https://cdn.example/en.srt", true, .follow(keepHeaders: false), "off origin: dropped"),
            ("http://media.example/en.srt", true, .follow(keepHeaders: false), "downgrade is another origin"),
            ("https://media.example:8443/en.srt", true, .follow(keepHeaders: false), "other port"),
            ("ftp://media.example/en.srt", true, .refuse, "non-http target"),
            ("file:///etc/passwd", false, .refuse, "file target"),
        ]
        for (target, carrying, expected, why) in rows {
            XCTAssertEqual(MPVSidecarFetchCheck.redirect(to: u(target), stream: stream, carrying: carrying), expected, why)
        }
    }

    // MARK: Queue phases, generations, close

    private func job(_ name: String, rank: Int? = nil, fetch: MPVSubtitleSideLoadQueue.Fetch = .core, generation: Int = 0) -> Job {
        Job(source: "/tmp/\(name).srt", title: name, lang: "x", rank: rank,
            originalSource: "https://subs.example/\(name).srt", fetch: fetch, generation: generation)
    }

    private let dl = MPVSubtitleSideLoadQueue.Fetch.download(remote: URL(string: "https://subs.example/x.srt")!,
                                                             sendStreamHeaders: false)

    func testMixedRoutesKeepRankOrderAndSettleOnceEachInOrder() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("plainCore"))
        q.enqueue(job("frDownload", rank: 1, fetch: dl))
        q.enqueue(job("refused", rank: 0, fetch: .refused(.refused)))
        q.enqueue(job("enDownload", rank: 0, fetch: dl))
        q.enqueue(job("enCore", rank: 0))
        XCTAssertEqual(q.pending.map(\.title), ["refused", "enDownload", "enCore", "frDownload", "plainCore"])

        var settled: [String] = []
        var now = 0.0
        while let s = q.start(now: now) {
            XCTAssertNil(q.start(now: now), "one job at a time, every phase")
            now += 1
            switch s.phase {
            case .settling:
                XCTAssertNil(q.finish(replyId: s.id, now: now), "no reply for a refused job")
                settled.append(q.settleRefused(id: s.id, now: now)!.job.title)
            case .downloading:
                XCTAssertNil(q.finish(replyId: s.id, now: now), "a reply while downloading is ignored")
                XCTAssertEqual(q.downloaded(id: s.id)?.title, s.job.title)
                XCTAssertNil(q.downloaded(id: s.id), "once")
                settled.append(q.finish(replyId: s.id, now: now)!.job.title)
            case .loading:
                XCTAssertNil(q.downloaded(id: s.id), "a core job never downloads")
                settled.append(q.finish(replyId: s.id, now: now)!.job.title)
            }
            XCTAssertNil(q.finish(replyId: s.id, now: now), "settled once")
            XCTAssertNil(q.commandRejected(id: s.id), "settled once")
        }
        XCTAssertEqual(settled, ["refused", "enDownload", "enCore", "frDownload", "plainCore"])
        XCTAssertFalse(q.isActive)
    }

    /// Code r1 P2 #3: downloads run ahead of the serialized stage, at most `limit`, in queue order,
    /// the in-flight one first; core and refused jobs never count.
    func testDownloadsWantedRunAheadInQueueOrder() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("d1", fetch: dl))
        q.enqueue(job("core1"))
        q.enqueue(job("d2", fetch: dl))
        q.enqueue(job("refused", fetch: .refused(.refused)))
        q.enqueue(job("d3", fetch: dl))
        q.enqueue(job("d4", fetch: dl))
        q.enqueue(job("pref", rank: 0, fetch: dl))
        XCTAssertEqual(q.downloadsWanted(limit: 3).map(\.title), ["pref", "d1", "d2"], "rank order")
        XCTAssertEqual(q.downloadsWanted(limit: 0).map(\.title), [])
        let pref = q.start(now: 0)!
        XCTAssertEqual(q.downloadsWanted(limit: 3).map(\.title), ["pref", "d1", "d2"], "in flight counts first")
        _ = q.downloaded(id: pref.id)
        XCTAssertEqual(q.downloadsWanted(limit: 3).map(\.title), ["d1", "d2", "d3"], "loading: its download is done")
        _ = q.finish(replyId: pref.id, now: 1)
        let d1 = q.start(now: 1)!
        XCTAssertEqual(d1.job.title, "d1")
        XCTAssertEqual(q.downloadsWanted(limit: 3).map(\.title), ["d1", "d2", "d3"])
        XCTAssertEqual(q.downloadsWanted(limit: 10).map(\.title), ["d1", "d2", "d3", "d4"])
    }

    func testDownloadsWantedStopWhileHeldDrainingOrClosed() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a", fetch: dl))
        let a = q.start(now: 0)!
        _ = q.downloaded(id: a.id)
        XCTAssertNil(q.reset(generation: 1))
        q.enqueue(job("b", fetch: dl, generation: 1))
        XCTAssertEqual(q.downloadsWanted(limit: 3).map(\.title), [], "held until the reconnect's file loads")
        q.release()
        XCTAssertEqual(q.downloadsWanted(limit: 3).map(\.title), ["b"], "the draining old slot never counts")
        _ = q.close()
        XCTAssertEqual(q.downloadsWanted(limit: 3).map(\.title), [])
    }

    func testDownloadFailureAndCommandRejectionSettleAsFailed() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a", fetch: dl))
        q.enqueue(job("b", fetch: dl))
        q.enqueue(job("c"))
        let a = q.start(now: 0)!
        XCTAssertEqual(q.downloadFailed(id: a.id, .status, now: 1)?.outcome, .failed(.status))
        XCTAssertNil(q.downloadFailed(id: a.id, .status, now: 1))
        let b = q.start(now: 1)!
        _ = q.downloaded(id: b.id)
        XCTAssertNil(q.downloadFailed(id: b.id, .status, now: 2), "loading: only a reply or a rejection ends it")
        let rejected = q.commandRejected(id: b.id, now: 2)
        XCTAssertEqual(rejected?.outcome, .failed(.loadFailed))
        if case .download = rejected?.job.fetch {} else { XCTFail("the settlement names a downloaded job (its copy is deleted)") }
        let c = q.start(now: 2)!
        XCTAssertEqual(q.commandRejected(id: c.id &+ 1), nil, "another id")
        XCTAssertEqual(q.commandRejected(id: c.id)?.outcome, .failed(.loadFailed), "core job rejected at once")
        XCTAssertNil(q.inFlight)
    }

    func testErrorReplySettlesAsFailed() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a"))
        let a = q.start(now: 0)!
        XCTAssertEqual(q.finish(replyId: a.id, now: 1, error: -13)?.outcome, .failed(.loadFailed))
    }

    func testPreferredPendingCoversEveryPhase() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("en", rank: 0, fetch: dl))
        let en = q.start(now: 0)!
        XCTAssertTrue(q.hasPreferredPending, "downloading")
        _ = q.downloaded(id: en.id)
        XCTAssertTrue(q.hasPreferredPending, "loading")
        _ = q.finish(replyId: en.id, now: 1)
        XCTAssertFalse(q.hasPreferredPending)
        q.enqueue(job("refused", rank: 0, fetch: .refused(.refused)))
        _ = q.start(now: 1)
        XCTAssertTrue(q.hasPreferredPending, "settling")
    }

    func testDownloadCapRefusesInPlaceAndResetsPerGeneration() {
        var q = MPVSubtitleSideLoadQueue()
        let cap = MPVSubtitleSideLoadQueue.maxDownloadsPerGeneration
        for i in 0..<cap { XCTAssertEqual(q.enqueue(job("d\(i)", fetch: dl)), .admitted) }
        XCTAssertEqual(q.enqueue(job("over", fetch: dl)), .admittedRefused(.capped))
        XCTAssertEqual(q.enqueue(job("core")), .admitted, "core jobs are not counted")
        XCTAssertEqual(q.pending.count, cap + 2)
        XCTAssertEqual(q.pending[cap].fetch, .refused(.capped), "the capped job keeps its ordered slot")
        _ = q.reset(generation: 1)
        XCTAssertEqual(q.enqueue(job("fresh", fetch: dl, generation: 1)), .admitted)
    }

    func testResetEndsADownloadAndDropsPendingAndOldGenerations() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a", fetch: dl))
        q.enqueue(job("b"))
        let a = q.start(now: 0)!
        let ended = q.reset(generation: 1)
        XCTAssertEqual(ended?.id, a.id, "returned so its fetch is cancelled")
        XCTAssertNil(q.inFlight)
        XCTAssertTrue(q.pending.isEmpty)
        XCTAssertFalse(q.isActive)
        XCTAssertNil(q.downloaded(id: a.id), "a late download of the old job is stale")
        XCTAssertNil(q.downloadFailed(id: a.id, .transport, now: 1), "and so is a late failure")
        XCTAssertEqual(q.enqueue(job("old", generation: 0)), .dropped)
        XCTAssertEqual(q.enqueue(job("new", generation: 1)), .admitted)
        XCTAssertNil(q.start(now: 1), "held until the reconnect's file loaded")
        q.release()
        let n = q.start(now: 1)!
        XCTAssertEqual(n.job.title, "new")
        XCTAssertGreaterThan(n.id, a.id, "ids stay monotonic across a reset")
    }

    func testResetDrainsAnIssuedSubAdd() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a"))
        let a = q.start(now: 0)!
        XCTAssertNil(q.reset(generation: 1), "a sub-add already out is not returned")
        XCTAssertNotNil(q.inFlight)
        XCTAssertFalse(q.isActive, "the draining slot is not this generation's work")
        XCTAssertFalse(q.hasPreferredPending)
        q.release()
        q.enqueue(job("new", rank: 0, generation: 1))
        XCTAssertNil(q.start(now: 1), "nothing starts while the old command may still land")
        XCTAssertNil(q.finish(replyId: a.id, now: 2), "its answer settles nothing")
        XCTAssertNil(q.inFlight, "but frees the slot")
        XCTAssertEqual(q.start(now: 2)?.job.title, "new")
    }

    func testRejectionOfADrainingSlotFreesItWithoutSettlement() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a"))
        let a = q.start(now: 0)!
        _ = q.reset(generation: 1)
        XCTAssertNil(q.commandRejected(id: a.id))
        XCTAssertNil(q.inFlight)
    }

    func testResetEndsARefusedJobInItsSlot() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("r", fetch: .refused(.refused)))
        let r = q.start(now: 0)!
        XCTAssertEqual(q.reset(generation: 1)?.id, r.id)
        XCTAssertNil(q.settleRefused(id: r.id, now: 1))
    }

    func testCloseIsTerminal() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a", fetch: dl))
        q.enqueue(job("b"))
        let a = q.start(now: 0)!
        XCTAssertEqual(q.close()?.id, a.id)
        XCTAssertEqual(q.enqueue(job("c")), .dropped)
        q.release()
        XCTAssertNil(q.start(now: 1), "release never reopens a closed queue")
        XCTAssertNil(q.reset(generation: 1))
        XCTAssertEqual(q.enqueue(job("d", generation: 1)), .dropped)
        XCTAssertNil(q.start(now: 1))
    }

    func testCloseDrainsAnIssuedSubAdd() {
        var q = MPVSubtitleSideLoadQueue()
        q.enqueue(job("a"))
        let a = q.start(now: 0)!
        XCTAssertNil(q.close())
        XCTAssertNil(q.finish(replyId: a.id, now: 1))
        XCTAssertNil(q.inFlight)
    }

    // MARK: Ledger

    func testLedgerDedupesAndMaps() {
        var l = MPVSideLoadLedger()
        XCTAssertTrue(l.admit("https://s/a.srt"))
        XCTAssertFalse(l.admit("https://s/a.srt"))
        l.map(local: "/tmp/0-1.srt", original: "https://s/a.srt")
        XCTAssertEqual(l.original(for: "/tmp/0-1.srt"), "https://s/a.srt")
        XCTAssertEqual(l.original(for: "https://x/b.srt"), "https://x/b.srt")
    }

    func testLedgerHandOffsAcrossAReconnect() {
        var l = MPVSideLoadLedger()
        let g0a = l.handOff(), g0b = l.handOff()
        XCTAssertEqual(l.handoffsInFlight, 2)
        XCTAssertFalse(l.handoffArrived(g0a))
        l.beginReconnect(generation: 1)
        XCTAssertEqual(l.handoffsInFlight, 0)
        XCTAssertTrue(l.admit("https://s/a.srt"), "dedupe starts over")
        let g1 = l.handOff()
        XCTAssertEqual(g1, 1)
        XCTAssertFalse(l.handoffArrived(g0b), "an old batch never decrements the new count")
        XCTAssertEqual(l.handoffsInFlight, 1)
        XCTAssertTrue(l.handoffArrived(g1), "the last one of the generation: walk")
        XCTAssertFalse(l.accepts(0))
        XCTAssertTrue(l.accepts(1))
    }

    func testLedgerClose() {
        var l = MPVSideLoadLedger()
        let g = l.handOff()
        l.map(local: "/tmp/x", original: "https://s/x")
        l.close()
        XCTAssertFalse(l.accepts(g))
        XCTAssertFalse(l.handoffArrived(g))
        XCTAssertFalse(l.admit("https://s/new.srt"))
        XCTAssertEqual(l.handOff(), g)
        XCTAssertEqual(l.handoffsInFlight, 0)
        l.beginReconnect(generation: 5)
        XCTAssertFalse(l.accepts(l.generation), "closed stays closed")
    }

    // MARK: Marker

    /// Every (issued, generation, closed) the marker can meet: allowed only for the current
    /// generation of an open player.
    func testMarkerStateTable() {
        for advances in 0...3 {
            for closeAt in [nil, 0, 1, 2, 3] as [Int?] {
                var m = MPVPlaybackMarkerState()
                for step in 0..<advances {
                    if closeAt == step { m.close() }
                    m.advance()
                }
                if closeAt == advances { m.close() }
                let closed = closeAt.map { $0 <= advances } ?? false
                let expectedGeneration = closeAt.map { min($0, advances) } ?? advances
                XCTAssertEqual(m.generation, expectedGeneration, "advance stops at close")
                for issued in -1...4 {
                    XCTAssertEqual(m.allows(issued), !closed && issued == expectedGeneration,
                                   "advances=\(advances) closeAt=\(String(describing: closeAt)) issued=\(issued)")
                }
            }
        }
    }

    func testMarkerPerformChecksAtomically() {
        let marker = MPVPlaybackMarker()
        var ran = 0
        XCTAssertTrue(marker.perform(ifCurrent: 0) { ran += 1 })
        let g = marker.advance()
        XCTAssertFalse(marker.perform(ifCurrent: 0) { ran += 1 }, "work issued before the reconnect")
        XCTAssertTrue(marker.perform(ifCurrent: g) { ran += 1 })
        marker.close()
        XCTAssertFalse(marker.perform(ifCurrent: g) { ran += 1 }, "work issued before the leave")
        XCTAssertEqual(ran, 2)
    }

    /// Design r3 P2 #1: an act queued before a reconnect, run after main advanced the marker but
    /// before the queue's reset, is refused; P2 #2: likewise across a leave, on another queue.
    func testWorkQueuedAheadOfTheResetOrTheCloseIsRefused() {
        let marker = MPVPlaybackMarker()
        let eventQueue = DispatchQueue(label: "test.event")
        let gate = DispatchSemaphore(value: 0)
        let done = expectation(description: "queued work ran")
        done.expectedFulfillmentCount = 2
        let issued = marker.generation
        var acted: [String] = []
        let lock = NSLock()
        eventQueue.async { gate.wait() }
        eventQueue.async {
            let ran = marker.perform(ifCurrent: issued) { lock.withLock { acted.append("sid") } }
            XCTAssertFalse(ran)
            done.fulfill()
        }
        eventQueue.async {
            let ran = marker.perform(ifCurrent: issued) { lock.withLock { acted.append("sub-add") } }
            XCTAssertFalse(ran)
            done.fulfill()
        }
        marker.advance()           // main: the reconnect is decided
        gate.signal()              // the queued work runs only now, ahead of any reset
        wait(for: [done], timeout: 5)
        XCTAssertEqual(acted, [])

        let ioQueue = DispatchQueue(label: "test.io")
        let gate2 = DispatchSemaphore(value: 0)
        let wrote = expectation(description: "queued write ran")
        let current = marker.generation
        ioQueue.async { gate2.wait() }
        ioQueue.async {
            XCTAssertFalse(marker.perform(ifCurrent: current) { lock.withLock { acted.append("write") } })
            wrote.fulfill()
        }
        marker.close()             // main: the leave is decided
        gate2.signal()
        wait(for: [wrote], timeout: 5)
        XCTAssertEqual(acted, [])
    }
}
