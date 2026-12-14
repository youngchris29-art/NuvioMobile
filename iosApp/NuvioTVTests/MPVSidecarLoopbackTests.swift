import XCTest
import Network
import Libmpv
@testable import NuvioTV

/// The mpv sidecar-header fix end to end, headless (spec `docs/research/mpv-sidecar-headers-2026-12-14/spec.md`;
/// the measured leak is `docs/research/aether-sidecar-headers-2026-12-14/engine-check.md`). Two in-process
/// HTTP servers on 127.0.0.1 log every request's headers: A is the stream's origin, B another origin
/// (another port). A libmpv handle carries fake stream headers in `http-header-fields`, exactly as
/// `applyRequestHeaders` sets them; each subtitle file goes through `MPVSidecarRoute` and, on the download
/// route, the real `MPVSidecarDownloader`, then `sub-add`. Header values are fakes.
final class MPVSidecarLoopbackTests: XCTestCase {
    private static let benign = ["X-Emby-Token": "fake-emby", "X-Api-Key": "fake-key", "Referer": "http://ref.invalid/"]
    private static let credentialed = benign.merging(["Authorization": "Bearer fake"]) { a, _ in a }
    private static let streamHeaderNames = ["x-emby-token", "x-api-key", "referer", "authorization"]

    private var a: HeaderLogServer!
    private var b: HeaderLogServer!
    private var handles: [OpaquePointer] = []
    private var downloaders: [MPVSidecarDownloader] = []

    override func setUpWithError() throws {
        a = try HeaderLogServer()
        b = try HeaderLogServer()
        a.redirectTarget = { [unowned self] in "http://127.0.0.1:\(self.b.port)/from-a.srt" }
        b.redirectTarget = { [unowned self] in "http://127.0.0.1:\(self.a.port)/from-b.srt" }
        a.challengeRedirectTarget = { [unowned self] in "http://127.0.0.1:\(self.b.port)/challenge.srt" }
        a.cookieRedirectTarget = { [unowned self] in "http://127.0.0.1:\(self.b.port)/needs-cookie.srt" }
        b.cookieRedirectTarget = { [unowned self] in "http://127.0.0.1:\(self.b.port)/needs-cookie.srt" }
    }

    override func tearDown() {
        for h in handles { mpv_terminate_destroy(h) }
        handles.removeAll()
        for d in downloaders { d.invalidate() }
        downloaders.removeAll()
        a?.stop(); b?.stop()
        a = nil; b = nil
    }

    private var streamURL: URL { URL(string: "http://127.0.0.1:\(a.port)/stream.mkv")! }

    // MARK: mpv

    private func fixture() throws -> URL {
        let bundle = Bundle(for: MPVSidecarLoopbackTests.self)
        if let url = bundle.url(forResource: "sdr-bt709", withExtension: "mkv") { return url }
        if let url = bundle.url(forResource: "sdr-bt709", withExtension: "mkv", subdirectory: "Fixtures") { return url }
        XCTFail("fixture sdr-bt709.mkv is not in the test bundle")
        throw NSError(domain: "MPVSidecarLoopbackTests", code: 1)
    }

    /// The app's serialization (`MPVTVPlayerViewController.applyRequestHeaders`).
    private func serialized(_ headers: [String: String]) -> String {
        headers.sorted { $0.key.localizedCaseInsensitiveCompare($1.key) == .orderedAscending }
            .map { "\($0.key): \($0.value.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: ",", with: "\\,"))" }
            .joined(separator: ",")
    }

    private func command(_ h: OpaquePointer, _ args: [String]) -> CInt {
        var c: [UnsafePointer<CChar>?] = args.map { UnsafePointer(strdup($0)) } + [nil]
        defer { for p in c where p != nil { free(UnsafeMutablePointer(mutating: p!)) } }
        return mpv_command(h, &c)
    }

    private func commandAsync(_ h: OpaquePointer, _ id: UInt64, _ args: [String]) -> CInt {
        var c: [UnsafePointer<CChar>?] = args.map { UnsafePointer(strdup($0)) } + [nil]
        defer { for p in c where p != nil { free(UnsafeMutablePointer(mutating: p!)) } }
        return mpv_command_async(h, id, &c)
    }

