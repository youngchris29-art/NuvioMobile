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
/// and `NativePlayerParityUITests` (the only classes that write the stored size). S5-fix review r1 P2:
/// a leg that presses Reset to Default or changes any other style value registers scope `.style`, and
/// teardown puts back, as one snapshot taken before the leg's first write, every field Reset writes
/// (size, background colour, text colour, bold, outline). No player and no media fixture: the leg captures the profile slot and the size from
/// its probe (`slot=`, `sp=`) before its first write; teardown relaunches with
/// `-debug.subtitleSizeRestoreSp <sp> -debug.subtitleSizeRestoreSlot <slot>`, enters THAT slot's tile
/// on the picker (`profile.tile.<slot>`, stage review r1 P2-2: never a profile by name, so a leg
/// that ran on slot 1 while "Chris" is slot 2 still restores slot 1), and reads
/// `debug_subtitleSizeRestoreProbe`. The app writes the size only when the entered profile's slot is
/// the requested one (`SubtitleSizeRestore`), so the helper fails loudly on a refusal, a failed
/// write, a slot missing from the picker or a timeout, and never writes another profile.
enum FixtureSizeRestore {
    /// What a leg may do before its first size write.
    enum Plan: Equatable {
        /// Teardown can enter `slot` through the picker and put `sp` back.
        case accept(slot: Int, sp: Int)
        /// No size may be written: `reason` names the slot and why teardown could not restore it.
        case refuse(String)
    }

    /// Pure: the restore a leg registers from its probe (`slot=`, `sp=`, `pin=`), decided before any
    /// size is written. Stage review r2 P2: teardown restores by selecting the slot's picker tile, so
    /// a slot whose tile does not reach Home is refused here, up front. Found: a PIN-protected profile
    /// (`pin=1`: the tile opens the PIN prompt; the picker re-asks for a PIN when a profile became
    /// locked since the tap). Unknown (`pin=?` or no field: the profile list has no such slot) is
    /// refused too: nothing proves the tile is enterable, and a refusal writes nothing. Ruled out as
    /// plan-time states (not properties of the slot; teardown still fails loudly on them): a select
    /// during a profile transition (ignored by the picker, `busy` in the app hook) and the identity
    /// rejections of `selectAndEnter` (account changed since the tap, transition not Done).
    static func plan(probe: [String: String]) -> Plan {
        guard let slot = probe["slot"].flatMap(Int.init), slot >= 1 else {
            return .refuse("no profile slot to restore to: \(probe)")
        }
        guard let sp = probe["sp"].flatMap(Int.init), (12...40).contains(sp) else {
            return .refuse("slot \(slot): no stored size in 12…40 to restore to: \(probe)")
        }
        switch probe["pin"] {
        case "0": return .accept(slot: slot, sp: sp)
        case "1": return .refuse("slot \(slot) is PIN-protected: teardown cannot pass its PIN prompt to restore \(sp) sp")
        default: return .refuse("slot \(slot): PIN state unknown (pin=\(probe["pin"] ?? "absent")), teardown may not be able to enter it")
        }
    }

    /// What teardown puts back besides the size.
    enum Scope: Equatable {
        /// The size only (legs that write nothing else).
        case size
        /// Every field Reset to Default writes: the size plus `StyleSnapshot`.
        case style
    }

    /// S5-fix review r1 P2: the stored fields Reset to Default writes besides the size, from the Style
    /// probe's `bg=` and `tc=` (`AARRGGBB`, the whole colour) and `bold=`, `ol=` (0 or 1).
    /// S5-fix review r3: also `oc=` (outline colour), `ow=` (outline width) and `off=` (bottom offset),
    /// the rest of what the players draw a caption from. Their defaults are the app's defaults.
    struct StyleSnapshot: Equatable {
        var background: String
        var textColor: String
        var bold: Bool
        var outline: Bool
        var outlineColor: String = "FF000000"
        var outlineWidth: Int = 2
        var bottomOffset: Int = 20

        /// The restore launch's arguments for this snapshot.
        var launchArguments: [String] {
            ["-debug.subtitleBackgroundRestoreARGB", background, "-debug.subtitleTextColorRestoreARGB", textColor,
             "-debug.subtitleBoldRestore", bold ? "1" : "0", "-debug.subtitleOutlineRestore", outline ? "1" : "0",
             "-debug.subtitleOutlineColorRestoreARGB", outlineColor, "-debug.subtitleOutlineWidthRestore", String(outlineWidth),
             "-debug.subtitleBottomOffsetRestore", String(bottomOffset)]
        }

        /// The probe fields that show this snapshot stored.
        var fields: [String: String] {
            ["bg": background, "tc": textColor, "bold": bold ? "1" : "0", "ol": outline ? "1" : "0",
             "oc": outlineColor, "ow": String(outlineWidth), "off": String(bottomOffset)]
        }
    }

