import XCTest

/// S3 (BUG-248), geometry-free: on the fixture guest, whose only add-on is Cinemeta, disabling it
/// in the hub removes its rows from Home (no Stage heading ends in "· Cinemeta", with
/// "Show Catalog Details in Headings" on) and from the Home Rows list (Remote Setup's `/api/state`
/// rows are `HomeCatalogSettingsRepository.uiState.items`, the list the Home Rows screen shows).
/// Re-enabling brings the rows back. Prints `[S3Leg]` lines; never prints a page address.
///
/// Teardown: registered before the disable, it relaunches and re-enables Cinemeta through the same
/// hub path whenever the leg may have left it off, whatever failed in between.
final class HomeCatalogClearUITests: XCTestCase {
    let remote = XCUIRemote.shared
    /// Set just before the Enabled toggle is pressed off, cleared once it reads On again.
    private var cinemetaMayBeOff = false

    private func pause(_ s: TimeInterval) { Thread.sleep(forTimeInterval: s) }
    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement { app.descendants(matching: .any)[id] }
    private func say(_ text: String) { print("[S3Leg] \(text)") }

    private static let arguments = ["-home_layout", "stage", "-sidebar_style", "tabs",
                                    "-show_catalog_details_in_headings", "YES",
                                    "-home_upcoming_row_enabled", "NO", "-inline_trailers_enabled", "NO",
                                    "-debug.rememberLastProfile", "NO", "-debug.trailerForceNoTrailer", "YES",
                                    "-detail_trailer_autoplay", "NO"]
    private static let tabNames = ["Home", "Search", "Discover", "Library", "Add-ons", "Settings", "Profile"]
    private static let sidebarTitles = ["installed": "Installed", "catalogs": "Catalogs", "debrid": "Debrid",
                                        "plugins": "Plugins", "install": "Install add-on", "refresh": "Refresh all",
                                        "phone": "Manage from phone"]
    /// The add-on's Stage row headings ("Popular · Cinemeta"), not a meta line.
    private static let headingSuffix = " \u{00B7} Cinemeta"

    // MARK: Focus helpers (AddonsSplitUITests' routes)

    private func focusDump(_ app: XCUIApplication) -> String {
        let nodes = app.descendants(matching: .any).matching(NSPredicate(format: "hasFocus == true")).allElementsBoundByIndex
        return nodes.isEmpty ? "<none>" : nodes.map { "[id=\($0.identifier)]" }.joined(separator: " ")
    }

    private func labelHasFocus(_ app: XCUIApplication, _ label: String) -> Bool {
        let focused = app.descendants(matching: .any).matching(NSPredicate(format: "hasFocus == true")).allElementsBoundByIndex
        return focused.contains { $0.label == label || $0.label.hasPrefix(label + ",") }
    }