    /// Pumps events until `until` returns true for one (or the time runs out). Returns whether it did.
    @discardableResult
    private func pump(_ h: OpaquePointer, seconds: Double, until: ((mpv_event) -> Bool)? = nil) -> Bool {
        let end = Date().addingTimeInterval(seconds)
        while Date() < end {
            guard let ev = mpv_wait_event(h, 0.1) else { continue }
            if ev.pointee.event_id == MPV_EVENT_NONE { continue }
            if let until, until(ev.pointee) { return true }
        }
        return false
    }

    private func makeHandle(headers: [String: String]) throws -> OpaquePointer {
        let h = try XCTUnwrap(mpv_create())
        handles.append(h)
        mpv_set_option_string(h, "vo", "null")
        mpv_set_option_string(h, "ao", "null")
        mpv_set_option_string(h, "pause", "yes")
        mpv_set_option_string(h, "http-header-fields", headers.isEmpty ? "" : serialized(headers))
        XCTAssertEqual(mpv_initialize(h), 0)
        XCTAssertEqual(command(h, ["loadfile", try fixture().path]), 0)
        XCTAssertTrue(pump(h, seconds: 10) { $0.event_id == MPV_EVENT_FILE_LOADED }, "fixture never loaded")
        return h
    }

    private func externalSubtitleCount(_ h: OpaquePointer) -> Int {
        func str(_ name: String) -> String? {
            guard let p = mpv_get_property_string(h, name) else { return nil }
            defer { mpv_free(p) }
            return String(cString: p)
        }
        let count = Int(str("track-list/count") ?? "0") ?? 0
        return (0..<count).filter { str("track-list/\($0)/type") == "sub" && str("track-list/\($0)/external") == "yes" }.count
    }

    private func downloader(_ marker: MPVPlaybackMarker = MPVPlaybackMarker(),
                            firstByte: TimeInterval = MPVSidecarFetchCheck.firstByteTimeoutSec,
                            stall: TimeInterval = MPVSidecarFetchCheck.stallTimeoutSec) -> MPVSidecarDownloader {
        let d = MPVSidecarDownloader(marker: marker, firstByteTimeout: firstByte, stallTimeout: stall)
        downloaders.append(d)
        return d
    }

    /// What the controller does for one file: route, download if routed, `sub-add`. Returns the
    /// download result (nil for the in-core route) and whether `sub-add` succeeded.
    @discardableResult
    private func sideLoad(_ source: String, handle h: OpaquePointer?, headers: [String: String],
                          downloader d: MPVSidecarDownloader, generation: Int = 0,
                          token: UInt64 = 1) -> (route: MPVSidecarRoute, result: MPVSidecarDownloader.Result?, added: Bool) {
        let route = MPVSidecarRoute.route(source: source, stream: streamURL, headers: headers)
        switch route {
        case .core:
            let ok = h.map { command($0, ["sub-add", source, "auto", "t", "en"]) == 0 } ?? false
            return (route, nil, ok)
        case .refuse:
            return (route, nil, false)
        case .download(let remote, let send):
            let done = expectation(description: source)
            var result: MPVSidecarDownloader.Result?
            let local = d.localPath(generation: generation, serial: Int(token), remote: remote)
            d.fetch(.init(generation: generation, remote: remote, stream: streamURL,
                          headers: send ? headers : [:], localPath: local)) { _, r in result = r; done.fulfill() }
            wait(for: [done], timeout: 40)
            var added = false
            if case .saved(let path)? = result, let h { added = command(h, ["sub-add", path, "auto", "t", "en"]) == 0 }
            return (route, result, added)
        }
    }

    private func streamHeaders(in hit: HeaderLogServer.Hit) -> [String] {
        Self.streamHeaderNames.filter { hit.headers[$0] != nil }
    }

    // MARK: The leak, before and after

    /// Control: mpv's in-core `sub-add` sends every stream header to another origin. If this stops
    /// holding, the harness can no longer see a leak and the assertions below prove nothing.
    func testControlInCoreSubAddLeaksToAnotherOrigin() throws {
        let h = try makeHandle(headers: Self.benign)
        XCTAssertEqual(command(h, ["sub-add", "http://127.0.0.1:\(b.port)/control.srt", "auto", "t", "en"]), 0)
        let hit = try XCTUnwrap(b.hits(path: "/control.srt").first)
        XCTAssertEqual(Set(streamHeaders(in: hit)), ["x-emby-token", "x-api-key", "referer"])
    }

