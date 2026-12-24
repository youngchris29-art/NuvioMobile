import XCTest

/// O1s W6 (spec "UI gate"): the profile session, on the guest fixture ("Chris", no PIN) plus a
/// profile the legs create and delete ("Session B"), in Rail mode (the rail's profile item names the
/// active profile; `rail_state` carries the selected tab).
///
/// Oracles: the rail's `rail_item_Profile` label (the displayed profile's name), Home's Continue
/// Watching cards (a button naming the seeded title, `-debug.continueWatchingSeedJsonB64`, guest and
/// DEBUG only), and the identity cover. The `[Identity] session …` log lines are Swift stdout in the app process:
/// a UI test cannot read them, so every leg asserts the visible result instead.
///
/// - `testSwitchShowsOnlyTheNewProfileFromItsFirstFrame`: Chris → B through the rail; from the
///   cover's exit, every 50 ms for 2 s, the rail names B and Home shows no Continue Watching card of
///   Chris's; back to Chris: his card returns.
/// (L1's shared-title rule is covered at unit level by `LibrarySharedTitleSessionTests`, S-T9.)
/// - `testOpenLastProfileAtLaunchEntersOneSession`: `-debug.rememberLastProfile YES` enters the
///   remembered profile with no picker and the same 2 s sampling.
/// - `testInPlaceReplacementLeavesToPicker`: `-debug.identityReplaceActiveRowAfterSec` replaces the
///   active row under a new name and id; the app returns to the picker and no sampled frame shows the
///   new name in the rail.
/// - `testSwitchLandsOnHome` (decision BW): after a switch from another tab, the shell is on Home and
///   focus is in Home's content, not on the rail.
/// - `testThemeChangeKeepsTabAndSettingsPane` (FEAT-50): a theme change inside a session keeps the
///   Settings tab and the Appearance pane.
///
/// Helpers are this file's own (the harness's duplication rule).
final class ProfileSessionUITests: XCTestCase {
    private let remote = XCUIRemote.shared
    private static let probeTitle = "Session Probe Film"
    private static let probeId = "tt9990001"
    private static let otherName = "Session B"

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    // MARK: - Basics

    private func pause(_ seconds: TimeInterval) { Thread.sleep(forTimeInterval: seconds) }

