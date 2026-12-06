import XCTest

/// Insights wave 2a: the mpv player's chrome after the top panel went away. Round tool discs
/// (`player.pill.<kind>`) open popovers (`player.popover.<kind>`); the text pill row under the
/// timeline (`player.infoPill.<info|cast|chapters|upNext>`) opens shelves (`player.shelf.<pill>`);
/// Menu backs out one level per press and never exits the player from inside one of them.
///
/// mpv route only: the simulator can drive it fully. The native route's chrome (the system
/// `AVPlayerViewController` info pills from `customInfoViewControllers`, and the Episodes /
/// Sources / Timing / Sync Line round buttons from `transportBarCustomMenuItems`) is not
/// reachable by XCUITest on the simulator (the info pills sit behind the system swipe down, which
/// `XCUIRemote` cannot issue, and the custom items draw as system popovers), so those are covered
/// by `NativePlayerChromeTests` (unit) and the device pass. `NativePlayerParityUITests` keeps the
/// native legs that do not touch the chrome (pause card, loading overlay) and asserts the custom
/// transport items exist.
///
/// The Cast pill needs a TMDB-resolvable id and network; the smoke fixture has neither, so it is
/// covered by unit tests and the device pass, not here.
///
/// Skipped unless `PLAYER_BAR_PROBE=1` and `PLAYER_SMOKE_URL` are in the environment (pass them as
/// `TEST_RUNNER_*`). tvOS 27 XCUITest does not report `hasFocus` for these controls: the controller
/// routes the remote itself, so focus is read from the `accessibilityValue` ("focused") the pills
/// publish, and the disc row from the `focus=pill:<kind>` field of `debug_transportProbe`.
final class PlayerChromeUITests: XCTestCase {
    private let remote = XCUIRemote.shared

    // MARK: Harness

    private func launchWithBarHidden() throws -> XCUIApplication {
        let env = ProcessInfo.processInfo.environment
        try XCTSkipUnless(env["PLAYER_BAR_PROBE"] == "1", "PLAYER_BAR_PROBE not set")
        let url = try XCTUnwrap(env["PLAYER_SMOKE_URL"], "PLAYER_SMOKE_URL not set")
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-player.nativeDolbyVision", "NO",
                                "-player.bufferMB", "8", "-debug.mpvSmokeStartOver", "YES"]
        app.launch()
        XCTAssertTrue(app.otherElements["player.mpv"].waitForExistence(timeout: 30), "player did not appear")
        let deadline = Date().addingTimeInterval(30)
        while Date() < deadline, (Double(probe(app, "debug_seekProbe")["pos"] ?? "") ?? 0) <= 1 {
            Thread.sleep(forTimeInterval: 0.5)
        }
        XCTAssertGreaterThan(Double(probe(app, "debug_seekProbe")["pos"] ?? "") ?? 0, 1, "playback never started")
        XCTAssertTrue(waitBar(app, timeout: 10) { $0["vis"] == "0" }, "bar never hid: \(barText(app))")
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    private func probe(_ app: XCUIApplication, _ id: String) -> [String: String] {
        let el = app.descendants(matching: .any)[id]
        guard el.waitForExistence(timeout: 5) else { return [:] }
        var out: [String: String] = [:]
        for part in el.label.split(separator: " ") {
            let kv = part.split(separator: "=", maxSplits: 1).map(String.init)
            if kv.count == 2 { out[kv[0]] = kv[1] }
        }
        return out
    }

    private func barText(_ app: XCUIApplication) -> String {
        app.descendants(matching: .any)["debug_transportProbe"].label
    }