    /// S5-fix review r3: a style a leg measures against. A leg never depends on what the profile
    /// happens to have stored: it seeds one of these (`seed`) before its first measurement.
    struct KnownStyle: Equatable {
        var name: String
        var sp: Int
        var snapshot: StyleSnapshot

        /// The app's defaults: white text, black 2-wide outline on, Bold off, Background Off, Medium
        /// (18 sp), bottom offset 20. What the pixel, Vision and geometry checks were measured on.
        static let measuring = KnownStyle(
            name: "white text, outline on, bold off, Background Off, 18 sp, offset 20", sp: 18,
            snapshot: StyleSnapshot(background: "00000000", textColor: "FFFFFFFF", bold: false, outline: true))

        /// Proof runs only (`STYLE_LEG_PROOF_PRESET=hostile`): a profile every unseeded measurement would
        /// fail on. Green text, outline off (blue, 4 wide), Bold on, 50 % background, 24 sp, offset 150.
        static let hostileProof = KnownStyle(
            name: "proof preset: green text, outline off, bold on, 50 % background, 24 sp, offset 150", sp: 24,
            snapshot: StyleSnapshot(background: "80000000", textColor: "FF00FF00", bold: true, outline: false,
                                    outlineColor: "FF0000FF", outlineWidth: 4, bottomOffset: 150))
    }

    /// Pure: nil when `probe` shows `known` stored whole on `slot`, else what differs.
    static func seedFailure(_ probe: [String: String], known: KnownStyle, slot: Int) -> String? {
        guard probe["slot"] == String(slot) else { return "the leg reads slot \(probe["slot"] ?? "-"), the seed went to \(slot): \(probe)" }
        guard probe["sp"] == String(known.sp) else { return "sp=\(probe["sp"] ?? "-"), not \(known.sp): \(probe)" }
        for (key, want) in known.snapshot.fields.sorted(by: { $0.key < $1.key }) where probe[key] != want {
            return "\(key)=\(probe[key] ?? "-"), not \(want): \(probe)"
        }
        return nil
    }

    /// S5-fix review r3: registers the `.style` restore from `probe` (read on `app`, before any write),
    /// stores `known` on that slot through the restore launch (the DEBUG path teardown uses), relaunches
    /// with `relaunch` and waits up to 10 s for its probe to show `known` whole (`seedFailure`). Throws,
    /// after an XCTFail, when any step fails, so nothing is measured on an unknown style. Returns the
    /// relaunched app and the slot.
    static func seed(_ test: XCTestCase, _ known: KnownStyle, app: XCUIApplication, probe read: () -> [String: String],
                     relaunch: () throws -> (app: XCUIApplication, probe: () -> [String: String]),
                     file: StaticString = #filePath, line: UInt = #line) throws -> (app: XCUIApplication, slot: Int) {
        let captured = try register(test, probe: read, scope: .style, file: file, line: line)
        app.terminate()
        let stored = run(test, sp: known.sp, slot: captured.slot, style: known.snapshot)
        if let why = failure(stored, sp: known.sp, slot: captured.slot, style: known.snapshot) {
            XCTFail("could not seed \(known.name): \(why)", file: file, line: line)
            throw PlayerChrome.LegPreconditionFailed()
        }
        let next = try relaunch()
        var seen = next.probe()
        let end = Date().addingTimeInterval(10)
        while seedFailure(seen, known: known, slot: captured.slot) != nil, Date() < end {
            Thread.sleep(forTimeInterval: 0.5)
            seen = next.probe()
        }
        if let why = seedFailure(seen, known: known, slot: captured.slot) {
            XCTFail("the leg does not read the seeded \(known.name): \(why)", file: file, line: line)
            throw PlayerChrome.LegPreconditionFailed()
        }
        print("[SizeRestore] seeded slot=\(captured.slot) sp=\(known.sp) \(known.snapshot.fields) (\(known.name))")
        return (next.app, captured.slot)
    }

    /// Pure: the snapshot in `probe`, nil unless all four fields are there and well formed.
    static func styleSnapshot(probe: [String: String]) -> StyleSnapshot? {
        func colour(_ key: String) -> String? {
            guard let v = probe[key], v.count == 8, UInt32(v, radix: 16) != nil else { return nil }
            return v.uppercased()
        }
        func flag(_ key: String) -> Bool? {
            switch probe[key] { case "1": return true; case "0": return false; default: return nil }
        }
        func count(_ key: String) -> Int? {
            guard let v = probe[key].flatMap(Int.init), (0...1000).contains(v) else { return nil }
            return v
        }
        guard let bg = colour("bg"), let tc = colour("tc"), let bold = flag("bold"), let ol = flag("ol"),
              let oc = colour("oc"), let ow = count("ow"), let off = count("off") else { return nil }
        return StyleSnapshot(background: bg, textColor: tc, bold: bold, outline: ol, outlineColor: oc, outlineWidth: ow, bottomOffset: off)
    }