    func testOtherOriginGetsNoStreamHeaderAndTheTrackLoads() throws {
        for (variant, headers) in [("benign", Self.benign), ("credentialed", Self.credentialed)] {
            let h = try makeHandle(headers: headers)
            let d = downloader()
            let r = sideLoad("http://127.0.0.1:\(b.port)/other-\(variant).srt", handle: h, headers: headers, downloader: d)
            XCTAssertEqual(r.route, .download(URL(string: "http://127.0.0.1:\(b.port)/other-\(variant).srt")!, sendStreamHeaders: false))
            XCTAssertTrue(r.added, "\(variant): the downloaded copy did not load in mpv")
            XCTAssertEqual(externalSubtitleCount(h), 1, variant)
            let hits = b.hits(path: "/other-\(variant).srt")
            XCTAssertEqual(hits.count, 1, variant)
            for hit in hits { XCTAssertEqual(streamHeaders(in: hit), [], "\(variant): stream header reached another origin") }
        }
        XCTAssertTrue(b.hits.allSatisfy { streamHeaders(in: $0).isEmpty }, "B never saw a stream header")
    }

    func testSameOriginFollowsM1AndM2() throws {
        // M2: not credentialed → the app fetches it WITH the stream's headers.
        let h1 = try makeHandle(headers: Self.benign)
        let r1 = sideLoad("http://127.0.0.1:\(a.port)/same-benign.srt", handle: h1, headers: Self.benign, downloader: downloader())
        XCTAssertTrue(r1.added)
        XCTAssertEqual(Set(streamHeaders(in: try XCTUnwrap(a.hits(path: "/same-benign.srt").first))),
                       ["x-emby-token", "x-api-key", "referer"])
        XCTAssertEqual(a.hits(path: "/same-benign.srt").first?.headers["x-emby-token"], "fake-emby")
        // M1: credentialed → no header at all, even on the stream's origin.
        let h2 = try makeHandle(headers: Self.credentialed)
        let r2 = sideLoad("http://127.0.0.1:\(a.port)/same-cred.srt", handle: h2, headers: Self.credentialed, downloader: downloader())
        XCTAssertTrue(r2.added)
        XCTAssertEqual(streamHeaders(in: try XCTUnwrap(a.hits(path: "/same-cred.srt").first)), [])
    }

    func testSameOriginRedirectToAnotherOriginDropsTheHeaders() throws {
        let h = try makeHandle(headers: Self.benign)
        let r = sideLoad("http://127.0.0.1:\(a.port)/redirect.srt", handle: h, headers: Self.benign, downloader: downloader())
        XCTAssertTrue(r.added, "the redirected file still loads")
        XCTAssertEqual(Set(streamHeaders(in: try XCTUnwrap(a.hits(path: "/redirect.srt").first))),
                       ["x-emby-token", "x-api-key", "referer"], "the first hop is on the stream's origin")
        let landed = try XCTUnwrap(b.hits(path: "/from-a.srt").first, "redirect not followed")
        XCTAssertEqual(streamHeaders(in: landed), [], "headers followed the redirect to another origin")
    }

    func testOtherOriginRedirectBackToTheStreamOriginStaysBare() throws {
        let r = sideLoad("http://127.0.0.1:\(b.port)/redirect.srt", handle: nil, headers: Self.benign, downloader: downloader())
        guard case .saved? = r.result else { return XCTFail("download failed: \(String(describing: r.result))") }
        XCTAssertEqual(streamHeaders(in: try XCTUnwrap(a.hits(path: "/from-b.srt").first)), [], "headers re-added after a drop")
    }

    func testNoCookieIsSentBack() throws {
        let d = downloader()
        let first = sideLoad("http://127.0.0.1:\(b.port)/set-cookie.srt", handle: nil, headers: Self.benign, downloader: d, token: 1)
        guard case .saved? = first.result else { return XCTFail("cookie fixture failed") }
        _ = sideLoad("http://127.0.0.1:\(b.port)/after-cookie.srt", handle: nil, headers: Self.benign, downloader: d, token: 2)
        XCTAssertNil(try XCTUnwrap(b.hits(path: "/after-cookie.srt").first).headers["cookie"], "a cookie was sent back")
    }