    private func waitBar(_ app: XCUIApplication, timeout: TimeInterval = 5, _ cond: ([String: String]) -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if cond(probe(app, "debug_transportProbe")) { return true }
            Thread.sleep(forTimeInterval: 0.25)
        }
        return cond(probe(app, "debug_transportProbe"))
    }

    private func waitValue(_ el: XCUIElement, _ expected: String, timeout: TimeInterval = 5) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if (el.value as? String) == expected { return true }
            Thread.sleep(forTimeInterval: 0.25)
        }
        return (el.value as? String) == expected
    }

    private func waitGone(_ el: XCUIElement, timeout: TimeInterval = 4) -> Bool {
        XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: el)],
                         timeout: timeout) == .completed
    }

    /// The simulator can dismiss the cover after a consumed Menu (see `PlayerTransportUITests`): the
    /// "player still presented" assertion is the one expected failure there, and a dismissed cover
    /// skips the rest instead of passing vacuously.
    private func requirePlayerStillPresented(_ app: XCUIApplication, _ message: String) throws {
        Thread.sleep(forTimeInterval: 1.0)
        let presented = app.otherElements["player.mpv"].exists
        XCTExpectFailure("simulator Menu dismisses the cover after the press was consumed", strict: false) {
            XCTAssertTrue(presented, message)
        }
        if !presented {
            throw XCTSkip("cover dismissed by the simulator after Menu; the remaining checks are device-pass items")
        }
    }

    // MARK: Legs

    /// Down from a hidden bar → the bar comes up with the Info pill focused (and stays up while it
    /// is); Select opens its shelf; Menu closes the shelf and leaves the bar and the pill row; the
    /// next Menu unfocuses the pills with the bar still up; the next hides the bar.
    func testDownFocusesInfoPillAndShelfOpensAndCloses() throws {
        let app = try launchWithBarHidden()
        let info = element(app, "player.infoPill.info")
        remote.press(.down)
        XCTAssertTrue(info.waitForExistence(timeout: 6), "no Info pill after Down")
        XCTAssertTrue(waitValue(info, "focused"), "Info pill not focused after Down: value=\(String(describing: info.value))")
        XCTAssertTrue(waitBar(app) { $0["vis"] == "1" }, "bar not up after Down: \(barText(app))")
        // Device pass 2026-11-01: a focused text pill holds the bar (the hide delay is 4 s playing).
        Thread.sleep(forTimeInterval: 6)
        XCTAssertEqual(probe(app, "debug_transportProbe")["vis"], "1", "bar hid under a focused text pill: \(barText(app))")
        XCTAssertEqual(info.value as? String, "focused", "Info pill lost focus while the bar was held")

        remote.press(.select)
        let shelf = element(app, "player.shelf.info")
        XCTAssertTrue(shelf.waitForExistence(timeout: 6), "Info shelf did not open on Select")

        remote.press(.menu)
        XCTAssertTrue(waitGone(shelf), "Menu did not close the Info shelf")
        try requirePlayerStillPresented(app, "Menu in the shelf must not exit the player")
        XCTAssertTrue(info.exists, "pill row gone after the shelf closed")
        XCTAssertTrue(waitBar(app) { $0["vis"] == "1" }, "bar hid with the shelf's close: \(barText(app))")
        XCTAssertTrue(waitValue(info, "focused"), "Info pill lost focus when the shelf closed")

        remote.press(.menu)
        try requirePlayerStillPresented(app, "Menu on the pill row must not exit the player")
        XCTAssertTrue(waitValue(info, ""), "Menu did not unfocus the pill row: value=\(String(describing: info.value))")
        // The approved levels: unfocusing the pills keeps the bar; the next Menu hides it.
        XCTAssertTrue(waitBar(app) { $0["vis"] == "1" }, "bar hid with the pill row's unfocus: \(barText(app))")
        remote.press(.menu)
        try requirePlayerStillPresented(app, "Menu on the bar must hide it, not exit the player")
        XCTAssertTrue(waitBar(app) { $0["vis"] == "0" }, "Menu did not hide the bar: \(barText(app))")
    }

    /// Up from the track → the disc row; Select on Subtitles → its popover; Menu closes it and the
    /// player stays.
    func testSubtitlesDiscOpensPopoverAndMenuClosesIt() throws {
        let app = try launchWithBarHidden()
        remote.press(.up)
        XCTAssertTrue(waitBar(app) { $0["vis"] == "1" && $0["focus"] == "track" }, barText(app))
        remote.press(.up)
        XCTAssertTrue(waitBar(app) { $0["focus"] == "pill:subtitles" }, "Up from the track did not reach the disc row: \(barText(app))")
        let disc = element(app, "player.pill.subtitles")
        XCTAssertTrue(disc.exists, "no Subtitles disc")

        remote.press(.select)
        let popover = element(app, "player.popover.subtitles")
        XCTAssertTrue(popover.waitForExistence(timeout: 6), "Subtitles popover did not open on Select")

        remote.press(.menu)
        XCTAssertTrue(waitGone(popover), "Menu did not close the popover")
        try requirePlayerStillPresented(app, "Menu in a popover must not exit the player")
        XCTAssertTrue(waitBar(app) { $0["vis"] == "1" }, "bar hid with the popover's close: \(barText(app))")
    }
}

