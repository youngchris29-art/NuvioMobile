import XCTest

/// O3b-m: mpv's tracker start carries the position the player's own outcome gives, read after the resume
/// landed (`MPVTrackingStartGate`). Reads `ts=` on the DEBUG `debug_seekProbe` label: the position
/// `startTrackingSessions` passed to the tracker start (recorded with no tracker connected).
/// Every launch sets `debug.mpvStaleClockUntilTrackerStart`: the published clock stays put until the start
/// fires, so a start read before the landing reads the pre-seek clock whatever the poll's timing.
/// Skipped unless `PLAYER_BAR_PROBE=1` and `PLAYER_SMOKE_URL` are set (as `PlayerTransportUITests`); the
/// hand-off leg also needs `AETHER_SMOKE_URL` (as `AetherPlayerUITests`).
final class MPVTrackerStartUITests: XCTestCase {
    private let remote = XCUIRemote.shared
    private let staleClock = ["-debug.mpvStaleClockUntilTrackerStart", "YES"]

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
    }

    // MARK: Harness

    private func smokeURL() throws -> String {
        let env = ProcessInfo.processInfo.environment
        try XCTSkipUnless(env["PLAYER_BAR_PROBE"] == "1", "PLAYER_BAR_PROBE not set")
        return try XCTUnwrap(env["PLAYER_SMOKE_URL"], "PLAYER_SMOKE_URL not set")
    }

    /// `startOver`: `-debug.mpvSmokeStartOver YES` (the saved-progress leg's second launch leaves it out).
    private func launch(startOver: Bool = true, extra: [String] = []) throws -> XCUIApplication {
        let url = try smokeURL()
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-player.nativeDolbyVision", "NO"] + staleClock + extra
        if startOver { app.launchArguments += ["-debug.mpvSmokeStartOver", "YES"] }
        app.launch()
        XCTAssertTrue(app.otherElements["player.mpv"].waitForExistence(timeout: 30), "mpv did not appear")
        return app
    }

    private func probeText(_ app: XCUIApplication) -> String {
        let el = app.descendants(matching: .any)["debug_seekProbe"]
        guard el.waitForExistence(timeout: 5) else { return "" }
        return el.label
    }

    private func probe(_ app: XCUIApplication) -> [String: String] {
        var out: [String: String] = [:]
        for part in probeText(app).split(separator: " ") {
            let kv = part.split(separator: "=", maxSplits: 1).map(String.init)
            if kv.count == 2 { out[kv[0]] = kv[1] }
        }
        return out
    }

    private func waitFor(_ app: XCUIApplication, timeout: TimeInterval, _ cond: ([String: String]) -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if cond(probe(app)) { return true }
            Thread.sleep(forTimeInterval: 0.3)
        }
        return cond(probe(app))
    }

    /// The tracker start's position on the controller with serial >= `minCtl` (nil if none within `timeout`).
    private func trackerStart(_ app: XCUIApplication, minCtl: Int = 1, timeout: TimeInterval = 45) -> Double? {
        var ts: Double?
        _ = waitFor(app, timeout: timeout) { p in
            guard (Int(p["ctl"] ?? "") ?? 1) >= minCtl, let v = p["ts"].flatMap(Double.init) else { return false }
            ts = v
            return true
        }
        return ts
    }

    private func pos(_ app: XCUIApplication) -> Double { Double(probe(app)["pos"] ?? "") ?? -1 }

    // MARK: Plain starts (rows N1, N4)

    /// N1: a resume to 40 s starts the trackers at the landing, not at the pre-seek clock.
    func testResumedStartCarriesTheResumePosition() throws {
        let app = try launch(extra: ["-debug.mpvSmokeResumeSec", "40"])
        let ts = try XCTUnwrap(trackerStart(app), "no tracker start: \(probeText(app))")
        print("[TrackerStartLeg] resume 40: ts=\(ts) \(probeText(app))")
        XCTAssertGreaterThanOrEqual(ts, 39, "the start read before the resume landed: \(probeText(app))")
        XCTAssertLessThanOrEqual(ts, 45, "the start read far past the resume: \(probeText(app))")
    }

    /// N4: Start Over, no resume: the start is at the beginning.
    func testFreshStartStartsAtZero() throws {
        let app = try launch()
        let ts = try XCTUnwrap(trackerStart(app), "no tracker start: \(probeText(app))")
        print("[TrackerStartLeg] fresh: ts=\(ts)")
        XCTAssertLessThan(ts, 2, "a fresh start is not at the beginning: \(probeText(app))")
    }

    /// Codex design r1-3: the smoke video's own saved progress (not `debug.mpvSmokeResumeSec`, which wins over
    /// Start Over). Launch 1 leaves about 45 s saved; launch 2 resumes it; launch 3's Start Over overrides it.
    func testSavedProgressResumeThenStartOver() throws {
        var app = try launch()
        XCTAssertTrue(waitFor(app, timeout: 90) { (Double($0["pos"] ?? "") ?? -1) >= 45 }, "never reached 45 s: \(probeText(app))")
        remote.press(.menu)
        XCTAssertTrue(app.otherElements["player.mpv"].waitForNonExistence(timeout: 15), "the player did not close on Back")
        Thread.sleep(forTimeInterval: 2)   // the exit's final save is written off the main thread
        app.terminate()

        app = try launch(startOver: false)
        let resumed = try XCTUnwrap(trackerStart(app), "no tracker start on the saved-progress resume: \(probeText(app))")
        print("[TrackerStartLeg] saved progress: ts=\(resumed)")
        XCTAssertGreaterThanOrEqual(resumed, 43, "the saved-progress resume started before its landing: \(probeText(app))")
        app.terminate()

        app = try launch()
        let over = try XCTUnwrap(trackerStart(app), "no tracker start after Start Over: \(probeText(app))")
        print("[TrackerStartLeg] start over: ts=\(over)")
        XCTAssertLessThan(over, 2, "Start Over did not start at the beginning: \(probeText(app))")
    }

    // MARK: Aether hand-off

    /// An Aether software-pipeline failure at 20 s hands off to mpv at the carried position; mpv's start is there.
    func testAetherHandOffStartsAtTheHandOffPosition() throws {
        _ = try smokeURL()
        let env = ProcessInfo.processInfo.environment
        let url = try XCTUnwrap(env["AETHER_SMOKE_URL"], "AETHER_SMOKE_URL not set")
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-debug.mpvSmokeEngine", "aether",
                                "-debug.mpvSmokeStartOver", "YES", "-debug.mpvSmokeAetherFailAtSec", "<real>20</real>"]
            + staleClock
        app.launch()
        XCTAssertTrue(app.otherElements["player.aether"].waitForExistence(timeout: 30), "the Aether controller did not appear")
        XCTAssertTrue(app.otherElements["player.mpv"].waitForExistence(timeout: 90), "mpv never took over")
        let ts = try XCTUnwrap(trackerStart(app), "no mpv tracker start after the hand-off: \(probeText(app))")
        print("[TrackerStartLeg] hand-off: ts=\(ts)")
        XCTAssertGreaterThanOrEqual(ts, 19, "mpv's start is before the hand-off position: \(probeText(app))")
    }

    // MARK: Checked return (rows C1, C2)

    private func cycle(atSec: Int, awaySec: Int) -> [String] {
        ["-debug.backgroundCycleAtSec", String(atSec), "-debug.backgroundCycleAwaySec", String(awaySec)]
    }

    /// The fresh controller's held position and tracker start, once its return settled.
    private func returnStart(_ app: XCUIApplication, phase: String) throws -> (held: Double, ts: Double) {
        XCTAssertTrue(waitFor(app, timeout: 60) { (Int($0["ctl"] ?? "") ?? 0) >= 2 && $0["ret"] == phase },
                      "the fresh controller never reached \(phase): \(probeText(app))")
        let ts = try XCTUnwrap(trackerStart(app, minCtl: 2, timeout: 30), "the fresh controller never started its trackers: \(probeText(app))")
        let held = try XCTUnwrap(probe(app)["held"].flatMap(Double.init), "no held position: \(probeText(app))")
        return (held, ts)
    }

    /// C1: the checked return's first landing is on target: the start is at the landing.
    func testCheckedReturnStartsAtTheLanding() throws {
        let app = try launch(extra: cycle(atSec: 8, awaySec: 3))
        let r = try returnStart(app, phase: "settled")
        print("[TrackerStartLeg] checked return: held=\(r.held) ts=\(r.ts)")
        XCTAssertEqual(r.ts, r.held, accuracy: 2, "the return's start is not at its landing: \(probeText(app))")
    }

    /// C2 (Codex design r1-1): every landing of the checked return reads 30 s past the real one, so the check
    /// ends off target; the start carries that outcome, never the held target.
    func testOffTargetReturnStartsAtTheCheckOutcome() throws {
        let app = try launch(extra: cycle(atSec: 8, awaySec: 3) + ["-debug.mpvReturnFault", "offTargetReturnLandings"])
        let r = try returnStart(app, phase: "offTarget")
        print("[TrackerStartLeg] off-target return: held=\(r.held) ts=\(r.ts)")
        XCTAssertEqual(r.ts, r.held + 30, accuracy: 2, "the start is not at the check's outcome: \(probeText(app))")
    }
}
