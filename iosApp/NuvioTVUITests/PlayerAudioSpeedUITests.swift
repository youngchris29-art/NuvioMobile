import XCTest

/// P5 Wave 1 (B20 audio effects, B23 per-show speed) legs on the mpv route, driven through the
/// Audio and Speed discs' popovers (`player.popover.audio` / `player.popover.speed`; the swipe-down
/// top panel is gone). Gated on `PLAYER_BAR_PROBE=1` plus `PLAYER_SMOKE_URL` (pass as
/// `TEST_RUNNER_*`), like the P1/P4 harness legs. The native route has no Boost/Dialogue rows and
/// its Audio and Speed are system pills the simulator cannot open: that contrast is a device-pass
/// item (the old `testNativeAudioTabHasNoEffects` went with the panel). Remember Speed on native is
/// a round transport button, covered by `NativePlayerChromeTests`.
class PlayerAudioSpeedUITests: XCTestCase {
    let remote = XCUIRemote.shared

    // MARK: Harness

    private func launch(extra: [String] = [], urlKey: String = "PLAYER_SMOKE_URL") throws -> XCUIApplication {
        let env = ProcessInfo.processInfo.environment
        try XCTSkipUnless(env["PLAYER_BAR_PROBE"] == "1", "PLAYER_BAR_PROBE not set")
        let url = try XCTUnwrap(env[urlKey], "\(urlKey) not set")
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-player.nativeDolbyVision", "NO",
                                "-player.bufferMB", "8", "-debug.mpvSmokeStartOver", "YES"]
        app.launchArguments += extra
        app.launch()
        XCTAssertTrue(app.otherElements["player.mpv"].waitForExistence(timeout: 40), "player did not appear")
        awaitPlaybackStarted(app)
        return app
    }

    /// Same start gates as `NativePlayerParityUITests`: `debug_seekProbe` pos > 1 and the transport
    /// bar hidden (`debug_transportProbe` vis=0), so the first Up starts from a known state.
    private func awaitPlaybackStarted(_ app: XCUIApplication) {
        let parse = NativePlayerParityUITests.parse
        let seek = app.descendants(matching: .any)["debug_seekProbe"]
        XCTAssertTrue(seek.waitForExistence(timeout: 30), "no seek probe")
        var end = Date().addingTimeInterval(30)
        while Date() < end, (Double(parse(seek.label)["pos"] ?? "") ?? 0) <= 1 { Thread.sleep(forTimeInterval: 0.5) }
        XCTAssertGreaterThan(Double(parse(seek.label)["pos"] ?? "") ?? 0, 1, "playback never started: \(seek.label)")
        let bar = app.descendants(matching: .any)["debug_transportProbe"]
        XCTAssertTrue(bar.waitForExistence(timeout: 30), "no transport probe")
        end = Date().addingTimeInterval(20)
        while Date() < end, parse(bar.label)["vis"] != "0" { Thread.sleep(forTimeInterval: 0.3) }
        XCTAssertEqual(parse(bar.label)["vis"], "0", "bar never hid: \(bar.label)")
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// Opens the disc's popover (`audio` / `speed`) from a hidden bar.
    private func openPopover(_ app: XCUIApplication, _ disc: String) {
        PlayerChrome.openDisc(app, disc)
    }

    /// Down/Up/Left/Right toward `target` until it has focus.
    @discardableResult
    private func focusWalk(_ app: XCUIApplication, to target: XCUIElement, maxSteps: Int = 30) -> Bool {
        for _ in 0..<maxSteps {
            if target.hasFocus { return true }
            let focused = app.descendants(matching: .any).element(matching: NSPredicate(format: "hasFocus == true"))
            guard focused.exists else { remote.press(.down); Thread.sleep(forTimeInterval: 0.4); continue }
            let f = focused.frame, t = target.frame
            if f.midY < t.minY - 4 { remote.press(.down) }
            else if f.midY > t.maxY + 4 { remote.press(.up) }
            else if f.midX < t.midX { remote.press(.right) }
            else { remote.press(.left) }
            Thread.sleep(forTimeInterval: 0.45)
        }
        return target.hasFocus
    }

    private func press(_ app: XCUIApplication, _ id: String) {
        let target = element(app, id)
        XCTAssertTrue(target.waitForExistence(timeout: 5), "no \(id)")
        XCTAssertTrue(focusWalk(app, to: target), "focus never reached \(id)")
        remote.press(.select)
        Thread.sleep(forTimeInterval: 0.6)
    }

    private func waitValue(_ el: XCUIElement, _ expected: String, timeout: TimeInterval = 4) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if (el.value as? String) == expected || el.label == expected { return true }
            Thread.sleep(forTimeInterval: 0.3)
        }
        return (el.value as? String) == expected || el.label == expected
    }

    // MARK: Legs

    func testMpvAudioEffectsRows() throws {
        let app = try launch()
        openPopover(app, "audio")
        let boost = element(app, "player.panel.audioFx.boost.value")
        XCTAssertTrue(boost.waitForExistence(timeout: 5), "no Boost value")
        XCTAssertTrue(waitValue(boost, "Off"), "Boost not Off: \(boost.label)")
        press(app, "player.panel.audioFx.boost.plus")
        XCTAssertTrue(waitValue(boost, "+2 dB"), "Boost not +2 dB: \(boost.label)")
        press(app, "player.panel.audioFx.boost.reset")
        XCTAssertTrue(waitValue(boost, "Off"), "Boost not reset: \(boost.label)")
        let dialogue = element(app, "player.panel.audioFx.mode.dialogue")
        press(app, "player.panel.audioFx.mode.dialogue")
        XCTAssertEqual(dialogue.value as? String, "selected", "Dialogue not selected")
        press(app, "player.panel.audioFx.mode.off")
        XCTAssertEqual(element(app, "player.panel.audioFx.mode.off").value as? String, "selected", "Off not restored")
    }

    func testSpeedMemoryMpv() throws {
        let series = ["-debug.mpvSmokeSeries", "YES"]
        var app = try launch(extra: series)
        openPopover(app, "speed")
        press(app, "player.panel.speed.1.25")
        XCTAssertEqual(element(app, "player.panel.speed.1.25").value as? String, "selected")
        press(app, "player.panel.speed.remember")
        XCTAssertEqual(element(app, "player.panel.speed.remember").value as? String, "on", "Remember not on")
        app.terminate()

        app = try launch(extra: series)
        openPopover(app, "speed")
        let speed = element(app, "player.panel.speed.1.25")
        XCTAssertTrue(speed.waitForExistence(timeout: 5))
        XCTAssertTrue(waitValue(speed, "selected"), "1.25x not restored")
        // End state clean: forget the show's speed and put the rate back.
        press(app, "player.panel.speed.remember")
        XCTAssertEqual(element(app, "player.panel.speed.remember").value as? String, "off", "Remember not off")
        press(app, "player.panel.speed.1.0")
    }

    func testSpeedMemoryHiddenForMovies() throws {
        let app = try launch()
        openPopover(app, "speed")
        XCTAssertTrue(element(app, "player.panel.speed.1.0").waitForExistence(timeout: 5), "no speed row")
        XCTAssertFalse(element(app, "player.panel.speed.remember").exists, "Remember row shown for a movie")
    }

    /// 14 audio tracks with titles that wrap, the 12th selected: every row takes the focus in turn and
    /// stays in view, and Boost is still reachable from the list. Fixture `box-audio14.mkv`
    /// (`scripts/dev/box-smoke-fixture.sh`). Rows are read from `debug_audioRowsProbe` (laid-out frames).
    func testWrappedAudioRowsScrollAndKeepFocusInView() throws {
        continueAfterFailure = false
        let app = try launch(urlKey: "PLAYER_SMOKE_AUDIO14_URL")
        openPopover(app, "audio")
        let probe = element(app, "debug_audioRowsProbe")
        XCTAssertTrue(probe.waitForExistence(timeout: 5), "no audio rows probe")
        func read() -> [String: String] { NativePlayerParityUITests.parse(probe.label) }
        func span(_ value: String?) -> (min: Double, max: Double)? {
            let parts = (value ?? "").split(separator: "-").compactMap { Double($0) }
            return parts.count == 2 ? (parts[0], parts[1]) : nil
        }
        /// The focused track row, after asserting it lies fully inside the list's scroll area.
        func focusedTrack(_ what: String) -> Int {
            let p = read()
            guard let track = Int(p["foc"] ?? ""), let row = span(p["frow"]), let view = span(p["view"]) else {
                XCTFail("\(what): no track row has the focus: \(probe.label)")
                return 0
            }
            XCTAssertGreaterThanOrEqual(row.min, view.min - 1, "\(what): above the list: \(probe.label)")
            XCTAssertLessThanOrEqual(row.max, view.max + 1, "\(what): below the list: \(probe.label)")
            return track
        }
        func press(_ button: XCUIRemote.Button) {
            remote.press(button)
            Thread.sleep(forTimeInterval: 1.0)
        }

        func attachScreenshot(_ name: String) {
            let screenshot = XCTAttachment(screenshot: app.screenshot())
            screenshot.name = name
            screenshot.lifetime = .keepAlways
            add(screenshot)
        }
        attachScreenshot("audio-popover-opened")
        print("AUDIOROWS opened \(probe.label) | \(element(app, "debug_subtitleStyleProbe").label)")

        // Known limit, not the wanted design: the popover opens on the selected Audio Mode row, not on
        // the selected track. A fix for that changes these two assertions on purpose.
        XCTAssertTrue(element(app, "player.panel.audioFx.mode.off").hasFocus, "did not open on the mode row")
        XCTAssertEqual(read()["foc"], "-", "a track row has the focus on opening: \(probe.label)")

        // The list ends inside its panel (laid-out frames): a wrapped row is never cut below the edge.
        let panel = (NativePlayerParityUITests.parse(element(app, "debug_subtitleStyleProbe").label)["pop"] ?? "")
            .split(separator: ",").compactMap { Double($0) }
        let list = try XCTUnwrap(span(read()["view"]), "no list frame: \(probe.label)")
        XCTAssertEqual(panel.count, 4, "no panel frame")
        XCTAssertLessThanOrEqual(list.max, panel[1] + panel[3], "the list runs below its panel")

        XCTAssertEqual(read()["sel"], "12", "track 12 is not the selected one: \(probe.label)")
        let height = Double(read()["h"] ?? "") ?? 0, line = Double(read()["h1"] ?? "") ?? 0
        XCTAssertGreaterThan(line, 0, "no one-line height: \(probe.label)")
        XCTAssertGreaterThan(height, line * 1.5, "the title did not wrap: \(probe.label)")

        press(.left)
        var track = focusedTrack("Left into the list")
        print("AUDIOROWS Left landed on track \(track)")
        func walk(_ button: XCUIRemote.Button, to end: Int) {
            while track != end {
                let expected = track + (button == .down ? 1 : -1)
                press(button)
                track = focusedTrack("track \(expected)")
                print("AUDIOROWS walk \(probe.label)")
                XCTAssertEqual(track, expected, "focus did not move one row: \(probe.label)")
            }
        }
        walk(.down, to: 14)
        walk(.up, to: 1)
        // Right lands level with the row it leaves. From track 12 that is below Boost, so Up finds it.
        walk(.down, to: 12)
        XCTAssertTrue(element(app, "player.panel.audio.12").hasFocus, "track 12 does not have the focus")
        attachScreenshot("audio-track-12-focused")

        press(.right)
        XCTAssertEqual(read()["foc"], "-", "Right did not leave the track list: \(probe.label)")
        let boost = ["minus", "plus", "reset"].map { element(app, "player.panel.audioFx.boost.\($0)") }
        for _ in 0..<3 where !boost.contains(where: \.hasFocus) {
            press(.up)
        }
        XCTAssertTrue(boost.contains(where: \.hasFocus), "Boost not reached")
    }
}