/// The one teardown for every leg that changes the stored subtitle size (S5 W4 r1 P2-1; replaces the
/// player-launched restore of B2 r2), used by `SubtitleStyleUITests`, `SubtitleStyleSettingsUITests`
/// and `NativePlayerParityUITests` (the only classes that write the stored size; none writes another
/// style value). No player and no media fixture: the leg captures the profile slot and the size from
/// its probe (`slot=`, `sp=`) before its first write; teardown relaunches with
/// `-debug.subtitleSizeRestoreSp <sp> -debug.subtitleSizeRestoreSlot <slot>`, enters THAT slot's tile
/// on the picker (`profile.tile.<slot>`, stage review r1 P2-2: never a profile by name, so a leg
/// that ran on slot 1 while "Chris" is slot 2 still restores slot 1), and reads
/// `debug_subtitleSizeRestoreProbe`. The app writes the size only when the entered profile's slot is
/// the requested one (`SubtitleSizeRestore`), so the helper fails loudly on a refusal, a failed
/// write, a slot missing from the picker or a timeout, and never writes another profile.
enum FixtureSizeRestore {
    /// Pure: the restore a leg registers from its probe, or nil (no slot, or a size outside 12…40).
    static func plan(probe: [String: String]) -> (slot: Int, sp: Int)? {
        guard let slot = probe["slot"].flatMap(Int.init), slot >= 1,
              let sp = probe["sp"].flatMap(Int.init), (12...40).contains(sp) else { return nil }
        return (slot, sp)
    }

    /// One poll of the restore launch.
    enum Step: Equatable {
        /// The restore probe has its outcome.
        case done
        /// Select the wanted slot's tile.
        case enter
        /// The picker is up without the wanted slot's tile: nothing can restore that slot.
        case slotNotOnPicker
        case wait
    }

    /// Pure: what the restore launch does next. `restore` is the restore probe's `restore=` field (nil
    /// while the probe is absent), `tiles` the slots of the picker tiles on screen (empty when no
    /// picker), `slot` the slot to enter, `entered` whether a tile was already selected.
    static func step(restore: String?, tiles: Set<Int>, slot: Int, entered: Bool) -> Step {
        if let restore { return restore == "pending" ? .wait : .done }
        if entered || tiles.isEmpty { return .wait }
        return tiles.contains(slot) ? .enter : .slotNotOnPicker
    }

    /// Pure: nil when the probe says the wanted slot was restored to the wanted size, else why not.
    static func failure(_ f: [String: String], sp: Int, slot: Int) -> String? {
        guard f["restore"] == "restored" else { return "teardown did not restore slot \(slot) to \(sp) sp: \(f)" }
        guard f["slot"] == String(slot) else { return "the restore wrote another slot: \(f)" }
        guard f["sp"] == String(sp) else { return "the restore stored another size: \(f)" }
        return nil
    }