    /// Code r6 P2 #1: a session cookie set on a redirect hop is sent on the next hop of the same
    /// origin, and only within that download.
    func testRedirectSessionCookieFollowsTheChainOnItsOrigin() throws {
        let d = downloader()
        let r = sideLoad("http://127.0.0.1:\(b.port)/cookie-hop.srt", handle: nil, headers: Self.benign, downloader: d, token: 1)
        guard case .saved? = r.result else { return XCTFail("redirect-cookie exchange failed: \(String(describing: r.result))") }
        XCTAssertEqual(b.hits(path: "/needs-cookie.srt").first?.headers["cookie"], "hop=fake-hop")
        _ = sideLoad("http://127.0.0.1:\(b.port)/after-cookie.srt", handle: nil, headers: Self.benign, downloader: d, token: 2)
        XCTAssertNil(try XCTUnwrap(b.hits(path: "/after-cookie.srt").first).headers["cookie"], "a cookie outlived its download")
    }

    /// Code r6 P2 #1: a cookie set by one origin never reaches another on a redirect.
    func testRedirectCookieNeverReachesAnotherOrigin() throws {
        let d = downloader()
        let r = sideLoad("http://127.0.0.1:\(a.port)/cookie-hop.srt", handle: nil, headers: Self.benign, downloader: d, token: 1)
        guard case .failed? = r.result else { return XCTFail("the other origin accepted a request without its cookie?") }
        let landed = try XCTUnwrap(b.hits(path: "/needs-cookie.srt").first, "redirect not followed")
        XCTAssertNil(landed.headers["cookie"], "A's cookie reached B")
        XCTAssertTrue(b.hits.allSatisfy { streamHeaders(in: $0).isEmpty })
    }

    /// Code r1 P2 #1: the subtitle URL's own user and password still open its own host (as mpv's
    /// in-core fetch did), and nothing else answers a challenge.
    func testOwnURLCredentialsAnswerOnlyTheirOwnOrigin() throws {
        let d = downloader()
        let own = sideLoad("http://user:pw@127.0.0.1:\(b.port)/challenge.srt", handle: nil, headers: Self.benign,
                           downloader: d, token: 1)
        guard case .saved? = own.result else { return XCTFail("own credentials did not answer: \(String(describing: own.result))") }
        XCTAssertTrue(b.hits(path: "/challenge.srt").contains { $0.headers["authorization"] == HeaderLogServer.basicUserPw })
        XCTAssertTrue(b.hits.allSatisfy { streamHeaders(in: $0).filter { $0 != "authorization" }.isEmpty })

        let before = b.hits(path: "/challenge.srt").count
        let bare = sideLoad("http://127.0.0.1:\(b.port)/challenge.srt", handle: nil, headers: Self.benign, downloader: d, token: 2)
        guard case .failed? = bare.result else { return XCTFail("a challenge was answered without credentials") }
        XCTAssertTrue(b.hits(path: "/challenge.srt").dropFirst(before).allSatisfy { $0.headers["authorization"] == nil })

        let hopped = b.hits(path: "/challenge.srt").count
        let redirected = sideLoad("http://user:pw@127.0.0.1:\(a.port)/redirect-challenge.srt", handle: nil, headers: Self.credentialed,
                                  downloader: d, token: 3)
        guard case .failed? = redirected.result else { return XCTFail("credentials followed a hop to another origin") }
        XCTAssertTrue(b.hits(path: "/challenge.srt").dropFirst(hopped).allSatisfy { $0.headers["authorization"] == nil })
    }

    /// Code r1 P2 #2: a bitmap subtitle over the old 8 MiB cap downloads and loads.
    func testABitmapSizedFileDownloads() throws {
        let d = downloader()
        let r = sideLoad("http://127.0.0.1:\(b.port)/big.srt", handle: nil, headers: Self.benign, downloader: d, token: 1)
        guard case .saved(let path)? = r.result else { return XCTFail("big file failed: \(String(describing: r.result))") }
        let size = (try FileManager.default.attributesOfItem(atPath: path)[.size] as? NSNumber)?.int64Value
        XCTAssertEqual(size, HeaderLogServer.bigBytes)
    }

