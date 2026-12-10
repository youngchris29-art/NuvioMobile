import XCTest

/// Spec S5 4.1 and 8.2 (wave W2): Settings › Subtitles & Audio › Size is a pushed list of 29 sizes
/// (67 % to 222 % of Medium), and the pushed page opens focused on the CHECKED value, not on the
/// first row. The leg reads the row's value, opens the list and checks the focused row reads the
/// same; then picks the neighbouring size, checks the row follows, reopens the list and checks focus
/// is on the new value; then picks the original size back, so the fixture ends as it started.
///
/// The fixture profile is the signed-out local guest "Chris"; nothing here signs in. Every Select is
/// pressed only once focus is verified on the intended element. House rule: this file owns its helpers.
final class SubtitleStyleSettingsUITests: XCTestCase {
    private let remote = XCUIRemote.shared
    private static let rowTitle = "Size"
    private static let rowID = "subtitles_row_size"
    /// The largest size: "+" (Down in the list) has nowhere to go from it.
    private static let largestLabel = "222%"

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
    }

    func testSizeListOpensOnTheCheckedValue() throws {
        let app = launch()
        try openSubtitlesPane(app)
        try restoreSizeInTeardown(app)
        let walk = walkToExplainerRow(app, title: Self.rowTitle)
        shot(app, "ss1_size_row")
        XCTAssertTrue(walk.reached, "never reached the Size row walking the Subtitles & Audio pane — rows seen: \(walk.rows)")
        let before = rowValue(app)
        XCTAssertFalse(before.isEmpty, "the Size row shows no value — \(rowDump(app))")
        XCTAssertTrue(before.hasSuffix("%") || before.contains("% · "), "the Size row must read a percentage, got '\(before)'")

        // 1. The pushed list opens on the checked value.
        try selectIfFocused(app, "size_row") { explainerTitle(app) == Self.rowTitle }
        XCTAssertTrue(waitForFocusedLabel(app, timeout: 3) { $0 == before },
                      "the Size list must open focused on the checked '\(before)', focused: \(focusedLabels(app))")
        shot(app, "ss2_list_opened_on_checked")

        // 2. Pick the neighbouring size; the row follows.
        let away: XCUIRemote.Button = before == Self.largestLabel ? .up : .down
        let back: XCUIRemote.Button = away == .down ? .up : .down
        remote.press(away)
        pause(0.6)
        let next = focusedLabels(app).first { $0 != before && $0.contains("%") } ?? ""
        XCTAssertFalse(next.isEmpty, "one press in the list must focus another size, focused: \(focusedLabels(app))")
        try selectIfFocused(app, "size_neighbour") { focusedLabels(app).contains(next) }
        pause(1.5)
        XCTAssertTrue(waitForRowValue(app, timeout: 3) { $0 == next }, "after picking '\(next)' the row reads '\(rowValue(app))'")
        shot(app, "ss3_neighbour_picked")

        // 3. Reopened, the list is focused on the new value.
        XCTAssertTrue(waitFor(timeout: 3) { explainerTitle(app) == Self.rowTitle },
                      "focus did not come back to the Size row after the pick, explainer: '\(explainerTitle(app))'")
        try selectIfFocused(app, "size_row_again") { explainerTitle(app) == Self.rowTitle }
        XCTAssertTrue(waitForFocusedLabel(app, timeout: 3) { $0 == next },
                      "the reopened Size list must open focused on '\(next)', focused: \(focusedLabels(app))")
        shot(app, "ss4_list_reopened_on_new_value")

        // 4. Put the original size back.
        remote.press(back)
        pause(0.6)
        try selectIfFocused(app, "size_original") { focusedLabels(app).contains(before) }
        pause(1.5)
        XCTAssertTrue(waitForRowValue(app, timeout: 3) { $0 == before },
                      "restoring '\(before)' failed, the row reads '\(rowValue(app))'")
        shot(app, "ss5_restored")
    }

    /// Spec S5 G4: the preview's 16:9 box (laid out) is no wider than the list row's content width, and
    /// at 222 % the sample line stays on one line (its laid-out height equals its unwrapped one-line
    /// height and its width fits the box's inner width). Read from `debug_subtitlePreviewProbe`; the
    /// size is set to 222 % through the Size list and put back.
    ///
    /// S5-fix review r3: seeded with `KnownStyle.measuring` first (Bold and the outline change the
    /// line's laid-out width at 222 %).
    func testPreviewFitsTheRowAndTheLargestSizeStaysOnOneLine() throws {
        let unseeded = launch()
        try openSubtitlesPane(unseeded)
        XCTAssertTrue(waitFor(timeout: 5) { self.previewProbe(unseeded)["slot"] != nil }, "no preview probe before the seed")
        let seeded = try FixtureSizeRestore.seed(self, .measuring, app: unseeded, probe: { self.previewProbe(unseeded) },
                                                 relaunch: { let a = self.launch(); try self.openSubtitlesPane(a)
                                                             return (a, { self.previewProbe(a) }) })
        let app = seeded.app
        sizeSlot = String(seeded.slot)
        let probe = app.descendants(matching: .any)["debug_subtitlePreviewProbe"]
        XCTAssertTrue(probe.waitForExistence(timeout: 5), "no preview probe in the Subtitles & Audio pane")
        XCTAssertTrue(waitFor(timeout: 3) { (Double(previewProbe(app)["row"] ?? "") ?? 0) > 0 }, "the probe has no row width: \(probe.label)")
        let first = previewProbe(app)
        let row = Double(first["row"] ?? "") ?? 0
        let box = size(first["box"])
        print("[StyleGeom] G4 row=\(row) box=\(box) line=\(first["line"] ?? "-") one=\(first["one"] ?? "-") sp=\(first["sp"] ?? "-")")
        XCTAssertEqual(box.width, 640, accuracy: 0.5, "the preview box is not 640 wide: \(probe.label)")
        XCTAssertEqual(box.height, 360, accuracy: 0.5, "the preview box is not 360 tall: \(probe.label)")
        XCTAssertLessThanOrEqual(box.width, row, "G4: the preview box is wider than the list row's content width")

        let walk = walkToExplainerRow(app, title: Self.rowTitle)
        XCTAssertTrue(walk.reached, "never reached the Size row — rows seen: \(walk.rows)")
        let before = rowValue(app)
        XCTAssertFalse(before.isEmpty, "the Size row shows no value — \(rowDump(app))")
        if before != Self.largestLabel {
            try selectIfFocused(app, "size_row_g4") { explainerTitle(app) == Self.rowTitle }
            XCTAssertTrue(waitForFocusedLabel(app, timeout: 3) { $0 == before }, "the Size list did not open on '\(before)'")
            for _ in 0..<30 where !focusedLabels(app).contains(Self.largestLabel) {
                remote.press(.down)
                pause(0.35)
            }
            try selectIfFocused(app, "size_largest") { focusedLabels(app).contains(Self.largestLabel) }
            pause(1.5)
            XCTAssertTrue(waitForRowValue(app, timeout: 3) { $0 == Self.largestLabel }, "the row reads '\(rowValue(app))' after picking 222%")
        }
        XCTAssertTrue(waitFor(timeout: 3) { previewProbe(app)["sp"] == "40" }, "the preview is not at 40 sp: \(probe.label)")
        XCTAssertEqual(previewProbe(app)["slot"], sizeSlot, "the size was stored to another profile slot")
        pause(0.5)
        let largest = previewProbe(app)
        let line = size(largest["line"])
        let one = size(largest["one"])
        print("[StyleGeom] G4 at 222%: row=\(largest["row"] ?? "-") box=\(largest["box"] ?? "-") line=\(line) one=\(one)")
        shot(app, "g4_preview_222")
        XCTAssertGreaterThan(one.height, 0, "no one-line measurement: \(probe.label)")
        XCTAssertEqual(line.height, one.height, accuracy: 1, "G4: the sample line wraps at 222 % (laid out \(line), one line \(one))")
        XCTAssertLessThanOrEqual(one.width, 640 - 2 * 16, "G4: the sample line at 222 % is wider than the preview's inner width")

        // Put the original size back.
        if before != Self.largestLabel {
            XCTAssertTrue(waitFor(timeout: 3) { explainerTitle(app) == Self.rowTitle },
                          "focus did not come back to the Size row, explainer: '\(explainerTitle(app))'")
            try selectIfFocused(app, "size_row_restore") { explainerTitle(app) == Self.rowTitle }
            pause(1.0)
            // Walk toward the original by its percentage (the list's opening focus is the other leg's
            // subject; this one only needs the size back).
            let goal = percent(before) ?? 100
            for _ in 0..<40 where !focusedLabels(app).contains(before) {
                guard let here = focusedLabels(app).compactMap(percent).first else { remote.press(.up); pause(0.35); continue }
                remote.press(here > goal ? .up : .down)
                pause(0.35)
            }
            try selectIfFocused(app, "size_restore") { focusedLabels(app).contains(before) }
            pause(1.5)
            XCTAssertTrue(waitForRowValue(app, timeout: 3) { $0 == before }, "restoring '\(before)' failed, the row reads '\(rowValue(app))'")
        }
    }

    /// "139%" or "100% · Medium" → 139 / 100.
    private func percent(_ label: String) -> Int? {
        guard let head = label.split(separator: "%").first, label.contains("%") else { return nil }
        return Int(head.trimmingCharacters(in: .whitespaces))
    }

    /// S5 W4 r1 P2-1: captures the profile slot and the stored size from the preview probe (the pane
    /// is open) before the leg's first write and registers the one fixture restore
    /// (`FixtureSizeRestore`: no player, no media fixture, the named slot only).
    private func restoreSizeInTeardown(_ app: XCUIApplication) throws {
        XCTAssertTrue(waitFor(timeout: 5) { Int(previewProbe(app)["sp"] ?? "") != nil && previewProbe(app)["slot"] != nil },
                      "the preview probe has no stored size or slot")
        let captured = try FixtureSizeRestore.register(self, probe: { self.previewProbe(app) })
        sizeSlot = String(captured.slot)
    }

    /// The profile slot the leg's size writes go to (S5 W4 r1 P2-1).
    private var sizeSlot: String?

    /// S5 W4 r1 P2-1: the restore refuses a slot that is not the entered profile's, writes nothing,
    /// and the helper fails on it. Stage review r1 P2-2: the teardown enters the requested slot's own
    /// tile, so the refusal is provoked by entering this leg's slot while asking for the next one.
    /// S5-fix review r2 P3: the request carries a full style snapshot too (size, background, text
    /// colour, bold, outline, each different from the entered profile's), and after a relaunch every
    /// one of the entered profile's fields is unchanged. The leg registers a `.style` restore of its own
    /// slot first, so a write that escapes the refusal is put back after the failure is reported.
    func testSizeRestoreRefusesASlotThatIsNotActive() throws {
        let app = launch()
        try openSubtitlesPane(app)
        XCTAssertTrue(waitFor(timeout: 5) {
            Int(previewProbe(app)["sp"] ?? "") != nil && previewProbe(app)["slot"] != nil
                && FixtureSizeRestore.styleSnapshot(probe: previewProbe(app)) != nil
        }, "the preview probe has no stored size, slot or style: \(previewProbe(app))")
        let p = previewProbe(app)
        let slot = try XCTUnwrap(p["slot"].flatMap(Int.init), "no slot: \(p)")
        let start = try XCTUnwrap(p["sp"].flatMap(Int.init), "no size: \(p)")
        let startStyle = try XCTUnwrap(FixtureSizeRestore.styleSnapshot(probe: p), "no style: \(p)")
        _ = try FixtureSizeRestore.register(self, probe: { self.previewProbe(app) }, scope: .style)
        app.terminate()
        let other = slot + 1
        let other_sp = start == 40 ? 39 : start + 1
        let otherStyle = FixtureSizeRestore.StyleSnapshot(
            background: startStyle.background == "C0112233" ? "40332211" : "C0112233",
            textColor: startStyle.textColor == "FF00FF00" ? "FFFF00FF" : "FF00FF00",
            bold: !startStyle.bold, outline: !startStyle.outline,
            outlineColor: startStyle.outlineColor == "FF0000FF" ? "FFFF0000" : "FF0000FF",
            outlineWidth: startStyle.outlineWidth == 4 ? 3 : 4,
            bottomOffset: startStyle.bottomOffset == 150 ? 120 : 150)
        let fields = FixtureSizeRestore.run(self, sp: other_sp, slot: other, enter: slot, style: otherStyle)
        print("[SizeRestore] refusal leg: entered slot \(slot) (sp \(start) \(startStyle.fields)), asked for slot \(other) "
              + "(sp \(other_sp) \(otherStyle.fields)): \(fields)")
        XCTAssertEqual(fields["restore"], "refused", "a restore for slot \(other) was not refused: \(fields)")
        XCTAssertEqual(fields["active"], String(slot))
        XCTAssertEqual(fields["wanted"], String(other))
        XCTAssertNil(fields["bg"], "a refused restore reported a style write: \(fields)")
        // The helper's verdict on that outcome is a failure (checked on the fields; a second launch
        // here would enter the other slot's own tile, if there is one, and really restore it).
        XCTAssertNotNil(FixtureSizeRestore.failure(fields, sp: other_sp, slot: other, style: otherStyle),
                        "a refused restore must fail the helper")
        // Nothing was written: the entered profile still has its size and every style field.
        let again = launch()
        try openSubtitlesPane(again)
        XCTAssertTrue(waitFor(timeout: 5) { FixtureSizeRestore.styleSnapshot(probe: previewProbe(again)) != nil },
                      "the preview probe has no stored style")
        let after = previewProbe(again)
        print("[SizeRestore] refusal leg after relaunch: \(after)")
        XCTAssertEqual(after["sp"], String(start), "a refused restore changed the stored size")
        XCTAssertEqual(after["slot"], String(slot))
        for (key, want) in startStyle.fields.sorted(by: { $0.key < $1.key }) {
            XCTAssertEqual(after[key], want, "a refused restore changed \(key) (asked for \(otherStyle.fields[key] ?? "-")): \(after)")
        }
        again.terminate()
    }

    private func previewProbe(_ app: XCUIApplication) -> [String: String] {
        let el = app.descendants(matching: .any)["debug_subtitlePreviewProbe"]
        guard el.exists else { return [:] }
        var out: [String: String] = [:]
        for part in el.label.split(separator: " ") {
            let kv = part.split(separator: "=", maxSplits: 1).map(String.init)
            if kv.count == 2 { out[kv[0]] = kv[1] }
        }
        return out
    }

    /// "w,h" → CGSize.
    private func size(_ text: String?) -> CGSize {
        let parts = text?.split(separator: ",").compactMap { Double($0) } ?? []
        guard parts.count == 2 else { return .zero }
        return CGSize(width: parts[0], height: parts[1])
    }

    /// S5 W3 B1 fix round 1: with 222 % checked the pushed list opened focused on 139 % (the first
    /// scroll of a lazy `List` fell short and the checked row was never on screen). The list must
    /// open on the checked row at the far end (222 %, the last of 29 rows) and in the middle (150 %).
    /// The size is given as a launch argument (argument domain, read by the app's own settings read),
    /// so the leg opens the list and writes nothing: the fixture's stored size is left as it was. The
    /// other 27 values were checked once the same way (batch research folder, `s5-b1-fix1-diag`).
    func testSizeListOpensOnTheFarAndMiddleValues() throws {
        for (sp, label) in [(40, "222%"), (27, "150%")] {
            let app = XCUIApplication()
            app.launchArguments += ["-home_layout", "classic", "-subtitle_font_size_sp_1", String(sp)]
            app.launch()
            let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
            XCTAssertTrue(chris.waitForExistence(timeout: 90), "the profile picker never appeared")
            DetailEntryRoute.selectChrisTile(self, app, timeout: 5)
            pause(8)
            try openSubtitlesPane(app)
            let walk = walkToExplainerRow(app, title: Self.rowTitle)
            XCTAssertTrue(walk.reached, "never reached the Size row — rows seen: \(walk.rows)")
            XCTAssertTrue(rowValue(app).hasPrefix(label), "the Size row reads '\(rowValue(app))' for \(sp) sp")
            try selectIfFocused(app, "size_row_\(sp)") { explainerTitle(app) == Self.rowTitle }
            XCTAssertTrue(waitForFocusedLabel(app, timeout: 3) { $0.hasPrefix(label) },
                          "the Size list must open focused on \(label), focused: \(focusedLabels(app))")
            shot(app, "size_list_opened_\(sp)")
            app.terminate()
        }
    }


    /// Review r2 P2-1 / P3-2: a move inside the pushed list's landing keeps the focus where the user
    /// put it. 222 % checked (the far end: scrolls, the claim and the 0.45 s re-claim all run);
    /// `-debug.focusLandingDelayScale 8` (DEBUG only) stretches the re-claim to 3.6 s so the Up press
    /// lands inside the landing; the leg checks it did. Without the guard the re-claim pulls the
    /// focus back to 222 % (fail-without-fix log in the batch research folder). Nothing is written.
    func testSizeListMoveInsideTheLandingKeepsFocus() throws {
        let window = 0.45 * 8
        let app = XCUIApplication()
        app.launchArguments += ["-home_layout", "classic", "-subtitle_font_size_sp_1", "40",
                                "-debug.focusLandingDelayScale", "8"]
        app.launch()
        let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
        XCTAssertTrue(chris.waitForExistence(timeout: 90), "the profile picker never appeared")
        DetailEntryRoute.selectChrisTile(self, app, timeout: 5)
        pause(8)
        try openSubtitlesPane(app)
        let walk = walkToExplainerRow(app, title: Self.rowTitle)
        XCTAssertTrue(walk.reached, "never reached the Size row — rows seen: \(walk.rows)")
        try selectIfFocused(app, "size_row_move") { explainerTitle(app) == Self.rowTitle }
        let opened = Date()
        // Press only once a row of the list has the focus (a press with nothing focused moves nothing).
        XCTAssertTrue(waitFor(timeout: 2.5) { focusedLabels(app).contains(where: isSizeOption) },
                      "no size row took the focus: \(focusedLabels(app))")
        let landed = focusedLabels(app).first(where: isSizeOption) ?? ""
        remote.press(.up)
        pause(0.3)
        let moved = focusedLabels(app).first(where: isSizeOption) ?? ""
        let movedAt = Date().timeIntervalSince(opened)
        print("[SizeLeg] landing: landed=\(landed) moved=\(moved) at \(String(format: "%.2f", movedAt)) s of \(window) s")
        XCTAssertLessThan(movedAt, window - 0.4, "the Up press did not land inside the landing")
        XCTAssertFalse(moved.isEmpty, "no size row reports focus after Up")
        XCTAssertNotEqual(moved, landed, "Up did not move the focus")
        XCTAssertFalse(moved.hasPrefix("222%"), "the move ended on the checked row, the leg proves nothing")
        pause(window - movedAt + 1.5)   // past the re-claim
        XCTAssertEqual(focusedLabels(app).first(where: isSizeOption), moved, "the landing took the focus back from the user")
        shot(app, "size_list_move_inside_landing")
        app.terminate()
    }

    /// A row of the pushed Size list: its label starts with the percentage ("222%", "100% · Medium").
    private func isSizeOption(_ label: String) -> Bool {
        (label.first?.isNumber ?? false) && label.contains("%")
    }

    // MARK: - Launch and navigation

    private func launch() -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments += ["-home_layout", "classic"]
        app.launch()
        let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
        XCTAssertTrue(chris.waitForExistence(timeout: 90), "the profile picker never appeared")
        DetailEntryRoute.selectChrisTile(self, app, timeout: 5)
        pause(8)
        return app
    }

    /// Settings tab, root list, then the Subtitles & Audio category, each Select only on verified focus.
    private func openSubtitlesPane(_ app: XCUIApplication) throws {
        let tabNames = ["Home", "Search", "Discover", "Library", "Add-ons", "Settings", "Profile"]
        for _ in 0..<40 {
            if tabNames.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) { break }
            remote.press(.up)
            pause(0.35)
        }
        let settings = app.buttons["Settings"]
        if !moveFocus(.right, until: settings, max: 6) { _ = moveFocus(.left, until: settings, max: 8) }
        try selectIfFocused(app, "settings_tab") { settings.exists && settings.hasFocus }
        pause(2)
        remote.press(.down)
        pause(1)
        // A persisted path may have left a pane open: Menu back only while no root list shows.
        for _ in 0..<3 where !rootPresent(app) {
            remote.press(.menu)
            pause(1.2)
        }
        XCTAssertTrue(rootPresent(app), "the Settings root list never appeared")
        var onCategory = focusedRootIsSubtitles(app)
        for _ in 0..<12 where !onCategory { remote.press(.down); pause(0.6); onCategory = focusedRootIsSubtitles(app) }
        for _ in 0..<14 where !onCategory { remote.press(.up); pause(0.6); onCategory = focusedRootIsSubtitles(app) }
        try selectIfFocused(app, "settings_category_subtitlesAudio") { focusedRootIsSubtitles(app) }
        pause(1.5)
        XCTAssertTrue(app.descendants(matching: .any)["settings_pane_subtitlesAudio"].waitForExistence(timeout: 4),
                      "the Subtitles & Audio pane did not push")
    }

    private func rootPresent(_ app: XCUIApplication) -> Bool {
        app.descendants(matching: .any)["settings_root_list"].exists
            || app.descendants(matching: .any)
                .matching(NSPredicate(format: "identifier BEGINSWITH 'settings_category_'")).firstMatch.exists
    }

    /// The focused root row is Subtitles & Audio: by identifier inside the focused subtree, or by label.
    private func focusedRootIsSubtitles(_ app: XCUIApplication) -> Bool {
        guard let root = try? app.snapshot() else { return false }
        var focused: [XCUIElementSnapshot] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus { focused.append(node) }
            node.children.forEach(walk)
        }
        walk(root)
        func hasID(_ node: XCUIElementSnapshot) -> Bool {
            node.identifier == "settings_category_subtitlesAudio" || node.children.contains(where: hasID)
        }
        return focused.contains { hasID($0) || $0.label.hasPrefix("Subtitles & Audio") }
    }

    // MARK: - The explainer walk

    private func explainerTitle(_ app: XCUIApplication) -> String {
        let title = app.staticTexts["settings_explainer_title"]
        return title.exists ? title.label : ""
    }

    /// From the pane's current row, presses Down until the explainer names `title`, recording each
    /// row's explainer title.
    private func walkToExplainerRow(_ app: XCUIApplication, title: String, maxPresses: Int = 20)
        -> (reached: Bool, rows: [String]) {
        func read() -> String {
            pause(0.4)
            return explainerTitle(app)
        }
        var current = read()
        var rows = [current]
        var presses = 0
        while current != title && presses < maxPresses {
            remote.press(.down)
            presses += 1
            pause(0.5)
            current = read()
            if rows.last != current { rows.append(current) }
        }
        return (current == title, rows)
    }

    // MARK: - The row

    /// The Size row's trailing value, from one snapshot: the node tagged `subtitles_row_size` (or the
    /// focused node whose label starts with the title), then its accessibility value, its label after
    /// the title, or the first text in its subtree that is not the title.
    private func rowValue(_ app: XCUIApplication) -> String {
        guard let root = try? app.snapshot() else { return "" }
        func find(_ node: XCUIElementSnapshot) -> XCUIElementSnapshot? {
            if node.identifier == Self.rowID { return node }
            for child in node.children { if let hit = find(child) { return hit } }
            return nil
        }
        func findFocused(_ node: XCUIElementSnapshot) -> XCUIElementSnapshot? {
            if node.hasFocus, node.label.hasPrefix(Self.rowTitle) { return node }
            for child in node.children { if let hit = findFocused(child) { return hit } }
            return nil
        }
        guard let row = find(root) ?? findFocused(root) else { return "" }
        if let value = row.value as? String, !value.isEmpty { return value }
        let label = row.label
        for prefix in [Self.rowTitle + ", ", Self.rowTitle] where label.hasPrefix(prefix) && label.count > prefix.count {
            return String(label.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
        }
        func texts(_ node: XCUIElementSnapshot) -> [String] {
            var out: [String] = []
            if node.elementType == .staticText, !node.label.isEmpty, node.label != Self.rowTitle { out.append(node.label) }
            for child in node.children { out += texts(child) }
            return out
        }
        return texts(row).first ?? ""
    }

    /// For failure messages: every focused node and the tagged row, with identifier, label and value.
    private func rowDump(_ app: XCUIApplication) -> String {
        guard let root = try? app.snapshot() else { return "<no snapshot>" }
        var out: [String] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus || node.identifier == Self.rowID || node.label.hasPrefix(Self.rowTitle) {
                out.append("[\(node.elementType.rawValue) id=\(node.identifier) label=\(node.label) value=\(String(describing: node.value)) focus=\(node.hasFocus)]")
            }
            node.children.forEach(walk)
        }
        walk(root)
        return out.joined(separator: " ")
    }

    private func waitForRowValue(_ app: XCUIApplication, timeout: TimeInterval, _ ok: (String) -> Bool) -> Bool {
        waitFor(timeout: timeout) { ok(rowValue(app)) }
    }

    private func waitForFocusedLabel(_ app: XCUIApplication, timeout: TimeInterval, _ ok: (String) -> Bool) -> Bool {
        waitFor(timeout: timeout) { focusedLabels(app).contains(where: ok) }
    }

    private func waitFor(timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if condition() { return true }
            pause(0.3)
        }
        return condition()
    }

    // MARK: - Focus and remote

    private func focusedLabels(_ app: XCUIApplication) -> [String] {
        guard let root = try? app.snapshot() else { return [] }
        var out: [String] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus, !node.label.isEmpty { out.append(node.label) }
            node.children.forEach(walk)
        }
        walk(root)
        return out
    }

    private func selectIfFocused(_ app: XCUIApplication, _ what: String, when isTarget: () -> Bool) throws {
        guard isTarget() else {
            shot(app, "unverified_\(what)")
            let focused = focusedLabels(app)
            if focused.isEmpty { throw XCTSkip("\(what): no element reports focus on this runtime — not pressing Select blind") }
            XCTFail("\(what): focus is not on the intended element (focused: \(focused)) — not pressing Select")
            return
        }
        remote.press(.select)
    }

    private func moveFocus(_ direction: XCUIRemote.Button, until element: XCUIElement, max: Int) -> Bool {
        for _ in 0..<max {
            if element.exists && element.hasFocus { return true }
            remote.press(direction)
            pause(0.7)
        }
        return element.exists && element.hasFocus
    }

    private func pause(_ seconds: TimeInterval) { Thread.sleep(forTimeInterval: seconds) }

    private func shot(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
