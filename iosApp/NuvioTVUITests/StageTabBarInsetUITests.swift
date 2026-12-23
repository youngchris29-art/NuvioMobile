import XCTest

/// BUG-278: with the tab bar at the top (Navigation Style Tabs), the Stage Home's title block must
/// start clear of the bar; with the Rail it keeps its 120 pt top. The oracle is the text slot's
/// LAID-OUT top (`debug_stageTop slot=`, from `onGeometryChange` on the framed slot), never an
/// accessibility frame of the hero. The bar's bottom is the system tab bar's frame: the only
/// reading of where tvOS draws it.
final class StageTabBarInsetUITests: XCTestCase {

    let remote = XCUIRemote.shared

    /// Clearance the title block keeps under the bar's bottom edge.
    private static let minimumGap: CGFloat = 16

    override func setUpWithError() throws {
        continueAfterFailure = true
    }

    // MARK: - Helpers (duplicated per file, house rule)

    private func pause(_ seconds: TimeInterval) {
        Thread.sleep(forTimeInterval: seconds)
    }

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
        print("[StageTabBarInsetUITests] \(name): \(text)")
    }

    @discardableResult
    private func launch(_ extra: [String]) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = extra
        app.launch()
        let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
        XCTAssertTrue(chris.waitForExistence(timeout: 90), "profile picker never appeared — is the FA87 fixture set up?")
        if chris.exists {
            DetailEntryRoute.selectChrisTile(self, app, timeout: 5)
        }
        return app
    }

    private func probe(_ app: XCUIApplication, _ id: String) -> String {
        let element = app.descendants(matching: .any)[id].firstMatch
        return element.exists ? element.label : "\(id) <absent>"
    }

    private static func number(_ line: String, _ key: String) -> CGFloat? {
        for part in line.split(separator: " ") {
            let pair = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard pair.count == 2, pair[0] == Substring(key), let value = Double(pair[1]) else { continue }
            return CGFloat(value)
        }
        return nil
    }

    private static func arguments(style: String) -> [String] {
        ["-home_layout", "stage", "-sidebar_style", style, "-hero_trailer_autoplay", "NO",
         "-inline_trailers_enabled", "NO"]
    }

    /// Waits until the slot reports a laid-out top (the stage mounts after the first catalogs).
    private func stageTop(_ app: XCUIApplication, timeout: TimeInterval = 40) -> String {
        let deadline = Date().addingTimeInterval(timeout)
        var line = probe(app, "debug_stageTop")
        while Date() < deadline {
            if let slot = Self.number(line, "slot"), slot >= 0 { return line }
            pause(1)
            line = probe(app, "debug_stageTop")
        }
        return line
    }

    func testStageTitleClearsTheTopTabBar() {
        let app = launch(Self.arguments(style: "tabs"))
        pause(10)
        let line = stageTop(app)
        let bar = app.tabBars.firstMatch
        let barFrame = bar.exists ? bar.frame : .null
        note("tabs", "\(line) tabBar=\(barFrame) screen=\(app.frame)")
        shot("tabs_stage_top")
        guard let slot = Self.number(line, "slot"), slot >= 0 else {
            return XCTFail("the stage never reported a laid-out top: \(line)")
        }
        XCTAssertFalse(barFrame.isNull, "Tabs mode shows a system tab bar")
        if !barFrame.isNull {
            XCTAssertGreaterThanOrEqual(slot, barFrame.maxY + Self.minimumGap,
                                        "BUG-278: the stage title starts \(slot - barFrame.maxY) pt under the bar's bottom \(barFrame.maxY)")
        }
        app.terminate()
    }

    func testStageTitleKeepsItsTopWithTheRail() {
        let app = launch(Self.arguments(style: "rail"))
        pause(10)
        let line = stageTop(app)
        note("rail", line)
        shot("rail_stage_top")
        XCTAssertEqual(Self.number(line, "block"), 120, "the Rail keeps the 120 pt stage top: \(line)")
        XCTAssertEqual(Self.number(line, "slot"), 120, "laid out at 120 with the Rail: \(line)")
        app.terminate()
    }
}