    /// The slots of the profile tiles on screen (`profile.tile.<slot>`), from one snapshot.
    private static func pickerSlots(_ app: XCUIApplication) -> Set<Int> {
        guard let root = try? app.snapshot() else { return [] }
        var out: Set<Int> = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.identifier.hasPrefix("profile.tile."), let n = Int(node.identifier.dropFirst("profile.tile.".count)) {
                out.insert(n)
            }
            node.children.forEach(walk)
        }
        walk(root)
        return out
    }

    /// One restore launch for `slot`: the restore probe's fields (empty when it never appeared, or
    /// `restore=noslot` when the picker had no tile for the slot). Terminates the app. `enter` is the
    /// tile to select, the wanted slot unless a leg provokes the app's refusal on purpose.
    static func run(_ test: XCTestCase, sp: Int, slot: Int, enter: Int? = nil) -> [String: String] {
        let target = enter ?? slot
        let app = XCUIApplication()
        app.launchArguments += ["-home_layout", "classic", "-debug.subtitleSizeRestoreSp", String(sp),
                                "-debug.subtitleSizeRestoreSlot", String(slot)]
        app.launch()
        let probe = app.descendants(matching: .any)["debug_subtitleSizeRestoreProbe"]
        var fields: [String: String] = [:]
        var entered = false
        var missingSince: Date?
        let end = Date().addingTimeInterval(120)
        poll: while Date() < end {
            let restore = probe.exists ? PlayerChrome.parseProbe(probe.label)["restore"] : nil
            switch step(restore: restore, tiles: probe.exists ? [] : pickerSlots(app), slot: target, entered: entered) {
            case .done:
                fields = PlayerChrome.parseProbe(probe.label)
                break poll
            case .enter:
                entered = true
                if DetailEntryRoute.selectProfileTile(test, app, slot: target, timeout: 5) != true {
                    print("[SizeRestore] the slot \(target) tile was not entered; no restore probe will appear")
                    break poll
                }
            case .slotNotOnPicker:
                // Tiles can draw one after another: give the picker 3 s before calling the slot missing.
                if let since = missingSince, Date().timeIntervalSince(since) > 3 {
                    fields = ["restore": "noslot", "wanted": String(target)]
                    break poll
                }
                missingSince = missingSince ?? Date()
            case .wait:
                missingSince = nil
            }
            Thread.sleep(forTimeInterval: 0.5)
        }
        print("[SizeRestore] wanted slot=\(slot) sp=\(sp) entered=\(target): \(probe.exists ? probe.label : "no restore probe") \(fields)")
        app.terminate()
        return fields
    }

    /// Restores and asserts: "restored" on the wanted slot with the wanted size, else a failure.
    static func restore(_ test: XCTestCase, sp: Int, slot: Int, file: StaticString = #filePath, line: UInt = #line) {
        if let why = failure(run(test, sp: sp, slot: slot), sp: sp, slot: slot) {
            XCTFail(why, file: file, line: line)
        }
    }

    /// Registers the teardown restore from the probe's `slot=` and `sp=` read before the leg's first
    /// write. S5 W4 r2 P3-2: throws (the leg stops before any size press) when either is missing or
    /// out of range, so no leg can write the size without a teardown restore installed.
    static func register(_ test: XCTestCase, probe: [String: String],
                         file: StaticString = #filePath, line: UInt = #line) throws -> (slot: Int, sp: Int) {
        guard let captured = plan(probe: probe) else {
            XCTFail("no profile slot or stored size to restore to: \(probe)", file: file, line: line)
            throw PlayerChrome.LegPreconditionFailed()
        }
        test.addTeardownBlock { restore(test, sp: captured.sp, slot: captured.slot, file: file, line: line) }
        return captured
    }
}

/// Shared remote driving for the legs that used to open the top panel (`SyncLineUITests`,
/// `PlayerAudioSpeedUITests`, `NativePlayerParityUITests`, `PlayerTransportUITests`,
/// `SubtitleDelayProbeTests`): open a tool disc's popover or an info pill's shelf on the mpv route.
enum PlayerChrome {
    static func probe(_ app: XCUIApplication, _ id: String) -> [String: String] {
        let el = app.descendants(matching: .any)[id]
        guard el.waitForExistence(timeout: 5) else { return [:] }
        return parseProbe(el.label)
    }

    /// "k=v k=v …" → fields.
    /// S5 W4 r2: the error a leg throws when a precondition for its next write is missing (the
    /// failure itself is recorded first); the leg stops instead of pressing on.
    struct LegPreconditionFailed: Error {}

    /// Records `message` and throws when `ok` is false: for checks a later write depends on.
    static func require(_ ok: Bool, _ message: @autoclosure () -> String,
                        file: StaticString = #filePath, line: UInt = #line) throws {
        guard ok else {
            XCTFail(message(), file: file, line: line)
            throw LegPreconditionFailed()
        }
    }