    private func waitUntil(_ timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if condition() { return true }
            pause(0.3)
        }
        return condition()
    }

    private func sidebarHasFocus(_ app: XCUIApplication, _ section: String) -> Bool {
        let row = element(app, "addons_sidebar_\(section)")
        if row.exists && row.hasFocus { return true }
        guard let title = Self.sidebarTitles[section] else { return false }
        return labelHasFocus(app, title)
    }

    @discardableResult
    private func moveSidebar(_ app: XCUIApplication, to section: String) -> Bool {
        for direction in [XCUIRemote.Button.down, .up] {
            for _ in 0..<7 {
                if sidebarHasFocus(app, section) { return true }
                remote.press(direction)
                pause(0.45)
            }
        }
        return sidebarHasFocus(app, section)
    }

    private func enterSidebar(_ app: XCUIApplication) {
        for _ in 0..<4 {
            if Self.sidebarTitles.keys.contains(where: { sidebarHasFocus(app, $0) }) { return }
            remote.press(.down)
            pause(0.8)
        }
    }

    @discardableResult
    private func moveFocus(_ direction: XCUIRemote.Button, until target: XCUIElement, max: Int) -> Bool {
        for _ in 0..<max {
            if target.exists && target.hasFocus { return true }
            remote.press(direction)
            pause(0.4)
        }
        return target.exists && target.hasFocus
    }

    private func press(_ button: XCUIRemote.Button, settle: TimeInterval = 1.0) {
        remote.press(button)
        pause(settle)
    }

    /// Up to the tab bar, then sideways onto `name`, then Select.
    private func openTab(_ app: XCUIApplication, _ name: String) {
        for _ in 0..<40 {
            if Self.tabNames.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) { break }
            remote.press(.up)
            pause(0.35)
        }
        let tab = app.buttons[name]
        if !moveFocus(.right, until: tab, max: 7) { _ = moveFocus(.left, until: tab, max: 8) }
        XCTAssertTrue(tab.hasFocus, "the \(name) tab never took focus; focused: \(focusDump(app))")
        press(.select, settle: 2)
    }

    private func openHub(_ app: XCUIApplication) {
        openTab(app, "Add-ons")
        XCTAssertTrue(element(app, "addons_split_root").waitForExistence(timeout: 10),
                      "addons_split_root never appeared; focused: \(focusDump(app))")
        enterSidebar(app)
    }

    private func launch() -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = Self.arguments
        app.launch()
        let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
        XCTAssertTrue(chris.waitForExistence(timeout: 90), "profile picker never appeared")
        if chris.exists { DetailEntryRoute.selectChrisTile(self, app, timeout: 5) }
        pause(10)
        return app
    }

    // MARK: Readouts

    private func cinemetaHeadings(_ app: XCUIApplication) -> Int {
        app.staticTexts.matching(NSPredicate(format: "label ENDSWITH %@", Self.headingSuffix)).count
    }

    private func rowValue(_ app: XCUIApplication) -> String { (element(app, "addons_row_0").value as? String) ?? "" }

    /// The Home Rows list as Remote Setup's page sees it: (catalog rows, collection rows), or nil.
    private func homeRowsCounts(_ pageUrl: String) -> (catalogs: Int, collections: Int)? {
        guard let page = URLComponents(string: pageUrl),
              let token = page.queryItems?.first(where: { $0.name == "t" })?.value,
              var state = URLComponents(string: pageUrl) else { return nil }
        state.path = "/api/state"
        state.query = nil
        guard let url = state.url else { return nil }
        var request = URLRequest(url: url, timeoutInterval: 5)
        request.setValue(token, forHTTPHeaderField: "X-Setup-Token")
        let done = DispatchSemaphore(value: 0)
        var counts: (Int, Int)?
        URLSession.shared.dataTask(with: request) { data, _, _ in
            if let data, let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               let rows = json["rows"] as? [[String: Any]] {
                let collections = rows.filter { ($0["isCollection"] as? Bool) == true }.count
                counts = (rows.count - collections, collections)
            }
            done.signal()
        }.resume()
        _ = done.wait(timeout: .now() + 6)
        return counts
    }

    /// Opens Manage from phone and waits until the Home Rows list's catalog-row count satisfies
    /// `expect`. A session re-entered within one hub visit can keep serving its first snapshot, so a
    /// later read asks for a FRESH session: a page address other than `notPage` (compared, never
    /// printed). Returns the page address and the last counts read.
    private func homeRows(_ app: XCUIApplication, timeout: TimeInterval, notPage: String? = nil,
                          _ expect: (Int) -> Bool) -> (page: String, counts: (catalogs: Int, collections: Int)?) {
        XCTAssertTrue(moveSidebar(app, to: "phone"), "Manage from phone never took focus; focused: \(focusDump(app))")
        let urlLabel = element(app, "addons_phone_url").firstMatch
        XCTAssertTrue(waitUntil(10) { urlLabel.exists && urlLabel.label != (notPage ?? "") },
                      "no fresh Remote Setup session")
        let page = urlLabel.label
        var last: (catalogs: Int, collections: Int)?
        _ = waitUntil(timeout) {
            last = homeRowsCounts(page)
            return last.map { expect($0.catalogs) } ?? false
        }
        return (page, last)
    }

    /// From the hub's sidebar: Installed, Right onto Cinemeta (the fixture's only add-on), Select
    /// pushes its detail page, which opens on Enabled; Select flips it when it is not `on` already.
    /// Menu pops back to the row. Returns the row's value prefix afterwards ("On" / "Off").
    @discardableResult
    private func setCinemeta(_ app: XCUIApplication, on: Bool) -> Bool {
        XCTAssertTrue(moveSidebar(app, to: "installed"), "Installed never took focus; focused: \(focusDump(app))")
        let row = element(app, "addons_row_0")
        XCTAssertTrue(row.waitForExistence(timeout: 15), "no addons_row_0 on the fixture")
        // A disabled add-on can be listed under its host until its manifest loads.
        XCTAssertTrue(row.label.localizedCaseInsensitiveContains("cinemeta"), "the first Installed row is not Cinemeta")
        XCTAssertFalse(element(app, "addons_row_1").exists, "the fixture has a second add-on; S10 expects Cinemeta alone")
        press(.right)
        XCTAssertTrue(waitUntil(3) { row.hasFocus || labelHasFocus(app, row.label) }, "Right did not land on Cinemeta; focused: \(focusDump(app))")
        guard rowValue(app).hasPrefix(on ? "Off" : "On") else {
            say("Cinemeta already \(on ? "On" : "Off")")
            press(.left)
            return rowValue(app).hasPrefix(on ? "On" : "Off")
        }
        press(.select, settle: 1.5)
        XCTAssertTrue(element(app, "addons_detail_root").waitForExistence(timeout: 5), "the detail page was not pushed")
        XCTAssertTrue(waitUntil(4) { labelHasFocus(app, "Enabled") }, "the detail page did not open on Enabled; focused: \(focusDump(app))")
        if !on { cinemetaMayBeOff = true }
        press(.select, settle: 1.5)
        press(.menu, settle: 1.5)
        let flipped = waitUntil(5) { rowValue(app).hasPrefix(on ? "On" : "Off") }
        XCTAssertTrue(flipped, "Cinemeta did not turn \(on ? "On" : "Off")")
        if on && flipped { cinemetaMayBeOff = false }
        say("Cinemeta \(on ? "enabled" : "disabled")")
        press(.left)
        return flipped
    }

    /// The teardown: a fresh launch, the same hub path, Cinemeta back On.
    private func restoreCinemeta() {
        guard cinemetaMayBeOff else { say("teardown: nothing to restore"); return }
        say("teardown: relaunching to re-enable Cinemeta")
        let app = XCUIApplication()
        app.terminate()
        let fresh = launch()
        openHub(fresh)
        let restored = setCinemeta(fresh, on: true)
        XCTAssertTrue(restored, "teardown could not re-enable Cinemeta")
        say("teardown: Cinemeta restored=\(restored)")
    }

    // MARK: The leg

    func testDisablingTheLastCatalogAddonClearsHomeAndHomeRows() throws {
        let app = launch()
        XCTAssertTrue(waitUntil(60) { cinemetaHeadings(app) > 0 },
                      "Home never showed a Cinemeta heading; is Show Catalog Details in Headings honoured?")
        say("start: Home shows \(cinemetaHeadings(app)) Cinemeta headings")
        addTeardownBlock { [weak self] in self?.restoreCinemeta() }

        openHub(app)
        let (firstPage, before) = homeRows(app, timeout: 10) { $0 > 0 }
        XCTAssertGreaterThan(before?.catalogs ?? 0, 0, "Home Rows lists no catalog row before the disable")
        say("start: Home Rows lists \(before?.catalogs ?? -1) catalog rows, \(before?.collections ?? -1) collection rows")

        // Disable: case (b), no enabled add-on with a manifest is left.
        setCinemeta(app, on: false)

        openTab(app, "Home")
        // KI = B: under a held gate the rows leave at the next release, at most the 4 s backstop.
        let gone = waitUntil(4 + 6) { cinemetaHeadings(app) == 0 }
        XCTAssertTrue(gone, "Home still shows \(cinemetaHeadings(app)) Cinemeta headings after the disable")
        say("disabled: Home shows \(cinemetaHeadings(app)) Cinemeta headings")

        // Home Rows, read through a fresh Remote Setup session (the tab switch closed the first).
        openHub(app)
        let (_, after) = homeRows(app, timeout: 15, notPage: firstPage) { $0 == 0 }
        XCTAssertEqual(after?.catalogs, 0, "Home Rows still lists catalog rows after the disable")
        XCTAssertEqual(after?.collections, before?.collections, "the collection rows must stay")
        say("disabled: Home Rows lists \(after?.catalogs ?? -1) catalog rows, \(after?.collections ?? -1) collection rows")

        // Re-enable: the rows come back.
        setCinemeta(app, on: true)
        openTab(app, "Home")
        XCTAssertTrue(waitUntil(45) { cinemetaHeadings(app) > 0 }, "the Cinemeta headings never came back")
        say("re-enabled: Home shows \(cinemetaHeadings(app)) Cinemeta headings")
    }
}
