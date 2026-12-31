import XCTest
@testable import NuvioTV

/// O1s S-T5 (r1 #8): the Top Shelf updater writes nothing a session queued once that session ended,
/// and the session end leaves an empty snapshot.
@MainActor
final class TopShelfUpdaterSessionTests: XCTestCase {
    private var probes: [String] = []

    private func updater() -> TopShelfUpdater {
        let updater = TopShelfUpdater()
        updater.probe = { [weak self] in self?.probes.append($0) }
        return updater
    }

    /// A hop queued under session A that lands after A ended runs nothing (S3, S-T2 survivor half).
    func testAHopQueuedBeforeTheEndRunsNothingAfterIt() {
        let a = SessionFixtures.session()
        a.start()
        let hop = a.generation
        var ran = 0
        updater().hop(hop) { ran += 1 }
        XCTAssertEqual(ran, 1, "current: the hop runs")
        a.end()
        updater().hop(hop) { ran += 1 }
        XCTAssertEqual(ran, 1, "after the end: nothing runs")
        let b = SessionFixtures.session(2, profile: "q")
        b.start()
        updater().hop(hop) { ran += 1 }
        XCTAssertEqual(ran, 1, "under the next session: still nothing (a callback of n writes nothing under n+1)")
        b.end()
    }

    /// A debounce armed under A fires after B started: it builds no snapshot (an S4 end is the same).
    func testADebounceArmedUnderOneSessionWritesNothingUnderTheNext() async throws {
        let sut = updater()
        let a = SessionFixtures.session()
        a.start()
        sut.generation = a.generation
        sut.scheduleWrite()
        a.end()
        let b = SessionFixtures.session(2, profile: "q")
        b.start()
        try await Task.sleep(for: .milliseconds(800))
        XCTAssertEqual(probes, [], "A's debounce must not build or write a snapshot under B")
        b.end()
    }

    /// The session end cancels a pending debounce and writes one empty snapshot.
    func testTheSessionEndCancelsTheDebounceAndWritesEmpty() async throws {
        let sut = updater()
        let a = SessionFixtures.session()
        a.start()
        sut.generation = a.generation
        sut.scheduleWrite()
        sut.sessionEnded()
        a.end()
        try await Task.sleep(for: .milliseconds(800))
        XCTAssertEqual(probes, ["write 0"], "no snapshot build, exactly the empty write")
    }

    /// Sign-out from the picker (no session, updater stopped) still writes empty.
    func testSignOutFromThePickerWritesEmpty() {
        updater().clearForSignOut()
        XCTAssertEqual(probes, ["write 0"])
    }

    /// The start arms and captures the generation; the end's empty write comes before the next start.
    func testStartCapturesTheGeneration() {
        let sut = updater()
        let a = SessionFixtures.session()
        a.start()
        sut.sessionStarted(generation: a.generation)
        XCTAssertEqual(sut.generation, a.generation)
        sut.sessionEnded()
        a.end()
        XCTAssertEqual(probes, ["write 0"])
    }

    // MARK: - Whose rows (TopShelfOwner)

    private func key(_ account: String, _ slot: Int32, _ profile: String?, epoch: Int64 = 1) -> SessionKey {
        SessionKey(account: account, slot: slot, epoch: epoch, profileId: profile)
    }

    /// The encoding is fixed by two vectors computed outside the app; every part counts, the epoch does not.
    func testOwnerTag() {
        XCTAssertEqual(TopShelfOwner.tag(for: key("account:a1", 1, "p-é")), "5681e3869d2c91b0")
        XCTAssertEqual(TopShelfOwner.tag(for: key("guest:g1", 2, nil)), "ec75166415379d70")
        let base = TopShelfOwner.tag(for: key("account:a", 1, "p"))
        XCTAssertEqual(base, TopShelfOwner.tag(for: key("account:a", 1, "p", epoch: 9)), "the same after a restart")
        let others = [key("account:b", 1, "p"), key("guest:a", 1, "p"), key("account:a", 2, "p"), key("account:a", 1, "q"),
                      key("account:a", 1, nil), key("account:a", 1, "-"), key("account:a", 1, ""), key("account:a|1:1", 1, "p")]
        XCTAssertEqual(Set(others.map { TopShelfOwner.tag(for: $0) } + [base]).count, others.count + 1)
    }

    func testAccountChangeAtThePickerClears() {
        XCTAssertTrue(TopShelfOwner.clearsOnAccountChange(from: "account:a", sessionActive: false))
        XCTAssertFalse(TopShelfOwner.clearsOnAccountChange(from: "account:a", sessionActive: true), "a started session's watchers stay")
        XCTAssertFalse(TopShelfOwner.clearsOnAccountChange(from: "none", sessionActive: false), "the launch restore")
        XCTAssertFalse(TopShelfOwner.clearsOnAccountChange(from: "none", sessionActive: true))
    }

    /// A's rows, A's end, then B with the very same rows: each file carries its writer's tag, the
    /// empty one none, and B's equal rows are written again.
    func testEveryFileCarriesItsWritersTag() async throws {
        let sut = updater()
        var files: [TopShelfSnapshot] = []
        var raw: [String] = []
        sut.encoded = { data in
            raw.append(String(decoding: data, as: UTF8.self))
            if let file = try? JSONDecoder().decode(TopShelfSnapshot.self, from: data) { files.append(file) }
        }
        let row = TopShelfItemSnapshot(videoId: "v", parentMetaId: "m", parentMetaType: "movie", title: "T", episodeTitle: nil,
                                       season: nil, episode: nil, poster: nil, background: nil, progressPercent: 10)
        sut.rows = { [row] }
        let keys = [key("account:secret-a", 1, "profile-a"), key("account:secret-a", 2, "profile-b")]
        for (index, key) in keys.enumerated() {
            let session = ProfileSession(key: key, owned: [])
            sut.owner = TopShelfOwner.tag(for: key)
            session.start()
            sut.generation = session.generation
            sut.scheduleWrite()
            try await Task.sleep(for: .milliseconds(800))
            guard index == 0 else { session.end(); continue }
            sut.scheduleWrite() // still armed when A ends: adds nothing
            session.end()
            sut.sessionEnded()
        }
        XCTAssertEqual(files.map(\.owner), [TopShelfOwner.tag(for: keys[0]), nil, TopShelfOwner.tag(for: keys[1])])
        XCTAssertEqual(files.map(\.items.count), [1, 0, 1])
        for text in raw {
            XCTAssertFalse(text.contains("secret") || text.contains("profile-"), "no id in the file")
        }
        sut.clearForSignOut() // leaves the simulator's shelf empty
    }

    /// A file from a version without the tag still reads.
    func testAnOlderFileReadsWithoutAnOwner() throws {
        let file = try JSONDecoder().decode(TopShelfSnapshot.self, from: Data(#"{"generatedAtEpochMs":1,"items":[]}"#.utf8))
        XCTAssertNil(file.owner)
    }

    /// The extension has no test target: its half is read as text (decoded, passed on, put in the link).
    func testTheExtensionCopiesTheTag() throws {
        let source = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("NuvioTopShelf/ContentProvider.swift")
        let text = try String(contentsOf: source, encoding: .utf8)
        for line in ["let owner: String?\n", "owner: snapshot.owner", "resumeURL(for: entry, owner: owner)",
                     #"URLQueryItem(name: "owner", value: owner)"#] {
            XCTAssertEqual(text.components(separatedBy: line).count - 1, 1, line)
        }
    }
}