    static func parseProbe(_ label: String) -> [String: String] {
        var out: [String: String] = [:]
        for part in label.split(separator: " ") {
            let kv = part.split(separator: "=", maxSplits: 1).map(String.init)
            if kv.count == 2 { out[kv[0]] = kv[1] }
        }
        return out
    }

    static func waitBar(_ app: XCUIApplication, timeout: TimeInterval = 5, _ cond: ([String: String]) -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if cond(probe(app, "debug_transportProbe")) { return true }
            Thread.sleep(forTimeInterval: 0.25)
        }
        return cond(probe(app, "debug_transportProbe"))
    }

    /// From a hidden bar: Up (track), Up (first disc), Right along the disc row to `kind`
    /// (`subtitles`, `audio`, `speed`, `aspect`, `sources`, `episodes`, `more`), Select. Returns the
    /// popover element (`player.popover.<kind>`), already waited for.
    @discardableResult
    static func openDisc(_ app: XCUIApplication, _ kind: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let remote = XCUIRemote.shared
        remote.press(.up)
        XCTAssertTrue(waitBar(app) { $0["vis"] == "1" && $0["focus"] == "track" }, "bar did not come up on the track", file: file, line: line)
        remote.press(.up)
        XCTAssertTrue(waitBar(app) { ($0["focus"] ?? "").hasPrefix("pill:") }, "Up did not reach the disc row", file: file, line: line)
        for _ in 0..<8 where probe(app, "debug_transportProbe")["focus"] != "pill:\(kind)" {
            remote.press(.right)
            Thread.sleep(forTimeInterval: 0.4)
        }
        XCTAssertEqual(probe(app, "debug_transportProbe")["focus"], "pill:\(kind)", "never reached the \(kind) disc", file: file, line: line)
        remote.press(.select)
        let popover = app.descendants(matching: .any)["player.popover.\(kind)"]
        XCTAssertTrue(popover.waitForExistence(timeout: 6), "\(kind) popover did not open", file: file, line: line)
        Thread.sleep(forTimeInterval: 1.0)   // let the popover's rows take focus
        return popover
    }

    /// From a hidden bar: Down (Info pill focused), Right along the pill row to `pill`
    /// (`info`, `cast`, `chapters`, `upNext`), Select. Returns the shelf (`player.shelf.<pill>`).
    @discardableResult
    static func openShelf(_ app: XCUIApplication, _ pill: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let remote = XCUIRemote.shared
        remote.press(.down)
        let target = app.descendants(matching: .any)["player.infoPill.\(pill)"]
        XCTAssertTrue(target.waitForExistence(timeout: 6), "no \(pill) pill", file: file, line: line)
        for _ in 0..<5 where (target.value as? String) != "focused" {
            remote.press(.right)
            Thread.sleep(forTimeInterval: 0.4)
        }
        if (target.value as? String) != "focused" {
            let pills = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'player.infoPill.'")).allElementsBoundByIndex
                .map { "\($0.identifier)=\(($0.value as? String) ?? "?")" }
            print("[ChromeLeg] \(pill) pill not focused: \(pills) bar=\(app.descendants(matching: .any)["debug_transportProbe"].label) seek=\(app.descendants(matching: .any)["debug_seekProbe"].label)")
        }
        XCTAssertEqual(target.value as? String, "focused", "never focused the \(pill) pill", file: file, line: line)
        remote.press(.select)
        let shelf = app.descendants(matching: .any)["player.shelf.\(pill)"]
        XCTAssertTrue(shelf.waitForExistence(timeout: 6), "\(pill) shelf did not open", file: file, line: line)
        Thread.sleep(forTimeInterval: 1.0)
        return shelf
    }

    /// Geometric focus walk for rows inside a popover or shelf: presses Down/Up/Left/Right toward
    /// `target` until it reports `hasFocus`. Never press Up from a row level with or above the target
    /// unless the target is higher (Up past the first row leaves the popover for the disc row).
    @discardableResult
    static func focusWalk(_ app: XCUIApplication, to target: XCUIElement, maxSteps: Int = 30) -> Bool {
        let remote = XCUIRemote.shared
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
}