    /// Code r2 P2 #2: a VobSub `.idx` brings its `.sub` (same basename, beside the copy), under the
    /// same header policy; without the `.sub` the job fails and leaves nothing.
    func testVobSubPairDownloadsTogether() throws {
        let d = downloader()
        let same = sideLoad("http://127.0.0.1:\(a.port)/movie.idx", handle: nil, headers: Self.benign, downloader: d, token: 1)
        guard case .saved(let idx)? = same.result else { return XCTFail("pair failed: \(String(describing: same.result))") }
        XCTAssertTrue(idx.hasSuffix(".idx"))
        let sub = String(idx.dropLast(4)) + ".sub"
        XCTAssertEqual(FileManager.default.contents(atPath: sub), HeaderLogServer.vobSubBody, "the .sub sits beside the copy")
        XCTAssertEqual(Set(streamHeaders(in: try XCTUnwrap(a.hits(path: "/movie.sub").first))), ["x-emby-token", "x-api-key", "referer"],
                       "same origin: the .sub follows the .idx's header policy (M2)")

        let other = sideLoad("http://127.0.0.1:\(b.port)/movie.idx", handle: nil, headers: Self.benign, downloader: d, token: 2)
        guard case .saved? = other.result else { return XCTFail("other-origin pair failed") }
        for path in ["/movie.idx", "/movie.sub"] {
            XCTAssertEqual(streamHeaders(in: try XCTUnwrap(b.hits(path: path).first)), [], "\(path) got a stream header")
        }

        let lonely = sideLoad("http://127.0.0.1:\(b.port)/lonely.idx", handle: nil, headers: Self.benign, downloader: d, token: 3)
        guard case .failed? = lonely.result else { return XCTFail("an .idx without its .sub was accepted") }
        XCTAssertTrue(b.hits(path: "/lonely.idx").isEmpty, "the .idx is not fetched once its .sub failed")
        let drained = expectation(description: "io drained")
        d.sync { drained.fulfill() }
        wait(for: [drained], timeout: 5)
        let left = ((try? FileManager.default.contentsOfDirectory(atPath: d.directory.path)) ?? []).filter { $0.hasPrefix("0-3") }
        XCTAssertEqual(left, [], "the failed pair left a file")
    }

    /// Code r3 P2 #1: a cancelled attempt finishing after its replacement committed never touches
    /// the replacement's files (each attempt stages its own parts; one guarded commit).
    func testACancelledAttemptNeverDeletesItsReplacementsPair() throws {
        let d = downloader()
        let remoteOld = URL(string: "http://127.0.0.1:\(b.port)/slow-movie.idx")!
        let local = d.localPath(generation: 0, serial: 1, remote: remoteOld)
        let oldDone = expectation(description: "old attempt")
        var oldResult: MPVSidecarDownloader.Result?
        d.fetch(.init(generation: 0, remote: remoteOld, stream: streamURL, headers: [:], localPath: local, fetchId: 1)) { _, r in
            oldResult = r; oldDone.fulfill()
        }
        XCTAssertTrue(b.waitForHit(path: "/slow-movie.idx", timeout: 5), "the old attempt's .sub is staged, its .idx in flight")
        let newDone = expectation(description: "replacement")
        var newResult: MPVSidecarDownloader.Result?
        d.fetch(.init(generation: 0, remote: URL(string: "http://127.0.0.1:\(b.port)/movie.idx")!, stream: streamURL,
                      headers: [:], localPath: local, fetchId: 2)) { _, r in newResult = r; newDone.fulfill() }
        wait(for: [newDone], timeout: 10)
        XCTAssertEqual(newResult, .saved(local))
        d.cancel(fetchId: 1)
        wait(for: [oldDone], timeout: 10)
        XCTAssertEqual(oldResult, .failed(.cancelled))
        let drained = expectation(description: "io drained")
        d.sync { drained.fulfill() }
        wait(for: [drained], timeout: 5)
        XCTAssertTrue(FileManager.default.fileExists(atPath: local), "the replacement's .idx was deleted")
        XCTAssertEqual(FileManager.default.contents(atPath: String(local.dropLast(4)) + ".sub"), HeaderLogServer.vobSubBody,
                       "the replacement's .sub was deleted or overwritten by the cancelled attempt")
        let parts = ((try? FileManager.default.contentsOfDirectory(atPath: d.directory.path)) ?? []).filter { $0.hasPrefix(".part") }
        XCTAssertEqual(parts, [], "the cancelled attempt left its staged part")
    }

    /// Code r3 P2 #2: a transfer longer than the inactivity timeout succeeds while bytes keep coming;
    /// a stall fails at the inactivity timeout.
    func testSlowProgressSucceedsAndAStallFails() throws {
        let d = downloader(firstByte: 5, stall: 1.5)
        let slow = sideLoad("http://127.0.0.1:\(b.port)/trickle.srt", handle: nil, headers: Self.benign, downloader: d, token: 1)
        guard case .saved(let path)? = slow.result else { return XCTFail("a progressing download failed: \(String(describing: slow.result))") }
        XCTAssertEqual(FileManager.default.contents(atPath: path)?.count, HeaderLogServer.trickleChunks * HeaderLogServer.trickleChunkBytes)
        let started = Date()
        let stalled = sideLoad("http://127.0.0.1:\(b.port)/stall.srt", handle: nil, headers: Self.benign, downloader: d, token: 2)
        XCTAssertEqual(stalled.result, .failed(.transport))
        XCTAssertLessThan(Date().timeIntervalSince(started), 5, "a stall must end at the inactivity timeout")
    }