    private func shot(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    private func note(_ name: String, _ text: String) {
        let attachment = XCTAttachment(string: text)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        print("[ProfileSessionUITests] \(name): \(text)")
    }

    private func poll(_ timeout: TimeInterval, step: TimeInterval = 0.05, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return true }
            pause(step)
        }
        return condition()
    }

    private static let baseArguments = ["-home_layout", "classic", "-debug.rememberLastProfile", "NO",
                                        "-debug.trailerForceNoTrailer", "YES", "-detail_trailer_autoplay", "NO",
                                        "-sidebar_style", "rail", "-rail_visibility", "always", "-discover_placement", "off",
                                        "-home_upcoming_row_enabled", "NO", "-inline_trailers_enabled", "NO"]

    private static func seed(_ entries: [[String: Any]]) -> String {
        let data = (try? JSONSerialization.data(withJSONObject: entries)) ?? Data("[]".utf8)
        return data.base64EncodedString()
    }

    private static var probeEntry: [String: Any] {
        ["type": "movie", "id": probeId, "title": probeTitle, "positionMin": 60, "durationMin": 142]
    }

    private func launch(_ extra: [String]) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = Self.baseArguments + extra
        app.launch()
        return app
    }

    private func cover(_ app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)["identity.cover"].firstMatch
    }

    private func tile(_ app: XCUIApplication, _ name: String) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label CONTAINS %@", name)).firstMatch
    }

    private func moveFocus(_ direction: XCUIRemote.Button, until element: XCUIElement, max: Int = 8) -> Bool {
        for _ in 0..<max {
            if element.exists && element.hasFocus { return true }
            remote.press(direction)
            pause(0.6)
        }
        return element.exists && element.hasFocus
    }

    private func selectTile(_ app: XCUIApplication, _ name: String) {
        let target = tile(app, name)
        XCTAssertTrue(target.waitForExistence(timeout: 60), "no '\(name)' tile on the picker")
        pause(1)
        guard moveFocus(.left, until: target, max: 6) || moveFocus(.right, until: target, max: 8) else {
            shot("tile_unfocused_\(name)")
            XCTFail("the '\(name)' tile never read focused")
            return
        }
        remote.press(.select)
    }

    // MARK: - Readouts

    private func railState(_ app: XCUIApplication) -> String {
        let probe = app.descendants(matching: .any)["rail_state"].firstMatch
        // One snapshot: `exists` then `label` is two, and the probe can unmount between them (the shell
        // leaving for the picker), which fails the test with "Failed to get matching snapshot".
        return (try? probe.snapshot())?.label ?? ""
    }

    private func railToken(_ app: XCUIApplication, _ key: String) -> String? {
        for part in railState(app).split(separator: " ") {
            let pair = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            if pair.count == 2, pair[0] == Substring(key) { return String(pair[1]) }
        }
        return nil
    }

    private func profileItemLabel(_ app: XCUIApplication) -> String? {
        let item = app.descendants(matching: .any)["rail_item_Profile"].firstMatch
        // One snapshot, as `railState` above: `exists` then `label` is two queries, and the rail item
        // can unmount between them (the shell leaving for the picker), which failed two gates with
        // "Failed to get matching snapshot". A missing item throws here and reads as nil.
        return (try? item.snapshot())?.label
    }

    private func probeCards(_ app: XCUIApplication) -> Int {
        app.buttons.matching(NSPredicate(format: "label CONTAINS %@", Self.probeTitle)).count
    }

    private func focusedNodes(_ app: XCUIApplication) -> [(identifier: String, label: String, frame: CGRect)] {
        guard let root = try? app.snapshot() else { return [] }
        var out: [(identifier: String, label: String, frame: CGRect)] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus { out.append((node.identifier, node.label, node.frame)) }
            node.children.forEach(walk)
        }
        walk(root)
        return out
    }

    // MARK: - Rail and picker navigation

    /// Opens the rail by Left (never Menu), then moves its focus to `index` and selects it
    /// (Home 0, Search 1, Library 2, Add-ons 3, Settings 4, Profile 5 with Discover off).
    private func openRailItem(_ app: XCUIApplication, index: Int) {
        var expanded = railToken(app, "expanded") == "1"
        for attempt in 0..<2 where !expanded {
            for _ in 0..<15 where !expanded {
                remote.press(.left)
                pause(0.4)
                expanded = railToken(app, "expanded") == "1"
            }
            if attempt == 0 && !expanded { remote.press(.down); pause(1) }
        }
        XCTAssertTrue(expanded, "the rail never opened: \(railState(app))")
        for _ in 0..<12 where railToken(app, "focused") != "\(index)" {
            let current = Int(railToken(app, "focused") ?? "") ?? 0
            remote.press(current < index ? .down : .up)
            pause(0.5)
        }
        XCTAssertEqual(railToken(app, "focused"), "\(index)", "rail focus never reached item \(index): \(railState(app))")
        remote.press(.select)
        pause(2.5)
    }

    private func switchProfile(_ app: XCUIApplication) {
        openRailItem(app, index: 5)
        let button = app.buttons["Switch Profile"]
        XCTAssertTrue(button.waitForExistence(timeout: 5), "no Switch Profile button")
        if !button.hasFocus { _ = moveFocus(.down, until: button, max: 4) }
        remote.press(.select)
        XCTAssertTrue(tile(app, "Chris").waitForExistence(timeout: 10), "Switch Profile did not reach the picker")
    }

    private func createProfile(_ app: XCUIApplication, named name: String) {
        guard !tile(app, name).exists else { return }
        let add = tile(app, "Add Profile")
        XCTAssertTrue(add.waitForExistence(timeout: 10))
        XCTAssertTrue(moveFocus(.right, until: add, max: 8), "Add Profile never read focused")
        remote.press(.select)
        let field = app.textFields["Name"]
        XCTAssertTrue(field.waitForExistence(timeout: 5), "the editor's Name field")
        if !field.hasFocus { _ = moveFocus(.down, until: field, max: 4) || moveFocus(.up, until: field, max: 4) }
        remote.press(.select)
        pause(1.5)
        app.typeText(name)
        pause(0.5)
        remote.press(.menu)
        pause(1)
        let save = app.buttons["profileEdit.save"]
        XCTAssertTrue(save.waitForExistence(timeout: 5))
        XCTAssertTrue(moveFocus(.down, until: save, max: 10), "Save never read focused")
        remote.press(.select)
        XCTAssertTrue(tile(app, name).waitForExistence(timeout: 10), "'\(name)' never appeared on the picker")
    }

    private func deleteProfile(_ app: XCUIApplication, named name: String) {
        let target = tile(app, name)
        guard target.waitForExistence(timeout: 5) else { return }
        XCTAssertTrue(moveFocus(.right, until: target, max: 8) || moveFocus(.left, until: target, max: 8))
        pause(0.8)
        remote.press(.select, forDuration: 1.5)
        let delete = app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "Delete Profile")).firstMatch
        XCTAssertTrue(delete.waitForExistence(timeout: 5), "no Delete Profile in the context menu")
        _ = moveFocus(.down, until: delete, max: 4)
        remote.press(.select)
        XCTAssertTrue(poll(10) { !target.exists }, "'\(name)' is still on the picker")
    }

    /// Chris on the picker, entered the way every leg's first step does.
    private func enterChris(_ app: XCUIApplication) {
        XCTAssertTrue(tile(app, "Chris").waitForExistence(timeout: 90), "profile picker never appeared — is the guest fixture set up?")
        selectTile(app, "Chris")
        XCTAssertTrue(poll(60, step: 0.5) { !self.railState(app).isEmpty }, "Chris's Home never appeared")
    }

    /// From the cover's exit: waits for the cover to show and clear, then samples every 50 ms for 2 s.
    /// `check` runs on each sample; returns how many samples saw the rail's profile item.
    @discardableResult
    private func sampleAfterCover(_ app: XCUIApplication, label: String, _ check: (String?) -> Void) -> Int {
        _ = poll(3.0) { self.cover(app).exists }
        XCTAssertTrue(poll(10) { !self.cover(app).exists }, "\(label): the cover stayed up past 10 s")
        return sampleTwoSeconds(app, label: label, check)
    }

    @discardableResult
    private func sampleTwoSeconds(_ app: XCUIApplication, label: String, _ check: (String?) -> Void) -> Int {
        let end = Date().addingTimeInterval(2.0)
        var seen = 0
        var samples = 0
        while Date() < end {
            let item = profileItemLabel(app)
            if item != nil { seen += 1 }
            check(item)
            samples += 1
            pause(0.05)
        }
        note("\(label)_samples", "samples=\(samples) railNamed=\(seen)")
        return seen
    }

    // MARK: - Legs

    /// ONE teardown block per leg (runs pass or fail): a single relaunch that clears the leg's seeded
    /// Continue Watching entry (`remove`, applied at Home's first start) and enters Chris once, so the
    /// stored active slot is the fixture's (Chris, slot 1). It cannot delete "Session B": a context menu
    /// opened inside a teardown of a FAILED test interrupts the test run ("Unexpected test interruption"),
    /// so `testZ_RestoreFixture`, the class's last test, deletes it.
    private func registerFixtureRestore(removing entry: [String: Any]) {
        var removal = entry
        removal["remove"] = true
        addTeardownBlock { [self] in
            continueAfterFailure = true
            let app = launch(["-debug.continueWatchingSeedJsonB64", Self.seed([removal])])
            guard tile(app, "Chris").waitForExistence(timeout: 90) else { app.terminate(); return }
            pause(2)
            selectTile(app, "Chris")
            _ = poll(60, step: 0.5) { !self.railState(app).isEmpty }
            pause(10)
            app.terminate()
        }
    }

    func testSwitchShowsOnlyTheNewProfileFromItsFirstFrame() {
        registerFixtureRestore(removing: Self.probeEntry)
        let app = launch(["-debug.identityHoldMs", "1000", "-debug.continueWatchingSeedJsonB64", Self.seed([Self.probeEntry])])
        XCTAssertTrue(tile(app, "Chris").waitForExistence(timeout: 90), "profile picker never appeared")
        createProfile(app, named: Self.otherName)

        enterChris(app)
        XCTAssertTrue(poll(30, step: 0.5) { self.probeCards(app) > 0 }, "Chris's seeded Continue Watching card never appeared on Home")
        shot("chris_home")

        switchProfile(app)
        selectTile(app, Self.otherName)
        let seen = sampleAfterCover(app, label: "to_b") { item in
            if let item {
                XCTAssertTrue(item.contains(Self.otherName), "the rail names '\(item)' instead of \(Self.otherName)")
                XCTAssertFalse(item.contains("Chris"), "the rail still names Chris: '\(item)'")
            }
            XCTAssertEqual(self.probeCards(app), 0, "Home shows one of Chris's Continue Watching cards in \(Self.otherName)'s session")
        }
        XCTAssertGreaterThan(seen, 0, "the rail's profile item was never seen while sampling")
        shot("b_home")

        switchProfile(app)
        selectTile(app, "Chris")
        XCTAssertTrue(poll(30, step: 0.2) { self.probeCards(app) > 0 }, "Chris's Continue Watching card did not return")

        switchProfile(app)
        deleteProfile(app, named: Self.otherName)
    }

    func testOpenLastProfileAtLaunchEntersOneSession() {
        registerFixtureRestore(removing: Self.probeEntry)
        // Launch 1: Chris (seeded) → B, so B is the last selected profile.
        let first = launch(["-debug.identityHoldMs", "1000", "-debug.continueWatchingSeedJsonB64", Self.seed([Self.probeEntry])])
        XCTAssertTrue(tile(first, "Chris").waitForExistence(timeout: 90), "profile picker never appeared")
        createProfile(first, named: Self.otherName)
        enterChris(first)
        XCTAssertTrue(poll(30, step: 0.5) { self.probeCards(first) > 0 }, "Chris's seeded card never appeared")
        switchProfile(first)
        selectTile(first, Self.otherName)
        XCTAssertTrue(poll(60, step: 0.5) { !self.railState(first).isEmpty }, "B's Home never appeared")
        pause(3)
        first.terminate()

        // Launch 2: Open Last Profile at Launch: B is entered with no picker.
        let app = launch(["-debug.rememberLastProfile", "YES"])
        XCTAssertTrue(poll(90, step: 0.1) { !self.railState(app).isEmpty || self.tile(app, "Add Profile").exists },
                      "neither the shell nor the picker appeared")
        XCTAssertFalse(tile(app, "Add Profile").exists, "the picker showed with Open Last Profile at Launch on")
        let seen = sampleTwoSeconds(app, label: "autoenter") { item in
            if let item {
                XCTAssertTrue(item.contains(Self.otherName), "the rail names '\(item)' instead of \(Self.otherName)")
            }
            XCTAssertEqual(self.probeCards(app), 0, "Home shows one of Chris's Continue Watching cards in the auto-entered session")
        }
        XCTAssertGreaterThan(seen, 0, "the rail's profile item was never seen while sampling")
        shot("autoenter_home")
        app.terminate()

        // Launch 3: the picker again (flag off); B is deleted.
        let last = launch([])
        XCTAssertTrue(tile(last, "Chris").waitForExistence(timeout: 90), "profile picker never appeared")
        deleteProfile(last, named: Self.otherName)
    }

    func testInPlaceReplacementLeavesToPicker() {
        let app = launch(["-debug.identityReplaceActiveRowAfterSec", "8"])
        XCTAssertTrue(tile(app, "Chris").waitForExistence(timeout: 90), "profile picker never appeared")
        selectTile(app, "Chris")
        XCTAssertTrue(poll(60, step: 0.1) { !self.railState(app).isEmpty }, "Chris's Home never appeared")
        // The knob fires 8 s after the session started: sample until the picker is back.
        var sawReplacedName = false
        var samples = 0
        let returned = poll(25, step: 0.05) {
            if let item = self.profileItemLabel(app), item.contains(" X") { sawReplacedName = true }
            samples += 1
            return self.railState(app).isEmpty && self.tile(app, "Chris").exists
        }
        note("replacement_samples", "samples=\(samples)")
        XCTAssertFalse(sawReplacedName, "a sampled frame showed the replaced profile's name in the rail")
        XCTAssertTrue(returned, "the app did not return to the picker after the active row was replaced in place")
        shot("replacement_picker")
    }

    func testSwitchLandsOnHome() {
        let app = launch(["-debug.identityHoldMs", "1000"])
        enterChris(app)
        pause(6)
        // Leave from another tab (Library), so a carried tab selection would show.
        openRailItem(app, index: 2)
        XCTAssertTrue(poll(5) { self.railToken(app, "tab") == "2" }, "Library never became the selected tab: \(railState(app))")
        switchProfile(app)
        selectTile(app, "Chris")
        XCTAssertTrue(poll(60, step: 0.2) { !self.railState(app).isEmpty }, "the shell never came back")
        _ = poll(10) { !self.cover(app).exists }
        pause(6)
        XCTAssertEqual(railToken(app, "tab"), "0", "a switch must land on Home: \(railState(app))")
        XCTAssertEqual(railToken(app, "expanded"), "0", "the rail is open after a switch: \(railState(app))")
        let focused = focusedNodes(app)
        note("landing_focus", focused.map { "\($0.identifier.isEmpty ? "-" : $0.identifier)|\($0.label)" }.joined(separator: ", "))
        XCTAssertFalse(focused.isEmpty, "nothing holds focus after the switch")
        XCTAssertFalse(focused.contains { $0.identifier.hasPrefix("rail_item") || $0.label == "Profile" },
                       "focus is on the rail or the Profile tab, not Home's content: \(focused.map(\.label))")
        shot("landed_home")
    }

    func testThemeChangeKeepsTabAndSettingsPane() {
        let app = launch([])
        enterChris(app)
        pause(6)
        openRailItem(app, index: 4)
        XCTAssertTrue(poll(6) { self.railToken(app, "tab") == "4" }, "Settings never became the selected tab: \(railState(app))")
        // Down along the root until Appearance holds focus, then Select.
        var onAppearance = false
        for _ in 0..<12 where !onAppearance {
            onAppearance = self.focusedNodes(app).contains { $0.identifier == "settings_category_appearance" || $0.label.hasPrefix("Appearance") }
            if !onAppearance { remote.press(.down); pause(0.6) }
        }
        XCTAssertTrue(onAppearance, "Appearance never read focused on the Settings root: \(focusedNodes(app).map { "\($0.identifier)|\($0.label)" })")
        remote.press(.select)
        let pane = app.descendants(matching: .any)["settings_pane_appearance"].firstMatch
        XCTAssertTrue(pane.waitForExistence(timeout: 5), "the Appearance pane did not open")
        pause(1.5)

        // The theme swatches are the pane's first row: walk to White, Select (the tree rebuilds).
        let white = app.buttons["White"]
        // The fixture's theme is Crimson: no stored key loads as CRIMSON (TvOsThemeSettingsStore), and the
        // other theme legs restore it. Crimson is the leftmost swatch, so walking left always reaches it.
        let crimson = app.buttons["Crimson"]
        addTeardownBlock { [self] in
            continueAfterFailure = true
            if crimson.exists, moveFocus(.left, until: crimson, max: 8) { remote.press(.select); pause(3) }
        }
        XCTAssertTrue(moveFocus(.right, until: white, max: 8), "the White swatch never read focused")
        remote.press(.select)
        pause(3.0) // the theme change rebuilds the tree (.id flip)
        XCTAssertEqual(railToken(app, "tab"), "4", "the theme change dropped the Settings tab: \(railState(app))")
        XCTAssertTrue(pane.exists, "the theme change dropped the Appearance pane")
        shot("theme_changed")
        // And again back to Crimson in-leg: the pane and the tab still hold.
        XCTAssertTrue(moveFocus(.left, until: crimson, max: 8), "the Crimson swatch never read focused")
        remote.press(.select)
        pause(3.0)
        XCTAssertEqual(railToken(app, "tab"), "4", "the second theme change dropped the Settings tab: \(railState(app))")
        XCTAssertTrue(app.descendants(matching: .any)["settings_pane_appearance"].exists, "the second theme change dropped the Appearance pane")
    }

    /// First in the class by name: a run cut short before `testZ_RestoreFixture` (a low-disk stop, a
    /// crash, a timeout) can leave "Session B" on the shared fixture; this clears it before any leg runs.
    func testA_ClearLeftoverFixture() { restoreFixture() }

    /// Last in the class by name: leaves the fixture as found whatever the legs before it did.
    func testZ_RestoreFixture() { restoreFixture() }

    /// Deletes "Session B" if it exists and enters Chris, so the stored active slot is slot 1.
    private func restoreFixture() {
        let app = launch([])
        XCTAssertTrue(tile(app, "Chris").waitForExistence(timeout: 90), "profile picker never appeared")
        deleteProfile(app, named: Self.otherName)
        pause(1)
        XCTAssertFalse(tile(app, Self.otherName).exists, "\"\(Self.otherName)\" is still on the picker")
        selectTile(app, "Chris")
        XCTAssertTrue(poll(60, step: 0.5) { !self.railState(app).isEmpty }, "Chris's Home never appeared")
        pause(3)
    }
}
