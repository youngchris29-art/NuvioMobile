import XCTest

/// BUG-186 successor legs on the mpv smoke rig. The swipe-down top panel is gone; the same hazard
/// now lives in the popovers (`player.popover.<disc>`) and the pill shelves (`player.shelf.<pill>`):
/// a Menu that lands while one is still being presented used to latch the host's `closing` flag with
/// the surface left on screen, so every later Menu was swallowed and the player could not be left.
/// In both legs the popover or shelf must be gone within 2 s, the player must still be on screen
/// (Menu inside an overlay never exits), and the Menu ladder (bar hides, then exit) must still work
/// afterwards. Spec S5 3.1 adds the Subtitles sub-views: inside the Style view or Sync Line, Menu backs
/// out one level first. Skipped unless `PLAYER_BAR_PROBE=1` and `PLAYER_SMOKE_URL` are in the
/// environment (pass them as `TEST_RUNNER_*`); the Sync Line leg also needs `PLAYER_SMOKE_SUB_URL`.
final class PlayerPanelCloseUITests: XCTestCase {
    private let remote = XCUIRemote.shared

    private func launch(extra: [String] = []) throws -> XCUIApplication {
        let env = ProcessInfo.processInfo.environment
        try XCTSkipUnless(env["PLAYER_BAR_PROBE"] == "1", "PLAYER_BAR_PROBE not set")
        let url = try XCTUnwrap(env["PLAYER_SMOKE_URL"], "PLAYER_SMOKE_URL not set")
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-player.nativeDolbyVision", "NO",
                                "-debug.mpvSmokeStartOver", "YES"] + extra
        app.launch()
        XCTAssertTrue(app.otherElements["player.mpv"].waitForExistence(timeout: 30), "player did not appear")
        let seek = app.descendants(matching: .any)["debug_seekProbe"]
        XCTAssertTrue(seek.waitForExistence(timeout: 30), "no seek probe")
        let started = Date().addingTimeInterval(30)
        while Date() < started, Self.pos(seek.label) <= 1 { Thread.sleep(forTimeInterval: 0.5) }
        XCTAssertGreaterThan(Self.pos(seek.label), 1, "playback never started: \(seek.label)")
        return app
    }

    private static func pos(_ label: String) -> Double {
        for part in label.split(separator: " ") where part.hasPrefix("pos=") {
            return Double(part.dropFirst(4)) ?? 0
        }
        return 0
    }

    private func waitGone(_ element: XCUIElement, timeout: TimeInterval) -> Bool {
        let gone = NSPredicate(format: "exists == false")
        return XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: gone, object: element)],
                                timeout: timeout) == .completed
    }

    /// The overlay is gone within 2 s, the player is still presented, and the Menu ladder still
    /// exits it (a focused text pill takes one Menu to let go and a visible bar one to hide; a
    /// focused disc hides the bar with it; the swallowed-Menu bug ignores them all).
    private func assertClosesThenExits(_ app: XCUIApplication, overlay: XCUIElement, _ leg: String) {
        XCTAssertTrue(waitGone(overlay, timeout: 2), "\(leg): overlay still up 2 s after the close")
        let player = app.otherElements["player.mpv"]
        Thread.sleep(forTimeInterval: 1.0)   // the simulator dismisses a cover ~0.6 s after a consumed Menu
        XCTAssertTrue(player.exists, "\(leg): Menu inside the overlay left the player")
        guard player.exists else { return }
        for _ in 0..<2 {
            remote.press(.menu)
            if waitGone(player, timeout: 3) { return }
        }
        remote.press(.menu)
        XCTAssertTrue(waitGone(player, timeout: 4), "\(leg): Menu after the close did not exit the player")
    }

    /// Menu straight after the Select that opens a popover (inside its ~0.2 s present).
    func testMenuDuringPopoverPresent() throws {
        let app = try launch()
        Thread.sleep(forTimeInterval: 4)   // let the start-of-playback bar hide
        remote.press(.up)                  // bar up, track focused
        remote.press(.up)                  // disc row (Subtitles first)
        remote.press(.select)
        let pressedAt = Date()
        remote.press(.menu)
        print("[BUG186Leg] Menu \(Int(Date().timeIntervalSince(pressedAt) * 1000)) ms after Select returned")
        // The popover may or may not have been drawn before the close; either way it must not stay.
        let popover = app.descendants(matching: .any)["player.popover.subtitles"]
        _ = popover.waitForExistence(timeout: 0.5)
        assertClosesThenExits(app, overlay: popover, "menu-during-popover-present")
    }

    /// Menu straight after the Select that opens the Info shelf, from a hidden bar via Down.
    func testMenuDuringShelfPresent() throws {
        let app = try launch()
        Thread.sleep(forTimeInterval: 4)
        remote.press(.down)                // bar up, Info pill focused
        remote.press(.select)
        remote.press(.menu)
        let shelf = app.descendants(matching: .any)["player.shelf.info"]
        _ = shelf.waitForExistence(timeout: 0.5)
        assertClosesThenExits(app, overlay: shelf, "menu-during-shelf-present")
    }

    // MARK: Subtitles sub-views (spec S5 3.1): Menu backs out one level

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    /// The Style view: the first Menu returns to the track list with the popover still open, the next
    /// closes the popover, and the Menu ladder still exits afterwards.
    func testMenuBacksOutOfTheStyleViewOneLevel() throws {
        let app = try launch()
        Thread.sleep(forTimeInterval: 4)
        let popover = PlayerChrome.openDisc(app, "subtitles")
        let row = element(app, "player.panel.subtitleStyle")
        XCTAssertTrue(row.waitForExistence(timeout: 5), "no Subtitle Style row")
        XCTAssertTrue(PlayerChrome.focusWalk(app, to: row), "focus never reached the Subtitle Style row")
        remote.press(.select)
        let styleView = element(app, "player.panel.style.back")
        XCTAssertTrue(styleView.waitForExistence(timeout: 5), "the Style view did not open")
        Thread.sleep(forTimeInterval: 0.8)

        remote.press(.menu)
        XCTAssertTrue(waitGone(styleView, timeout: 2), "Menu did not back out of the Style view")
        XCTAssertTrue(popover.exists, "Menu in the Style view closed the whole popover")
        XCTAssertTrue(row.waitForExistence(timeout: 2), "the track list did not come back")
        Thread.sleep(forTimeInterval: 1.0)
        XCTAssertTrue(app.otherElements["player.mpv"].exists, "Menu in the Style view left the player")

        remote.press(.menu)
        assertClosesThenExits(app, overlay: popover, "style-view-one-level")
    }

    /// Sync Line: the first Menu cancels the cue list back to the track list (the delay unchanged) with
    /// the popover still open, the next closes the popover. Needs `PLAYER_SMOKE_SUB_URL` (an external
    /// SRT: Sync Line is offered only for one).
    func testMenuBacksOutOfSyncLineOneLevel() throws {
        let sub = try XCTUnwrap(ProcessInfo.processInfo.environment["PLAYER_SMOKE_SUB_URL"], "PLAYER_SMOKE_SUB_URL not set")
        let app = try launch(extra: ["-debug.mpvSmokeSubtitleURL", sub])
        Thread.sleep(forTimeInterval: 4)
        let popover = PlayerChrome.openDisc(app, "subtitles")
        let smoke = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'Smoke EN'")).firstMatch
        XCTAssertTrue(smoke.waitForExistence(timeout: 20), "no Smoke EN subtitle row")
        XCTAssertTrue(PlayerChrome.focusWalk(app, to: smoke), "focus never reached the Smoke EN row")
        remote.press(.select)
        Thread.sleep(forTimeInterval: 2)
        let syncLine = element(app, "player.panel.syncLine")
        XCTAssertTrue(syncLine.waitForExistence(timeout: 10), "no Sync Line row with an external subtitle selected")
        let delay = element(app, "player.panel.subtitleDelay.value")
        let delayBefore = delay.label
        XCTAssertTrue(PlayerChrome.focusWalk(app, to: syncLine), "focus never reached the Sync Line button")
        remote.press(.select)
        let cue0 = element(app, "player.panel.syncLine.cue.0")
        XCTAssertTrue(cue0.waitForExistence(timeout: 12), "the cue list never appeared")
        Thread.sleep(forTimeInterval: 1.0)

        remote.press(.menu)
        XCTAssertTrue(waitGone(cue0, timeout: 2), "Menu did not back out of Sync Line")
        XCTAssertTrue(popover.exists, "Menu in Sync Line closed the whole popover")
        XCTAssertTrue(syncLine.waitForExistence(timeout: 3), "the track list did not come back")
        XCTAssertEqual(delay.label, delayBefore, "backing out of Sync Line changed the delay")
        Thread.sleep(forTimeInterval: 1.0)
        XCTAssertTrue(app.otherElements["player.mpv"].exists, "Menu in Sync Line left the player")

        remote.press(.menu)
        assertClosesThenExits(app, overlay: popover, "sync-line-one-level")
    }
}