    /// Code r5 P2 #2: a server that extracts the file before its first byte (here 3 s, past the
    /// 1.5 s stall limit) is waited for up to the first-byte limit; past that limit it fails.
    func testOnDemandExtractionIsWaitedForUpToTheFirstByteLimit() throws {
        let patient = downloader(firstByte: 5, stall: 1.5)
        let r = sideLoad("http://127.0.0.1:\(b.port)/extract.srt", handle: nil, headers: Self.benign, downloader: patient, token: 1)
        guard case .saved? = r.result else { return XCTFail("extraction was cut off: \(String(describing: r.result))") }
        let impatient = downloader(firstByte: 1.5, stall: 1.5)
        let late = sideLoad("http://127.0.0.1:\(b.port)/extract.srt", handle: nil, headers: Self.benign, downloader: impatient, token: 2)
        XCTAssertEqual(late.result, .failed(.transport))
    }

    func testBadResponsesFailAndLeaveNoFile() throws {
        let d = downloader()
        for (i, path) in ["/missing.srt", "/huge.srt", "/empty.srt"].enumerated() {
            let r = sideLoad("http://127.0.0.1:\(b.port)\(path)", handle: nil, headers: Self.benign, downloader: d,
                             token: UInt64(10 + i))
            guard case .failed(let failure)? = r.result else { XCTFail("\(path) accepted"); continue }
            XCTAssertEqual(failure, ["/missing.srt": .status, "/huge.srt": .tooLarge, "/empty.srt": .empty][path], path)
        }
        let settled = expectation(description: "io drained")
        d.sync { settled.fulfill() }
        wait(for: [settled], timeout: 5)
        let left = (try? FileManager.default.contentsOfDirectory(atPath: d.directory.path)) ?? []
        XCTAssertEqual(left, [], "a failed download left a file")
    }

    // MARK: Reconnect and leave ordering (design r3)

    func testADownloadFinishingAfterAReconnectWritesNothing() throws {
        let marker = MPVPlaybackMarker()
        let d = downloader(marker)
        let remote = URL(string: "http://127.0.0.1:\(b.port)/slow.srt")!
        let local = d.localPath(generation: 0, serial: 1, remote: remote)
        let done = expectation(description: "slow download")
        var result: MPVSidecarDownloader.Result?
        d.fetch(.init(generation: 0, remote: remote, stream: streamURL, headers: [:], localPath: local)) { _, r in
            result = r; done.fulfill()
        }
        XCTAssertTrue(b.waitForHit(path: "/slow.srt", timeout: 5))
        marker.advance()   // main decided the reconnect while the body was on its way
        wait(for: [done], timeout: 20)
        XCTAssertEqual(result, .failed(.cancelled))
        XCTAssertFalse(FileManager.default.fileExists(atPath: local))
        let left = (try? FileManager.default.contentsOfDirectory(atPath: d.directory.path)) ?? []
        XCTAssertEqual(left, [], "no part file left behind")
    }

    func testLeaveEndsADownloadWithNoCompletionAndRemovesTheDirectory() throws {
        let marker = MPVPlaybackMarker()
        let d = downloader(marker)
        // A finished copy first, so the directory exists.
        let warm = sideLoad("http://127.0.0.1:\(b.port)/warm.srt", handle: nil, headers: Self.benign, downloader: d, token: 1)
        guard case .saved(let path)? = warm.result else { return XCTFail("warm-up failed") }
        XCTAssertTrue(FileManager.default.fileExists(atPath: path))
        let remote = URL(string: "http://127.0.0.1:\(b.port)/slow.srt")!
        let never = expectation(description: "no completion after leave")
        never.isInverted = true
        d.fetch(.init(generation: 0, remote: remote, stream: streamURL, headers: [:],
                      localPath: d.localPath(generation: 0, serial: 2, remote: remote))) { _, _ in never.fulfill() }
        XCTAssertTrue(b.waitForHit(path: "/slow.srt", timeout: 5))
        marker.close()
        d.invalidate()
        wait(for: [never], timeout: 5)
        let drained = expectation(description: "io drained")
        d.sync { drained.fulfill() }
        wait(for: [drained], timeout: 5)
        XCTAssertFalse(FileManager.default.fileExists(atPath: d.directory.path), "directory survived the leave")
        // A fetch after the leave does nothing at all.
        let after = expectation(description: "no fetch after leave")
        after.isInverted = true
        d.fetch(.init(generation: 0, remote: remote, stream: streamURL, headers: [:], localPath: path)) { _, _ in
            after.fulfill()
        }
        wait(for: [after], timeout: 1)
    }

