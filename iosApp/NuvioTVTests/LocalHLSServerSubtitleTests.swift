import XCTest
@testable import NuvioTV

/// P4 (B17, C-1, C-2): late subtitle renditions, the rebuild's start offset and the audio DEFAULT
/// following the selected track — all on the rendered master, no listener needed.
final class LocalHLSServerSubtitleTests: XCTestCase {
    private func map() throws -> SegmentMap {
        let kf: [Int64] = stride(from: 0, to: 20_000, by: 2_000).map { Int64($0) }
        return try XCTUnwrap(SegmentMap.build(keyframeTicks: kf, timeBaseNum: 1, timeBaseDen: 1000,
                                              totalDurationSec: 20, segDurSec: 4))
    }
    private let sig = VideoSignaling(codecs: "avc1.640028", supplementalCodecs: nil, videoRange: "SDR",
                                     width: 1920, height: 1080, frameRate: 24)
    private let english = SubtitleRendition(index: 0, name: "English", language: "en",
                                            source: .remote(URL(string: "https://subs.example.com/a.srt")!))
    private let audio = [
        AudioRendition(streamIndex: 1, name: "English", language: "en", channels: 2, codecToken: "mp4a.40.2", isDefault: true),
        AudioRendition(streamIndex: 2, name: "French", language: "fr", channels: 2, codecToken: "mp4a.40.2", isDefault: false),
    ]

    private func server(selected: Int? = nil) throws -> LocalHLSServer {
        LocalHLSServer(rootDir: FileManager.default.temporaryDirectory, map: try map(), signaling: sig,
                       audioRenditions: audio, selectedAudio: { selected }, bandwidth: 8_000_000,
                       subtitles: [english], subtitleFlags: [.legacy],
                       producingInfo: { (1, nil, false) }, requestReposition: { _ in })
    }

    private func mediaLines(_ master: String, type: String) -> [String] {
        master.components(separatedBy: "\n").filter { $0.hasPrefix("#EXT-X-MEDIA:TYPE=\(type)") }
    }

    func testSetSubtitlesAppendsAndKeepsExistingLines() throws {
        let s = try server()
        let before = try XCTUnwrap(s.renderedMasterPlaylist())
        let late = SubtitleRendition(index: 1, name: "German", language: "de",
                                     source: .remote(URL(string: "https://subs.example.com/b.srt")!))
        s.setSubtitles([english, late], flags: [.legacy, SubtitleRenditionFlags(autoselect: true, isDefault: false)])
        let after = try XCTUnwrap(s.renderedMasterPlaylist())
        let oldLines = mediaLines(before, type: "SUBTITLES")
        let newLines = mediaLines(after, type: "SUBTITLES")
        XCTAssertEqual(newLines.count, oldLines.count + 1)
        XCTAssertEqual(Array(newLines.prefix(oldLines.count)), oldLines)
        XCTAssertTrue(newLines.last?.contains("NAME=\"German\"") == true)
        XCTAssertTrue(newLines.last?.contains("sub-1.m3u8") == true)
        XCTAssertNotNil(s.renderedPlaylist(named: "sub-1.m3u8"))
    }

    func testStartOffset() throws {
        let s = try server()
        let plain = try XCTUnwrap(s.renderedMasterPlaylist())
        s.setStartOffset(312.5)
        let lines = try XCTUnwrap(s.renderedMasterPlaylist()).components(separatedBy: "\n")
        let v = try XCTUnwrap(lines.firstIndex { $0.hasPrefix("#EXT-X-VERSION") })
        XCTAssertEqual(lines[v + 1], "#EXT-X-START:TIME-OFFSET=312.500,PRECISE=YES")
        s.setStartOffset(nil)
        XCTAssertEqual(s.renderedMasterPlaylist(), plain)
    }

