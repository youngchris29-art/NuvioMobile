import XCTest

/// S5-fix F3: the walk that compares the live tvOS focus engine with the Subtitle Style view's
/// expected Up/Down moves (`PlayerSubtitleStyleFocusMap` in the app, whose unit tests are only
/// consistency checks of the same table). The UI target cannot see the app's types, so the table is
/// written out here in identifier suffixes; `PlayerSubtitleStyleFocusMapTests.testTheMeasuredTableLiterally`
/// pins the same literal on the app side. Shared by the mpv, Apple sheet and Aether legs.
///
/// Focus is read from `XCUIElementSnapshot.hasFocus` (laid-out controls, never accessibility frames).
/// Nothing here presses Select, so the walk never writes a setting.
enum StyleFocusWalk {
    static let prefix = "player.panel.style."

    /// The controls row by row, left to right (suffixes after `player.panel.style.`). Back is row 0.
    static let rows: [[String]] = [
        ["back"],
        ["size.minus", "size.plus"],
        ["background.minus", "background.plus"],
        ["color.0", "color.1", "color.2", "color.3"],
        ["bold", "outline"],
        ["reset"],
    ]

    static var controls: [String] { rows.flatMap { $0 } }

    static func rowNumber(_ id: String) -> Int { rows.firstIndex { $0.contains(id) } ?? 0 }

    /// The main table, every control enabled (spec S5-fix F3; measured on the simulator, mpv text track).
    static let expected: [String: (up: String, down: String)] = [
        "back": ("back", "size.minus"),
        "size.minus": ("back", "background.minus"),
        "size.plus": ("back", "background.plus"),
        "background.minus": ("size.minus", "color.0"),
        "background.plus": ("size.plus", "color.3"),
        "color.0": ("background.minus", "bold"),
        "color.1": ("background.minus", "bold"),
        "color.2": ("background.minus", "bold"),
        "color.3": ("background.plus", "outline"),
        "bold": ("color.1", "reset"),
        "outline": ("color.3", "reset"),
        "reset": ("bold", "reset"),
    ]

    /// S5-fix F2: the Background row dimmed (the Apple sheet when the system caption style decides the
    /// background). The spec's column for it, inferred from the same nearest-control rule (a disabled
    /// target hands the move on in the same direction); the native leg walks it against the live engine.
    static let backgroundRow: Set<String> = ["background.minus", "background.plus"]
    static let expectedBackgroundDimmed: [String: (up: String, down: String)] = {
        var t = expected
        for id in backgroundRow { t.removeValue(forKey: id) }
        t["size.minus"] = ("back", "color.0")
        t["size.plus"] = ("back", "color.3")
        t["color.0"] = ("size.minus", "bold")
        t["color.1"] = ("size.minus", "bold")
        t["color.2"] = ("size.minus", "bold")
        t["color.3"] = ("size.plus", "outline")
        return t
    }()

    /// The row number counting only rows with an enabled control (Back is 0): the number of one-row
    /// moves from Back to `id` when the rows in `skipped` cannot take focus.
    static func enabledRowNumber(_ id: String, skipped: Set<String>) -> Int {
        let row = rowNumber(id)
        return (1...max(row, 1)).filter { r in r <= row && rows[r].contains { !skipped.contains($0) } }.count
    }