    /// The draining-slot acceptance condition (spec §3): an in-core `sub-add` still fetching when the
    /// file is replaced answers, and adds no track to the replacement.
    func testASlowInCoreSubAddAcrossLoadfileReplaceAddsNothingToTheNewFile() throws {
        let h = try makeHandle(headers: [:])
        let id: UInt64 = MPVSubtitleSideLoadQueue.replyTag | 99
        XCTAssertEqual(commandAsync(h, id, ["sub-add", "http://127.0.0.1:\(b.port)/slow.srt", "auto", "t", "en"]), 0)
        XCTAssertTrue(b.waitForHit(path: "/slow.srt", timeout: 5))
        XCTAssertEqual(commandAsync(h, 7, ["loadfile", try fixture().path, "replace"]), 0)
        var replied = false, loaded = false
        pump(h, seconds: 20) { ev in
            if ev.event_id == MPV_EVENT_COMMAND_REPLY, ev.reply_userdata == id { replied = true }
            if ev.event_id == MPV_EVENT_FILE_LOADED { loaded = true }
            return replied && loaded
        }
        XCTAssertTrue(replied, "mpv never answered the old sub-add (the draining slot would never free)")
        XCTAssertTrue(loaded)
        pump(h, seconds: 4)   // past the server's delay
        XCTAssertEqual(externalSubtitleCount(h), 0, "the old sub-add landed on the replacement file")
    }
}

/// A tiny HTTP/1.1 server on 127.0.0.1 for the tests above: logs each request's path and headers
/// (names lowercased) and answers by path. One request per connection.
final class HeaderLogServer: @unchecked Sendable {
    struct Hit { let path: String; let headers: [String: String] }

    private let listener: NWListener
    private let queue = DispatchQueue(label: "test.header-log-server")
    private let lock = NSLock()
    private var log: [Hit] = []
    private(set) var port: UInt16 = 0
    var redirectTarget: () -> String = { "/" }
    var challengeRedirectTarget: () -> String = { "/" }
    var cookieRedirectTarget: () -> String = { "/" }
    static let basicUserPw = "Basic dXNlcjpwdw=="   // user:pw (fake)
    static let bigBytes: Int64 = 9 * 1024 * 1024
    static let trickleChunks = 6
    static let trickleChunkBytes = 1000
    static let vobSubBody = Data([0x00, 0x00, 0x01, 0xBA] + [UInt8](repeating: 0x5A, count: 2044))