    func testAudioDefaultFollowsSelection() throws {
        let second = mediaLines(try XCTUnwrap(try server(selected: 2).renderedMasterPlaylist()), type: "AUDIO")
        XCTAssertTrue(second.first { $0.contains("NAME=\"French\"") }?.contains("DEFAULT=YES") == true)
        XCTAssertTrue(second.first { $0.contains("NAME=\"English\"") }?.contains("DEFAULT=NO") == true)
        let unknown = mediaLines(try XCTUnwrap(try server(selected: nil).renderedMasterPlaylist()), type: "AUDIO")
        XCTAssertTrue(unknown.first { $0.contains("NAME=\"English\"") }?.contains("DEFAULT=YES") == true)
        XCTAssertTrue(unknown.first { $0.contains("NAME=\"French\"") }?.contains("DEFAULT=NO") == true)
    }

    // MARK: - S5: a known subtitle body never answers 404 (live loopback)

    /// An ASS file: the existing converter rejects it (no `-->` line).
    private let assBody = Data("[Script Info]\nScriptType: v4.00+\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello\n".utf8)
    /// A real body longer than 21 bytes, so `bytes=20-` is a valid range on it.
    private let srtBody = Data("1\n00:00:01,000 --> 00:00:02,000\nHello there\n".utf8)
    private let tabSettingsVTT = Data("WEBVTT\n\n00:01.000 --> 00:02.000\talign:start\nHello\n".utf8)
    private let emptyVTT = Data("WEBVTT\n\n".utf8)

    /// A live server with the English rendition (index 0) whose subtitle fetch is `fetch`.
    private func liveServer(_ fetch: SubtitleFetchScript) throws -> (LocalHLSServer, URL) {
        let s = LocalHLSServer(rootDir: FileManager.default.temporaryDirectory, map: try map(), signaling: sig,
                               bandwidth: 8_000_000, subtitles: [english], subtitleFlags: [.legacy],
                               producingInfo: { (1, nil, false) }, requestReposition: { _ in },
                               subtitleFetch: fetch.fetch)
        let started = expectation(description: "server up")
        var master: URL?
        s.start(masterName: "master.m3u8") { url in master = url; started.fulfill() }
        wait(for: [started], timeout: 5)
        return (s, try XCTUnwrap(master).deletingLastPathComponent())
    }

    /// One request against the loopback server; waits for the answer.
    private func request(_ base: URL, _ name: String, method: String = "GET", range: String? = nil,
                         timeout: TimeInterval = 8) throws -> (status: Int, headers: [AnyHashable: Any], body: Data) {
        var req = URLRequest(url: base.appendingPathComponent(name), timeoutInterval: timeout)
        req.httpMethod = method
        if let range { req.setValue(range, forHTTPHeaderField: "Range") }
        let box = AnswerBox()
        let done = expectation(description: "\(method) \(name)")
        URLSession.shared.dataTask(with: req) { data, response, _ in
            box.set(response as? HTTPURLResponse, data)
            done.fulfill()
        }.resume()
        wait(for: [done], timeout: timeout + 2)
        let (response, data) = box.get()
        let http = try XCTUnwrap(response, "no HTTP answer for \(method) \(name)")
        return (http.statusCode, http.allHeaderFields, data ?? Data())
    }

    /// Starts a GET in the background (for held fetches); the returned expectation fulfils when it
    /// is answered, and the box holds the answer.
    private func startRequest(_ base: URL, _ name: String) -> (XCTestExpectation, AnswerBox, URLSessionDataTask) {
        let box = AnswerBox()
        let done = expectation(description: "GET \(name)")
        let task = URLSession.shared.dataTask(with: URLRequest(url: base.appendingPathComponent(name), timeoutInterval: 8)) { data, response, _ in
            box.set(response as? HTTPURLResponse, data)
            done.fulfill()
        }
        task.resume()
        return (done, box, task)
    }

    private func header(_ headers: [AnyHashable: Any], _ key: String) -> String? {
        headers.first { ($0.key as? String)?.lowercased() == key.lowercased() }?.value as? String
    }