    /// The focused Style control as its suffix; `OUT(<identifier or label>)` when focus is on something
    /// else, `-` when nothing reports focus.
    static func focused(_ app: XCUIApplication) -> String {
        guard let root = try? app.snapshot() else { return "-" }
        var style: String?
        var other: String?
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus {
                if node.identifier.hasPrefix(prefix) {
                    if style == nil { style = String(node.identifier.dropFirst(prefix.count)) }
                } else if other == nil {
                    other = node.identifier.isEmpty ? "label:" + node.label : node.identifier
                }
            }
            node.children.forEach(walk)
        }
        walk(root)
        if let style { return style }
        return other.map { "OUT(\($0))" } ?? "-"
    }

    private static func pause(_ s: Double) { Thread.sleep(forTimeInterval: s) }

    /// Reaches control `id` from wherever focus is: Left x5 and Up x6 park on Back (or on Size when Up
    /// cannot reach Back), one Down off Back to Size -, Down along the left column to the row, Right
    /// along the row. Returns whether `id` has focus.
    static func reach(_ app: XCUIApplication, _ id: String, skipped: Set<String> = []) -> Bool {
        let remote = XCUIRemote.shared
        let row = rowNumber(id)
        let downs = enabledRowNumber(id, skipped: skipped) - 1
        let col = rows[row].firstIndex(of: id) ?? 0
        for _ in 0..<5 { remote.press(.left); pause(0.25) }
        for _ in 0..<6 { remote.press(.up); pause(0.3) }
        pause(0.3)
        if row == 0 { return focused(app) == "back" }
        if focused(app) == "back" { remote.press(.down); pause(0.4) }
        guard ["size.minus", "size.plus"].contains(focused(app)) else {
            print("[FocusMap] park failed at \(focused(app))")
            return false
        }
        for _ in 0..<5 { remote.press(.left); pause(0.25) }
        for _ in 0..<downs { remote.press(.down); pause(0.4) }
        for _ in 0..<5 { remote.press(.left); pause(0.25) }
        for _ in 0..<col { remote.press(.right); pause(0.35) }
        pause(0.2)
        return focused(app) == id
    }

    /// One measured move: where `direction` lands from `id`, or a reach failure.
    struct Move {
        var id: String
        var direction: String
        var landed: String
        var want: String
        var ok: Bool { landed == want }
    }

    /// Walks every control in the all-enabled pattern against `expected`: reach, press Up, compare;
    /// reach, press Down, compare. With `countUpToBack`, the Up press from each control is followed by
    /// further Up presses until Back, and the count must stay within the control's row number.
    /// Returns every measured move and the failures (strings, ready for XCTFail).
    static func walkAllEnabled(_ app: XCUIApplication, tag: String, countUpToBack: Bool) -> (moves: [Move], failures: [String]) {
        walk(app, tag: tag, table: expected, skipped: [], countUpToBack: countUpToBack)
    }

    /// S5-fix F2: the Background-dimmed pattern against `expectedBackgroundDimmed` (Background − / + are
    /// not walked: they cannot take focus). Up repeated must reach Back within the number of enabled rows.
    static func walkBackgroundDimmed(_ app: XCUIApplication, tag: String) -> (moves: [Move], failures: [String]) {
        walk(app, tag: tag, table: expectedBackgroundDimmed, skipped: backgroundRow, countUpToBack: true)
    }

    static func walk(_ app: XCUIApplication, tag: String, table: [String: (up: String, down: String)],
                     skipped: Set<String>, countUpToBack: Bool) -> (moves: [Move], failures: [String]) {
        let remote = XCUIRemote.shared
        var moves: [Move] = []
        var failures: [String] = []
        for id in controls where !skipped.contains(id) {
            for (name, button) in [("up", XCUIRemote.Button.up), ("down", XCUIRemote.Button.down)] {
                let want = name == "up" ? table[id]!.up : table[id]!.down
                guard reach(app, id, skipped: skipped) else {
                    let line = "[FocusMap] \(tag) from=\(id) \(name)=UNREACHED(at \(focused(app))) want=\(want)"
                    print(line)
                    moves.append(Move(id: id, direction: name, landed: "UNREACHED", want: want))
                    failures.append("\(tag): \(id) \(name): control not reachable (focus at \(focused(app)))")
                    continue
                }
                remote.press(button)
                pause(0.6)
                let landed = focused(app)
                let move = Move(id: id, direction: name, landed: landed, want: want)
                moves.append(move)
                print("[FocusMap] \(tag) from=\(id) \(name)=\(landed) want=\(want) \(move.ok ? "OK" : "MISMATCH")")
                if !move.ok { failures.append("\(tag): \(id) \(name) landed on \(landed), table says \(want)") }
                if countUpToBack && name == "up" && id != "back" {
                    var at = landed
                    var presses = 1
                    while at != "back" && presses < 8 {
                        remote.press(.up)
                        pause(0.5)
                        at = focused(app)
                        presses += 1
                    }
                    let row = enabledRowNumber(id, skipped: skipped)
                    print("[FocusMap] \(tag) from=\(id) up-to-back presses=\(presses) at=\(at) limit=\(row)")
                    if at != "back" { failures.append("\(tag): Up from \(id) never reached Back (at \(at))") }
                    else if presses > row { failures.append("\(tag): Up from \(id) needed \(presses) presses, row number is \(row)") }
                }
            }
        }
        return (moves, failures)
    }

    /// Whether every control but Back is disabled (a picture track, styled ASS on mpv).
    static func onlyBackEnabled(_ app: XCUIApplication) -> (ok: Bool, enabled: [String]) {
        let enabled = controls.filter { id in
            guard id != "back" else { return false }
            let el = app.descendants(matching: .any).matching(identifier: prefix + id).firstMatch
            return el.exists && el.isEnabled
        }
        return (enabled.isEmpty, enabled)
    }

    /// Whether every control is enabled (the all-enabled pattern); returns the ones that are not.
    static func disabledControls(_ app: XCUIApplication) -> [String] {
        controls.filter { id in
            let el = app.descendants(matching: .any).matching(identifier: prefix + id).firstMatch
            return !(el.exists && el.isEnabled)
        }
    }

    /// S5-fix F2: the Background-dimmed pattern holds: Background − / + exist and are not enabled, every
    /// other control is enabled. Returns the controls that break it.
    static func backgroundDimmedBreaks(_ app: XCUIApplication) -> [String] {
        controls.filter { id in
            let el = app.descendants(matching: .any).matching(identifier: prefix + id).firstMatch
            guard el.exists else { return true }
            return backgroundRow.contains(id) ? el.isEnabled : !el.isEnabled
        }
    }

    /// Back only: Up, Down, Left and Right from Back all stay on Back.
    static func walkBackOnly(_ app: XCUIApplication, tag: String) -> [String] {
        let remote = XCUIRemote.shared
        var failures: [String] = []
        if focused(app) != "back" { failures.append("\(tag): focus does not open on Back (at \(focused(app)))") }
        for (name, button) in [("up", XCUIRemote.Button.up), ("down", XCUIRemote.Button.down),
                               ("left", XCUIRemote.Button.left), ("right", XCUIRemote.Button.right)] {
            remote.press(button)
            pause(0.6)
            let at = focused(app)
            print("[FocusMap] \(tag) from=back \(name)=\(at) want=back \(at == "back" ? "OK" : "MISMATCH")")
            if at != "back" { failures.append("\(tag): \(name) from Back landed on \(at), every other control is disabled") }
        }
        return failures
    }
}