    init() throws {
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: params)
        let ready = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { state in
            if case .ready = state { ready.signal() }
            if case .failed = state { ready.signal() }
        }
        listener.newConnectionHandler = { [weak self] connection in self?.accept(connection) }
        listener.start(queue: queue)
        _ = ready.wait(timeout: .now() + 5)
        port = listener.port?.rawValue ?? 0
        if port == 0 { throw NSError(domain: "HeaderLogServer", code: 1) }
    }

    func stop() { listener.cancel() }

    var hits: [Hit] { lock.withLock { log } }
    func hits(path: String) -> [Hit] { hits.filter { $0.path == path } }

    func waitForHit(path: String, timeout: TimeInterval) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if !hits(path: path).isEmpty { return true }
            Thread.sleep(forTimeInterval: 0.05)
        }
        return false
    }

    private func accept(_ connection: NWConnection) {
        connection.start(queue: queue)
        receive(connection, buffer: Data())
    }

    private func receive(_ connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, complete, error in
            guard let self else { return }
            var buffer = buffer
            if let data { buffer.append(data) }
            if let end = buffer.range(of: Data("\r\n\r\n".utf8)) {
                self.respond(connection, head: String(decoding: buffer[..<end.lowerBound], as: UTF8.self))
            } else if complete || error != nil {
                connection.cancel()
            } else {
                self.receive(connection, buffer: buffer)
            }
        }
    }

    /// `/trickle.srt`: 6 chunks 0.7 s apart (4 s in all). `/stall.srt`: one chunk, then silence.
    private func streamSlowly(_ connection: NWConnection, stall: Bool) {
        let total = Self.trickleChunks * Self.trickleChunkBytes
        let head = "HTTP/1.1 200 OK\r\nContent-Type: application/x-subrip\r\nContent-Length: \(total)\r\nConnection: close\r\n\r\n"
        connection.send(content: Data(head.utf8), completion: .contentProcessed { _ in })
        let chunk = Data(repeating: 0x41, count: Self.trickleChunkBytes)
        for i in 0..<(stall ? 1 : Self.trickleChunks) {
            queue.asyncAfter(deadline: .now() + 0.7 * Double(i)) {
                connection.send(content: chunk, completion: .contentProcessed { _ in })
            }
        }
        queue.asyncAfter(deadline: .now() + (stall ? 6 : 0.7 * Double(Self.trickleChunks) + 0.5)) { connection.cancel() }
    }

    private func respond(_ connection: NWConnection, head: String) {
        var lines = head.components(separatedBy: "\r\n")
        let requestLine = lines.removeFirst().split(separator: " ")
        let path = requestLine.count > 1 ? String(requestLine[1]).components(separatedBy: "?")[0] : "/"
        var headers: [String: String] = [:]
        for line in lines {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        lock.withLock { log.append(Hit(path: path, headers: headers)) }

        let srt = Data("1\n00:00:00,500 --> 00:00:02,000\nLoopback line\n\n".utf8)
        var status = 200, extra: [String] = [], body = srt, delay = 0.0, declaredLength: Int?
        switch path {
        case "/redirect.srt": status = 302; extra = ["Location: \(redirectTarget())"]; body = Data()
        case "/set-cookie.srt": extra = ["Set-Cookie: session=fake-cookie; Path=/"]
        case "/challenge.srt":
            if headers["authorization"] != Self.basicUserPw {
                status = 401; extra = ["WWW-Authenticate: Basic realm=\"test\""]; body = Data("no".utf8)
            }
        case "/redirect-challenge.srt": status = 302; extra = ["Location: \(challengeRedirectTarget())"]; body = Data()
        case "/cookie-hop.srt":
            status = 302; body = Data()
            extra = ["Set-Cookie: hop=fake-hop; Path=/", "Location: \(cookieRedirectTarget())"]
        case "/needs-cookie.srt":
            if !(headers["cookie"] ?? "").contains("hop=fake-hop") { status = 403; body = Data("no cookie".utf8) }
        case "/movie.idx": body = Data("# VobSub index file, v7 (do not modify this line!)\nsize: 720x480\nid: en, index: 0\ntimestamp: 00:00:00:500, filepos: 000000000\n".utf8)
        case "/movie.sub": body = Self.vobSubBody
        case "/lonely.sub": status = 404; body = Data("not found".utf8)
        case "/big.srt":
            var big = Data(count: Int(Self.bigBytes))
            big.replaceSubrange(0..<srt.count, with: srt)
            body = big
        case "/missing.srt": status = 404; body = Data("not found".utf8)
        case "/empty.srt": body = Data()
        case "/huge.srt": declaredLength = Int(MPVSidecarFetchCheck.maxBytes) + 1
        case "/slow.srt", "/slow-movie.idx", "/extract.srt": delay = 3
        case "/trickle.srt", "/stall.srt":
            return streamSlowly(connection, stall: path == "/stall.srt")
        default: break
        }
        let reason = [200: "OK", 302: "Found", 401: "Unauthorized", 404: "Not Found"][status] ?? "Status"
        var response = "HTTP/1.1 \(status) \(reason)\r\nContent-Type: application/x-subrip\r\n"
        response += "Content-Length: \(declaredLength ?? body.count)\r\nConnection: close\r\n"
        for line in extra { response += line + "\r\n" }
        response += "\r\n"
        let payload = Data(response.utf8) + body
        queue.asyncAfter(deadline: .now() + delay) {
            connection.send(content: payload, completion: .contentProcessed { _ in
                if declaredLength == nil { connection.cancel() }
            })
            if declaredLength != nil {
                self.queue.asyncAfter(deadline: .now() + 2) { connection.cancel() }
            }
        }
    }
}
