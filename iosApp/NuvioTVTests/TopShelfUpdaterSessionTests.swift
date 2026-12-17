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
}