    /// Whether the leg should read the probe again before deciding: the PIN state is unknown (the
    /// profile list loads), or, for `.style`, the style has not been published to the probe yet.
    static func waits(_ probe: [String: String], scope: Scope) -> Bool {
        if waitsForPinState(probe) { return true }
        return scope == .style && probe["slot"] != nil && styleSnapshot(probe: probe) == nil
    }

    /// Unknown is the only state that can still change while the leg waits (the profile list loads).
    static func waitsForPinState(_ probe: [String: String]) -> Bool {
        probe["slot"] != nil && probe["pin"] != "0" && probe["pin"] != "1"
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
    static func failure(_ f: [String: String], sp: Int, slot: Int, style: StyleSnapshot? = nil) -> String? {
        if let style {
            for (key, want) in style.fields.sorted(by: { $0.key < $1.key }) where f[key] != want {
                return "the restore left \(key)=\(f[key] ?? "-"), not \(want): \(f)"
            }
        }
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
    static func run(_ test: XCTestCase, sp: Int, slot: Int, enter: Int? = nil, style: StyleSnapshot? = nil) -> [String: String] {
        let target = enter ?? slot
        let app = XCUIApplication()
        app.launchArguments += ["-home_layout", "classic", "-debug.subtitleSizeRestoreSp", String(sp),
                                "-debug.subtitleSizeRestoreSlot", String(slot)]
        if let style { app.launchArguments += style.launchArguments }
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
    static func restore(_ test: XCTestCase, sp: Int, slot: Int, style: StyleSnapshot? = nil,
                        file: StaticString = #filePath, line: UInt = #line) {
        if let why = failure(run(test, sp: sp, slot: slot, style: style), sp: sp, slot: slot, style: style) {
            XCTFail(why, file: file, line: line)
        }
    }

    /// What `register` does with the probe it read (S5-fix review r2: the end-to-end read found the
    /// `.style` refusal outside any pure test).
    enum Registration: Equatable {
        case accept(slot: Int, sp: Int, style: StyleSnapshot?)
        case refuse(String)
    }

    /// Pure: `plan` decides the slot and size; a `.style` leg is refused unless the probe shows the
    /// whole snapshot. A `.size` leg registers no snapshot.
    static func registration(probe: [String: String], scope: Scope) -> Registration {
        switch plan(probe: probe) {
        case let .refuse(reason):
            return .refuse("no size write: \(reason)")
        case let .accept(slot, sp):
            guard scope == .style else { return .accept(slot: slot, sp: sp, style: nil) }
            guard let style = styleSnapshot(probe: probe) else {
                return .refuse("no style write: the probe does not show the stored style to restore: \(probe)")
            }
            return .accept(slot: slot, sp: sp, style: style)
        }
    }

    /// Registers the teardown restore from the probe read before the leg's first write. S5 W4 r2
    /// P3-2 / stage review r2 P2: throws (the leg stops before any size press) unless `plan` accepts
    /// the slot, so no leg writes the size without a restore teardown can carry out. `read` is
    /// re-read for up to `timeout` seconds while the PIN state is still unknown.
    /// `scope: .style` (S5-fix review r1 P2) also captures the `StyleSnapshot` and puts it back in the
    /// same restore launch; refused up front when the probe does not show it.
    static func register(_ test: XCTestCase, probe read: () -> [String: String], timeout: TimeInterval = 10,
                         scope: Scope = .size,
                         file: StaticString = #filePath, line: UInt = #line) throws -> (slot: Int, sp: Int) {
        var probe = read()
        let end = Date().addingTimeInterval(timeout)
        while waits(probe, scope: scope), Date() < end {
            Thread.sleep(forTimeInterval: 0.5)
            probe = read()
        }
        switch registration(probe: probe, scope: scope) {
        case let .refuse(reason):
            XCTFail(reason, file: file, line: line)
            throw PlayerChrome.LegPreconditionFailed()
        case let .accept(slot, sp, style):
            print("[SizeRestore] registered slot=\(slot) sp=\(sp) style=\(style.map { "\($0.fields)" } ?? "-")")
            test.addTeardownBlock { restore(test, sp: sp, slot: slot, style: style, file: file, line: line) }
            return (slot, sp)
        }
    }
}

/// Shared remote driving for the legs that used to open the top panel (`SyncLineUITests`,
/// `PlayerAudioSpeedUITests`, `NativePlayerParityUITests`, `PlayerTransportUITests`,
/// `SubtitleDelayProbeTests`): open a tool disc's popover or an info pill's shelf on the mpv route.
enum PlayerChrome {
    /// The served `box-grey.mkv` for the subtitle Style legs, or a skip that says how to make it.
    static func boxFixtureURL() throws -> String {
        guard let url = ProcessInfo.processInfo.environment["PLAYER_SMOKE_BOX_URL"], !url.isEmpty else {
            throw XCTSkip("PLAYER_SMOKE_BOX_URL not set (pass it as TEST_RUNNER_PLAYER_SMOKE_BOX_URL); "
                + "build box-grey.mkv with scripts/dev/box-smoke-fixture.sh and serve iosApp/build/smoke")
        }
        return url
    }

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