    /// Waits until the script holds `count` fetches.
    private func waitHeld(_ fetch: SubtitleFetchScript, _ count: Int, timeout: TimeInterval = 5) {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end, fetch.heldCount < count { Thread.sleep(forTimeInterval: 0.02) }
        XCTAssertEqual(fetch.heldCount, count, "fetches held")
    }

    #if DEBUG
    /// Waits until the server's GET wire record for `index` is `expected` (it is written when the
    /// body send completes, which can trail the client seeing the answer).
    private func assertWire(_ s: LocalHLSServer, _ expected: String, index: Int = 0, timeout: TimeInterval = 3,
                            file: StaticString = #filePath, line: UInt = #line) {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end, s.subtitleWireLog()[index] != expected { Thread.sleep(forTimeInterval: 0.02) }
        XCTAssertEqual(s.subtitleWireLog()[index], expected, "GET wire record", file: file, line: line)
    }
    #endif

    func testUnconvertibleGetAnswers200EmptyVTT() throws {
        let fetch = SubtitleFetchScript(results: [(200, assBody)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let answer = try request(base, "sub-0.vtt")
        XCTAssertEqual(answer.status, 200)
        XCTAssertEqual(header(answer.headers, "Content-Type"), "text/vtt")
        XCTAssertEqual(answer.body, emptyVTT)
        XCTAssertEqual(header(answer.headers, "Content-Length"), "8")
        #if DEBUG
        assertWire(s, "GET:200:8:empty:unconvertible")
        #endif
    }

    func testUnconvertibleHeadAnswers200NoBody() throws {
        let fetch = SubtitleFetchScript(results: [(200, assBody)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let answer = try request(base, "sub-0.vtt", method: "HEAD")
        XCTAssertEqual(answer.status, 200)
        XCTAssertEqual(header(answer.headers, "Content-Type"), "text/vtt")
        XCTAssertEqual(header(answer.headers, "Content-Length"), "8")
        XCTAssertTrue(answer.body.isEmpty)
    }

    #if DEBUG
    /// A HEAD is recorded apart from the GETs: a HEAD followed by no GET leaves no GET record.
    func testHeadWithoutGetLeavesNoGetRecord() throws {
        let fetch = SubtitleFetchScript(results: [(200, assBody)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        XCTAssertEqual(try request(base, "sub-0.vtt", method: "HEAD").status, 200)
        let end = Date().addingTimeInterval(3)
        while Date() < end, s.subtitleHeadWireLog()[0] == nil { Thread.sleep(forTimeInterval: 0.02) }
        XCTAssertEqual(s.subtitleHeadWireLog()[0], "HEAD:200:8:empty:unconvertible")
        Thread.sleep(forTimeInterval: 0.2)
        XCTAssertNil(s.subtitleWireLog()[0], "a HEAD must never stand in for a GET record")
    }
    /// An unknown index is answered as before (404) and never writes a wire record, whatever the
    /// method: a HEAD for it can never show up as a GET.
    func testUnknownIndexHeadLeavesNoRecord() throws {
        let fetch = SubtitleFetchScript(results: [(200, srtBody)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        XCTAssertEqual(try request(base, "sub-7.vtt", method: "HEAD").status, 404)
        XCTAssertEqual(try request(base, "sub-7.vtt").status, 404)
        Thread.sleep(forTimeInterval: 0.2)
        XCTAssertNil(s.subtitleWireLog()[7])
        XCTAssertNil(s.subtitleHeadWireLog()[7])
        XCTAssertEqual(s.subtitleWireHistory(index: 7), [])
        XCTAssertEqual(fetch.fetchCount, 0)
    }

    /// Two first requests held, released as a transport failure and then as an ASS body: each GET
    /// record names its own request's reason (asserted through the ordered GET history), not
    /// whatever the shared latch holds when the send starts.
    func testHeldFailuresRecordTheirOwnReasons() throws {
        let fetch = SubtitleFetchScript(hold: true)
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let (firstDone, first, _) = startRequest(base, "sub-0.vtt")
        waitHeld(fetch, 1)
        let (secondDone, second, _) = startRequest(base, "sub-0.vtt")
        waitHeld(fetch, 2)
        fetch.release(0, status: 0, data: nil)
        wait(for: [firstDone], timeout: 5)
        waitHistory(s, count: 1)
        fetch.release(1, status: 200, data: assBody)
        wait(for: [secondDone], timeout: 5)
        waitHistory(s, count: 2)
        XCTAssertEqual(first.get().1, emptyVTT)
        XCTAssertEqual(second.get().1, emptyVTT)
        XCTAssertEqual(s.subtitleWireHistory(index: 0),
                       ["GET:200:8:empty:transport", "GET:200:8:empty:unconvertible"])
    }

    private func waitHistory(_ s: LocalHLSServer, count: Int, timeout: TimeInterval = 3) {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end, s.subtitleWireHistory(index: 0).count < count { Thread.sleep(forTimeInterval: 0.02) }
    }
    #endif

    func testTransportErrorAnswersEmpty() throws {
        let fetch = SubtitleFetchScript(results: [(0, nil)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let answer = try request(base, "sub-0.vtt")
        XCTAssertEqual(answer.status, 200)
        XCTAssertEqual(answer.body, emptyVTT)
        #if DEBUG
        assertWire(s, "GET:200:8:empty:transport")
        #endif
    }

    func testHttp404SourceAnswersEmpty() throws {
        let fetch = SubtitleFetchScript(results: [(404, Data("Not found".utf8))])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let answer = try request(base, "sub-0.vtt")
        XCTAssertEqual(answer.status, 200)
        XCTAssertEqual(answer.body, emptyVTT)
        #if DEBUG
        assertWire(s, "GET:200:8:empty:http404")
        #endif
    }

    func testLatchedFailureAnswersEmptyWithoutRefetch() throws {
        let fetch = SubtitleFetchScript(results: [(200, assBody), (200, srtBody)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        XCTAssertEqual(try request(base, "sub-0.vtt").body, emptyVTT)
        let second = try request(base, "sub-0-g3.vtt")
        XCTAssertEqual(second.status, 200)
        XCTAssertEqual(second.body, emptyVTT)
        XCTAssertEqual(fetch.fetchCount, 1, "a latched failure never refetches")
    }

    func testUnknownIndexStill404() throws {
        let fetch = SubtitleFetchScript(results: [(200, srtBody)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        XCTAssertEqual(try request(base, "sub-7.vtt").status, 404)
        XCTAssertEqual(try request(base, "sub-x.vtt").status, 404)
        XCTAssertEqual(fetch.fetchCount, 0)
    }

    /// The empty answer follows the same response rules as a real body: the 200/206 choice and
    /// Content-Range follow the body's own length.
    func testRangeAgainstBothLengths() throws {
        let realVTT = try XCTUnwrap(SubtitleVTT.webVTT(from: srtBody, stripSdh: false))
        XCTAssertGreaterThanOrEqual(Data(realVTT.utf8).count, 21, "fixture premise: the real body is at least 21 bytes")

        let failing = SubtitleFetchScript(results: [(200, assBody)])
        let (s1, base1) = try liveServer(failing)
        let emptyHead = try request(base1, "sub-0.vtt", range: "bytes=0-3")
        XCTAssertEqual(emptyHead.status, 206)
        XCTAssertEqual(emptyHead.body, Data("WEBV".utf8))
        XCTAssertEqual(header(emptyHead.headers, "Content-Range"), "bytes 0-3/8")
        let emptyTail = try request(base1, "sub-0.vtt", range: "bytes=20-")
        XCTAssertEqual(emptyTail.status, 200, "a range past the 8-byte body gets the whole body")
        XCTAssertEqual(emptyTail.body, emptyVTT)
        s1.stop()

        let working = SubtitleFetchScript(results: [(200, srtBody)])
        let (s2, base2) = try liveServer(working)
        defer { s2.stop() }
        let realBytes = Data(realVTT.utf8)
        let realHead = try request(base2, "sub-0.vtt", range: "bytes=0-3")
        XCTAssertEqual(realHead.status, 206)
        XCTAssertEqual(realHead.body, realBytes.subdata(in: 0..<4))
        let realTail = try request(base2, "sub-0.vtt", range: "bytes=20-")
        XCTAssertEqual(realTail.status, 206)
        XCTAssertEqual(realTail.body, realBytes.subdata(in: 20..<realBytes.count))
        XCTAssertEqual(header(realTail.headers, "Content-Range"), "bytes 20-\(realBytes.count - 1)/\(realBytes.count)")
    }

    func testTabSettingsVTTServedUnchanged() throws {
        let fetch = SubtitleFetchScript(results: [(200, tabSettingsVTT)])
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let expected = try XCTUnwrap(SubtitleVTT.webVTT(from: tabSettingsVTT))
        let answer = try request(base, "sub-0.vtt")
        XCTAssertEqual(answer.status, 200)
        XCTAssertEqual(answer.body, Data(expected.utf8))
        XCTAssertEqual(try request(base, "sub-0.vtt").body, Data(expected.utf8), "the cached body is the same bytes")
        #if DEBUG
        assertWire(s, "GET:200:\(Data(expected.utf8).count):vtt:ok")
        #endif
    }

    /// Two concurrent first requests whose fetches complete success first, then failure: the
    /// failure never replaces the cached body.
    func testSuccessThenFailureKeepsBody() throws {
        let fetch = SubtitleFetchScript(hold: true)
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let expected = try XCTUnwrap(SubtitleVTT.webVTT(from: srtBody, stripSdh: false))
        // Ordered: the second request starts only once the first one's fetch is held, so release(0)
        // is always the first request's fetch.
        let (firstDone, first, _) = startRequest(base, "sub-0.vtt")
        waitHeld(fetch, 1)
        let (secondDone, second, _) = startRequest(base, "sub-0.vtt")
        waitHeld(fetch, 2)
        fetch.release(0, status: 200, data: srtBody)
        wait(for: [firstDone], timeout: 5)
        fetch.release(1, status: 200, data: assBody)
        wait(for: [secondDone], timeout: 5)
        XCTAssertEqual(first.get().1, Data(expected.utf8))
        XCTAssertEqual(second.get().1, Data(expected.utf8), "a later failure answers the cached body")
        let third = try request(base, "sub-0.vtt")
        XCTAssertEqual(third.body, Data(expected.utf8))
        XCTAssertEqual(fetch.fetchCount, 2)
    }

    /// The same two fetches completing failure first, then success: the success caches and every
    /// later request gets the real body.
    func testFailureThenSuccessServesBody() throws {
        let fetch = SubtitleFetchScript(hold: true)
        let (s, base) = try liveServer(fetch)
        defer { s.stop() }
        let expected = try XCTUnwrap(SubtitleVTT.webVTT(from: srtBody, stripSdh: false))
        // Ordered: the second request starts only once the first one's fetch is held, so release(0)
        // is always the first request's fetch.
        let (firstDone, first, _) = startRequest(base, "sub-0.vtt")
        waitHeld(fetch, 1)
        let (secondDone, second, _) = startRequest(base, "sub-0.vtt")
        waitHeld(fetch, 2)
        fetch.release(0, status: 0, data: nil)
        wait(for: [firstDone], timeout: 5)
        fetch.release(1, status: 200, data: srtBody)
        wait(for: [secondDone], timeout: 5)
        XCTAssertEqual(first.get().1, emptyVTT)
        XCTAssertEqual(second.get().1, Data(expected.utf8))
        let third = try request(base, "sub-0.vtt")
        XCTAssertEqual(third.status, 200)
        XCTAssertEqual(third.body, Data(expected.utf8))
        XCTAssertEqual(fetch.fetchCount, 2, "the success cleared the latch; nothing refetched")
    }

    func testCompletionAfterStopDoesNotCrash() throws {
        let fetch = SubtitleFetchScript(hold: true)
        let (s, base) = try liveServer(fetch)
        let (cancelled, _, task) = startRequest(base, "sub-0.vtt")
        waitHeld(fetch, 1)
        task.cancel()
        wait(for: [cancelled], timeout: 5)       // URLSession reports the cancellation
        s.stop()
        Thread.sleep(forTimeInterval: 0.2)
        fetch.release(0, status: 200, data: srtBody)
        Thread.sleep(forTimeInterval: 0.3)
        // Reaching here without a crash is the assertion.
        XCTAssertEqual(fetch.fetchCount, 1)
    }

    // MARK: - GitHub issue 46: no track is announced as forced

    private func embedded(_ sink: Int, _ name: String, _ language: String?, forced: Bool = false) -> SubtitleRendition {
        SubtitleRendition(index: sink, name: name, language: language, source: .embedded(sink: sink), forced: forced)
    }

    private func flags(_ tracks: [SubtitleRendition], _ plan: NativeSubtitleAnnouncement.Plan, taken: Bool = false) -> [SubtitleRenditionFlags] {
        NativeSubtitleAnnouncement.flags(for: tracks.map { ($0.language, $0.forced) }, plan: plan, defaultTaken: taken, matches: { $0 == $1 })
    }

    private let everyPlan: [NativeSubtitleAnnouncement.Plan] = [
        .init(subtitlesOff: true), .init(targets: ["en"]),
        .init(targets: ["en"], leaveToPlayer: true), .init(targets: ["en"], forcedOnly: true),
    ]

    private func field(_ key: String, _ line: String) -> String? {
        line.components(separatedBy: ",").first { $0.hasPrefix(key + "=") }.map { String($0.dropFirst(key.count + 1)).replacingOccurrences(of: "\"", with: "") }
    }

    /// Slot 0 of each rendition: the delay slots repeat the line under a suffixed name.
    private func firstSlotLines(_ s: LocalHLSServer) throws -> [String] {
        mediaLines(try XCTUnwrap(s.renderedMasterPlaylist()), type: "SUBTITLES")
            .filter { !(field("NAME", $0) ?? "").contains(LocalHLSServer.slotNameSuffix) }
    }

    func testAForcedTrackIsAnOrdinaryOneAndComesLast() throws {
        // Two tracks of one language, the forced one first in the file.
        let tracks = [embedded(0, "English (Forced)", "en", forced: true), embedded(1, "English", "en"), embedded(2, "French", "fr")]
        for plan in everyPlan {
            let wanted = flags(tracks, plan)
            let s = try server()
            s.setSubtitles(tracks, flags: wanted)
            XCTAssertFalse(try XCTUnwrap(s.renderedMasterPlaylist()).contains("FORCED=YES"))
            let lines = try firstSlotLines(s)
            XCTAssertEqual(lines.map { field("NAME", $0) }, ["English", "French", "English (Forced)"])
            XCTAssertEqual(lines.map { field("URI", $0) }, ["esub-1.m3u8", "esub-2.m3u8", "esub-0.m3u8"])
            for (line, i) in zip(lines, [1, 2, 0]) {
                XCTAssertEqual(field("DEFAULT", line), wanted[i].isDefault ? "YES" : "NO")
                XCTAssertEqual(field("AUTOSELECT", line), wanted[i].autoselect ? "YES" : "NO")
            }
        }
    }

    func testLateFilesKeepOneDefaultAndTheForcedTrackLast() throws {
        let first = [embedded(0, "English (Forced)", "en", forced: true), embedded(1, "English", "en")]
        let late = SubtitleRendition(index: 2, name: "English 2", language: "en", source: .remote(URL(string: "https://subs.example.com/b.srt")!))
        for plan in everyPlan {
            let served = flags(first, plan)
            let s = try server()
            s.setSubtitles(first + [late], flags: served + flags([late], plan, taken: served.contains(where: \.isDefault)))
            let master = try XCTUnwrap(s.renderedMasterPlaylist())
            XCTAssertFalse(master.contains("FORCED=YES"))
            let lines = try firstSlotLines(s)
            XCTAssertEqual(lines.map { field("URI", $0) }, ["esub-1.m3u8", "sub-2.m3u8", "esub-0.m3u8"])
            XCTAssertEqual(lines.filter { $0.contains("DEFAULT=YES") }.count, plan.subtitlesOff || plan.leaveToPlayer ? 0 : 1)
            // A forced track may start by itself only when the app starts it.
            XCTAssertEqual(field("AUTOSELECT", try XCTUnwrap(lines.last)), plan.forcedOnly ? "YES" : "NO")
        }
    }

    /// Without a forced track the lines are the ones written before issue 46; only the forced-only plan differs.
    func testLinesWithoutAForcedTrack() throws {
        let tracks = [embedded(0, "English", "en"), embedded(1, "French", "fr")]
        func lines(_ english: String, _ french: String) -> [String] {
            ["#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"English\",\(english),FORCED=NO,LANGUAGE=\"en\",URI=\"esub-0.m3u8\"",
             "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"French\",\(french),FORCED=NO,LANGUAGE=\"fr\",URI=\"esub-1.m3u8\""]
        }
        let none = "DEFAULT=NO,AUTOSELECT=NO", may = "DEFAULT=NO,AUTOSELECT=YES", start = "DEFAULT=YES,AUTOSELECT=YES"
        for (plan, wanted) in zip(everyPlan, [lines(none, none), lines(start, none), lines(may, may), lines(none, none)]) {
            let master = try map().masterPlaylist(signaling: sig, bandwidth: 1, subtitles: tracks, subtitleFlags: flags(tracks, plan))
            XCTAssertEqual(mediaLines(master, type: "SUBTITLES"), wanted)
        }
    }
}

/// S5: a scripted subtitle fetch. Scripted results answer in order (asynchronously, as URLSession
/// does); with `hold` every completion is kept until `release(_:status:data:)`.
private final class SubtitleFetchScript: @unchecked Sendable {
    private let lock = NSLock()
    private var results: [(Int, Data?)]
    private let hold: Bool
    private var held: [@Sendable (Int, Data?) -> Void] = []
    private var count = 0

    init(results: [(Int, Data?)] = [], hold: Bool = false) {
        self.results = results
        self.hold = hold
    }

    var fetch: @Sendable (URL, @escaping @Sendable (Int, Data?) -> Void) -> Void {
        { [self] _, done in self.handle(done) }
    }

    var fetchCount: Int { lock.lock(); defer { lock.unlock() }; return count }
    var heldCount: Int { lock.lock(); defer { lock.unlock() }; return held.count }

    private func handle(_ done: @escaping @Sendable (Int, Data?) -> Void) {
        lock.lock()
        count += 1
        if hold {
            held.append(done)
            lock.unlock()
            return
        }
        let next: (Int, Data?) = results.isEmpty ? (0, nil) : results.removeFirst()
        lock.unlock()
        let status = next.0, data = next.1
        DispatchQueue.global().async { done(status, data) }
    }

    func release(_ index: Int, status: Int, data: Data?) {
        lock.lock()
        let done = held[index]
        lock.unlock()
        done(status, data)
    }
}

/// One loopback answer, written from URLSession's queue and read by the test.
private final class AnswerBox: @unchecked Sendable {
    private let lock = NSLock()
    private var response: HTTPURLResponse?
    private var data: Data?
    func set(_ response: HTTPURLResponse?, _ data: Data?) { lock.lock(); self.response = response; self.data = data; lock.unlock() }
    func get() -> (HTTPURLResponse?, Data?) { lock.lock(); defer { lock.unlock() }; return (response, data) }
}
