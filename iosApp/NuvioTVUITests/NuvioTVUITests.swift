import XCTest

/// One `rows` probe line, parsed down to what the reorder rule needs. `index` is the line's
/// position in the FULL probe-line array, which is how the rule places it against the `commit`
/// line and against any disqualifying line between two `rows` lines.
struct RowsProbeLine: Equatable {
    let index: Int
    /// The ordered row-id digests from `order=` (or the three real ids from `first=` on a build
    /// older than that token).
    let order: [String]
    /// The Home Rows settings-order digest from `settingsSig=`, or nil on a build that predates it.
    let settingsSig: String?
    /// The whole line, so a failure message can quote it.
    let raw: String
}

/// Whether a reorder between two consecutive `rows` probe lines is a violation.
///
/// A reorder is two row ids present in BOTH lines that swap relative position. Rows growing as
/// catalog batches stream in is not a reorder and never was; this rule only ever looks at ids the
/// two lines share.
///
/// The rule is NOT "rows never reorder". `RowsGate` (HomeHeroCommit.swift) is explicit that the
/// gate exists to make the FIRST paint atomic - hero, sections and rows in one turn - and that
/// afterwards "post-commit reorders are allowed by design". The thing BUG-86 is about is a rebuild
/// that reshuffles the rows BEFORE the hero has committed (the tester's video: "Top 10 des films"
/// on top, then a rebuild that puts "Nouveaux films" first, with skeletons under it).
///
/// So a reorder is accepted only when all three hold:
///   1. it is OBSERVED after the first `commit` line (the later of the two `rows` lines is
///      post-commit). The gated rebuild's own `rows` line is logged from inside the commit
///      continuation, immediately BEFORE the `commit` line, so it is always the `earlier` half of
///      the pair that matters and this stays a strict pre/post split;
///   2. `settingsSig=` actually MOVED between the two lines, i.e. the Home Rows order the rebuild
///      walks is a different order now. That is what makes the reorder attributable to a settings
///      publish (a cloud pull landing the order the user set on another device - the launch sync
///      burst's step 2, and the real event it simulates) rather than to rows reshuffling under a
///      settings order that never moved, which is an unstable rebuild and stays a failure. A line
///      with no `settingsSig=` (a log from a build before this token) can attribute nothing, so it
///      is rejected exactly as it was before this rule existed;
///   3. nothing disqualifying sits between them - a second `commit`, or a `publish … headChanged=1`.
///      Either means the reorder rode a re-decision of the hero head, which is the double-commit
///      the whole photo contract exists to catch, and no settings change excuses it.
enum RowsOrderRule {
    struct Violation: Equatable {
        let earlier: RowsProbeLine
        let later: RowsProbeLine
        /// Why the reorder was not excused, for the failure message.
        let reason: String
    }

    /// - Parameters:
    ///   - rowsLines: every `rows` line, in emission order.
    ///   - firstCommitIndex: index of the first `commit` line in the full probe-line array, or nil
    ///     when the run never committed (a separate assertion already fails that case).
    ///   - disqualifyingIndices: indices of `commit` lines after the first and of
    ///     `publish … headChanged=1` lines, in the same array.
    static func firstViolation(rowsLines: [RowsProbeLine],
                               firstCommitIndex: Int?,
                               disqualifyingIndices: Set<Int>) -> Violation? {
        guard rowsLines.count > 1 else { return nil }
        for i in 1..<rowsLines.count {
            let earlier = rowsLines[i - 1]
            let later = rowsLines[i]
            let laterPosition = Dictionary(uniqueKeysWithValues: later.order.enumerated().map { ($1, $0) })
            let sharedPositionsInEarlierOrder = earlier.order.compactMap { laterPosition[$0] }
            if sharedPositionsInEarlierOrder == sharedPositionsInEarlierOrder.sorted() { continue }

            guard let firstCommitIndex, later.index > firstCommitIndex else {
                return Violation(earlier: earlier, later: later,
                                 reason: "the reorder landed before the hero committed — rows must not reshuffle under an uncommitted hero")
            }
            guard let earlierSig = earlier.settingsSig, let laterSig = later.settingsSig else {
                return Violation(earlier: earlier, later: later,
                                 reason: "no settingsSig= on one or both lines, so the reorder cannot be attributed to a Home Rows settings change")
            }
            guard earlierSig != laterSig else {
                return Violation(earlier: earlier, later: later,
                                 reason: "the Home Rows settings order did not change (settingsSig=\(laterSig) on both lines) — rows reshuffled on their own")
            }
            if let blocker = disqualifyingIndices.filter({ $0 > earlier.index && $0 <= later.index }).min() {
                return Violation(earlier: earlier, later: later,
                                 reason: "a second commit or a headChanged=1 publish (probe line \(blocker)) landed between the two lines — the reorder rode a re-decision of the hero head")
            }
        }
        return nil
    }
}

/// Pure-rule coverage for `RowsOrderRule`: no app launch, no simulator interaction, so it runs in
/// milliseconds alongside the UI gates it guards. The accepted case is the one the launch sync
/// burst produces on a warm fixture (`test31HeroCommitsOnce` Leg B, 2026-09-05: commit at 5457 ms
/// with `art=ready waited=9ms`, then the burst's `applyFromRemote` reversing all 34 rows at
/// 6451 ms); every rejected case is a shape the old, position-only rule caught and this one must
/// keep catching.
final class RowsOrderRuleTests: XCTestCase {
    private func line(_ index: Int, _ order: [String], _ sig: String?) -> RowsProbeLine {
        RowsProbeLine(index: index, order: order, settingsSig: sig, raw: "rows #\(index)")
    }

    func testGrowingRowsAreNotAReorder() {
        let lines = [line(0, ["a", "b", "c"], "s1"), line(2, ["a", "b", "c", "d", "e"], "s1")]
        XCTAssertNil(RowsOrderRule.firstViolation(rowsLines: lines, firstCommitIndex: 1, disqualifyingIndices: []))
    }

    func testPostCommitReorderWithMovedSettingsSignatureIsAccepted() {
        let lines = [line(0, ["a", "b", "c"], "s1"), line(5, ["c", "b", "a"], "s2")]
        XCTAssertNil(RowsOrderRule.firstViolation(rowsLines: lines, firstCommitIndex: 1, disqualifyingIndices: []))
    }

    func testPreCommitReorderIsRejectedEvenWhenSettingsMoved() {
        let lines = [line(0, ["a", "b", "c"], "s1"), line(1, ["c", "b", "a"], "s2")]
        let violation = RowsOrderRule.firstViolation(rowsLines: lines, firstCommitIndex: 4, disqualifyingIndices: [])
        XCTAssertNotNil(violation)
        XCTAssertTrue(violation?.reason.contains("before the hero committed") == true, "got \(violation?.reason ?? "nil")")
    }

    func testPostCommitReorderWithUnmovedSettingsSignatureIsRejected() {
        let lines = [line(0, ["a", "b", "c"], "s1"), line(5, ["c", "b", "a"], "s1")]
        let violation = RowsOrderRule.firstViolation(rowsLines: lines, firstCommitIndex: 1, disqualifyingIndices: [])
        XCTAssertNotNil(violation)
        XCTAssertTrue(violation?.reason.contains("did not change") == true, "got \(violation?.reason ?? "nil")")
    }

    func testPostCommitReorderOnAProbeWithoutSettingsSignatureIsRejected() {
        let lines = [line(0, ["a", "b", "c"], nil), line(5, ["c", "b", "a"], nil)]
        XCTAssertNotNil(RowsOrderRule.firstViolation(rowsLines: lines, firstCommitIndex: 1, disqualifyingIndices: []))
    }

    func testReorderRidingASecondCommitIsRejected() {
        let lines = [line(0, ["a", "b", "c"], "s1"), line(5, ["c", "b", "a"], "s2")]
        let violation = RowsOrderRule.firstViolation(rowsLines: lines, firstCommitIndex: 1, disqualifyingIndices: [3])
        XCTAssertNotNil(violation)
        XCTAssertTrue(violation?.reason.contains("re-decision of the hero head") == true, "got \(violation?.reason ?? "nil")")
    }

    func testNoCommitAtAllRejectsAnyReorder() {
        let lines = [line(0, ["a", "b"], "s1"), line(1, ["b", "a"], "s2")]
        XCTAssertNotNil(RowsOrderRule.firstViolation(rowsLines: lines, firstCommitIndex: nil, disqualifyingIndices: []))
    }
}

/// Headless verification harness for the beta.7 UX batch (UX-2/UX-3).
///
/// This sandbox has no Simulator window, so `XCUIRemote` is the only way to drive tvOS focus
/// headlessly (`xcodebuild test` needs no GUI). Tests are deliberately tolerant: navigation is
/// best-effort, every checkpoint captures a named screenshot attachment into the result bundle,
/// and a human (or agent) reviews the exported attachments afterwards. Assertions are kept to
/// existence checks that survive layout changes.
final class NuvioTVUITests: XCTestCase {

    let remote = XCUIRemote.shared

    override func setUpWithError() throws {
        continueAfterFailure = true
    }

    // MARK: - Helpers

    private func shot(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    private func pause(_ seconds: TimeInterval) {
        Thread.sleep(forTimeInterval: seconds)
    }

    private func press(_ button: XCUIRemote.Button, times: Int = 1, gap: TimeInterval = 0.8) {
        for _ in 0..<times {
            remote.press(button)
            pause(gap)
        }
    }

    // MARK: - Verified presses (ui-legs, 2026-10-22)
    //
    // Every Select / Play-Pause in this class follows a focus read of the element it is meant for,
    // in the same route, right before the press (the blind-route audit: a blind Select on this
    // fixture once created real profiles). These press only when `isTarget()` holds on that read;
    // otherwise they attach a screenshot and the focused labels and do NOT press. The throwing form
    // fails the leg (a thrown error), or skips it when nothing on screen reports focus at all (the
    // runtime cannot verify); the Bool form records a failure and leaves the rest to the caller.

    private struct UnverifiedFocus: Error, CustomStringConvertible {
        let description: String
    }

    private func buttonName(_ button: XCUIRemote.Button) -> String {
        button == .playPause ? "Play/Pause" : (button == .select ? "Select" : "the button")
    }

    /// Labels (or `<identifier>`) of every element reporting focus, from one snapshot.
    private func focusedLabelList(_ app: XCUIApplication) -> [String] {
        focusedNodes(app).map { $0.label.isEmpty ? "<\($0.identifier)>" : $0.label }
    }

    private func pressVerified(_ app: XCUIApplication, _ what: String, button: XCUIRemote.Button = .select,
                               holdFor: TimeInterval? = nil, when isTarget: () -> Bool) throws {
        if isTarget() {
            if let holdFor { remote.press(button, forDuration: holdFor) } else { remote.press(button) }
            return
        }
        let focused = focusedLabelList(app)
        shot(app, "unverified_\(what)")
        if focused.isEmpty {
            throw XCTSkip("\(what): no element reports focus on this runtime — not pressing \(buttonName(button)) blind")
        }
        throw UnverifiedFocus(description: "\(what): focus is not on the intended element (focused: \(focused)) — not pressing \(buttonName(button))")
    }

    @discardableResult
    private func pressIfVerified(_ app: XCUIApplication, _ what: String, button: XCUIRemote.Button = .select,
                                 when isTarget: () -> Bool) -> Bool {
        if isTarget() {
            remote.press(button)
            return true
        }
        shot(app, "unverified_\(what)")
        XCTFail("\(what): focus is not on the intended element (focused: \(focusedLabelList(app))) — not pressing \(buttonName(button))")
        return false
    }

    /// The `settings_category_<raw>` of the focused Settings ROOT row, language-independent: the
    /// identifier on the deepest focused element or inside its subtree (a List row's focus sits on
    /// its Cell, which carries the localized label but not the identifier — first full run, test05).
    private func focusedRootCategoryRaw(_ app: XCUIApplication) -> String? {
        guard let root = try? app.snapshot() else { return nil }
        var focused: [XCUIElementSnapshot] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus { focused.append(node) }
            node.children.forEach(walk)
        }
        walk(root)
        func search(_ node: XCUIElementSnapshot) -> String? {
            if node.identifier.hasPrefix("settings_category_") { return String(node.identifier.dropFirst("settings_category_".count)) }
            for child in node.children { if let hit = search(child) { return hit } }
            return nil
        }
        return focused.last.flatMap(search)
    }

    /// The deepest focused element's label when focus sits on a content card in a Home row: not a
    /// tab-bar button and not the hero's CTA ("Go to …", "Open Folder"). nil otherwise.
    private func focusedHomeCardLabel(_ app: XCUIApplication) -> String? {
        let tabs: Set<String> = ["Home", "Search", "Discover", "Library", "Add-ons", "Settings", "Profile"]
        guard let label = focusedNodes(app).map(\.label).last(where: { !$0.isEmpty }) else { return nil }
        if tabs.contains(label) || label.hasPrefix("Go to") || label.hasPrefix("Open Folder") { return nil }
        return label
    }

    /// The deepest focused element's label when it sits inside a Search RESULT container
    /// (`search.topResult` or a `search.group.*` row), from one snapshot; nil elsewhere (keyboard,
    /// suggestion chips, People).
    private func focusedSearchResultLabel(_ app: XCUIApplication) -> String? {
        guard let root = try? app.snapshot() else { return nil }
        var hits: [(container: String?, label: String)] = []
        func walk(_ node: XCUIElementSnapshot, _ container: String?) {
            let id = node.identifier
            let isContainer = id == "search.topResult" || id == "search.people" || id == "search.suggestions"
                || id.hasPrefix("search.group.")
            let here = isContainer ? id : container
            if node.hasFocus { hits.append((here, node.label)) }
            node.children.forEach { walk($0, here) }
        }
        walk(root, nil)
        guard let hit = hits.last(where: { !$0.label.isEmpty }) ?? hits.last,
              let container = hit.container,
              container == "search.topResult" || container.hasPrefix("search.group.") else { return nil }
        return hit.label
    }

    /// Launch and pass the profile gate (profile "Chris", no PIN, first in the row and focused by
    /// default). Lands on Home.
    ///
    /// 2026-07-28: a cold `launch()` from XCTest reproducibly sits on **AuthView** — the Supabase
    /// session restore doesn't complete for it (a plain `xcrun simctl launch` of the same build
    /// reaches the profile picker in ~20s). So when the app is already running in the foreground
    /// and no launch arguments are needed, `activate()` it instead: pre-warm the sim with
    /// `xcrun simctl launch <udid> com.nuvio.media.NuvioTV` before the run and the suite attaches to
    /// that signed-in instance. (In-suite relaunches of a warm app reach the picker fine — test05/
    /// 06/08 prove it every run — so the fall-through below is safe mid-suite.)
    ///
    /// 2026-08-02 — the suite-order failure class (test04/09/11/19 failed in-suite, passed
    /// isolated): the old recovery dance here blindly pressed Menu 4×. When the previous test
    /// ended at a ROOT tab surface (top of Home is how test03/08/10/18 all end), the first Menu
    /// press exited to the springboard, and `activate()` from there intermittently re-fronts the
    /// app into a black-screen state: XCUIScreen captures pure black, the AX tree stays queryable,
    /// and D-pad presses go blind (the failed run's screen recordings show the tab-walk presses
    /// driving springboard app icons). Two rules keep the path order-independent now:
    ///  - only press Menu while the root tab bar ("Home") is not visibly on screen — pushed
    ///    screens (immersive DetailView, covers) remove it and deep scroll moves it off screen,
    ///    and a Menu press with the bar visible is exactly the press that escapes;
    ///  - never `activate()` out of a springboard escape or a backgrounded app — fall through to
    ///    a full relaunch instead, the only reliable recovery.
    /// `forceFreshLaunch` forces that same relaunch unconditionally, for tests that must not
    /// inherit any prior UI state (settings-pane scroll/focus, pushed screens) from suite order.
    ///
    /// Home Stage & Strip (W3, 2026-10-05): Stage is the app's default Home now, and every leg in
    /// this class was written against Classic (the hero, the pinned rows, `debug_hero`,
    /// `debug_pinned`, the Down-count walks). So the helper pins Classic through the argument
    /// domain (`-home_layout classic`) unless a leg asks for another layout: `"stage"` for the
    /// Stage legs, `nil` for a leg that flips the Home Layout picker itself (the argument domain
    /// would shadow the picker's write, P2 §3.1). Only an argument-less Classic launch may reuse a
    /// running instance, and only one that is Tabs-mode Classic: an instance another class left in
    /// Rail mode (`rail_state` mounted) or on Stage Home (`debug_stage` mounted) is relaunched
    /// rather than reused. That also retires FEAT-30's sidebar recovery branch: Rail mode is only
    /// ever a launch argument, so its instances are never reused here.
    @discardableResult
    private func launchToHome(extraArguments: [String] = [], forceFreshLaunch: Bool = false,
                              homeLayout: String? = "classic") -> XCUIApplication {
        let app = XCUIApplication()
        if let homeLayout { app.launchArguments += ["-home_layout", homeLayout] }
        app.launchArguments += extraArguments
        if extraArguments.isEmpty && !forceFreshLaunch && homeLayout == "classic" && app.state == .runningForeground,
           reuseRunningClassicInstance(app) {
            return app
        }
        app.launch()
        // Session restore + profile fetch can take well past 15s on a cold sim launch; a short wait
        // silently dropped the suite onto the sign-in screen and every screenshot was of AuthView.
        let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
        XCTAssertTrue(chris.waitForExistence(timeout: 90), "profile picker never appeared — is the sim session still signed in?")
        if chris.exists {
            // ui-legs: the shared verified step (Select only once "Chris" reads focused).
            DetailEntryRoute.selectChrisTile(self, app, timeout: 5)
        }
        pause(10) // Home catalog fan-out
        return app
    }

    /// The reuse half of `launchToHome` (see its header): activates the running instance and brings
    /// it back to the top of Classic Home. Returns false when the caller must relaunch instead: the
    /// instance runs the navigation rail or Stage Home (another class's launch arguments), or a
    /// recovery Menu press escaped to the springboard.
    private func reuseRunningClassicInstance(_ app: XCUIApplication) -> Bool {
        app.activate()
        pause(2)
        // Rail mode has no system tab bar for the Menu recovery below to stop on, and Menu inside a
        // Menu-opened rail suspends the app (P4 R4): never recover through it, relaunch.
        if railMode(app) { return false }
        let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
        if chris.waitForExistence(timeout: 8) {
            guard DetailEntryRoute.selectChrisTile(self, app, timeout: 5) == true else { return false }
            pause(10)
            return !stageHomeMounted(app)
        }
        // Already past the profile gate, somewhere inside the app (a prior test's end state —
        // e.g. test01 deliberately ends on a pushed DetailView). Pop pushed screens with Menu
        // ONLY while the root tab bar is off screen (see the header comment), then reselect
        // the Home tab so every test starts from the same top-of-Home state a fresh launch
        // gives. `.exists` alone is NOT the right stop signal: the failed run's hierarchy
        // dumps show the bar's buttons stay in the tree when scrolled off screen (frame.minY
        // -604…-1510) and sit at ~+62 when actually visible — and only the visible-bar state
        // is the one where a Menu press escapes to the springboard (off-screen-deep Menu is
        // the BUG-27 jump-to-top interception, and pushed covers remove the bar entirely).
        let homeTab = app.buttons["Home"]
        for _ in 0..<4 {
            if homeTab.exists, homeTab.frame.minY > 0 { break }
            remote.press(.menu)
            pause(1.2)
            // Springboard escape: relaunch, never `activate()` out of it.
            if app.state != .runningForeground { return false }
        }
        press(.up, times: 8, gap: 0.5)
        if !moveFocus(.left, until: homeTab, max: 8) {
            _ = moveFocus(.right, until: homeTab, max: 8)
        }
        // ui-legs: never Select an unverified tab — relaunch instead.
        guard homeTab.exists, homeTab.hasFocus else { return false }
        remote.press(.select)
        pause(3)
        // A Stage Home is not what an argument-less leg in this class was written against.
        if stageHomeMounted(app) { return false }
        press(.down, times: 1)
        pause(1)
        return true
    }

    /// Stage Home (Home Stage & Strip) is on screen: its DEBUG `debug_stage` readout is mounted.
    private func stageHomeMounted(_ app: XCUIApplication) -> Bool {
        app.descendants(matching: .any)["debug_stage"].firstMatch.exists
    }

    // MARK: - Navigation rail (H9, FEAT-45; replaced FEAT-30's sidebar)
    //
    // `-sidebar_style rail` (or FEAT-30's stored "sidebar", read as Rail) swaps the system tab bar
    // for the floating pill rail (`DesignSystem/NavigationRail.swift`). Its always-mounted DEBUG
    // probe, `rail_state armed= expanded= focused= reason= gated= vis= shown= tab= route= inset=
    // gmode=`, is the harness's view of it: `focused` is the rail's own `@FocusState` (-1 = none),
    // readable on every runtime. The items are `rail_item_<Title>`: plain labels at rest, Buttons
    // only while armed. The rail opens on a Left the focus engine cannot place from a tab's
    // leftmost item, on Menu at a tab root, and when focus lands on the hidden tab bar (S1). The
    // helpers here open it by Left only: Menu inside a Menu-opened rail suspends the app (P4 R4),
    // and Menu down a page pages or pops before it ever reaches the rail.

    /// The rail's items in `TabView` selection order (`RailItem`), which is also its `focused=` id.
    private static let railItemTitles = ["Home", "Search", "Library", "Add-ons", "Settings", "Profile", "Discover"]

    /// The rail's items TOP TO BOTTOM by `focused=` id. Search & Discover (A6): with Discover as its
    /// own tab (the default placement) the Discover item (id 6) sits between Search and Library, so
    /// ids are no longer in visual order; read from whether `rail_item_Discover` is mounted.
    private func railVisualOrder(_ app: XCUIApplication) -> [Int] {
        app.descendants(matching: .any)["rail_item_Discover"].firstMatch.exists
            ? [0, 1, 6, 2, 3, 4, 5] : [0, 1, 2, 3, 4, 5]
    }

    /// Rail mode is on: `rail_state` is mounted in Rail mode only.
    private func railMode(_ app: XCUIApplication) -> Bool {
        app.descendants(matching: .any)["rail_state"].firstMatch.exists
    }

    private func railState(_ app: XCUIApplication) -> String {
        let probe = app.descendants(matching: .any)["rail_state"].firstMatch
        return probe.exists ? probe.label : ""
    }

    private func railToken(_ app: XCUIApplication, _ key: String) -> String? {
        Self.probeToken(railState(app), key: key)
    }

    /// The rail's focused item id (`rail_state focused=`), -1 when no item holds focus.
    private func railFocusedItem(_ app: XCUIApplication) -> Int {
        Int(railToken(app, "focused") ?? "") ?? -1
    }

    /// Opens the rail by Left and returns whether it expanded: up to 15 Lefts, until `rail_state`
    /// reads `expanded=1`. A Left walk reaches the tab's leftmost item and the next Left arms the
    /// rail (`reason=left`). Classic's hero carousel takes a Left for itself (it pages; the Classic
    /// route vetoes the arm), and a long linear search keyboard can outlast the walk, so when the
    /// first walk does not open it the helper steps Down once (into the rows, or the results) and
    /// walks again. Never Menu.
    @discardableResult
    private func openRail(_ app: XCUIApplication) -> Bool {
        func expanded() -> Bool { railToken(app, "expanded") == "1" }
        if expanded() { return true }
        for attempt in 0..<2 {
            for _ in 0..<15 {
                remote.press(.left)
                pause(0.4)
                if expanded() { return true }
            }
            if attempt == 0 {
                remote.press(.down)
                pause(1.0)
            }
        }
        return expanded()
    }

    /// With the rail open, moves its focus to item `index` by the probe's `focused=` id.
    @discardableResult
    private func moveRailFocus(_ app: XCUIApplication, to index: Int) -> Bool {
        let order = railVisualOrder(app)
        for _ in 0..<10 {
            let focused = railFocusedItem(app)
            if focused == index { return true }
            if focused < 0 { pause(0.3); continue }
            let here = order.firstIndex(of: focused) ?? focused, there = order.firstIndex(of: index) ?? index
            remote.press(here < there ? .down : .up)
            pause(0.5)
        }
        return railFocusedItem(app) == index
    }

    /// Press `direction` until `element` has focus (or the budget runs out).
    @discardableResult
    /// Whether `element` holds focus, by frame when its own `hasFocus` never reports. On tvOS 26.5
    /// a `Menu`'s focusable node is not the element that carries its identifier or label: an open
    /// menu's options are labelled `Other` elements inside unlabelled `Cell`s, and the Cell is what
    /// reports focus (W3 re-run tree dump); the folder Edit menu's focused node is an unlabelled
    /// `Other` over its button. Same centre (±12 pt vertically, ±40 pt horizontally) counts.
    private func hasFocusByFrame(_ app: XCUIApplication, _ element: XCUIElement) -> Bool {
        guard element.exists else { return false }
        if element.hasFocus { return true }
        let focused = app.descendants(matching: .any).matching(NSPredicate(format: "hasFocus == true")).firstMatch
        guard focused.exists else { return false }
        let a = focused.frame, b = element.frame
        return abs(a.midY - b.midY) < 12 && abs(a.midX - b.midX) < 40
    }

    private func moveFocus(_ app: XCUIApplication, _ direction: XCUIRemote.Button, untilFrameOf element: XCUIElement, max: Int = 12) -> Bool {
        for _ in 0..<max {
            if hasFocusByFrame(app, element) { return true }
            remote.press(direction)
            pause(0.7)
        }
        return hasFocusByFrame(app, element)
    }

    private func moveFocus(_ direction: XCUIRemote.Button, until element: XCUIElement, max: Int = 12) -> Bool {
        for _ in 0..<max {
            if element.exists && element.hasFocus { return true }
            remote.press(direction)
            pause(0.7)
        }
        return element.exists && element.hasFocus
    }

    /// From Home content, walk up to the tab bar, right to the wanted tab, and enter it.
    ///
    /// H9 (FEAT-45, replaced FEAT-30's sidebar): in Rail mode the system tab bar this function has
    /// always driven does not exist. Detected by the rail's own `rail_state` probe, not by reading
    /// the `UserDefaults` key (the harness has no access to the sim's defaults from inside the test
    /// process), so tabs-mode callers see byte-identical behaviour below — the rail branch is an
    /// `if`, not a change to the tab-bar walk. The rail branch opens the rail by Left (never by
    /// Menu, see `openRail`), moves to `rail_item_<title>` by the probe's `focused=` id, selects
    /// it, and waits out the hand-off ladder (2.5 s on Search, whose keyboard arrives late).
    /// Selecting an item hands focus to the tab's content, so no post-select Down is needed.
    private func openTab(_ app: XCUIApplication, named title: String) {
        let tabNames = ["Home", "Search", "Discover", "Library", "Add-ons", "Settings", "Profile"]
        if railMode(app) {
            guard let index = Self.railItemTitles.firstIndex(of: title) else {
                XCTFail("openTab: '\(title)' is not a rail item (the rail branch takes the English tab titles)")
                return
            }
            guard openRail(app) else {
                XCTFail("openTab(\(title)): the navigation rail never opened from a Left walk — \(railState(app))")
                return
            }
            guard moveRailFocus(app, to: index) else {
                // Never Select blind: with the rail's focus unknown it could pick another tab, and
                // with the rail closed it would press a content item.
                XCTFail("openTab(\(title)): could not move the rail's focus to item \(index) — \(railState(app))")
                return
            }
            remote.press(.select)
            pause(2.5)
            return
        }

        // Climb until a tab-bar button reports focus (tabs DO report focus, test13) — a fixed
        // Up×8 could not leave a long Settings pane (beta.13 wave 2 finding: test27/29 ended in
        // the sidebar), while Up past the tab bar is a no-op, so overshooting is harmless.
        for _ in 0..<40 {
            if tabNames.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) { break }
            remote.press(.up)
            pause(0.35)
        }
        press(.up, times: 1, gap: 0.5)
        let tab = app.buttons[title]
        if !moveFocus(.right, until: tab, max: 6) {
            _ = moveFocus(.left, until: tab, max: 8)
        }
        guard pressIfVerified(app, "openTab_\(title)", when: { tab.exists && tab.hasFocus }) else { return }
        pause(2)
        press(.down, times: 1)
    }

    // MARK: - Settings root navigation (detail-settings-revamp W3-C, FEAT-50)
    //
    // Settings is a `NavigationStack`: a root `List` of ten categories (`settings_root_list`, each
    // row `settings_category_<raw>`) and one pushed pane per category (`settings_pane_<raw>`).
    // Select on a root row pushes the pane and focus lands on the pane's FIRST focusable row; Menu
    // inside a pane pops back to the root with focus on the category just left. There is no
    // sidebar and no Right-into-the-pane step any more. Duplicated per file (house rule: every UI
    // test file owns its helpers).

    /// The fixed root order, mirroring `SettingsCategory.allCases` (SettingsView.swift).
    private static let settingsRootOrder: [(title: String, raw: String)] = [
        ("Account & Profiles", "accountProfiles"), ("Services", "services"), ("Appearance", "appearance"),
        ("Home Screen", "homeScreen"), ("Detail Page", "detailPage"), ("Player", "player"),
        ("Sources", "sources"), ("Subtitles & Audio", "subtitlesAudio"), ("About", "about"),
        ("Developer", "developer"),
    ]

    /// Whether the Settings ROOT list is on screen (a pushed pane removes it from the tree).
    private func settingsRootPresent(_ app: XCUIApplication) -> Bool {
        app.descendants(matching: .any)["settings_root_list"].exists
            || app.descendants(matching: .any)
                .matching(NSPredicate(format: "identifier BEGINSWITH 'settings_category_'"))
                .firstMatch.exists
    }

    /// Whether a pushed Settings pane is on screen.
    private func settingsPanePresent(_ app: XCUIApplication) -> Bool {
        app.descendants(matching: .any)["settings_pane_title"].exists
            || app.descendants(matching: .any)
                .matching(NSPredicate(format: "identifier BEGINSWITH 'settings_pane_'"))
                .firstMatch.exists
    }

    /// Identifier + label of every element that reports focus, from ONE snapshot (a List row's
    /// focus can sit on its wrapping Cell or on the inner Button; reading both in one pass avoids
    /// the per-element `hasFocus` sweep).
    private func focusedNodes(_ app: XCUIApplication) -> [(identifier: String, label: String)] {
        guard let root = try? app.snapshot() else { return [] }
        var out: [(identifier: String, label: String)] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus { out.append((node.identifier, node.label)) }
            node.children.forEach(walk)
        }
        walk(root)
        return out
    }

    /// The title of the focused Settings ROOT row, or nil. Detected by the row's identifier
    /// (`settings_category_<raw>`) or by a focused element whose label begins with a category
    /// title (corrections F9).
    private func focusedSettingsRootTitle(_ app: XCUIApplication) -> String? {
        let nodes = focusedNodes(app)
        for node in nodes where node.identifier.hasPrefix("settings_category_") {
            let raw = String(node.identifier.dropFirst("settings_category_".count))
            if let entry = Self.settingsRootOrder.first(where: { $0.raw == raw }) { return entry.title }
        }
        for node in nodes {
            if let entry = Self.settingsRootOrder.first(where: { node.label.hasPrefix($0.title) }) { return entry.title }
        }
        return nil
    }

    /// Opens the Settings tab and makes sure the ROOT list is showing: pops any pane the persisted
    /// path left open (Menu only while a pane is up and the root is absent — Menu AT the root
    /// reveals the sidebar or leaves the app). Returns whether the root is on screen.
    @discardableResult
    private func enterSettingsRoot(_ app: XCUIApplication) -> Bool {
        openTab(app, named: "Settings")
        pause(0.8)
        for _ in 0..<3 where !settingsRootPresent(app) && settingsPanePresent(app) {
            remote.press(.menu)
            pause(1.2)
        }
        return settingsRootPresent(app)
    }

    /// With the root showing, puts focus on the root row `title` WITHOUT pushing it.
    ///
    /// Arrival is detected by identifier / focused label; when detection never fires the walk falls
    /// back to the fixed root order: Down ×12 parks on the LAST row (Down from the last row does
    /// nothing), then Up by the distance. (Up ×12 to the tab bar then Down is NOT deterministic:
    /// Down from the tab bar lands on the root's preferred row, which is the last category opened,
    /// not the first.) Returns whether arrival was DETECTED (false after a blind fallback).
    @discardableResult
    private func focusSettingsRootRow(_ app: XCUIApplication, named title: String) -> Bool {
        guard let index = Self.settingsRootOrder.firstIndex(where: { $0.title == title }) else {
            XCTFail("focusSettingsRootRow: unknown category '\(title)'")
            return false
        }
        if focusedSettingsRootTitle(app) == title { return true }
        for _ in 0..<10 {
            remote.press(.down)
            pause(0.6)
            if focusedSettingsRootTitle(app) == title { return true }
        }
        for _ in 0..<10 {
            remote.press(.up)
            pause(0.6)
            if focusedSettingsRootTitle(app) == title { return true }
        }
        press(.down, times: 12, gap: 0.4)
        press(.up, times: Self.settingsRootOrder.count - 1 - index, gap: 0.6)
        pause(0.6)
        return focusedSettingsRootTitle(app) == title
    }

    /// Opens Settings, returns to the root, focuses the category `title` and pushes it. Returns
    /// whether `settings_pane_<raw>` appeared.
    @discardableResult
    private func openSettingsCategory(_ app: XCUIApplication, named title: String) -> Bool {
        guard let entry = Self.settingsRootOrder.first(where: { $0.title == title }) else {
            XCTFail("openSettingsCategory: unknown category '\(title)'")
            return false
        }
        guard enterSettingsRoot(app) else {
            XCTFail("openSettingsCategory(\(title)): the Settings root list never appeared")
            return false
        }
        focusSettingsRootRow(app, named: title)
        guard pressIfVerified(app, "openSettingsCategory_\(entry.raw)", when: { focusedSettingsRootTitle(app) == title }) else {
            return false
        }
        pause(1.5)
        return app.descendants(matching: .any)["settings_pane_\(entry.raw)"].waitForExistence(timeout: 4)
    }

    /// Settings › Developer (the probe readouts moved here from About in the revamp).
    @discardableResult
    private func openDeveloper(_ app: XCUIApplication) -> Bool {
        openSettingsCategory(app, named: "Developer")
    }

    /// Types `text` on the tvOS system keyboard by walking to each letter key in turn and
    /// selecting it. Best-effort: this harness has no verified key-to-key adjacency map for the
    /// keyboard grid, so a character the walk can't reach just stops the whole attempt rather than
    /// guessing blind arrow-press counts. Returns whether every character was found and selected.
    ///
    /// The entry field is Search's system search field (`app.searchFields`, S1 W1: an inline
    /// keyboard is always on screen there, focus is already in it after `openTab`, and Select
    /// types a key — so callers must NOT press Select to "open" it) when one exists, else the
    /// first plain text field (the Settings server-URL field, which still opens a full-screen
    /// keyboard).
    @discardableResult
    private func typeOnKeyboard(_ app: XCUIApplication, _ text: String) -> Bool {
        // tvOS 27's full-screen keyboard exposes `app.keys` elements but their `hasFocus` never
        // reads true (verified on the 27.0 sim: the walk finds "b" 80+ times and can never focus
        // it), so the key-walk below is 26.5-only. Hardware keyboard synthesis types into the
        // focused keyboard on both runtimes — proved by the manual BUG-47 repro — so try that
        // first and validate it landed by watching the entry field's value; only fall back to
        // walking keys when synthesis provably changed nothing.
        let entryField = app.searchFields.firstMatch.exists ? app.searchFields.firstMatch : app.textFields.firstMatch
        if app.searchFields.firstMatch.exists { focusSearchKeyboard(app) }
        let before = (entryField.exists ? entryField.value as? String : nil) ?? ""
        app.typeText(text)
        pause(0.8)
        let after = (entryField.exists ? entryField.value as? String : nil) ?? ""
        if after != before && !after.isEmpty { return true }
        for character in text {
            let key = app.keys[String(character)]
            guard key.waitForExistence(timeout: 3) else { return false }
            if !key.hasFocus {
                let reached = moveFocus(.right, until: key, max: 12)
                    || moveFocus(.down, until: key, max: 6)
                    || moveFocus(.left, until: key, max: 12)
                    || moveFocus(.up, until: key, max: 6)
                guard reached else { return false }
            }
            guard key.hasFocus else { return false }
            remote.press(.select)
            pause(0.25)
        }
        return true
    }

    /// Whether a key of the inline search keyboard holds focus, from ONE snapshot of the keyboard
    /// (reliable on the 26.5 runtime FA87 runs; keys never report focus on 27.0).
    private func searchKeyboardHasFocus(_ app: XCUIApplication) -> Bool {
        let keyboard = app.keyboards.firstMatch
        guard keyboard.exists, let root = try? keyboard.snapshot() else { return false }
        func walk(_ node: XCUIElementSnapshot) -> Bool {
            node.hasFocus || node.children.contains(where: walk)
        }
        return walk(root)
    }

    /// Puts focus on the inline search keyboard before typing. `openTab`'s closing Down can run
    /// before the keyboard exists on a first open (1–2 s on FA87), and then focus lands on the
    /// first content below instead (S1 W4 run: a Recent Searches chip). Waits for the keyboard,
    /// then steps Down from the tab bar or Up/Left from content until a key holds focus.
    /// 26.5-only beyond the wait: on the 27.0 runtime keys never report focus, so there it only
    /// waits for the keyboard and returns true (stepping would walk Up into the tab bar).
    @discardableResult
    private func focusSearchKeyboard(_ app: XCUIApplication) -> Bool {
        guard app.keyboards.firstMatch.waitForExistence(timeout: 6) else { return false }
        if ProcessInfo.processInfo.operatingSystemVersion.majorVersion >= 27 { pause(1); return true }
        let tabNames = ["Home", "Search", "Discover", "Library", "Add-ons", "Settings", "Profile"]
        for _ in 0..<4 {
            if searchKeyboardHasFocus(app) { return true }
            // Armed rail items carry the same LABELS as the tab bar's buttons, so
            // `app.buttons["Search"]` matches them too: check the rail first, by its own probe
            // (Right leaves the rail for Search's content, S1 W2 carried into the rail).
            let inRail = railMode(app) && railFocusedItem(app) >= 0
            let onTabBar = tabNames.contains { app.buttons[$0].exists && app.buttons[$0].hasFocus }
            if inRail {
                remote.press(.right)
            } else if onTabBar {
                remote.press(.down)
            } else {
                remote.press(searchKeyboardIsGrid(app) ? .left : .up)
            }
            pause(0.7)
        }
        return searchKeyboardHasFocus(app)
    }

    /// The search field's text without the system's decorations: an empty field reports the
    /// prompt, and the value can carry a ", Press ￼ to change keyboards" hint (S1 W4 run).
    private func searchFieldText(_ app: XCUIApplication) -> String {
        var value = (app.searchFields.firstMatch.value as? String) ?? ""
        if let hint = value.range(of: ", Press ") { value = String(value[..<hint.lowerBound]) }
        return value == "Search movies & shows" ? "" : value
    }

    /// Whether Search's inline keyboard is the GRID layout (a 6-column block on the left, results
    /// to its RIGHT) rather than the LINEAR one FA87 uses (one row of keys across the top, results
    /// below). Measured by the keyboard's frame: linear ≈ (80, 261, 1760, 66), grid is under 900
    /// wide. S1 W1.
    private func searchKeyboardIsGrid(_ app: XCUIApplication) -> Bool {
        app.keyboards.firstMatch.exists && app.keyboards.firstMatch.frame.width < 900
    }

    /// Moves focus from Search's inline keyboard into the first results row: one Down on the
    /// linear keyboard, Right×7 across the grid keyboard's six columns. S1 W1. Search & Discover
    /// (B3 d): the suggestion chips (`search.suggestions`) sit between the keyboard and the
    /// results, so one more Down steps past them when they are on screen.
    private func enterSearchResults(_ app: XCUIApplication) {
        if searchKeyboardIsGrid(app) { press(.right, times: 7, gap: 0.5) } else { press(.down, times: 1) }
        if searchSuggestionsShown(app) { press(.down, times: 1) }
        pause(1)
    }

    /// The inverse of `enterSearchResults`: first results row back to the inline keyboard (Up on
    /// the linear keyboard, Left×7 on the grid one), one more Up across the suggestion chips.
    private func returnToSearchKeyboard(_ app: XCUIApplication) {
        if searchSuggestionsShown(app) { press(.up, times: 1) }
        if searchKeyboardIsGrid(app) { press(.left, times: 7, gap: 0.5) } else { press(.up, times: 1) }
        pause(1)
    }

    /// The suggestion chip row (B3 d) is on screen.
    private func searchSuggestionsShown(_ app: XCUIApplication) -> Bool {
        app.descendants(matching: .any)["search.suggestions"].firstMatch.exists
    }

    /// Whichever button currently holds focus, or nil if none does. `hasFocus` isn't a reliable
    /// NSPredicate key on `XCUIElementQuery`, so this walks the snapshot instead — fine here since
    /// a "See All" grid's visible button count is small.
    /// One consistent read of every button frame on screen. `allElementsBoundByIndex` elements
    /// re-resolve BY INDEX on every `.frame` read, and a row whose lazy tree re-shuffles
    /// mid-poll (the poster morph remounting tiles) makes that throw "No matches found for
    /// Element at index N" (sim run 4, 2026-08-21). A single `snapshot()` walk has no such race.
    private func buttonFrames(_ app: XCUIApplication) -> [CGRect] {
        buttonSnapshots(app).map(\.frame)
    }

    /// Every button's frame + focus flag from ONE `snapshot()` — the focused card and its row
    /// neighbours read in the same instant, with none of `focusedButton`'s slow `hasFocus`
    /// sweep in between (sim run 5, 2026-08-21: sweep + press gap straddled the 1s dwell, so
    /// the "resting" baseline was already mid-morph).
    private func buttonSnapshots(_ app: XCUIApplication) -> [(frame: CGRect, hasFocus: Bool)] {
        guard let root = try? app.snapshot() else { return [] }
        var out: [(frame: CGRect, hasFocus: Bool)] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.elementType == .button { out.append((node.frame, node.hasFocus)) }
            node.children.forEach(walk)
        }
        walk(root)
        return out
    }

    private func focusedButton(_ app: XCUIApplication) -> XCUIElement? {
        // beta.15 §C5: two stacked findings from an `app.debugDescription` investigation (not
        // guessed) explain why Settings row focus detection needed broadening here:
        // (1) every native-List row — toggle, picker, disclosure, whatever — is wrapped in a
        // `Cell`, and the "Focused" accessibility trait lives on THAT Cell, not on the inner
        // control this harness queries by label (`app.buttons[name]`.hasFocus stays false
        // forever for a focused row; the wrapping Cell's `hasFocus` is what actually flips).
        // (2) independent of (1), a real `Toggle`'s OWN resolved element type is ambiguous on
        // this SDK/runtime — an XCTest "Automation type mismatch" diagnostic showed the SAME
        // toggle node computed as legacy `XCUIElementTypeSwitch` from one code path and modern
        // `XCUIElementTypeToggle` (attribute value 41) from another, so neither type-scoped
        // query alone reliably finds it either. Union all four element kinds so a focus walk
        // landed on ANY Settings row (or a Home/Detail button, unaffected by either finding) is
        // found here.
        if let cell = app.cells.allElementsBoundByIndex.first(where: { $0.hasFocus }) {
            return cell
        }
        if let button = app.buttons.allElementsBoundByIndex.first(where: { $0.hasFocus }) {
            return button
        }
        if let toggle = app.toggles.allElementsBoundByIndex.first(where: { $0.hasFocus }) {
            return toggle
        }
        return app.switches.allElementsBoundByIndex.first { $0.hasFocus }
    }

    // MARK: - UX-2: trailers in thumbnails

    // Also doubles as the poster-location regression test for `trailer_playback_location`
    // (default "poster") — test37TrailerLocationHero's leg 2 re-covers this same morph under the
    // explicit argument, but this test is the one that has always run it at the default.
    func test01InlineTrailerDwell() throws {
        // Trailers on Focus is opt-in (default OFF since 05dd8ecd) — force it via the argument
        // domain so this test never depends on the sim's stored settings.
        // beta.19-rc1 verdict (M3/M4): the dwell is now a rest gate (Automatic = rows stopped + 1 s).
        // `-trailer_start_delay 1` pins the legacy "about 1 s from focus" cadence this walk's
        // screenshot timings were written against (a fixed N counts from focus, never before rest).
        let app = launchToHome(extraArguments: ["-inline_trailers_enabled", "YES", "-trailer_start_delay", "1"])
        shot(app, "01a_home")

        // Hero → Continue Watching → Streaming → first *movies* catalog row (portrait cards, the
        // row where the portrait ⇄ landscape morph is visible at all).
        press(.down, times: 4)
        shot(app, "01b_row_focused") // baseline: all portrait, evenly spaced

        // The morph fires at the 1s dwell and runs ~0.35s. Sample tightly through it so the
        // exported PNGs show the focused card mid-widen AND the trailing posters sliding right
        // rather than being overlapped.
        pause(0.9)
        shot(app, "01c_morph_t0_90")
        pause(0.25)
        shot(app, "01d_morph_t1_15")
        pause(0.25)
        shot(app, "01e_morph_t1_40")
        pause(0.6)
        shot(app, "01f_morph_settled_landscape") // landscape tile, neighbours pushed right

        // Resolution + playback (or, when nothing resolves, the new collapse-back-to-portrait).
        pause(5)
        shot(app, "01g_after_resolve")
        pause(3)
        shot(app, "01h_playing_or_collapsed") // diff vs 01g ⇒ video actually renders

        // Mute toggle while playing: the glyph in the tile's bottom-trailing corner must flip
        // between speaker.slash.fill and speaker.wave.2.fill. (Audio itself is device-only.)
        // ui-legs: Play/Pause and the closing Select go only to the Home card this walk dwelt on,
        // read here (a tab, the hero CTA or an unreadable focus gets no press).
        // The card's composed label carries a live trailer readout ("debug_trailerTile … stage=…,
        // <title>"), so the card is matched by its title, the part after the last ", ".
        func cardTitle(_ label: String?) -> String? { label?.components(separatedBy: ", ").last }
        let dwellCard = cardTitle(focusedHomeCardLabel(app))
        NSLog("[test01] dwell card: \(dwellCard ?? "none")")
        try pressVerified(app, "01_mute_on_card", button: .playPause, when: { dwellCard != nil })
        pause(2)
        shot(app, "01i_after_playpause")

        // Focus must survive the resize: Right has to move to the next card, and the row has to
        // collapse the card we left back to portrait.
        remote.press(.right)
        pause(0.3)
        shot(app, "01j_collapse_immediate")
        pause(1)
        shot(app, "01k_collapsed_portrait") // previous card portrait again, spacing restored

        // Rapid scrub must not expand anything mid-flight.
        press(.right, times: 4, gap: 0.25)
        shot(app, "01l_scrub_immediate")
        pause(7)
        shot(app, "01m_scrub_settled_expanded")

        // Back to the first card: cache hit should re-expand fast.
        press(.left, times: 5, gap: 0.25)
        pause(3.5)
        shot(app, "01n_refocus_cache_hit")

        // Select → Detail: inline player must tear down, Detail loads (⇒ focus was never lost).
        try pressVerified(app, "01_card_to_detail", when: { dwellCard != nil && cardTitle(focusedHomeCardLabel(app)) == dwellCard })
        pause(4)
        shot(app, "01o_detail_from_card")
        XCTAssertTrue(app.state == .runningForeground, "app should survive card → detail push")
    }

    // MARK: - UX-3: detail auto-play + poster layer

    func test02DetailAutoPlayAndPoster() throws {
        let app = launchToHome()
        // ui-legs (2026-10-22): the blind "Down ×4, Select" into a catalog row's Detail now goes
        // through the shared, focus-verified Search route (`DetailEntryRoute`); on the fixture's
        // current Home that walk could land on a Continue Watching card (the player) or a folder.
        shot(app, "02x_row_before_select")
        guard DetailEntryRoute(test: self, app: app).openDetail() else { return }
        shot(app, "02a_detail_early_poster_layer") // before trailer resolves: poster right
        pause(3)
        shot(app, "02b_detail_trailer_bg")         // bg trailer active ⇒ poster hidden
        // The auto-play fires ~4s after the trailer URL resolves and the hint fades ~4s after
        // presentation — sample every 2s so at least one frame catches the hint on screen.
        for i in 1...4 {
            pause(2)
            shot(app, "02c\(i)_autoplay_window")
        }
        pause(3)
        shot(app, "02d_autoplay_hint_faded")
        remote.press(.menu)
        pause(2.5)
        shot(app, "02e_after_trailer_dismiss")     // focus restoration check
        remote.press(.menu)
        pause(2)
        shot(app, "02f_back_on_home")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - UX-3: tab bar hiding

    func test03TabBarHiding() throws {
        let app = launchToHome()
        shot(app, "03a_home_bar_visible")
        press(.down, times: 6)
        pause(1.5)
        shot(app, "03b_scrolled_bar_hidden")
        press(.up, times: 8)
        pause(1.5)
        shot(app, "03c_scrolled_back_bar_visible")

        // Detail page is immersive: bar hidden while pushed, back on pop. ui-legs: into Detail by
        // the verified Search route, not a blind "Down ×3, Select".
        guard DetailEntryRoute(test: self, app: app).openDetail() else { return }
        shot(app, "03d_detail_bar_hidden")
        remote.press(.menu)
        pause(2)
        shot(app, "03e_popped_bar_visible")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - Settings: new rows + hero sources

    /// SCRATCH utility (not part of the suite contract): re-enables Show Hero through the real
    /// Settings UI so the change pushes to the signed-in account via profile settings sync —
    /// prefs injection cannot do this (sync pulls the account value back on every launch).
    /// Run explicitly via -only-testing when a repro session left the profile hero-off.
    func test00zRestoreShowHeroOn() throws {
        let app = launchToHome(forceFreshLaunch: true)
        // Revamp (FEAT-50): push the Home Screen pane from the Settings root. The push lands on
        // the pane's FIRST row. Home Stage & Strip: that is now "Home Layout" (the Layout
        // section), then "Upcoming Episodes", then Show Hero, which exists in Classic only (this
        // class launches Classic, see `launchToHome`) — so walk DOWN to Show Hero (Up as the
        // fallback), never selecting an unverified row: the attempt before this walk existed
        // selected whatever had focus and collaterally toggled Trailers on Focus OFF.
        XCTAssertTrue(openSettingsCategory(app, named: "Home Screen"), "Settings › Home Screen pane did not open")
        // The focused row: its wrapping Cell (composed "Title, …, On/Off" label) or the inner
        // control, via the union helper. A toggle's state is on `.value` for the control and at
        // the end of the Cell's composed label, so read both.
        func focusedLabel() -> String { focusedButton(app)?.label ?? "" }
        func focusedIsOff() -> Bool {
            guard let row = focusedButton(app) else { return false }
            return (row.value as? String) == "Off" || (row.value as? String) == "0" || row.label.hasSuffix(", Off") || row.label.hasSuffix("Off")
        }
        for _ in 0..<6 {
            if focusedLabel().contains("Show Hero") { break }
            press(.down, times: 1)
            pause(0.8)
        }
        for _ in 0..<6 {
            if focusedLabel().contains("Show Hero") { break }
            press(.up, times: 1)
            pause(0.8)
        }
        shot(app, "00z_before_toggle")
        XCTAssertTrue(focusedLabel().contains("Show Hero"),
                      "focus must be on the Show Hero row before toggling, got: \(focusedLabel())")
        if focusedLabel().contains("Show Hero"), focusedIsOff() {
            remote.press(.select)
            pause(2.0)
        }
        shot(app, "00z_after_toggle")
        XCTAssertTrue(app.staticTexts["Hero Sources"].waitForExistence(timeout: 6),
                      "Show Hero must be ON (Hero Sources group renders only then)")

        // Repair the collateral from the previous attempt: Trailers on Focus back ON. It sits a
        // few rows below Show Hero once the hero group is expanded (Nuvio-Style Hero, Hero
        // Sources), so walk to it by label instead of a fixed count.
        for _ in 0..<5 {
            if focusedLabel().contains("Trailers on Focus") { break }
            press(.down, times: 1)
            pause(0.8)
        }
        if focusedLabel().contains("Trailers on Focus"), focusedIsOff() {
            remote.press(.select)
            pause(1.5)
        }
        shot(app, "00z_trailers_restored")
        // Give the settings sync a moment to push the changes to the account.
        pause(5.0)
    }

    func test04SettingsRows() throws {
        // Fresh launch (2026-08-02): this test asserts Settings pane CONTENT, so it must not
        // inherit a prior test's pane scroll/focus or the springboard black-screen state (see
        // launchToHome's header) — in-suite it failed exactly that way after test03.
        let app = launchToHome(forceFreshLaunch: true)
        openTab(app, named: "Settings")
        shot(app, "04a_settings")

        // Revamp (FEAT-50): the two Detail-page rows moved from Appearance into their own
        // "Detail Page" pane. Settings is a root list + pushed panes now: `openSettingsCategory`
        // pushes the pane and focus lands on its first row (no sidebar, no Right). The pane is
        // still a lazy native `List`, so each row is reached with `walkToRowByTreeIndex` (the
        // hop-to-last-materialised-row walk) rather than assumed to be on screen. "Poster in
        // Detail Background" (Layout section) sits above "Auto-Play Trailer on Detail" (Trailers
        // section), so walk them in that order — both walks only move down.
        XCTAssertTrue(openSettingsCategory(app, named: "Detail Page"), "Settings › Detail Page pane did not open")
        shot(app, "04b_detail_page")
        func rowExists(_ prefix: String) -> Bool {
            app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", prefix)).firstMatch.exists
        }
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Poster in Detail Background", sidebarMaxX: 0, category: "Detail Page")
        XCTAssertTrue(rowExists("Poster in Detail Background"), "Poster in Detail Background row missing")
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Auto-Play Trailer on Detail", sidebarMaxX: 0, category: "Detail Page")
        XCTAssertTrue(rowExists("Auto-Play Trailer on Detail"), "Auto-Play Trailer row missing")

        // Home Screen leg: Menu pops back to the root with focus on Detail Page (index 4); Home
        // Screen is the row directly above it (index 3), then Select pushes it.
        remote.press(.menu)
        pause(1.5)
        XCTAssertTrue(app.descendants(matching: .any)["settings_root_list"].waitForExistence(timeout: 4)
                      || app.descendants(matching: .any)["settings_category_homeScreen"].exists,
                      "Menu from the Detail Page pane must pop back to the Settings root")
        XCTAssertEqual(focusedSettingsRootTitle(app), "Detail Page", "pop must return focus to the Detail Page row")
        press(.up, times: 1)
        pause(0.8)
        XCTAssertEqual(focusedSettingsRootTitle(app), "Home Screen", "Up from Detail Page must land on Home Screen")
        try pressVerified(app, "04_home_screen_row", when: { focusedSettingsRootTitle(app) == "Home Screen" })
        pause(1.5)
        XCTAssertTrue(app.descendants(matching: .any)["settings_pane_homeScreen"].waitForExistence(timeout: 4),
                      "Select on Home Screen must push its pane")
        shot(app, "04c_home_rows")
        // Home Stage & Strip (P2 §3.2): the pane opens on the new Layout section, whose first row
        // is the Home Layout picker in both layouts. Show Hero and Hero Sources below are Classic
        // only (this class launches Classic, see `launchToHome`).
        XCTAssertTrue(rowExists("Home Layout"), "Home Layout row missing from the top of the Home Screen pane")
        let explainer = app.staticTexts["settings_explainer_title"]
        if explainer.waitForExistence(timeout: 3) {
            // The explainer names the focused row once it reports (it shows the pane summary
            // until then), so poll briefly rather than read once.
            var landed = explainer.label
            for _ in 0..<12 where landed != "Home Layout" {
                pause(0.25)
                landed = explainer.label
            }
            XCTAssertEqual(landed, "Home Layout", "the pane's first focused row must be Home Layout")
        }
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Show Hero", sidebarMaxX: 0, category: "Home Screen")
        XCTAssertTrue(rowExists("Show Hero"), "Show Hero row missing")
        // Hero Sources is a disclosure Button (SettingsDisclosureRow) directly below "Nuvio-Style
        // Hero", not a toggle — its composed label is "Hero Sources, <summary>".
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Hero Sources", sidebarMaxX: 0, category: "Home Screen")
        XCTAssertTrue(rowExists("Hero Sources"), "Hero Sources group missing")
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Trailers on Focus", sidebarMaxX: 0, category: "Home Screen")
        XCTAssertTrue(rowExists("Trailers on Focus"), "Trailers on Focus row missing")
        shot(app, "04d_hero_sources_list")
    }

    // MARK: - Localization smoke (German)

    func test05SettingsGerman() throws {
        let app = launchToHome(extraArguments: ["-AppleLanguages", "(de)"])
        openTab(app, named: "Einstellungen")
        shot(app, "05a_settings_de")
        // Category names are localized; walk a few and screenshot whatever renders.
        press(.down, times: 2)
        // ui-legs: Select only on a Settings root category row, never Account & Profiles (the
        // row identifiers are language-independent).
        try pressVerified(app, "05_settings_category_de", when: {
            guard let raw = focusedRootCategoryRaw(app) else { return false }
            return raw != "accountProfiles"
        })
        pause(1.5)
        shot(app, "05b_settings_de_category")
        press(.down, times: 3)
        shot(app, "05c_settings_de_scrolled")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - UX-2 hero redesign v2 (Nuvio-style: info left, artwork right)

    func test06HeroRedesign() throws {
        // The toggle defaults OFF (classic); force the opt-in layout via the argument domain
        // so this test captures the redesign without touching the sim's stored settings.
        let app = launchToHome(extraArguments: ["-hero_nuvio_style", "YES"])
        // Home lands with the hero at the top; give the backdrop art a beat to load.
        pause(4)
        shot(app, "06a_hero_nuvio")
        // Page once so the fixed-slot swap (logo/meta/synopsis swap in place) shows.
        press(.up, times: 6, gap: 0.5)
        press(.down, times: 1)
        pause(1)
        press(.right, times: 1)
        pause(3)
        shot(app, "06b_hero_nuvio_paged")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-25 audit: do the card settings still reach the beta.8 surfaces?

    /// Drives the REAL Settings pane (the reporter's own path): baseline shot of a poster row,
    /// then Corners → Round, Card Depth ON + Bold/Bright/Full, back to Home, after shot.
    /// A human/agent compares 07a vs 07e: corner radius must visibly change and the depth
    /// edge+sheen must appear. If they don't, the pane→repository→environment chain is broken
    /// in practice even though it reads correct statically.
    func test07CardSettingsAudit() throws {
        let app = launchToHome()
        press(.down, times: 4, gap: 1.0)
        pause(3) // let row artwork decode
        shot(app, "07a_cards_baseline")

        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")

        // Into the content pane: Corners → "Round" (28pt — the biggest visual jump from the
        // default 12).
        let round = app.buttons["Round"]
        if !moveFocus(.down, until: round, max: 16) { _ = moveFocus(.up, until: round, max: 16) }
        if round.exists && round.hasFocus {
            remote.press(.select)
            pause(1)
        }
        shot(app, "07b_corners_round")

        // Card Depth master toggle, then max out the visual: Bold edge, Bright sheen, Full
        // coverage (chips only render once the toggle is on).
        let depthToggle = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH 'Card Depth'")).firstMatch
        if moveFocus(.down, until: depthToggle, max: 24) {
            remote.press(.select)
            pause(1.2)
        }
        shot(app, "07c_depth_toggle")
        for chipName in ["Bold", "Bright", "Full"] {
            let chip = app.buttons[chipName]
            if moveFocus(.down, until: chip, max: 12) {
                remote.press(.select)
                pause(0.8)
            }
        }
        shot(app, "07d_depth_options")

        openTab(app, named: "Home")
        press(.down, times: 3, gap: 1.0)
        pause(3)
        shot(app, "07e_cards_after")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-24 audit: does "Hero Poster Only When Focused" still gate the backdrop?

    /// Forces the toggle through the argument domain (test06's trick) to isolate the RENDER
    /// path from the Settings write path. 08a (hero CTA focused) must show the backdrop.
    /// 2026-08-02 (UX-7): a row-focused poster now OWNS the hero too — `heroPosterFocusOnly`
    /// only gates the carousel's own idle fade, and `.opacity(... || focusModel.focusedItem
    /// != nil ? 1 : 0)` in HomeView.swift keeps the artwork VISIBLE once focus lands on a
    /// reporting row poster (src=f in the debug_hero probe — see test20). So 08b (focus down
    /// onto a row poster) must ALSO show the backdrop now, not the flat background; the hidden
    /// state this test used to assert here only applies when focus lands on a non-reporting
    /// element (e.g. a collection folder tile that never calls into `focusModel`). Kept as a
    /// pure render/existence check — no assertions changed, only the doc comment + shot name.
    func test08HeroFocusOnlyToggle() throws {
        let app = launchToHome(extraArguments: ["-hero_poster_focus_only", "YES"])
        pause(4)
        press(.up, times: 6, gap: 0.5)
        press(.down, times: 1)
        pause(2) // fade-in animation + artwork load
        shot(app, "08a_hero_focused_art_visible")
        press(.down, times: 3, gap: 0.8)
        pause(2) // fade-out animation
        shot(app, "08b_rows_focused_art_follows_focus")
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// Second BUG-25 pass, sharper: storage was left with depth ON (test07's writes landed even
    /// though the pane displayed OFF), so this run checks all three links separately:
    /// 09a — RENDER: Home cards must show the Bold edge + Bright sheen from stored state.
    /// 09b — WRITE: select "Square" corners, then defocus the row so the selection color is
    ///        unambiguous (the white focus platter masks the accent).
    /// 09c/09d — DISPLAY: the Card Depth toggle must show ON before the press (storage truth)
    ///        and OFF 4s after it; chips must collapse.
    /// 09e — RENDER AGAIN: back on Home the depth effect must be gone.
    func test09CardSettingsAudit2() throws {
        // Fresh launch (2026-08-02): order-independence — the stored per-profile state this
        // audit reads survives a relaunch, but the pane walk below must start from a clean
        // top-of-pane, not wherever test08 (or the springboard escape) left the UI.
        let app = launchToHome(forceFreshLaunch: true)
        press(.down, times: 4, gap: 1.0)
        pause(3)
        shot(app, "09a_cards_depth_should_be_on")

        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")

        let square = app.buttons["Square"]
        if moveFocus(.down, until: square, max: 16) {
            remote.press(.select)
            pause(2)
        }
        press(.up, times: 1)
        pause(1)
        shot(app, "09b_corners_after_square_defocused")

        // ui-legs: walked by tree index with the landing verified (the old Down walk keyed on a
        // `Card Depth` match that never reported focus and ran on to "Import Badge Pack" — first
        // full run); Select only on the Card Depth row.
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Card Depth", sidebarMaxX: 0, category: "Appearance")
        pause(1)
        shot(app, "09c_depth_before_press")
        try pressVerified(app, "09_card_depth_toggle", when: { focusedButton(app)?.label.hasPrefix("Card Depth") == true })
        pause(4)
        shot(app, "09d_depth_4s_after_press")

        openTab(app, named: "Home")
        pause(2)
        press(.down, times: 4, gap: 1.0)
        pause(3)
        shot(app, "09e_cards_depth_should_be_off")
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// Final render check for the BUG-25 audit: storage now holds depth ON (Subtle/Bright/Full)
    /// and Square corners for the active profile — Home cards must draw both. Reads the
    /// debug_env accessibility label (DEBUG builds) so the environment truth lands in the log.
    func test10RenderCheck() throws {
        let app = launchToHome()
        let env = app.staticTexts["debug_env"]
        if env.waitForExistence(timeout: 6) {
            let attachment = XCTAttachment(string: env.label)
            attachment.name = "10_env_truth"
            attachment.lifetime = .keepAlways
            add(attachment)
            print("[BUG25] env: \(env.label)")
        } else {
            print("[BUG25] debug_env not found")
        }
        press(.down, times: 4, gap: 1.0)
        pause(4)
        shot(app, "10a_cards_square_depth_on")
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// Cleanup after the BUG-25 audit: the audit toggled Card Depth on (Bold/Bright/Full) and set
    /// Square corners on the signed-in profile — and those writes sync to the real cloud account.
    /// Reset both sections via their own "Reset to Defaults" buttons (poster section first in the
    /// pane, card depth second).
    func test12ResetAppearanceDefaults() throws {
        let app = launchToHome()
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        let resets = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Reset to Defaults'"))
        // Poster style reset.
        let posterReset = resets.element(boundBy: 0)
        if moveFocus(.down, until: posterReset, max: 20) {
            remote.press(.select)
            pause(1.5)
        }
        shot(app, "12a_poster_reset")
        // Card depth reset (second Reset button, further down).
        let depthReset = resets.element(boundBy: 1)
        if moveFocus(.down, until: depthReset, max: 24) {
            remote.press(.select)
            pause(1.5)
        }
        shot(app, "12b_depth_reset")
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// BUG-22 verification: switch to the WHITE accent theme (the reporter's config) and capture
    /// the surfaces that were white-on-white pre-fix — the sidebar's focused+selected category
    /// and a focused ON toggle row. Restores the Ocean theme at the end (theme syncs per profile).
    func test13WhiteThemeContrast() throws {
        let app = launchToHome()
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        // The theme swatches are the pane's FIRST row — walk RIGHT along it to White.
        let white = app.buttons["White"]
        _ = moveFocus(.right, until: white, max: 8)
        if white.exists && white.hasFocus {
            remote.press(.select)
            pause(2.5) // theme change rebuilds the tree (.id flip)
        }
        shot(app, "13a_white_theme_applied")

        // The money shot pre-fix was the focused + selected category row (raw accent label on
        // the white platter). Revamp: there is no sidebar; Menu pops the pane back to the
        // Settings root with focus on the Appearance row, which is that same surface now.
        remote.press(.menu)
        pause(1.5)
        shot(app, "13b_root_category_focused")
        XCTAssertEqual(focusedSettingsRootTitle(app), "Appearance", "Menu from Appearance must pop to the root with focus on Appearance")

        // Back into the pane (Select re-pushes it, landing on the swatches), then focus a toggle
        // row so the switch renders on the white platter. Auto-Play Trailer moved to the Detail
        // Page pane in the revamp; Accent Focus Ring is the Appearance toggle directly below the
        // swatches.
        try pressVerified(app, "13_appearance_row", when: { focusedSettingsRootTitle(app) == "Appearance" })
        pause(1.5)
        XCTAssertTrue(app.descendants(matching: .any)["settings_pane_appearance"].waitForExistence(timeout: 4), "Select on Appearance must re-push the pane")
        press(.down, times: 1)
        pause(1)
        shot(app, "13c_toggle_row_focused")

        // Restore the Ocean theme (the account's real setting): climb to the swatch row (it
        // reports focus; Up past it goes to the tab bar, so stop on it), then walk along it.
        let ocean = app.buttons["Ocean"]
        let swatches = ["Crimson", "Ocean", "Violet", "Emerald", "Amber", "Rose", "White"]
        for _ in 0..<6 {
            if swatches.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) { break }
            remote.press(.up)
            pause(0.6)
        }
        if !moveFocus(.left, until: ocean, max: 8) { _ = moveFocus(.right, until: ocean, max: 8) }
        if ocean.exists && ocean.hasFocus {
            remote.press(.select)
            pause(2.5)
        }
        shot(app, "13d_theme_restored")
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// Probe: what does the Appearance pane show for Corners on a fresh launch (repo state truth)?
    /// Focus a Size chip so the Corners row renders unfocused — the selected chip's accent tint
    /// is unambiguous there.
    func test11PaneStateProbe() throws {
        // Fresh launch (2026-08-02): this probe's whole premise is "what does the pane show on a
        // fresh launch (repo state truth)" — forceFreshLaunch makes that literal, and makes the
        // test independent of test10's end state (which fed it the springboard escape in-suite).
        let app = launchToHome(forceFreshLaunch: true)
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        let medium = app.buttons["Medium"]
        _ = moveFocus(.down, until: medium, max: 10)
        pause(1)
        shot(app, "11a_poster_style_rows")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-23 diagnostic: does one left press page the hero back by exactly one?

    /// Reads the `debug_hero` probe (idx / focus / count) around single left and right presses
    /// on the hero CTA. Expected healthy sequence from page 1: left ⇒ idx 0, stays 0. The bug
    /// report says left needs TWO presses and "snaps back to the right-hand item" — so the
    /// probe samples both immediately after the press and again after the page animation
    /// settles, to catch a transient page-back-then-snap-forward.
    private func heroProbe(_ app: XCUIApplication, _ name: String) {
        let probe = app.staticTexts["debug_hero"]
        let text = probe.waitForExistence(timeout: 4) ? probe.label : "debug_hero MISSING"
        let attachment = XCTAttachment(string: "\(name): \(text)")
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        print("[BUG23] \(name): \(text)")
    }

    func test14HeroLeftNavDiag() throws {
        let app = launchToHome()
        // Normalize focus onto the hero CTA (same walk as test06: up to the tab bar, one down
        // lands on the hero button).
        press(.up, times: 6, gap: 0.5)
        press(.down, times: 1)
        pause(2)
        heroProbe(app, "14a_initial")
        shot(app, "14a_hero_focused")

        // Page right twice so left has room (and so we're clear of any wrap edge case).
        press(.right, times: 1, gap: 1.5)
        pause(2)
        heroProbe(app, "14b_after_right1")
        press(.right, times: 1, gap: 1.5)
        pause(2)
        heroProbe(app, "14c_after_right2")
        shot(app, "14c_paged_right_twice")

        // THE measurement: one left press, sampled mid-animation and settled.
        remote.press(.left)
        pause(0.4)
        heroProbe(app, "14d_left1_immediate")
        pause(2.5)
        heroProbe(app, "14e_left1_settled")
        shot(app, "14e_after_left1")

        // Second left press — if the bug reproduces, THIS is the press that visibly pages.
        remote.press(.left)
        pause(0.4)
        heroProbe(app, "14f_left2_immediate")
        pause(2.5)
        heroProbe(app, "14g_left2_settled")
        shot(app, "14g_after_left2")

        // The BUG-23 fix intercepts dropped LEFT presses via onMoveCommand on the carousel —
        // verify it did not accidentally trap vertical movement: one down press must move
        // focus out of the hero (probe foc flips to 0).
        press(.down, times: 1)
        pause(1.5)
        heroProbe(app, "14h_down_leaves_hero")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-27: Menu from down the page jumps back to the top / tab bar

    /// Walks focus several rows down Home (far enough that the tab bar auto-hides), presses
    /// Menu once, and verifies the app is still frontmost with the hero focused (probe foc=1)
    /// — i.e. Menu was intercepted as jump-to-top rather than bubbling to the springboard.
    /// A second Up press should then reach the visible tab bar (screenshot evidence).
    func test15MenuJumpToTop() throws {
        let app = launchToHome()
        press(.down, times: 6, gap: 1.2)
        pause(2)
        shot(app, "15a_deep_in_rows")

        remote.press(.menu)
        pause(1.8)
        XCTAssertTrue(app.state == .runningForeground, "Menu from deep rows must NOT exit the app")
        heroProbe(app, "15b_after_menu")
        shot(app, "15b_back_at_top")

        press(.up, times: 1)
        pause(1.2)
        shot(app, "15c_tab_bar_reached")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-24 rename + FEAT-10 Search Sources: do the new Settings rows render?

    /// Visual check for two settings changes: (a) Appearance now says "Hide Hero Artwork
    /// While Browsing" (BUG-24/UX-1 rename), (b) Content Sources gained a "Search Sources"
    /// section with one toggle per search-capable catalog (FEAT-10).
    func test16SettingsNewRows() throws {
        // Fresh launch (2026-08-02): in-suite, re-entering the Settings tab restores focus to
        // wherever the last Settings test left it — which can be deep inside the Appearance
        // pane, where the lazy pane culls the top-of-pane Theme rows from the AX tree and the
        // Accent Focus Ring existence assert below fails ("no matches found") even though the
        // row renders fine (same test passed isolated on the same build). A fresh launch
        // guarantees the sidebar-default Settings entry this test's walk assumes.
        // Home Stage & Strip (P4 §4.1, #22): "Hide Hero Artwork While Browsing" exists only while
        // Home Layout is Classic; `launchToHome` pins Classic, which this leg depends on.
        let app = launchToHome(forceFreshLaunch: true)

        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        // FEAT-14: opt-in "Accent Focus Ring" toggle (default OFF), Theme section — the first
        // section in the pane, so the push (which lands on the theme swatches row) reaches it in
        // a single Down press. Screenshot + existence/label check only — do NOT select it, this
        // test asserts the OFF default, not the ON behavior.
        // beta.15 §C5: SettingsToggleRow is now a real `Toggle` whose resolved element type is
        // ambiguous between `.switch` and `.toggle` on this SDK (see focusedButton's comment) —
        // looked up via `descendants(matching: .any)` rather than either type-scoped query. The
        // row's accessibility LABEL is just the title text ("Accent Focus Ring") — the C1 kit
        // puts the On/Off state on `.accessibilityValue` instead (SettingsRowViews.swift), so the
        // default must be read from `.value`, not a label-prefix concatenation.
        let accentRing = app.descendants(matching: .any).matching(
            NSPredicate(format: "label BEGINSWITH 'Accent Focus Ring'")
        ).firstMatch
        press(.down, times: 1)
        pause(1)
        shot(app, "16c_accent_ring_toggle_default_off")
        XCTAssertTrue(accentRing.exists, "FEAT-14 Accent Focus Ring toggle must exist in the Theme section")
        // Scan every same-labelled candidate (Cell / Button / Switch / StaticText): `firstMatch`
        // can be the bare StaticText, which carries no value at all (g3 run: "got: Optional()").
        let ringCandidates = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label BEGINSWITH 'Accent Focus Ring'"))
            .allElementsBoundByIndex
            .map { "t\($0.elementType.rawValue):v=<\(String(describing: $0.value))>:l=<\($0.label.suffix(16))>" }
            .joined(separator: " | ")
        XCTAssertEqual(
            toggleState(app: app, labelPrefix: "Accent Focus Ring"), false,
            "Accent Focus Ring must default OFF — candidates: \(ringCandidates)"
        )

        let renamed = app.descendants(matching: .any).matching(
            NSPredicate(format: "label BEGINSWITH 'Hide Hero Artwork'")
        ).firstMatch
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Hide Hero Artwork", sidebarMaxX: 0, category: "Appearance")
        pause(1)
        shot(app, "16a_hero_toggle_renamed")
        XCTAssertTrue(renamed.waitForExistence(timeout: 4), "renamed BUG-24 toggle must exist in Appearance")

        // Search Sources leg (FEAT-10). Revamp: "Content Sources" is now the "Sources" pane, and
        // the Search section sits behind ~15 focusable rows (Auto-Play, source Filters, TMDB,
        // MDBList, Library & Watch Progress), so walk to its first row by label instead of a
        // fixed Down count. Menu pops Appearance back to the root first.
        remote.press(.menu)
        pause(1.5)
        XCTAssertTrue(openSettingsCategory(app, named: "Sources"), "Settings › Sources pane did not open")
        // Source Fallback section (before the Search section, so walked first, top to bottom):
        // the switch is On by default, which shows the other two rows. Only the switch is walked
        // to: the two rows under it are `SettingsPickerRow`s (a `Menu`), whose Cell/Button carries
        // no label, so `walkToRowByTreeIndex` can never find one (FixtureSetupTests'
        // `walkFromSwatchesToSizeRow` doc) and each attempt overshot to the bottom of the pane,
        // where the lazy List had culled "Recent Searches" too (W4 gate, 2026-11-16). Their title
        // `StaticText` leaves are on screen right below the switch.
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Try Another Source on Failure", sidebarMaxX: 0, category: "Sources")
        XCTAssertTrue(app.descendants(matching: .any).matching(
            NSPredicate(format: "label BEGINSWITH %@", "Try Another Source on Failure")).firstMatch.exists,
                      "Try Another Source on Failure row (Source Fallback section) missing from the Sources pane")
        for row in ["Sources to Try", "Start-Up Limit"] {
            XCTAssertTrue(app.staticTexts[row].waitForExistence(timeout: 4),
                          "\(row) row missing under Try Another Source on Failure (the switch must default On)")
        }
        shot(app, "16d_source_fallback_section")
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Recent Searches", sidebarMaxX: 0, category: "Sources")
        pause(1)
        shot(app, "16b_search_sources_section")
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH 'Recent Searches'")).firstMatch.exists,
                      "Recent Searches row (Search Sources section) missing from the Sources pane")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - UX-6: detail background darkens on scroll

    private func ux6Probe(_ app: XCUIApplication, _ name: String) {
        let probe = app.staticTexts["debug_ux6"]
        let text = probe.waitForExistence(timeout: 4) ? probe.label : "debug_ux6 MISSING"
        let attachment = XCTAttachment(string: "\(name): \(text)")
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        print("[UX6] \(name): \(text)")
    }

    /// Opens a detail page from the hero CTA and walks focus down the page, sampling the live
    /// darkening value before/after — the device report says the background never darkens, so
    /// this measures whether focus-driven scrolling feeds `onScrollGeometryChange` at all.
    func test17DetailScrollDarkening() throws {
        let app = launchToHome()
        // ui-legs: the blind hero-CTA Select (Up ×6, Down ×1) is the verified Search route now.
        guard DetailEntryRoute(test: self, app: app).openDetail() else { return }
        ux6Probe(app, "17a_detail_opened")
        shot(app, "17a_detail_top")
        // FEAT-35 (Cinematic, the default layout): the synopsis is the hero's four-line teaser
        // (`detail_synopsis_teaser`), not the beta.18 panel (`detail_synopsis_panel` is Classic
        // only — test80). The hero-CTA path does not open a Detail on every fixture state (the
        // first beta.18 run stayed on Home: `debug_ux6 MISSING`), so the teaser is asserted only
        // when the page did open; test33 carries the reliable proof.
        if app.staticTexts["debug_ux6"].exists {
            let teaserShown = app.descendants(matching: .any)["detail_synopsis_teaser"].waitForExistence(timeout: 5)
            XCTAssertTrue(teaserShown, "detail_synopsis_teaser missing on a Cinematic Detail (title may have no overview)")
        }
        shot(app, "17c_synopsis_teaser")

        press(.down, times: 4, gap: 1.0)
        pause(1.5)
        ux6Probe(app, "17b_after_down4")
        press(.down, times: 4, gap: 1.0)
        pause(1.5)
        ux6Probe(app, "17c_after_down8")
        shot(app, "17c_detail_scrolled")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-33(3): settings-row legibility when focused, default vs White theme

    /// The white-on-white regression only showed up on focused rows in the White theme
    /// (SettingsRowViews are now focus-aware). Capture the SAME row class focused in both the
    /// default (dark/Ocean) theme and White so the exported screenshots are a direct A/B — a
    /// human/agent compares 18a vs 18b for a legible label + control on both platters.
    /// Navigation to the White swatch and back mirrors test13WhiteThemeContrast's walk
    /// (duplicated rather than factored out — the two tests reach it from different starting
    /// focus positions and this harness already accepts duplication over shared helpers).
    func test18FocusedSettingsRowLegibility() throws {
        let app = launchToHome()
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")

        // Accent Focus Ring toggle (Theme section, top of pane) — one Down press from the
        // swatches row the push lands on. Revamp: toggle rows report focus only on their Cell, so
        // a `moveFocus(until:)` on the label could overshoot; use the fixed one-row step.
        press(.down, times: 1)
        pause(1)
        shot(app, "18a_row_focused_dark")

        // Back up to the swatch row (Up from the swatches leaves for the tab bar, so climb one row
        // at a time and stop on a focused swatch), then along it to White (test13's walk).
        let swatches = ["Crimson", "Ocean", "Violet", "Emerald", "Amber", "Rose", "White"]
        func climbToSwatches() {
            for _ in 0..<6 {
                if swatches.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) { return }
                remote.press(.up)
                pause(0.6)
            }
        }
        climbToSwatches()
        let white = app.buttons["White"]
        if !moveFocus(.right, until: white, max: 8) { _ = moveFocus(.left, until: white, max: 8) }
        if white.exists && white.hasFocus {
            remote.press(.select)
            pause(2.5) // theme change rebuilds the tree (.id flip); the pane survives (path restore)
        }

        // Refocus the same toggle row under the new theme (focus returns to the pressed swatch).
        climbToSwatches()
        press(.down, times: 1)
        pause(1)
        shot(app, "18b_row_focused_white")

        // Restore Ocean (the account's real setting) so later tests aren't affected.
        climbToSwatches()
        let ocean = app.buttons["Ocean"]
        if !moveFocus(.left, until: ocean, max: 8) { _ = moveFocus(.right, until: ocean, max: 8) }
        if ocean.exists && ocean.hasFocus {
            remote.press(.select)
            pause(2.5)
        }
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-33(2): Discover survives a search + clear cycle

    /// SearchView.swift: query-empty shows Discover (recent-search chips + the shared
    /// `discoverUiState` browse grid); a non-empty query swaps in `searchResults`. The reported
    /// bug is Discover staying wiped after a search is cleared back to empty.
    ///
    /// Search drives text entry through tvOS's system search field (`.searchable`, S1 W1): an
    /// INLINE keyboard is always drawn on the Search screen, `openTab` leaves focus in it, and
    /// `app.typeText` types into the field directly — there is no separate keyboard to open (a
    /// Select on a key types that key's letter). The field is `app.searchFields.firstMatch`; its
    /// `value` is the prompt text while empty and exactly the query once typed. Menu does NOT
    /// clear or dismiss anything here (Menu from the keyboard moves focus to the tab bar and a
    /// second Menu leaves the app), so the query is cleared by typing Delete into the field.
    ///
    /// ALWAYS asserted (mandatory, regardless of how the typing step goes):
    ///   1. the `Text("Discover")` section header (`SearchView.discoverSection`) exists right
    ///      after opening Search, before any typing — it renders as soon as `discoverUiState`
    ///      emits once, independent of whether any catalogs/items are present (an empty-addon
    ///      profile still gets the header plus an empty-state message below it), and profile
    ///      "Chris" (launchToHome) has real addons installed.
    ///   2. the Discover header exists again after the query is cleared — this is the actual
    ///      BUG-33(2) regression check.
    ///   3. the app is still in the foreground at the end (kept as a final sanity net).
    ///   4. typing "as" reaches the field (S1 review r2 P3-5): `app.typeText` first,
    ///      `typeOnKeyboard` (hardware-synthesis retry + key-walk) only when the field's value did
    ///      not change at all. A failure here is recorded and the run continues.
    ///   5. the Delete presses leave the field empty.
    /// Gated on step 4 (skipped after its recorded failure, so it doesn't pile on): a results
    /// signal (a result button, a result cell, the "See All" card, or the "No results."
    /// empty-results message) appears.
    func test19DiscoverSurvivesSearch() throws {
        // Fresh launch (2026-08-02): the Discover asserts below need a Search tab with no
        // leftover query/keyboard state from suite order, and test18's end state fed this test
        // the springboard escape in-suite (see launchToHome's header).
        // Search & Discover (A5): Discover is its own tab by default now; only the Under Search
        // placement keeps a Discover section (the entry row, `search.discoverEntry`) on Search's
        // idle page, so this leg pins it through the argument domain.
        let app = launchToHome(extraArguments: ["-discover_placement", "search"], forceFreshLaunch: true)
        openTab(app, named: "Search")
        pause(1.5)
        shot(app, "19a_discover_before")

        // Mandatory: Discover must actually be on screen before we touch the field at all,
        // otherwise everything that follows is exercising nothing.
        let discoverHeader = app.staticTexts["Discover"]
        XCTAssertTrue(discoverHeader.waitForExistence(timeout: 6), "Discover missing on entry")

        let searchField = app.searchFields.firstMatch
        guard searchField.waitForExistence(timeout: 4) else {
            // Field never resolved — nothing further to drive automatically. Still re-check
            // Discover so this path can't silently pass without exercising anything.
            shot(app, "19b_discover_after")
            XCTAssertTrue(discoverHeader.exists, "Discover gone after search/keyboard round-trip — BUG-33(2) regression")
            XCTAssertTrue(app.state == .runningForeground)
            return
        }

        // `openTab` ends with one Down that lands focus IN the inline keyboard, so typing needs
        // no Select. Validate it landed through the field's value (exactly the query once typed;
        // the empty field's value is the prompt text, so "non-empty" proves nothing).
        let query = "as"
        XCTAssertTrue(focusSearchKeyboard(app), "focus must reach the inline search keyboard before typing")
        let valueBeforeTyping = searchFieldText(app)
        app.typeText(query)
        pause(1)
        var typedSuccessfully = searchFieldText(app) == query
        if !typedSuccessfully && searchFieldText(app) == valueBeforeTyping {
            // Synthesis changed nothing — fall back to the key walk (26.5-only, see its comment).
            typedSuccessfully = typeOnKeyboard(app, query) && searchFieldText(app) == query
        }
        // Review r2 P3-5: typing must have worked; otherwise the search half of this round trip
        // would go unexercised and the clear check below would pass trivially.
        XCTAssertTrue(typedSuccessfully, "typing '\(query)' must reach the search field")
        pause(2.5) // debounce + results fetch
        shot(app, "19a2_after_query_typed")

        // Conditional: only when typing was actually driven do we require a results signal — a
        // result button/cell for a hit, or the "No results." empty-results text for a legitimate
        // miss. Either counts as proof the query round-tripped through SearchRepository.
        if typedSuccessfully {
            let resultButton = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", query)).firstMatch
            let resultCell = app.cells.firstMatch
            // B3 g: the empty state reads "No results for ‘<query>’" now.
            let noResultsMessage = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", "No results for")).firstMatch
            XCTAssertTrue(
                resultButton.waitForExistence(timeout: 8) || resultCell.exists || seeAllCard(app).exists || noResultsMessage.waitForExistence(timeout: 1),
                "typed query \"\(query)\" produced neither result rows nor an empty-results message"
            )
        }

        // Clear back to Discover: focus is still in the keyboard (typing never left it), so
        // Delete presses empty the field. query.count + 2 covers a partial/duplicated type.
        app.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: query.count + 2))
        pause(2)
        XCTAssertEqual(searchFieldText(app), "", "the Delete presses must clear the typed query")

        shot(app, "19b_discover_after")
        // Mandatory: the actual BUG-33(2) regression check — Discover must reappear after the
        // search + clear round-trip, whether or not the query itself could be typed.
        XCTAssertTrue(discoverHeader.waitForExistence(timeout: 6), "Discover gone after search/keyboard round-trip — BUG-33(2) regression")
        XCTAssertTrue(app.state == .runningForeground, "app must survive the search + clear cycle even if the query itself couldn't be driven")
    }

    // MARK: - UX-7: focus-follows-backdrop hero on Home

    /// Reads the `debug_hero` probe and asserts it contains `src=c` — the carousel owns the
    /// hero. HomeView.swift's probe (DEBUG only) ends `src=\(focusModel.focusedItem == nil ?
    /// "c" : "f") fitem=\(focusModel.focusedItem?.id ?? "-")`.
    private func heroSrcProbe(_ app: XCUIApplication, _ name: String) -> String {
        let probe = app.staticTexts["debug_hero"]
        let text = probe.waitForExistence(timeout: 4) ? probe.label : "debug_hero MISSING"
        let attachment = XCTAttachment(string: "\(name): \(text)")
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        print("[UX7] \(name): \(text)")
        return text
    }

    /// beta.15: reads the `hero_probe_lines` container (`AboutSettingsPane.swift`) — the
    /// head-preserving `HomeHeroProbe` ring buffer rendered as one `Text` row per line, with the
    /// identifier on the WRAPPING `VStack`, not on any individual row. `app.staticTexts[…]`
    /// therefore cannot find it directly (identifier lookups on a subscript match that exact
    /// element, and the container itself isn't a `staticText`), so this walks one `snapshot()` —
    /// same trick as `buttonSnapshots` above, for the same reason: a live element/query re-walk
    /// here would re-resolve mid-render and could throw or return a torn read — finds the node
    /// carrying that identifier regardless of its resolved AX type, then collects every
    /// `staticText` descendant's label, in document order (matches the source `ForEach`'s order).
    /// Empty array (not a failure) when the container isn't on screen at all, or the runtime
    /// truncated its subtree away — callers are expected to fail loudly on that themselves rather
    /// than have this silently swallow the "pane never rendered" case.
    /// FEAT-33: generic form of the `hero_probe_blob` read below — one `snapshot()` walk for a
    /// hidden single-`Text` blob by identifier, regardless of its resolved AX type. `app.staticTexts`
    /// subscripting missed `collection_frame_blob` on the first test54 run (the blob rides an
    /// `.overlay` inside a `TimelineView` inside a List row), exactly the class the hero blob's
    /// snapshot walk exists for. `nil` when the blob is not in the tree (caller decides to skip).
    private func probeBlobLabel(_ app: XCUIApplication, identifier: String) -> String? {
        guard let root = try? app.snapshot() else { return nil }
        func find(_ node: XCUIElementSnapshot) -> String? {
            if node.identifier == identifier { return node.label }
            for child in node.children {
                if let hit = find(child) { return hit }
            }
            return nil
        }
        return find(root)
    }

    private func heroProbeLines(_ app: XCUIApplication) -> [String] {
        guard let root = try? app.snapshot() else { return [] }
        var container: XCUIElementSnapshot?
        func findContainer(_ node: XCUIElementSnapshot) {
            guard container == nil else { return }
            if node.identifier == "hero_probe_lines" {
                container = node
                return
            }
            for child in node.children { findContainer(child) }
        }
        // beta.15 r3: prefer the hidden single-Text blob (`hero_probe_blob`, AboutSettingsPane) —
        // the List row clips below the fold, so the per-line `Text` children beyond it never
        // enter the AX tree and the container walk sees only the first line (launch-1 failure:
        // `lines=[<one acquire line>]` while the container plist held 21). One Text = one AX
        // element = the whole buffer in its label, same pattern the `debug_ux6` probe proved out.
        func findBlob(_ node: XCUIElementSnapshot) -> String? {
            if node.identifier == "hero_probe_blob", !node.label.isEmpty { return node.label }
            for child in node.children {
                if let hit = findBlob(child) { return hit }
            }
            return nil
        }
        if let blob = findBlob(root) {
            let fromBlob = blob.split(separator: "\n").map(String.init).filter { !$0.isEmpty }
            if fromBlob.count > 1 { return fromBlob }
        }
        findContainer(root)
        guard let container else { return [] }
        var lines: [String] = []
        func collect(_ node: XCUIElementSnapshot) {
            if node.elementType == .staticText, !node.label.isEmpty { lines.append(node.label) }
            for child in node.children { collect(child) }
        }
        collect(container)
        return lines
    }

    /// UX-7: a row-focused poster now owns the hero backdrop too — `HomeFocusModel` commits a
    /// focused row item after `commitDelay` (0.2s) and reverts to nil after `revertGrace`
    /// (0.3s) once focus reports nothing. This walks CTA → row poster → CTA and watches the
    /// `debug_hero` probe's `src=c|f` field flip both ways, with `fitem=` populated (not `-`)
    /// while a row poster owns it.
    func test20HeroFocusFollowsBackdrop() throws {
        // Fresh launch: this test asserts the probe's live src/fitem fields, so it must not
        // inherit a prior test's pushed screen or springboard-escape state (see launchToHome's
        // header) — the same rationale test04/09/11/16/19 already use.
        let app = launchToHome(forceFreshLaunch: true)

        // Normalize focus onto the hero CTA (test06's walk: up to the tab bar, one down lands
        // back on the hero button).
        press(.up, times: 6, gap: 0.5)
        press(.down, times: 1)
        pause(2)
        shot(app, "20a_hero_carousel")
        let carouselState = heroSrcProbe(app, "20a_carousel")
        XCTAssertTrue(carouselState.contains("src=c"), "hero must start carousel-owned, got: \(carouselState)")

        // Walk down one row at a time, sampling the probe after each press, until a REPORTING
        // row takes the hero. Not every Home row drives it: the Streaming-services shelf and
        // collection folder tiles carry no MetaPreview and by design leave the carousel in
        // charge (src=c) — only catalog rows and Continue Watching report. The ceiling exists
        // only so the test terminates; keep it generous (the signed-in profile's synced row
        // order can stack several non-reporting rows before the first catalog row).
        var downPresses = 0
        var focusedState = ""
        for _ in 1...12 {
            press(.down, times: 1)
            downPresses += 1
            pause(1.0) // commit delay is 200ms — well clear of it by the time we sample
            focusedState = heroSrcProbe(app, "20b_after_down_\(downPresses)")
            if focusedState.contains("src=f") { break }
        }
        shot(app, "20b_hero_follows_focus")
        XCTAssertTrue(focusedState.contains("src=f"), "no row poster took the hero within \(downPresses) presses, got: \(focusedState)")
        XCTAssertFalse(focusedState.contains("fitem=-"), "src=f must carry a real fitem id, got: \(focusedState)")

        // Walk back up to the CTA (mirrors the walk down) and confirm the carousel reclaims
        // the hero once focus lands back on it.
        press(.up, times: downPresses, gap: 0.8)
        pause(1.0) // revert grace is 300ms — well clear of it by the time we sample
        let revertedState = heroSrcProbe(app, "20c_back_on_cta")
        XCTAssertTrue(revertedState.contains("src=c"), "hero must revert to carousel-owned, got: \(revertedState)")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - UX-10: trailer thumbnails on Detail

    func test21DetailTrailerThumbnails() throws {
        // Navigate to a detail page exactly like test02: land on a movies catalog row (portrait
        // cards → NavigationLink to DetailView), not the Continue Watching / Streaming rows
        // above it which open the stream picker / entity browse instead.
        let app = launchToHome()
        // ui-legs: into Detail by the verified Search route, not a blind "Down ×4, Select".
        guard DetailEntryRoute(test: self, app: app).openDetail() else { return }

        // Walk focus down toward the Trailers & Extras shelf (test17's detail-scroll walk).
        press(.down, times: 10, gap: 0.5)
        pause(1.5)
        shot(app, "21a_trailers_row")

        // Soft assertion: only when the debug_trailers probe made it on screen (title had
        // trailers AND focus reached the shelf) do we parse and assert on it. DetailView.swift's
        // probe (DEBUG only) is `debug_trailers n=<count> thumbs=<count-with-thumbnail-url>`.
        let probe = app.staticTexts["debug_trailers"]
        if probe.exists {
            let text = probe.label
            let attachment = XCTAttachment(string: "21b_trailers_probe: \(text)")
            attachment.name = "21b_trailers_probe"
            attachment.lifetime = .keepAlways
            add(attachment)
            print("[UX10] 21b_trailers_probe: \(text)")

            func intValue(after marker: String) -> Int? {
                guard let range = text.range(of: marker) else { return nil }
                let rest = text[range.upperBound...]
                let digits = rest.prefix { $0.isNumber }
                return Int(digits)
            }

            if let n = intValue(after: "n="), let thumbs = intValue(after: "thumbs=") {
                if n > 0 {
                    XCTAssertGreaterThan(thumbs, 0, "trailer cards rendered without a single thumbnail URL")
                }
            }
        } else {
            // Probe not on screen (no trailers for this title, or focus didn't reach the
            // shelf) — same softness as test02/test17, do not hard-fail on a missing probe.
            print("[UX10] debug_trailers not found on screen")
        }
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - Pinned Nuvio hero: foreground stays on screen at deep scroll (UX-7 extension)

    /// Launches with -hero_nuvio_style YES, walks focus deep into the rows, and asserts the hero
    /// foreground is STILL on screen: the CTA ("Go to Movie"/"Go to Show") must exist AND be
    /// hittable (in classic it scrolls away and stops being hittable — the discriminator), and the
    /// debug_hero probe must carry pin=1. Screenshots give the human pass the hero-over-rows
    /// composition check (fade band artifacts, row 1 rest position).
    func test22PinnedHeroDeepScroll() throws {
        // Fresh launch: the pinned-hero layout must not inherit a prior test's scroll/focus state
        // (same rationale as test06/test20's use of the argument-domain toggle + forceFreshLaunch).
        let app = launchToHome(extraArguments: ["-hero_nuvio_style", "YES"], forceFreshLaunch: true)

        // Normalize focus onto the hero CTA (test06/test20's walk: up to the tab bar, one down
        // lands back on the hero button).
        press(.up, times: 6, gap: 0.5)
        press(.down, times: 1)
        pause(2)
        shot(app, "22a_pinned_hero_at_top")
        let topState = heroSrcProbe(app, "22a_probe_at_top")
        XCTAssertTrue(topState.contains("pin=1"), "hero_nuvio_style=YES must set pin=1 on the debug_hero probe, got: \(topState)")

        // Deep scroll: the classic (unpinned) hero scrolls its foreground away with the carousel;
        // the pinned variant must keep the CTA on screen and hittable throughout.
        press(.down, times: 8, gap: 1.0)
        pause(2)
        shot(app, "22b_pinned_hero_deep_scroll")
        // src=c or src=f are both legal this deep (depends which row reports) — not asserted here.
        _ = heroSrcProbe(app, "22b_probe_after_deep_scroll")

        let cta = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Go to'")).firstMatch
        XCTAssertTrue(cta.waitForExistence(timeout: 4), "hero CTA must still exist after deep scroll with pinned hero")
        XCTAssertTrue(cta.isHittable, "pinned hero CTA must remain hittable at deep scroll — a non-hittable CTA means it scrolled away like the classic layout")

        // Up-walk through the fade band (Codex review P2, 2026-08-03): rows masked under the
        // pinned hero stay focus-ELIGIBLE — the design bets on the focus engine's scroll-to-
        // reveal honoring the safe-area inset so a focused card is always brought back below
        // the hero. Walk Up one press at a time and screenshot each step; the human/agent pass
        // checks that no step shows the focus halo resting inside the hero band on an invisible
        // card. No hard assert — the masked card is still "visible" to the AX tree, so the
        // screenshot is the only oracle (same philosophy as the rest of the harness).
        for step in 1...4 {
            press(.up, times: 1)
            pause(1)
            shot(app, "22b_upwalk_\(step)")
        }
        // Return deep so the Menu leg below exercises the pinned Menu-to-top branch from a
        // genuinely scrolled-down state (its handler only attaches while isScrolledDown).
        press(.down, times: 4, gap: 1.0)
        pause(2)

        // Menu from deep scroll must jump rows back to top AND land focus on the pinned CTA.
        remote.press(.menu)
        pause(2)
        XCTAssertTrue(app.state == .runningForeground, "Menu from deep rows must NOT exit the app")
        shot(app, "22c_menu_back_to_top")
        let afterMenuState = heroSrcProbe(app, "22c_probe_after_menu")
        XCTAssertTrue(afterMenuState.contains("foc=1"), "Menu-to-top must land focus on the pinned hero CTA (foc=1), got: \(afterMenuState)")
    }

    // MARK: - BUG-47: Search "See All" grid must survive a Back mid-navigation

    /// BUG-47 (P0): on tvOS 27, pressing Back (Menu) out of the "See All" grid pushed from Search
    /// results reproducibly terminated the process. Root cause: `FlowWatcher` cancellation is
    /// cooperative, so a resume already queued on the main run loop could deliver one more value
    /// to the watcher callback AFTER `stop()`/`cancel()` returned, driving a `@Published` write
    /// into a view mid-pop — `CatalogGridViewModel`'s `stopped` guard closes that window. This
    /// drives the exact repro path three times with different timing, so a regression that only
    /// shows up under a specific race window (immediate Menu vs. Menu after pagination) still gets
    /// exercised.
    ///
    /// Query typing is best-effort (see `typeOnKeyboard` / test19's header comment on Search's
    /// system search field): if it can't be driven on a given run this still asserts the app
    /// survived the attempt, but the actual crash probe below needs real results to reach a "See
    /// All" card, so a failed type makes the rest of the test a no-op pass. S1 W1: focus is
    /// already in the inline keyboard after `openTab`, so there is no Select-to-open-keyboard and
    /// no Menu-to-dismiss step — results render live under the keyboard.
    func test23SearchSeeAllBackNoCrash() throws {
        // Search & Discover (B6): grouped rows (the default) have no See All; one row per add-on
        // keeps S1's sections and their See All card.
        let app = launchToHome(extraArguments: ["-search_rows_mode", "per_addon"], forceFreshLaunch: true)
        openTab(app, named: "Search")
        pause(1.5)

        let searchField = app.searchFields.firstMatch
        guard searchField.waitForExistence(timeout: 4) else {
            XCTAssertTrue(app.state == .runningForeground)
            return
        }

        // Broad query so real result rows (and a "See All" card) are likely regardless of which
        // addons are installed on the signed-in profile.
        let typed = typeOnKeyboard(app, "batman")
        pause(2.5) // debounce + results fetch
        shot(app, "23a_search_results")
        // Prerequisite failures are LOUD: this test is the BUG-47 regression gate, and a silent
        // skip-return already produced one vacuous green (Codex round 1 — the first run never
        // opened the grid at all, because `waitForExistence` cannot see a `SeeAllCard` that a
        // LazyHStack hasn't materialized yet; only walking focus rightward brings it into the
        // tree, and the "batman" row is ~47 cards long).
        guard typed else {
            XCTFail("BUG-47 gate not exercised: the tvOS keyboard grid could not be driven")
            return
        }

        let seeAll = seeAllCard(app)
        enterSearchResults(app) // out of the keyboard, into the first results row

        for iteration in 1...3 {
            // On the tvOS 27.0 runtime under Xcode 26.6, `hasFocus` NEVER reads true for these
            // cards (input lands fine; focus *reporting* is broken — same class as the keyboard's
            // `app.keys` focus). So the walk is existence-driven, not focus-driven: a lazy
            // `SeeAllCard` materializes only when the walk nears the row's end, so "it exists"
            // means "focus is within a couple of cards of it" — a few more presses land on it,
            // and the row's end stops focus there regardless of what `hasFocus` claims.
            guard walkRightUntilExists(seeAll, max: 60) else {
                shot(app, "23x_no_seeall_\(iteration)")
                XCTFail("BUG-47 gate not exercised: See All never materialized in the \"batman\" row (iteration \(iteration))")
                return
            }
            press(.right, times: 3, gap: 0.6) // land on the row-end See All card
            walkFocusOntoSeeAll(app) // ui-legs: Select only once See All itself reads focused
            try pressVerified(app, "23_see_all_\(iteration)", when: {
                focusedButton(app)?.label.localizedCaseInsensitiveContains("See All") == true
            })

            if iteration == 1 {
                // Back almost immediately — the race window the `stopped` guard closes (device
                // repro: Menu fired while the grid's first page is still in flight).
                pause(0.3)
            } else {
                pause(2.5)
                shot(app, "23b_grid_opened_\(iteration)")
                XCTAssertTrue(app.state == .runningForeground, "app should survive opening the See All grid (iteration \(iteration))")
                if iteration == 2 {
                    press(.down, times: 6, gap: 0.3) // paginate first, then back mid-scroll
                }
            }

            remote.press(.menu)
            pause(2)
            shot(app, "23c_after_menu_\(iteration)")
            XCTAssertTrue(app.state == .runningForeground, "BUG-47 regression: Menu out of the See All grid must not terminate the process (iteration \(iteration))")

            let backOnResults = seeAll.waitForExistence(timeout: 4) || searchField.waitForExistence(timeout: 2)
            XCTAssertTrue(backOnResults, "expected to be back on search results after Menu (iteration \(iteration))")
        }
    }

    // MARK: - UX-13: "See All" grid keeps its focus position across a detail round trip

    /// Once inside a "See All" grid: walks Right×2 Down×1 (`LazyVGrid` populates left-to-right,
    /// top-to-bottom, so this lands a couple of rows in rather than the very first cell), records
    /// the focused poster's accessibility label, opens its detail page, backs out with Menu, and
    /// asserts the SAME element regains focus. This is the UX-13 contract H1's `detach()` exists
    /// for: a pop only cancels the in-flight fetch (`CatalogRepository.detach()`), it does not wipe
    /// `items`/`scrollPositions` the way `clear()` did, so `load()`'s same-target early-return
    /// keeps the grid — and its focus/scroll state — exactly as the user left it.
    /// Enter the See All grid from a card row, recovering from mis-entry. The blind Right×N +
    /// Select after `walkRightUntilExists` is approximate by design (the SeeAllCard materializes
    /// while focus is still a couple of cards away, and composed-label cards never report focus),
    /// so an undershoot Selects a POSTER and opens its detail page instead of the grid — which is
    /// exactly what the 2026-08-21 in-suite run did (suite-order Home drift; the UX-13 assert then
    /// ran against a detail page's cast row and failed on the wrong screen entirely, while the
    /// solo run passed). Detail pages carry the always-on `debug_ux6` probe in DEBUG builds, so:
    /// Select, and if a detail page opened, Menu out and retry one card further Right. The SeeAll
    /// card is the row's LAST card, so extra Rights can't overshoot — only undershoot needs
    /// walking, and each attempt converges on it. First observed solo 2026-08-21 on the Search
    /// fallback: the results row is long and the SeeAllCard can be IN THE TREE while focus is
    /// still many cards short of it, so proximity guessing (+1 per retry) never covered the
    /// distance — each retry now strides several cards, which overshoot-safety makes free.
    /// Walk Right until the FOCUSED element is the SeeAll card itself. tvOS 26.5 (the gating
    /// runtime) reports focus, so identity beats press-count guessing — a long Search results
    /// row defeated both Right×3 and Right×28 (2026-08-21): existence of the card in the tree
    /// says nothing about how many cards away focus is. On 27.0 `focusedButton` is nil and this
    /// no-ops; the caller's blind stride + mis-entry retries remain the (skippy) fallback there.
    private func walkFocusOntoSeeAll(_ app: XCUIApplication) {
        for _ in 0..<30 {
            guard let f = focusedButton(app) else { return }
            if f.label.localizedCaseInsensitiveContains("See All") { return }
            remote.press(.right)
            pause(0.45)
        }
    }

    private func selectIntoSeeAllGrid(_ app: XCUIApplication, shotName: String) -> Bool {
        for attempt in 0..<6 {
            walkFocusOntoSeeAll(app)
            guard pressIfVerified(app, "\(shotName)_see_all", when: {
                focusedButton(app)?.label.localizedCaseInsensitiveContains("See All") == true
            }) else { return false }
            pause(2.5)
            if !app.staticTexts["debug_ux6"].exists {
                shot(app, shotName)
                return true
            }
            print("[UX13] mis-entry attempt \(attempt): detail page opened instead of the grid — backing out, striding Right")
            remote.press(.menu)
            pause(2)
            press(.right, times: 3, gap: 0.5)
        }
        shot(app, "\(shotName)_misentry")
        return false
    }

    private func assertGridFocusRestores(_ app: XCUIApplication) throws {
        press(.right, times: 2, gap: 0.5)
        press(.down, times: 1, gap: 0.5)
        pause(0.5)

        guard let focused = focusedButton(app) else {
            // The tvOS 27.0 runtime under Xcode 26.6 never reports `hasFocus` for any element
            // (see test23's walk comment), so a focus-identity assertion is unprovable there —
            // skip rather than fail or pass vacuously; the 26.5 run is the gating one.
            throw XCTSkip("focus reporting unavailable on this runtime — UX-13 restore asserted on tvOS 26.5")
        }
        let label = focused.label
        shot(app, "24a_grid_focused_\(label)")

        remote.press(.select)
        pause(3) // detail page load
        shot(app, "24b_detail_opened")
        XCTAssertTrue(app.state == .runningForeground)

        remote.press(.menu)
        pause(2.5)
        shot(app, "24c_back_on_grid")

        let restored = app.buttons[label]
        XCTAssertTrue(
            restored.waitForExistence(timeout: 6) && restored.hasFocus,
            "UX-13 regression: focus did not return to \"\(label)\" after popping the detail page"
        )
    }

    func test24CatalogGridFocusRestore() throws {
        let app = launchToHome(forceFreshLaunch: true)

        // Prefer Home (more stable than Search — no keyboard round trip needed): land on the same
        // movies catalog row test01/02/17/21 use and walk out to its trailing "See All" card.
        press(.down, times: 4)
        pause(1)
        let homeSeeAll = seeAllCard(app)
        if walkRightUntilExists(homeSeeAll, max: 40) {
            // Overshoot-safe stride: the SeeAll card is the row's LAST card, so Rights past it
            // are no-ops — 10 covers the materializes-early gap the old ×3 undershot.
            press(.right, times: 10, gap: 0.4)
            guard selectIntoSeeAllGrid(app, shotName: "24_home_grid_opened") else {
                XCTFail("UX-13 gate not exercised: could not enter the Home See All grid (kept opening detail pages)")
                return
            }
            try assertGridFocusRestores(app)
            return
        }

        // Home's harness config has no reachable "See All" on that row — fall back to test23's
        // Search path into a grid.
        openTab(app, named: "Search")
        pause(1.5)
        let searchField = app.searchFields.firstMatch
        guard searchField.waitForExistence(timeout: 4) else {
            XCTAssertTrue(app.state == .runningForeground)
            return
        }
        // S1 W1: focus is already in the inline keyboard after `openTab` — type straight into
        // the field (no Select to open a keyboard, no Menu to dismiss one).
        let typed = typeOnKeyboard(app, "batman")
        pause(2.5)
        guard typed else {
            XCTFail("UX-13 gate not exercised: the tvOS keyboard grid could not be driven")
            return
        }
        // Same lazy-materialization + broken-hasFocus caveats as test23: existence-driven walk.
        let searchSeeAll = seeAllCard(app)
        enterSearchResults(app)
        guard walkRightUntilExists(searchSeeAll, max: 60) else {
            shot(app, "24x_no_seeall")
            XCTFail("UX-13 gate not exercised: no reachable See All card on Home or in Search results")
            return
        }
        // Same overshoot-safe stride as the Home path — the Search results row is where the
        // materializes-early gap actually bit (2026-08-21 solo run).
        press(.right, times: 10, gap: 0.4)
        guard selectIntoSeeAllGrid(app, shotName: "24_search_grid_opened") else {
            XCTFail("UX-13 gate not exercised: could not enter the Search See All grid (kept opening detail pages)")
            return
        }
        try assertGridFocusRestores(app)
    }

    // MARK: - BUG-45: Home Screen pane focused-toggle contrast probe

    /// Screenshot probe for the BUG-45 class on the Settings → Home Screen pane: the tester's
    /// `p1vylo0` frame measured the FOCUSED "Nuvio-Style Hero" toggle at 1.05:1 label/platter on
    /// beta.10 even though `SettingsToggleRow` routes through `rowTextColor()`. This captures
    /// both toggles focused, on the current build, for pixel measurement — it asserts nothing
    /// about color itself (the measurement is done on the exported PNGs).
    func test25HomeScreenPaneContrast() throws {
        let app = launchToHome()
        XCTAssertTrue(openSettingsCategory(app, named: "Home Screen"), "Settings › Home Screen pane did not open")

        // Fixed press counts, no hasFocus: `SettingsToggleRow` buttons do not report focus to
        // XCUITest even on 26.5 (the first probe run walked straight past both toggles to the
        // Catalogs row) — itself a data point for BUG-45's focus-propagation hypothesis.
        // Revamp: the push lands on the pane's FIRST row, which is now "Upcoming Episodes"; Show
        // Hero is one Down below it and Nuvio-Style Hero one further (it renders only while Show
        // Hero is on — the fixture's default).
        press(.down, times: 1)
        pause(1)
        shot(app, "25a_show_hero_focused")
        press(.down, times: 1)
        pause(1)
        shot(app, "25b_nuvio_style_hero_focused")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-86 (Wave H): the hero commits once, all the way through a real launch burst

    /// The leading `<N>ms` launch-relative stamp every `HomeHeroProbe` line carries. The first
    /// occurrence of `"ms "` in a stamped line is always the stamp itself - nothing earlier in
    /// the string could contain it, since the stamp is the first thing written.
    private func probeStampMs(_ line: String) -> Int? {
        guard let range = line.range(of: "ms ") else { return nil }
        return Int(line[line.startIndex..<range.lowerBound])
    }

    /// Reads a single `key=value` token out of a probe line, tolerant of token ORDER - Wave H
    /// moved `item=` to the very end of the `paint` line (it used to lead) while `present` still
    /// leads with `item=`, and `HomeRepository.heroRankingDebug`'s own space-separated tokens
    /// (`gate=`/`sync=`/`head=`/…) are folded into the middle of every `publish` line. A fixed-
    /// position parse breaks on either; every value this file reads is itself space-free (ids,
    /// enums, hex, ms counts), so a plain whitespace split is enough. Returns the FIRST match -
    /// relevant only for `publish`, whose own `head=` (the state's head item) precedes
    /// `heroRankingDebug`'s unrelated `head=` (the committed key); every other field is unique
    /// per line.
    private func probeField(_ line: String, _ key: String) -> String? {
        let prefix = "\(key)="
        for token in line.split(separator: " ") where token.hasPrefix(prefix) {
            return String(token.dropFirst(prefix.count))
        }
        return nil
    }

    /// The probe line's TYPE token - the second whitespace-separated token, right after the
    /// leading stamp (`vm`, `publish`, `commit`, `rows`, `present`, `paint`).
    private func probeKind(_ line: String) -> String? {
        let tokens = line.split(separator: " ")
        return tokens.count > 1 ? String(tokens[1]) : nil
    }

    /// The THIRD token - distinguishes `vm start` from `vm acquire`/`vm release`/`vm stop`, and a
    /// real `paint kind=…` line from a `paint suppressed kind=…` one (a correctly-declined
    /// repaint, not a violation - see `isRealPaintLine`).
    private func probeSubKind(_ line: String) -> String? {
        let tokens = line.split(separator: " ")
        return tokens.count > 2 ? String(tokens[2]) : nil
    }

    private func isVmStartLine(_ line: String) -> Bool {
        probeKind(line) == "vm" && probeSubKind(line) == "start"
    }

    /// A genuine repaint - excludes `paint suppressed …`, which is the crossfade correctly
    /// declining to repaint (evidence the invariant HELD, not evidence it broke).
    private func isRealPaintLine(_ line: String) -> Bool {
        probeKind(line) == "paint" && probeSubKind(line) != "suppressed"
    }

    /// Wave H (BUG-86) "photo contract" - see the design doc's `S3` paragraph and "The photo
    /// contract": the invariants a healthy cold launch's `hero_probe_blob` must satisfy, scoped to
    /// lines stamped under 15s (the launch window the gate/commit protocol governs; later lines
    /// are the test's OWN navigation, not the cold-launch invariant). `legName` only decorates
    /// failure messages so a red run says which leg broke.
    ///
    /// Checks: exactly one `vm start`; exactly one `commit … first=1`; zero `publish …
    /// headChanged=1`; zero `publish … hashChanged=1`; zero `same=1` on any `paint`/`present`
    /// line (internal review r1: on a `present` line `same=1` now means a VISIBLE text repaint at a
    /// stable identity - name, releaseInfo, first-three genres, or description being REPLACED, never a
    /// nil/empty one being filled; see `HeroArtResolver.isVisibleRepaint`. Before that fix the flag was
    /// computed from two bitmaps that were copies of each other, so it could never be 1 and this
    /// filter was vacuous);
    /// line; the `publish` line immediately preceding the first `commit` reads `gate=released:all`
    /// (or `released:timeout` when `allowTimeoutRelease` - Leg B's burst deliberately fails the
    /// first hero-source fetch and delays enrichment 2.5s, which HERO_COMMIT_GATE_TIMEOUT_MS's 4s
    /// budget is not guaranteed to outrun; the design doc treats a timeout release as diagnosable,
    /// not broken - see HeroCommitGate.kt's header) with `sync` settled or not-applicable; every
    /// `rows` line's row-id order reorders ids also present in an earlier `rows` line only where
    /// `RowsOrderRule` excuses it (content may grow progressively as catalog batches stream in -
    /// see collectionsWatcher/catalogSettingsWatcher in HomeViewModel.swift - and a settings order
    /// arriving post-commit may reshuffle it, but nothing else may); and
    /// the existing fallbackCached(hadArt=1) → primary adjacency check (a stale poster briefly
    /// overwriting art already correct for this same title).
    private func assertHeroPhotoContract(_ lines: [String], legName: String, allowTimeoutRelease: Bool = false) {
        let earlyLines = lines.filter { (probeStampMs($0) ?? Int.max) < 15_000 }

        let vmStartCount = earlyLines.filter(isVmStartLine).count
        XCTAssertEqual(vmStartCount, 1, "\(legName): expected exactly one 'vm start' line within the first 15s, found \(vmStartCount) — lines=\(earlyLines)")

        let firstCommits = earlyLines.filter { probeKind($0) == "commit" && probeField($0, "first") == "1" }
        XCTAssertEqual(firstCommits.count, 1, "\(legName): expected exactly one 'commit … first=1' line within the first 15s, found \(firstCommits.count) — lines=\(earlyLines)")

        let headChanged = earlyLines.filter { probeKind($0) == "publish" && probeField($0, "headChanged") == "1" }
        XCTAssertTrue(headChanged.isEmpty, "\(legName): 'publish … headChanged=1' within the first 15s — \(headChanged)")

        let hashChanged = earlyLines.filter { probeKind($0) == "publish" && probeField($0, "hashChanged") == "1" }
        XCTAssertTrue(hashChanged.isEmpty, "\(legName): 'publish … hashChanged=1' within the first 15s — \(hashChanged)")

        let repaints = earlyLines.filter { (probeKind($0) == "paint" || probeKind($0) == "present") && probeField($0, "same") == "1" }
        XCTAssertTrue(repaints.isEmpty, "\(legName): 'same=1' on a paint/present line within the first 15s — \(repaints)")

        // The publish immediately preceding the first commit is the one that actually released
        // the gate: multiple publishes can land while the gate is still Armed (each re-assigns
        // `lastNonEmptyHeroHead` for the hash diagnostic without committing), but only the LAST
        // one before the commit is the one whose async `prepare()` actually won the race - see
        // `heroCommitGeneration` in HomeViewModel.swift.
        if let commitIdx = lines.firstIndex(where: { probeKind($0) == "commit" }) {
            if let publishIdx = lines[0..<commitIdx].lastIndex(where: { probeKind($0) == "publish" }) {
                let publishLine = lines[publishIdx]
                let gate = probeField(publishLine, "gate")
                var acceptableGates = allowTimeoutRelease ? ["released:all", "released:timeout"] : ["released:all"]

                // Leg A evidence-gated timeout tolerance (2026-09-04 incident): a shared build
                // machine's addon-manifest fetch alone can outrun HERO_COMMIT_GATE_TIMEOUT_MS's 4s
                // budget with no burst involved at all - one run timed out at 6.8s with
                // `gateWait=sources` while an `addonsChanged ready=` count kept climbing in the
                // background (9 -> 10 before the gate gave up, then 11 once the slow add-on
                // finally landed at 14.0s) and the head stayed pinned afterward - an honest, slow
                // load, not the double-commit this photo contract exists to catch. Leg B already
                // tolerates ANY `released:timeout` unconditionally (its whole point is to stress
                // the timeout path), so this narrower rule applies only when `allowTimeoutRelease`
                // is false, i.e. only to Leg A's plain baseline run. Accept the timeout only when
                // (a) the deciding publish line was waiting specifically on `sources` (never
                // `sync`, `enrich`, `empty`, or `-`), and (b) a later `addonsChanged` line shows a
                // HIGHER `ready=` count than the last one seen before the commit, proving the slow
                // source actually caught up rather than the gate silently never re-evaluating.
                // Every other assertion in this function still applies unconditionally regardless
                // of which branch fires below.
                var evidencedSourcesTimeout = false
                if !allowTimeoutRelease && gate == "released:timeout" {
                    let gateWait = probeField(publishLine, "gateWait")
                    if gateWait == "sources" {
                        let addonsChangedBeforeCommit = lines[0..<commitIdx].filter { probeKind($0) == "addonsChanged" }
                        let addonsChangedAfterCommit = lines[(commitIdx + 1)...].filter { probeKind($0) == "addonsChanged" }
                        if let lastReadyBeforeCommit = addonsChangedBeforeCommit.last.flatMap({ Int(probeField($0, "ready") ?? "") }) {
                            evidencedSourcesTimeout = addonsChangedAfterCommit.contains { line in
                                guard let ready = Int(probeField(line, "ready") ?? "") else { return false }
                                return ready > lastReadyBeforeCommit
                            }
                        }
                    }
                    // Logged either way (accepted or rejected) so a red or green run's evidence is
                    // in the log/result bundle, not just implied by which branch happened to fire.
                    print("[HeroGateOracle] \(legName): gate=released:timeout gateWait=\(gateWait ?? "nil") -> \(evidencedSourcesTimeout ? "ACCEPTED (a later addonsChanged ready= increase proves the slow source caught up)" : "REJECTED (no evidence the source that timed the gate out ever caught up)") — \(publishLine)")
                }
                if evidencedSourcesTimeout {
                    acceptableGates.append("released:timeout")
                }

                XCTAssertTrue(acceptableGates.contains(gate ?? ""), "\(legName): the publish line immediately preceding the first commit must read gate ∈ \(acceptableGates), got \(gate ?? "nil") — \(publishLine)")
                // `sync ∈ {settled, na}` is only a meaningful check when the gate actually released
                // because every input was ready (`released:all`) — a `released:timeout` release is
                // BY DEFINITION one where at least one input (sources, sync, or enrichment) was
                // still not ready at the deadline, so `sync=running` there is not a violation, it's
                // the whole reason the release reason reads `timeout` instead of `all`.
                if gate == "released:all" {
                    let sync = probeField(publishLine, "sync")
                    XCTAssertTrue(sync == "settled" || sync == "na", "\(legName): the publish line immediately preceding the first commit must have sync ∈ {settled, na}, got \(sync ?? "nil") — \(publishLine)")
                }
            } else {
                XCTFail("\(legName): no 'publish' line found before the first 'commit' line — lines=\(lines)")
            }
        } else {
            XCTFail("\(legName): no 'commit' line found in hero_probe_lines — the hero never committed. lines=\(lines)")
        }

        // Rows may legitimately grow across several `rows` lines as catalog batches stream in  -
        // `collectionsWatcher`/`catalogSettingsWatcher` (HomeViewModel.swift) rebuild rows on
        // their own schedule, independent of the hero gate, and rows keep changing post-commit by
        // design ("rows may still change under it post-commit", the `sameHead` branch's own
        // comment). A REORDER - two ids present in both an earlier and a later `rows` line swapping
        // relative position - is judged by `RowsOrderRule`; see its doc comment for why the answer
        // is not a flat no.
        //
        // 2026-09-05: this check used to be that flat no, and it was measuring a race rather than
        // an invariant. `HomeLaunchBurstSim` fires its reversal a fixed 1 s after the first
        // NON-EMPTY hero publish, which is the gate-release publish (a held publish republishes the
        // previous, empty hero), while the commit lands a hero-art prewarm later - anywhere from
        // ~10 ms on a warm fixture to the full 1.5 s budget on a cold one. So whether the burst's
        // reversal was absorbed into the one gated rebuild (prewarm slower than the burst) or
        // landed as a post-commit reorder (prewarm faster) was decided by the artwork cache, not by
        // the code under test. Observed both ways on this fixture within one evening: 2026-09-04
        // 23:48 released:timeout at 6770 ms with `waited=1382ms` (absorbed, green), 2026-09-05
        // 07:05 released:all at 5441 ms with `waited=9ms` (post-commit, red) - same contract held
        // in both, one of them failed.
        let rowsLines = lines.filter { probeKind($0) == "rows" }
        if rowsLines.isEmpty {
            XCTFail("\(legName): no 'rows' line found in hero_probe_lines — lines=\(lines)")
        } else {
            // Internal review r1 (P3): read the FULL ordered row list from `order=`, not the three
            // ids `first=` carries. The launch sync burst rewrites every `order`, so a swap at
            // position 4 or later is exactly as much of a violation as one in the first three and
            // the old three-id window could not see it.
            //
            // `order=`'s tokens are 8-hex DIGESTS of the row ids, not the ids (see the emitting
            // comment in HomeViewModel.swift: real ids run 60-90 characters here and 35 of them
            // would not fit a photographable probe line). This check never needs the id itself -
            // it only compares the relative position of tokens present in BOTH lines - so a stable
            // per-id token is exactly enough. The `+N` cap suffix is dropped rather than parsed:
            // a truncated list is still a prefix of the real one, which relative order tolerates.
            // `first=` stays the fallback so a log from an older build still parses.
            func rowIds(_ line: String) -> [String] {
                if let order = probeField(line, "order"), !order.isEmpty {
                    return order.split(separator: ",").map { part -> String in
                        let id = String(part)
                        guard let plus = id.firstIndex(of: "+") else { return id }
                        return String(id[id.startIndex..<plus])
                    }
                }
                return (probeField(line, "first") ?? "").split(separator: ",").map(String.init)
            }
            let parsedRowsLines = lines.enumerated().compactMap { index, line -> RowsProbeLine? in
                guard probeKind(line) == "rows" else { return nil }
                return RowsProbeLine(index: index,
                                     order: rowIds(line),
                                     settingsSig: probeField(line, "settingsSig"),
                                     raw: line)
            }
            let firstCommitIndex = lines.firstIndex { probeKind($0) == "commit" }
            // Everything that disqualifies a reorder however well the settings explain it: a
            // SECOND commit (the first is the one the pre/post split is measured against) and any
            // publish that moved the head. Both are already standalone failures above; carrying
            // them here too keeps the reorder message honest about what it rode in on rather than
            // reporting an excused reorder next to an unrelated red assertion.
            var disqualifying = Set<Int>()
            for (index, line) in lines.enumerated() {
                if probeKind(line) == "commit", let firstCommitIndex, index > firstCommitIndex {
                    disqualifying.insert(index)
                }
                if probeKind(line) == "publish", probeField(line, "headChanged") == "1" {
                    disqualifying.insert(index)
                }
            }
            if let violation = RowsOrderRule.firstViolation(rowsLines: parsedRowsLines,
                                                            firstCommitIndex: firstCommitIndex,
                                                            disqualifyingIndices: disqualifying) {
                XCTFail("\(legName): rows reordered between consecutive 'rows' lines and the reorder is not excused (\(violation.reason)) — \(violation.earlier.raw) then \(violation.later.raw)")
            }
        }

        // Device pass 2026-08-24 (Living Room): a fallbackCached→primary pair for the SAME item
        // is not automatically a bug - it's also the intended sequence for a title entering view
        // for the FIRST time (poster cache hit shown provisionally while the network backdrop
        // lands, HeroCrossfadeImage's documented "show it NOW as provisional art, then upgrade"
        // ladder). That legitimate case paints onto blank/previous-title art, so its
        // fallbackCached line reads `hadArt=0`. The bug this oracle actually exists to catch - a
        // stale poster briefly overwriting art that was ALREADY correct for this same title -
        // reads `hadArt=1` on that same line, because "hadArt" is computed from `current` at the
        // moment of the swap and a same-title upgrade always has `current` already showing this
        // title's art. Require hadArt=1 or the check has been rejecting normal first-time paints.
        for i in 0..<max(0, lines.count - 1) {
            let line = lines[i]
            guard line.contains("paint kind=fallbackCached"), line.contains("hadArt=1"),
                  let itemA = probeField(line, "item") else { continue }
            let next = lines[i + 1]
            if next.contains("paint kind=primary"), let itemB = probeField(next, "item"), itemA == itemB {
                XCTFail("\(legName): fallbackCached paint (hadArt=1, overwrote existing good art) immediately followed by a primary paint for the same item (\(itemA)) — stale-then-real flash. lines[\(i)]=\(line) lines[\(i + 1)]=\(next)")
            }
        }
    }

    /// Cold-launches Home with the release-safe `debug.homeHeroProbe` knob(s) set, reads the
    /// `hero_probe_blob` off Settings › Developer, and fails loudly (never silently skips) if the
    /// buffer produced no readable lines - see `heroProbeLines`'s doc for why that can happen
    /// independent of whether `HomeHeroProbe` actually logged anything.
    @discardableResult
    private func launchAndReadHeroProbe(extraArguments: [String], shotPrefix: String) -> (app: XCUIApplication, lines: [String]) {
        let app = launchToHome(extraArguments: extraArguments, forceFreshLaunch: true)
        // The gate's own budget is HERO_COMMIT_GATE_TIMEOUT_MS (4s) plus whatever the art prewarm
        // needs on top - 6s clears a healthy launch with margin before the probe read below.
        pause(6.0)
        shot(app, "\(shotPrefix)_hero_settled")
        XCTAssertTrue(app.state == .runningForeground, "app must be alive after the hero gate's budget (\(shotPrefix))")
        let lines = readHeroProbeAboutPane(app, shotPrefix: shotPrefix)
        return (app, lines)
    }

    /// Navigates to Settings › Developer (from wherever Home currently has focus) and reads the
    /// `hero_probe_blob`. Split out from `launchAndReadHeroProbe` so Leg C can read it a second
    /// time mid-session, after navigating away and back, without a fresh launch.
    @discardableResult
    private func readHeroProbeAboutPane(_ app: XCUIApplication, shotPrefix: String) -> [String] {
        // Revamp: the probe readouts moved from About into the Developer pane; the Hero Paint
        // Diagnostics block is that pane's first section, so the blob is on screen on push.
        XCTAssertTrue(openDeveloper(app), "\(shotPrefix): Settings › Developer pane did not open")
        pause(1.0)
        shot(app, "\(shotPrefix)_about_probe")
        let lines = heroProbeLines(app)
        if lines.isEmpty {
            XCTFail("\(shotPrefix): hero_probe_lines produced no readable lines — cannot verify the hero commit invariants this run; see heroProbeLines' doc for why this can happen independent of whether HomeHeroProbe actually logged anything")
        } else {
            // Same house pattern as `heroSrcProbe`: print + attach the raw text, not just derived
            // pass/fail, so a device-pass-style read of THIS run's actual blob is always available
            // from the test log/result bundle, not only from whichever assertion happened to fail.
            let blob = lines.joined(separator: "\n")
            let attachment = XCTAttachment(string: blob)
            attachment.name = "\(shotPrefix)_probe_lines_text"
            attachment.lifetime = .keepAlways
            add(attachment)
            print("[HeroProbe] \(shotPrefix):\n\(blob)")
        }
        return lines
    }

    /// Cold-launches Home with `-debug.homeHeroProbe YES` and asserts the Wave H photo contract
    /// (see `assertHeroPhotoContract`) - the exact evidence a device-pass tester's About-pane
    /// photo has to show: one commit, no head/hash churn, no repaint, and the gate released
    /// `all` before that commit fired.
    func test31HeroCommitsOnce() throws {
        // Leg A: a plain probe launch, no burst - the baseline every later leg is measured
        // against.
        let legA = launchAndReadHeroProbe(extraArguments: ["-debug.homeHeroProbe", "YES"], shotPrefix: "31a")
        if !legA.lines.isEmpty { assertHeroPhotoContract(legA.lines, legName: "Leg A") }
        legA.app.terminate()
        pause(1.0)

        // Leg B: the same launch, PLUS `-debug.homeLaunchBurstSim YES` - a deterministic, offline
        // replay of the launch sync burst that produces BUG-86 on a tester's TV and never on the
        // sim fixture (see HomeLaunchBurstSim.kt's header). The photo contract must hold
        // identically; the burst's own publishes must land, but only AFTER the commit, and only
        // as no-op churn (headChanged=0 hashChanged=0), never as a second commit/present/paint.
        //
        // WARNING (documented fixture-only mutation): the burst PERSISTS its mutations locally -
        // it reverses the profile's Home row order and its collection order, and turns "hide
        // unreleased content" on. Nothing is pushed to the server, so the next real sync restores
        // the account's true state, but this leg restores it too (see the relaunch-and-verify
        // block at the end) so the fixture is not left degraded for whatever runs next.
        let legB = launchAndReadHeroProbe(
            extraArguments: ["-debug.homeHeroProbe", "YES", "-debug.homeLaunchBurstSim", "YES"],
            shotPrefix: "31b"
        )
        let app = legB.app
        // `defer`, not a plain trailing call: Leg C below can exit this function early via `throw
        // XCTSkip(...)` (no folder tile on this profile), which would otherwise skip both
        // `app.terminate()` and the fixture-restore relaunch entirely, leaving the burst's
        // reversed local Home order live for whatever runs next on this fixture. `defer` runs on
        // every exit path out of this function, including a thrown skip.
        defer {
            app.terminate()
            pause(1.0)

            // Fixture restore + sanity check: Leg B's burst persisted a reversed row/collection
            // order and hideUnreleasedContent=true locally (see the WARNING above). Nothing was
            // pushed to the server, so a plain relaunch's next real sync eventually restores the
            // account's true state - this only confirms the gate itself still releases cleanly on
            // the (possibly still-reversed) local state; it does NOT undo the reorder itself. See
            // the report for whether this run's fixture was left reversed.
            let restored = launchAndReadHeroProbe(extraArguments: ["-debug.homeHeroProbe", "YES"], shotPrefix: "31restore")
            if !restored.lines.isEmpty {
                if let commitIdx = restored.lines.firstIndex(where: { probeKind($0) == "commit" }),
                   let publishIdx = restored.lines[0..<commitIdx].lastIndex(where: { probeKind($0) == "publish" }) {
                    let gate = probeField(restored.lines[publishIdx], "gate")
                    // Tolerant the same way Leg B is: this shared build machine's addon-manifest
                    // fetch alone can eat several seconds under concurrent-agent CPU contention
                    // (observed directly: 2026-09-04 runs with load average 10-30 on 8 cores),
                    // which is enough on its own to blow HERO_COMMIT_GATE_TIMEOUT_MS's 4s budget
                    // even with no burst involved. The sanity check that matters here is "the gate
                    // still releases and commits at all", not the release reason.
                    XCTAssertTrue(gate == "released:all" || gate == "released:timeout", "post-Leg-B/C restore relaunch: expected gate ∈ {released:all, released:timeout}, got \(gate ?? "nil") — the burst's persisted local mutations may have left the gate degraded — \(restored.lines[publishIdx])")
                } else {
                    XCTFail("post-Leg-B/C restore relaunch: hero_probe_lines missing a commit/publish pair — cannot confirm the fixture recovered. lines=\(restored.lines)")
                }
            }
            restored.app.terminate()
            pause(1.0)
        }

        let preFocusLines = legB.lines
        if !preFocusLines.isEmpty {
            assertHeroPhotoContract(preFocusLines, legName: "Leg B", allowTimeoutRelease: true)

            guard let firstCommitIdx = preFocusLines.firstIndex(where: { probeKind($0) == "commit" }) else {
                XCTFail("Leg B: no 'commit' line — cannot verify the burst assertions. lines=\(preFocusLines)")
                return
            }
            let afterCommit = Array(preFocusLines[(firstCommitIdx + 1)...])
            let publishesAfterCommit = afterCommit.filter { probeKind($0) == "publish" }
            if publishesAfterCommit.isEmpty {
                XCTFail("burst sim did not run")
            } else {
                for line in publishesAfterCommit {
                    XCTAssertEqual(probeField(line, "headChanged"), "0", "Leg B: a publish after the first commit must read headChanged=0 — \(line)")
                    XCTAssertEqual(probeField(line, "hashChanged"), "0", "Leg B: a publish after the first commit must read hashChanged=0 — \(line)")
                }
            }
            // Not "no present/paint at all after the commit": the hero carousel auto-advances its
            // own committed `heroItems` pages on a fixed timer regardless of user input, and every
            // page turn legitimately logs its own present/paint line for the NEXT already-committed
            // item - that is the carousel doing its job, not BUG-86 (confirmed empirically: a first
            // run here caught exactly that, present/paint lines for the committed publish's OWN
            // `ids=` list, roughly 8s apart, well before any Down press). What must never happen
            // post-commit is a SECOND commit (a genuine re-decision of the head) or a `same=1`
            // present/paint (a repaint of content already on screen) - both are checked over the
            // WHOLE post-commit tail, not just the 15s window `assertHeroPhotoContract` uses, since
            // the carousel's own rotation can carry the buffer well past 15s before focus ever moves.
            let secondCommits = afterCommit.filter { probeKind($0) == "commit" }
            XCTAssertTrue(secondCommits.isEmpty, "Leg B: a second 'commit' line landed after the first — the hero re-committed — \(secondCommits)")

            let repaintsAfterCommit = afterCommit.filter { (probeKind($0) == "present" || probeKind($0) == "paint") && probeField($0, "same") == "1" }
            XCTAssertTrue(repaintsAfterCommit.isEmpty, "Leg B: a 'same=1' present/paint line landed after the first commit — \(repaintsAfterCommit)")
        }

        // Leg C: continuing THIS SAME launch, before touching the About pane again - walk focus
        // down into the first row that reports a folder tile (`debug_hero`'s `fitem=` prefixed
        // `nuvio-folder://`, the same identity `HomeView.isCollectionHero` checks; see
        // `collectionHeroIdScheme`), dwell on it past the resolver's folder deadline, then churn
        // focus (back up, a Search round trip) before reading the probe a second time.
        // Existence-driven and budget-bounded, same house rule as `test42`'s row walk: this
        // profile's Home may or may not have a collection row at all, and skipping loudly beats
        // asserting on nothing.
        //
        // 2026-09-05, the leg's first real run and what it changed. Two things had kept this leg
        // from ever executing. (1) The 15-press budget: Leg B's burst REVERSES the row order, so
        // the collection row lands at the far end of a 35-row Home and 15 Downs never reached it -
        // every recorded run ended in the skip below. The ceiling is 40 now, with an early bail
        // when focus stops moving (the bottom of Home), so a profile with no collection row costs
        // a handful of presses rather than the full budget. (2) The ORACLE, which failed at 40:
        // there was no `present item=nuvio.folder:…` line in the About pane to find. The console
        // `[HomeHero]` stream for that same run carried a perfectly healthy one -
        // `backdrop=fetched logo=fetched waited=98 same=0`, with its matching `paint` - so the
        // hero's folder path was never the problem. `HomeHeroProbe`'s buffer keeps a 32-line
        // ROLLING TAIL, and the ~40 Down presses plus `openTab`'s ~40-press climb back to the tab
        // bar emit ~150 lines after the folder's own: the evidence is always evicted before the
        // pane can be read. So the presentation itself is now asserted LIVE off `debug_hero`'s
        // `pitem=`/`pbd=` (the resolver's committed identity and whether it committed a real
        // backdrop bitmap) - the same facts, with no ring buffer in between - and the buffer read
        // below keeps only the present/paint PAIRING check, which is skipped, not failed, when the
        // buffer says it elided lines.
        openTab(app, named: "Home")
        pause(1.0)
        // Deliberately not `heroSrcProbe` per press: that adds an XCTAttachment per call, which at
        // a 40-press ceiling costs more wall-clock than the presses do. Only the hit and the
        // post-dwell read are attached.
        func liveHeroProbe() -> String {
            let probe = app.staticTexts["debug_hero"]
            return probe.exists ? probe.label : ""
        }
        var folderFound = false
        var downPresses = 0
        var lastFocusedItem = ""
        var stalledPresses = 0
        for _ in 1...40 {
            press(.down, times: 1)
            downPresses += 1
            pause(0.5)
            let focused = probeField(liveHeroProbe(), "fitem") ?? ""
            if focused.hasPrefix("nuvio-folder://") { folderFound = true; break }
            // Bottom of Home: Down stops changing what the rows report, so the remaining budget
            // would buy nothing. Five in a row, not one - a between-cards hop can briefly report
            // the same item twice.
            if focused == lastFocusedItem {
                stalledPresses += 1
            } else {
                stalledPresses = 0
                lastFocusedItem = focused
            }
            if stalledPresses >= 5 { break }
        }
        // The skip below covers two shapes at once and cannot tell them apart from here: a Home
        // with no collection row, and one whose folders carry NEITHER a `heroBackdropUrl` nor a
        // `titleLogoUrl` - `HomeView.folderHeroPreview` returns nil for those by design, so the
        // hero deliberately stays where it is and `fitem` never becomes a folder id. Which one a
        // given fixture is, is answered by the `[CollectionCover]` probe (`CollectionsUI.swift`,
        // `-debug.collectionCoverProbe YES`), not by this leg - it does not set that argument,
        // because adding one perturbs the burst/gate timing Leg B is measuring. On this fixture
        // the probe was read directly on 2026-09-05: all four folders report
        // `heroBackdrop=1 logo=1`, so the leg runs rather than skips here.
        guard folderFound else {
            throw XCTSkip("Leg C: no folder/collection tile focused within \(downPresses) Down presses on this profile's Home (focus settled on '\(lastFocusedItem)') — cannot verify the folder present()/paint() invariants without one")
        }
        _ = heroSrcProbe(app, "31c_folder_focused")
        // Longer than `HeroArtResolver.folderDeadline` (1.5s), so by the time this returns the
        // resolve this focus started has either committed the folder's own artwork or given up -
        // either way it is decided, and `pitem=`/`pbd=` below read a settled resolver.
        pause(3.0)
        let dwellProbe = heroSrcProbe(app, "31c_folder_dwelled")
        let dwellFocusedItem = probeField(dwellProbe, "fitem") ?? ""
        let presentedIdentity = probeField(dwellProbe, "pitem") ?? ""
        if dwellFocusedItem.hasPrefix("nuvio-folder://") {
            // The hero the resolver actually committed IS the focused folder - `pitem` is
            // `"\(type):\(id)"` and a folder preview's type is `collectionHeroType`.
            XCTAssertEqual(presentedIdentity, "nuvio.folder:\(dwellFocusedItem)",
                           "Leg C: the focused folder tile did not become the presented hero after a 3s dwell — \(dwellProbe)")
            // The Wave H rule the folder path exists for: a folder hero presents with its OWN
            // backdrop or not at all. `pbd=0` is the `backdrop=none` this leg used to look for in
            // the probe line, and `pbd=1` on a folder can only be the configured `heroBackdropUrl`
            // (`folderHeroPreview` passes `poster: nil`, so there is no stand-in to mistake it for).
            XCTAssertEqual(probeField(dwellProbe, "pbd"), "1",
                           "Leg C: the folder hero committed with no backdrop bitmap — \(dwellProbe)")
        } else {
            XCTFail("Leg C: the folder tile lost focus during the dwell (fitem=\(dwellFocusedItem)) — cannot judge the folder hero on a probe that is no longer reporting it — \(dwellProbe)")
        }
        press(.up, times: 1)
        pause(1.0)

        openTab(app, named: "Search")
        pause(1.5)
        let searchField = app.searchFields.firstMatch
        if searchField.waitForExistence(timeout: 4) {
            // S1 W1: focus is already in the inline keyboard after `openTab`; type into it
            // directly. No Menu "dismiss" — Menu from the keyboard now goes to the tab bar.
            _ = typeOnKeyboard(app, "a")
            pause(1.5)
        }
        openTab(app, named: "Home")
        pause(1.0)

        let finalLines = readHeroProbeAboutPane(app, shotPrefix: "31c")
        if !finalLines.isEmpty {
            // Leg C's own assertions: the folder's `present` line landed real artwork (not
            // `none`), was a genuine new presentation (not a `same=1` re-present of what was
            // already on screen), and got exactly one matching `paint` - no double-paint, no
            // silent drop.
            let folderPresents = finalLines.filter { probeKind($0) == "present" && (probeField($0, "item") ?? "").hasPrefix("nuvio.folder:") }
            if let folderPresent = folderPresents.last {
                XCTAssertNotEqual(probeField(folderPresent, "backdrop"), "none", "Leg C: the folder's present line must not read backdrop=none — \(folderPresent)")
                // Whether the folder ALSO carries its own titleLogoUrl (which would make
                // `logo != text` the stronger assertion) is answered by the `[CollectionCover]`
                // probe (CollectionsUI.swift ~319-320) - but reading it needs a separate
                // `-debug.collectionCoverProbe YES` launch argument this leg does not set (adding
                // it risks perturbing the burst/gate timing Leg B is measuring), so per the task's
                // own fallback this only asserts backdrop != none.
                XCTAssertEqual(probeField(folderPresent, "same"), "0", "Leg C: the folder's present line must be a genuine new presentation (same=0) — \(folderPresent)")

                let folderIdentity = probeField(folderPresent, "item") ?? ""
                let matchingPaints = finalLines.filter { isRealPaintLine($0) && (probeField($0, "item") ?? "") == folderIdentity }
                // Internal review r1 (P3): a RANGE, not equality. `HomeHeroProbe`'s buffer is
                // head-preserving (24 frozen head lines, then a rolling 32-line tail), so by the
                // time Leg C reads the pane a folder `present` can have been evicted while the
                // `paint` it produced - logged later, from a different type - survives, or vice
                // versa. Equality then failed on the elision rather than on a real double-paint.
                // What the invariant actually forbids is a paint the folder never asked for
                // (`> presents`) and a present that painted nothing at all (`< 1`).
                XCTAssertGreaterThanOrEqual(matchingPaints.count, 1, "Leg C: the folder (\(folderIdentity)) has \(folderPresents.count) 'present' line(s) but no 'paint' line at all — a present that painted nothing")
                XCTAssertLessThanOrEqual(matchingPaints.count, folderPresents.count, "Leg C: more 'paint' lines than 'present' lines for the folder (\(folderIdentity)) — present=\(folderPresents.count) paint=\(matchingPaints.count) — a double-paint the resolver never asked for")
            } else if finalLines.contains(where: { $0.contains("lines elided") }) {
                // Expected on any run whose walk was deep: the folder's own `present` rolled out of
                // the buffer's 32-line tail before the pane could be read (see the leg header).
                // Not a failure - the presentation itself was already asserted live off `pitem=`
                // above; only the pairing check is unavailable for this run.
                print("[HeroProbe] Leg C: the folder's 'present' line was evicted from the probe buffer's rolling tail before the About read (presented=\(presentedIdentity)) — present/paint pairing not checked this run.")
            } else {
                XCTFail("Leg C: no 'present' line found for the focused folder tile (identity prefix 'nuvio.folder:') and the probe buffer elided nothing — the folder hero presented (pitem=\(presentedIdentity)) but never logged — lines=\(finalLines)")
            }
        }
        // `app.terminate()` and the fixture-restore relaunch run in the `defer` above, on every
        // exit path out of this function (including Leg C's `XCTSkip` above).
    }

    // MARK: - BUG-64: the accent focus ring must not cover the poster

    /// Reporter's exact configuration (u/mrStevenx3, p4afwfo): Accent Focus Ring ON + No Zoom on
    /// Focus ON — "the film ends up hidden behind the border". Both are LOCAL @AppStorage keys, so
    /// the argument domain sets them without touching the synced profile (same trick as test01's
    /// `-inline_trailers_enabled`). Focus a poster in the first movies row and measure two bands of
    /// the focused card: the OUTER 4 pt band (must carry the ring — mean colour far from the ring-
    /// OFF baseline of the same card) and an INNER band 6…14 pt in (must be the poster — mean colour
    /// close to the ring-OFF baseline). Pre-BUG-64 the inner band was painted by the stroke too.
    func test32AccentRingArtworkInset() throws {
        // No Zoom via the argument domain (local key); the ring is flipped through the REAL
        // Appearance toggle inside ONE launch so both measurements are of the same card (two
        // launches focused different cards and the first version of this test skipped itself).
        let app = launchToHome(extraArguments: ["-no_zoom_on_focus", "YES"], forceFreshLaunch: true)
        func openAppearance() {
            XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        }
        func focusedPosterShot(_ name: String) throws -> (CGRect, UIImage) {
            openTab(app, named: "Home")
            press(.down, times: 3)
            press(.left, times: 6, gap: 0.3)
            pause(1.5)
            guard let card = focusedButton(app), card.frame.width > 80, card.frame.height > card.frame.width else {
                throw XCTSkip("no focused poster card reported (27.0 runtime never reports hasFocus)")
            }
            let screenshot = XCUIScreen.main.screenshot()
            let attachment = XCTAttachment(screenshot: screenshot)
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)
            return (card.frame, screenshot.image)
        }
        openAppearance()
        let sidebarX: CGFloat = 0 // revamp: no sidebar; every pane cell is a row
        try ensureToggleRow(app, labelPrefix: "Accent Focus Ring", on: false, sidebarMaxX: sidebarX, category: "Appearance")
        let (frameOff, imageOff) = try focusedPosterShot("32a_ring_off")
        openAppearance()
        try ensureToggleRow(app, labelPrefix: "Accent Focus Ring", on: true, sidebarMaxX: sidebarX, category: "Appearance")
        let (frameOn, imageOn) = try focusedPosterShot("32b_ring_on")
        // Restore the local toggle (it is real prefs on this sim, not the argument domain).
        openAppearance()
        try ensureToggleRow(app, labelPrefix: "Accent Focus Ring", on: false, sidebarMaxX: sidebarX, category: "Appearance")

        // The poster caption sits below the artwork; the artwork is the top 2:3 of the card frame.
        func bands(_ f: CGRect) -> (outer: CGRect, inner: CGRect) {
            let artH = f.width * 1.5
            let outer = CGRect(x: f.minX, y: f.minY + artH * 0.3, width: 4, height: artH * 0.4)         // left ring band
            let inner = CGRect(x: f.minX + 6, y: f.minY + artH * 0.3, width: 8, height: artH * 0.4)     // 6…14 pt in
            return (outer, inner)
        }
        let bOff = bands(frameOff), bOn = bands(frameOn)
        let outerOff = try meanRGB(in: imageOff, pointRect: bOff.outer, windowSize: app.frame.size)
        let outerOn = try meanRGB(in: imageOn, pointRect: bOn.outer, windowSize: app.frame.size)
        let innerOff = try meanRGB(in: imageOff, pointRect: bOff.inner, windowSize: app.frame.size)
        let innerOn = try meanRGB(in: imageOn, pointRect: bOn.inner, windowSize: app.frame.size)
        func dist(_ a: (Double, Double, Double), _ b: (Double, Double, Double)) -> Double {
            (abs(a.0 - b.0) + abs(a.1 - b.1) + abs(a.2 - b.2)) / 3
        }
        let outerDelta = dist(outerOff, outerOn), innerDelta = dist(innerOff, innerOn)
        let report = XCTAttachment(string: "outerDelta=\(outerDelta) innerDelta=\(innerDelta) outerOff=\(outerOff) outerOn=\(outerOn) innerOff=\(innerOff) innerOn=\(innerOn) frames off=\(frameOff) on=\(frameOn)")
        report.name = "32c_band_deltas"
        report.lifetime = .keepAlways
        add(report)
        NSLog("[BUG64] outerDelta=%.3f innerDelta=%.3f off=%@ on=%@", outerDelta, innerDelta, NSCoder.string(for: frameOff), NSCoder.string(for: frameOn))
        // The two focus treatments report slightly different accessibility frames for the same
        // card (~5 pt); the bands are computed per frame, so a small drift is fine — a different
        // CARD (different column / row) is not.
        guard abs(frameOff.width - frameOn.width) < 12, abs(frameOff.minX - frameOn.minX) < 12, abs(frameOff.minY - frameOn.minY) < 12 else {
            throw XCTSkip("focused card differs between the two measurements (\(frameOff) vs \(frameOn))")
        }
        XCTAssertGreaterThan(outerDelta, 0.08, "ring band did not change colour with the ring ON — is the ring drawn at all?")
        XCTAssertLessThan(innerDelta, outerDelta * 0.5, "the band 6…14 pt inside the card edge changed almost as much as the ring band — the stroke is still painted over the poster (BUG-64)")
    }

    /// Mean RGB (0…1) inside `pointRect` of a full-screen screenshot — the colour cousin of
    /// `lumaStats`.
    private func meanRGB(in image: UIImage, pointRect: CGRect, windowSize: CGSize) throws -> (Double, Double, Double) {
        guard let cg = image.cgImage, windowSize.width > 0 else { throw XCTSkip("screenshot has no CGImage / zero window size") }
        let scale = CGFloat(cg.width) / windowSize.width
        let px = CGRect(x: pointRect.minX * scale, y: pointRect.minY * scale, width: pointRect.width * scale, height: pointRect.height * scale)
            .integral.intersection(CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard !px.isEmpty, let cropped = cg.cropping(to: px) else { throw XCTSkip("band \(pointRect) is off-screen") }
        let w = cropped.width, h = cropped.height
        var buffer = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(data: &buffer, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                                  space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { throw XCTSkip("could not build a bitmap context") }
        ctx.draw(cropped, in: CGRect(x: 0, y: 0, width: w, height: h))
        var r = 0.0, g = 0.0, b = 0.0
        for i in stride(from: 0, to: buffer.count, by: 4) {
            r += Double(buffer[i]); g += Double(buffer[i + 1]); b += Double(buffer[i + 2])
        }
        let n = Double(w * h) * 255.0
        return (r / n, g / n, b / n)
    }

    // MARK: - FEAT-24: season posters in the season selector

    /// Opens the first title of the row directly under the hero (a series row on this account —
    /// the same walk test17 uses), scrolls to the Episodes section and looks for the poster
    /// selector (`season_poster_<n>` identifiers). Skips loudly when the opened title is not a
    /// multi-season series or TMDB season posters are off, rather than failing on data.
    ///
    /// beta.19-rc1 verdict (D2, BUG-140): a second, Classic-layout leg (`-detail_layout classic`)
    /// proves that scrolling never changes the chips' glass — `debug_ux6`'s `glass=` is read before a
    /// Down scroll, during it and 1 s after, and must be 0 each time. That leg runs even when the
    /// Cinematic leg has nothing to check on posters; the poster skip is thrown last.
    func test33SeasonPosterRow() throws {
        // harness-w4 (2026-10-23): season posters are TMDB artwork, and TMDB is off on the fixture
        // profile, so the poster half always skipped. `-debug.tmdbEnabledOverride YES` (the DEBUG
        // seam, in memory only: `tmdb_enabled` and the sync payload are untouched) turns it on for
        // this launch.
        let app = launchToHome(extraArguments: ["-debug.tmdbEnabledOverride", "YES"], forceFreshLaunch: true)
        let anyPoster = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'season_poster_'"))
        let anyChip = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Season '"))
        // ui-legs (2026-10-22): the blind per-row "Left ×6, Select" hunt for a multi-season series
        // is the shared, focus-verified Search route to one (the fixture's Severance) now.
        var found = false
        if DetailEntryRoute(test: self, app: app).openDetail(targets: [.init(query: "Severance", type: "series")]) {
            shot(app, "33a_row0_detail_opened")
            press(.down, times: 3, gap: 1.0)
            pause(1.5)
            found = anyPoster.count > 0 || anyChip.count > 0
        }
        guard found else { throw XCTSkip("no multi-season series found in the first five rows — nothing to verify") }
        shot(app, "33b_detail_episodes")
        // This leg reliably lands on a Detail page (test17's hero-CTA path does not on the
        // fixture), so the synopsis's presence is proven here. FEAT-35: Cinematic (the default)
        // shows it as the hero teaser; the Classic panel has its own leg (test80).
        let teaserShown = app.descendants(matching: .any)["detail_synopsis_teaser"].waitForExistence(timeout: 5)
        XCTAssertTrue(teaserShown, "detail_synopsis_teaser missing on an opened series Detail (Cinematic)")
        // beta.19-rc1 verdict (D2): a title without season posters no longer ends the test here; the
        // Classic glass leg below does not need them, so the skip is deferred to the very end.
        var posterSkip: String?
        if anyPoster.count == 0 {
            posterSkip = "season selector rendered as text chips — no TMDB season posters for this title (useSeasonPosters off or none returned)"
        } else {
            // The Down walk lands on the episode row (below the selector); the selector is one Up away.
            if !moveFocus(.up, until: anyPoster.firstMatch, max: 3) { _ = moveFocus(.down, until: anyPoster.firstMatch, max: 3) }
            pause(1)
            shot(app, "33c_season_posters_focused")
            XCTAssertGreaterThanOrEqual(anyPoster.count, 2, "poster selector should show one card per season")
        }
        XCTAssertTrue(app.state == .runningForeground)

        // Classic leg (beta.19-rc1 verdict, D2, BUG-140): one glass rule, scrolling never changes glass.
        // The chips and Classic's synopsis panel used to go flat while the page scrolled and snap back
        // ~150 ms after it stopped (Steven's video, 3:39.9). `debug_ux6`'s `glass=` is 1 exactly when
        // the chips are flat (`chipGlassFlat`), so it must read 0 before a Down scroll, right after
        // each Down press (during it) and 1 s after; on the base build the "during" read is `glass=1`.
        // Trailers are forced off, so the one other reason for `glass=1` (a live background trailer)
        // cannot be true. Which title opens does not matter: any Classic Detail page scrolls.
        func glassProbe(_ a: XCUIApplication) -> (glass: Int, scrolling: Int)? {
            let probe = a.staticTexts["debug_ux6"]
            guard probe.waitForExistence(timeout: 4) else { return nil }
            let label = probe.label
            func token(_ name: String) -> Int? {
                guard let r = label.range(of: "\(name)=") else { return nil }
                return Int(label[r.upperBound...].prefix { $0.isNumber })
            }
            guard let glass = token("glass") else { return nil }
            return (glass, token("scrolling") ?? 0)
        }
        let classic = launchToHome(extraArguments: ["-detail_layout", "classic", "-debug.trailerProbe", "YES", "-debug.trailerForceNoTrailer", "YES"],
                                   forceFreshLaunch: true)
        // ui-legs: into a Classic Detail by the verified Search route (any title scrolls).
        guard DetailEntryRoute(test: self, app: classic).openDetail() else { return }
        shot(classic, "33d_classic_detail_opened")
        guard let classicBefore = glassProbe(classic) else {
            throw XCTSkip("the Classic walk did not open a Detail page (debug_ux6 absent) — nothing to measure")
        }
        var glassReads: [(name: String, glass: Int, scrolling: Int)] = [("before the scroll", classicBefore.glass, classicBefore.scrolling)]
        for i in 1...3 {
            remote.press(.down)
            if let during = glassProbe(classic) { glassReads.append(("during Down \(i)", during.glass, during.scrolling)) }
        }
        pause(1.0)
        if let after = glassProbe(classic) { glassReads.append(("1 s after the scroll", after.glass, after.scrolling)) }
        shot(classic, "33e_classic_after_scroll")
        add(XCTAttachment(string: glassReads.map { "\($0.name): glass=\($0.glass) scrolling=\($0.scrolling)" }.joined(separator: "\n")))
        for read in glassReads {
            XCTAssertEqual(read.glass, 0, "Classic chips went flat \(read.name) (glass=\(read.glass), scrolling=\(read.scrolling)) — scrolling must never change glass")
        }
        if !glassReads.contains(where: { $0.scrolling == 1 }) {
            add(XCTAttachment(string: "NOTE: no read landed inside the scroll latch (scrolling=1 never seen), so this run held glass constant but did not catch a scroll in flight; the base build's glass=1 would also have been missed. Re-run if the attachment above is all zeros."))
        }
        XCTAssertTrue(classic.state == .runningForeground)
        if let posterSkip { throw XCTSkip(posterSkip) }
    }

    // MARK: - Appearance baseline restore (state-aware; safe to run any time)

    /// Puts the signed-in sim profile's SYNCED appearance state back to the suite's baseline:
    /// Ocean theme, Landscape Rows OFF, Hide Titles OFF, Card Depth OFF, plus the two local
    /// focus toggles OFF. Every step is state-aware (reads the row's accessibility value / the
    /// swatch's selection), so it is idempotent. Run it after any failed appearance test — a
    /// mis-landed walk in test27/28 once flipped Landscape Rows and the theme on the real
    /// account (beta.13 wave 2), and every later screenshot lied about the layout.
    func test30AppearanceBaselineRestore() throws {
        let app = launchToHome(forceFreshLaunch: true)
        try restoreAppearanceBaseline(app)
        shot(app, "30_baseline_restored")
        XCTAssertTrue(app.state == .runningForeground)
    }

    private func restoreAppearanceBaseline(_ app: XCUIApplication) throws {
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        let sidebarX: CGFloat = 0 // revamp: no sidebar; every pane cell is a row
        // Theme → Ocean (swatches report focus; selecting the already-selected theme is a no-op).
        let ocean = app.buttons["Ocean"]
        let swatches = ["Crimson", "Ocean", "Violet", "Emerald", "Amber", "Rose", "White"]
        for _ in 0..<30 { // climb to the swatch row; NEVER past it (the tab bar is next)
            if swatches.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) { break }
            remote.press(.up)
            pause(0.4)
        }
        // Right FIRST (kept from the sidebar era, harmless now: Left from Crimson used to leave
        // the row for the sidebar, the recording of the 2026-08-16 failure).
        if !moveFocus(.right, until: ocean, max: 6) { _ = moveFocus(.left, until: ocean, max: 6) }
        if ocean.exists && ocean.hasFocus {
            remote.press(.select)
            pause(2.5) // theme change re-identifies the tree; the path restore keeps the pane
            if !app.descendants(matching: .any)["settings_pane_appearance"].exists {
                XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Appearance pane lost after the theme change and could not be reopened")
            }
        }
        try ensureToggleRow(app, labelPrefix: "Accent Focus Ring", on: false, sidebarMaxX: sidebarX, category: "Appearance")
        try ensureToggleRow(app, labelPrefix: "No Zoom on Focus", on: false, sidebarMaxX: sidebarX, category: "Appearance")
        try ensureToggleRow(app, labelPrefix: "Hide Titles", on: false, sidebarMaxX: sidebarX, category: "Appearance")
        try ensureToggleRow(app, labelPrefix: "Landscape Rows", on: false, sidebarMaxX: sidebarX, category: "Appearance")
        try ensureToggleRow(app, labelPrefix: "Card Depth", on: false, sidebarMaxX: sidebarX, category: "Appearance")
    }

    // MARK: - UX-8 → Search & Discover A5: Discover placement round-trip

    /// Search & Discover (A5) retired UX-8's Sources "Hide Discover" toggle: Discover's place is the
    /// Appearance › Navigation "Discover" picker (`appearance_row_discover`): Own Tab (default) /
    /// Under Search / Off, Off syncing as Hide Discover. This leg:
    ///   1. PICKER-DRIVEN: from the default (Own Tab: a Discover tab, no entry row on Search) picks
    ///      Under Search → Search's idle page carries `search.discoverEntry` and the tab is gone;
    ///      then picks Own Tab again → the tab is back, the entry row gone. Only these two values
    ///      go through the picker: Off writes the synced Hide Discover flag, and a run that failed
    ///      between Off and the restore would leave the fixture profile with Discover hidden.
    ///   2. ARGUMENT-DRIVEN: `-discover_placement off` (the DEBUG override over the stored value
    ///      and the synced flag) → no entry row and no Discover tab. The rail half of each
    ///      placement (`rail_item_Discover`) is StageDiscoverUITests.testD06.
    /// The `defer` re-picks Own Tab whenever the picker half moved away from it.
    func test29DiscoverPlacementRoundTrip() throws {
        let app = launchToHome(forceFreshLaunch: true)

        func entryRow() -> XCUIElement { app.descendants(matching: .any)["search.discoverEntry"].firstMatch }
        /// The Discover TAB: a tab-bar button labelled "Discover". Read on Search's root, where no
        /// other button carries that label (the Appearance picker row does, so never read it there).
        func discoverTab() -> XCUIElement {
            app.buttons.matching(NSPredicate(format: "label == 'Discover' AND identifier != 'appearance_row_discover'")).firstMatch
        }
        func openSearchIdle() {
            openTab(app, named: "Search")
            pause(2.5)
            XCTAssertTrue(app.searchFields.firstMatch.waitForExistence(timeout: 6), "Search tab not reached")
        }
        /// Appearance › Navigation › Discover → `option`. Returns whether the row then reads it.
        func pickPlacement(_ option: String) -> Bool {
            guard openSettingsCategory(app, named: "Appearance") else {
                XCTFail("Settings › Appearance pane did not open")
                return false
            }
            let row = app.descendants(matching: .any)["appearance_row_discover"].firstMatch
            for _ in 0..<16 where !hasFocusByFrame(app, row) {
                remote.press(.down)
                pause(0.6)
            }
            guard hasFocusByFrame(app, row) else {
                XCTFail("focus never reached appearance_row_discover — focused: \(focusedNodes(app).map(\.label)); not pressing Select blind")
                return false
            }
            shot(app, "29_appearance_discover_row")
            remote.press(.select)
            pause(1.5)
            let choice = app.descendants(matching: .any)
                .matching(NSPredicate(format: "label == %@ AND identifier != 'appearance_row_discover'", option)).firstMatch
            guard choice.waitForExistence(timeout: 4) else {
                XCTFail("the Discover picker's option '\(option)' never appeared")
                remote.press(.menu)
                return false
            }
            if !moveFocus(app, .up, untilFrameOf: choice, max: 3) {
                _ = moveFocus(app, .down, untilFrameOf: choice, max: 4)
            }
            guard hasFocusByFrame(app, choice) else {
                XCTFail("focus never reached the '\(option)' option — focused: \(focusedNodes(app).map(\.label))")
                remote.press(.menu)
                return false
            }
            remote.press(.select)
            pause(3.0) // ContentView remounts on the placement key; the pane path is restored
            let rowAfter = app.descendants(matching: .any)["appearance_row_discover"].firstMatch
            let reads = rowAfter.waitForExistence(timeout: 5)
                && (((rowAfter.value as? String) ?? "").contains(option) || rowAfter.label.contains(option)
                    || app.staticTexts[option].exists)
            shot(app, "29_picked_\(option.replacingOccurrences(of: " ", with: "_"))")
            return reads
        }

        // Precondition: the default is Own Tab.
        openSearchIdle()
        shot(app, "29a_default_own_tab")
        guard discoverTab().exists, !entryRow().exists else {
            throw XCTSkip("fixture precondition: the default placement is not Own Tab (Discover tab present=\(discoverTab().exists), entry row present=\(entryRow().exists)); a stored discover_placement or a synced Hide Discover is set")
        }

        var restoreNeeded = false
        defer {
            if restoreNeeded { _ = pickPlacement("Own Tab") }
        }

        // 1a. Under Search, through the picker.
        restoreNeeded = true
        XCTAssertTrue(pickPlacement("Under Search"), "the Discover row must read Under Search after the pick")
        openSearchIdle()
        shot(app, "29b_under_search")
        XCTAssertTrue(entryRow().waitForExistence(timeout: 6), "Under Search: Search's idle page must carry the Discover entry row")
        XCTAssertFalse(discoverTab().exists, "Under Search: there must be no Discover tab")

        // 1b. Own Tab again, through the picker (the restore).
        XCTAssertTrue(pickPlacement("Own Tab"), "the Discover row must read Own Tab after the pick")
        restoreNeeded = false
        openSearchIdle()
        shot(app, "29c_own_tab_again")
        XCTAssertTrue(discoverTab().waitForExistence(timeout: 6), "Own Tab: the Discover tab must be back")
        XCTAssertFalse(entryRow().exists, "Own Tab: Search's idle page must not carry the entry row")

        // 2. Off, through the argument domain.
        let off = launchToHome(extraArguments: ["-discover_placement", "off"], forceFreshLaunch: true)
        openTab(off, named: "Search")
        pause(2.5)
        shot(off, "29d_off")
        XCTAssertTrue(off.searchFields.firstMatch.waitForExistence(timeout: 6), "Search tab not reached (Off)")
        XCTAssertFalse(off.descendants(matching: .any)["search.discoverEntry"].firstMatch.exists, "Off: no Discover entry row on Search")
        XCTAssertFalse(off.buttons.matching(NSPredicate(format: "label == 'Discover'")).firstMatch.exists, "Off: no Discover tab")
        XCTAssertTrue(off.state == .runningForeground)
    }

    // MARK: - FEAT-18: in-tile title while the focus trailer plays (Hide Titles on)

    /// Screenshot probe (asserts liveness + that the settings walk landed): the reporter runs
    /// Hide Titles (`p2qudtq` t22 — no captions under any card), so the playing trailer tile
    /// carried no title. FEAT-18 draws the logo/name ON the tile in that configuration. Walk:
    /// Hide Titles ON through the real pane (synced poster-style payload — restored at the end),
    /// Home, dwell on the first movies-row card past the morph + resolve, capture; then restore.
    /// Compare 28b (still art + overlay) / 28c (playing + overlay) — the bottom-left of the wide
    /// tile must carry a logo or the title text over a dark foot scrim.
    func test28InlineTrailerTitleOverlayWithHiddenLabels() throws {
        // beta.19-rc1 verdict (M3/M4): pinned to the legacy ~1 s-from-focus start (see test01).
        let app = launchToHome(extraArguments: ["-inline_trailers_enabled", "YES", "-debug.trailerProbe", "YES", "-trailer_start_delay", "1"], forceFreshLaunch: true)
        try restoreAppearanceBaseline(app) // portrait rows, no ring — the reporter's row shape
        func openAppearance() {
            XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        }
        openAppearance()
        let sidebarX: CGFloat = 0 // revamp: no sidebar; every pane cell is a row
        try ensureToggleRow(app, labelPrefix: "Hide Titles", on: true, sidebarMaxX: sidebarX, category: "Appearance")
        shot(app, "28a_hide_titles_toggled_on")

        openTab(app, named: "Home")
        press(.down, times: 3)          // openTab already stepped into content: hero → CW → Streaming → first movies row
        press(.left, times: 6, gap: 0.3) // first card of the row
        pause(2.5) // dwell (1s) + morph
        shot(app, "28b_expanded_still_with_title_overlay")
        pause(6)
        shot(app, "28c_playing_with_title_overlay")

        openAppearance()
        try ensureToggleRow(app, labelPrefix: "Hide Titles", on: false, sidebarMaxX: sidebarX, category: "Appearance")
        shot(app, "28d_hide_titles_restored_off")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-57: Card Depth "Top" vs "Full" coverage A/B (reporter's config)

    /// Screenshot probe (asserts liveness + landed walks): drives the REAL Appearance pane — the
    /// only valid A/B for a profile-synced payload (prefs injection is overwritten by sync at
    /// launch, beta.12 lesson) — into the reporter's configuration (u/mrStevenx3, `p2qudtq`
    /// t73.5: Accent Focus Ring ON, No Zoom on Focus ON), turns Card Depth on with the Bold edge,
    /// and captures Home rows at Edge Coverage = Top ("En haut" — the reporter's "upwards") and
    /// again at Full. Human/agent compares 27b vs 27d against the mobile app's Top rendering (a
    /// full-perimeter outline whose alpha ramps top→bottom, `composeApp/.../CardDepthEffect.kt`).
    ///
    /// harness-w4 (2026-10-23): C3a turned the Edge / Sheen / Edge Coverage chip rows into
    /// `SettingsPickerRow` menus ("Edge › Subtle", "Sheen › Soft", "Edge Coverage › Top"), so the
    /// leg drives the pickers now: focus is moved onto the row by frame and read EXACTLY (the
    /// focused node's label is the row's title or "title, value", or an unlabelled node on the
    /// row's line while the explainer names it; "Edge" must never match "Edge Coverage"), the
    /// menu opens only on that read, and the option is selected only once it reads focused
    /// (`chooseMenuOption`). The rows' values are read before anything is picked; the `defer` puts
    /// the pickers back to them and then runs test30's baseline (Card Depth OFF, both focus
    /// toggles OFF, Ocean), whether the leg passed, failed or skipped.
    func test27CardDepthCoverageAB() throws {
        let app = launchToHome(forceFreshLaunch: true)
        func openAppearance() {
            XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        }
        let sidebarX: CGFloat = 0 // revamp: no sidebar; every pane cell is a row
        var originals: [(row: String, value: String, options: [String])] = []
        defer {
            restoreCardDepthPickers(app, originals)
            do {
                try restoreAppearanceBaseline(app)
            } catch {
                XCTFail("test27 restore: the appearance baseline could not be restored — \(error)")
            }
            shot(app, "27e_restored")
        }

        try restoreAppearanceBaseline(app) // Ocean, portrait rows, everything OFF — a known start
        openAppearance()
        try ensureToggleRow(app, labelPrefix: "Accent Focus Ring", on: true, sidebarMaxX: sidebarX, category: "Appearance")
        try ensureToggleRow(app, labelPrefix: "No Zoom on Focus", on: true, sidebarMaxX: sidebarX, category: "Appearance")
        shot(app, "27a_ring_and_nozoom_on")
        try ensureToggleRow(app, labelPrefix: "Card Depth", on: true, sidebarMaxX: sidebarX, category: "Appearance")
        guard pollUntil(3, { self.settingsRowSnapshot(app, exactTitle: "Edge Coverage").row != nil }) else {
            XCTFail("the Card Depth picker rows (Edge, Sheen, Edge Coverage) never appeared — Card Depth not on")
            return
        }
        guard let edgeBefore = cardDepthRowValue(app, "Edge", options: Self.cardDepthEdgeOptions),
              let coverageBefore = cardDepthRowValue(app, "Edge Coverage", options: Self.cardDepthCoverageOptions) else {
            throw XCTSkip("the Card Depth picker values are unreadable (Edge=\(cardDepthRowValue(app, "Edge", options: Self.cardDepthEdgeOptions) ?? "?"), Edge Coverage=\(cardDepthRowValue(app, "Edge Coverage", options: Self.cardDepthCoverageOptions) ?? "?")) — nothing was picked")
        }
        originals = [("Edge", edgeBefore, Self.cardDepthEdgeOptions),
                     ("Edge Coverage", coverageBefore, Self.cardDepthCoverageOptions)]
        add(XCTAttachment(string: "Card Depth pickers before the leg: Edge=\(edgeBefore) Edge Coverage=\(coverageBefore)"))

        try pickCardDepth(app, row: "Edge", option: "Bold", options: Self.cardDepthEdgeOptions)
        try pickCardDepth(app, row: "Edge Coverage", option: "Top", options: Self.cardDepthCoverageOptions)
        shot(app, "27a2_depth_bold_top_selected")

        openTab(app, named: "Home")
        press(.down, times: 3, gap: 1.0)
        pause(3)
        shot(app, "27b_home_rows_depth_TOP")
        press(.right, times: 1)
        pause(1.5)
        shot(app, "27b2_home_rows_depth_TOP_second_card")

        openAppearance()
        // Back down to the section by the toggle row (the tree-index walk handles the pane's lazy
        // rows), then onto the picker by frame.
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Card Depth", sidebarMaxX: sidebarX, category: "Appearance")
        try pickCardDepth(app, row: "Edge Coverage", option: "Full", options: Self.cardDepthCoverageOptions)
        shot(app, "27c_depth_full_selected")
        openTab(app, named: "Home")
        press(.down, times: 3, gap: 1.0)
        pause(3)
        shot(app, "27d_home_rows_depth_FULL")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - Card Depth picker rows (harness-w4, test27)

    /// The options of the Card Depth section's picker rows (`CardDepthControls`, English fixture).
    private static let cardDepthEdgeOptions = ["Off", "Subtle", "Balanced", "Bold"]
    private static let cardDepthCoverageOptions = ["Top", "Half", "Full"]

    /// A row label that names EXACTLY `title`: the title itself, or a Cell's composed "title, …".
    private func labelNamesRow(_ label: String, _ title: String) -> Bool {
        label == title || label.hasPrefix(title + ",")
    }

    /// One snapshot: the deepest focused node, the frame of the Settings row titled exactly `title`
    /// (its Cell, Button or Other; else its title text), and the explainer's title (which names the
    /// focused row).
    private func settingsRowSnapshot(_ app: XCUIApplication, exactTitle title: String)
        -> (focused: XCUIElementSnapshot?, row: CGRect?, explainer: String) {
        guard let root = try? app.snapshot() else { return (nil, nil, "") }
        var focused: XCUIElementSnapshot?
        var rowFrame: CGRect?
        var textFrame: CGRect?
        var explainer = ""
        let rowTypes: [XCUIElement.ElementType] = [.cell, .button, .other]
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus { focused = node }
            if node.identifier == "settings_explainer_title" {
                explainer = node.label
            } else if node.frame.height > 0, labelNamesRow(node.label, title) {
                if rowFrame == nil, rowTypes.contains(node.elementType) { rowFrame = node.frame }
                if textFrame == nil, node.elementType == .staticText { textFrame = node.frame }
            }
            node.children.forEach(walk)
        }
        walk(root)
        return (focused, rowFrame ?? textFrame, explainer)
    }

    /// Whether the Settings row titled exactly `title` holds focus: the deepest focused node names
    /// it, or it is an unlabelled node on the row's line (±14 pt; a picker row's focus can sit on a
    /// Cell with no label) while the explainer names no OTHER row.
    private func cardDepthRowHasFocus(_ app: XCUIApplication, _ title: String) -> Bool {
        let read = settingsRowSnapshot(app, exactTitle: title)
        guard let focused = read.focused else { return false }
        if labelNamesRow(focused.label, title) { return true }
        if !focused.label.isEmpty { return false }
        if !read.explainer.isEmpty, read.explainer != title { return false }
        guard let row = read.row else { return false }
        return abs(focused.frame.midY - row.midY) < 14
    }

    /// Moves focus onto the row titled `title`, one Up/Down at a time toward its frame, reading after
    /// every press. Never Select.
    private func focusSettingsRowExact(_ app: XCUIApplication, _ title: String, max: Int = 8) -> Bool {
        for _ in 0..<max {
            if cardDepthRowHasFocus(app, title) { return true }
            let read = settingsRowSnapshot(app, exactTitle: title)
            if let focused = read.focused, let row = read.row {
                remote.press(focused.frame.midY > row.midY ? .up : .down)
            } else {
                remote.press(.down) // the row is below the List's materialised part
            }
            pause(0.7)
        }
        return cardDepthRowHasFocus(app, title)
    }

    /// The value the picker row titled `title` shows, from one snapshot: the row element's `.value`,
    /// its composed "title, value" label, or an option text on the row's line, right of its start.
    private func cardDepthRowValue(_ app: XCUIApplication, _ title: String, options: [String]) -> String? {
        guard let root = try? app.snapshot() else { return nil }
        var rowNodes: [XCUIElementSnapshot] = []
        var optionTexts: [XCUIElementSnapshot] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.identifier != "settings_explainer_title", node.frame.height > 0 {
                if labelNamesRow(node.label, title) {
                    rowNodes.append(node)
                } else if node.elementType == .staticText, options.contains(node.label) {
                    optionTexts.append(node)
                }
            }
            node.children.forEach(walk)
        }
        walk(root)
        for node in rowNodes {
            if let value = node.value as? String, options.contains(value) { return value }
            if let option = options.first(where: { node.label.hasSuffix(", \($0)") || node.label.contains(", \($0),") }) {
                return option
            }
        }
        guard let anchor = rowNodes.first?.frame else { return nil }
        return optionTexts.first { abs($0.frame.midY - anchor.midY) < 14 && $0.frame.minX > anchor.minX }?.label
    }

    /// Picks `option` on the Card Depth picker row `title`: focus onto the row (read exactly), the
    /// menu opened only on that read, the option selected only once it reads focused. Asserts the
    /// row then shows `option`.
    private func pickCardDepth(_ app: XCUIApplication, row title: String, option: String, options: [String]) throws {
        guard focusSettingsRowExact(app, title) else {
            shot(app, "unverified_card_depth_\(title)")
            throw UnverifiedFocus(description: "focus never settled on the Card Depth '\(title)' row (focused: \(focusedLabelList(app))) — not opening its menu")
        }
        try chooseMenuOption(app, option, what: "Card Depth \(title)", onRow: title,
                             rowFocused: { self.cardDepthRowHasFocus(app, title) })
        let shows = pollUntil(3) { self.cardDepthRowValue(app, title, options: options) == option }
        XCTAssertTrue(shows, "Card Depth '\(title)' must read '\(option)' after the pick (reads \(cardDepthRowValue(app, title, options: options) ?? "unreadable"))")
    }

    /// test27's `defer`: puts each picker the leg changed back to the value it read before (Card
    /// Depth must be on for the pickers to exist; the baseline that follows turns it off).
    private func restoreCardDepthPickers(_ app: XCUIApplication, _ originals: [(row: String, value: String, options: [String])]) {
        guard !originals.isEmpty else { return }
        guard openSettingsCategory(app, named: "Appearance") else {
            XCTFail("test27 restore: Settings › Appearance did not open; Card Depth pickers left as the leg set them (wanted \(originals.map { "\($0.row)=\($0.value)" }))")
            return
        }
        do {
            try ensureToggleRow(app, labelPrefix: "Card Depth", on: true, sidebarMaxX: 0, category: "Appearance")
            for original in originals where cardDepthRowValue(app, original.row, options: original.options) != original.value {
                try pickCardDepth(app, row: original.row, option: original.value, options: original.options)
            }
            add(XCTAttachment(string: "Card Depth pickers restored: " + originals.map {
                "\($0.row)=\(cardDepthRowValue(app, $0.row, options: $0.options) ?? "?") (wanted \($0.value))"
            }.joined(separator: ", ")))
        } catch {
            XCTFail("test27 restore: the Card Depth pickers could not be put back to \(originals.map { "\($0.row)=\($0.value)" }) — \(error)")
        }
    }

    /// Moves focus to the pane row whose label starts with `targetLabelPrefix` — a row that does
    /// NOT report focus to XCUITest (SettingsToggleRow, test25) — by COUNTING ROWS in the AX
    /// tree. Precondition: focus is on the pane's FIRST row (just pushed from the Settings root by
    /// `openSettingsCategory`; revamp: there is no sidebar, so callers pass `sidebarMaxX: 0` and
    /// every Cell with minX > 20 is a pane row — the explainer column has no Cells). Rows are grouped by frame.minY (chip rows hold several buttons side by side but
    /// are ONE row for Down/Up), so Downs = row-index distance. Lazy culling means the target
    /// may not be in the tree from the top: then hop to the LAST materialised row (its label is
    /// known and it is on-screen after the hop, so it is re-findable), re-capture, repeat.
    /// Landing on a chip row leaves focus in the same column it came from — callers that need a
    /// specific chip walk Left/Right afterwards with `moveFocus` (chips report focus).
    private func walkToRowByTreeIndex(_ app: XCUIApplication, targetLabelPrefix: String, sidebarMaxX: CGFloat, category: String) throws {
        let tabNames: Set<String> = ["Home", "Search", "Library", "Add-ons", "Settings", "Profile"]
        func rows() -> [[XCUIElement]] {
            // beta.15 §C5 (confirmed via `app.debugDescription`, not guessed): EVERY row in the
            // native detail List — toggle, picker, value, link, action — is wrapped in exactly
            // one `Cell`, uniformly, regardless of the control(s) inside it (a chip/swatch row's
            // several buttons all nest under ONE Cell). Building the row list from `app.buttons`
            // (+ the toggle-typed queries) both drops rows whose only interactive content isn't a
            // Button (toggles resolve ambiguously between legacy `.switch` and modern `.toggle` —
            // see focusedButton's comment) AND risks double-counting a row as both its Cell and
            // its nested control. `app.cells` alone gives exactly one entry per visual row.
            let pane = app.cells.allElementsBoundByIndex
                // Past the sidebar, and NOT the tab bar (its buttons also sit right of the sidebar
                // and once counted as "row 0" of the pane — beta.13 wave 2 finding).
                .filter { $0.frame.minX > sidebarMaxX + 20 && $0.frame.width > 0 && !tabNames.contains($0.label) && $0.frame.minY > 90 }
                .sorted { $0.frame.minY < $1.frame.minY }
            var out: [[XCUIElement]] = []
            for b in pane {
                if let last = out.last?.first, abs(last.frame.minY - b.frame.minY) < 6 {
                    out[out.count - 1].append(b)
                } else {
                    out.append([b])
                }
            }
            return out
        }
        // Where is focus NOW? Right from the sidebar lands on the pane row NEAREST the sidebar
        // item's Y (tvOS focus engine), not on the first row — so never assume row 0. Toggle
        // rows don't report focus, but chip/swatch buttons do: press Up one row at a time until
        // some pane button reports focus and take its row as the anchor; past the top Up is a
        // no-op, so if nothing ever reports we are at row 0 anyway.
        func inPane(_ e: XCUIElement) -> Bool { e.frame.minX > sidebarMaxX + 20 && !tabNames.contains(e.label) && e.frame.minY > 90 }
        // Anchor: the row containing the focused element (by FRAME, not label — the Appearance
        // pane repeats labels: two "Reset to Defaults", "Off"/"Default" chips). Toggle rows don't
        // report focus, but chips/swatches do; Up one row at a time until something reports.
        func focusedRowIndex(_ r: [[XCUIElement]]) -> Int? {
            guard let f = focusedButton(app), inPane(f) else { return nil }
            let y = f.frame.minY
            return r.firstIndex(where: { row in abs(row[0].frame.minY - y) < 6 })
        }
        var anchorLabel: String? = nil // set after a hop; looked up with lastIndex (hops only go down)
        if settingsRootPresent(app) || focusedButton(app).map(inPane) != true {
            for _ in 0..<24 {
                // Revamp (FEAT-50): focus sitting on the Settings ROOT list (a pane was popped, or
                // never pushed) is recovered by pushing `category` again. Root category rows are
                // cells too, so this check must run before the "in pane" break below.
                if settingsRootPresent(app) {
                    guard openSettingsCategory(app, named: category) else {
                        XCTFail("walkToRowByTreeIndex: could not re-open '\(category)' from the Settings root")
                        break
                    }
                    if let g = focusedButton(app), inPane(g) { break }
                    continue
                }
                if let f = focusedButton(app), tabNames.contains(f.label) {
                    remote.press(.down); pause(0.8)
                    if let g = focusedButton(app), inPane(g) { break }
                    continue
                }
                remote.press(.up); pause(0.35)
                if let f = focusedButton(app), inPane(f) { break }
            }
        }
        /// Post-condition enforcement (2026-08-25, found while fixing test32): the index
        /// arithmetic above can finish ONE ROW PAST the target, and nothing used to check.
        /// `ensureToggleRow` then pressed Select on the neighbour — on the Appearance pane that
        /// silently flipped "No Zoom on Focus" while asserting about "Accent Focus Ring", so the
        /// failure read as "the toggle would not change state" and sent two investigations after
        /// the state READ (which was always correct) and after profile sync (which was innocent).
        ///
        /// Rather than re-derive the arithmetic — it carries a lot of focus-engine history — this
        /// verifies what the function promises and nudges one row at a time until it holds. Cheap,
        /// and it fixes the landing for every caller, not just the one that exposed it.
        func settleFocusOnTargetRow() {
            func targetY() -> CGFloat? {
                rows().first(where: { row in row.contains { $0.label.hasPrefix(targetLabelPrefix) } })?[0].frame.minY
            }
            for _ in 0..<8 {
                guard let f = focusedButton(app), inPane(f) else { return } // focus unreadable: leave as-is
                if f.label.hasPrefix(targetLabelPrefix) { return }
                guard let ty = targetY() else { return }
                if abs(f.frame.minY - ty) < 6 { return } // same row, different element in it
                remote.press(f.frame.minY > ty ? .up : .down)
                pause(0.6)
            }
            if let f = focusedButton(app), inPane(f), !f.label.hasPrefix(targetLabelPrefix) {
                XCTFail("focus would not settle on '\(targetLabelPrefix)…' — ended on '\(f.label.prefix(60))'")
            }
        }

        for _ in 0..<10 {
            let r = rows()
            guard !r.isEmpty else { throw XCTSkip("no pane buttons in the AX tree") }
            let from = focusedRowIndex(r)
                ?? anchorLabel.flatMap { label in r.lastIndex(where: { row in row.contains { $0.label == label } }) }
                ?? 0
            if let targetIndex = r.firstIndex(where: { row in row.contains { $0.label.hasPrefix(targetLabelPrefix) } }) {
                let delta = targetIndex - from
                if delta > 0 { press(.down, times: delta, gap: 0.6) }
                if delta < 0 { press(.up, times: -delta, gap: 0.6) }
                pause(0.8)
                settleFocusOnTargetRow()
                return
            }
            // Hop to the LAST row whose label is unique in this capture (so it is re-findable).
            let labels = r.map { $0[0].label }
            guard let hop = (0..<r.count).reversed().first(where: { i in i > from && labels.filter { $0 == labels[i] }.count == 1 }) else { break }
            press(.down, times: hop - from, gap: 0.6)
            anchorLabel = labels[hop]
            pause(0.8)
        }
        XCTFail("row '\(targetLabelPrefix)…' never materialised in the pane")
    }

    /// Reads a `SettingsToggleRow`'s On/Off state, tolerating either accessibility shape this
    /// build produces for the SAME control (beta.15 §C5, confirmed via `app.debugDescription`):
    /// a fully-materialized `Toggle` reports plain `.value` "On"/"Off" with a bare title `.label`;
    /// an outer List `Cell` instead composes everything into `.label` as "Title, …, On"/"…, Off"
    /// with no usable `.value`. nil when neither shape is recognized (caller should treat that as
    /// "unknown", not silently OFF).
    private func toggleState(_ element: XCUIElement) -> Bool? {
        // Revamp (D11 V1): the switch-styled row is a Button carrying `.accessibilityValue("On"/"Off")`
        // plus the toggle trait, so the value can surface on a Button, a Cell or a Switch, and a
        // Switch-typed element may report "1"/"0". Accept all of them.
        if let value = element.value as? String {
            if value == "On" || value == "1" { return true }
            if value == "Off" || value == "0" { return false }
        }
        if let number = element.value as? NSNumber, element.elementType == .switch || element.elementType == .toggle {
            return number.boolValue
        }
        let label = element.label
        if label.hasSuffix(", On") { return true }
        if label.hasSuffix(", Off") { return false }
        return nil
    }

    /// Every element whose label starts with `labelPrefix` (the Cell, the Button / Switch, the bare
    /// StaticText — the same row surfaces several times), scanned for a readable On/Off state:
    /// a real `.value` first, then a Cell's composed ", On"/", Off" label. nil when none is readable.
    private func toggleState(app: XCUIApplication, labelPrefix: String) -> Bool? {
        let matches = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label BEGINSWITH %@", labelPrefix))
            .allElementsBoundByIndex
        for e in matches {
            if let value = e.value as? String, ["On", "Off", "1", "0"].contains(value) {
                return value == "On" || value == "1"
            }
        }
        for e in matches { if let state = toggleState(e) { return state } }
        return nil
    }

    /// State-aware toggle: walks to the `SettingsToggleRow` whose label starts with
    /// `labelPrefix` and presses Select ONLY if its "On ·"/"Off ·" subtitle disagrees with
    /// `on`. Idempotent, so a re-run after a failed run cannot invert leftover state. Asserts
    /// the resulting label loudly. Precondition/postcondition as `walkToRowByTreeIndex`.
    private func ensureToggleRow(_ app: XCUIApplication, labelPrefix: String, on: Bool, sidebarMaxX: CGFloat, category: String) throws {
        // beta.15 §C5: SettingsToggleRow is now a real `Toggle` whose resolved element type is
        // ambiguous between legacy `.switch` and modern `.toggle` on this SDK, not the old
        // hand-rolled `.button` — see focusedButton's comment for how this was diagnosed.
        // `descendants(matching: .any)` sidesteps the type-scoped query entirely.
        //
        // The row surfaces THREE times under one label (dumped 2026-08-25, not guessed): the
        // wrapping `Cell` (composed label ending ", On"/", Off", no usable `.value`), the `Switch`
        // (`.value` "On"/"Off"), and a bare `StaticText` carrying NEITHER. `firstMatch` could
        // return any of them, and the old `toggleState(...) ?? false` turned "unreadable" into
        // "Off" — a silent wrong answer that pressed Select on a toggle it had not actually read.
        // Scan the candidates instead, prefer the one with a real value, and treat unreadable as
        // a loud failure.
        func readState() -> Bool? { toggleState(app: app, labelPrefix: labelPrefix) }
        func describeCandidates() -> String {
            app.descendants(matching: .any)
                .matching(NSPredicate(format: "label BEGINSWITH %@", labelPrefix))
                .allElementsBoundByIndex
                .map { "t\($0.elementType.rawValue):v=<\(String(describing: $0.value))>:l=<\($0.label.suffix(16))>" }
                .joined(separator: " | ")
        }

        try walkToRowByTreeIndex(app, targetLabelPrefix: labelPrefix, sidebarMaxX: sidebarMaxX, category: category)
        guard let before = readState() else {
            XCTFail("toggle '\(labelPrefix)' state unreadable — candidates: \(describeCandidates())")
            return
        }
        if before != on {
            // ui-legs: the walk's post-condition is checked here, not assumed: Select only on the
            // row. The walk can finish one row past the target onto a picker row whose focused Cell
            // has no label (first full run: on "Edge" under Card Depth), so nudge toward the row by
            // frame, one press at a time, reading focus after each.
            for _ in 0..<4 {
                guard let direction = settingsRowNudge(app, labelPrefix) else { break }
                remote.press(direction)
                pause(0.7)
            }
            try pressVerified(app, "toggle_\(labelPrefix)", when: { settingsRowHasFocus(app, labelPrefix) })
            pause(1.5)
        }
        guard let after = readState() else {
            XCTFail("toggle '\(labelPrefix)' state unreadable after the press — candidates: \(describeCandidates())")
            return
        }
        XCTAssertEqual(after, on, "toggle '\(labelPrefix)' did not end up \(on ? "ON" : "OFF") (was \(before)) — candidates: \(describeCandidates())")
    }

    /// The deepest focused element and the control of the Settings row whose label starts with
    /// `labelPrefix` (a Cell, Button, Switch or Toggle; section headers are text and never match),
    /// from one snapshot.
    private func settingsRowFrames(_ app: XCUIApplication, _ labelPrefix: String) -> (focused: XCUIElementSnapshot?, row: XCUIElementSnapshot?) {
        guard let root = try? app.snapshot() else { return (nil, nil) }
        var focused: XCUIElementSnapshot?
        var row: XCUIElementSnapshot?
        let rowTypes: [XCUIElement.ElementType] = [.cell, .button, .switch, .toggle]
        func walk(_ node: XCUIElementSnapshot) {
            if node.hasFocus { focused = node }
            if row == nil, rowTypes.contains(node.elementType), node.label.hasPrefix(labelPrefix), node.frame.height > 0 { row = node }
            node.children.forEach(walk)
        }
        walk(root)
        return (focused, row)
    }

    /// ui-legs: whether the Settings row `labelPrefix` holds focus — the deepest focused element's
    /// label starts with it, or that element sits on the row (same vertical centre ±14 pt; a row's
    /// focus can sit on a Cell with no label).
    private func settingsRowHasFocus(_ app: XCUIApplication, _ labelPrefix: String) -> Bool {
        let frames = settingsRowFrames(app, labelPrefix)
        guard let focused = frames.focused else { return false }
        if focused.label.hasPrefix(labelPrefix) { return true }
        guard let row = frames.row else { return false }
        return abs(focused.frame.midY - row.frame.midY) < 14
    }

    /// ui-legs: the D-pad press that moves focus toward the Settings row `labelPrefix` (Up when focus
    /// sits below it), or nil when it already holds focus or either frame is unreadable.
    private func settingsRowNudge(_ app: XCUIApplication, _ labelPrefix: String) -> XCUIRemote.Button? {
        if settingsRowHasFocus(app, labelPrefix) { return nil }
        let frames = settingsRowFrames(app, labelPrefix)
        guard let focused = frames.focused, let row = frames.row else { return nil }
        return focused.frame.midY > row.frame.midY ? .up : .down
    }

    // MARK: - Home "Upcoming" row (next airing episodes of followed shows)

    /// The Upcoming row renders under Continue Watching with one card per followed show carrying
    /// an S00E00 code and a TODAY / TOMORROW / IN N DAYS pill, and selecting a card pushes the
    /// show's Detail page. Data-dependent: the signed-in profile must follow a show with an
    /// episode inside the 14-day horizon — if the row never appears the test SKIPS loudly (not
    /// a vacuous pass); if it appears its cards must carry the badges.
    func test34UpcomingRow() throws {
        let app = launchToHome(forceFreshLaunch: true)
        press(.up, times: 6, gap: 0.5)
        press(.down, times: 1)
        pause(2)

        // Cards are NavigationLinks whose composed label carries the badges — the row's own
        // signature (the title alone can be in the tree a row early: the LazyVStack mounts the
        // next row while the previous one is focused, more so in pinned mode).
        let badgePredicate = NSPredicate(
            format: "label MATCHES[c] '.*S[0-9]{2}E[0-9]{2}.*' AND (label CONTAINS[c] 'TODAY' OR label CONTAINS[c] 'TOMORROW' OR label MATCHES[c] '.*IN [0-9]+ DAYS.*')"
        )
        let title = app.staticTexts["Upcoming"]
        let badgeCards = app.buttons.matching(badgePredicate)
        let badgeCard = badgeCards.firstMatch

        // Walk down one row at a time until a badge card HOLDS focus — ANY of them: vertical
        // focus travel keeps the column, so entering the row from CW's 4th card lands on the
        // row's 4th card (26.5 runtime reports focus; on 27.0 `hasFocus` never reads true —
        // fall back to "title + card exist" like the other existence-driven walks). CW sits
        // above; catalog rows below.
        var downs = 0
        var cardFocused = false
        var mounted = false
        while downs < 9 {
            press(.down, times: 1)
            downs += 1
            pause(1.0)
            if badgeCards.allElementsBoundByIndex.contains(where: { $0.hasFocus }) { cardFocused = true; break }
            // 27.0-runtime fallback (no focus reports): the row mounts one step before focus
            // reaches it (it is the row after the one focused), so stop at the first step where
            // it exists and take exactly one more Down — never walk on past it.
            if title.exists && badgeCard.exists { mounted = true; break }
        }
        if !cardFocused {
            guard mounted else {
                shot(app, "34_no_upcoming_row")
                throw XCTSkip("no Upcoming row within \(downs) rows — does the profile follow a show airing in the next 14 days?")
            }
            press(.down, times: 1)
            pause(1.0)
        }
        pause(1.5)
        shot(app, "34a_upcoming_row")
        XCTAssertTrue(badgeCard.exists, "no Upcoming card with an S00E00 code + air-date pill in the tree")

        // Select → the show's Detail page (a pushed screen: the root tab bar leaves the tree's
        // visible band). Menu pops back. ui-legs: only while an Upcoming card reads focused.
        try pressVerified(app, "34_upcoming_card", when: { badgeCards.allElementsBoundByIndex.contains { $0.hasFocus } })
        pause(4)
        shot(app, "34b_detail_from_upcoming")
        let homeTab = app.buttons["Home"]
        XCTAssertTrue(!homeTab.exists || homeTab.frame.minY <= 0, "selecting an Upcoming card should push Detail (tab bar off-screen)")
        remote.press(.menu)
        pause(2)
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - Self-hosted server discovery (review step, non-destructive)

    /// Settings → Account & Profiles → "Connect to a Self-Hosted Server" → type the URL of a
    /// loopback stub serving `/.well-known/nuvio` → "Check Server" → the REVIEW step must show
    /// the discovered backend. Also exercises the typed-error path (the official host is
    /// refused with the "already selected" copy) and that Back returns to the entry step.
    /// DELIBERATELY never presses "Connect to This Server" — a switch signs the account out
    /// and wipes local data on the signed-in sim; the destructive half lives in
    /// `ScratchServerSwitchTests` (scratch-device only).
    func test35ServerDiscoveryReview() throws {
        // ui-legs (2026-10-22): this leg walks and selects rows of the Account & Profiles pane on
        // the signed-in fixture, which a blind run must never touch. Opt-in only.
        guard ProcessInfo.processInfo.environment["NUVIO_ACCOUNT_ROWS"] == "1" else {
            throw XCTSkip("walks Account & Profiles rows — set TEST_RUNNER_NUVIO_ACCOUNT_ROWS=1 to run it deliberately")
        }
        let stub = DiscoveryStubServer(document: .init(emailPasswordAuth: true, tvLogin: false))
        try stub.start()
        defer { stub.stop() }

        let app = launchToHome(forceFreshLaunch: true)
        // Revamp: "Account & Services" split into "Account & Profiles" (Account, Server, Remote
        // Setup) and "Services"; the Server section lives in the former.
        XCTAssertTrue(openSettingsCategory(app, named: "Account & Profiles"), "Settings › Account & Profiles pane did not open")
        let sidebarX: CGFloat = 0 // revamp: no sidebar; every pane cell is a row
        shot(app, "35a_account_pane")
        // The FA87 guest fixture runs an anonymous session: the Account section then offers
        // "Sign In to Nuvio" instead of "Sign Out". Record which, so the closing check asserts the
        // session the test STARTED with is untouched (signed in stays signed in, guest stays guest).
        let signOutRow = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Sign Out'")).firstMatch
        let signInRow = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Sign In to Nuvio'")).firstMatch
        _ = signOutRow.waitForExistence(timeout: 4) || signInRow.waitForExistence(timeout: 2)
        let startedSignedIn = signOutRow.exists
        let startedAsGuest = !startedSignedIn && signInRow.exists

        // The Server section sits right under Account (the "Server" value row is not focusable,
        // so the link row is one Down from Sign In / Sign Out); walk there by tree index.
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Connect to a Self-Hosted Server", sidebarMaxX: sidebarX, category: "Account & Profiles")
        let connectRow = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Connect to a Self-Hosted Server'")).firstMatch
        guard connectRow.exists else { XCTFail("Server section row missing from Account & Profiles"); return }
        try pressVerified(app, "35_connect_row", when: { focusedButton(app)?.label.hasPrefix("Connect to a Self-Hosted Server") == true })
        pause(1.5)

        let urlField = app.textFields["server.url"]
        guard urlField.waitForExistence(timeout: 6) else {
            shot(app, "35x_no_cover")
            XCTFail("ServerConnectionView cover did not appear")
            return
        }
        shot(app, "35b_server_enter")

        // 1) Negative path: the official host is refused with a typed error.
        func enterUrl(_ text: String) -> Bool {
            if !urlField.hasFocus { _ = moveFocus(.up, until: urlField, max: 6) }
            guard pressIfVerified(app, "35_url_field", when: { urlField.hasFocus }) else { return false }
            pause(2) // full-screen keyboard
            // Clear anything pre-filled (a custom server's discovery base is pre-filled when
            // one is active; on the official sim it is empty) — select-all isn't available on
            // the tvOS keyboard, so only proceed when the field is empty.
            let typed = typeOnKeyboard(app, text)
            remote.press(.menu) // commit + dismiss the keyboard (the typed text stays in the field)
            pause(1.5)
            return typed
        }
        guard enterUrl("https://api.nuvio.tv") else {
            XCTFail("could not type into the server URL field (keyboard not driveable)")
            return
        }
        let check = app.buttons["server.check"]
        guard check.waitForExistence(timeout: 4) else { XCTFail("Check Server button missing"); return }
        // Down from the field can land on either button of the row (focus-engine geometry);
        // glass buttons don't reliably report focus, so pin it: Down, then Left twice (Check
        // Server is the leftmost control of the row, Left past it is a no-op).
        func focusCheckServer() { press(.down, times: 1); press(.left, times: 2, gap: 0.5) }
        focusCheckServer()
        try pressVerified(app, "35_check_server", when: { hasFocusByFrame(app, check) })
        pause(2)
        let officialError = app.staticTexts.matching(NSPredicate(format: "label CONTAINS[c] %@", "official server")).firstMatch
        XCTAssertTrue(officialError.waitForExistence(timeout: 8), "typing the official host must surface the 'official server' discovery error")
        shot(app, "35c_official_refused")

        // 2) Happy path against the loopback stub. The field still holds the official URL —
        // Menu-commit keeps the text — so re-open the keyboard and replace it: tvOS keyboards
        // have a clear ("Clear") key; fall back to appending if clearing isn't reachable.
        if !urlField.hasFocus { _ = moveFocus(.up, until: urlField, max: 6) }
        try pressVerified(app, "35_url_field_again", when: { urlField.hasFocus })
        pause(2)
        let clearKey = app.keys["Clear"]
        if clearKey.waitForExistence(timeout: 2) {
            if !clearKey.hasFocus { _ = moveFocus(.right, until: clearKey, max: 14) || moveFocus(.down, until: clearKey, max: 6) }
            if clearKey.hasFocus { remote.press(.select); pause(0.5) }
        }
        let value = (urlField.value as? String) ?? ""
        if !value.isEmpty && value != "https://backend.example.com" {
            // Could not clear; delete character by character via the hardware-keyboard path.
            for _ in 0..<value.count { app.typeText(XCUIKeyboardKey.delete.rawValue) }
            pause(0.5)
        }
        _ = typeOnKeyboard(app, stub.origin)
        remote.press(.menu)
        pause(1.5)
        let entered = (urlField.value as? String) ?? ""
        guard entered.contains("127.0.0.1") else {
            shot(app, "35x_url_not_entered")
            XCTFail("stub URL not entered (field value = \(entered))")
            return
        }
        focusCheckServer()
        try pressVerified(app, "35_check_server_stub", when: { hasFocusByFrame(app, check) })

        let reviewTitle = app.staticTexts["server.review"]
        guard reviewTitle.waitForExistence(timeout: 20) else {
            shot(app, "35x_no_review")
            XCTFail("review step never appeared — stub saw \(stub.requestLog)")
            return
        }
        shot(app, "35d_server_review")
        let backend = app.staticTexts["server.backend"]
        XCTAssertTrue(backend.exists && backend.label.contains("127.0.0.1:\(stub.port)"), "review must show the discovered backend (got \(backend.exists ? backend.label : "nil"))")
        XCTAssertTrue(app.buttons["server.connect"].exists, "Connect to This Server must be offered")
        XCTAssertTrue(stub.requestLog.contains("GET /.well-known/nuvio"), "the app must have fetched the discovery document (log: \(stub.requestLog))")
        // tv_login=false → the review must say QR sign-in is not available.
        XCTAssertTrue(app.staticTexts["Not available"].exists, "QR sign-in capability must read Not available for a tv_login=false document")

        // Back → entry step again (no switch happened).
        let back = app.buttons["Back"]
        if back.exists {
            // Back is the rightmost control of the review's button row.
            press(.down, times: 8, gap: 0.4)
            press(.right, times: 2, gap: 0.5)
            try pressVerified(app, "35_back", when: { hasFocusByFrame(app, back) })
            pause(1.5)
            XCTAssertTrue(urlField.waitForExistence(timeout: 5), "Back must return to the URL entry step")
        }
        shot(app, "35e_back_to_enter")
        remote.press(.menu) // dismiss the cover
        pause(1.5)
        XCTAssertTrue(app.state == .runningForeground)
        // Session untouched: the Account & Profiles pane's Sign Out row (signed-in fixture) or
        // Sign In to Nuvio row (guest fixture) must still be around.
        if startedSignedIn {
            XCTAssertTrue(signOutRow.waitForExistence(timeout: 6), "the non-destructive flow must leave the account signed in")
        } else if startedAsGuest {
            XCTAssertTrue(signInRow.waitForExistence(timeout: 6), "the non-destructive flow must leave the guest session as it was (Sign In to Nuvio row gone)")
            throw XCTSkip("the fixture is an anonymous guest session (Account offers \"Sign In to Nuvio\"), so the signed-in half of this check cannot run; the discovery review flow and the guest-session check above did run")
        } else {
            throw XCTSkip("could not tell whether the fixture started signed in (neither Sign Out nor Sign In to Nuvio was found in Account & Profiles)")
        }
    }


    // MARK: - BUG-58: theme swatch label must stay legible while focused

    /// BUG-58 (beta.11 regression from the BUG-50 sweep): the focused theme swatch's name was
    /// painted `onFocusPlatter` (near-black) on the assumption that the `.borderless` swatch
    /// button draws the white system focus platter. It doesn't — the label landed straight on
    /// the dark pane and vanished ("Amber" disappears while it has focus; Christian's device
    /// clip, 2026-08-16). This walks focus onto a swatch and MEASURES the label band under it in
    /// the screenshot: it must contain bright (textPrimary-class) pixels. Pre-fix the band's
    /// brightest pixel was the pane background (~0.05 luma); post-fix it is the label (~0.9).
    /// Skips (loudly) if the swatch never reports focus (tvOS 27.0 runtime gotcha) rather than
    /// passing vacuously.
    func test26ThemeSwatchFocusedLabelLegible() throws {
        let app = launchToHome()
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")

        // Violet is neither the account's selected theme (Ocean) nor an edge swatch, so its
        // at-rest label is textSecondary and the focused read is purely the isFocused branch.
        let violet = app.buttons["Violet"]
        if !moveFocus(.right, until: violet, max: 8) { _ = moveFocus(.left, until: violet, max: 8) }
        guard violet.exists, violet.hasFocus else {
            throw XCTSkip("Violet swatch never reported focus — cannot measure the focused label")
        }
        pause(1) // let the focus lift + label color animation settle
        let screenshot = XCUIScreen.main.screenshot()
        let attachment = XCTAttachment(screenshot: screenshot)
        attachment.name = "26a_violet_swatch_focused"
        attachment.lifetime = .keepAlways
        add(attachment)

        // Label band = the bottom third of the swatch button (circle 56pt + caption below it),
        // inset horizontally so the neighbouring swatches' labels never leak in.
        let frame = violet.frame
        let band = CGRect(
            x: frame.minX + frame.width * 0.15,
            y: frame.minY + frame.height * 0.62,
            width: frame.width * 0.70,
            height: frame.height * 0.36
        )
        let stats = try lumaStats(in: screenshot.image, pointRect: band, windowSize: app.frame.size)
        let report = XCTAttachment(string: "band=\(band) max=\(stats.max) brightFraction=\(stats.brightFraction)")
        report.name = "26b_label_band_luma"
        report.lifetime = .keepAlways
        add(report)
        print("[BUG58] focused Violet label band: max luma \(stats.max), bright fraction \(stats.brightFraction)")
        XCTAssertGreaterThan(
            stats.max, 0.7,
            "focused swatch label is not legible — brightest pixel under the focused swatch is \(stats.max) (BUG-58 regression: label painted platter-black on the dark pane)"
        )
        XCTAssertGreaterThan(
            stats.brightFraction, 0.005,
            "focused swatch label band has almost no bright pixels (\(stats.brightFraction))"
        )
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-65: Appearance toggle rows must keep dark text on the focus platter

    /// BUG-65 (beta.13, u/mrStevenx3's review video t=133.5): on HIS DEVICE the focused "Anneau
    /// de focus couleur d'accent" row renders as a white platter with near-invisible light
    /// title/subtitle. Calibration finding (2026-08-20, three sim runs): the 26.5 SIM does NOT
    /// reproduce the white-out — the focused row renders dark-on-platter here in every run,
    /// measuring a dark-pixel fraction of ~0.013 (the title is a thin line in a wide platter
    /// band). So this guard's job in the sim is regression-catching only: a healthy row measures
    /// ≥ ~0.013 dark; a white-out measures ≈ 0. The threshold sits between the two. Toggle rows
    /// never report `hasFocus` on this runtime (beta.13 harness lesson), so the probe keys off
    /// the measured platter instead and skips loudly if no platter is ever seen.
    func test36AppearanceToggleRowFocusedContrast() throws {
        let app = launchToHome()
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")

        // beta.15 §C5: real `Toggle` = `.switch` element, not `.button`.
        let ringRow = app.descendants(matching: .any).matching(
            NSPredicate(format: "label CONTAINS[c] %@", "Accent Focus Ring")
        ).firstMatch
        guard ringRow.waitForExistence(timeout: 6) else {
            throw XCTSkip("Accent Focus Ring row never appeared — pane navigation failed")
        }

        // Walk down from the swatch row toward the toggle rows, measuring the ring row's band at
        // each rest. The focused step is the one where the band's mean luma jumps (white platter).
        var platterSeen = false
        var worstDarkFraction = 1.0
        for step in 0..<6 {
            if step > 0 { press(.down, times: 1) }
            pause(1)
            guard ringRow.exists else { break }
            let frame = ringRow.frame
            let band = frame.insetBy(dx: frame.width * 0.05, dy: frame.height * 0.12)
            let profile = try lumaProfile(in: XCUIScreen.main.screenshot().image, pointRect: band, windowSize: app.frame.size)
            print("[BUG65] step \(step): ring row band mean=\(profile.mean) dark=\(profile.darkFraction) bright=\(profile.brightFraction)")
            if profile.mean > 0.55 {
                platterSeen = true
                worstDarkFraction = min(worstDarkFraction, profile.darkFraction)
                let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
                shot.name = "36_ring_row_platter_step\(step)"
                shot.lifetime = .keepAlways
                add(shot)
            }
        }
        guard platterSeen else {
            throw XCTSkip("the ring row never showed a focus platter — focus walk missed it; cannot measure")
        }
        XCTAssertGreaterThan(
            worstDarkFraction, 0.004,
            "focused Appearance toggle row is white-on-white: platter present but only \(worstDarkFraction) of the band is dark label-class pixels (BUG-65; a legible row measures ~0.013)"
        )
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// Mean luma plus dark (<0.35) and bright (>0.7) pixel fractions inside `pointRect`.
    /// Same coordinate/scaling contract as `lumaStats`.
    private func lumaProfile(in image: UIImage, pointRect: CGRect, windowSize: CGSize) throws -> (mean: Double, darkFraction: Double, brightFraction: Double) {
        guard let cg = image.cgImage, windowSize.width > 0 else {
            throw XCTSkip("screenshot has no CGImage / zero window size")
        }
        let scale = CGFloat(cg.width) / windowSize.width
        let px = CGRect(
            x: pointRect.minX * scale, y: pointRect.minY * scale,
            width: pointRect.width * scale, height: pointRect.height * scale
        ).integral.intersection(CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard !px.isEmpty, let cropped = cg.cropping(to: px) else {
            throw XCTSkip("band \(pointRect) is off-screen")
        }
        let w = cropped.width, h = cropped.height
        var buffer = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(
            data: &buffer, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { throw XCTSkip("could not build a bitmap context") }
        ctx.draw(cropped, in: CGRect(x: 0, y: 0, width: w, height: h))
        var total = 0.0
        var dark = 0
        var bright = 0
        for i in stride(from: 0, to: buffer.count, by: 4) {
            let l = (0.2126 * Double(buffer[i]) + 0.7152 * Double(buffer[i + 1]) + 0.0722 * Double(buffer[i + 2])) / 255.0
            total += l
            if l < 0.35 { dark += 1 }
            if l > 0.7 { bright += 1 }
        }
        let count = Double(w * h)
        return (total / count, Double(dark) / count, Double(bright) / count)
    }

    /// Max relative luma and the fraction of pixels above 0.7 luma inside `pointRect` (in the
    /// app window's point space) of a full-screen screenshot. Scales points→pixels from the
    /// screenshot/window width ratio (sim screenshots are exactly 2 px/pt).
    private func lumaStats(in image: UIImage, pointRect: CGRect, windowSize: CGSize) throws -> (max: Double, brightFraction: Double) {
        guard let cg = image.cgImage, windowSize.width > 0 else {
            throw XCTSkip("screenshot has no CGImage / zero window size")
        }
        let scale = CGFloat(cg.width) / windowSize.width
        let px = CGRect(
            x: pointRect.minX * scale, y: pointRect.minY * scale,
            width: pointRect.width * scale, height: pointRect.height * scale
        ).integral.intersection(CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard !px.isEmpty, let cropped = cg.cropping(to: px) else {
            throw XCTSkip("label band \(pointRect) is off-screen")
        }
        let w = cropped.width, h = cropped.height
        var buffer = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(
            data: &buffer, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { throw XCTSkip("could not build a bitmap context") }
        ctx.draw(cropped, in: CGRect(x: 0, y: 0, width: w, height: h))
        var maxLuma = 0.0
        var bright = 0
        for i in stride(from: 0, to: buffer.count, by: 4) {
            let l = (0.2126 * Double(buffer[i]) + 0.7152 * Double(buffer[i + 1]) + 0.0722 * Double(buffer[i + 2])) / 255.0
            if l > maxLuma { maxLuma = l }
            if l > 0.7 { bright += 1 }
        }
        return (maxLuma, Double(bright) / Double(w * h))
    }

    /// The trailing SeeAllCard as an element query. Its composed accessibility label is NOT the
    /// bare string "See All" (the card's empty caption-alignment slot joins in), so an exact
    /// `app.buttons["See All"]` subscript never matches on any runtime — every earlier "green"
    /// that gated on it was skipping (Codex round 1's vacuous-pass finding).
    private func seeAllCard(_ app: XCUIApplication) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", "See All")).firstMatch
    }

    /// Walks Right until `element` exists in the accessibility tree (a lazily-mounted trailing
    /// card materializes only as focus nears it), pressing at most `max` times. Deliberately NOT
    /// focus-driven — see test23's comment on tvOS 27.0 focus reporting.
    @discardableResult
    private func walkRightUntilExists(_ element: XCUIElement, max: Int) -> Bool {
        if element.exists { return true }
        for _ in 0..<max {
            remote.press(.right)
            pause(0.6)
            if element.exists { return true }
        }
        return false
    }

    // MARK: - trailer_playback_location: hero vs poster

    /// `trailer_playback_location` (`HomeView.swift`'s `@AppStorage` key, default "poster") picks
    /// WHERE "Trailers on Focus" plays a focused title's trailer: the classic poster morph
    /// (unchanged pre-existing behavior, covered by test01), or the pinned hero backdrop —
    /// `heroFocusTrailerMode` only engages the hero surface when the container is actually
    /// pinned (`-hero_nuvio_style YES`, same as test22/test31), so that argument travels with
    /// both legs here.
    ///
    /// Reuses `TrailerSoakTests`' deterministic-row-geometry recipe (forced smoke video id,
    /// `-home_upcoming_row_enabled NO` so the down×4 walk to the first movies row is the same
    /// pre-Upcoming layout test01/TrailerSoakTests' walks were written against — those run
    /// UNPINNED; the pinned variant of the same walk is validated here, not by that precedent —
    /// plus the location knob. Both
    /// legs are fresh launches (`forceFreshLaunch: true`, same rationale as test20/22/31) so
    /// neither inherits the other's focus/dwell state.
    ///
    /// `debug_hero`'s two appended fields (HomeView.swift) are the oracle: `tloc=h|p` is the
    /// trailer location the rows are actually rendering under, `hph=idle|dwell|exp|play` the
    /// hero trailer model's live phase (see `debugHeroTrailerPhase`). Hero location must show
    /// `tloc=h` and the model advancing past idle; poster location must show `tloc=p` and the
    /// pre-existing 16:9 morph on the focused card.
    func test37TrailerLocationHero() throws {
        // Same known bar-free trailer id TrailerSoakTests.smokeVideoId forces (duplicated, not
        // shared — see TrailerSoakTests' type doc on why cross-file test helpers stay copied).
        let smokeVideoId = "rNZ0xKaCdus"
        func heroLocationArguments(_ location: String) -> [String] {
            [
                "-inline_trailers_enabled", "YES",
                "-debug.trailerProbe", "YES",
                "-debug.trailerSmokeVideoId", smokeVideoId,
                // Deterministic row geometry (TrailerSoakTests' trick): removes the Upcoming row
                // so the down×4 walk below has a stable target.
                "-home_upcoming_row_enabled", "NO",
                "-trailer_playback_location", location,
                "-hero_nuvio_style", "YES",
                // Codex gate r2: the hero leg's `hph` oracle must be the FOCUS-driven claimant
                // (`heroFocusTrailerActive`), never FEAT-25's carousel autoplay — a sim whose
                // stored settings have Autoplay Hero Trailer on would otherwise satisfy the
                // phase assertion with the carousel's own attempt. Forced off for both legs.
                "-hero_trailer_autoplay", "NO",
                // beta.19-rc1 verdict (M3/M4): the baseline below must land inside the dwell, so the
                // start delay is pinned to the legacy ~1 s-from-focus value (a fixed N counts from
                // focus, never before the rows stop; Automatic would be rest + 1 s).
                "-trailer_start_delay", "1",
            ]
        }

        /// Walks down×4 to the first movies row (test01/TrailerSoakTests' walk, run pinned
        /// here), snapshots the row's resting geometry, then polls through the dwell + resolve +
        /// morph window and returns the PEAK rightward displacement of the focused card's row
        /// neighbours plus the debug_hero probe.
        ///
        /// Why neighbours, not the focused card (sim runs 2/3, 2026-08-21): the focused Button's
        /// AX frame stays at its resting portrait width through a morph that the screenshots
        /// (and `[TrailerPipeline] claimPlayback`) prove fired — the card body is
        /// `accessibilityHidden`, so the Button's reported frame doesn't follow the tile. What
        /// the morph DOES move is everything to its right: the rest of the row slides over by
        /// the landscape−portrait delta (~170pt). That displacement is the oracle. Peak, not
        /// final, so a morph that fired and then COLLAPSED (Codex pre-commit round 5) still
        /// registers.
        func measureDwell(_ app: XCUIApplication, _ tag: String) throws -> (before: CGFloat, peak: CGFloat, probe: String) {
            // Upcoming row forced off (see heroLocationArguments), so this is the pre-Upcoming
            // row geometry test01/TrailerSoakTests' down×4 walks were written against.
            press(.down, times: 3)
            remote.press(.down)
            pause(0.3) // focus-engine settle only — the baseline MUST land inside the 1.0s dwell
            // ONE baseline read, immediately after the final press: the focused card AND its row
            // neighbours from the same `snapshot()`. A separate `focusedButton` sweep here took
            // long enough (plus the press gap) to straddle the dwell, so the "resting" geometry
            // was already mid-morph (sim run 5). Snapshot first, judge the snapshot after.
            let baseline = buttonSnapshots(app)
            guard let beforeFrame = baseline.first(where: { $0.hasFocus })?.frame else {
                throw XCTSkip("no focused element reported before dwell (27.0 runtime never reports hasFocus)")
            }
            guard beforeFrame.width > 80, beforeFrame.height > beforeFrame.width else {
                throw XCTSkip("focused element before dwell is not a resting portrait poster — frame=\(beforeFrame)")
            }
            /// The focused card's row neighbours to its right: same vertical band, further along.
            /// The band follows the focused card's position IN THAT SAME SNAPSHOT (sim run 6: the
            /// baseline lands while the row is still sliding up into place — focused y=711 vs a
            /// 648 rest — so a band anchored to the baseline's midY rejected every later
            /// neighbour). Only minX feeds the oracle, and that is scroll-independent.
            func neighbourMinXs(_ snaps: [(frame: CGRect, hasFocus: Bool)]) -> [CGFloat] {
                let anchor = snaps.first(where: { $0.hasFocus })?.frame ?? beforeFrame
                return snaps.compactMap { b -> CGFloat? in
                    let f = b.frame
                    guard abs(f.midY - anchor.midY) < 20, f.minX > anchor.maxX - 1 else { return nil }
                    return f.minX
                }.sorted()
            }
            func neighbourMinXs() -> [CGFloat] { neighbourMinXs(buttonSnapshots(app)) }
            let neighboursBefore = neighbourMinXs(baseline)
            guard let firstNeighbourBefore = neighboursBefore.first else {
                throw XCTSkip("focused poster has no row neighbour to its right — frame=\(beforeFrame)")
            }
            shot(app, "\(tag)_00_before_dwell")
            print("[UX7] \(tag) baseline focused=\(beforeFrame) neighbours=\(neighboursBefore.prefix(3))")

            // Poll the peak at 0.5s through an 8s window (test01's own morph window is 8s+): on
            // this sim the poster morph follows resolution at ~+3.6s after focus.
            var peakShift: CGFloat = 0
            for i in 0..<16 {
                pause(0.5)
                if let firstNeighbour = neighbourMinXs().first {
                    peakShift = max(peakShift, firstNeighbour - firstNeighbourBefore)
                }
                if i == 2 || i == 8 {
                    print("[UX7] \(tag) sample \(i) focused=\(focusedButton(app)?.frame ?? .zero) neighbour=\(neighbourMinXs().first ?? -1) peakShift=\(peakShift)")
                }
                if i == 2 { shot(app, "\(tag)_01_mid_window") }
            }
            shot(app, "\(tag)_02_after_dwell")
            let probe = heroSrcProbe(app, "\(tag)_03_probe")
            return (firstNeighbourBefore, firstNeighbourBefore + peakShift, probe)
        }

        // Leg 1: hero location — the focused poster must NOT morph; the hero backdrop takes the
        // trailer instead.
        let heroApp = launchToHome(extraArguments: heroLocationArguments("hero"), forceFreshLaunch: true)
        let heroResult = try measureDwell(heroApp, "37a_hero")
        XCTAssertLessThanOrEqual(
            heroResult.peak, heroResult.before + 12,
            "row neighbours shifted (poster morph fired) while trailer_playback_location=hero — neighbourMinX before=\(heroResult.before) peak=\(heroResult.peak)"
        )
        XCTAssertTrue(heroResult.probe.contains(" tloc=h"), "trailer_playback_location=hero must set tloc=h on debug_hero, got: \(heroResult.probe)")
        // Codex gate r2: with carousel autoplay forced off above, the only path to a non-idle
        // `hph` is a COMMITTED row focus (`src=f` + a real `fitem`), so prove that focus state
        // exists before reading the phase — otherwise the phase assertion below could not
        // distinguish "the feature worked" from "some other claimant ran".
        XCTAssertTrue(heroResult.probe.contains(" src=f"), "hero leg must have a committed row focus (src=f) driving the hero, got: \(heroResult.probe)")
        XCTAssertFalse(heroResult.probe.contains(" fitem=- "), "hero leg must report the focused item id (fitem=), got: \(heroResult.probe)")

        // debug_hero must also show the hero trailer model took the attempt. Poll a few more
        // samples if the first one is still mid-resolve — same tolerant polling shape test20's
        // src=c/src=f walk uses — preferring the strongest signal (exp/play) but accepting dwell
        // as the floor, matching what TrailerSoakTests' own dwell-play-leave soak treats as the
        // reliably-observable attempt signal on a sim.
        func pollHeroPhase(_ tag: String, initial: String) -> (state: String, reached: Bool) {
            var state = initial
            var reached = state.contains("hph=exp") || state.contains("hph=play")
            if !reached {
                for i in 1...6 {
                    pause(0.5)
                    state = heroSrcProbe(heroApp, "\(tag)_\(i)")
                    if state.contains("hph=exp") || state.contains("hph=play") {
                        reached = true
                        break
                    }
                }
            }
            return (state, reached)
        }
        var (hphState, reachedAttemptPhase) = pollHeroPhase("37a_hero_hph_poll", initial: heroResult.probe)
        // Sim run 1 (2026-08-21): the walk's 0.8s press gap stretched to 2.0s under load on one
        // intermediate card, whose hero attempt (hero mode arms on EVERY committed row focus —
        // Continue Watching cards included) fired its dwell and took the single extraction slot;
        // the destination card's dwell was then `beginExtraction refused` and, by the pipeline's
        // skip-don't-queue design (BUG-46), never retried — `hph=idle` across the whole poll on
        // a correct build. Harden the TEST, not the app: wait out the slot, then re-focus the
        // card (right → left, gaps short enough that the neighbour never dwells) — "leaving and
        // coming back plays it again" is the documented model contract — and judge that second
        // attempt, still requiring the poster not to grow while it runs.
        if !reachedAttemptPhase && !hphState.contains("hph=dwell") {
            print("[UX7] 37a_hero: first attempt idle after poll (refused-slot cadence) — re-focusing")
            pause(3.0) // > the sim's ~2.7s extraction hold, so the slot is free for the retry
            press(.right, gap: 0.3)
            press(.left, gap: 0.3)
            guard let refocused = focusedButton(heroApp) else {
                throw XCTSkip("no focused element reported after the re-focus nudge")
            }
            let retryFrame = refocused.frame
            func retryNeighbourMinX() -> CGFloat? {
                buttonFrames(heroApp).compactMap { f -> CGFloat? in
                    guard abs(f.midY - retryFrame.midY) < 20, f.minX > retryFrame.maxX - 1 else { return nil }
                    return f.minX
                }.min()
            }
            let retryNeighbourBefore = retryNeighbourMinX() ?? -1
            pause(1.4)
            var retryPeakShift: CGFloat = 0
            if let n = retryNeighbourMinX(), retryNeighbourBefore >= 0 { retryPeakShift = max(retryPeakShift, n - retryNeighbourBefore) }
            let retryProbe = heroSrcProbe(heroApp, "37a_hero_retry_probe")
            (hphState, reachedAttemptPhase) = pollHeroPhase("37a_hero_retry_hph_poll", initial: retryProbe)
            if let n = retryNeighbourMinX(), retryNeighbourBefore >= 0 { retryPeakShift = max(retryPeakShift, n - retryNeighbourBefore) }
            XCTAssertLessThanOrEqual(
                retryPeakShift, 12,
                "row neighbours shifted (poster morph fired) on the re-focused attempt while trailer_playback_location=hero — shift=\(retryPeakShift)"
            )
            XCTAssertTrue(hphState.contains(" src=f"), "re-focused hero leg must still report a committed row focus (src=f), got: \(hphState)")
        }
        XCTAssertTrue(
            reachedAttemptPhase || hphState.contains("hph=dwell"),
            "hero trailer model never took the focus attempt (expected hph=exp/play, or at least hph=dwell) — got: \(hphState)"
        )
        XCTAssertTrue(heroApp.state == .runningForeground, "app must survive the hero-location leg")
        heroApp.terminate()
        pause(1.0)

        // Leg 2: poster location (the pre-existing default) — same walk, the poster DOES morph.
        let posterApp = launchToHome(extraArguments: heroLocationArguments("poster"), forceFreshLaunch: true)
        let posterResult = try measureDwell(posterApp, "37b_poster")
        XCTAssertGreaterThan(
            posterResult.peak, posterResult.before + 20,
            "row neighbours never shifted (no poster morph) while trailer_playback_location=poster — neighbourMinX before=\(posterResult.before) peak=\(posterResult.peak)"
        )
        XCTAssertTrue(posterResult.probe.contains(" tloc=p"), "trailer_playback_location=poster must set tloc=p on debug_hero, got: \(posterResult.probe)")
        XCTAssertTrue(posterApp.state == .runningForeground, "app must survive the poster-location leg")
    }

    // MARK: - FEAT-50: Settings root / pane / pop focus graph

    /// Sanity check for the SettingsView.swift / SettingsRootView.swift focus-graph doc comments
    /// (detail-settings-revamp, FEAT-50 "Native Split + Explainer"): Settings opens on the ROOT
    /// list with focus on a category row, Down walks the ten categories to Developer (the last
    /// row), Select pushes a pane, Menu pops back to the root with focus on the category just left,
    /// and Menu at the root (tabs mode) never exits the app straight from the pane.
    func test40SettingsFocusGraph() throws {
        let app = launchToHome(forceFreshLaunch: true)
        // Not `openTab`: its trailing Down (the "step into content" move every other tab needs)
        // overshoots here. The 10-02 evidence capture (`g1-settings-root.png`) shows the Settings
        // tab's Select already landing focus in the root list, so that Down moved focus from
        // Account & Profiles to Services before the default could be read. Walk to the tab and
        // Select by hand; press Down only if focus is still on the tab bar afterwards.
        let tabNames = ["Home", "Search", "Library", "Add-ons", "Settings", "Profile"]
        for _ in 0..<40 {
            if tabNames.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) { break }
            remote.press(.up)
            pause(0.35)
        }
        let settingsTab = app.buttons["Settings"]
        if !moveFocus(.right, until: settingsTab, max: 6) { _ = moveFocus(.left, until: settingsTab, max: 8) }
        try pressVerified(app, "40_settings_tab", when: { settingsTab.exists && settingsTab.hasFocus })
        pause(2)
        if focusedSettingsRootTitle(app) == nil, tabNames.contains(where: { app.buttons[$0].exists && app.buttons[$0].hasFocus }) {
            press(.down, times: 1)
        }
        shot(app, "40a_settings_default_focus")

        // Root on entry: the list and its first category row exist (a cold launch has no path).
        XCTAssertTrue(app.descendants(matching: .any)["settings_root_list"].waitForExistence(timeout: 6),
                      "Settings must open on the root list (settings_root_list)")
        XCTAssertTrue(app.descendants(matching: .any)["settings_category_accountProfiles"].exists,
                      "the root's first category row (settings_category_accountProfiles) must exist on entry")
        XCTAssertEqual(focusedSettingsRootTitle(app), "Account & Profiles",
                       "cold entry must focus the first category (the root's preferred row with no last category)")

        // Down ×9 walks every category to the last one, Developer (headers are not focusable).
        press(.down, times: 9, gap: 0.7)
        pause(0.8)
        shot(app, "40b_root_developer")
        XCTAssertEqual(focusedSettingsRootTitle(app), "Developer", "Down ×9 from Account & Profiles must land on Developer")

        // Up ×1: About.
        press(.up, times: 1)
        pause(0.8)
        XCTAssertEqual(focusedSettingsRootTitle(app), "About", "Up from Developer must land on About")

        // Select pushes the About pane.
        try pressVerified(app, "40_about_row", when: { focusedSettingsRootTitle(app) == "About" })
        pause(1.5)
        shot(app, "40c_about_pane")
        XCTAssertTrue(app.descendants(matching: .any)["settings_pane_about"].waitForExistence(timeout: 4),
                      "Select on About must push settings_pane_about")
        XCTAssertFalse(app.descendants(matching: .any)["settings_root_list"].exists,
                       "the root list must leave the screen while a pane is pushed")

        // About › Support: the seventh row. tvOS cannot open a link, so the explainer swaps its
        // symbol tile for a QR code of the tip-jar address while this row has focus.
        XCTAssertFalse(app.descendants(matching: .any)["settings_explainer_qr"].exists,
                       "no QR code before the Support row has focus")
        press(.down, times: 6, gap: 0.6)
        pause(0.8)
        shot(app, "40c2_about_support_qr")
        XCTAssertEqual(app.staticTexts["settings_explainer_title"].label, "Support",
                       "Down ×6 from Version must land on Support")
        XCTAssertTrue(app.descendants(matching: .any)["settings_explainer_qr"].exists,
                      "the Support row must show its QR code in the explainer")
        press(.up, times: 1)
        pause(0.8)
        XCTAssertFalse(app.descendants(matching: .any)["settings_explainer_qr"].exists,
                       "the QR code must leave when focus moves to another row")

        // Menu pops back to the root, focus on About (pop focus return).
        remote.press(.menu)
        pause(1.5)
        shot(app, "40d_after_menu_pop")
        XCTAssertTrue(app.state == .runningForeground, "Menu from a Settings pane must not exit the app")
        XCTAssertTrue(app.descendants(matching: .any)["settings_root_list"].waitForExistence(timeout: 4),
                      "Menu from the About pane must pop to the root list")
        XCTAssertEqual(focusedSettingsRootTitle(app), "About", "the pop must return focus to the About row")

        // Menu at the root (tabs mode) moves focus to the tab bar; the app must still be up.
        remote.press(.menu)
        pause(1.5)
        shot(app, "40e_after_root_menu")
        XCTAssertTrue(app.state == .runningForeground, "the first Menu at the Settings root must not exit the app")
        XCTAssertTrue(app.buttons["Settings"].exists, "Settings tab bar button must still exist after Menu at the root")
    }

    // MARK: - P-1d: forced no-trailer must never bloom the poster

    /// Inverse of test37TrailerLocationHero's poster leg. `debug.trailerForceNoTrailer`
    /// (`TrailerProbe.forceNoTrailer`, TrailerDebugProbes.swift) makes every title report "no
    /// trailer available" — that knob exists specifically so the never-morph-on-speculation fix
    /// ("a focused poster with nothing to play must never bloom into a landscape tile, even for
    /// ~1s", per its own doc comment) is testable without hunting for a fixture whose TMDB
    /// listing happens to be empty. Reuses test37's neighbour-shift oracle verbatim (the focused
    /// Button's own AX frame never follows the tile — its body is `accessibilityHidden` — so the
    /// row's OTHER cards sliding over by the landscape-portrait delta is what a real morph looks
    /// like; see test37's header comment) but asserts the mirror-image bound: peak shift must stay
    /// ≤ 12pt (test37's own "no morph" threshold) for the WHOLE dwell+resolve window, never
    /// exceeding it, instead of eventually exceeding 20pt.
    func test41NoTrailerNeverMorphsPoster() throws {
        let app = launchToHome(extraArguments: [
            "-inline_trailers_enabled", "YES",
            "-debug.trailerProbe", "YES",
            "-debug.trailerForceNoTrailer", "YES",
            // Deterministic row geometry (test37's trick): removes the Upcoming row so the
            // down×4 walk below has a stable target.
            "-home_upcoming_row_enabled", "NO",
            // beta.19-rc1 verdict (M3/M4): pin the gate to the legacy ~1 s-from-focus start so it
            // fires well inside this test's 10 s window (rest + 3 s ceiling + 1 s at the latest).
            "-trailer_start_delay", "1",
        ], forceFreshLaunch: true)

        // Same down×4 walk as test01/test37 to a resting portrait poster in the first movies row.
        press(.down, times: 3)
        remote.press(.down)
        pause(0.3) // focus-engine settle only — baseline must land inside the would-be 1.0s dwell
        let baseline = buttonSnapshots(app)
        guard let beforeFrame = baseline.first(where: { $0.hasFocus })?.frame else {
            throw XCTSkip("no focused element reported before the dwell window (27.0 runtime never reports hasFocus)")
        }
        guard beforeFrame.width > 80, beforeFrame.height > beforeFrame.width else {
            throw XCTSkip("focused element before the dwell window is not a resting portrait poster — frame=\(beforeFrame)")
        }

        func neighbourMinXs(_ snaps: [(frame: CGRect, hasFocus: Bool)]) -> [CGFloat] {
            let anchor = snaps.first(where: { $0.hasFocus })?.frame ?? beforeFrame
            return snaps.compactMap { b -> CGFloat? in
                let f = b.frame
                guard abs(f.midY - anchor.midY) < 20, f.minX > anchor.maxX - 1 else { return nil }
                return f.minX
            }.sorted()
        }
        func neighbourMinXsNow() -> [CGFloat] { neighbourMinXs(buttonSnapshots(app)) }

        let neighboursBefore = neighbourMinXs(baseline)
        guard let firstNeighbourBefore = neighboursBefore.first else {
            throw XCTSkip("focused poster has no row neighbour to its right — frame=\(beforeFrame)")
        }
        shot(app, "41a_before_dwell")
        print("[P1d] baseline focused=\(beforeFrame) neighbours=\(neighboursBefore.prefix(3))")

        // Poll the peak every 0.5s over a 10s window — comfortably past test37's observed
        // ~3.6s focus→resolve→morph latency on a sim, with no trailer ever able to resolve here.
        var peakShift: CGFloat = 0
        for i in 0..<20 {
            pause(0.5)
            if let firstNeighbour = neighbourMinXsNow().first {
                peakShift = max(peakShift, firstNeighbour - firstNeighbourBefore)
            }
            if i == 4 || i == 12 {
                print("[P1d] sample \(i) neighbour=\(neighbourMinXsNow().first ?? -1) peakShift=\(peakShift)")
                shot(app, "41b_sample_\(i)")
            }
        }
        shot(app, "41c_after_window")

        XCTAssertLessThanOrEqual(
            peakShift, 12,
            "row neighbours shifted (poster morphed) despite debug.trailerForceNoTrailer — the card never should have bloomed with nothing to play. peak shift=\(peakShift)pt, before firstNeighbourMinX=\(firstNeighbourBefore)"
        )
        XCTAssertTrue(app.state == .runningForeground, "app must survive the forced-no-trailer dwell window")
    }

    // MARK: - Seeded collections (beta.19-rc1 verdict, C)

    /// beta.19-rc1 verdict (C, BUG-135): the folder-page seed — one pinned collection with one
    /// folder of two Cinemeta catalogs plus the All tab (three chips). The source's `addonId` is
    /// Cinemeta's manifest id (`CollectionCatalogResolver.kt` also falls back to type + catalog id).
    ///
    /// Gate 2 fix: the folder carries a `heroBackdropUrl` (a stable metahub background) because a
    /// focused folder reaches the Home hero, and so the `debug_hero` probe's `fitem=nuvio-folder://…`
    /// that test69 walks by, only when it has a backdrop or a title logo
    /// (`HomeView.folderHeroPreview`, BUG-38). No `titleLogoUrl`: the folder page must keep its TEXT
    /// title, which test69 reads as a `staticText`. The backdrop is never drawn on the folder page
    /// itself (BUG-38 round three), so it changes nothing test69 measures.
    private static let folderProbeSeedJson = """
    [{"id":"zzfolderprobe-collection","title":"ZZFolderProbe","pinToTop":true,"showAllTab":true,"folders":[{"id":"zzfolderprobe-folder","title":"ZZFolderProbeFolder","hideTitle":false,"heroBackdropUrl":"https://images.metahub.space/background/medium/tt0111161/img","sources":[{"provider":"addon","addonId":"com.linvo.cinemeta","type":"movie","catalogId":"top"},{"provider":"addon","addonId":"com.linvo.cinemeta","type":"series","catalogId":"top"}]}]}]
    """

    /// Home Stage & Strip (P2 §4.3): the folder Rows page fixture. One pinned collection (so its
    /// folder tile is Stage Home's first strip card) with one folder over FOUR sources: three
    /// Cinemeta catalogs, which load, and a missing add-on, which fails at once ("Addon not found")
    /// so the page's removal rule runs (`rows=3 removed=1`). No `titleLogoUrl`, so the folder title
    /// is a staticText inside `folder_stage_logo`. Legs that read it (test104–108) pass
    /// `-folder_layout_grid ""`, which shadows any stored Grid choice (FEAT-71 moved the Layout pick to Settings; test105 drives `-folder_layout_default`),
    /// that choice through the Edit menu; every one re-seeds `"[]"` in its `defer`.
    private static let folderRowsSeedJson = """
    [{"id":"zzfolderrows-collection","title":"ZZFolderRows","pinToTop":true,"showAllTab":true,"folders":[{"id":"zzfolderrows-folder","title":"ZZFolderRowsFolder","hideTitle":false,"heroBackdropUrl":"https://images.metahub.space/background/medium/tt0111161/img","coverImageUrl":"https://images.metahub.space/poster/medium/tt0111161/img","sources":[{"provider":"addon","addonId":"com.linvo.cinemeta","type":"movie","catalogId":"top"},{"provider":"addon","addonId":"com.linvo.cinemeta","type":"series","catalogId":"top"},{"provider":"addon","addonId":"com.linvo.cinemeta","type":"movie","catalogId":"imdbRating"},{"provider":"addon","addonId":"zz.missing.addon","type":"movie","catalogId":"zzmissing"}]}]}]
    """

    /// beta.19-rc1 verdict (C, BUG-135): a fresh launch to Home with `json` imported as the active
    /// profile's collections through the DEBUG-only `-debug.collectionsSeedJsonB64` knob
    /// (`HomeViewModel.applyCollectionsSeedIfRequested`). The import REPLACES and persists the
    /// profile's collections, so a test using this re-seeds `"[]"` in its `defer` (the FA87
    /// fixture has none of its own). No harness guard: the app refuses the seed on a signed-in
    /// cloud account (`[CollectionsSeed] imported=false refused=signedIn`), so the worst case on a
    /// real account is a skipped test, never synced test data. `homeLayout` as `launchToHome`'s
    /// (Classic unless a leg asks for Stage).
    private func launchToHomeWithSeededCollections(_ json: String, extraArguments: [String] = [],
                                                   homeLayout: String? = "classic") -> XCUIApplication {
        let b64 = Data(json.utf8).base64EncodedString()
        return launchToHome(extraArguments: ["-debug.collectionsSeedJsonB64", b64] + extraArguments,
                            forceFreshLaunch: true, homeLayout: homeLayout)
    }


    // MARK: - H-2: the folder page is logo-only, never the parent collection's title

    /// Seeds ONE collection via the DEBUG-only `-debug.collectionsSeedJsonB64` knob
    /// (`HomeViewModel.applyCollectionsSeedIfRequested`, HomeViewModel.swift ~L282-319) with a
    /// distinctive collection title and one folder carrying `heroBackdropUrl` + `titleLogoUrl`
    /// (deliberately unreachable `example.invalid` URLs — RFC 2606 reserved, guaranteed to fail
    /// to load, which is fine: the label FALLBACK logic is what's under test, not artwork
    /// fetching) and `hideTitle: false`.
    ///
    /// H-2 (CollectionsUI.swift ~L573) removed the parent collection's title as a caption above
    /// the folder page's logo — a tvOS-only invention a tester flagged; the folder page is
    /// logo-only now (`FolderHeroTitle(title: model.folderTitle, …)` — always the FOLDER's own
    /// title, verified by reading `FolderDetailViewModel.folderTitle`'s assignments, never the
    /// collection's). That is this test's PRIMARY, strict assertion: the collection title must
    /// never appear as a `staticText` on the folder page.
    ///
    /// Divergence from a literal "never appears anywhere on Home" reading, recorded here because
    /// it materially changes what's asserted: `CollectionRowView` (CollectionsUI.swift ~L64-73,
    /// ~L101-113) renders `Text(collection.title)` as that row's OWN section header — deliberately
    /// and unconditionally, the exact same role `CatalogRowView`'s `section.title` plays for a
    /// catalog shelf. That is correct, desired behavior, not something H-2 (or anything else)
    /// ever removed, and asserting its absence would fail against a correctly working build. The
    /// Home-side assertion below instead checks there is at most ONE on-screen occurrence of the
    /// collection title (the row header, and nothing more) — i.e. it never additionally leaks into
    /// the folder tile itself or the hero overlay, which per `FolderTile`'s and
    /// `HomeView.folderHeroPreview`'s source (both read directly: the tile's fallback caption and
    /// the hero's `name` field are always `folder.title`, never `collection.title`) is the real,
    /// defensible invariant on the Home side.
    ///
    /// Guest-mode requirement: the seed knob's own doc comment says a signed-in session's next
    /// foreground pull may overwrite the import (remote wins) — "use in guest mode". This harness
    /// otherwise always drives the shared, persistently signed-in "Chris" sim (see `launchToHome`),
    /// which has no reachable Continue-as-Guest path; producing a genuinely signed-out container is
    /// a destructive, gated recipe of its own (`ScratchServerSwitchTests.swift`, throwaway sim
    /// only — this harness's own field notes say never sign out on a shared clone). Rather than
    /// force that here, this test detects the fork at runtime and skips loudly with the reason
    /// when Continue-as-Guest isn't reachable, instead of asserting on nothing.
    func test42CollectionTitleNeverLeaksBeyondRowHeader() throws {
        let collectionTitle = "ZZLabelProbe"
        let folderTitle = "ZZLabelProbeFolder"
        let seedJson = """
        [{"id":"zzlabelprobe-collection-1","title":"\(collectionTitle)","folders":[{"id":"zzlabelprobe-folder-1","title":"\(folderTitle)","heroBackdropUrl":"https://example.invalid/zzlabelprobe-backdrop.jpg","titleLogoUrl":"https://example.invalid/zzlabelprobe-logo.png","hideTitle":false}]}]
        """
        let seedB64 = Data(seedJson.utf8).base64EncodedString()

        let app = XCUIApplication()
        app.launchArguments += ["-debug.collectionsSeedJsonB64", seedB64]
        app.launch()

        let chris = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Chris")).firstMatch
        let continueAsGuest = app.buttons["Continue as Guest"]
        guard chris.waitForExistence(timeout: 20) || continueAsGuest.waitForExistence(timeout: 20) else {
            XCTFail("app never reached a profile gate (Chris picker or Welcome) after launch")
            return
        }
        guard !chris.exists else {
            throw XCTSkip("sim is signed in (the shared \"Chris\" profile exists) — the guest-only debug.collectionsSeedJsonB64 seed needs a fresh/signed-out container; see ScratchServerSwitchTests.swift for the destructive, gated recipe that produces one")
        }
        guard continueAsGuest.exists else {
            throw XCTSkip("neither Chris nor Continue as Guest reachable after launch — unexpected profile-gate state, cannot proceed safely")
        }

        // Enter guest mode (ScratchServerSwitchTests.passProfileGate's recipe, trimmed to this
        // test's single path): select Continue as Guest; a brand-new guest needs a profile made
        // via the Add Profile cover (name field on screen), an existing guest instead shows a
        // normal picker tile.
        if !continueAsGuest.hasFocus { _ = moveFocus(.up, until: continueAsGuest, max: 4) }
        try pressVerified(app, "42_continue_as_guest", when: { continueAsGuest.hasFocus })
        pause(3)

        if app.staticTexts["Add Profile"].exists, app.textFields.firstMatch.exists {
            let name = app.textFields.firstMatch
            if !name.hasFocus { _ = moveFocus(.up, until: name, max: 4) }
            try pressVerified(app, "42_name_field", when: { name.hasFocus })
            pause(2)
            app.typeText("Guest")
            pause(0.8)
            remote.press(.menu) // dismisses the keyboard only — the cover itself stays up
            pause(1.5)
            let save = app.buttons["Save"]
            if save.waitForExistence(timeout: 3) {
                if !save.hasFocus { _ = moveFocus(.down, until: save, max: 6) }
                try pressVerified(app, "42_save", when: { save.hasFocus })
                pause(6)
            }
            // ScratchServerSwitchTests' documented finding: the picker stops taking arrow presses
            // once the cover dismisses, while a fresh launch's picker default-focuses the first
            // tile — relaunch (the seed argument re-applies; `didApplyCollectionsSeed` is a fresh
            // static per process) so the profile tile is reliably selectable.
            app.terminate()
            pause(1)
            app.launch()
            pause(10)
        }

        if !app.buttons["Home"].exists {
            // ui-legs: only the guest profile this leg made ("Guest"), read focused; never another tile.
            try pressVerified(app, "42_guest_tile", when: { focusedLabelList(app).contains { $0.contains("Guest") } })
            pause(4)
        }
        guard app.buttons["Home"].waitForExistence(timeout: 30) else {
            throw XCTSkip("never reached Home after entering guest mode — cannot verify the collections seed")
        }
        pause(2) // let the imported collection row mount
        shot(app, "42a_home_after_guest_seed")

        func staticTextCount(equalTo label: String) -> Int {
            app.staticTexts.matching(NSPredicate(format: "label == %@", label)).count
        }

        // Walk down existence-driven (this harness's house rule — the 27.0 runtime never reports
        // `hasFocus`) looking for the seeded row's own header, up to a generous budget since we
        // don't know how many built-in catalog rows sit above it.
        var foundRow = false
        for _ in 0..<20 {
            if app.staticTexts[collectionTitle].exists { foundRow = true; break }
            remote.press(.down)
            pause(0.6)
        }
        guard foundRow else {
            throw XCTSkip("seeded collection row ('\(collectionTitle)') never appeared on Home — cannot verify the label invariants")
        }
        pause(1)
        shot(app, "42b_collection_row_focused")

        let homeCollectionTitleCount = staticTextCount(equalTo: collectionTitle)
        XCTAssertLessThanOrEqual(
            homeCollectionTitleCount, 1,
            "collection title '\(collectionTitle)' appeared \(homeCollectionTitleCount) times on Home — expected at most 1 (CollectionRowView's own row header); a second occurrence would mean the title leaked into the folder tile or the hero overlay, which must always show the FOLDER's own title instead"
        )

        // Open the seeded folder (its tile should already hold focus — CollectionRowView's
        // `focusSection` contains only that one tile in this seed). ui-legs: verified, not assumed.
        try pressVerified(app, "42_seeded_folder_tile", when: { focusedLabelList(app).contains { $0.contains(folderTitle) } })
        pause(2.5)
        shot(app, "42c_folder_page")

        XCTAssertFalse(
            app.staticTexts[collectionTitle].exists,
            "folder page must never show the parent collection's title ('\(collectionTitle)') — H-2 made the folder header logo-only, falling back to the FOLDER's own title, never the collection's"
        )
        XCTAssertTrue(app.state == .runningForeground, "app must survive opening the seeded folder")
    }

    // MARK: - BUG-64: the ring's manual scale must match the system lift

    /// Mean luma per COLUMN across a horizontal strip. The column cousin of `lumaStats`, used to
    /// find where posters end and the row background begins.
    private func columnLuma(in image: UIImage, pointRect: CGRect, windowSize: CGSize) throws -> [Double] {
        guard let cg = image.cgImage, windowSize.width > 0 else {
            throw XCTSkip("screenshot has no CGImage / zero window size")
        }
        let scale = CGFloat(cg.width) / windowSize.width
        let px = CGRect(
            x: pointRect.minX * scale, y: pointRect.minY * scale,
            width: pointRect.width * scale, height: pointRect.height * scale
        ).integral.intersection(CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard !px.isEmpty, let cropped = cg.cropping(to: px) else {
            throw XCTSkip("strip \(pointRect) is off-screen")
        }
        let w = cropped.width, h = cropped.height
        var buffer = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(
            data: &buffer, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { throw XCTSkip("could not build a bitmap context") }
        ctx.draw(cropped, in: CGRect(x: 0, y: 0, width: w, height: h))
        var columns = [Double](repeating: 0, count: w)
        for x in 0..<w {
            var sum = 0.0
            for y in 0..<h {
                let i = (y * w + x) * 4
                sum += (0.2126 * Double(buffer[i]) + 0.7152 * Double(buffer[i + 1]) + 0.0722 * Double(buffer[i + 2])) / 255.0
            }
            columns[x] = sum / Double(h)
        }
        return columns
    }

    /// Mean luma per ROW across a vertical strip, plus the points-per-pixel scale so callers can
    /// convert an index back to layout points.
    private func rowLuma(in image: UIImage, pointRect: CGRect, windowSize: CGSize) throws -> (rows: [Double], ptPerPx: CGFloat) {
        guard let cg = image.cgImage, windowSize.width > 0 else {
            throw XCTSkip("screenshot has no CGImage / zero window size")
        }
        let scale = CGFloat(cg.width) / windowSize.width
        let px = CGRect(
            x: pointRect.minX * scale, y: pointRect.minY * scale,
            width: pointRect.width * scale, height: pointRect.height * scale
        ).integral.intersection(CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard !px.isEmpty, let cropped = cg.cropping(to: px) else {
            throw XCTSkip("strip \(pointRect) is off-screen")
        }
        let w = cropped.width, h = cropped.height
        var buffer = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(
            data: &buffer, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { throw XCTSkip("could not build a bitmap context") }
        ctx.draw(cropped, in: CGRect(x: 0, y: 0, width: w, height: h))
        var rows = [Double](repeating: 0, count: h)
        for y in 0..<h {
            var sum = 0.0
            for x in 0..<w {
                let i = (y * w + x) * 4
                sum += (0.2126 * Double(buffer[i]) + 0.7152 * Double(buffer[i + 1]) + 0.0722 * Double(buffer[i + 2])) / 255.0
            }
            rows[y] = sum / Double(w)
        }
        return (rows, 1 / scale)
    }

    /// Index of the strongest background→content step in a row profile: the artwork's TOP EDGE.
    ///
    /// Deliberately a maximum-gradient search rather than a threshold crossing. The first version
    /// of this measurement looked for dark RUNS between adjacent posters and was defeated by real
    /// artwork — two posters with dark edges merged into one 70pt "gap" and the reading was
    /// silently 50% off. Above a poster there is only row background, so the step there is
    /// unambiguous no matter what the artwork looks like.
    private func topEdgeIndex(_ rows: [Double]) -> (index: Int, strength: Double)? {
        guard rows.count > 6 else { return nil }
        var best = (index: -1, delta: 0.0)
        // 3-row window smooths JPEG noise without blurring a real edge.
        for i in 3..<(rows.count - 3) {
            let before = (rows[i - 3] + rows[i - 2] + rows[i - 1]) / 3
            let after = (rows[i] + rows[i + 1] + rows[i + 2]) / 3
            let delta = after - before
            if delta > best.delta { best = (i, delta) }
        }
        return best.index >= 0 ? (best.index, best.delta) : nil
    }

    /// BUG-64 (u/mrStevenx3, two betas running): "the focus ring keeps zooming in".
    ///
    /// The hybrid contract's FEAT-14 carve-out promises ring mode swaps the system lift for **an
    /// equivalent manual scale**. It was never measured — `cardRingLiftScale` is documented in
    /// PosterCard.swift as an approximation that "roughly matches" — and the reporter has been
    /// telling us for two betas that it does not, which reads to him as the ring causing zoom.
    ///
    /// Measures how much a focused poster GROWS in each treatment, from a single screenshot, by
    /// the gaps between it and its neighbours: the gap on the focused card's side has narrowed by
    /// its per-side growth, while gaps further along the row are still at rest. Self-calibrating,
    /// so it needs no second screenshot and cannot be fooled by a row that scrolled between shots
    /// (which is what killed the obvious focused-vs-unfocused diff).
    ///
    /// The assertion is the equivalence the contract promises, not an absolute number — whatever
    /// tvOS's lift turns out to be, the ring must not change it.
    func test44RingLiftMatchesSystemLift() throws {
        // Ring state comes from the ARGUMENT DOMAIN. `ensureToggleRow` cannot read a toggle inside
        // the beta.15 native `List` (it reports `value=Optional()`), and `accent_focus_ring` is a
        // plain local-only `@AppStorage` key (never synced) that this fixture profile simply has
        // enabled, so a local `defaults write` would stick — but NSArgumentDomain is used anyway
        // to outrank the fixture's own value deterministically. An earlier version drove the real
        // toggle and silently measured one state twice — identical gap arrays, a perfect match, a
        // vacuous pass.
        //
        // Each measurement is self-contained within ONE screenshot: the focused card's top edge is
        // compared against an UNFOCUSED neighbour's in the same frame, and normalised by that
        // card's own artwork height. So the two launches landing on different cards (which they do
        // — 220pt vs 228pt on this fixture, the trap test32 documents) no longer invalidates it.
        func liftScale(ringOn: Bool, _ name: String) throws -> (rise: CGFloat, artH: CGFloat) {
            // `-debug.cardGeometryProbe YES` (test49/test50's own knob): publishes each card's
            // own outer box as `poster_card` (see `DebugAXIdentifier`, PosterCard.swift). Used
            // below in place of the button/hasFocus AX walk this test used to rely on — 2026-09-04
            // found that walk fails DETERMINISTICALLY (not a flake, reproduced 3/3 runs, same
            // card every time) for the ring-on leg: `buttonSnapshots`' `!hasFocus` filter over
            // `app.buttons`/`app.cells` finds no usable same-row neighbour once `RingCardButtonStyle`
            // (the BUG-93 fix) is in the tree, for reasons this test does not need to chase any
            // further now that a proven-reliable geometry source exists.
            let app = launchToHome(
                extraArguments: ["-debug.cardGeometryProbe", "YES",
                                 "-no_zoom_on_focus", "NO", "-accent_focus_ring", ringOn ? "YES" : "NO"],
                forceFreshLaunch: true
            )
            openTab(app, named: "Home")
            press(.down, times: 3)
            // 2026-09-04: `press(.left, times: 6)` alone parks focus on card #1, directly beneath
            // the pinned row title's leading-edge band — the same white-glyph pollution test46
            // documents and side-steps with this same extra walk. Kept here rather than shared
            // because this closure closes over its own `app`/`name`.
            press(.left, times: 6, gap: 0.3)
            press(.right, times: 2, gap: 0.3)
            pause(2)
            guard let card = focusedButton(app), card.frame.width > 80, card.frame.height > card.frame.width else {
                throw XCTSkip("no focused poster card reported (the 27.0 runtime never reports hasFocus)")
            }
            let f = card.frame
            let shot = XCUIScreen.main.screenshot()
            let attachment = XCTAttachment(screenshot: shot)
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)

            /// Every frame in the AX tree carrying `identifier` — test49/test50's own copy.
            func namedFrames(_ identifier: String) -> [CGRect] {
                guard let root = try? app.snapshot() else { return [] }
                var out: [CGRect] = []
                func walk(_ node: XCUIElementSnapshot) {
                    if node.identifier == identifier { out.append(node.frame) }
                    node.children.forEach(walk)
                }
                walk(root)
                return out
            }

            let cardRects = namedFrames("poster_card")
            guard let focusedCard = cardRects.min(by: { abs($0.midX - f.midX) < abs($1.midX - f.midX) }) else {
                XCTFail("no `poster_card` element in the tree in \(name) - `-debug.cardGeometryProbe YES` did not arm `DebugAXIdentifier` (it is read once from NSArgumentDomain at first use), or this is a Release build.")
                throw XCTSkip("card geometry probe not armed in \(name)")
            }
            // 2026-09-04 (BUG-93 rebase): `artH` used to come from the FOCUSED card's own frame,
            // which is inside a `.scaleEffect` — so ring mode and the system lift (different
            // scales) reported different `artH` for the very same layout, and the old scale
            // comparison (`1 + 2 * rise / artH`) baked that difference straight into the number
            // under test. An unfocused rest neighbour's frame is a layout property untouched by
            // either treatment's paint-time transform (the same argument test46/test49 make), so
            // it is used here for both the artH baseline and the rest-side scan target.
            let restCards = cardRects
                .filter { abs($0.midX - focusedCard.midX) > focusedCard.width * 0.4 }
                .filter { abs($0.minY - focusedCard.minY) < 60 }
                .sorted { abs($0.midX - focusedCard.midX) < abs($1.midX - focusedCard.midX) }
            guard let restFrame = restCards.first else {
                throw XCTSkip("only one `poster_card` rect on screen (\(cardRects.count) total, focused \(focusedCard)) in \(name) - nothing to compare the focused card against; rerun")
            }
            let artH = restFrame.width * 1.5

            /// Top edge of the artwork in a narrow column centred on `centreX`, searched from well
            /// above the resting top down into the artwork.
            func topEdge(centreX: CGFloat) throws -> (y: CGFloat, strength: Double)? {
                let strip = CGRect(
                    x: centreX - f.width * 0.2, y: f.minY - artH * 0.25,
                    width: f.width * 0.4, height: artH * 0.5
                )
                guard strip.minX > 0, strip.maxX < app.frame.maxX else { return nil }
                let (rows, ptPerPx) = try rowLuma(in: shot.image, pointRect: strip, windowSize: app.frame.size)
                guard let edge = topEdgeIndex(rows) else { return nil }
                return (strip.minY + CGFloat(edge.index) * ptPerPx, edge.strength)
            }

            guard let focusedTop = try topEdge(centreX: f.midX),
                  let restTop = try topEdge(centreX: restFrame.midX) else {
                throw XCTSkip("could not locate both top edges for \(name)")
            }
            // A weak step means the column landed on dark artwork and the "edge" is noise.
            guard focusedTop.strength > 0.05, restTop.strength > 0.05 else {
                throw XCTSkip("top-edge steps too weak in \(name) (focused \(focusedTop.strength), rest \(restTop.strength)) — dark artwork, rerun")
            }
            // Ring-inset compensation. With the ring ON the artwork is drawn INSET by `ringWidth`
            // (PosterCard's `ringInset`) and the ring is stroked at the card's OUTER edge — so the
            // focused card's strongest step is the accent stroke, while the unfocused neighbour's
            // is its inset artwork. That is a free 4pt of apparent rise that has nothing to do with
            // the lift.
            let ringOuterEdgeCompensationPt: CGFloat = 4
            let rise = restTop.y - focusedTop.y - (ringOn ? ringOuterEdgeCompensationPt : 0)
            let report = XCTAttachment(string: "\(name) ringOn=\(ringOn) focusedTop=\(focusedTop) restTop=\(restTop) rise=\(rise)pt artH=\(artH) restFrame=\(restFrame) frame=\(f)")
            report.name = "\(name)_edges"
            report.lifetime = .keepAlways
            add(report)
            NSLog("[BUG64] %@ ringOn=%d rise=%.2fpt artH=%.1f strengths=%.3f/%.3f",
                  name, ringOn ? 1 : 0, rise, artH, focusedTop.strength, restTop.strength)
            return (rise, artH)
        }

        let off = try liftScale(ringOn: false, "44a_ring_off_system_lift")
        let on = try liftScale(ringOn: true, "44b_ring_on_manual_scale")

        let summary = "riseOff=\(off.rise)pt riseOn=\(on.rise)pt artHOff=\(off.artH) artHOn=\(on.artH)"
        let sum = XCTAttachment(string: summary)
        sum.name = "44c_scales"
        sum.lifetime = .keepAlways
        add(sum)
        NSLog("[BUG64] %@", summary)

        // Sanity: both treatments must actually raise the focused card, or the equivalence check
        // below passes vacuously.
        XCTAssertGreaterThan(off.rise, 1, "system lift did not raise the focused card at all — the edge finder is not measuring focus (\(summary))")
        XCTAssertGreaterThan(on.rise, 1, "ring mode did not raise the focused card at all (\(summary))")
        // 2026-09-04 (BUG-93 rebase): ring mode's rise is now a constant 20pt
        // (`Theme.Size.heroPinnedRowFocusLiftAllowance`, the same number `PinnedRowTitle`
        // charges the pinned-row clip budget in both zoom modes — see test49), not a scale
        // relative to each card's own artwork height. The old `on.scale == off.scale` assertion
        // compared two DERIVED numbers that were unequal even on a correct build (1.1212 vs
        // 1.0838) because they were built from each card's own differently-scaled reported
        // frame; asserting the RISEs directly is the actual contract ("an equivalent manual
        // scale" cashes out as "the same number of points" now that both are constants).
        XCTAssertEqual(
            on.rise, off.rise, accuracy: 2.5,
            "ring mode raises the focused poster by a different number of points than the system lift (\(summary)) — this is BUG-64: with the ring on, focus 'zooms' differently"
        )
    }

    /// Theme-picker regression (2026-08-25 report: "the theme picker doesn't change the theme in
    /// the settings — settings are only ever crimson"). Two separate defects, both fixed:
    ///
    ///  1. **The pane bounced.** `ContentView` pins `.id(appTheme.themeName)` on the app root, so a
    ///     swatch press remounts the whole tree. `SettingsView.selectedCategory` was plain `@State`,
    ///     so the split snapped back to the FIRST category — the user pressed a colour, landed at
    ///     the top of Settings, and saw nothing change. It is a `@Binding` owned by `ContentView`
    ///     (above the `.id`) now, and the sidebar's `prefersDefaultFocus` follows it.
    ///  2. **Nothing in Settings was accent-coloured.** The beta.15 §C row kit is semantic-only by
    ///     design, and the app set no environment tint, so the theme genuinely had nothing to
    ///     paint on this screen. Row glyphs and picker values now carry `Theme.Palette.accent` at
    ///     rest (`SettingsAccentTint`), handing the colour back to `.primary` under the focus
    ///     platter so the White theme can't vanish into it.
    ///
    /// Restores CRIMSON at the end — the theme is profile-scoped and syncs to the real account,
    /// same discipline as test12/test13.
    func test43ThemePickerKeepsCategoryAndTintsSettings() throws {
        let app = launchToHome()
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        shot(app, "43a_appearance_before")

        // The push lands on the swatch row (the pane's first focusable row), on the current theme's
        // swatch (BUG-258, test109): Crimson on this fixture, so Emerald is to the right.
        let emerald = app.buttons["Emerald"]
        XCTAssertTrue(moveFocus(.right, until: emerald, max: 8), "must be able to reach the Emerald swatch")
        try pressVerified(app, "43_emerald", when: { emerald.exists && emerald.hasFocus })
        pause(3) // the .id() remount

        // Defect 1: the swatch row must still be on screen. Pre-fix this was the Account &
        // Services pane (Sign Out / Server / Connect Trakt) and every swatch was gone. Revamp
        // (FEAT-50): the Settings path (`[.appearance]`) is owned by ContentView above the `.id`
        // boundary, so the rebuilt stack must come back on the Appearance PANE, not the root.
        shot(app, "43b_after_theme_change")
        XCTAssertTrue(
            app.buttons["Crimson"].waitForExistence(timeout: 6),
            "the Appearance pane must survive a theme change — a swatch press that lands the user back on the Settings root reads as 'the picker did nothing'"
        )
        XCTAssertTrue(
            app.descendants(matching: .any)["settings_pane_appearance"].exists,
            "the Settings path must be restored to the Appearance pane after the theme remount"
        )

        // Defect 2, close up: walk down to the picker rows — the focused one wears the white
        // platter with platter-flipped text, the ones at rest carry their `value ›`. Capture only,
        // no assertion on where focus lands after the `.id` remount (not deterministic).
        press(.down, times: 3, gap: 0.7)
        shot(app, "43c_picker_rows_focused_and_at_rest")
        // Revamp: no sidebar to step Left into — Menu pops to the root, focus on Appearance.
        remote.press(.menu)
        pause(1.5)
        shot(app, "43d_root_appearance_focused")
        XCTAssertEqual(focusedSettingsRootTitle(app), "Appearance", "Menu from the Appearance pane must pop to the root with focus on Appearance")

        // Restore CRIMSON — profile-scoped, and it syncs to the real account, so this test must not
        // leave the fixture on Emerald.
        //
        // Do it from a COLD RELAUNCH rather than walking back (2026-08-25: there was no reliable
        // route back into the horizontal swatch `ScrollView` once focus had left it). A fresh
        // launch has no path and no focus memory: the push lands on the pane's FIRST row — the
        // swatch row, on the current theme's swatch (Emerald here, BUG-258) — and Crimson is the
        // leftmost swatch, so walking left always reaches it.
        let relaunched = launchToHome(forceFreshLaunch: true)
        XCTAssertTrue(openSettingsCategory(relaunched, named: "Appearance"), "Settings › Appearance pane did not open after the relaunch")
        pause(0.5)
        XCTAssertTrue(
            moveFocus(.left, until: relaunched.buttons["Crimson"], max: 8),
            "must be able to restore the fixture's CRIMSON theme"
        )
        let crimson = relaunched.buttons["Crimson"]
        try pressVerified(relaunched, "43_crimson_restore", when: { crimson.exists && crimson.hasFocus })
        pause(3)
        shot(relaunched, "43e_restored_crimson")

        // Third theme change of the run, and the pane still holds.
        XCTAssertTrue(relaunched.buttons["Emerald"].waitForExistence(timeout: 6), "still on the Appearance pane")
        XCTAssertTrue(relaunched.descendants(matching: .any)["settings_pane_appearance"].exists, "the path still holds the Appearance pane after the restore")
        XCTAssertTrue(relaunched.state == .runningForeground)
    }

    // MARK: - Appearance lands on the selected theme swatch (BUG-258)

    /// `debug_appearance_theme`: "appearance_theme focused=<name or -> selected=<name>", the theme
    /// row's own `@FocusState` and the stored theme. "" when the probe is not mounted.
    private func themeProbe(_ app: XCUIApplication) -> String {
        let probe = app.staticTexts["debug_appearance_theme"]
        if probe.exists { return probe.label }
        return probeBlobLabel(app, identifier: "debug_appearance_theme") ?? ""
    }

    private func focusedThemeSwatch(_ app: XCUIApplication) -> String? {
        Self.probeToken(themeProbe(app), key: "focused")
    }

    /// Walks Left/Right along the swatch row, steered by the probe, until `target` holds focus.
    /// Never presses when no swatch is focused.
    private func walkThemeSwatch(_ app: XCUIApplication, to target: String) -> Bool {
        // `ThemePickerRow.options`' order.
        let order = ["CRIMSON", "OCEAN", "VIOLET", "EMERALD", "AMBER", "ROSE", "WHITE"]
        guard let wanted = order.firstIndex(of: target) else { return false }
        for _ in 0..<order.count {
            guard let focused = focusedThemeSwatch(app), let index = order.firstIndex(of: focused) else { return false }
            if index == wanted { return true }
            remote.press(index < wanted ? .right : .left)
            pause(0.7)
        }
        return focusedThemeSwatch(app) == target
    }

    /// From the theme row: selects Crimson, the fixture's theme. Returns whether it is stored.
    private func restoreCrimsonTheme(_ app: XCUIApplication) -> Bool {
        guard walkThemeSwatch(app, to: "CRIMSON") else {
            XCTFail("could not reach the Crimson swatch to restore the fixture (probe: '\(themeProbe(app))')")
            return false
        }
        guard pressIfVerified(app, "109_crimson_restore", when: { focusedThemeSwatch(app) == "CRIMSON" }) else {
            return false
        }
        pause(3) // the .id() remount
        return Self.probeToken(themeProbe(app), key: "selected") == "CRIMSON"
    }

    /// BUG-258: a fresh push of Appearance landed on Crimson whatever the theme was, one Select away
    /// from changing the profile's synced theme. Focus must enter the row on the selected swatch
    /// (push, and Up from the row below) and must not be pulled back while walking the swatches.
    /// Reads the app's own focus state from `debug_appearance_theme`, never accessibility focus.
    ///
    /// Restores CRIMSON at the end and on failure (profile-scoped and synced, as test43).
    func test109AppearanceLandsOnSelectedSwatch() throws {
        continueAfterFailure = false
        var needsRestore = false
        addTeardownBlock { [self] in
            guard needsRestore else { return }
            // A fresh launch: whatever pane or cover the failure left open is gone.
            let app = launchToHome(forceFreshLaunch: true)
            guard openSettingsCategory(app, named: "Appearance") else {
                XCTFail("teardown: Settings › Appearance did not open — the fixture may be left on Emerald")
                return
            }
            pause(1.5)
            XCTAssertTrue(restoreCrimsonTheme(app), "teardown: the fixture's CRIMSON theme was not restored")
        }

        let app = launchToHome(forceFreshLaunch: true)
        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        pause(1.5)
        XCTAssertTrue(walkThemeSwatch(app, to: "EMERALD"), "must be able to reach the Emerald swatch (probe: '\(themeProbe(app))')")
        needsRestore = true
        try pressVerified(app, "109_emerald", when: { focusedThemeSwatch(app) == "EMERALD" })
        pause(3) // the .id() remount

        // Cold relaunch: no path, no focus memory, no pending swatch.
        let relaunched = launchToHome(forceFreshLaunch: true)
        XCTAssertTrue(openSettingsCategory(relaunched, named: "Appearance"), "Settings › Appearance pane did not open after the relaunch")
        pause(1.5) // the correction is written one turn after the landing
        shot(relaunched, "109a_landing")
        let onEmerald = "appearance_theme focused=EMERALD selected=EMERALD"
        XCTAssertEqual(themeProbe(relaunched), onEmerald, "the push must land on the selected swatch")

        remote.press(.right)
        pause(1.0)
        XCTAssertEqual(focusedThemeSwatch(relaunched), "AMBER", "a move between swatches must not be corrected")
        remote.press(.left)
        pause(1.0)
        XCTAssertEqual(themeProbe(relaunched), onEmerald, "Left must walk back to Emerald")

        remote.press(.down)
        pause(1.0)
        XCTAssertEqual(focusedThemeSwatch(relaunched), "-", "Down must leave the theme row")
        remote.press(.up)
        pause(1.5)
        shot(relaunched, "109b_up_from_below")
        XCTAssertEqual(themeProbe(relaunched), onEmerald, "Up from the row below must land on the selected swatch")

        let restored = restoreCrimsonTheme(relaunched)
        needsRestore = !restored
        XCTAssertTrue(restored, "the fixture's CRIMSON theme was not restored")
    }

    // MARK: - Home Screen "Catalogs" expandable group: regression gate for the blank-pane bug

    /// 2026-08-29/30 finding (see `HomeScreenSettingsPane.swift`'s file header comment, and
    /// CLAUDE.md's "Home Rows blank pane" entry): the Settings → Home Screen "Hero Sources" and
    /// "Catalogs" expandable groups used to render their disclosure header AND every expanded row
    /// inside ONE native `List` row. tvOS exposes exactly one focus target per `List` row, so once
    /// a group was expanded none of the individual catalog rows could ever actually receive
    /// focus — a Select press one row below the header landed back on the header itself (re-
    /// collapsing it) rather than on the first catalog. The beta tester's "impossible to select
    /// the catalogs for the home page" report shipped across three betas because no automated
    /// test ever walked focus INTO an expanded group, only asserted the group's existence. The
    /// pane was restructured so each expanded catalog row (`CatalogSettingRow`) is hoisted out to
    /// be its own `SettingsSection` child / List row, with its own focus target. This test is the
    /// regression gate for that fix: it proves a Select press with focus one row below the
    /// expanded "Catalogs" header actually toggles the FIRST catalog row (the header's "N of M
    /// enabled" count changes), not the header's own collapse action.
    func test45CatalogsGroupFocusReachesExpandedRows() throws {
        let app = launchToHome(forceFreshLaunch: true)
        XCTAssertTrue(openSettingsCategory(app, named: "Home Screen"), "Settings › Home Screen pane did not open")
        let homeScreenSidebarX: CGFloat = 0 // revamp: no sidebar; every pane cell is a row

        // Step 1: loud prerequisite failure, not a silent pass — the fixture must have at least
        // one add-on with catalogs installed, or "Catalogs" never renders at all.
        // `walkToRowByTreeIndex` itself XCTFails if the row never materialises; the explicit
        // check below (same idiom as test04SettingsRows' `rowExists`) makes that requirement
        // visible at this test's call site too.
        try walkToRowByTreeIndex(app, targetLabelPrefix: "Catalogs", sidebarMaxX: homeScreenSidebarX, category: "Home Screen")
        func catalogsHeaderCandidates() -> [XCUIElement] {
            app.descendants(matching: .any)
                .matching(NSPredicate(format: "label BEGINSWITH 'Catalogs'"))
                .allElementsBoundByIndex
        }
        XCTAssertTrue(catalogsHeaderCandidates().contains { $0.exists },
                      "Catalogs disclosure row missing — fixture must have an add-on with catalogs installed")

        // Step 2: record "N of M enabled" from the header's composed label before touching
        // anything. `SettingsDisclosureRow` is a plain Button (not a Toggle), so — like the
        // "Hero Sources, <summary>" composition documented in HomeScreenSettingsPane.swift — its
        // accessibility label combines the title and the live subtitle: "Catalogs, N of M
        // enabled". Scan every same-labeled candidate (mirrors `ensureToggleRow`'s
        // `describeCandidates` idiom) and take the first one this regex actually parses.
        func enabledCount(fromLabel label: String) -> Int? {
            guard let range = label.range(of: #"\d+ of \d+ enabled"#, options: .regularExpression) else { return nil }
            guard let firstToken = label[range].split(separator: " ").first else { return nil }
            return Int(firstToken)
        }
        func readEnabledCount() -> Int? {
            for candidate in catalogsHeaderCandidates() {
                if let count = enabledCount(fromLabel: candidate.label) { return count }
            }
            return nil
        }
        func describeCatalogsCandidates() -> String {
            catalogsHeaderCandidates().map { "l=<\($0.label)>" }.joined(separator: " | ")
        }
        guard let beforeCount = readEnabledCount() else {
            XCTFail("could not parse 'N of M enabled' out of the Catalogs row — candidates: \(describeCatalogsCandidates())")
            return
        }
        shot(app, "45a_catalogs_collapsed")

        // Step 3: expand. Focus is already parked on the Catalogs row (walkToRowByTreeIndex's
        // postcondition) — same "press Select right after the walk" idiom `ensureToggleRow` uses.
        // ui-legs: the post-condition is read here: Select only on the Catalogs header.
        try pressVerified(app, "45_catalogs_header", when: { focusedButton(app)?.label.hasPrefix("Catalogs") == true })
        pause(1.5)
        shot(app, "45b_catalogs_expanded")

        // At least one catalog row must now exist — `CatalogSettingRow` carries
        // `.accessibilityValue("Enabled"/"Disabled")`, read the same way `toggleState` reads a
        // Toggle's `.value`. Only existence is checked, never a specific catalog's title, so this
        // holds regardless of which add-ons the fixture happens to have.
        func catalogRowCount() -> Int {
            app.buttons.allElementsBoundByIndex.filter {
                let v = $0.value as? String
                return v == "Enabled" || v == "Disabled"
            }.count
        }
        // Poll a few samples — same tolerant shape `pollHeroPhase` uses elsewhere in this suite —
        // in case the expand animation hasn't settled the List yet.
        var rowCountAfterExpand = catalogRowCount()
        if rowCountAfterExpand == 0 {
            for _ in 1...4 {
                pause(0.5)
                rowCountAfterExpand = catalogRowCount()
                if rowCountAfterExpand > 0 { break }
            }
        }
        // ABORTING guard, not a soft assertion (Codex 2026-08-30 round 5 P2): with zero rows on
        // screen, focus is standing on an unknown settings row — pressing Down+Select from here
        // would toggle some unrelated setting, and the later early-returns would then skip the
        // restore step and leave the signed-in fixture mutated. Fail loudly and send no more
        // remote input.
        guard rowCountAfterExpand > 0 else {
            XCTFail("no catalog row appeared after expanding Catalogs — aborting before any further remote input can mutate the fixture")
            return
        }

        // Step 4 (the core assertion): one Down (into the group) + Select must toggle the FIRST
        // catalog row if and only if focus actually entered the group. If focus never left the
        // header, Select re-collapses it instead (rows vanish) or lands somewhere the header's
        // own count doesn't reflect — either way the count below would NOT change, which is
        // exactly the regression this test guards against.
        // The toggle persists AND pushes to the account (`toggleCatalog` → persist + sync), so a
        // failure path between the toggle press and the inline restore must not strand the
        // signed-in fixture mutated (Codex 2026-08-30 round 6 P2). The teardown fires the restore
        // press whenever the inline path didn't get to it; focus hasn't moved on any of those
        // paths, so a second Select at the same position flips the same row back.
        var needsRestore = false
        // ui-legs: the catalog row (value Enabled/Disabled) holding focus, by the deepest focused
        // element's subtree in one snapshot; the toggle and both restore presses go only to the
        // row read here.
        func focusedCatalogRow() -> String? {
            guard let root = try? app.snapshot() else { return nil }
            var focused: [XCUIElementSnapshot] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.hasFocus { focused.append(node) }
                node.children.forEach(walk)
            }
            walk(root)
            func search(_ node: XCUIElementSnapshot) -> String? {
                if let value = node.value as? String, value == "Enabled" || value == "Disabled" { return node.label }
                for child in node.children { if let hit = search(child) { return hit } }
                return nil
            }
            return focused.last.flatMap(search)
        }
        var toggledRow: String?
        addTeardownBlock { [self] in
            if needsRestore {
                if let row = toggledRow, focusedCatalogRow() == row {
                    remote.press(.select)
                    pause(1.5)
                } else {
                    XCTFail("restore NOT pressed: focus is not on the toggled catalog row '\(toggledRow ?? "?")' (focused: \(focusedLabelList(app))) — the fixture's catalog may be left toggled")
                }
            }
        }

        remote.press(.down)
        pause(1)
        toggledRow = focusedCatalogRow()
        try pressVerified(app, "45_first_catalog_row", when: { toggledRow != nil })
        needsRestore = true
        pause(1.5)
        shot(app, "45c_after_toggle_press")

        // Step 6: collapse detection first — a clean XCTFail naming the regression beats a
        // confusing "count did not change" failure when the real cause is that the group closed.
        if catalogRowCount() == 0 {
            // Select hit the HEADER (collapse), not a catalog row — nothing was toggled, and a
            // teardown Select would just re-expand the header. Cancel the restore.
            needsRestore = false
            XCTFail("focus did not enter the expanded Catalogs group — Select re-collapsed the header instead of toggling a catalog row")
            return
        }
        guard let afterToggleCount = readEnabledCount() else {
            // The toggle DID land; the teardown block above restores it on this early exit.
            XCTFail("could not parse 'N of M enabled' after toggling — candidates: \(describeCatalogsCandidates())")
            return
        }
        XCTAssertNotEqual(
            afterToggleCount, beforeCount,
            "Select one row below the Catalogs header did not change the enabled count (stayed at \(beforeCount)) — focus did not reach the expanded group"
        )

        // Step 5: restore. Select again at the same focus position flips the same catalog row
        // back, leaving the signed-in fixture unchanged.
        try pressVerified(app, "45_restore_catalog_row", when: { toggledRow != nil && focusedCatalogRow() == toggledRow })
        needsRestore = false
        pause(1.5)
        shot(app, "45d_restored")
        let restoredCount = readEnabledCount()
        XCTAssertEqual(
            restoredCount, beforeCount,
            "Catalogs enabled count did not return to its original value (\(String(describing: restoredCount)) vs \(beforeCount)) — fixture left mutated"
        )
    }

    // MARK: - 2026-08-30 no-zoom investigation: the missing rise test

    /// The specced rise test for "No Zoom on Focus" that was never written. `CardFocusButtonStyle`
    /// (PosterCard.swift) was the ENTIRE no-zoom mechanism — `.buttonStyle(.borderless)` plus
    /// `.focusEffectDisabled(noZoomOnFocus)` — and it shipped with ZERO automated verification.
    /// test44 above measures the ring's manual-scale-vs-system-lift equivalence but explicitly
    /// launches with `-no_zoom_on_focus NO`; no test ever put the setting itself under measurement.
    /// A beta tester then reported "the posters continue to zoom in… Ring Focus (even when it is
    /// turned off) is still applied with a zoom, which cuts off the posters" — i.e.
    /// `.focusEffectDisabled` was not actually suppressing `.borderless`'s system lift on tvOS 26
    /// hardware, which is why `CardFocusButtonStyle` was reworked to swap in a custom
    /// `StillCardButtonStyle` instead (a custom `ButtonStyle` can never receive the system lift in
    /// the first place). This is that test.
    ///
    /// Same luma-edge-finder technique as test44 (read that test's doc first): the focused card's
    /// TOP edge, measured against an UNFOCUSED neighbour's in the same screenshot, no `hasFocus`
    /// reliance (the tvOS 27.0 runtime never reports it), loud prerequisite `XCTSkip`/`XCTFail`
    /// rather than a silent vacuous pass.
    func test46StillModeRiseIsZero() throws {
        // harness-w4 (2026-10-23): the measurement reads the ARTWORK's own pixels, never an edge.
        // The edge finder this replaced compared the focused card's strongest top-edge step with an
        // unfocused neighbour's; in still mode the focused card's strongest step is the
        // `stillHighlight` ring drawn around the artwork, not the artwork (first full run: the
        // ring's outer edge at 526.5 against the neighbour's artwork top at 535.5, a phantom 9 pt
        // "rise", with the accent ring off). The method now:
        //  1. `-debug.cardGeometryProbe YES` publishes every card's INSET artwork box
        //     (`poster_artwork`): the picture itself, inside the ring band, in layout coordinates.
        //  2. The SAME card is captured focused, then unfocused (one Left hands focus to its left
        //     neighbour); it is found again by its label in the same row, and both captures' boxes
        //     must sit at the same height (|ΔminY| < 2 pt), so the row did not move vertically.
        //  3. Only pixels INSIDE that card's artwork box are read: the middle 60 % of its width, a
        //     window from 8 pt under the box top over 45 % of its height (clear of the ring band,
        //     the shadow, the row title and the backdrop). The focused capture's row-luma profile
        //     is matched against the unfocused one at every vertical shift within ±24 pt
        //     (normalised correlation); the best shift is how far the picture moved on focus.
        //  4. Still mode must not move the picture: rise = that shift, asserted 0 ± 2 pt. A system
        //     lift or a manual scale (≈ 20 pt at the top edge) moves the content and fails.
        // `-accent_focus_ring NO` pins the ring-less still mode (a device-local key; the argument
        // domain shadows it for this launch only).
        let app = launchToHome(extraArguments: ["-no_zoom_on_focus", "YES", "-accent_focus_ring", "NO",
                                                "-debug.cardGeometryProbe", "YES"], forceFreshLaunch: true)
        openTab(app, named: "Home")
        press(.down, times: 3)
        press(.left, times: 6, gap: 0.3)
        // Two Rights off the leading edge: the focused card AND its left neighbour (where focus goes
        // for the unfocused capture) both sit clear of the pinned row title's band.
        press(.right, times: 2, gap: 0.3)
        pause(2)

        /// Every button's label, frame and focus flag, from one snapshot.
        func cards() -> [(label: String, frame: CGRect, focused: Bool)] {
            guard let root = try? app.snapshot() else { return [] }
            var out: [(label: String, frame: CGRect, focused: Bool)] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.elementType == .button { out.append((node.label, node.frame, node.hasFocus)) }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }
        func artwork(in card: CGRect) -> CGRect? {
            artworkFrames(app).first { card.contains(CGPoint(x: $0.midX, y: $0.midY)) }
        }

        guard let focusedCard = cards().last(where: { $0.focused && $0.frame.width > 80 && $0.frame.height > $0.frame.width }) else {
            throw XCTSkip("no focused poster card reported (the 27.0 runtime never reports hasFocus)")
        }
        guard let focusedArt = artwork(in: focusedCard.frame) else {
            XCTFail("no `poster_artwork` box inside the focused card \(focusedCard.frame) — `-debug.cardGeometryProbe YES` did not arm `DebugAXIdentifier`, or this is a Release build")
            return
        }
        let focusedShot = XCUIScreen.main.screenshot()
        let focusedAttachment = XCTAttachment(screenshot: focusedShot)
        focusedAttachment.name = "46a_still_mode_focused"
        focusedAttachment.lifetime = .keepAlways
        add(focusedAttachment)

        press(.left, times: 1)
        pause(1.5)
        let unfocusedShot = XCUIScreen.main.screenshot()
        let unfocusedAttachment = XCTAttachment(screenshot: unfocusedShot)
        unfocusedAttachment.name = "46b_still_mode_unfocused"
        unfocusedAttachment.lifetime = .keepAlways
        add(unfocusedAttachment)
        let after = cards()
        guard let sameCard = after.first(where: {
            $0.label == focusedCard.label && !$0.focused && abs($0.frame.minY - focusedCard.frame.minY) < 15
        }), let unfocusedArt = artwork(in: sameCard.frame) else {
            throw XCTSkip("the card '\(focusedCard.label)' was not found unfocused in its row after one Left (focused now: \(after.filter(\.focused).map(\.label))) — rerun")
        }
        // Layout: the box itself must not move with focus (a layout lift would show here).
        XCTAssertEqual(unfocusedArt.minY, focusedArt.minY, accuracy: 2,
                       "the artwork box moved with focus (focused \(focusedArt), unfocused \(unfocusedArt)) — still mode must not lift the card's layout")
        XCTAssertEqual(unfocusedArt.height, focusedArt.height, accuracy: 2,
                       "the artwork box changed size with focus (focused \(focusedArt), unfocused \(unfocusedArt))")

        // Pixels: the picture's row profile, focused vs unfocused, best vertical alignment.
        let margin: CGFloat = 24
        let windowTop = max(focusedArt.minY, unfocusedArt.minY) + 8
        let windowHeight = min(focusedArt.height, unfocusedArt.height) * 0.45
        func profile(_ image: UIImage, art: CGRect) throws -> (rows: [Double], ptPerPx: CGFloat) {
            let strip = CGRect(x: art.minX + art.width * 0.2, y: windowTop - margin,
                               width: art.width * 0.6, height: windowHeight + 2 * margin)
            return try rowLuma(in: image, pointRect: strip, windowSize: app.frame.size)
        }
        let focusedProfile = try profile(focusedShot.image, art: focusedArt)
        let unfocusedProfile = try profile(unfocusedShot.image, art: unfocusedArt)
        let ptPerPx = focusedProfile.ptPerPx
        let count = min(focusedProfile.rows.count, unfocusedProfile.rows.count)
        let marginPx = Int((margin / ptPerPx).rounded())
        let windowPx = count - 2 * marginPx
        guard windowPx > 20 else { throw XCTSkip("artwork window too small to compare (\(windowPx) px)") }
        /// Normalised correlation of two equal-length samples; nil when either is flat.
        func correlation(_ a: ArraySlice<Double>, _ b: ArraySlice<Double>) -> Double? {
            let n = Double(a.count)
            let meanA = a.reduce(0, +) / n, meanB = b.reduce(0, +) / n
            var cov = 0.0, varA = 0.0, varB = 0.0
            for (x, y) in zip(a, b) {
                cov += (x - meanA) * (y - meanB)
                varA += (x - meanA) * (x - meanA)
                varB += (y - meanB) * (y - meanB)
            }
            guard varA > 1e-6, varB > 1e-6 else { return nil }
            return cov / (varA * varB).squareRoot()
        }
        let focusedWindow = focusedProfile.rows[marginPx..<(marginPx + windowPx)]
        let windowMean = focusedWindow.reduce(0, +) / Double(windowPx)
        let windowSpread = (focusedWindow.map { ($0 - windowMean) * ($0 - windowMean) }.reduce(0, +) / Double(windowPx)).squareRoot()
        guard windowSpread > 0.01 else {
            throw XCTSkip("the focused card's artwork is flat in the compared window (luma spread \(windowSpread)) — no structure to align; rerun on another card")
        }
        // focused(y) == unfocused(y + s) when the focused picture sits s px HIGHER (a positive rise).
        var best: (shift: Int, score: Double)?
        for shift in -marginPx...marginPx {
            let start = marginPx + shift
            guard start >= 0, start + windowPx <= count,
                  let score = correlation(focusedWindow, unfocusedProfile.rows[start..<(start + windowPx)]) else { continue }
            if best == nil || score > best!.score { best = (shift, score) }
        }
        guard let best else { throw XCTSkip("no usable alignment between the two captures") }
        let rise = CGFloat(best.shift) * ptPerPx
        let report = XCTAttachment(string: "still mode: card '\(focusedCard.label)' focusedArt=\(focusedArt) unfocusedArt=\(unfocusedArt) window y=\(windowTop)…\(windowTop + windowHeight) best shift=\(best.shift) px (\(rise) pt) correlation=\(String(format: "%.3f", best.score)) spread=\(String(format: "%.3f", windowSpread))")
        report.name = "46c_artwork_alignment"
        report.lifetime = .keepAlways
        add(report)
        NSLog("[BUG64] still mode rise=%.2fpt (artwork alignment, corr %.3f) card=%@", rise, best.score, focusedCard.label)
        guard best.score > 0.8 else {
            throw XCTSkip("the focused and unfocused captures of '\(focusedCard.label)' do not align (best correlation \(best.score)): the artwork changed between them (a late image load?) — rerun")
        }

        // The core assertion: still mode must not move the focused card's picture at all.
        XCTAssertEqual(rise, 0, accuracy: 2,
                       "still mode moved the focused card's artwork up by \(rise) pt — 'No Zoom on Focus' must produce zero rise")
    }

    // MARK: - BUG-93 (beta.17): ring mode's rise, and the platter that should not be there

    /// The ring-mode companion of `test46StillModeRiseIsZero`, and the gate BUG-93 was missing.
    ///
    /// u/mrStevenx3, beta.17: with the accent ring on, "the posters are cut off and the titles get
    /// a border around them". Two defects behind one report, both invisible to every existing gate:
    ///
    ///  1. **A system focus layer nobody declared.** `CardFocusButtonStyle`'s zoom-on branch was a
    ///     bare `.buttonStyle(.borderless)` in BOTH zoom modes. In ring mode nothing else in the
    ///     card declared a hover effect (the old `CardArtworkSystemLift` skipped that mode), so
    ///     `.borderless` fell back to its own default treatment at the button LABEL's bounds =
    ///     artwork PLUS caption - the exact BUG-54 platter, i.e. the "border around the titles" -
    ///     and it compounded with ring mode's own manual scale, over-growing the focused card into
    ///     the pinned rows' clip edge (the "cut off" half).
    ///  2. **The rise was a scale, not a constant.** `cardSystemLiftScale = 1.12` charged 24.2pt at
    ///     Large where the system lift charges a flat 20 (`Theme.Size.heroPinnedRowFocusLiftAllowance`,
    ///     measured the same at Medium and Large), so ring mode never matched the mode it is
    ///     supposed to be indistinguishable from, and the pinned-row clip budget was under-reserved.
    ///
    /// test44 already asserts ring-vs-system EQUIVALENCE, which is necessary but not sufficient:
    /// both sides could drift together, and it says nothing about a platter. This test pins the
    /// absolute number and looks for the platter directly.
    ///
    /// Machinery is test46's (read that test's doc first for the edge finder, the row-title
    /// pollution trap it side-steps with `press(.right, times: 2)`, and the multi-column
    /// `bestTopEdge`). Local copies rather than shared helpers because test46's close over its own
    /// `f`/`artH`/`shot`/`app`, exactly as test46's own copies do over test44's.
    func test49RingModeRiseMatchesAllowance() throws {
        // Mirrors PosterCard.swift's `let ringWidth: CGFloat = 4` - this target drives the app as a
        // black box (no `@testable import`), so the constant is duplicated, exactly as test46 does.
        // KEEP IN SYNC.
        let ringWidthPt: CGFloat = 4
        // Mirrors `Theme.Size.heroPinnedRowFocusLiftAllowance` (Theme.swift), which is also what
        // PosterCard's `cardFocusLiftRise` is defined as and what `PinnedRowTitle.focusLiftAllowance`
        // charges the pinned-row clip budget in BOTH zoom modes. KEEP IN SYNC: if that constant
        // moves, this literal moves with it, and so does BrowseComponents' `.manualScale` branch.
        let expectedRisePt: CGFloat = 20

        // `-debug.cardGeometryProbe YES` publishes each card's own outer box as `poster_card` (see
        // `DebugAXIdentifier`, PosterCard.swift). test46 has to guess a card's rect from the button's
        // accessibility frame and then hunt for the artwork's top edge in a 200pt window; the first
        // run of THIS test showed why that is not good enough here. Every one of seven rest
        // candidates reported the identical edge 149pt off, because `topEdgeIndex` returns the
        // STRONGEST step in its window and in ring mode the strongest step is not the card's top:
        // the accent ring is the user's accent colour, which on a dark theme is dimmer than a bright
        // feature inside the poster, and the window was tall enough to contain both. Anchoring the
        // scan on the card's real rect makes the window 40pt tall, so nothing inside the artwork can
        // win, and gives a second, independent reading of the lift for free.
        let app = launchToHome(
            extraArguments: ["-debug.cardGeometryProbe", "YES",
                             "-no_zoom_on_focus", "NO", "-accent_focus_ring", "YES"],
            forceFreshLaunch: true
        )
        openTab(app, named: "Home")
        press(.down, times: 3)
        press(.left, times: 6, gap: 0.3)
        // test46's trap: the pinned row title overlays the first card or two and renders inside
        // their accessibility frames, so an edge scan there reads white glyphs as an artwork top.
        press(.right, times: 2, gap: 0.3)
        pause(2)
        guard let focusedButtonElement = focusedButton(app),
              focusedButtonElement.frame.width > 80,
              focusedButtonElement.frame.height > focusedButtonElement.frame.width else {
            throw XCTSkip("no focused poster card reported (the 27.0 runtime never reports hasFocus)")
        }
        let f = focusedButtonElement.frame
        let shot = XCUIScreen.main.screenshot()
        let attachment = XCTAttachment(screenshot: shot)
        attachment.name = "49a_ring_mode"
        attachment.lifetime = .keepAlways
        add(attachment)

        func namedFrames(_ identifier: String) -> [CGRect] {
            guard let root = try? app.snapshot() else { return [] }
            var out: [CGRect] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.identifier == identifier { out.append(node.frame) }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }

        let cardRects = namedFrames("poster_card")
        guard let focusedCard = cardRects.min(by: { abs($0.midX - f.midX) < abs($1.midX - f.midX) }) else {
            XCTFail("no `poster_card` element in the tree - `-debug.cardGeometryProbe YES` did not arm `DebugAXIdentifier` (it is read once from NSArgumentDomain at first use), or this is a Release build.")
            return
        }
        let restCards = cardRects
            .filter { abs($0.midX - focusedCard.midX) > focusedCard.width * 0.4 }
            .filter { abs($0.minY - focusedCard.minY) < 60 }
            .sorted { abs($0.midX - focusedCard.midX) < abs($1.midX - focusedCard.midX) }
        guard !restCards.isEmpty else {
            throw XCTSkip("only one card rect on screen (\(cardRects.count) total, focused \(focusedCard)) - nothing to compare the focused card against; rerun")
        }
        let artH = focusedCard.width * 1.5
        NSLog("[BUG93] focusedButton=%@ focusedCard=%@ restCards=%d first=%@",
              "\(f)", "\(focusedCard)", restCards.count, "\(restCards[0])")

        /// Mean luma of the `ringWidthPt`-wide band immediately AFTER `edgeIndex`, so a caller can
        /// tell a bright ring edge from an ordinary artwork edge. Same helper test46 uses.
        func bandLumaAfter(_ profile: [Double], edgeIndex: Int, ptPerPx: CGFloat) -> Double {
            let bandPixels = max(1, Int((ringWidthPt / ptPerPx).rounded()))
            let start = edgeIndex + 1
            let end = min(profile.count, start + bandPixels)
            guard start < end else { return 0 }
            let slice = profile[start..<end]
            return slice.reduce(0, +) / Double(slice.count)
        }

        /// Strongest background-to-content step in a NARROW window around `box`'s own top edge.
        /// 28pt of headroom covers the whole lift (20) plus slack, and the window stops 16pt inside
        /// the card so no feature within the artwork can outscore its edge.
        func topEdge(centreX: CGFloat, box: CGRect) -> (y: CGFloat, strength: Double, bandLumaAfter: Double)? {
            let strip = CGRect(x: centreX - box.width * 0.2, y: box.minY - 28,
                               width: box.width * 0.4, height: 44)
            guard strip.minX > 0, strip.maxX < app.frame.maxX, strip.minY > 0 else { return nil }
            guard let (rows, ptPerPx) = try? rowLuma(in: shot.image, pointRect: strip, windowSize: app.frame.size) else { return nil }
            guard let edge = topEdgeIndex(rows) else { return nil }
            let band = bandLumaAfter(rows, edgeIndex: edge.index, ptPerPx: ptPerPx)
            return (strip.minY + CGFloat(edge.index) * ptPerPx, edge.strength, band)
        }

        /// test46's multi-column idea: one centred column can land on a black poster top and read as
        /// no edge at all, so sample six across the middle 70% and keep the strongest.
        func bestTopEdge(in box: CGRect) -> (y: CGFloat, strength: Double, bandLumaAfter: Double)? {
            var best: (y: CGFloat, strength: Double, bandLumaAfter: Double)?
            for i in 0..<6 {
                let t = (CGFloat(i) + 0.5) / 6
                let centreX = box.minX + box.width * (0.15 + 0.7 * t)
                guard let candidate = topEdge(centreX: centreX, box: box) else { continue }
                if best == nil || candidate.strength > best!.strength { best = candidate }
            }
            return best
        }

        guard let focusedTopRaw = bestTopEdge(in: focusedCard), focusedTopRaw.strength > 0.03 else {
            throw XCTSkip("no usable top edge on the focused card (\(String(describing: bestTopEdge(in: focusedCard)))) - dark artwork against a dark page, rerun")
        }
        // DELIBERATE DIVERGENCE from test46's `focusedIsRingEdge` luma gate. In still mode the
        // neutral ring is `Color.white.opacity(0.85)`, reliably bright, and whether it is drawn at
        // all depends on the OTHER setting - so a brightness test is both possible and necessary
        // there. Here the ring is the user's ACCENT colour (`Theme.Palette.focusRingColor`), and a
        // Crimson or Ocean fixture paints a ring nowhere near a white threshold, so gating on
        // brightness would silently skip the correction and report a 24pt rise on a correct build.
        // What is NOT in doubt is whether the ring is drawn: `-accent_focus_ring YES` is in the
        // argument domain and PosterCard draws the stroke on exactly `accentFocusRing && isFocused`.
        // So the focused card's step IS the ring at the scaled outer edge and the inset artwork's
        // own top is `ringWidth` further down. Corrected unconditionally, as test44 does with its
        // `ringOuterEdgeCompensationPt`; the uncorrected reading is logged too, so a regression that
        // removes the ring shows up in the attachment rather than being mis-corrected in silence.
        let focusedArtworkY = focusedTopRaw.y + ringWidthPt

        var restTop: (y: CGFloat, strength: Double, bandLumaAfter: Double)?
        var tried: [String] = []
        for (i, box) in restCards.enumerated() {
            guard let edge = bestTopEdge(in: box) else { tried.append("card#\(i)=none"); continue }
            tried.append("card#\(i)@x=\(Int(box.minX))=\(String(format: "%.3f", edge.strength))")
            if edge.strength > 0.03 { restTop = edge; break }
        }
        guard let restTop else {
            throw XCTSkip("no rest card yielded a usable top edge after trying \(restCards.count): \(tried.joined(separator: ", ")) - dark artwork, rerun")
        }

        // A resting card draws no ring, so its step is already its inset artwork's own top and needs
        // no correction - the same argument test46 makes.
        let rise = restTop.y - focusedArtworkY
        let uncorrected = restTop.y - focusedTopRaw.y
        // Second, independent reading: `.scaleEffect` is a geometry transform, so if the runtime
        // reports transformed accessibility frames the focused card's own published rect has already
        // grown by the lift. Logged rather than asserted, because whether the frame is transformed is
        // a runtime detail this suite has been burned by assuming before; when it does read, it is
        // the cross-check that says the luma number is not an artefact of one screenshot.
        let geometricRise = restCards[0].minY - focusedCard.minY
        let report = XCTAttachment(string: "ring mode focusedRaw=\(focusedTopRaw) focusedArtworkY=\(focusedArtworkY) restTop=\(restTop) rise=\(rise)pt uncorrected=\(uncorrected)pt geometricRise=\(geometricRise)pt artH=\(artH) focusedCard=\(focusedCard) restCard=\(restCards[0]) tried=[\(tried.joined(separator: ", "))]")
        report.name = "49b_edges"
        report.lifetime = .keepAlways
        add(report)
        NSLog("[BUG93] ring mode rise=%.2fpt uncorrected=%.2fpt geometric=%.2fpt artH=%.1f ringBand=%.3f strengths=%.3f/%.3f",
              rise, uncorrected, geometricRise, artH, focusedTopRaw.bandLumaAfter, focusedTopRaw.strength, restTop.strength)

        // The core assertion. Ring mode's manual scale is derived from `cardFocusLiftRise` so that
        // the artwork's top edge rises by exactly this many points at EVERY Poster Size - which is
        // also the number `PinnedRowTitle.focusLiftAllowance` charges the pinned rows' clip budget,
        // so a drift here is a drift in the rows' geometry too. Accuracy 2.5pt covers the
        // screenshot's point-per-pixel quantisation plus the ~0.4pt difference between the ring's own
        // rise (what is measured) and the inset artwork's (what is asserted).
        XCTAssertEqual(
            rise, expectedRisePt, accuracy: 2.5,
            "ring mode raised the focused card by \(rise)pt, not \(expectedRisePt)pt - the manual scale and Theme.Size.heroPinnedRowFocusLiftAllowance have drifted apart (BUG-93)"
        )

        // No-platter sub-check. The BUG-54/BUG-93 platter is drawn at the BUTTON LABEL's bounds, so
        // it wraps the caption as well as the artwork and shows up as a lighter surface where there
        // should be nothing but page background: the leading strip of the caption row, inboard of the
        // card's own edge but outboard of the caption glyphs (the caption carries
        // `Theme.Spacing.xs` = 8pt of horizontal padding, so its first 6pt are always empty).
        //
        // DELIBERATE DIVERGENCE from the spec'd "same band 40pt further left": `Theme.Spacing.rowGap`
        // is 28, so a reference band 40pt to the left lands 12pt INSIDE the previous card and would
        // compare a platter against a poster. The reference is taken 20pt further left instead, still
        // inside the inter-card gap and genuine page background. The near band moves just INSIDE the
        // card's leading edge for the same reason it discriminates better: the platter's own rect
        // starts at the label bounds, so that is where it is brightest; outside those bounds one is
        // reading its spill.
        // Derived from a RESTING card's rect, which is the unscaled layout box: its caption starts
        // `Theme.Spacing.md` below the artwork, and the focused card's caption is that plus the
        // lift's own bottom expansion (`CardCaptionFocusDrop` pays exactly `cardFocusLiftRise`).
        // Not derived from the focused rect, which is mid-scale.
        let captionTop = restCards[0].maxY + 16 + expectedRisePt
        let bandHeight = min(50, max(0, app.frame.maxY - captionTop - 4))
        if bandHeight >= 10, focusedCard.minX - 26 > 0 {
            func meanLuma(x: CGFloat) throws -> Double? {
                let rect = CGRect(x: x, y: captionTop, width: 6, height: bandHeight)
                guard rect.minX > 0, rect.maxX < app.frame.maxX, rect.maxY < app.frame.maxY else { return nil }
                let cols = try columnLuma(in: shot.image, pointRect: rect, windowSize: app.frame.size)
                guard !cols.isEmpty else { return nil }
                return cols.reduce(0, +) / Double(cols.count)
            }
            if let inside = try meanLuma(x: focusedCard.minX), let background = try meanLuma(x: focusedCard.minX - 26) {
                let delta = inside - background
                NSLog("[BUG93] caption-row platter probe inside=%.4f background=%.4f delta=%.4f bandY=%.1f bandH=%.1f",
                      inside, background, delta, captionTop, bandHeight)
                let platter = XCTAttachment(string: "inside=\(inside) background=\(background) delta=\(delta) captionTop=\(captionTop) bandH=\(bandHeight)")
                platter.name = "49c_platter_probe"
                platter.lifetime = .keepAlways
                add(platter)
                XCTAssertLessThan(
                    delta, 0.05,
                    "the focused card's caption row is \(delta) brighter at its leading edge than the gap beside it - a focus platter is being drawn around artwork + caption (BUG-93; ring mode must use RingCardButtonStyle, never a bare .borderless)"
                )
            }
        }
        // No `else`/skip: like test46's left-edge guard this is the cheap best-effort half. The rise
        // assertion above is this test's real gate.
    }

    // MARK: - BUG-91 (beta.17): the card-depth rail must trace the picture, not the card

    /// u/mrStevenx3, beta.17 close-up: "a visible empty band between the artwork and the
    /// translucent card frame, on the top and left edges of every card". Not a focus artefact - it
    /// is there at rest, on every card, whenever "No Zoom on Focus" (or the accent ring) is on.
    ///
    /// Cause: `ringInset` reserves a `ringWidth` band around the picture in those modes, so the
    /// artwork is drawn 8pt narrower than the card. `PosterCard`/`LandscapeCard` then re-framed
    /// back up to the card's outer size and attached `.nuvioCardDepth` to THAT, so the depth rail
    /// traced the outer rect while the picture sat 4pt inside it. The rail is the "translucent
    /// frame" in the report and the reserved band is the gap. Fixed by attaching the modifier to
    /// the inset artwork, with the inset radius.
    ///
    /// **Oracle is geometry, not pixels**, and deliberately so - the same argument test47 makes.
    /// The rail is a 1-2pt hairline whose width and opacity are user settings, drawn over
    /// arbitrary poster art; "is it 4pt outside the picture" is precisely the sub-band distinction
    /// the luma edge finder in test44/test46 already has to hedge around. `card_depth_rail` and
    /// `poster_artwork` are DEBUG-only accessibility identifiers (see `DebugAXIdentifier`,
    /// PosterCard.swift) that publish the two rects the fix is about.
    func test50DepthRailHugsArtworkInStillMode() throws {
        // Mirrors PosterCard.swift's `let ringWidth: CGFloat = 4`. KEEP IN SYNC (same literal
        // test46/test49 carry - this target drives the app as a black box, no `@testable import`).
        let ringWidthPt: CGFloat = 4

        /// Every frame in the AX tree carrying `identifier`. Read from ONE `snapshot()` like
        /// `buttonSnapshots`, rather than through `app.descendants(...)`, because there is one of
        /// these per visible card and an element-query sweep over all of them is minutes of
        /// round-trips.
        func namedFrames(_ app: XCUIApplication, _ identifier: String) -> [CGRect] {
            guard let root = try? app.snapshot() else { return [] }
            var out: [CGRect] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.identifier == identifier { out.append(node.frame) }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }

        /// One UNFOCUSED poster card's three published rects: the card's outer box, the depth
        /// rail, and the inset artwork.
        ///
        /// Unfocused on purpose. A focused card in either zoom mode is inside a `.scaleEffect`, so
        /// its painted rects are not its layout rects; in still mode it also carries the neutral
        /// ring. The band under test is static by design (never focus-linked, see `ringInset`), so
        /// a neighbour at rest is the clean case and the only one worth measuring.
        ///
        /// The pairing is by containment rather than by index: `poster_card`, `card_depth_rail`
        /// and `poster_artwork` are published once per visible card and the tree gives no
        /// parent/child relation between them that survives the snapshot walk.
        func cardRects(_ app: XCUIApplication, leg: String) throws -> (card: CGRect, rail: CGRect, artwork: CGRect) {
            guard let focused = focusedButton(app), focused.frame.width > 80,
                  focused.frame.height > focused.frame.width else {
                throw XCTSkip("[\(leg)] no focused poster card reported (the 27.0 runtime never reports hasFocus)")
            }
            let f = focused.frame
            // Diagnostic, not an assertion: a card BUTTON's accessibility frame is wider than the
            // card box it wraps, because the focus treatments' drop shadow (radius 22) is part of
            // the button's painted bounds. Logged here because test46's cheap left-edge sub-check
            // measures the artwork's edge against exactly this frame and therefore carries that
            // spill as an unexplained offset.
            NSLog("[BUG91] %@ focusedButton=%@", leg, "\(f)")
            let cards = namedFrames(app, "poster_card")
            let rails = namedFrames(app, "card_depth_rail")
            let artworks = namedFrames(app, "poster_artwork")
            guard !cards.isEmpty else {
                XCTFail("[\(leg)] no `poster_card` element in the tree - `-debug.cardGeometryProbe YES` did not arm `DebugAXIdentifier` (it is read once from NSArgumentDomain at first use), or this is a Release build.")
                throw XCTSkip("[\(leg)] card geometry probe not armed")
            }
            guard !rails.isEmpty else {
                XCTFail("[\(leg)] `poster_card` is published but `card_depth_rail` is not - the depth overlay is not being rendered at all even though debug_env reported depth=1. Check the Posters SURFACE toggle (Settings > Appearance > Card Depth > Posters), which is separate from the master switch `debug_env` reports.")
                throw XCTSkip("[\(leg)] no depth rail rendered")
            }
            // Same row as the focused card, and not the focused card itself. An accessibility
            // frame's top is a layout property, unaffected by any paint-time focus transform, so
            // every card in the row shares the focused card's `minY` (the same argument test46
            // makes for its own rest-candidate filter).
            let candidates = cards
                .filter { abs($0.minY - f.minY) < 60 && abs($0.midX - f.midX) > f.width * 0.4 }
                .sorted { abs($0.midX - f.midX) < abs($1.midX - f.midX) }
            for box in candidates {
                let probe = box.insetBy(dx: -2, dy: -2)
                guard let rail = rails.first(where: { probe.contains($0) }),
                      let artwork = artworks.first(where: { probe.contains($0) }) else { continue }
                return (box, rail, artwork)
            }
            throw XCTSkip("[\(leg)] \(cards.count) card rect(s), \(rails.count) rail(s), \(artworks.count) artwork(s) on screen but no unfocused card carried all three - the row may have scrolled between the walk and the snapshot; rerun")
        }

        /// The whole measurement for one launch configuration.
        func measure(_ arguments: [String], leg: String, shotName: String) throws -> (card: CGRect, rail: CGRect, artwork: CGRect) {
            // Card Depth revival review P3-4 (2026-10-23): Card Depth is forced on for this launch
            // (`-debug.cardDepthOn YES`: master + every surface, DEBUG, never written or synced), so
            // the leg measures the rail on every fixture instead of skipping when the synced setting
            // is off; on a RoundedRectangle card that rail is `CardDepthBitmapLayers`.
            let app = launchToHome(
                extraArguments: ["-debug.cardGeometryProbe", "YES", "-debug.cardDepthOn", "YES"] + arguments,
                forceFreshLaunch: true
            )
            openTab(app, named: "Home")

            // Fixture precondition, loud and self-describing (suite convention): with Card Depth
            // off there is no rail to measure and every assertion below would pass vacuously.
            let env = app.staticTexts["debug_env"]
            guard env.waitForExistence(timeout: 15) else {
                XCTFail("[\(leg)] debug_env probe missing - it is DEBUG-only (HomeView.swift); is this a Release build, or did Home never mount?")
                throw XCTSkip("[\(leg)] no debug_env")
            }
            guard let depth = Self.probeValue(env.label, key: "depth") else {
                XCTFail("[\(leg)] could not parse `depth=` out of debug_env ('\(env.label)') - the probe's spelling changed; it is append-only by contract")
                throw XCTSkip("[\(leg)] unparseable debug_env")
            }
            guard depth == 1 else {
                throw XCTSkip("FIXTURE ASSUMPTION UNMET - Card Depth is OFF on this fixture (debug_env depth=0), so no depth rail is drawn and there is nothing to measure. BUG-91 only exists when the rail is drawn, so this gate needs it on: set Settings > Appearance > Card Depth on for the 'Chris' profile on the FA87 simulator and rerun. Note that test27 and test30 both end by calling `restoreAppearanceBaseline`, which turns it OFF, so a full-suite run leaves the fixture in exactly the state that skips this test.")
            }

            // test46's trap, same walk: the pinned row title overlays the first card or two, so
            // step two cards in before measuring anything near a card's top edge.
            press(.down, times: 3)
            press(.left, times: 6, gap: 0.3)
            press(.right, times: 2, gap: 0.3)
            pause(2)
            shot(app, shotName)
            return try cardRects(app, leg: leg)
        }

        // ---- Leg A: still mode. `ringInset` reserves the band, so the rail must sit exactly
        // `ringWidth` inside the card on every edge - which is the same thing as sitting exactly
        // on the picture.
        let still = try measure(["-no_zoom_on_focus", "YES"], leg: "still", shotName: "50a_still_mode_rows")
        let stillReport = XCTAttachment(string: "still card=\(still.card) rail=\(still.rail) artwork=\(still.artwork)")
        stillReport.name = "50b_still_rects"
        stillReport.lifetime = .keepAlways
        add(stillReport)
        NSLog("[BUG91] still card=%@ rail=%@ artwork=%@", "\(still.card)", "\(still.rail)", "\(still.artwork)")

        // The rail against the PICTURE. Not a tautology even though both are published on the same
        // view today: that is precisely the invariant BUG-91 broke, and the way it broke was one of
        // the two moving to the outer frame while the other stayed put.
        XCTAssertEqual(still.rail.minX, still.artwork.minX, accuracy: 0.5,
                       "depth rail's left edge is off the picture's - BUG-91's reported band on the left edge")
        XCTAssertEqual(still.rail.minY, still.artwork.minY, accuracy: 0.5,
                       "depth rail's top edge is off the picture's - BUG-91's reported band on the top edge")
        XCTAssertEqual(still.rail.width, still.artwork.width, accuracy: 0.5, "depth rail is not the picture's width (BUG-91)")
        XCTAssertEqual(still.rail.height, still.artwork.height, accuracy: 0.5, "depth rail is not the picture's height (BUG-91)")

        // The rail against the CARD, so the pair above cannot be satisfied by a rail and an artwork
        // that moved to the outer rect together.
        XCTAssertEqual(still.rail.minX, still.card.minX + ringWidthPt, accuracy: 1,
                       "the rail should start \(ringWidthPt)pt inside the card's leading edge (card \(still.card), rail \(still.rail)) - BUG-91")
        XCTAssertEqual(still.rail.minY, still.card.minY + ringWidthPt, accuracy: 1,
                       "the rail should start \(ringWidthPt)pt below the card's top edge (card \(still.card), rail \(still.rail)) - BUG-91")
        XCTAssertEqual(still.rail.width, still.card.width - 2 * ringWidthPt, accuracy: 1,
                       "with the band reserved the rail should be \(2 * ringWidthPt)pt narrower than the card (card \(still.card.width), rail \(still.rail.width)) - BUG-91")
        XCTAssertEqual(still.rail.height, still.card.height - 2 * ringWidthPt, accuracy: 1,
                       "with the band reserved the rail should be \(2 * ringWidthPt)pt shorter than the card (card \(still.card.height), rail \(still.rail.height)) - a rail hoisted onto the lockup would fail here by the caption's height")

        // ---- Leg B: the default configuration (ring off, zoom on) reserves no band, so the rail
        // must trace the card's full rect exactly as it always did. This is the byte-identical half
        // of the fix's contract: with `inset == 0` the old and the new attachment points are the
        // same box.
        let bare = try measure(["-no_zoom_on_focus", "NO", "-accent_focus_ring", "NO"],
                               leg: "default", shotName: "50c_default_mode_rows")
        let bareReport = XCTAttachment(string: "default card=\(bare.card) rail=\(bare.rail) artwork=\(bare.artwork)")
        bareReport.name = "50d_default_rects"
        bareReport.lifetime = .keepAlways
        add(bareReport)
        NSLog("[BUG91] default card=%@ rail=%@", "\(bare.card)", "\(bare.rail)")
        XCTAssertEqual(bare.rail.width, bare.card.width, accuracy: 1,
                       "with no ring band reserved the rail must trace the card's full width (card \(bare.card.width), rail \(bare.rail.width)) - the BUG-91 fix must be a no-op in the default configuration")
        XCTAssertEqual(bare.rail.height, bare.card.height, accuracy: 1,
                       "with no ring band reserved the rail must trace the card's full height (card \(bare.card.height), rail \(bare.rail.height))")
        XCTAssertEqual(bare.rail.minX, bare.card.minX, accuracy: 1,
                       "default-configuration rail is horizontally offset from the card - the BUG-91 fix must be a no-op here")
        XCTAssertEqual(bare.rail.minY, bare.card.minY, accuracy: 1,
                       "default-configuration rail is vertically offset from the card - the BUG-91 fix must be a no-op here")
    }


    // MARK: - rc1 (2026-08-30): pinned row titles on the artwork, only at Poster Size = Large

    /// Reads `k=v` out of one of Home's invisible DEBUG probe labels (`debug_env`,
    /// `debug_pinned`). Returns nil when the key is absent or not an integer, so callers can fail
    /// loudly with the raw label rather than assert on a silently-defaulted 0.
    /// String twin of `probeValue`, for probe fields that carry a token rather than a number
    /// (`beltFadeReason=standdown`). Same exact-key parsing.
    private static func probeToken(_ label: String, key: String) -> String? {
        for token in label.split(separator: " ") {
            let parts = token.split(separator: "=", maxSplits: 1)
            guard parts.count == 2, String(parts[0]) == key else { continue }
            return String(parts[1])
        }
        return nil
    }

    private static func probeValue(_ label: String, key: String) -> Int? {
        for token in label.split(separator: " ") {
            let parts = token.split(separator: "=", maxSplits: 1)
            guard parts.count == 2, String(parts[0]) == key else { continue }
            return Int(parts[1])
        }
        return nil
    }

    /// rc1 tester report: "Titles continue to overlap the posters and thumbnails, whether I move to
    /// the right or not. Only at Large poster size."
    ///
    /// Sim-reproduced on the FA87 fixture 2026-08-30 with hard numbers: a focused poster catalog
    /// row at a SETTLED rest logged `[HomeScrollProbe] title row=…recs_series_for_you
    /// margin=-86..-100 slide=72 net=-14..-28 cap=64 intr=46`. The row's top parked ~90-100pt under
    /// the pinned hero's clip edge, the BUG-37 slide saturated at its absolute 72pt cap, `net` went
    /// NEGATIVE — the invariant `PinnedRowTitleProbe`'s own doc names as the regression to watch —
    /// and the title painted 46pt into the first poster's artwork (66pt on the FOCUSED card, once
    /// the ~20pt system lift is counted; see `intrLifted=`). At Medium the focusable link frame
    /// fits the rows viewport and none of it fires, which is the report's "only at Large".
    ///
    /// The fix under test is the settle re-reveal (`PinnedRowSettle`, BrowseComponents): once the
    /// scroll settles with the focused row's title clipped, the ROWS scroll view (never the pinned
    /// hero) is animated down by exactly the shortfall, bounded so the focused card stays visible.
    ///
    /// **Oracle: the app's own geometry**, via the `debug_pinned` probe, not pixels — deliberately,
    /// and the reason is worth keeping: the pinned title is offset by a `visualEffect`, which is a
    /// RENDER-time transform and by design invisible to layout, so the title's AX frame reports its
    /// UN-slid position and a frame-based clearance check would pass while the rendered title sat
    /// on the artwork (a vacuous green of exactly the kind this suite has been burned by). A
    /// luma-based check on the rendered title is no better: near-white caption text over bright
    /// poster art has no separable signature. `debug_pinned` carries the same `margin`/`net` the
    /// device log prints, measured from the real geometry including the slide — so it is both
    /// exact and the number the report is written in. A screenshot is still attached for review.
    ///
    /// Prerequisites fail LOUDLY (suite convention): a missing probe is an `XCTFail`, a fixture in
    /// the wrong Poster Size or hero mode is a self-describing `XCTSkip`.
    func test47LargePinnedRowTitleClearsArtwork() throws {
        // A prior still-mode process (test46) must not be reused: the settle probe reads its
        // geometry. Home Stage & Strip (W3): Poster Size is synced profile state and FA87 is
        // Medium, so the DEBUG `-debug.posterSizeOverride large` knob (`PosterStyleDebugOverride`,
        // app-wide) supplies the Large premise this leg used to skip on.
        let app = launchToHome(extraArguments: ["-debug.posterSizeOverride", "large"], forceFreshLaunch: true)
        openTab(app, named: "Home")
        pause(1.5)

        // Poster Size gate. The override above should make this Large, but it must not DEPEND on
        // that silently: `debug_env` already publishes the live `PosterStyle.width`, so read it.
        // Artwork height is width x 1.5 (Theme.Size's own table): Small 183pt wide, Medium 220,
        // Large ~269 — so >= 260 is Large.
        let env = app.staticTexts["debug_env"]
        guard env.waitForExistence(timeout: 15) else {
            XCTFail("debug_env probe missing — it is DEBUG-only (HomeView.swift); is this a Release build, or did Home never mount?")
            return
        }
        let envLabel = env.label
        guard let posterWidth = Self.probeValue(envLabel, key: "w") else {
            XCTFail("could not parse `w=` out of debug_env ('\(envLabel)') — the probe's spelling changed; it is append-only by contract")
            return
        }
        guard posterWidth >= 260 else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — Poster Size is not Large (debug_env w=\(posterWidth); Large is ~269pt). The rc1 defect this gate covers only reproduces at Large, where the focusable link frame (artwork + 175.5 ~= 579pt) hits the reveal regime that parks tall frames under the pinned clip edge (PosterCard.swift ~L730). Set Settings > Appearance > Poster Size to Large on this fixture and rerun.")
        }

        // Walk down off the hero CTA into the rows. Existence-driven, no `hasFocus` reliance
        // (house rule — the 27.0 runtime never reports it); three Downs clears Continue Watching /
        // Upcoming into a poster catalog row on this fixture, the same walk test44/test46 use.
        press(.down, times: 3, gap: 0.9)
        // Comfortably longer than everything the rest has to get through: the settle debounce
        // (0.25s), the correction animation (0.25s), the belt's fadeDelay (0.7s), and the
        // corrector's own re-check chain (up to 3 hops of 0.25s — the `clearance-late` path, which
        // gate 2 below fails on rather than skips). 3s rather than a tighter number specifically
        // so that gate 2's XCTFail can never be a timing artefact.
        pause(3.0)
        shot(app, "47a_focused_poster_row_settled")

        let probe = app.staticTexts["debug_pinned"]
        guard probe.waitForExistence(timeout: 10) else {
            XCTFail("debug_pinned probe missing — it is DEBUG-only (HomeView.swift); is this a Release build?")
            return
        }
        let line = probe.label
        let report = XCTAttachment(string: "\(line)\n(env: \(envLabel))")
        report.name = "47b_settle_line"
        report.lifetime = .keepAlways
        add(report)
        NSLog("[RC1] %@", line)

        guard !line.hasSuffix(" -") else {
            throw XCTSkip("no pinned settle was ever reported ('\(line)') — the settle re-reveal is armed only in Home's PINNED (Nuvio-style) hero container, so this fixture is running the classic in-scroll hero. Turn Settings > Home Screen > Nuvio-style hero on and rerun.")
        }
        guard Self.probeValue(line, key: "margin") != nil else {
            throw XCTSkip("the last settle reported no focused pinned row ('\(line)') — the Down walk did not land inside a pinned row, so there is nothing to measure. Rerun; if it persists the walk needs re-tuning for this fixture's row order.")
        }
        guard let net = Self.probeValue(line, key: "net"),
              let margin = Self.probeValue(line, key: "margin") else {
            XCTFail("could not parse `net=`/`margin=` out of debug_pinned ('\(line)')")
            return
        }

        // Gate 1 — VISIBILITY. `net` is the title's top relative to the clip edge AFTER the slide.
        // `net >= 0` is the settled-rest invariant (BrowseComponents ~L427); below it the title is
        // cut off at the top. 2pt of slack is the probe's own bucket width, not a tolerance for
        // the defect (which measured -14..-28).
        XCTAssertGreaterThanOrEqual(
            net, -2,
            "settled pinned rest still leaves net=\(net) (margin=\(margin)) — the row title is clipped at the pinned hero's edge, which is the rc1 report reproducing at Poster Size = Large. Full settle line: \(line)"
        )

        // Gate 2 — INTRUSION, which is what the tester actually complained about ("titles overlap
        // the posters"). Asserted on the LIFTED metric (`intrLifted`), not the pre-lift `intr`:
        // the title rides over whichever card holds FOCUS, and the system focus lift has already
        // raised that card's artwork ~20pt, so the pre-lift number is systematically 20pt
        // optimistic. That was the exact blind spot in the rc1 device log — its `intr=46` was
        // really 66 on the card being looked at — and asserting on it would let this gate pass
        // green while the tester still saw the overlap.
        //
        // Codex r1 P1 is why this is a separate assertion rather than a corollary of gate 1: a
        // rest can satisfy `net >= 0` while still painting title onto the poster. The corrector
        // now targets exactly this number — a corrected rest lands at `slide == clearanceLift`,
        // i.e. `intrLifted == 0`.
        //
        // A missing `intrLifted=` is a FAILURE, not a skip (Codex r5 P2-2). Skipping it silently
        // is exactly the vacuous-green class this harness documents: the test would pass on `net`
        // alone while the intrusion — the thing the tester actually reported — went unverified.
        // The field is absent only when the settle report says `clearance=?`, i.e. the row's title
        // never published its measurement, and that is itself a regression this gate should catch:
        // the corrector re-checks and re-arms for precisely that case (`clearance-late`,
        // BrowseComponents), so a measurement still missing three seconds after the walk is a
        // broken title, not a slow one.
        XCTAssertEqual(app.state, .runningForeground, "app must survive the settle re-reveal's scroll correction")
        guard let liftedIntrusion = Self.probeValue(line, key: "intrLifted") else {
            XCTFail("settle report carried no clearance — title measurement missing, intrusion unverified. Full settle line: \(line)")
            return
        }
        XCTAssertLessThanOrEqual(
            liftedIntrusion, 2,
            "settled pinned rest leaves the row title \(liftedIntrusion)pt past the FOCUSED card's artwork top edge — this is the rc1 report verbatim (the sim repro measured intr=46 pre-lift at Large, 66 once the ~20pt focus lift is counted). Full settle line: \(line)"
        )

        // Gate 3 (Wave 10) — CONSISTENCY. The tester's request was not only "the poster is never
        // cut off" but "rows land in the same place every time", and the corrector now normalizes
        // every settled focused rest to one canonical target (`margin == 0`). One row landing
        // correctly proves the geometry; three rows landing in the SAME place proves the property
        // the user actually feels. Walk down a row at a time, letting each settle, and collect the
        // margins.
        var margins: [(row: String, margin: Int, rowH: Int)] = []
        for step in 0..<3 {
            press(.down, times: 1, gap: 0.9)
            pause(2.5)   // settle debounce + up to two corrections and their settles
            shot(app, "47c\(step)_canonical_rest")
            let stepLine = probe.label
            let stepReport = XCTAttachment(string: stepLine)
            stepReport.name = "47c\(step)_settle_line"
            stepReport.lifetime = .keepAlways
            add(stepReport)
            NSLog("[WAVE10] consistency step=%d %@", step, stepLine)
            guard let stepMargin = Self.probeValue(stepLine, key: "margin") else { continue }
            let stepRow = Self.probeToken(stepLine, key: "row") ?? "?"
            // A row at the BOTTOM of the content legitimately cannot reach the canonical target —
            // there is no scroll range left to move it with, so the corrector reports
            // `endOfContent=1` and leaves it where it is (Codex Wave 10 r2). Excluding it is not
            // papering over a failure: asserting the canonical margin on a row the geometry cannot
            // move would be asserting something untrue, and the corrector is behaving correctly by
            // declining. Deliberately NOT extended to any other `nudge=0` line — every other one
            // means the rest already IS canonical.
            if Self.probeValue(stepLine, key: "endOfContent") == 1 {
                NSLog("[WAVE10] consistency step=%d skipped (end of content, cannot reach target): %@", step, stepLine)
                continue
            }

            // Wave G per-step gates. A row that fails any of these did not reach a healthy rest
            // at all, so grouping it below (which is about CONSISTENCY between healthy rests)
            // would be comparing a healthy row against a broken one.
            if let inBand = Self.probeValue(stepLine, key: "inBand") {
                XCTAssertEqual(
                    inBand, 1,
                    "row '\(stepRow)' settled outside its legibility band (margin=\(stepMargin)) — Wave G replaced the single canonical target with a per-row-height band, but every settled rest still has to land inside it. Full settle line: \(stepLine)"
                )
            } else {
                XCTFail("settle line for row '\(stepRow)' carries no inBand= — the band cannot be computed before the row's title has measured itself, but a settled rest three seconds after the walk should have one. Full settle line: \(stepLine)")
            }
            if let beltFaded = Self.probeValue(stepLine, key: "beltFaded") {
                XCTAssertEqual(
                    beltFaded, 0,
                    "row '\(stepRow)' left its title hidden by the visibility belt at a settled rest (margin=\(stepMargin)) — the belt is the terminal fallback for an uncorrectable rest, not something a healthy row on an ordinary walk should ever need. Full settle line: \(stepLine)"
                )
            }
            if let pull = Self.probeValue(stepLine, key: "pull") {
                XCTAssertEqual(
                    pull, 0,
                    "row '\(stepRow)' needed a pull-back correction to settle (margin=\(stepMargin)) — the pull-back detector exists to stand down a fighting device, not to be exercised on an ordinary walk. Full settle line: \(stepLine)"
                )
            }

            guard let stepRowH = Self.probeValue(stepLine, key: "rowH") else { continue }
            // Rows repeat only if the walk failed to move; dedupe so three readings of one row
            // cannot pass this vacuously.
            if !margins.contains(where: { $0.row == stepRow }) {
                margins.append((row: stepRow, margin: stepMargin, rowH: stepRowH))
            }
        }

        let summary = margins.map { "\($0.row)=\($0.margin)(rowH=\($0.rowH))" }.joined(separator: ", ")
        guard margins.count >= 3 else {
            throw XCTSkip("only \(margins.count) distinct pinned row(s) settled during the consistency walk (\(summary)) — the walk did not reach three poster rows, or ran into the end of the content where the corrector cannot reach the canonical target. Nothing to compare. Rerun; if it persists the walk needs re-tuning for this fixture's row order.")
        }
        // 2026-09-04 (Wave G rebase): the corrector's dead zone is 4pt, so 5 is that plus the
        // probe's own rounding — same tolerance as before, now applied WITHIN a row-height
        // group rather than across all three walked rows. Wave G's band is keyed to the row's
        // own lockup extent (`PinnedRowSettle` design doc), so rows of different heights
        // legitimately rest at different margins now; comparing all three against one number
        // would assert something the design no longer promises. What the design DOES still
        // promise is consistency BETWEEN rows that share a height — e.g. two catalog rows should
        // land at the same margin as each other, even if a collection row beside them does not.
        let canonicalTolerance = 5
        let byRowHeight = Dictionary(grouping: margins, by: { $0.rowH })
        for (rowH, group) in byRowHeight where group.count >= 2 {
            let groupSummary = group.map { "\($0.row)=\($0.margin)" }.joined(separator: ", ")
            let spread = (group.map(\.margin).max() ?? 0) - (group.map(\.margin).min() ?? 0)
            XCTAssertLessThanOrEqual(
                spread, canonicalTolerance,
                "rows sharing rowH=\(rowH) settled \(spread)pt apart (\(groupSummary)) — same-height rows are supposed to land at the same margin, which is the tester's actual complaint even when each individual rest is legible. All rows this walk: \(summary)"
            )
        }

        // Gate 4 (Wave G, BUG-87) — IDLE DRIFT. The tester's "constantly trying to move back" was
        // an unbounded corrector loop: a landed correction is motion, motion re-arms
        // verification, the engine reveals the frame back toward its own rest, and the cycle
        // repeats forever with nobody touching the remote. Sample the currently-focused row's
        // settle line at rest, hands off, and prove the margin holds still and nothing is still
        // firing.
        var idleSamples: [String] = []
        for i in 0..<10 {
            let line = probe.label
            idleSamples.append(line)
            let idleReport = XCTAttachment(string: line)
            idleReport.name = "47d\(i)_idle_sample"
            idleReport.lifetime = .keepAlways
            add(idleReport)
            pause(0.5)
        }
        NSLog("[WAVEG] idle drift samples: %@", idleSamples.joined(separator: " || "))

        var idleMargins: [Int] = []
        var idleSeqValues: Set<String> = []
        var idleCorrNValues: [Int] = []
        for line in idleSamples {
            // A missing `seq=` is a failure, not a skip (matches gate 2's `intrLifted=` rule):
            // the settle line is append-only by contract, so a probe sampled while the row is
            // mounted should always carry it.
            guard let seq = Self.probeToken(line, key: "seq") else {
                XCTFail("idle settle sample carries no seq= — the settle line is append-only by contract. Full sample: \(line)")
                continue
            }
            idleSeqValues.insert(seq)
            if let margin = Self.probeValue(line, key: "margin") { idleMargins.append(margin) }
            if let pull = Self.probeValue(line, key: "pull") {
                XCTAssertEqual(pull, 0, "idle sample required a pull-back correction with nobody touching the remote (BUG-87). Full sample: \(line)")
            }
            if let pbDisarm = Self.probeValue(line, key: "pbDisarm") {
                XCTAssertEqual(pbDisarm, 0, "idle sample shows the pull-back detector disarmed (BUG-87 — the corrector fought itself into a stand-down with no input). Full sample: \(line)")
            }
            if let corrN = Self.probeValue(line, key: "corrN") { idleCorrNValues.append(corrN) }
            if Self.probeValue(line, key: "nudge") == 0,
               let protB = Self.probeValue(line, key: "protB"),
               let vh = Self.probeValue(line, key: "vh") {
                XCTAssertLessThanOrEqual(
                    protB, vh + 2,
                    "an idle, non-nudging sample reports protB=\(protB) beyond the viewport vh=\(vh). Full sample: \(line)"
                )
            }
        }

        XCTAssertLessThanOrEqual(
            idleSeqValues.count, 2,
            "idle sampling over 5s produced \(idleSeqValues.count) distinct seq= values (\(idleSeqValues.sorted().joined(separator: ", "))) — an idle row with nobody touching the remote should settle at most once more after the walk above, not keep re-settling (BUG-87's unbounded corrector loop). Samples: \(idleSamples.joined(separator: " || "))"
        )
        if idleMargins.count >= 2 {
            let idleDrift = (idleMargins.max() ?? 0) - (idleMargins.min() ?? 0)
            XCTAssertLessThanOrEqual(
                idleDrift, 4,
                "idle margin drifted \(idleDrift)pt over 5s with nobody touching the remote (\(idleMargins)) — BUG-87: the corrector re-firing on its own motion, or an external mover (the hero block's height, most likely) still shifting the row. Samples: \(idleSamples.joined(separator: " || "))"
            )
        }
        // `1..<idleCorrNValues.count` traps when the array is empty (an invalid range) — guarded
        // the same way the hero-probe rows-reorder check above guards `1..<rowsLines.count`.
        if idleCorrNValues.count >= 2 {
            for i in 1..<idleCorrNValues.count {
                XCTAssertLessThanOrEqual(
                    idleCorrNValues[i], idleCorrNValues[i - 1],
                    "corrN grew from \(idleCorrNValues[i - 1]) to \(idleCorrNValues[i]) between idle samples \(i - 1) and \(i) — a correction fired with nobody touching the remote (BUG-87). Samples: \(idleSamples.joined(separator: " || "))"
                )
            }
        }

        // Gate 5 (optional, Wave G, BUG-88) — HORIZONTAL WALK. Each focus step within a row is
        // its own vertical reveal, so the same corrector this file gates on vertical walks can in
        // principle be provoked by moving along one. Prove a short horizontal walk still settles
        // inside the band with at most one extra correction.
        let corrNBeforeHorizontalWalk = idleCorrNValues.last
        press(.right, times: 3, gap: 0.9)
        pause(2)
        let horizontalWalkLine = probe.label
        let horizontalWalkReport = XCTAttachment(string: horizontalWalkLine)
        horizontalWalkReport.name = "47e_horizontal_walk"
        horizontalWalkReport.lifetime = .keepAlways
        add(horizontalWalkReport)
        NSLog("[WAVEG] horizontal walk settle: %@", horizontalWalkLine)
        if let inBand = Self.probeValue(horizontalWalkLine, key: "inBand") {
            XCTAssertEqual(inBand, 1, "row failed to settle inside its band after a 3-step horizontal walk (BUG-88). Full settle line: \(horizontalWalkLine)")
        }
        if let pull = Self.probeValue(horizontalWalkLine, key: "pull") {
            XCTAssertEqual(pull, 0, "horizontal walk required a pull-back correction (BUG-88). Full settle line: \(horizontalWalkLine)")
        }
        if let corrNBeforeHorizontalWalk, let corrNAfterHorizontalWalk = Self.probeValue(horizontalWalkLine, key: "corrN") {
            XCTAssertLessThanOrEqual(
                corrNAfterHorizontalWalk, corrNBeforeHorizontalWalk + 1,
                "corrN grew from \(corrNBeforeHorizontalWalk) to \(corrNAfterHorizontalWalk) across a 3-step horizontal walk — more than one correction fired for lateral movement inside the same row (BUG-88). Full settle line: \(horizontalWalkLine)"
            )
        }
    }


    // MARK: - Wave 9(a): the visibility belt is the TERMINAL fallback

    /// Device pass, Living Room ATV: on hardware the pinned rows park ~75pt deeper than the
    /// simulator's (tab-bar occlusion, the BUG-66 family — device `margin=-99 rowB=480` against sim
    /// `-25 / 404` at the same `vh=455`). That makes some Large rests UNSATISFIABLE: the corrector
    /// was honest about it (`nudge=19 bound=19`, then `bound=0`), but the title still sat painted
    /// across the poster for seconds, because the belt that exists for exactly this case never
    /// fired. The corrector and the belt had livelocked — every re-fired correction stamped motion,
    /// and the belt's rest-gate waits for stillness. See `PinnedRowSettle`'s header for the full
    /// chain and the three changes that close it.
    ///
    /// **Two abandoned repro attempts, both worth keeping so they are not retried.**
    ///
    /// 1. A straight-down walk (2026-08-31 run #1). It settled at `margin=+24 net=+24 deficit=0` —
    ///    a healthy top-visible rest where `beltFaded=0` is the CORRECT answer. Downward reveals
    ///    park Large rows top-visible in the simulator; there was no clipping to hide.
    ///
    /// 2. Forcing the clip with `-debug.pinnedTitleMaxSlide 2` (2026-08-31 run #2). It produced
    ///    `net=-78 intr=-25 beltFaded=0` — and that is ALSO correct behaviour, for a reason worth
    ///    stating: pinning the slide at 2pt leaves the title fully clipped ABOVE the edge, i.e.
    ///    invisible, with zero artwork contamination. `PinnedRowTitle.reading`'s `stillOnScreen`
    ///    term stands the belt down there by design — there is nothing on the poster to hide. The
    ///    override PREVENTS the intrusion instead of exhibiting it, so it is the wrong tool: the
    ///    defect is a title that is PARTIALLY visible and sitting on artwork, which a cap that
    ///    small cannot produce. The override is gone from this test entirely.
    ///
    /// Wave 10 update: the fix removed this geometry from the simulator entirely, in two steps,
    /// and leg A now recreates both.
    ///
    /// The first attempt was `-debug.pinnedSettleDisarm YES` alone — turn the corrector off so a
    /// deep park stays unfixed. That was not enough, and the 2026-09-01 run said why in the
    /// clearest possible terms: `vh=524`. The hero compression had already given the rows the
    /// 68pt they were short, so every down→up park settled HEALTHY at `margin≈+22` with nothing
    /// for a corrector to fix or a belt to hide. The premise guard failed for the best available
    /// reason — production geometry now fits.
    ///
    /// So the leg also passes `-debug.pinnedHeroCompressionOff YES`, which returns the pinned hero
    /// to its pre-Wave-10 height and the rows viewport to ~455. That is honest archaeology rather
    /// than a synthetic construction: the belt is being tested against the exact device geometry it
    /// was built for, the geometry the Living Room ATV produced and the tester filmed. A safety net
    /// still has to work when the thing it nets against comes back — past the compression cap, on
    /// mixed-shape extremes, or on whatever the next device's rests turn out to be.
    ///
    /// The pairing also buys coverage the natural version never had: with no corrector there is no
    /// stand-down either, so the belt must arrive via its `rest`/`ceiling` TIMER paths — the ones
    /// the Wave 9b fast path bypasses on every naturally-unfixable rest.
    ///
    /// Leg B deliberately runs with NEITHER knob: today's real geometry, a healthy rest, and the
    /// belt leaving it alone.
    ///
    /// What reproduces the deep park is the natural geometry: go one or two rows PAST a row and come
    /// back UP into it. An upward reveal bottom-anchors the focused frame, and a Large focusable
    /// frame (~579pt) bottom-anchored in the ~455pt rows viewport necessarily parks its top — and
    /// its title band — above the clip edge, with the rest of the title on the artwork. That run
    /// measured `margin=-80 net=-8 intr=45 bound=0`, which is the Living Room state to the point,
    /// and the belt fired. Leg A's premise is written as that pair — `net < 0` (clipped) AND
    /// `intr > 4` (on the artwork) — because run #2 proved `margin < -2` alone admits the
    /// fully-clipped variant the belt is supposed to ignore.
    ///
    /// `-no_zoom_on_focus YES` throughout: it pins the lift allowance at 0, so `clearances.focused`
    /// equals `clearances.atRest` and the settle line's `intr` and `intrLifted` agree in every
    /// focus mode. The assertions read `intrLifted` where present anyway, since that is the number
    /// the belt actually judges a focused row by.
    func test48BeltHidesUncorrectableTitle() throws {
        /// `PinnedRowTitle.fadeIntrusionArm` — how far onto the artwork the title must sit before
        /// the belt arms. Duplicated as a literal: this target drives the app as a black box.
        let intrusionArm = 4
        /// Healthy-rest premise for leg B. 2pt of slack is the settle line's own rounding.
        let healthyMarginCutoff = -2

        /// The intrusion the BELT judges by: `intrLifted` when the line carries it, else `intr`.
        /// With no-zoom pinned they are equal, but preferring the lifted one keeps this honest if
        /// the fixture is ever run in another focus mode.
        func intrusion(_ line: String) -> Int? {
            Self.probeValue(line, key: "intrLifted") ?? Self.probeValue(line, key: "intr")
        }

        // `settleLine` was hoisted to the class-level `readSettleLine(_:_:)` (below, next to
        // `walkToLastRow`) so `test58LastRowFrameFloor` can share it; every call site in this test
        // now reads `readSettleLine` directly.

        /// Settle window. Wave 9b made the expected path much shorter: on an unfixable rest the
        /// corrector's `standDown` now fires the belt immediately, so the fade lands at roughly
        /// (settle debounce 0.25 + up to two 0.25s corrections and their settles) ≈ 1.5s. The
        /// window still has to cover the FALLBACK, though — an episode that never reaches a
        /// stand-down waits `fadeDelay` (0.7) and at worst the ceiling plus one recheck floor
        /// (2.5 + 0.1), ≈ 2.9s from the last press. 4s keeps a full second of headroom over that
        /// while cutting a second off every cycle.
        let settleWindow: TimeInterval = 4.0

        // ── Leg A: the device-failure gate ───────────────────────────────────────────────────
        // Hunt for a rest that is BOTH clipped and on the artwork, the shape the device produced.
        let app = launchToHome(
            extraArguments: ["-no_zoom_on_focus", "YES",
                             // The reach hold became default ON 2026-09-30; this gate's premise is OFF.
                             "-debug.pinnedNoZoomReachHoldsLift", "NO", "-debug.pinnedZoomReachHold", "NO",
                             // Restores the pre-Wave-10 shortfall (vh 524 → ~455) so a deep park
                             // clips again, and turns the corrector off so it stays clipped. See
                             // the header for why both are needed.
                             "-debug.pinnedHeroCompressionOff", "YES",
                             "-debug.pinnedSettleDisarm", "YES",
                             "-debug.homeScrollProbe", "YES",
                             // Home Stage & Strip (W3): the Large premise below, on the Medium FA87
                             // fixture (DEBUG `PosterStyleDebugOverride`).
                             "-debug.posterSizeOverride", "large"],
            forceFreshLaunch: true
        )
        openTab(app, named: "Home")
        pause(1.5)

        // Poster Size gate (Wave G): same premise test47 gates on. This leg's deep-park
        // reproduction needs a LARGE focusable link frame — at Medium the frame fits the rows
        // viewport and the down/up re-entry below settles healthy every time, so `deepRest`
        // is unreachable and the loop would report PREMISE UNREACHABLE for the wrong reason
        // (a fixture mismatch, not a belt failure).
        let env = app.staticTexts["debug_env"]
        guard env.waitForExistence(timeout: 15) else {
            XCTFail("debug_env probe missing — it is DEBUG-only (HomeView.swift); is this a Release build, or did Home never mount?")
            return
        }
        guard let posterWidth = Self.probeValue(env.label, key: "w") else {
            XCTFail("could not parse `w=` out of debug_env ('\(env.label)') — the probe's spelling changed; it is append-only by contract")
            return
        }
        guard posterWidth >= 260 else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — Poster Size is not Large (debug_env w=\(posterWidth); Large is ~269pt). This leg's deep-park premise (down→up bottom-anchored reveal parking a title on the artwork) only reproduces at Large. Set Settings > Appearance > Poster Size to Large on this fixture and rerun.")
        }

        press(.down, times: 3, gap: 0.9)   // off the hero CTA, into the poster-row region
        pause(1.0)

        var tried: [String] = []
        var deepRest: String?
        // Opportunistic only (see the header's abandoned attempt #2): a fully-clipped rest — off
        // the top edge, nothing on the artwork — must NOT be faded. Not hunted for, because
        // without a cap override the geometry makes it unreachable: `net < 0` requires the slide
        // saturated at its 72pt cap, which by itself puts `intr` at ~45. Asserted if one ever
        // shows up, so the `stillOnScreen` stand-down is stated where a future cap override would
        // resurrect it.
        var fullyClipped: [String] = []
        for cycle in 0..<3 {
            press(.down, times: 2, gap: 0.9)   // past the target row…
            pause(1.0)
            press(.up, times: 1, gap: 0.9)     // …then back up into it: bottom-anchored reveal
            pause(settleWindow)
            guard let line = readSettleLine(app, "48a\(cycle)_deep_rest") else { return }
            tried.append(line)
            guard let net = Self.probeValue(line, key: "net"), let intr = intrusion(line) else { continue }
            if net < 0, intr > intrusionArm { deepRest = line; break }
            if net < 0, intr <= 0 { fullyClipped.append(line) }
        }

        for line in fullyClipped {
            XCTAssertEqual(
                Self.probeValue(line, key: "beltFaded"), 0,
                "the belt hid a title that was fully clipped ABOVE the edge (net<0, intr<=0) — there is no artwork contamination in that state and `stillOnScreen` is supposed to stand the belt down. Full settle line: \(line)"
            )
        }

        guard tried.contains(where: { Self.probeValue($0, key: "margin") != nil }) else {
            throw XCTSkip("no focused pinned settle was reported across \(tried.count) attempt(s) — the settle re-reveal and its belt are armed only in Home's PINNED (Nuvio-style) hero container, so this fixture is running the classic in-scroll hero. Turn Settings > Home Screen > Nuvio-style hero on and rerun. Lines: \(tried.joined(separator: " | "))")
        }
        guard let deepRest else {
            XCTFail("PREMISE UNREACHABLE — this is NOT a belt failure. No rest the down→up re-entry produced was both CLIPPED (net < 0) and ON THE ARTWORK (intr > \(intrusionArm)), which is the device-observed shape this gate covers. Every rest was either healthy or fully clipped off the top edge, and the belt is correct to leave both alone. The walk needs to reach a partially-visible deep rest before the assertion below means anything. Lines tried: \(tried.joined(separator: " | "))")
            return
        }

        let deepNet = Self.probeValue(deepRest, key: "net") ?? 0
        let deepIntr = intrusion(deepRest) ?? 0
        XCTAssertEqual(
            Self.probeValue(deepRest, key: "beltFaded"), 1,
            "the corrector could not fix this rest (net=\(deepNet), intr=\(deepIntr), title partially visible and sitting on the poster) and the visibility belt did NOT hide it — this is the Living Room ATV failure reproducing: a title left painted across the artwork at a settled rest, for as long as the tester watched, because the corrector's re-fired corrections kept stamping motion and the belt's rest-gate never saw stillness. The belt must fire within fadeDelay + fadeMaxDefer whatever the corrector and the focus engine are doing. Full settle line: \(deepRest)"
        )

        // Wave 9b: the corrector stands down on exactly this shape of rest, and a stand-down is
        // supposed to hide the title immediately rather than let the belt's timers run. Device
        // video showed that wait as ~1-2s of title painted across the posters before it vanished,
        // so `reason=rest`/`ceiling` here would mean the fast path did not engage and the visible
        // beat is back — a regression the `beltFaded=1` assertion above cannot see on its own.
        // Soft on a missing field (older builds, or a fade that legitimately predates the reason
        // plumbing) rather than failing on absence.
        // Wave 10: with `-debug.pinnedSettleDisarm` the corrector never runs, so it never stands
        // down either — the belt has to get there on its own. That makes this leg cover the
        // rest/ceiling timer paths specifically, which the Wave 9b fast path otherwise bypasses on
        // every naturally-unfixable rest. `standdown` here would mean the knob failed to disarm and
        // the leg is silently testing the fast path again.
        if let fadeReason = Self.probeToken(deepRest, key: "beltFadeReason"), fadeReason != "-" {
            XCTAssertTrue(
                ["rest", "ceiling"].contains(fadeReason),
                "the belt hid the title via '\(fadeReason)' with the corrector disarmed — expected one of the TIMER paths (rest|ceiling), which are the ones this leg exists to cover now that Wave 10's hero compression makes naturally-unfixable rests unreachable at Large. 'standdown' would mean -debug.pinnedSettleDisarm did not take effect. Full settle line: \(deepRest)"
            )
        } else {
            NSLog("[WAVE10] no beltFadeReason on the settle line — timer-path assertion skipped: %@", deepRest)
        }

        // ── Leg B: the false-positive guard ──────────────────────────────────────────────────
        // A plain downward walk parks these rows top-visible (abandoned attempt #1 above), which is
        // exactly the healthy rest this leg wants: the belt must leave it alone. Without this, a
        // belt that simply hid every title would pass leg A.
        // NEITHER knob here, deliberately: this leg runs against TODAY's real geometry — hero
        // compressed, corrector live — which is the configuration a user actually gets. Leg A's
        // knobs recreate history; this one has to prove the belt stays out of the way in the
        // present.
        let healthyApp = launchToHome(
            extraArguments: ["-no_zoom_on_focus", "YES", "-debug.homeScrollProbe", "YES",
                             "-debug.pinnedNoZoomReachHoldsLift", "NO", "-debug.pinnedZoomReachHold", "NO",
                             // Same Large premise as leg A (W3: DEBUG override on the Medium FA87).
                             "-debug.posterSizeOverride", "large"],
            forceFreshLaunch: true
        )
        openTab(healthyApp, named: "Home")
        pause(1.5)
        press(.down, times: 3, gap: 0.9)
        pause(settleWindow)
        guard let healthyLine = readSettleLine(healthyApp, "48b_healthy_rest") else { return }
        guard let healthyMargin = Self.probeValue(healthyLine, key: "margin"),
              let healthyIntr = intrusion(healthyLine) else {
            throw XCTSkip("no focused pinned settle on the healthy leg ('\(healthyLine)') — rerun")
        }
        // Loud if the premise is unreachable: a leg B that silently ran on a clipped rest would
        // assert the opposite of what it means to.
        guard healthyMargin >= healthyMarginCutoff, healthyIntr <= 0 else {
            XCTFail("PREMISE UNREACHABLE for the false-positive guard: the straight-down walk did not land on a healthy rest (margin=\(healthyMargin), intr=\(healthyIntr); wanted margin >= \(healthyMarginCutoff) and intr <= 0). Downward reveals are supposed to park these rows top-visible — if they no longer do, this guard needs a different entry. Full settle line: \(healthyLine)")
            return
        }
        XCTAssertEqual(
            Self.probeValue(healthyLine, key: "beltFaded"), 0,
            "the belt hid a row title on a perfectly healthy rest (margin=\(healthyMargin), intr=\(healthyIntr) — clear of the artwork) — the terminal fallback is firing where it is not wanted, which would cost the title on ordinary rows too. Full settle line: \(healthyLine)"
        )

        // ── Leg B continued (Wave G, BUG-89): the last row ───────────────────────────────────
        // The last row is the one EXEMPT from the canonical rest (`endOfContent`/upward-no-room
        // both return `targetY: nil`), so a short last row can leave the PREVIOUS row's sliver
        // sitting above it indefinitely — "Services de Streaming" drawn doubled under "Genres"
        // in the tester's video. Walk down off the healthy rest above until the settle line
        // reports `last=1`, then prove the previous row is genuinely hidden and the last row's
        // own title still clears its own artwork. The rc11 shaping contract itself (BUG-87/89) is
        // proven unconditionally by `test58LastRowFrameFloor`, which sets up a regime that FITS on
        // purpose (Large + Hide Titles ON) — here it is only checked opportunistically, since this
        // leg's own premise needs captions ON for Leg A above and the two premises cannot share a
        // launch.
        guard let walk = try walkToLastRow(
            healthyApp, baselineLine: healthyLine, shotPrefix: "48c", settleLine: readSettleLine
        ) else { return }
        let lastRowLine = walk.line
        let previousPull = walk.previousPull

        guard let lastPrevHidden = Self.probeValue(lastRowLine, key: "prevHidden"),
              let lastInBand = Self.probeValue(lastRowLine, key: "inBand"),
              let lastBeltFaded = Self.probeValue(lastRowLine, key: "beltFaded") else {
            XCTFail("last-row settle line is missing prevHidden=/inBand=/beltFaded= — the settle line is append-only by contract. Full settle line: \(lastRowLine)")
            return
        }
        // BUG-89 fixture note: this only exercises the defect for real when the last row is
        // SHORT (a hidden-title square-tile collection) — a tall catalog last row has enough
        // height on its own to clear the previous row's sliver regardless of the fix. BUG-87/89
        // (rc11): the row is now frame-shaped to the regime's own link frame, so it is ~548pt tall
        // at Large rather than the pre-rc11 ~146 — `rowH=` on the settle line says which shape
        // this fixture actually walked into; check the attached line if this gate ever needs to
        // explain a vacuous pass.
        XCTAssertEqual(
            lastPrevHidden, 1,
            "the last row settled with the previous row's sliver still visible above it (prevHidden=\(lastPrevHidden)) — BUG-89: a short last row does not get enough trailing scroll range to hide its predecessor. Full settle line: \(lastRowLine)"
        )
        XCTAssertEqual(
            lastInBand, 1,
            "the last row's own title did not settle inside its legibility band (inBand=\(lastInBand)) — the last row is exempt from the canonical target but its own title still has to clear its own artwork. Full settle line: \(lastRowLine)"
        )
        // BUG-87/89 (rc11): with the frame shaped (`rowCardLinkFrameFloor`), the focus engine's own
        // reveal constraint should already confine this row to the band — the corrector's
        // `settlePlan` exemption (`lastRowShaped=1`) means it must never fire on this row, and the
        // engine must never pull a fired correction back. That shaping only applies in a FITTING
        // regime (`fits=1`, `lastRowShaped=1`), which on this fixture needs Large + Hide Titles ON
        // (`c0`) — but Leg A's deep-park premise above needs captions ON, so the two premises cannot
        // share one launch. The trio below is therefore asserted only when this walk's own regime
        // happens to land on `lastRowShaped=1`; the rc11 contract is proven unconditionally by
        // `test58LastRowFrameFloor` instead, and only opportunistically here.
        //
        // Finding 2 (P3): this leg samples the settle line after a fixed `settleWindow`/2.5s pause,
        // so a correction fired earlier in that window can already have LANDED and settled by the
        // time this line is read — `nudge=0` on its own cannot tell "never fired" apart from
        // "fired, corrected, and is now quiet". `corrN=` (`correctionsInWindow(m.rowKey)`, the
        // per-ROW corrections-in-window counter on the settle line) is the field that actually
        // answers "did anything fire on THIS row", so it is asserted alongside `nudge` rather than
        // instead of it.
        guard let lastRowNudge = Self.probeValue(lastRowLine, key: "nudge"),
              let lastRowCorrN = Self.probeValue(lastRowLine, key: "corrN"),
              let lastRowPull = Self.probeValue(lastRowLine, key: "pull") else {
            XCTFail("last-row settle line is missing nudge=/corrN=/pull= — the settle line is append-only by contract. Full settle line: \(lastRowLine)")
            return
        }
        if Self.probeValue(lastRowLine, key: "lastRowShaped") == 1 {
            XCTAssertEqual(
                lastRowNudge, 0,
                "the corrector fired on the last row — with the frame shaped (rowCardLinkFrameFloor) the focus engine's own reveal constraint should already confine this row to the band. Full settle line: \(lastRowLine)"
            )
            XCTAssertEqual(
                lastRowCorrN, 0,
                "the corrector recorded a correction against the last row within its window (corrN=\(lastRowCorrN)) even though nudge read 0 on this sample — a correction landed and settled between samples. Full settle line: \(lastRowLine)"
            )
            // `pull=` is a SESSION-WIDE counter, not this row's — comparing it to the baseline
            // taken just before the walk entered the last row (rather than asserting `== 0`
            // outright) is what keeps an EARLIER row's pullback, elsewhere in the same walk, from
            // failing this check.
            XCTAssertEqual(
                lastRowPull, previousPull ?? lastRowPull,
                "the last row absorbed a NEW pullback since the last sample taken before the walk reached it (pull=\(lastRowPull), baseline=\(previousPull.map(String.init) ?? "unavailable")) — the focus engine pulled a fired correction back on this row, the rc10 failure this shaping replaces. Full settle line: \(lastRowLine)"
            )
        } else {
            // The regime this walk landed on does not fit (`lastRowShaped=0`) — the rc11 shaping
            // never reached this row, so the corrector is legitimately allowed to fire here. Not a
            // failure of this leg; record it and defer to test58LastRowFrameFloor for the contract.
            let unshaped = XCTAttachment(string: lastRowLine)
            unshaped.name = "48_last_row_unshaped"
            unshaped.lifetime = .keepAlways
            add(unshaped)
            NSLog("[WAVE9] 48 last row unshaped (regime does not fit) — rc11 contract not asserted here, see test58: %@", lastRowLine)
        }
        XCTAssertEqual(
            lastBeltFaded, 0,
            "the belt hid the last row's own title (beltFaded=\(lastBeltFaded)) at a rest that should be showing it. Full settle line: \(lastRowLine)"
        )
    }

    /// Reads the settle line the app is currently reporting, with a screenshot and an attachment
    /// for the record. Hoisted out of `test48BeltHidesUncorrectableTitle` so `walkToLastRow` and
    /// `test58LastRowFrameFloor` can share it.
    private func readSettleLine(_ app: XCUIApplication, _ shotName: String) -> String? {
        shot(app, shotName)
        let probe = app.staticTexts["debug_pinned"]
        guard probe.waitForExistence(timeout: 10) else {
            XCTFail("debug_pinned probe missing — it is DEBUG-only (HomeView.swift); is this a Release build?")
            return nil
        }
        let line = probe.label
        let report = XCTAttachment(string: line)
        report.name = "\(shotName)_settle_line"
        report.lifetime = .keepAlways
        add(report)
        NSLog("[WAVE9] %@ %@", shotName, line)
        return line
    }

    /// Walks Down from a healthy rest until the settle line reports `last=1`. Returns the last
    /// row's settle line and the `pull=` baseline from the last sample taken before the walk
    /// entered the last row (see the Finding 2 note). Throws XCTSkip when the walk stalls before
    /// `last=1`; fails when the budget runs out without a stall.
    private func walkToLastRow(_ app: XCUIApplication, baselineLine: String, shotPrefix: String,
                               settleLine: (XCUIApplication, String) -> String?) throws -> (line: String, previousPull: Int?, walked: [String])? {
        // 2026-09-04 (fixture + gate agent, Large poster size pass): the original budget of 14
        // was too small for the FA87 fixture's real Home catalog — a run through the full
        // Poster Size = Large gate batch walked 14 DISTINCT rows (movie:recs_movies_for_you
        // through movie:snoak_latest_disney_movies, one straight run of Netflix/Prime/Disney+
        // "latest" catalog pairs from installed addons) without ever repeating a row (so the
        // walk never stalled) and without ever reaching `last=1`, hitting the OTHER self-skip
        // branch's mirror image: `XCTFail("last=1 never appeared ... and focus never visibly
        // stalled either — the walk needs re-tuning for this fixture's row order/count.")` —
        // the test's own error text names exactly this. Raised to 40 (roughly 3x the observed
        // 14-row floor) to cover a well-populated real account without materially slowing a
        // fixture that reaches the end sooner (the loop still breaks the moment `last=1` shows,
        // same as the stall-detection break — this only changes the walk's OUTER ceiling).
        let maxLastRowWalk = 40
        var lastRowLine: String?
        var walked: [String] = []
        var previousDownRow: String?
        // Finding 2 (P3, test48 leg B): `pull=` on the settle line counts pullbacks for the WHOLE
        // session, not this row — an earlier row's pullback would otherwise fail the last-row
        // check spuriously. Seed the baseline from the last settle line read BEFORE this walk even
        // starts (leg B's own healthy-rest read above), then advance it to each non-terminal line
        // as the walk proceeds, so by the time `last=1` shows, this holds the count from the LAST
        // sample taken before the walk entered the last row — the last row's own line must show no
        // NEW pullback against that baseline, not merely `pull == 0`.
        var previousPull = Self.probeValue(baselineLine, key: "pull")
        var downWalkStalled = false
        for step in 0..<maxLastRowWalk {
            press(.down, times: 1, gap: 0.9)
            pause(2.5)
            guard let line = settleLine(app, "\(shotPrefix)\(step)_down_toward_last_row") else { return nil }
            let rowKey = Self.probeToken(line, key: "row")
            if let rowKey, rowKey == previousDownRow {
                // Focus stopped advancing between two consecutive Down presses — there is
                // nowhere further down to go, so the walk ran out of rows before ever seeing
                // `last=1`.
                downWalkStalled = true
                break
            }
            if Self.probeValue(line, key: "last") == 1 {
                lastRowLine = line
                break
            }
            walked.append(line)
            previousDownRow = rowKey
            previousPull = Self.probeValue(line, key: "pull")
        }

        guard let lastRowLine else {
            if downWalkStalled {
                throw XCTSkip("FIXTURE ASSUMPTION UNMET — the down walk stopped advancing (stuck on row '\(previousDownRow ?? "?")') before `last=1` was ever reported, i.e. this fixture has fewer Home rows than the \(maxLastRowWalk)-row walk budget. BUG-89 needs a real last row to reproduce against; add more Home rows (or shorten the walk) and rerun.")
            }
            XCTFail("`last=1` never appeared across a \(maxLastRowWalk)-row down walk, and focus never visibly stalled either — the walk needs re-tuning for this fixture's row order/count.")
            return nil
        }

        return (line: lastRowLine, previousPull: previousPull, walked: walked)
    }

    /// BUG-87/89 (rc11): the last row's card labels take a `minHeight` floor equal to the regime's
    /// link frame (`rowCardLinkFrameFloor`, `PinnedRowGeometry.lastRowLinkFrameFloor`), so the focus
    /// engine's own reveal constraint confines the last row to the band and the corrector never
    /// fires (`settlePlan`'s `lastRowShaped=1` exemption). `test48`'s own last-row leg can only
    /// check this opportunistically — its Leg A premise needs captions ON, which does not fit —
    /// so this test sets up the fitting premise on purpose: Large + Hide Titles ON on FA87 with
    /// zoom on (regime `L403c0p0r0z0t37`, `fits=1`) — the tester's own regime, the one the rc10
    /// pane was decoded from. Set it with `FixtureSetupTests.testSetHideLabelsOn` then
    /// `testSetPosterSizeLarge`; restore with `testSetHideLabelsOff` + `testSetPosterSizeMedium`.
    ///
    /// `-no_zoom_on_focus NO` is passed explicitly (the fixture's persisted Appearance value is No
    /// Zoom). Two runs on 2026-09-11 (zoom on, then No Zoom) both confirmed the same thing: the
    /// FA87 simulator's focus engine parks EVERY row out of band, not just the last one — a
    /// simulator-only gap, not a BUG-87/89 regression (the tester's own rc10 Row Settle pane shows
    /// middle rows `inBand=1` on hardware in this exact regime).
    ///
    /// Zoom on, regime `L403c0p0r0z0t37` (the tester's own regime): every middle row's natural
    /// rest reads `margin=-12 inBand=0 intrLifted=8`; the corrector nudges 12 in
    /// (`UNEXPECTED-WITH-FIT`), the engine pulls two of those back (`pullback=1` ×2 →
    /// `pbDisarm=1`) and every later title fades. The shaped last row rests at `margin=-13
    /// lastRowShaped=1 prevHidden=1 corrN=0 nudge=0 pull=2 pbDisarm=1 beltFaded=1` — within a pt
    /// or two of the middle-row rest, i.e. parity, not the in-band contract.
    ///
    /// No Zoom, regime `L403c0p0r0z1t37`: the same shape at `margin=-22` on the middle rows and
    /// `margin=-18` on the shaped last row (`corrN=1`, `pullback=1` ×2 → `pbDisarm=1`, every
    /// later title faded, last row `disarmed=1`).
    ///
    /// So on the simulator this test can only prove PARITY — the shaped last row rests where the
    /// middle rows rest — plus the shaping itself (`lastRowShaped=1`) and `prevHidden=1`. It
    /// cannot prove the in-band contract (`inBand=1`, no `nudge`/`corrN`, no belt fade), because
    /// the simulator's engine never puts the middle rows in band to begin with; those assertions
    /// below run only when this run's middle-row rest actually is in band, and are skipped with
    /// an attached note otherwise — the in-band/no-nudge half stays a device check against the
    /// tester's own Row Settle pane.
    func test58LastRowFrameFloor() throws {
        let app = launchToHome(
            extraArguments: ["-no_zoom_on_focus", "NO", "-debug.homeScrollProbe", "YES"],
            forceFreshLaunch: true
        )
        openTab(app, named: "Home")
        pause(1.5)
        press(.down, times: 3, gap: 0.9)
        pause(4.0)
        guard let healthyLine = readSettleLine(app, "58a_healthy_rest") else { return }
        if Self.probeValue(healthyLine, key: "last") == 1 {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the three-Down entry already landed on the LAST row (\(healthyLine)); this fixture has too few Home rows for a parity walk (test58 needs at least one middle row between the entry rest and the last row).")
        }
        guard Self.probeValue(healthyLine, key: "margin") != nil,
              Self.probeValue(healthyLine, key: "intr") != nil else {
            throw XCTSkip("no focused pinned settle was reported ('\(healthyLine)') — the settle re-reveal and its belt are armed only in Home's PINNED (Nuvio-style) hero container, so this fixture is running the classic in-scroll hero. Turn Settings > Home Screen > Nuvio-style hero on and rerun.")
        }

        // Regime gate: the last-row frame floor is 0 by design outside a fitting regime — it is
        // the FIT that lets the focus engine's own reveal constraint do the confining, so this
        // test's premise depends on it directly rather than on Poster Size/Hide Titles as a proxy.
        let regimeToken = Self.probeToken(healthyLine, key: "regime") ?? "-"
        guard let fits = Self.probeValue(healthyLine, key: "fits"), fits == 1 else {
            let fitsValue = Self.probeValue(healthyLine, key: "fits")
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the pinned regime does not fit (\(regimeToken) fits=\(fitsValue.map(String.init) ?? "-")); the last-row frame floor is 0 by design outside a fitting regime. On FA87 this needs Large + Hide Titles ON: run FixtureSetupTests/testSetHideLabelsOn then testSetPosterSizeLarge and rerun. Full settle line: \(healthyLine)")
        }

        guard let walk = try walkToLastRow(
            app, baselineLine: healthyLine, shotPrefix: "58b", settleLine: readSettleLine
        ) else { return }
        let lastRowLine = walk.line
        let previousPull = walk.previousPull

        guard let lastRowShaped = Self.probeValue(lastRowLine, key: "lastRowShaped"),
              let lastPrevHidden = Self.probeValue(lastRowLine, key: "prevHidden"),
              let lastInBand = Self.probeValue(lastRowLine, key: "inBand"),
              let lastRowNudge = Self.probeValue(lastRowLine, key: "nudge"),
              let lastRowCorrN = Self.probeValue(lastRowLine, key: "corrN"),
              let lastRowPull = Self.probeValue(lastRowLine, key: "pull"),
              let lastBeltFaded = Self.probeValue(lastRowLine, key: "beltFaded"),
              let lastMargin = Self.probeValue(lastRowLine, key: "margin"),
              let lastPbDisarm = Self.probeValue(lastRowLine, key: "pbDisarm") else {
            XCTFail("last-row settle line is missing one of lastRowShaped=/prevHidden=/inBand=/nudge=/corrN=/pull=/beltFaded=/margin=/pbDisarm= — the settle line is append-only by contract. Full settle line: \(lastRowLine)")
            return
        }
        let bandLo = Self.probeValue(lastRowLine, key: "bandLo") ?? -4

        // ── Parity data: the middle-row margins read on the way down to the last row, plus the
        //    healthy rest read before the walk started ───────────────────────────────────────
        guard !walk.walked.isEmpty else {
            XCTFail("no middle row was observed between the entry rest and the last row — parity needs at least one middle-row sample. Full settle line: \(lastRowLine)")
            return
        }
        let lastRowKey = Self.probeToken(lastRowLine, key: "row")
        var middleMargins = walk.walked
            .filter { Self.probeToken($0, key: "row") != lastRowKey }
            .compactMap { Self.probeValue($0, key: "margin") }
        if let healthyMargin = Self.probeValue(healthyLine, key: "margin") {
            middleMargins.append(healthyMargin)
        }
        guard !middleMargins.isEmpty else {
            XCTFail("no middle-row margins were collected on the walk to the last row — cannot compute the parity median. Full settle line: \(lastRowLine)")
            return
        }
        let sortedMiddleMargins = middleMargins.sorted()
        let medianMiddle: Double
        if sortedMiddleMargins.count % 2 == 0 {
            let upperIndex = sortedMiddleMargins.count / 2
            medianMiddle = Double(sortedMiddleMargins[upperIndex - 1] + sortedMiddleMargins[upperIndex]) / 2.0
        } else {
            medianMiddle = Double(sortedMiddleMargins[sortedMiddleMargins.count / 2])
        }
        let middleMarginsReport = XCTAttachment(string: "middleMargins=\(middleMargins) medianMiddle=\(String(format: "%.1f", medianMiddle)) bandLo=\(bandLo)")
        middleMarginsReport.name = "58_middle_margins"
        middleMarginsReport.lifetime = .keepAlways
        add(middleMarginsReport)

        // ── Hard assertions: shaping + parity — provable on the simulator regardless of which
        //    fitting regime the engine actually parks rows in ─────────────────────────────────
        XCTAssertEqual(
            lastRowShaped, 1,
            "the last-row frame floor did not reach this row (lastRowShaped=\(lastRowShaped)) — `HomeView` publishes `rowCardLinkFrameFloor` on `model.rows.last` only, so either this settled row is not the one the floor was published to, or the regime changed mid-walk (regime=\(regimeToken) at the healthy rest). Full settle line: \(lastRowLine)"
        )
        XCTAssertEqual(
            lastPrevHidden, 1,
            "the last row settled with the previous row's sliver still visible above it (prevHidden=\(lastPrevHidden)) — BUG-89: a short last row does not get enough trailing scroll range to hide its predecessor. Full settle line: \(lastRowLine)"
        )
        XCTAssertTrue(
            abs(Double(lastMargin) - medianMiddle) <= 8,
            "the shaped last row must rest where the middle rows rest — the floor gives it the same revealed frame, so the focus engine's own reveal constraint should park it inside the same interval (last margin=\(lastMargin), middle-row median=\(String(format: "%.1f", medianMiddle)), margins=\(middleMargins)). Full settle line: \(lastRowLine)"
        )

        // ── Corrector assertions: only meaningful while the corrector is still armed going into
        //    the last row — once a pullback has disarmed it (pbDisarm=1/disarmed=1), a fresh
        //    nudge/corrN/pull reading proves nothing about the last row specifically ───────────
        let lastDisarmed = Self.probeValue(lastRowLine, key: "disarmed")
        if lastPbDisarm == 0 && lastDisarmed != 1 {
            XCTAssertEqual(
                lastRowNudge, 0,
                "the corrector fired on the last row (nudge=\(lastRowNudge)) — with the frame shaped (rowCardLinkFrameFloor) and the regime fitting, the focus engine's own reveal constraint should already confine this row to the band. Full settle line: \(lastRowLine)"
            )
            XCTAssertEqual(
                lastRowCorrN, 0,
                "the corrector recorded a correction against the last row within its window (corrN=\(lastRowCorrN)) even though nudge read 0 on this sample — a correction landed and settled between samples. Full settle line: \(lastRowLine)"
            )
            XCTAssertEqual(
                lastRowPull, previousPull ?? lastRowPull,
                "the last row absorbed a NEW pullback since the last sample taken before the walk reached it (pull=\(lastRowPull), baseline=\(previousPull.map(String.init) ?? "unavailable")) — the focus engine pulled a fired correction back on this row, the rc10 failure this shaping replaces. Full settle line: \(lastRowLine)"
            )
        } else {
            let corrDisarmedReport = XCTAttachment(string: lastRowLine)
            corrDisarmedReport.name = "58_corrector_disarmed"
            corrDisarmedReport.lifetime = .keepAlways
            add(corrDisarmedReport)
            NSLog("[WAVE9] 58 corrector disarmed before the last row (pbDisarm/disarmed) — nudge/corrN/pull not asserted: %@", lastRowLine)
        }

        // ── In-band assertions: only meaningful when this run's engine actually parks the
        //    middle rows in band — on the FA87 simulator it does not (see the doc comment
        //    above); the in-band/belt contract is otherwise a device-only check ────────────────
        if medianMiddle >= Double(bandLo) {
            XCTAssertEqual(
                lastInBand, 1,
                "the last row's own title did not settle inside its legibility band (inBand=\(lastInBand)) — the last row is exempt from the canonical target but its own title still has to clear its own artwork. Full settle line: \(lastRowLine)"
            )
            XCTAssertEqual(
                lastBeltFaded, 0,
                "the belt hid the last row's own title (beltFaded=\(lastBeltFaded)) at a rest that should be showing it. Full settle line: \(lastRowLine)"
            )
            XCTAssertTrue(
                ((bandLo - 1)...49).contains(lastMargin),
                "the shaped last row must rest inside the band [\(bandLo), 48] (margin=\(lastMargin)). Full settle line: \(lastRowLine)"
            )
        } else {
            let outOfBandReport = XCTAttachment(string: "middleMargins=\(middleMargins) medianMiddle=\(String(format: "%.1f", medianMiddle)) bandLo=\(bandLo)")
            outOfBandReport.name = "58_sim_engine_parks_out_of_band"
            outOfBandReport.lifetime = .keepAlways
            add(outOfBandReport)
            NSLog("[WAVE9] 58 simulator engine parks the middle rows out of band (median=%@) — in-band/belt contract is a DEVICE check (tester's Row Settle pane); parity asserted only", String(format: "%.1f", medianMiddle))
        }

        shot(app, "58c_last_row")
    }

    // MARK: - BUG-111: the detail-page studio/network chip joins the plain-label ring architecture

    /// One title's outcome from `openDetailPageAndWalkToLogosRow`, kept so a final skip/return can
    /// report what happened on EVERY title tried, not just the last one.
    private struct DetailPageAttemptOutcome {
        let identifier: String
        let detail: String
    }

    /// BUG-111 review finding (fixture instability): the down×4 walk from Home lands on whatever
    /// title happens to sit in that row slot on THIS run — the fixture's Home rows reorder between
    /// runs — and occasionally that title has no company-logo art, or its `debug_ux6` probe is
    /// still mid-load past the fixed press budget; both used to read identically as "anchor never
    /// reached logos", with no way to tell a fixture limitation from a real load stall. This tries
    /// up to `maxTitles` titles in the SAME row — `.menu` backs out to Home, `.right` moves to the
    /// next poster, `.select` re-opens — before giving up, so one bad title doesn't sink the run.
    ///
    /// Pre-walk gate, fixed after a prior round wedged every title: the ONLY thing worth waiting
    /// on before the Down walk starts is that the `debug_ux6` probe itself exists (already gated
    /// above by a 15s `waitForExistence`), plus a short settle for layout. `DetailView.anchorNote`
    /// legitimately reads `"-"` the whole time focus sits in the page header — `anchorPass` only
    /// writes a row id once focus moves INTO an anchored row, which only happens after the first
    /// Down press in the walk loop below. A gate that waited for `anchor=` to leave `"-"` before
    /// the walk could ever begin was unsatisfiable and skipped every title. During the walk itself,
    /// an `anchor=-` (or empty) read just means "not on an anchored row yet" and presses more
    /// Downs; only a genuine 12-press exhaustion without ever reading `"logos"` is a failure, and
    /// that failure message quotes whatever `lastAnchor` last read, `"-"` included.
    ///
    /// Precondition: focus already rests on the FIRST candidate poster (the caller does the
    /// down×N walk to the row before calling this) and no page is open yet — the first attempt
    /// does not press `.menu`/`.right`, only `.select`.
    private func openDetailPageAndWalkToLogosRow(
        _ app: XCUIApplication,
        maxTitles: Int = 4
    ) -> (success: Bool, lastAnchor: String, outcomes: [DetailPageAttemptOutcome]) {
        var outcomes: [DetailPageAttemptOutcome] = []
        var previousAttemptOpenedPage = false
        for attempt in 1...maxTitles {
            if attempt > 1 {
                if previousAttemptOpenedPage {
                    // Only back out with Menu when the previous attempt actually opened a page —
                    // pressing Menu while focus is still on Home would act on Home's own root
                    // instead of closing anything, and the caller's next Right + Select would then
                    // land inside whatever is still open.
                    remote.press(.menu)
                    pause(2)
                    if app.staticTexts["Press Back to exit the trailer"].exists {
                        // A trailer cover eats one Menu press dismissing itself; the detail page
                        // underneath is still open and needs a second press to close.
                        remote.press(.menu)
                        pause(2)
                    }
                    XCTAssertTrue(
                        app.staticTexts["debug_ux6"].waitForNonExistence(timeout: 5),
                        "detail page should have closed after Menu before trying the next title (attempt \(attempt))"
                    )
                }
            }
            // ui-legs (2026-10-22): one title per attempt through the shared, focus-verified Search
            // route instead of a blind Select on the next Home card (on the fixture's Home that
            // could be a Continue Watching card, i.e. the player, or a folder).
            let targets = DetailEntryRoute.defaultTargets
                + [.init(query: "Breaking Bad", type: "series"), .init(query: "The 100", type: "series")]
            guard attempt <= targets.count,
                  DetailEntryRoute(test: self, app: app).openDetail(targets: [targets[attempt - 1]]) else {
                previousAttemptOpenedPage = false
                outcomes.append(.init(identifier: "attempt \(attempt)",
                                      detail: "the verified Search route opened no Detail page"))
                continue
            }
            pause(2)
            // Bumped from the old fixed 6s: a still-loading page (not just an absent one) is
            // exactly the failure mode this retry exists to tell apart from "no page opened".
            guard app.staticTexts["debug_ux6"].waitForExistence(timeout: 15) else {
                previousAttemptOpenedPage = false
                outcomes.append(.init(identifier: "attempt \(attempt)",
                                       detail: "no detail page opened (debug_ux6 probe absent within 15s)"))
                continue
            }
            previousAttemptOpenedPage = true
            // FEAT-32: the page can still auto-enter the full-screen trailer cover a few seconds
            // in — `-debug.trailerForceNoTrailer` stops the auto-play TIMER, not necessarily the
            // cover's own entry check on every build. Back out once and settle before walking,
            // same guard DetailRowAnchorTests uses.
            pause(6)
            if app.staticTexts["Press Back to exit the trailer"].exists {
                remote.press(.menu)
                pause(3)
                // Re-confirm the detail page's own probe is back on screen before the Down walk
                // starts — `trailer=1` on these pages means an auto-play cover may still be
                // presented, and pressing Down into a still-playing cover (instead of the page
                // underneath) would just be lost input, not a row move.
                _ = app.staticTexts["debug_ux6"].waitForExistence(timeout: 5)
            }
            let identifier = pageIdentifier(app)
            // No anchor pre-wait here: `anchor=` on `debug_ux6` legitimately stays `"-"` while
            // focus is still in the page header, and only seeds once the walk below moves focus
            // into a row — waiting for it to change before the walk starts can never be satisfied.
            // The pre-walk gate is just "the probe exists" (already true by this point) plus a
            // short settle for the page to finish laying out.
            pause(1.5)
            var reachedLogosRow = false
            var lastAnchor = ""
            for _ in 1...12 {
                let probeLabel = app.staticTexts["debug_ux6"].exists ? app.staticTexts["debug_ux6"].label : ""
                lastAnchor = Self.probeToken(probeLabel, key: "anchor") ?? ""
                if lastAnchor == "logos" {
                    reachedLogosRow = true
                    break
                }
                press(.down, times: 1, gap: 1.2)
            }
            if reachedLogosRow {
                return (true, lastAnchor, outcomes)
            }
            outcomes.append(.init(identifier: identifier,
                                   detail: "never reached the logos row within 12 Downs (last anchor read \"\(lastAnchor)\")"))
        }
        return (false, "", outcomes)
    }

    /// Best-effort identifying text for a skip/failure message. The detail header's `Text(title)`
    /// (`DetailView.header`) only renders when the title has no logo art — a title WITH logo art
    /// shows a `CachedAsyncImage` there instead, no title `staticText` at all, and neither branch
    /// carries a `DebugAXIdentifier`/accessibility identifier this can key off — so a plain "first
    /// non-probe staticText anywhere" scan is not stable: it can return a generic line (genres,
    /// overview, …) that two different titles share, and on a "no page opened" attempt it walks
    /// Home's own tree and reports one of Home's labels instead of signaling nothing opened.
    /// Instead this anchors on the `debug_ux6` probe node itself — present only while a detail
    /// page is up — and pairs its own text with the first `staticText` that follows it in tree
    /// order, which is page-specific content (not shared across titles) and only exists when a
    /// page is actually open.
    private func pageIdentifier(_ app: XCUIApplication) -> String {
        guard let root = try? app.snapshot() else { return "unknown" }
        var flattened: [XCUIElementSnapshot] = []
        func walk(_ node: XCUIElementSnapshot) {
            flattened.append(node)
            for child in node.children { walk(child) }
        }
        walk(root)
        guard let probeIndex = flattened.firstIndex(where: {
            $0.elementType == .staticText && $0.label.hasPrefix("debug_ux6")
        }) else {
            // No page opened this attempt — nothing page-specific to report.
            return "unknown"
        }
        let probeLabel = flattened[probeIndex].label
        for node in flattened[(probeIndex + 1)...] {
            guard node.elementType == .staticText else { continue }
            let label = node.label
            if !label.isEmpty, !label.hasPrefix("debug_") {
                return "\(probeLabel) | \(label)"
            }
        }
        return probeLabel
    }

    /// BUG-111 (rc12, u/mrStevenx3: focusing a STUDIO tile "zooms in on the poster instead of the
    /// description" — the cast row was fixed in rc10/BUG-108 and he confirmed it, but
    /// `CompanyChip` was the one card-like site left on a bare `.buttonStyle(.borderless)`).
    ///
    /// What the SIMULATOR can prove — same framing as test56's BUG-108 gate: not the hardware
    /// compositor bug itself (the FEAT-14 graveyard in `PosterCard.swift` says the sim never
    /// reproduces that), but the GEOMETRIC claim underneath the fix, that the ring and the chip's
    /// artwork are one scaled SwiftUI layer and the rise costs the row no reflow.
    ///
    /// Oracle shape differs from test56's on purpose: every studio chip shares the same capsule
    /// aspect ratio (no square/landscape/poster mix to group by), so instead of comparing a
    /// lifted rect against a resting SIBLING in one snapshot, this compares the SAME chip index
    /// across two snapshots — focused, then not (`Right` moves focus off it) — which needs no
    /// aspect-ratio grouping at all.
    func test59StudioChipRingWithZoomOn() throws {
        let app = launchToHome(extraArguments: [
            "-no_zoom_on_focus", "NO", "-accent_focus_ring", "YES", "-debug.cardGeometryProbe", "YES",
            "-home_upcoming_row_enabled", "NO", "-debug.trailerProbe", "YES",
            "-debug.trailerForceNoTrailer", "YES", "-debug.detailScrollProbe", "YES",
        ], forceFreshLaunch: true)
        // test56's rule: restore the default settings on EVERY exit, the skips included — a
        // skipped run otherwise leaves the app running with the forced ring-on/zoom-on overrides,
        // and a later `launchToHome()` without arguments can attach to that process and inherit
        // them (order-dependent results in the rest of the suite).
        defer {
            let restored = launchToHome(forceFreshLaunch: true)
            XCTAssertTrue(restored.state == .runningForeground)
        }

        // DetailRowAnchorTests' route to a real DetailView: a movies catalog row (portrait cards
        // → NavigationLink); `-home_upcoming_row_enabled NO` keeps the down×4 walk deterministic.
        press(.down, times: 4)
        pause(0.5)
        let opened = openDetailPageAndWalkToLogosRow(app)
        guard opened.success else {
            let details = opened.outcomes.map { "\($0.identifier): \($0.detail)" }.joined(separator: "; ")
            throw XCTSkip("tried \(opened.outcomes.count) title(s) across the row, none reached the studio/network logo row (companyLogosRow, DetailRowAnchor.logos) — \(details)")
        }

        func namedFrames(_ identifier: String) -> [CGRect] {
            guard let root = try? app.snapshot() else { return [] }
            var out: [CGRect] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.identifier == identifier { out.append(node.frame) }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }

        // BUG-111 review finding 1: `companyLogosRow` renders a bare, non-focusable chip for any
        // studio/network without a TMDB id (`DetailView.swift`'s `companyLogosRow`, ~1750's
        // `else { companyChip(entry.company) }` branch has no `NavigationLink`) — its
        // `company_card`/`company_artwork` probes still land in the AX tree unconditionally
        // (`DebugAXIdentifier`), so counting RENDERED rects over-counts what the remote can
        // actually reach: a row with one focusable chip and one bare chip renders two artwork
        // rects, and with the sole focusable one already focused, a Right press changes nothing
        // — a false regression on healthy code. This walks the snapshot once for `button`-typed
        // nodes (the AX role a focusable `NavigationLink` renders on tvOS — same convention as
        // `buttonSnapshots` above) and keeps only the `company_card`/`company_artwork` rect found
        // inside each button's own subtree, i.e. exactly the chips a Right press can reach.
        func focusableChipProbes() -> [(card: CGRect?, artwork: CGRect?)] {
            guard let root = try? app.snapshot() else { return [] }
            var results: [(card: CGRect?, artwork: CGRect?)] = []
            func firstProbes(under node: XCUIElementSnapshot) -> (card: CGRect?, artwork: CGRect?) {
                var card: CGRect?
                var artwork: CGRect?
                func inner(_ n: XCUIElementSnapshot) {
                    if card != nil && artwork != nil { return }
                    if card == nil, n.identifier == "company_card" { card = n.frame }
                    if artwork == nil, n.identifier == "company_artwork" { artwork = n.frame }
                    for child in n.children { inner(child) }
                }
                inner(node)
                return (card, artwork)
            }
            func walk(_ node: XCUIElementSnapshot) {
                if node.elementType == .button {
                    let probes = firstProbes(under: node)
                    if probes.card != nil || probes.artwork != nil {
                        results.append(probes)
                    }
                }
                node.children.forEach(walk)
            }
            walk(root)
            return results
        }

        // `companyLogosRow` is the FIRST anchored row below the top block (`DetailRowAnchor.Row
        // .logos`), so a handful of Down presses should reach it on any fixture that has one —
        // but not every title carries TMDB logo art, so this is a bounded search with a skip, not
        // a fixed press count. That walk (and its retry across up to 4 titles when a fixture's
        // pick has no logo art or is still loading) already ran inside
        // `openDetailPageAndWalkToLogosRow` above — `opened.success` guarantees focus already
        // rests on the logos row (`anchor=logos`, the only signal the FOCUSED row is actually the
        // logos row — `anchorPass` sets `dimModel.anchorNote` to
        // `"\(String(describing: row)) top=… y=… note"` in `DetailView.swift`, and
        // `DetailRowID.logos`'s `String(describing:)` is the literal "logos" in
        // `DetailRowAnchor.swift`'s `enum DetailRowID { case logos, … }`). A prior version of this
        // walk also accepted `namedFrames("company_artwork").count >= 2` as an early-out — that
        // turned out to be true BEFORE the very first Down press (`DebugAXIdentifier` probes sit
        // in the AX tree whether or not their row is on screen or focused), so `anchor=logos`
        // stays the only exit condition.

        // BUG-111 review finding 1 (continued): require at least two FOCUSABLE chips before a
        // "nothing changed" reading counts as a regression — with a single focusable chip
        // already focused (the row anchored on `logos` above), a Right press has nowhere to move
        // focus TO, so the old rendered-rect count could not tell that apart from a real lift
        // failure.
        var focusableChips = focusableChipProbes()
        guard !focusableChips.isEmpty else {
            throw XCTSkip("no focusable studio/network chip on the logos row — every company_card/company_artwork probe belongs to a bare, non-tmdbId chip (companyLogosRow's non-NavigationLink branch); nothing to measure")
        }

        if focusableChips.count == 1 {
            // Only one focusable chip on this fixture: there is no second chip for Right to move
            // focus onto, so the two-snapshot delta below can never observe a change by design —
            // assert the lift directly against this chip's own layout box instead. The `logos`
            // anchor reached above already implies remote focus rests on this sole focusable
            // chip.
            // BUG-111 review finding (measurement baseline): capture this chip's rectangles
            // AFTER the settling pause, not before — the pre-pause snapshot (taken the instant
            // `anchor=logos` landed) can still be mid-settle, same reasoning as the multi-chip
            // branch's confirmation press below.
            pause(1)
            let settledSoloChip = focusableChipProbes().first
            guard let artwork = settledSoloChip?.artwork, let card = settledSoloChip?.card else {
                throw XCTSkip("the sole focusable chip is missing a company_card or company_artwork probe rect — cannot measure its lift")
            }
            shot(app, "59a_studio_chip_single_focusable")
            // Hand-mirrored from `CompanyChipMetrics.focusRise`, same figure the multi-chip path
            // below uses — KEEP IN SYNC (see that path's comment).
            let chipRisePt: CGFloat = 3.12
            let expectedGrowth = 2 * chipRisePt
            XCTAssertEqual(artwork.height - card.height, expectedGrowth, accuracy: 1.5,
                           "the sole focusable studio chip's artwork should read ~\(expectedGrowth)pt taller than its own layout box while focused (2x the \(chipRisePt)pt rise); artwork=\(artwork) card=\(card)")
        } else {
            // BUG-111 review finding (walk defect): `anchor=logos` only proves the ROW is
            // anchored, not that D-pad focus has already landed on one of ITS chips rather than
            // still settling. The just-landed chip should already read taller than its
            // neighbours (the resting-height baseline every assertion below depends on); if the
            // probe instead catches every chip at the same height, spend one Right press to
            // force focus onto a specific chip and require exactly one of them to grow —
            // anything else means focus never reached a chip at all.
            let confirmHeights = focusableChips.compactMap(\.artwork?.height)
            guard confirmHeights.count == focusableChips.count else {
                throw XCTSkip("a focusable chip is missing its company_artwork probe rect — cannot confirm focus landed on a chip")
            }
            if let maxHeight = confirmHeights.max(), let minHeight = confirmHeights.min(), maxHeight - minHeight < 1 {
                press(.right, times: 1, gap: 0.6)
                pause(1.0)
                let afterConfirmProbes = focusableChipProbes()
                let afterConfirmHeights = afterConfirmProbes.compactMap(\.artwork?.height)
                let grown = confirmHeights.count == afterConfirmHeights.count
                    ? zip(confirmHeights, afterConfirmHeights).filter { $1 - $0 >= 1 }.count
                    : -1
                guard grown == 1 else {
                    XCTFail("could not confirm D-pad focus landed on a chip: every focusable company_artwork rect read the same resting height on the logos row, and a confirmation Right press grew \(grown) of them (expected exactly 1) — before=\(confirmHeights) after=\(afterConfirmHeights)")
                    return
                }
                // BUG-111 review finding (measurement baseline): the confirmation Right press
                // just moved focus, so the baseline for the two-snapshot delta below must reflect
                // where focus rests NOW — reusing the pre-confirmation snapshot as `firstProbes`
                // (initial heights all equal, e.g. [52,52,52]) would compare against a baseline
                // where nothing is focused rather than the confirmed one (e.g. [52,58.24,52]); the
                // very next Right below would then read as pure growth ([52,52,58.24]) with
                // nothing shrinking and incorrectly skip instead of measuring real data.
                focusableChips = afterConfirmProbes
            }

            pause(1)
            shot(app, "59a_studio_chip_first")

            let firstProbes = focusableChips
            let firstArtwork = firstProbes.compactMap(\.artwork)
            let firstCards = firstProbes.compactMap(\.card)
            guard firstArtwork.count == firstProbes.count, firstCards.count == firstProbes.count else {
                throw XCTSkip("a focusable chip is missing a company_artwork or company_card probe rect — cannot pair rects by index")
            }

            press(.right, times: 1, gap: 0.6)
            pause(1)
            shot(app, "59b_studio_chip_second")
            let secondProbes = focusableChipProbes()
            let secondArtwork = secondProbes.compactMap(\.artwork)
            let secondCards = secondProbes.compactMap(\.card)
            guard secondArtwork.count == firstArtwork.count, secondCards.count == firstCards.count else {
                throw XCTSkip("focusable chip count changed after Right (\(firstArtwork.count) → \(secondArtwork.count)) — the row's chip count is not stable enough to pair rects by index")
            }

            // BUG-111 review finding 2: a stable focusable-chip COUNT (checked above) only
            // proves the same number of focusable chips render in both snapshots — it says
            // nothing about whether focus actually moved between two of them. tvOS 27.0's sim
            // runtime never reports `hasFocus` on these buttons (see the
            // tvos-ui-sim-verification memory), so the frame delta itself is the only signal
            // available: with the lift working, the chip that HAD focus in the first snapshot
            // SHRINKS back to rest, and the chip that gains it GROWS — exactly one of each. The
            // chip that was focused in the FIRST snapshot and lost focus in the SECOND is the
            // one whose height shrank — i.e. the index whose height differs the most.
            let deltas = firstArtwork.indices.map { secondArtwork[$0].height - firstArtwork[$0].height }
            let grownIndices = deltas.indices.filter { deltas[$0] >= 1 }
            let shrunkIndices = deltas.indices.filter { deltas[$0] <= -1 }
            guard !grownIndices.isEmpty || !shrunkIndices.isEmpty else {
                // Both snapshots already agree on ≥2 focusable chips (checked above), and a
                // Right press produced NO height change anywhere — that is the BUG-111
                // regression itself (the focus lift never reached this row), not a fixture
                // limitation, so this fails loudly instead of skipping quietly.
                XCTFail("BUG-111 regression: \(firstArtwork.count) focusable company_artwork chips rendered before and after Right, but none changed height — the focus lift is not reaching the studio chip row. first=\(firstArtwork) second=\(secondArtwork)")
                return
            }
            guard let index = shrunkIndices.first else {
                // A chip grew but none shrank: Right did not move focus OFF the first chip — an
                // honest fixture limitation (already ruled out for count > 1 above, but kept as a
                // defensive skip rather than assumed impossible), not a regression.
                throw XCTSkip("a company_artwork rect grew (indices \(grownIndices)) but none shrank between the two snapshots on this fixture's page")
            }
            let focused = firstArtwork[index]
            let rest = secondArtwork[index]

            // Hand-mirrored from `CompanyChipMetrics.focusRise` (`PlainLabelRingTests` asserts
            // the real value against this same figure) — KEEP IN SYNC: if
            // `PlainLabelRing.smallLabelRise` or `CompanyChipMetrics.capsuleHeight` ever change,
            // update this constant to match.
            let chipRisePt: CGFloat = 3.12

            let rise = rest.minY - focused.minY
            XCTAssertEqual(rise, chipRisePt, accuracy: 1,
                           "focused studio chip rose \(rise)pt, expected ~\(chipRisePt)pt; focused=\(focused) rest=\(rest)")
            XCTAssertEqual(focused.maxY - rest.maxY, rise, accuracy: 1,
                           "growth must be symmetric — the chip lifts about its own centre, same as every other PlainLabelRing card")
            XCTAssertEqual((focused.width - rest.width) / 2,
                           rise * (rest.width / rest.height), accuracy: 1.5,
                           "width growth must be the same uniform scale as the height growth")

            // The tile's LAYOUT box must not move — `.scaleEffect` is render-only, so this is the
            // negative control proving the rise costs the row no reflow (test56's `folder_card`
            // check, mirrored for `company_card`).
            if firstCards.count == secondCards.count, index < firstCards.count {
                XCTAssertEqual(firstCards[index].minY, secondCards[index].minY, accuracy: 1,
                               "the chip's LAYOUT box moved — the lift is not render-only")
            }
        }

        // Optional leg B: still mode (No Zoom on, accent ring off) must draw no lift at all —
        // BUG-111's second half of the report ("No Zoom does not reach it either").
        let stillApp = launchToHome(extraArguments: [
            "-no_zoom_on_focus", "YES", "-accent_focus_ring", "NO", "-debug.cardGeometryProbe", "YES",
            "-home_upcoming_row_enabled", "NO", "-debug.trailerProbe", "YES",
            "-debug.trailerForceNoTrailer", "YES", "-debug.detailScrollProbe", "YES",
        ], forceFreshLaunch: true)
        press(.down, times: 4)
        pause(0.5)
        // Same multi-title retry as the ring-mode leg above (same fixture-reorder risk, same
        // "still loading vs. no logo art" ambiguity) — leg B stays OPTIONAL, so a failure across
        // all titles is a silent `return`, not a skip.
        let stillOpened = openDetailPageAndWalkToLogosRow(stillApp)
        guard stillOpened.success else { return }
        func stillNamedFrames(_ identifier: String) -> [CGRect] {
            guard let root = try? stillApp.snapshot() else { return [] }
            var out: [CGRect] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.identifier == identifier { out.append(node.frame) }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }
        let stillBefore = stillNamedFrames("company_artwork")
        press(.right, times: 1, gap: 0.6)
        pause(1)
        let stillAfter = stillNamedFrames("company_artwork")
        if stillBefore.count == stillAfter.count {
            let grew = zip(stillBefore, stillAfter).contains { abs($0.height - $1.height) >= 1 }
            XCTAssertFalse(grew, "a company_artwork rect grew in still mode (No Zoom on, accent ring off) — BUG-111's second half: the chip must draw no lift at all here")
        }
        shot(stillApp, "59c_studio_chip_no_zoom_indicator")
    }

    // MARK: - BUG-110 (rc12): Card Depth strength presets read as visibly different

    /// Tester report (rc11): "the three strength levels look identical on my TV." `CardDepthStyle`'s
    /// `railWidth`/`railTopAlpha` now give Subtle/Balanced/Bold their own rail width AND top-stop
    /// alpha at EVERY coverage (Full included, for the first time since BUG-31) — see
    /// `CardDepthRailStyleTests` for the pure-function coverage of the actual formulas. This test
    /// walks the RENDERED rail through all three presets and checks the two numbers the `debug_env`
    /// probe now reports (`railW=`, the rail's line width; `railA=`, its top-stop alpha ×100) increase
    /// strictly across the triptych, alongside a screenshot of each for the manual/device read.
    ///
    /// `-debug.cardDepthOn YES` (DEBUG-only, `CardDepthStyle.applyingDebugOverrides()`) forces the
    /// master toggle AND all five per-surface flags on, so this doesn't depend on the synced fixture
    /// profile having Card Depth (or the Posters surface specifically) enabled — the same fixture
    /// assumption `test50DepthRailHugsArtworkInStillMode` has to skip on when it isn't met.
    func test60DepthEdgeLevelsAreDistinguishable() throws {
        func namedFrames(_ app: XCUIApplication, _ identifier: String) -> [CGRect] {
            guard let root = try? app.snapshot() else { return [] }
            var out: [CGRect] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.identifier == identifier { out.append(node.frame) }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }

        // (name, edge strength, expected railW, expected railA) — the BUG-110 preset table.
        let presets: [(name: String, edge: Int, expectedWidth: Int, expectedAlpha: Int)] = [
            ("subtle", 28, 1, 35),
            ("balanced", 42, 2, 60),
            ("bold", 56, 3, 80),   // rc14: Bold's top stop dropped 0.90 → 0.80 (CardDepthStyle); the test lagged it
        ]

        // test56's rule: restore the untouched default configuration on every exit (including a
        // skip), so a later `launchToHome()` never inherits a debug-forced Card Depth override.
        defer {
            let restored = launchToHome(forceFreshLaunch: true)
            XCTAssertTrue(restored.state == .runningForeground)
        }

        var railWidths: [Int] = []
        for preset in presets {
            let app = launchToHome(
                extraArguments: ["-debug.cardDepthOn", "YES",
                                 "-debug.cardDepthEdge", "\(preset.edge)",
                                 "-debug.cardGeometryProbe", "YES"],
                forceFreshLaunch: true
            )
            openTab(app, named: "Home")
            press(.down, times: 4, gap: 0.4)
            pause(1.5)

            let env = app.staticTexts["debug_env"]
            guard env.waitForExistence(timeout: 15) else {
                XCTFail("[\(preset.name)] debug_env probe missing — it is DEBUG-only (HomeView.swift); is this a Release build, or did Home never mount?")
                throw XCTSkip("[\(preset.name)] no debug_env")
            }
            let label = env.label
            guard let depth = Self.probeValue(label, key: "depth"),
                  let edge = Self.probeValue(label, key: "edge"),
                  let railW = Self.probeValue(label, key: "railW"),
                  let railA = Self.probeValue(label, key: "railA") else {
                XCTFail("[\(preset.name)] could not parse depth=/edge=/railW=/railA= out of debug_env ('\(label)') — the probe's spelling changed; it is append-only by contract")
                throw XCTSkip("[\(preset.name)] unparseable debug_env")
            }
            XCTAssertEqual(depth, 1, "[\(preset.name)] -debug.cardDepthOn YES did not force Card Depth on (\(label))")
            XCTAssertEqual(edge, preset.edge, "[\(preset.name)] -debug.cardDepthEdge \(preset.edge) did not land (\(label))")
            XCTAssertEqual(railW, preset.expectedWidth, "[\(preset.name)] railW mismatch (\(label))")
            XCTAssertLessThanOrEqual(
                abs(railA - preset.expectedAlpha), 2,
                "[\(preset.name)] railA mismatch — expected \(preset.expectedAlpha)±2, got \(railA) (\(label))"
            )

            let rails = namedFrames(app, "card_depth_rail")
            XCTAssertFalse(
                rails.isEmpty,
                "[\(preset.name)] no `card_depth_rail` element in the tree — `-debug.cardGeometryProbe YES` did not arm `DebugAXIdentifier` (it is read once from NSArgumentDomain at first use), or this is a Release build."
            )

            shot(app, "60x_depth_edge_\(preset.name)")
            railWidths.append(railW)
        }

        XCTAssertTrue(
            railWidths.count == 3 && railWidths[0] < railWidths[1] && railWidths[1] < railWidths[2],
            "railW did not increase strictly across Subtle/Balanced/Bold (\(railWidths)) — BUG-110's whole point is that the three presets differ"
        )
    }

    // MARK: - BUG-87 rc12 follow-up: the No Zoom reach-hold A/B

    /// BUG-87 follow-up (rc12): today's sim walks in No Zoom (`L403c0p0r0z1t37`) park every row at
    /// `margin=-22` against `bandLo=-4` — 2pt outside the belt's arm — the corrector nudges, two
    /// pullbacks disarm it, and titles fade (see `walkToLastRow`'s doc comment above for the exact
    /// numbers in both zoom modes). `PinnedRowTitle.FocusModeFlags.reachHoldsLift`
    /// (`AboutSettingsPane`'s "No Zoom Row Reach (A/B)" toggle, default ON since 2026-09-30; the test still passes `YES` explicitly) spends the SAME 86
    /// floor zoom-on already uses, which should put that same `-22` margin INSIDE a widened band
    /// (`bandLo` `-24` instead of `-4`) — see `PinnedRowGeometryTests.testTheReachHoldWidensTheBandInsteadOfChargingLift`
    /// for the arithmetic this test is the device-adjacent half of.
    ///
    /// `-no_zoom_on_focus` is deliberately NOT passed as a launch argument here, unlike
    /// `-debug.pinnedNoZoomReachHoldsLift`: the argument-domain String form flips the two
    /// `@AppStorage` readers (`HomeView`, `PinnedRowTitleTracking`) but not
    /// `FocusModeFlags.current`'s bare `UserDefaults.standard.bool(forKey:)` default read, so a run
    /// that relied on the argument to also mean "No Zoom" would measure an incoherent mix of the
    /// two readers. The fixture already persists No Zoom (Settings › Appearance), so this asserts
    /// `z1` in the regime key instead of re-asserting the setting itself.
    ///
    /// Fixture precondition, same model as `test58LastRowFrameFloor` (not set up by this test):
    /// Poster Size Large + Hide Titles ON + No Zoom on Focus ON
    /// (`FixtureSetupTests.testSetHideLabelsOn` then `testSetPosterSizeLarge`; restore with the
    /// mirror pair after). Skips by name, naming the knob, if that precondition or the reach-hold
    /// argument itself did not take.
    func test61NoZoomReachHold() throws {
        let app = launchToHome(
            extraArguments: ["-debug.pinnedNoZoomReachHoldsLift", "YES", "-debug.homeScrollProbe", "YES"],
            forceFreshLaunch: true
        )
        openTab(app, named: "Home")
        pause(1.5)
        press(.down, times: 3, gap: 0.9)
        pause(4.0)
        guard let firstLine = readSettleLine(app, "61a_first_rest") else { return }

        let regimeToken = Self.probeToken(firstLine, key: "regime") ?? "-"
        guard regimeToken.contains("z1"), regimeToken.contains("h1") else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — regime='\(regimeToken)' does not show No Zoom with the reach-hold A/B active (want a key containing 'z1' and ending 'h1'). Either the fixture is not persisted as No Zoom + Large + Hide Titles ON (FixtureSetupTests.testSetHideLabelsOn then testSetPosterSizeLarge), or -debug.pinnedNoZoomReachHoldsLift did not reach PinnedRowTitle.reachHoldsLiftKnob. Full settle line: \(firstLine)")
        }

        // ── The plan line itself: the floor moved (66 → 85/86), not just the band it feeds ──────
        let env = app.staticTexts["debug_env"]
        guard env.waitForExistence(timeout: 15) else {
            XCTFail("debug_env probe missing — it is DEBUG-only (HomeView.swift); is this a Release build?")
            return
        }
        let envLabel = env.label
        guard let topR = Self.probeValue(envLabel, key: "topR"),
              let slack = Self.probeValue(envLabel, key: "slack") else {
            XCTFail("could not parse topR=/slack= out of debug_env ('\(envLabel)') — the probe's spelling changed; it is append-only by contract")
            return
        }
        XCTAssertTrue(
            [85, 86].contains(topR),
            "topR=\(topR) — the reach-hold should take the same 85/86 floor zoom-on uses (\(envLabel))"
        )
        XCTAssertLessThanOrEqual(
            abs(slack - 4), 2,
            "slack (rest range)=\(slack) — expected ≈4: the held plan targets 4 pt of spare room (heroPinnedRowsRestTarget, 2026-09-30) (\(envLabel))"
        )

        // ── Middle-row walk: the band/clearance math has to hold on every row visited, not just
        //    the entry rest ───────────────────────────────────────────────────────────────────
        var lines = [firstLine]
        for step in 0..<4 {
            press(.down, times: 1, gap: 0.9)
            pause(2.5)
            guard let line = readSettleLine(app, "61b\(step)_walk") else { break }
            if Self.probeValue(line, key: "last") == 1 { break }
            lines.append(line)
        }

        var unexpectedWithFitSeen = false
        for line in lines {
            guard let bandLo = Self.probeValue(line, key: "bandLo"),
                  let clearanceLift = Self.probeValue(line, key: "clearanceLift"),
                  let clearanceLiftRaw = Self.probeValue(line, key: "clearanceLiftRaw") else {
                XCTFail("settle line missing bandLo=/clearanceLift=/clearanceLiftRaw= — the settle line is append-only by contract. Full settle line: \(line)")
                continue
            }
            XCTAssertTrue(
                bandLo >= -25 && bandLo <= -23,
                "bandLo=\(bandLo) — the hold should widen the band to ≈-24 (it reads -4 with the flag off). Full settle line: \(line)"
            )
            XCTAssertEqual(clearanceLift, 24, "clearanceLift=\(clearanceLift) — expected 24 at the held floor. Full settle line: \(line)")
            XCTAssertEqual(clearanceLiftRaw, 24, "clearanceLiftRaw=\(clearanceLiftRaw) — expected 24, unclamped and equal to clearanceLift here. Full settle line: \(line)")
            if line.contains("UNEXPECTED-WITH-FIT") { unexpectedWithFitSeen = true }
        }
        XCTAssertFalse(
            unexpectedWithFitSeen,
            "at least one middle-row line reported UNEXPECTED-WITH-FIT — a fitting regime still needed a correction, exactly what the reach-hold is meant to prevent"
        )

        // ── Gated on the sim engine actually parking these rows in band (test58's precedent: FA87
        //    parks the middle rows out of band today regardless of mode, so this is attached
        //    evidence rather than a hard assertion unless a future engine change puts them inside)
        let allInBand = !lines.isEmpty && lines.allSatisfy { line in
            guard let margin = Self.probeValue(line, key: "margin"),
                  let bandLo = Self.probeValue(line, key: "bandLo") else { return false }
            return margin >= bandLo
        }
        if allInBand {
            for line in lines {
                XCTAssertEqual(Self.probeValue(line, key: "inBand"), 1, "Full settle line: \(line)")
                XCTAssertEqual(Self.probeValue(line, key: "corrN"), 0, "Full settle line: \(line)")
                XCTAssertEqual(Self.probeValue(line, key: "pull"), 0, "Full settle line: \(line)")
                XCTAssertEqual(Self.probeValue(line, key: "pbDisarm"), 0, "Full settle line: \(line)")
                XCTAssertEqual(Self.probeValue(line, key: "beltFaded"), 0, "Full settle line: \(line)")
            }
        } else {
            let report = XCTAttachment(string: lines.joined(separator: "\n"))
            report.name = "61_sim_engine_parks_out_of_band"
            report.lifetime = .keepAlways
            add(report)
            NSLog("[WAVE9] 61 simulator engine still parks at least one row out of band with the hold on — the in-band/no-nudge/no-fade contract is a DEVICE check (the tester's Row Settle pane); band width and clearance are asserted unconditionally above regardless")
        }

        // ── Optional control leg: relaunch WITHOUT the reach-hold argument (still No Zoom, via the
        //    persisted fixture) and attach one settle line for comparison — informational only,
        //    not asserted, since the flag's OFF numbers are already covered by
        //    testTheReachHoldWidensTheBandInsteadOfChargingLift's unit-level twin ───────────────
        let controlApp = launchToHome(extraArguments: ["-debug.homeScrollProbe", "YES"], forceFreshLaunch: true)
        openTab(controlApp, named: "Home")
        pause(1.5)
        press(.down, times: 3, gap: 0.9)
        pause(4.0)
        if let controlLine = readSettleLine(controlApp, "61c_control_leg_off") {
            let report = XCTAttachment(string: controlLine)
            report.name = "61_control_leg_off"
            report.lifetime = .keepAlways
            add(report)
            NSLog("[WAVE9] 61 control leg (reach-hold OFF, bandLo expected ≈-4): %@", controlLine)
        }
    }

    // MARK: - BUG-112: Up does nothing after a down-then-up walk strands row 1 above the fold

    /// One parsed `debug_pinned` settle line, kept per row for the BUG-112 down-vs-up comparison
    /// (`runBug112UpWalk`). Every field but `row`/`raw` is optional because the `settlePlan`
    /// terminal-outcome branches append different tails to the same base line — see
    /// `BrowseComponents.swift`'s own `key=value` field-list doc comment — so a caller has to
    /// decide row by row whether a missing key is fatal, the same discipline `test58`/`test61`
    /// already use with bare `Self.probeValue` calls.
    private struct Bug112Sample {
        let row: String
        let margin: Int?
        let y: Int?
        let rowH: Int?
        let lastRowShaped: Int?
        let seq: Int?
        let nudge: Int?
        let pull: Int?
        let pbDisarm: Int?
        let disarmed: Int?
        let inBand: Int?
        let raw: String
    }

    private static func parseBug112Sample(_ line: String) -> Bug112Sample {
        Bug112Sample(
            row: probeToken(line, key: "row") ?? "-",
            margin: probeValue(line, key: "margin"),
            y: probeValue(line, key: "y"),
            rowH: probeValue(line, key: "rowH"),
            lastRowShaped: probeValue(line, key: "lastRowShaped"),
            seq: probeValue(line, key: "seq"),
            nudge: probeValue(line, key: "nudge"),
            pull: probeValue(line, key: "pull"),
            pbDisarm: probeValue(line, key: "pbDisarm"),
            disarmed: probeValue(line, key: "disarmed"),
            inBand: probeValue(line, key: "inBand"),
            raw: line
        )
    }

    /// Shared body for `test63Bug112FirstRowReachableAfterUpWalk` / `test64Bug112UpWalkWithCompressionOff`
    /// — the two tests differ only in `app`'s launch arguments and this helper's gate parameters.
    ///
    /// BUG-112 (reported on Apple TV hardware, beta.18-rc11, Medium+ poster size with Hide Titles
    /// ON — regime key prefix `P351c0`, carousel hero, zoom on): walk Down to Home's last row,
    /// walk back Up to row 2, then press Up again — nothing happens. Row 1 (a collection folder
    /// row) sits scrolled entirely above the rows viewport, clipped, and tvOS will not focus a
    /// clipped item. The tester's Row Settle probe shows rows 2–4 parking at `margin=-102…-108`
    /// on the way up versus roughly `-8` on the way down.
    ///
    /// H1 (what the down-vs-up table is evidence for): rc11's `rowCardLinkFrameFloor`
    /// (`PinnedRowGeometry.lastRowLinkFrameFloor` = max(linkFrame, viewport − 24)) grows the last
    /// row's label/shelf, so the down-walk ends at a deeper content offset than before rc11, and
    /// the up-walk only reveals the MINIMUM needed per row rather than unwinding that surplus —
    /// so it never gets back to where row 1 is reachable. H2 (not directly probed here): a fixed
    /// ~96pt device park slack rc11 merely stopped correcting. H4 (the per-row assertion below):
    /// the floor leaking onto a row that isn't actually the last one (`lastRowShaped=1` reported
    /// on a middle row).
    ///
    /// No band assertions — `test58LastRowFrameFloor`'s own notes establish the FA87 simulator's
    /// focus engine parks every row out of band regardless of mode, so `inBand=`/`margin=` are
    /// recorded for the human pass, not asserted. `test48`'s Leg A/B needs captions ON and
    /// `test58` needs zoom on with Large; this test's own premise (Medium+, Hide Titles ON) is
    /// disjoint from both, so it sets it up directly rather than reusing either fixture path.
    private func runBug112UpWalk(app: XCUIApplication, prefix: String, expectFits: Int, requireRegimePrefix: String?) throws {
        openTab(app, named: "Home")
        pause(1.5)

        press(.down, times: 1, gap: 0.9)
        pause(4.0)
        guard let firstLine = readSettleLine(app, "\(prefix)a_row1") else { return }
        guard let firstRowToken = Self.probeToken(firstLine, key: "row"), firstRowToken != "-" else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the entry settle carries no row= (or row=-); the PINNED (Nuvio-style) settle probe only reports rows in Home's pinned-hero carousel container, so this fixture is likely running the classic in-scroll hero BUG-112 does not reproduce under. Full settle line: \(firstLine)")
        }
        let firstRowKey = firstRowToken
        let regimeToken = Self.probeToken(firstLine, key: "regime") ?? "-"

        if let requireRegimePrefix {
            guard regimeToken.hasPrefix(requireRegimePrefix),
                  let fits = Self.probeValue(firstLine, key: "fits"), fits == expectFits else {
                let fitsValue = Self.probeValue(firstLine, key: "fits")
                throw XCTSkip("FIXTURE ASSUMPTION UNMET — regime='\(regimeToken)' fits=\(fitsValue.map(String.init) ?? "-") does not show the tester's BUG-112 regime (want a key with prefix '\(requireRegimePrefix)' and fits=\(expectFits)); run FixtureSetupTests/testSetHideLabelsOn then testSetPosterSizeMediumPlus and rerun. Full settle line: \(firstLine)")
            }
        } else {
            guard let fits = Self.probeValue(firstLine, key: "fits") else {
                XCTFail("settle line missing fits= — the settle line is append-only by contract. Full settle line: \(firstLine)")
                return
            }
            guard fits == expectFits else {
                throw XCTSkip("FIXTURE ASSUMPTION UNMET — fits=\(fits) (regime='\(regimeToken)'), expected \(expectFits) — the -debug.pinnedHeroCompressionOff knob did not take (the settle plan still fits). Full settle line: \(firstLine)")
            }
        }

        // ── Down walk: dedup to the FIRST sample seen per row key, in row order ────────────────
        var downSamples: [String: Bug112Sample] = [firstRowKey: Self.parseBug112Sample(firstLine)]
        var orderedKeys = [firstRowKey]

        guard let walk = try walkToLastRow(
            app, baselineLine: firstLine, shotPrefix: "\(prefix)b", settleLine: readSettleLine
        ) else { return }

        for line in walk.walked + [walk.line] {
            let sample = Self.parseBug112Sample(line)
            if downSamples[sample.row] == nil {
                downSamples[sample.row] = sample
                orderedKeys.append(sample.row)
            }
        }

        guard orderedKeys.count >= 3 else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the down walk only visited \(orderedKeys.count) distinct row(s) (\(orderedKeys)); BUG-112 needs at least 3 (row 1, row 2, and a last row) to reproduce the up-walk. Add more Home rows and rerun.")
        }
        let secondRowKey = orderedKeys[1]

        // ── Up walk: press Up until focus reports back on row 2, dedup to the FIRST sample per
        //    row key on the way up (mirrors the down walk above) ──────────────────────────────
        var upSamples: [String: Bug112Sample] = [:]
        var reachedRow2 = false
        var lastThreeRaw: [String] = []
        let upBudget = orderedKeys.count + 6
        for step in 0..<upBudget {
            press(.up, times: 1, gap: 0.9)
            pause(2.5)
            guard let line = readSettleLine(app, "\(prefix)c\(step)_up_toward_row2") else { return }
            lastThreeRaw.append(line)
            if lastThreeRaw.count > 3 { lastThreeRaw.removeFirst() }
            let sample = Self.parseBug112Sample(line)
            if upSamples[sample.row] == nil {
                upSamples[sample.row] = sample
            }
            if sample.row == secondRowKey {
                reachedRow2 = true
                break
            }
        }

        guard reachedRow2 else {
            let report = XCTAttachment(string: lastThreeRaw.joined(separator: "\n"))
            report.name = "\(prefix)x_never_reached_row2"
            report.lifetime = .keepAlways
            add(report)
            shot(app, "\(prefix)x_never_reached_row2")
            XCTFail("BUG-112: the up walk never got back to row 2 ('\(secondRowKey)') within \(upBudget) presses. Last three settle lines: \(lastThreeRaw.joined(separator: " || "))")
            return
        }

        shot(app, "\(prefix)c_row2_before_final_up")

        // ── Final presses: the reported repro is Up doing nothing once row 2 has focus and row 1
        //    (scrolled off the top) is unreachable ────────────────────────────────────────────
        let row2Seq = upSamples[secondRowKey]?.seq
        var finalSamples: [Bug112Sample] = []
        for step in 0..<3 {
            press(.up, times: 1, gap: 0.9)
            pause(2.5)
            guard let line = readSettleLine(app, "\(prefix)d\(step)_final_up") else { return }
            finalSamples.append(Self.parseBug112Sample(line))
        }
        let landedOnRow1 = finalSamples.contains { $0.row == firstRowKey }
        let seqAnalysis = finalSamples.map { sample -> String in
            guard let seq = sample.seq else { return "\(sample.row) seq=?" }
            guard let row2Seq else { return "\(sample.row) seq=\(seq) (no row2 baseline)" }
            return "\(sample.row) seq=\(seq) (\(seq == row2Seq ? "FROZEN — no settle fired" : "advanced") vs row2 seq=\(row2Seq))"
        }.joined(separator: "; ")

        // ── Attachments ─────────────────────────────────────────────────────────────────────
        let keysReport = XCTAttachment(string: orderedKeys.enumerated().map { "\($0.offset + 1). \($0.element)" }.joined(separator: "\n"))
        keysReport.name = "\(prefix)_row_keys"
        keysReport.lifetime = .keepAlways
        add(keysReport)

        func fmt(_ v: Int?) -> String { v.map(String.init) ?? "-" }
        var deltas: [Int] = []
        var tableLines = ["row | margin_down | margin_up | delta | y_down | y_up | delta_y | rowH_down | lastRowShaped_down | lastRowShaped_up | inBand_up | nudge_up | pull_up | pbDisarm_up"]
        for key in orderedKeys {
            let down = downSamples[key]
            let up = upSamples[key]
            var delta: Int?
            if let md = down?.margin, let mu = up?.margin { delta = md - mu }
            if let delta { deltas.append(delta) }
            var deltaY: Int?
            if let yd = down?.y, let yu = up?.y { deltaY = yd - yu }
            tableLines.append("\(key) | \(fmt(down?.margin)) | \(fmt(up?.margin)) | \(fmt(delta)) | \(fmt(down?.y)) | \(fmt(up?.y)) | \(fmt(deltaY)) | \(fmt(down?.rowH)) | \(fmt(down?.lastRowShaped)) | \(fmt(up?.lastRowShaped)) | \(fmt(up?.inBand)) | \(fmt(up?.nudge)) | \(fmt(up?.pull)) | \(fmt(up?.pbDisarm))")
        }
        if !deltas.isEmpty {
            let sorted = deltas.sorted()
            let median: Double = sorted.count % 2 == 0
                ? Double(sorted[sorted.count / 2 - 1] + sorted[sorted.count / 2]) / 2.0
                : Double(sorted[sorted.count / 2])
            let lastKey = orderedKeys[orderedKeys.count - 1]
            tableLines.append("")
            tableLines.append("median(margin_down-margin_up)=\(String(format: "%.1f", median)) max=\(sorted.last ?? 0) over \(deltas.count) row(s) with both samples; last row '\(lastKey)' rowH_down=\(fmt(downSamples[lastKey]?.rowH)) lastRowShaped_down=\(fmt(downSamples[lastKey]?.lastRowShaped))")
        }
        let tableReport = XCTAttachment(string: tableLines.joined(separator: "\n"))
        tableReport.name = "\(prefix)_down_vs_up"
        tableReport.lifetime = .keepAlways
        add(tableReport)

        let finalReport = XCTAttachment(string: finalSamples.map(\.raw).joined(separator: "\n") + "\n\nseq analysis: \(seqAnalysis)")
        finalReport.name = "\(prefix)_final_presses"
        finalReport.lifetime = .keepAlways
        add(finalReport)

        // ── Assertions ──────────────────────────────────────────────────────────────────────
        XCTAssertTrue(
            landedOnRow1,
            "BUG-112: Up from row 2 never reached row 1 ('\(firstRowKey)') in three presses — matches the reported repro (row 1 scrolled entirely above the rows viewport, clipped, unreachable by Up). Final settle lines: \(finalSamples.map(\.raw).joined(separator: " || "))"
        )
        let lastKey = orderedKeys[orderedKeys.count - 1]
        for key in orderedKeys where key != lastKey {
            if let shaped = downSamples[key]?.lastRowShaped {
                XCTAssertNotEqual(shaped, 1, "H4: the last-row frame floor leaked to a non-last row ('\(key)') on the way down. Full settle line: \(downSamples[key]?.raw ?? "-")")
            }
            if let shaped = upSamples[key]?.lastRowShaped {
                XCTAssertNotEqual(shaped, 1, "H4: the last-row frame floor leaked to a non-last row ('\(key)') on the way up. Full settle line: \(upSamples[key]?.raw ?? "-")")
            }
        }

        shot(app, "\(prefix)d_after_up_from_row2")
    }

    /// BUG-112 at the tester's own regime (Medium+, Hide Titles ON, zoom on — see
    /// `runBug112UpWalk`'s header comment for the full repro and hypotheses). Set the fixture
    /// with `FixtureSetupTests.testSetHideLabelsOn` then `testSetPosterSizeMediumPlus`.
    func test63Bug112FirstRowReachableAfterUpWalk() throws {
        let app = launchToHome(
            extraArguments: ["-no_zoom_on_focus", "NO", "-debug.homeScrollProbe", "YES", "-debug.pinnedRowSettleProbe", "YES"],
            forceFreshLaunch: true
        )
        try runBug112UpWalk(app: app, prefix: "63", expectFits: 1, requireRegimePrefix: "P351c0")
    }

    /// Same BUG-112 repro as `test63Bug112FirstRowReachableAfterUpWalk`, with rc11's suspected
    /// cause (H1, the last-row frame floor) switched off via `-debug.pinnedHeroCompressionOff` —
    /// the knob works by making the settle plan NOT fit (`fits=0`), which is why the gate checks
    /// `fits` rather than the regime key here. If Up from row 2 reaches row 1 in THIS test but not
    /// in test63, H1 is confirmed; if it fails here too, H1 is not the whole story and H2/H4 need
    /// a harder look.
    func test64Bug112UpWalkWithCompressionOff() throws {
        let app = launchToHome(
            extraArguments: [
                "-no_zoom_on_focus", "NO", "-debug.homeScrollProbe", "YES", "-debug.pinnedRowSettleProbe", "YES",
                "-debug.pinnedHeroCompressionOff", "YES"
            ],
            forceFreshLaunch: true
        )
        try runBug112UpWalk(app: app, prefix: "64", expectFits: 0, requireRegimePrefix: nil)
    }

    /// BUG-112 (Item A): the Up fallback. The SHIPPED trigger — an Up press the focus engine did
    /// not consume — cannot be reproduced here: the FA87 simulator's engine resolves Up from row 2
    /// into a fully off-screen row 1 every time (that is exactly what test63/test64 record). So
    /// this gate arms `-debug.homeUpFallbackForce YES`, which binds the IDENTICAL fallback body to
    /// Play/Pause, and proves the action ladder end to end: the request reaches the previous row,
    /// that row takes focus, and the settle line's `row=` becomes the previous row's key.
    ///
    /// What it deliberately does NOT prove: that `onMoveCommand(.up)` is delivered on hardware when
    /// the engine gives up. That is the device pass — Steven's Row Settle pane will show the
    /// `upFallback row=… prev=… action=…` line the same fallback writes.
    ///
    /// The proxy trigger's one PREMISE: Play/Pause must be free on Home's rows. It is not free
    /// whenever a trailer is playing for the FOCUSED card — `CatalogRowView`'s card binds
    /// `.onPlayPauseCommand` to the mute toggle exactly then (`muteToggle`), and a handler on the
    /// focused view wins over this screen's, so the press never reaches the trigger and the probe
    /// stays at `-`. That is not hypothetical: it is what killed this gate on rc13, once the
    /// bundled-TMDB-key port let this fixture's Home resolve hero trailers it had never resolved
    /// before. `inline_trailers_enabled` is device-local `@AppStorage`, so the premise is PINNED
    /// here in the argument domain rather than left to whatever the synced profile happens to
    /// carry — which also takes Trailer Location out of the picture, hero or poster.
    func test65Bug112UpFallbackFocusesThePreviousRow() throws {
        let app = launchToHome(
            extraArguments: [
                "-no_zoom_on_focus", "NO", "-debug.homeScrollProbe", "YES",
                "-debug.pinnedRowSettleProbe", "YES", "-debug.homeUpFallbackForce", "YES",
                "-inline_trailers_enabled", "NO"
            ],
            forceFreshLaunch: true
        )
        openTab(app, named: "Home")
        pause(1.5)

        press(.down, times: 1, gap: 0.9)
        pause(3.5)
        guard let firstLine = readSettleLine(app, "65a_row1") else { return }
        guard let rowOneKey = Self.probeToken(firstLine, key: "row"), rowOneKey != "-" else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the entry settle carries no row= (or row=-): this fixture is not in the PINNED (Nuvio-style) hero mode BUG-112 lives in. Full settle line: \(firstLine)")
        }

        press(.down, times: 1, gap: 0.9)
        pause(3.5)
        guard let secondLine = readSettleLine(app, "65b_row2") else { return }
        guard let rowTwoKey = Self.probeToken(secondLine, key: "row"), rowTwoKey != rowOneKey else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the second Down did not reach a second row (row='\(Self.probeToken(secondLine, key: "row") ?? "-")'); BUG-112's fallback needs a row WITH a predecessor. Full settle line: \(secondLine)")
        }

        remote.press(.playPause)
        pause(3.0)

        let fallback = app.staticTexts["debug_upfallback"]
        guard fallback.waitForExistence(timeout: 10) else {
            XCTFail("debug_upfallback probe missing — it is DEBUG-only (HomeView.swift); is this a Release build?")
            return
        }
        let fallbackLine = fallback.label
        let fallbackReport = XCTAttachment(string: fallbackLine)
        fallbackReport.name = "65c_upfallback_line"
        fallbackReport.lifetime = .keepAlways
        add(fallbackReport)
        shot(app, "65c_after_fallback")

        XCTAssertEqual(Self.probeToken(fallbackLine, key: "row"), rowTwoKey,
                       "the fallback fired for the wrong row — it must act for the row that HAD focus. Full line: \(fallbackLine)")
        XCTAssertEqual(Self.probeToken(fallbackLine, key: "prev"), rowOneKey,
                       "the fallback targeted the wrong predecessor. Full line: \(fallbackLine)")
        XCTAssertNotEqual(Self.probeToken(fallbackLine, key: "action"), "giveup",
                          "every rung of the hand-off ladder missed. Full line: \(fallbackLine)")

        guard let landedLine = readSettleLine(app, "65d_landed") else { return }
        XCTAssertEqual(Self.probeToken(landedLine, key: "row"), rowOneKey,
                       "BUG-112 Item A: the fallback did not land focus on the previous row ('\(rowOneKey)'). Fallback line: \(fallbackLine) || settle line: \(landedLine)")

        XCTAssertNotNil(Self.probeValue(landedLine, key: "dir"),
                        "the settle line lost `dir=` — it is append-only by contract. Full line: \(landedLine)")
        XCTAssertNotNil(Self.probeValue(landedLine, key: "rearm"),
                        "the settle line lost `rearm=` — it is append-only by contract. Full line: \(landedLine)")
    }

    // MARK: - FEAT-32: description → full-screen trailer bridge

    /// Opens a detail page with trailer auto-play forced on and lets its 4 s timer fire the same
    /// request the Watch Trailer button makes. The `debug_bridge` probe (DEBUG, invisible) records
    /// every phase the bridge passes through; after Back and the settle it must read the full
    /// `idle>leaving>playing>returning>idle` path. Existence of the caption or the chrome is NOT an
    /// oracle here: hidden SwiftUI elements still exist to XCUITest (`accessibilityHidden` did not
    /// change that on the tvOS 27 runtime), so the trace is the only honest signal. The screenshots
    /// give the human pass the look of each phase. Soft-skips when the fixture title resolves no
    /// trailer.
    func test51TrailerBridgeAutoPlay() throws {
        let app = launchToHome(
            extraArguments: ["-detail_trailer_autoplay", "YES", "-detail_trailer_background", "YES",
                             "-debug.trailerDiagnostics", "YES", "-debug.trailerProbe", "YES"],
            forceFreshLaunch: true
        )
        // ui-legs (2026-10-22): Detail-page entry by the shared, focus-verified Search route; the
        // hero-CTA Select here was blind (the CTA's existence was checked, never its focus). No
        // settle wait: the bridge must still read idle before the 4 s auto-play fires.
        guard DetailEntryRoute(test: self, app: app).openDetail(settle: false) else { return }
        shot(app, "51a_detail")

        // Watch Trailer only renders once the hero trailer resolved, which is auto-play's
        // precondition too.
        // Exact label: a CONTAINS 'Trailer' match also hit the "Trailers & Extras" cards on a page
        // whose hero trailer never resolved, and the test then pressed Menu on a page with no
        // cover and popped it (two runs, 2026-09-05 18:20).
        let watch = app.buttons["Watch Trailer"]
        guard watch.waitForExistence(timeout: 12) else {
            throw XCTSkip("no trailer resolved for the fixture's first title; the bridge has nothing to play")
        }
        let probe = app.staticTexts["debug_bridge"]
        XCTAssertTrue(probe.waitForExistence(timeout: 5), "debug_bridge probe missing (DEBUG build?)")
        XCTAssertEqual(probe.label, "debug_bridge trace=idle", "the bridge must be idle before auto-play fires")

        // Auto-play fires 4 s after the page settles with no input; the leave runs 0.6 s more.
        pause(5.5)
        shot(app, "51b_leaving_or_playing")
        pause(3)
        shot(app, "51c_playing")

        remote.press(.menu)
        pause(0.4)
        shot(app, "51d_returning")
        // Poll the probe for the settle: the chrome animates back 0.5 s after it.
        let settled = NSPredicate(format: "label ENDSWITH 'returning>idle'")
        let settledExp = expectation(for: settled, evaluatedWith: probe)
        wait(for: [settledExp], timeout: 8)
        pause(1.5)
        shot(app, "51e_settled")
        let trace = probe.label
        print("[FEAT32] \(trace)")
        XCTAssertEqual(
            trace, "debug_bridge trace=idle>leaving>playing>returning>idle",
            "the bridge did not run its full choreography: \(trace)"
        )
        XCTAssertTrue(watch.exists, "Watch Trailer is gone after the return")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - FEAT-30 sidebar overlay → H9 navigation rail
    //
    // test52SidebarOverlay was deleted with Sidebar mode itself (Home Stage & Strip W2-D retired
    // `SidebarOverlay.swift`; a stored `sidebar_style "sidebar"` now migrates to "rail"). Its cases
    // live on in `NavigationRailUITests`: testRail01 (the rail opens on a Left from a row's first
    // card, never on Up), testRail04 (Menu at a tab root opens it), testRail06 (Select switches tab
    // and hands focus to the new tab's content) and testRail09 (the "sidebar" value reads as Rail).

    // MARK: - FEAT-31: Open Sans typeface

    /// FEAT-31's device-local opt-in (`-ui_font openSans`) resolves every `Theme.Font` token to
    /// Open Sans (`Theme.AppFontFamily`, `DesignSystem/Theme.swift`). AX has no way to see which
    /// font actually rendered, so the two screenshots are this test's real evidence; the
    /// assertions below only confirm the Appearance pane's new "Typeface" row exists and reads
    /// "Open Sans" as its current value.
    ///
    /// Reaches the row with a FIXED down-count from the Theme swatches, the same technique
    /// `FixtureSetupTests.walkFromSwatchesToSizeRow` uses and for the same reason (its doc
    /// comment): `SettingsPickerRow` composes no matchable label on its wrapping Cell/Button, so a
    /// label-based walk (`walkToRowByTreeIndex`) cannot find it, and a lazy List will not have
    /// materialised a row this far down without focus actually having stepped through it. Counted
    /// directly off `AppearanceSettingsPane.body`'s literal order: swatches -> Accent Focus Ring
    /// (1) -> No Zoom on Focus (2) -> OLED True Black (3, rc13 FEAT-38) -> Settings Style (4) ->
    /// Navigation (5) -> Typeface (6) — the same order `FixtureSetupTests` counts Size at 7 from.
    /// (The conditional "Ring Takes Poster Color" / "Depth Takes Poster Color" rows are absent at
    /// the fixture baseline: ring, No Zoom and Card Depth all OFF.)
    func test53TypefaceOpenSans() throws {
        let app = launchToHome(extraArguments: ["-ui_font", "openSans"], forceFreshLaunch: true)
        pause(1.5)
        shot(app, "53a_home_open_sans")

        XCTAssertTrue(openSettingsCategory(app, named: "Appearance"), "Settings › Appearance pane did not open")
        // (revamp: the push already lands on the pane's first row, the swatches — no Right step)
        press(.down, times: 6, gap: 0.6)
        pause(0.8)

        let typefaceRowExists = app.buttons["appearance_row_typeface"].waitForExistence(timeout: 4)
            || app.cells["appearance_row_typeface"].waitForExistence(timeout: 2)
            || app.otherElements["appearance_row_typeface"].waitForExistence(timeout: 2)
        XCTAssertTrue(typefaceRowExists, "appearance_row_typeface row not found on the Appearance pane")
        XCTAssertTrue(app.staticTexts["Open Sans"].waitForExistence(timeout: 4), "Typeface row does not read 'Open Sans' as its current value")
        shot(app, "53b_appearance_typeface")

        // Restore: fresh tabs/system-font launch. `ui_font` was only ever a launch argument here
        // (never written through the UI), so a plain relaunch with no arguments is already back to
        // system — nothing else to undo.
        let restored = launchToHome(forceFreshLaunch: true)
        XCTAssertTrue(restored.state == .runningForeground)
    }

    // MARK: - FEAT-33: collection focus-frame probe (driver only — numbers are a device harvest)

    /// FEAT-33's on-device frame-timing probe (`CollectionFocusFrameProbe`,
    /// `debug.collectionFrameProbe`) answers a tester's "our collection row animates at 30fps, not
    /// official Nuvio's 60fps" report with real per-vsync data instead of a screen recording's own
    /// sample rate. This test is a DRIVER, not a gate: it focuses onto a collection/folder row —
    /// the same `fitem=` `nuvio-folder://` oracle `test31HeroCommitsOnce`'s Leg C uses off the
    /// `debug_hero` probe, since this fixture's Home may or may not have a collection row at all —
    /// so `CollectionRowView`'s `onChange(of: focusedFolderId)` has something to arm the sampler
    /// with, then reads `collection_frame_blob` back from the Developer pane (About until the revamp). The `frames=`/`dropped=`/
    /// `p95=` numbers themselves are a device harvest for a human to read off the attachment/shot,
    /// not something this test judges pass/fail on.
    func test54CollectionFrameProbeDriver() throws {
        // Home Stage & Strip (W3): seeded, so the FA87 guest fixture (no collections of its own,
        // the Wave 0 baseline skip) has a folder tile to drive the sampler with. Classic, as every
        // leg in this class (`launchToHome`). The `defer` re-seeds `"[]"` on every exit.
        let app = launchToHomeWithSeededCollections(Self.folderProbeSeedJson,
                                                    extraArguments: ["-debug.collectionFrameProbe", "YES"])
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        pause(1.5)

        func liveHeroProbe() -> String {
            let probe = app.staticTexts["debug_hero"]
            return probe.exists ? probe.label : ""
        }
        var folderFound = false
        var lastFocusedItem = ""
        var stalledPresses = 0
        for _ in 1...28 {
            press(.down, times: 1)
            pause(0.5)
            let focused = probeField(liveHeroProbe(), "fitem") ?? ""
            if focused.hasPrefix("nuvio-folder://") { folderFound = true; break }
            // Bottom of Home, or no collection row at all: Down stops changing what is focused.
            if focused == lastFocusedItem {
                stalledPresses += 1
            } else {
                stalledPresses = 0
                lastFocusedItem = focused
            }
            if stalledPresses >= 5 { break }
        }
        guard folderFound else {
            throw XCTSkip("no folder/collection tile focused within 28 Down presses on this profile's Home — cannot drive the collection frame probe without one")
        }
        shot(app, "54a_folder_focused")
        // A second focus step inside the same row gives the sampler a second measured window, on
        // top of the one that already fired the instant focus first landed on the row (arm() keys
        // off `onChange(of: focusedFolderId)`, which fired going from nil to this tile).
        press(.right, times: 1, gap: 0.5)
        pause(0.8)

        // Revamp: the probe readouts moved from About into the Developer pane; the push lands on
        // "Hero Paint Diagnostics", the pane's first focusable row.
        XCTAssertTrue(openDeveloper(app), "Settings › Developer pane did not open")
        pause(1)

        // Walk down until the readout itself is on screen, rather than a fixed count: the toggle
        // that gates it (`Collection Frame Probe`) sits several focusable rows into the Developer
        // pane's "Diagnostics" section, behind a few non-focusable `SettingsValueRow`s that don't consume a D-pad stop
        // — see `AppearanceSettingsPane`'s Down-count comment above for why a fixed count is used
        // there but not here (here, the STOP CONDITION is the target itself existing, so an
        // over-shoot is simply a few harmless extra presses at the bottom of the pane, not a wrong
        // landing spot the way a blind fixed count risks).
        // Snapshot walk, not `app.staticTexts[…]` — see `probeBlobLabel`.
        var blobText: String? = nil
        for _ in 0..<20 {
            if let hit = probeBlobLabel(app, identifier: "collection_frame_blob") { blobText = hit; break }
            remote.press(.down)
            pause(0.5)
        }
        if blobText == nil {
            pause(2)
            blobText = probeBlobLabel(app, identifier: "collection_frame_blob")
        }
        guard let text = blobText else {
            shot(app, "54x_about_no_blob")
            let f = focusedButton(app)
            print("[test54] no blob; focused=\(f.map { "\($0.identifier)|\($0.label)|\($0.frame)" } ?? "nil") toggles=\(app.switches.count + app.descendants(matching: .toggle).count) cells=\(app.cells.count)")
            throw XCTSkip("collection_frame_blob never appeared on the Developer pane — cannot read the frame-timing harvest")
        }
        let attachment = XCTAttachment(string: text)
        attachment.name = "54a_frame_probe_text"
        attachment.lifetime = .keepAlways
        add(attachment)
        print("[FEAT33] \(text)")
        shot(app, "54b_frame_probe")
        XCTAssertTrue(text.contains("focus n="), "collection_frame_blob has no 'focus n=' line — the sampler never measured a focus step: \(text)")
    }

    /// BUG-102 (rc9, 2026-09-10): with No Zoom on Focus OFF and the accent ring ON, a focused
    /// collection folder tile draws the accent ring (it drew nothing before rc9 — `FolderTile`
    /// only knew the no-zoom still ring). Evidence leg, not a measurement: the walk is test54's
    /// (Down until the hero probe's `fitem` names a `nuvio-folder://` item — the collection row
    /// can be ~40 rows deep on this profile), then one screenshot of the focused tile for the
    /// record. Asserts only that a folder tile was reached and that a screenshot was attached;
    /// whether the ring survives the native lift on hardware is the device pass's question.
    func test56CollectionFolderRingWithZoomOn() throws {
        let app = launchToHome(extraArguments: ["-no_zoom_on_focus", "NO", "-accent_focus_ring", "YES",
                                                 "-debug.cardGeometryProbe", "YES"],
                               forceFreshLaunch: true)
        // Codex r1 P2: restore the default settings on EVERY exit, the skip below included — a
        // skipped run otherwise leaves the app running with the forced ring-on/zoom-on overrides,
        // and a later `launchToHome()` without arguments can attach to that process and inherit
        // them (order-dependent results in the rest of the suite).
        defer {
            let restored = launchToHome(forceFreshLaunch: true)
            XCTAssertTrue(restored.state == .runningForeground)
        }
        pause(1.5)

        func liveHeroProbe() -> String {
            let probe = app.staticTexts["debug_hero"]
            return probe.exists ? probe.label : ""
        }

        func namedFrames(_ identifier: String) -> [CGRect] {
            guard let root = try? app.snapshot() else { return [] }
            var out: [CGRect] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.identifier == identifier { out.append(node.frame) }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }

        // Group rects by aspect ratio (width / height, tolerance ±0.03 against the group's first
        // member) so a mixed-shape row (poster 2:3, square, landscape 16:9) never compares a
        // tile's height against a differently-shaped sibling's.
        func aspectGroups(_ rects: [CGRect]) -> [[CGRect]] {
            var groups: [[CGRect]] = []
            for rect in rects {
                guard rect.height > 0 else { continue }
                let ratio = rect.width / rect.height
                if let idx = groups.firstIndex(where: { group in
                    guard let rep = group.first, rep.height > 0 else { return false }
                    return abs(rep.width / rep.height - ratio) <= 0.03
                }) {
                    groups[idx].append(rect)
                } else {
                    groups.append([rect])
                }
            }
            return groups
        }
        // The modal (most common, within 1pt) height in a group of same-shape rects — i.e. the
        // group's "rest" height. Ties are broken toward the smaller height: a lift only ever
        // grows a tile, so on a tie the smaller value is the more plausible rest state.
        func modalHeight(_ rects: [CGRect]) -> CGFloat? {
            let heights = rects.map { $0.height }.sorted()
            guard !heights.isEmpty else { return nil }
            var bestHeight: CGFloat?
            var bestCount = 0
            for h in heights {
                let count = heights.filter { abs($0 - h) < 1 }.count
                if count > bestCount {
                    bestCount = count
                    bestHeight = h
                }
            }
            return bestHeight
        }
        // Rects in `group` that stand at least `margin`pt taller than the group's own rest height.
        func liftedRects(in group: [CGRect], margin: CGFloat) -> [CGRect] {
            guard let rest = modalHeight(group) else { return [] }
            return group.filter { $0.height - rest >= margin }
        }

        // P2 fix (was an unconditional XCTSkip below): before this runtime is trusted to say "I
        // cannot report transformed frames," prove that claim against an INDEPENDENT control this
        // same walk already passes through — the poster catalog rows, which `test49RingModeRiseMatchesAllowance`
        // shows this harness CAN measure a 20pt rise on (`poster_card`). The walk crosses several
        // catalog rows before it ever reaches the folder row, and the first Down press can just as
        // easily land on the Continue Watching row (`LandscapeCard`, no `poster_artwork` lift) as on
        // a poster row — so the control is sampled on EVERY Down press, not only the first, and
        // `framesReportTransforms` latches true the first time a press shows exactly one
        // `poster_artwork` rect standing ≥10pt above its shape group's rest height. `controlObserved`
        // (any press saw ≥2 poster rects at all) is tracked separately so a folder-row skip can say
        // whether the control was simply unavailable, as opposed to having demonstrated untransformed
        // frames.
        var framesReportTransforms = false
        var controlObserved = false
        var folderFound = false
        var lastFocusedItem = ""
        var stalledPresses = 0
        for _ in 1...45 {
            press(.down, times: 1)
            pause(0.5)
            let posterArtworkRects = namedFrames("poster_artwork")
            if posterArtworkRects.count >= 2 {
                controlObserved = true
            }
            if !framesReportTransforms {
                let lifted = aspectGroups(posterArtworkRects).flatMap { liftedRects(in: $0, margin: 10) }
                if lifted.count == 1 {
                    framesReportTransforms = true
                }
            }
            let focused = probeField(liveHeroProbe(), "fitem") ?? ""
            if focused.contains("nuvio-folder://") { folderFound = true; break }
            if focused == lastFocusedItem {
                stalledPresses += 1
            } else {
                stalledPresses = 0
                lastFocusedItem = focused
            }
            if stalledPresses >= 5 { break }
        }
        guard folderFound else {
            throw XCTSkip("no folder/collection tile focused within 45 Down presses on this profile's Home")
        }
        pause(1)
        shot(app, "56a_folder_ring_zoom_on")

        // BUG-108 gate. What the SIMULATOR can prove is not the hardware compositor bug (it does not
        // reproduce it — see the FEAT-14 graveyard in PosterCard.swift): it is the GEOMETRIC claim
        // underneath the fix, that the ring and the artwork are one scaled layer and the rise costs
        // the row no reflow.
        let artworkRects = namedFrames("folder_artwork")
        let cardRects = namedFrames("folder_card")
        guard artworkRects.count >= 2, cardRects.count >= 2 else {
            XCTFail("`-debug.cardGeometryProbe YES` published \(artworkRects.count) folder_artwork / \(cardRects.count) folder_card rects — the probe is not armed (DEBUG + NSArgumentDomain) or no folder row is on screen")
            return
        }
        // P3 fix: the collection row is mixed-shape (poster 2:3, square, landscape 16:9), so a
        // single tallest-rect-wins heuristic across ALL shapes can pick a resting POSTER over a
        // correctly lifted SQUARE (at Medium a lifted square is ~260pt tall, a resting poster
        // ~330pt). Group by aspect ratio first and judge "lifted" against each group's own rest
        // height, then require exactly one lifted rect across every group.
        let artworkGroups = aspectGroups(artworkRects)
        let allLifted = artworkGroups.flatMap { liftedRects(in: $0, margin: 10) }
        guard allLifted.count == 1 else {
            if framesReportTransforms {
                let perGroupHeights = artworkGroups.map { $0.map { $0.height } }
                XCTFail("expected exactly one lifted folder tile across all shape groups, found \(allLifted.count) (per-group heights: \(perGroupHeights))")
                return
            }
            throw XCTSkip("control never saw a lifted poster (observed=\(controlObserved))")
        }
        let focusedArt = allLifted[0]
        guard let group = artworkGroups.first(where: { $0.contains(focusedArt) }) else {
            XCTFail("internal: lifted rect \(focusedArt) not found in its own aspect group")
            return
        }
        guard group.count >= 2 else {
            throw XCTSkip("the only lifted folder tile is in a shape group with no resting sibling to compare against (singleton group, height \(focusedArt.height))")
        }
        guard let restHeight = modalHeight(group),
              let restArt = group.filter({ $0 != focusedArt })
                  .min(by: { abs($0.height - restHeight) < abs($1.height - restHeight) }) else {
            throw XCTSkip("no resting folder tile of the same shape on screen to compare against")
        }
        let rise = restArt.minY - focusedArt.minY
        XCTAssertEqual(rise, 20, accuracy: 2.5, "focused folder artwork rose \(rise)pt; focused=\(focusedArt) rest=\(restArt)")
        XCTAssertEqual(focusedArt.maxY - restArt.maxY, rise, accuracy: 2.5)
        XCTAssertEqual((focusedArt.width - restArt.width) / 2,
                       rise * (restArt.width / restArt.height), accuracy: 3.0,
                       "width growth must be the same uniform scale as the height growth")
        let focusedCard = cardRects.min(by: { abs($0.midX - focusedArt.midX) < abs($1.midX - focusedArt.midX) })!
        let restCard = cardRects.min(by: { abs($0.midX - restArt.midX) < abs($1.midX - restArt.midX) })!
        XCTAssertEqual(focusedCard.minY, restCard.minY, accuracy: 2.0,
                       "the tile's LAYOUT box moved — the lift is not render-only")

        press(.right, times: 1, gap: 0.5)
        pause(1)
        shot(app, "56b_folder_ring_zoom_on_second_tile")
    }

    /// One pinned collection of three folders (poster, landscape, square), each with a stable
    /// `heroBackdropUrl` so a focused tile reaches the `debug_hero` probe's `fitem=nuvio-folder://…`
    /// (the `folderProbeSeedJson` rule). Test56b's fixture.
    private static let folderShapesSeedJson = """
    [{"id":"zzshapes-collection","title":"ZZShapes","pinToTop":true,"showAllTab":true,"folders":[\
    {"id":"zzshapes-f0","title":"ZZShapesPoster","tileShape":"poster","hideTitle":false,"heroBackdropUrl":"https://images.metahub.space/background/medium/tt0111161/img","sources":[{"provider":"addon","addonId":"com.linvo.cinemeta","type":"movie","catalogId":"top"}]},\
    {"id":"zzshapes-f1","title":"ZZShapesLandscape","tileShape":"landscape","hideTitle":false,"heroBackdropUrl":"https://images.metahub.space/background/medium/tt0068646/img","sources":[{"provider":"addon","addonId":"com.linvo.cinemeta","type":"movie","catalogId":"top"}]},\
    {"id":"zzshapes-f2","title":"ZZShapesSquare","tileShape":"square","hideTitle":false,"heroBackdropUrl":"https://images.metahub.space/background/medium/tt0071562/img","sources":[{"provider":"addon","addonId":"com.linvo.cinemeta","type":"movie","catalogId":"top"}]}]}]
    """

    /// BUG-216 (GitHub #9 item 1, Home collection half): the DEFAULT cell (Accent Focus Ring OFF,
    /// zoom on) of test56. The tile used to lift only its cover under `.borderless`;
    /// `FolderLabelLift` gives it ring mode's own manual lift there, so a focused folder tile of
    /// every shape rises exactly the pinned row's 20 pt clip allowance, grows uniformly, and its
    /// neighbours stay put. The system lift would fail this (sim, 2026-10-31: poster 23.5 pt,
    /// square 22.3 pt, landscape 13.5 pt). Seeded, because the FA87 fixture has no folder row of
    /// its own (test56 skips there). `folder_card` is outside the lift (the tile's layout box) and
    /// `folder_artwork` inside it, so each tile is its own rest reference: no sibling needed.
    /// The `defer` re-seeds `"[]"`.
    func test56bCollectionFolderDefaultCellRise() throws {
        let app = launchToHomeWithSeededCollections(
            Self.folderShapesSeedJson,
            extraArguments: ["-no_zoom_on_focus", "NO", "-accent_focus_ring", "NO", "-debug.cardGeometryProbe", "YES"])
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        pause(1.5)

        func liveHeroProbe() -> String {
            let probe = app.staticTexts["debug_hero"]
            return probe.exists ? probe.label : ""
        }
        /// Every frame carrying `identifier`, left to right, one per distinct minX (1 pt).
        func namedFrames(_ identifier: String) -> [CGRect] {
            guard let root = try? app.snapshot() else { return [] }
            var out: [CGRect] = []
            func walk(_ node: XCUIElementSnapshot) {
                if node.identifier == identifier { out.append(node.frame) }
                node.children.forEach(walk)
            }
            walk(root)
            var distinct: [CGRect] = []
            for frame in out.sorted(by: { $0.minX < $1.minX })
            where !distinct.contains(where: { abs($0.minX - frame.minX) < 1 }) {
                distinct.append(frame)
            }
            return distinct
        }

        // A row that never renders is a fixture gap (the app refuses the seed on a signed-in cloud
        // account, `[CollectionsSeed] imported=false refused=signedIn`): skip. A row that renders
        // but never takes focus is a regression: fail. The Home hero sits above the row, so it is
        // only realized after a few Down presses.
        var rendered = false
        var reached = false
        for _ in 1...12 {
            rendered = rendered || namedFrames("folder_card").count >= 3
            if (probeField(liveHeroProbe(), "fitem") ?? "").contains("nuvio-folder://") { reached = true; break }
            press(.down, times: 1)
            pause(0.5)
        }
        rendered = rendered || namedFrames("folder_card").count >= 3
        guard rendered || reached else {
            throw XCTSkip("the seeded folder row never rendered (seed refused, or the probe is not armed)")
        }
        guard reached else {
            XCTFail("the seeded folder row rendered but never took focus within 12 Down presses")
            return
        }

        let shapes = ["poster", "landscape", "square"]
        for index in 0..<3 {
            if index > 0 {
                press(.right, times: 1, gap: 0.5)
            }
            pause(1.5)
            let cards = namedFrames("folder_card")
            let arts = namedFrames("folder_artwork")
            guard cards.count >= 3, arts.count >= 3 else {
                XCTFail("`-debug.cardGeometryProbe YES` published \(cards.count) folder_card / \(arts.count) folder_artwork rects for the three seeded tiles")
                return
            }
            shot(app, "56b_default_cell_\(shapes[index])")
            let card = cards[index], art = arts[index]
            let rise = card.minY - art.minY
            XCTAssertEqual(rise, 20, accuracy: 2.5, "\(shapes[index]) tile rose \(rise)pt; card=\(card) art=\(art)")
            XCTAssertEqual(art.maxY - card.maxY, rise, accuracy: 2.5, "\(shapes[index]): the bottom edge must drop by the rise")
            XCTAssertEqual((art.width - card.width) / 2, rise * (card.width / card.height), accuracy: 3.0,
                           "\(shapes[index]): width growth must be the same uniform scale as the height growth")
            for other in 0..<3 where other != index {
                XCTAssertEqual(arts[other].height, cards[other].height, accuracy: 1.5,
                               "\(shapes[other]) tile moved while \(shapes[index]) is focused")
            }
        }
    }

    /// BUG-109 (rc9, u/mrStevenx3): entering a collection folder page and pressing Menu must put
    /// Home focus back on the folder tile the user left from, not on the catalog row above it.
    /// Evidence + gate: the hero probe's `fitem` names the focused item; the same
    /// `nuvio-folder://` id must be reported after the pop. `-debug.pinnedRowSettleProbe YES` is
    /// on so a `covered=1 skipped=1` line lands in the Row Settle pane when the corrector tried to
    /// scroll the covered Home (diagnostics only; the assertion is the landing).
    func test57FolderExitRestoresFocus() throws {
        // Home Stage & Strip (W3): Classic (the folder page is today's grid there; the Stage
        // analogue is test106), and seeded so the FA87 guest fixture has a folder tile to leave
        // from. The `defer` re-seeds `"[]"`.
        let app = launchToHomeWithSeededCollections(Self.folderProbeSeedJson,
                                                    extraArguments: ["-debug.pinnedRowSettleProbe", "YES"])
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        pause(1.5)

        func liveHeroProbe() -> String {
            let probe = app.staticTexts["debug_hero"]
            return probe.exists ? probe.label : ""
        }
        var folderItem: String?
        var lastFocusedItem = ""
        var stalledPresses = 0
        for _ in 1...45 {
            press(.down, times: 1)
            pause(0.5)
            let focused = probeField(liveHeroProbe(), "fitem") ?? ""
            if focused.contains("nuvio-folder://") { folderItem = focused; break }
            if focused == lastFocusedItem {
                stalledPresses += 1
            } else {
                stalledPresses = 0
                lastFocusedItem = focused
            }
            if stalledPresses >= 5 { break }
        }
        guard let folderItem else {
            throw XCTSkip("no folder/collection tile focused within 45 Down presses on this profile's Home")
        }
        shot(app, "57a_folder_focused_before_push")
        remote.press(.select)
        pause(3)
        shot(app, "57b_folder_page")
        remote.press(.menu)
        pause(2.5)
        shot(app, "57c_after_pop")
        let after = probeField(liveHeroProbe(), "fitem") ?? ""
        XCTAssertEqual(after, folderItem, "focus after popping the folder page landed on \(after), expected the folder tile \(folderItem)")
    }

    // MARK: - rc13: BUG-114 (hero Up reaches the tab bar) and BUG-112's swipe half

    /// BUG-114 (GitHub issue #3): from a scrolled-down Home, walking back UP resolves into the
    /// pinned hero CTA natively — the rc12 ladder never sees that move because the engine DID
    /// consume it — and then the next Up dies in the carousel's paging closure while the rows shelf
    /// still holds its deep offset. The tvOS 26 tab bar expands off that offset, so it stays
    /// minimized and unreachable: the reporter's "hero regains focus, shelf keeps its offset, tab
    /// bar stranded".
    ///
    /// rc13's fix is `HomeView.handleHeroUp` — an unresolved Up PRESS or SWIPE from the CTA scrolls
    /// the shelf to `home_top`, which is what lets the bar expand on its own. The oracle is the
    /// `sd=` field appended to `debug_hero` (`isScrolledDown`, the shelf's own not-at-the-top
    /// hysteresis) going 1 → 0 across one Up, with focus still on the hero.
    ///
    /// Three honest skips, because this runtime's focus engine is not the tester's:
    ///  - the walk never reaches the hero (`foc=1`) — the fixture is not in pinned hero mode;
    ///  - the shelf is already at the top (`sd=0`) — there is no wedge to reproduce;
    ///  - the engine resolves Up from the CTA straight into the tab bar — the bar was reachable all
    ///    along here, so there is nothing for the fix to do and nothing this test can prove. That is
    ///    the likeliest sim outcome and it is a SKIP, never a pass: BUG-114 is a device report and
    ///    the device pass owns the verdict.
    func test66Bug114UpFromHeroReachesTheTabBar() throws {
        let app = launchToHome(
            extraArguments: ["-debug.homeScrollProbe", "YES", "-debug.pinnedRowSettleProbe", "YES"],
            forceFreshLaunch: true
        )
        openTab(app, named: "Home")
        pause(1.5)

        let tabNames = ["Home", "Search", "Library", "Add-ons", "Settings", "Profile"]
        func aTabIsFocused() -> Bool {
            tabNames.contains { app.buttons[$0].exists && app.buttons[$0].hasFocus }
        }
        func hero(_ name: String) -> String { heroSrcProbe(app, name) }

        let entry = hero("66a_entry")
        guard entry.contains("pin=1") else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — `pin=0`: this profile renders the CLASSIC in-scroll hero, and BUG-114 is about the PINNED header's CTA. Full probe: \(entry)")
        }

        // Down far enough that the shelf is genuinely scrolled and the bar has minimized.
        press(.down, times: 3, gap: 0.9)
        pause(2.0)
        shot(app, "66b_deep")

        // Walk back up until the hero CTA reports focus. Six is generous for three Downs; more
        // than that means something else is eating the moves and the premise is gone.
        var atHero = false
        for step in 0..<6 {
            press(.up, times: 1, gap: 0.9)
            pause(1.2)
            if hero("66c_up_\(step)").contains("foc=1") { atHero = true; break }
        }
        guard atHero else {
            throw XCTSkip("the Up walk never landed on the hero CTA (`foc=1`) in six presses — BUG-114 starts FROM the CTA, so there is no premise to test here. Last probe: \(hero("66c_final"))")
        }

        let atCta = hero("66d_at_cta")
        guard Self.probeToken(atCta, key: "sd") == "1" else {
            throw XCTSkip("the shelf is already at the top (`sd=\(Self.probeToken(atCta, key: "sd") ?? "-")`) with focus on the CTA, so the tab bar is not stranded and there is no wedge to reproduce. Full probe: \(atCta)")
        }

        // The press under test: an Up the engine cannot place from the CTA.
        press(.up, times: 1, gap: 0.9)
        pause(0.6)
        if aTabIsFocused() {
            shot(app, "66e_engine_resolved_to_bar")
            throw XCTSkip("this runtime's focus engine resolved Up from the CTA straight into the tab bar, so BUG-114's wedge does not reproduce here and `handleHeroUp` was never reached. The fix is device-verified, not sim-verified (see the rc13 device pass).")
        }

        // The shelf must animate back to the top. 0.45s animation plus the hysteresis' own
        // publish, polled rather than slept so a fast landing is not charged two seconds.
        var landed = false
        for step in 0..<8 {
            pause(0.25)
            if Self.probeToken(hero("66f_poll_\(step)"), key: "sd") == "0" { landed = true; break }
        }
        shot(app, "66g_after_up")
        let afterUp = hero("66g_after_up_probe")
        XCTAssertTrue(landed,
            "BUG-114: an Up the engine could not place from the hero CTA must scroll the rows shelf back to `home_top` (`sd=1` → `sd=0`), which is the only thing that lets the tvOS 26 tab bar expand again. Probe after the press: \(afterUp)")
        XCTAssertTrue(afterUp.contains("foc=1"),
            "the fix must not move focus — it scrolls the shelf and leaves the CTA focused so the user's NEXT Up reaches the re-expanded bar (the rounds 5-6 regression class is exactly the opposite). Probe: \(afterUp)")

        // And with the shelf back at the top, the bar is reachable again.
        var reachedBar = false
        for _ in 0..<3 {
            press(.up, times: 1, gap: 0.9)
            pause(0.8)
            if aTabIsFocused() { reachedBar = true; break }
        }
        shot(app, "66h_bar")
        XCTAssertTrue(reachedBar,
            "with the shelf scrolled back to the top the system tab bar must be reachable from the hero CTA within three Up presses — that is the whole point of the scroll. Probe: \(hero("66h_bar_probe"))")
    }

    /// BUG-112, the half rc12 left open: the fallback lands on a button press and never on a
    /// touchpad SWIPE (Steven, 09-13). `onMoveCommand` is fed by directional-button presses only,
    /// so a Siri Remote flick the focus engine could not resolve reached nothing at all;
    /// `HomeUpSwipeCatcher` (a window-level `UISwipeGestureRecognizer` on indirect touches) is the
    /// missing event source.
    ///
    /// The SHIPPED trigger is doubly unreachable here — the simulator has no touch surface to flick
    /// and `XCUIRemote` exposes button presses only, and its focus engine resolves every Up anyway
    /// (test63/test64 record exactly that). So this arms `-debug.homeUpSwipeForce YES`, which binds
    /// Play/Pause to `HomeUpSwipeCatcher.simulateSwipeUp()` — the catcher's OWN entry point, not
    /// the ladder's. Everything the swipe path adds therefore runs for real: the 0.15 s settle
    /// window, the did-focus-move check (Play/Pause moves no focus, so it passes honestly), the
    /// five situational guards, and the rows-vs-hero routing.
    ///
    /// Oracle: `src=swipe` on the `debug_upfallback` line. That token is on EVERY line of one
    /// attempt (see `HomeView.activeUpFallbackSource`), so this does not race the landing the way
    /// a rung-1-only token would — whichever line the probe is showing by the time the harness
    /// reads it, the token is there. The rest mirrors test65: the right origin row, the right
    /// predecessor, not a `giveup`, and the settle line's `row=` becoming the previous row's key.
    ///
    /// `-inline_trailers_enabled NO` for the reason test65 states at length: the proxy trigger is
    /// Play/Pause, and a focused card whose trailer is playing binds that press to its own mute
    /// toggle, so the trigger never fires. Pinned here in the argument domain so neither gate
    /// depends on what the synced profile carries.
    func test67Bug112UpSwipeFallbackFocusesThePreviousRow() throws {
        let app = launchToHome(
            extraArguments: [
                "-no_zoom_on_focus", "NO", "-debug.homeScrollProbe", "YES",
                "-debug.pinnedRowSettleProbe", "YES", "-debug.homeUpSwipeForce", "YES",
                "-inline_trailers_enabled", "NO"
            ],
            forceFreshLaunch: true
        )
        openTab(app, named: "Home")
        pause(1.5)

        press(.down, times: 1, gap: 0.9)
        pause(3.5)
        guard let firstLine = readSettleLine(app, "67a_row1") else { return }
        guard let rowOneKey = Self.probeToken(firstLine, key: "row"), rowOneKey != "-" else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the entry settle carries no row= (or row=-): this fixture is not in the PINNED (Nuvio-style) hero mode BUG-112 lives in. Full settle line: \(firstLine)")
        }

        press(.down, times: 1, gap: 0.9)
        pause(3.5)
        guard let secondLine = readSettleLine(app, "67b_row2") else { return }
        guard let rowTwoKey = Self.probeToken(secondLine, key: "row"), rowTwoKey != rowOneKey else {
            throw XCTSkip("FIXTURE ASSUMPTION UNMET — the second Down did not reach a second row (row='\(Self.probeToken(secondLine, key: "row") ?? "-")'); the fallback needs a row WITH a predecessor. Full settle line: \(secondLine)")
        }

        remote.press(.playPause)
        // 0.15 s settle window + the ladder's first rung + the hand-off, with room to spare.
        pause(3.0)

        let fallback = app.staticTexts["debug_upfallback"]
        guard fallback.waitForExistence(timeout: 10) else {
            XCTFail("debug_upfallback probe missing — it is DEBUG-only (HomeView.swift); is this a Release build?")
            return
        }
        let fallbackLine = fallback.label
        let fallbackReport = XCTAttachment(string: fallbackLine)
        fallbackReport.name = "67c_upfallback_line"
        fallbackReport.lifetime = .keepAlways
        add(fallbackReport)
        shot(app, "67c_after_fallback")

        XCTAssertEqual(Self.probeToken(fallbackLine, key: "src"), "swipe",
                       "the attempt must be attributed to the SWIPE path — if this reads `press` the proxy trigger went through `handleRowsMove` instead of `HomeUpSwipeCatcher.simulateSwipeUp()`, and none of the swipe path's own checks were exercised. Full line: \(fallbackLine)")
        XCTAssertEqual(Self.probeToken(fallbackLine, key: "row"), rowTwoKey,
                       "the fallback fired for the wrong row — it must act for the row that HAD focus. Full line: \(fallbackLine)")
        XCTAssertEqual(Self.probeToken(fallbackLine, key: "prev"), rowOneKey,
                       "the fallback targeted the wrong predecessor. Full line: \(fallbackLine)")
        XCTAssertNotEqual(Self.probeToken(fallbackLine, key: "action"), "giveup",
                          "every rung of the hand-off ladder missed. Full line: \(fallbackLine)")

        guard let landedLine = readSettleLine(app, "67d_landed") else { return }
        XCTAssertEqual(Self.probeToken(landedLine, key: "row"), rowOneKey,
                       "the swipe fallback did not land focus on the previous row ('\(rowOneKey)'). Fallback line: \(fallbackLine) || settle line: \(landedLine)")

        XCTAssertNotNil(Self.probeValue(landedLine, key: "dir"),
                        "the settle line lost `dir=` — it is append-only by contract. Full line: \(landedLine)")
        XCTAssertNotNil(Self.probeValue(landedLine, key: "rearm"),
                        "the settle line lost `rearm=` — it is append-only by contract. Full line: \(landedLine)")
    }

    /// beta.19-rc1 verdict (C, BUG-135): the folder page title RISES AND STAYS. As the grid scrolls,
    /// the title logo moves from its rest slot (top 32, 150 tall) to a compact one (top 12, 64 tall)
    /// over the first 106 pt, the tab chips and the opaque band behind them pin under it, and the
    /// grid fades in once its first posters are warm (≤ 0.45 s) instead of flashing shimmers
    /// (`FolderHeaderGeometry`, `FolderDetailView` in `CollectionsUI.swift`).
    ///
    /// Seeded, so it runs on the FA87 guest fixture (whose Home has no collection row of its own):
    /// `launchToHomeWithSeededCollections` imports one pinned collection with one folder of two
    /// Cinemeta catalogs plus the All tab (three chips), and the `defer` re-seeds `[]`. The seed is
    /// refused at the source on a signed-in cloud account (`HomeViewModel.collectionsSeedRefusal`),
    /// in which case the walk finds no folder and the test skips with that reason.
    ///
    /// XCUITest frames ignore `.offset`/`.scaleEffect` (the header's `.visualEffect`), so the rise
    /// is read from `folder_header_state` (`scrolled= phase= chip= reveal=`) and from screenshot
    /// pixels; the `folder_header` AX frame is compared only at rest, where it equals what is drawn.
    func test69FolderHeaderRisesAndStays() throws {
        let folderTitle = "ZZFolderProbeFolder"
        // GitHub #28: pin the header style (the argument domain shadows a stored Compact).
        let app = launchToHomeWithSeededCollections(Self.folderProbeSeedJson,
                                                    extraArguments: ["-collection_header_style", "standard"])
        defer {
            // The import REPLACED this profile's collections; put back the fixture's (none).
            let restored = launchToHomeWithSeededCollections("[]",
                                                             extraArguments: ["-collection_header_style", "standard"])
            XCTAssertTrue(restored.state == .runningForeground)
        }
        pause(1.5)

        func liveHeroProbe() -> String {
            let probe = app.staticTexts["debug_hero"]
            return probe.exists ? probe.label : ""
        }

        func namedSnapshot(_ identifier: String) -> XCUIElementSnapshot? {
            guard let root = try? app.snapshot() else { return nil }
            var out: XCUIElementSnapshot?
            func walk(_ node: XCUIElementSnapshot) {
                guard out == nil else { return }
                if node.identifier == identifier {
                    out = node
                    return
                }
                node.children.forEach(walk)
            }
            walk(root)
            return out
        }

        func namedFrame(_ identifier: String) -> CGRect? {
            namedSnapshot(identifier)?.frame
        }

        func headerState() -> String {
            let state = app.staticTexts["folder_header_state"]
            return state.exists ? state.label : ""
        }

        func stateToken(_ key: String) -> String? {
            Self.probeToken(headerState(), key: key)
        }

        // 1. Walk Down to the seeded folder tile.
        var folderFound = false
        var lastFocusedItem = ""
        var stalledPresses = 0
        for _ in 1...45 {
            press(.down, times: 1)
            pause(0.5)
            let focused = probeField(liveHeroProbe(), "fitem") ?? ""
            if focused.contains("nuvio-folder://") { folderFound = true; break }
            if focused == lastFocusedItem {
                stalledPresses += 1
            } else {
                stalledPresses = 0
                lastFocusedItem = focused
            }
            if stalledPresses >= 5 { break }
        }
        guard folderFound else {
            let rowShown = app.staticTexts["ZZFolderProbe"].exists
            throw XCTSkip(rowShown
                ? "the seeded collection row is on Home but its folder tile never reported focus through debug_hero fitem= within 45 Down presses"
                : "seeded collection not on Home — seed refused (signed-in cloud account?) or not imported; see the [CollectionsSeed] log line")
        }

        // 2. Open it.
        remote.press(.select)

        // 3. The grid is held back only until its first posters are warm. Its items come from the
        // network first (the gate starts when they land), so wait for the first tile to exist,
        // then expect `reveal=1` within 1.5 s.
        let firstTile = app.descendants(matching: .any)["folder_grid_first_tile"]
        guard firstTile.waitForExistence(timeout: 30) else {
            guard !app.staticTexts["Nothing here yet."].exists else {
                throw XCTSkip("the seeded folder resolved no items (Cinemeta catalogs unavailable?) — nothing to scroll")
            }
            XCTFail("folder_grid_first_tile never appeared within 30 s of opening the seeded folder")
            return
        }
        var revealed = false
        let revealStart = Date()
        repeat {
            if stateToken("reveal") == "1" { revealed = true; break }
            pause(0.1)
        } while Date().timeIntervalSince(revealStart) < 1.5
        if !revealed { revealed = stateToken("reveal") == "1" }
        XCTAssertTrue(revealed, "the grid's reveal gate did not open within 1.5 s of the first tile existing (state: \(headerState()))")
        pause(0.5)
        shot(app, "69a_folder_page_phase0")
        XCTAssertEqual(stateToken("scrolled"), "0", "page opened scrolled (state: \(headerState()))")
        XCTAssertEqual(stateToken("phase"), "0", "page opened with the header already rising (state: \(headerState()))")
        XCTAssertTrue(app.staticTexts[folderTitle].exists, "the folder's title ('\(folderTitle)') is not on the page")

        guard let headerBefore = namedFrame("folder_header") else {
            XCTFail("no folder_header element on screen — the header container carries this identifier")
            return
        }
        XCTAssertEqual(headerBefore.midX, 960, accuracy: 40, "header is not centred on the screen")

        // Where the header is DRAWN. XCUITest frames ignore the `.visualEffect` that moves the
        // title and pins the chips, and the `folder_header` container reports the union of its
        // children, which includes the band's 600 pt overhang above the page (Gate 2 rerun:
        // `(80, -443, 1760, 933)`), so neither gives screen positions once the grid scrolls. The
        // title's own AX frame does, AT REST (s = 0, no effect applied): it is top-aligned in its
        // slot, `restTop` below the page top. Everything else follows from
        // `FolderHeaderGeometry`'s numbers (restated here; the UI test target cannot import the
        // app): compact title slot [12, 76], band gap [78, 90], pinned chips from 92.
        let restTop: CGFloat = 32, compactTop: CGFloat = 12, compactLogoSlot: CGFloat = 64, logoSlot: CGFloat = 150
        let titleElement = app.staticTexts[folderTitle]
        guard titleElement.exists else {
            XCTFail("the title ('\(folderTitle)') is not on the page; pixel checks place the page top from it")
            return
        }
        let titleRestFrame = titleElement.frame
        let pageTop = titleRestFrame.minY - restTop
        let window = app.windows.firstMatch.frame.size
        guard pageTop >= 0, pageTop <= 400 else {
            XCTFail("could not place the page top from the title's rest frame (\(titleRestFrame)); pixel checks need it")
            return
        }
        let restImage = XCUIScreen.main.screenshot().image
        let background = try pixelRGB(in: restImage, at: CGPoint(x: 40, y: pageTop + 40), windowSize: window)
        /// The first 2 pt slice (from the top of the title lane) with title ink: the drawn title's
        /// top edge. The lane is the union of the rest and compact slots, centre ±400 pt; the
        /// chips only enter it once pinned, below the compact title.
        func inkTop(_ image: UIImage) throws -> CGFloat? {
            var y = pageTop + compactTop - 4
            while y < pageTop + restTop + logoSlot {
                let ink = try fractionDiffering(in: image, pointRect: CGRect(x: 560, y: y, width: 800, height: 2),
                                                windowSize: window, from: background, threshold: 40)
                if ink >= 0.01 { return y }
                y += 2
            }
            return nil
        }
        let restInkTop = try inkTop(restImage)
        XCTAssertNotNil(restInkTop, "no title ink in the title lane at rest — the page-top estimate (\(pageTop)) or the header layout is off")
        if let restInkTop {
            XCTAssertTrue((pageTop + restTop - 4)...(pageTop + restTop + 40) ~= restInkTop,
                          "at rest the title's ink starts at \(restInkTop), expected just under its slot top \(pageTop + restTop)")
        }

        // 4. The first tile clears the header's bottom fade. Three chips mean the first focus lands
        // on a chip (`chip=` in the probe; `hasFocus` does not report on every runtime), so one
        // Down moves it to the first grid row, where the focus lift applies.
        if stateToken("chip") != "-" {
            press(.down, times: 1)
            pause(0.6)
        }
        guard let firstTileBefore = namedFrame("folder_grid_first_tile") else {
            XCTFail("folder_grid_first_tile disappeared after moving focus into the grid")
            return
        }
        // The header frame ends `gap` (16) below its band's fade; the grid adds lift (20) + `sm`
        // (12) above the first row. So the AX gap is 32 without the focus transform and 12 with
        // it; anything below 12 means a focused first-row card reaches into the fade.
        let gap = firstTileBefore.minY - headerBefore.maxY
        XCTAssertGreaterThanOrEqual(gap, 12,
                                    "first tile must clear the header's bottom fade with its focus lift (measured gap \(gap); expected 32, or 12 if AX frames carry the lift)")
        let gapAttachment = XCTAttachment(string: "folder_header \(headerBefore) folder_grid_first_tile \(firstTileBefore) gap=\(gap) state=\(headerState())")
        gapAttachment.name = "69_rest_geometry"
        gapAttachment.lifetime = .keepAlways
        add(gapAttachment)

        // 5. Scroll the grid: six Downs, one at a time, catching a mid-rise screenshot if a press
        // leaves the header part way. After every press the drawn title must still be in its lane
        // and must only ever move UP (no jump down, no cut, no gap where it vanishes): the
        // regression this replaces removed the header from the tree on the first press.
        var midShot = false
        var inkTops: [CGFloat] = restInkTop.map { [$0] } ?? []
        var stepLog: [String] = ["rest inkTop=\(String(describing: restInkTop))"]
        for step in 1...6 {
            press(.down, times: 1, gap: 0.7)
            let phase = stateToken("phase")
            if !midShot, let p = phase.flatMap({ Int($0) }), (1...3).contains(p) {
                shot(app, "69b_folder_page_phase\(p)")
                midShot = true
            }
            let top = try inkTop(XCUIScreen.main.screenshot().image)
            stepLog.append("down\(step) phase=\(phase ?? "-") inkTop=\(String(describing: top))")
            guard let top else {
                XCTFail("after Down \(step) the title has no ink anywhere in its lane — it vanished instead of rising (phase \(phase ?? "-"))")
                continue
            }
            if let previous = inkTops.last {
                XCTAssertLessThanOrEqual(top, previous + 3, "after Down \(step) the title jumped DOWN (\(previous) → \(top)); it may only rise")
            }
            inkTops.append(top)
        }
        pause(1)
        shot(app, "69c_folder_page_phase4")
        let steps = XCTAttachment(string: "pageTop=\(pageTop)\n" + stepLog.joined(separator: "\n"))
        steps.name = "69_title_track"
        steps.lifetime = .keepAlways
        add(steps)

        // Premise: the grid must actually have scrolled. A folder too short to scroll never leaves
        // offset 0 on six Downs.
        let firstTileAfter = namedFrame("folder_grid_first_tile")
        let gridMoved = firstTileAfter.map { $0.minY < firstTileBefore.minY - 50 } ?? true
        let premise = XCTAttachment(string: "first tile before minY=\(firstTileBefore.minY) after=\(String(describing: firstTileAfter?.minY)) state=\(headerState())")
        premise.name = "69_scroll_premise"
        premise.lifetime = .keepAlways
        add(premise)
        try XCTSkipUnless(gridMoved, "the seeded folder is too short to scroll on six Downs (first tile minY unchanged)")
        XCTAssertEqual(stateToken("scrolled"), "1", "folder_header_state must read scrolled=1 after scrolling the grid (state: \(headerState()))")
        XCTAssertEqual(stateToken("phase"), "4", "the header must be fully compact after scrolling the grid (state: \(headerState()))")
        XCTAssertTrue(app.staticTexts[folderTitle].exists, "the title left the view tree on scroll — it must rise and stay")

        // 6. Pixels, compact state, at the drawn positions `FolderHeaderGeometry` gives (page
        // top from the title's rest frame above): the compact title at y ∈ [12, 76], the gap
        // between it and the chips at y ∈ [78, 90] (opaque band — grid cards pass UNDER it), the
        // pinned chips from y = 92.
        let image = XCUIScreen.main.screenshot().image
        let compactInkTop = try inkTop(image)
        XCTAssertNotNil(compactInkTop, "no title ink in the title lane once compact")
        if let compactInkTop {
            XCTAssertTrue((pageTop + compactTop - 4)...(pageTop + compactTop + 30) ~= compactInkTop,
                          "the compact title's ink starts at \(compactInkTop), expected just under the compact slot top \(pageTop + compactTop)")
        }
        let titleInk = try fractionDiffering(in: image,
                                             pointRect: CGRect(x: 660, y: pageTop + compactTop, width: 600, height: compactLogoSlot),
                                             windowSize: window, from: background, threshold: 40)
        let bandLeak = try fractionDiffering(in: image,
                                             pointRect: CGRect(x: 100, y: pageTop + 78, width: 1720, height: 12),
                                             windowSize: window, from: background, threshold: 40)
        let chipInk = try fractionDiffering(in: image,
                                            pointRect: CGRect(x: 140, y: pageTop + 100, width: 960, height: 32),
                                            windowSize: window, from: background, threshold: 40)
        let pixels = XCTAttachment(string: "background=\(background) titleInk=\(titleInk) bandLeak=\(bandLeak) chipInk=\(chipInk) pageTop=\(pageTop) compactInkTop=\(String(describing: compactInkTop))")
        pixels.name = "69_compact_pixels"
        pixels.lifetime = .keepAlways
        add(pixels)
        XCTAssertGreaterThanOrEqual(titleInk, 0.01, "no title in the compact slot (y 12–76 pt, centre ±300) after scrolling — the title must rise and stay (ink fraction \(titleInk))")
        XCTAssertLessThan(bandLeak, 0.01, "grid content shows through the opaque band between the compact title and the chips (fraction \(bandLeak))")
        XCTAssertGreaterThanOrEqual(chipInk, 0.01, "no chip capsules in the pinned chip band (y 100–132 pt) after scrolling (ink fraction \(chipInk))")

        // 7. Back up: Up until a chip holds focus (one grid row per press).
        var upPresses = 0
        while stateToken("chip") == "-" && upPresses < 14 {
            press(.up, times: 1, gap: 0.7)
            pause(0.3)
            upPresses += 1
        }
        XCTAssertNotEqual(stateToken("chip"), "-", "Up from the grid never reached the tab chips within 14 presses (state: \(headerState()))")

        // 8. Revealing a chip scrolls back to the top on its own (its layout frame sits at the top
        // of the content); no further Up, which could leave the page for the tab bar.
        var atTop = false
        for _ in 0..<20 {
            if stateToken("scrolled") == "0", stateToken("phase") == "0" { atTop = true; break }
            pause(0.1)
        }
        XCTAssertTrue(atTop, "focusing a chip did not bring the page back to the top (state: \(headerState()))")
        pause(0.5)
        shot(app, "69d_folder_page_back_at_top")
        if let headerReturned = namedFrame("folder_header") {
            XCTAssertEqual(headerReturned.minY, headerBefore.minY, accuracy: 2, "header top did not return after scrolling back up")
            XCTAssertEqual(headerReturned.maxY, headerBefore.maxY, accuracy: 2, "header bottom did not return after scrolling back up")
            XCTAssertEqual(headerReturned.midX, headerBefore.midX, accuracy: 2, "header drifted horizontally")
        } else {
            XCTFail("folder_header is missing after scrolling back to the top")
        }
        XCTAssertTrue(app.staticTexts[folderTitle].exists, "the title is missing after scrolling back to the top")
    }

    // MARK: - BUG-117: Up from the last season poster must reach the top block

    /// The Detail page's top block (`topBlock` in `DetailView.swift`) used to size itself to its
    /// widest child (~1100 pt: the overview `Text`'s cap and `infoSection`'s own width), while the
    /// season-poster shelf a few rows below can span the full ~1800 pt content width. A poster
    /// past ~1100 pt (Season 6/7+ on a long-running series) sat outside the top block's
    /// `.focusSection()` horizontally, so D-pad Up from those posters found no candidate above them
    /// at all.
    ///
    /// rc13: the row-walk this test used to find a 6+ season series (borrowed from test33) was
    /// unreliable — whatever the first five Home rows happen to contain on a given fixture profile
    /// may have nothing with that many seasons, which is exactly why it skipped. The Detail page's
    /// own `DeepLink` entry point (`ContentView.swift`'s `-debug.openDeepLink` DEBUG hook, the same
    /// `handleDeepLink(_:)` a real Top Shelf `nuviotv://title?…` launch uses) opens The 100
    /// (`tt2661044`) directly, which has 7 seasons — guaranteed past the old ~1100 pt band with a
    /// margin to spare, and independent of what this profile's Home rows contain.
    func test68Bug117UpFromLastSeasonPosterReachesTopBlock() throws {
        let app = launchToHome(extraArguments: [
            "-debug.openDeepLink", "nuviotv://title?id=tt2661044&type=series&name=The%20100",
            "-home_upcoming_row_enabled", "NO",
            "-debug.trailerProbe", "YES",
            "-debug.trailerForceNoTrailer", "YES",
            "-debug.detailScrollProbe", "YES"
        ], forceFreshLaunch: true)

        let anyPoster = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'season_poster_'"))
        // FEAT-35 (Cinematic hero, D9): the top block is the hero now. Its focus targets are the
        // icon-only secondaries (which keep these accessibility labels), Start Over (only with
        // saved progress), the Play/Resume/Up Next button (label prefix) and, when the synopsis is
        // truncated, the teaser button.
        let topBlockLabels = ["Mark Watched", "Watched", "Add to Library", "In Library", "Start Over"]
        let topBlockPrefixes = ["Play", "Resume", "Up Next"]
        func topBlockHasFocus() -> Bool {
            focusedNodes(app).contains { node in
                topBlockLabels.contains(node.label)
                    || topBlockPrefixes.contains(where: { node.label.hasPrefix($0) })
                    || node.identifier == "detail_synopsis_teaser"
                    || node.identifier == "detail_start_over"
            }
        }

        // The debug hook fires ~1 s after the profile gate is passed and `launchToHome` already
        // waits out Home's own catalog fan-out, but the deep-linked Detail page still has its own
        // network fetch (MetaDetailsRepository) before either an action-row button or the season
        // shelf exists — poll up to 45 s rather than assume a fixed settle.
        //
        // Root-caused (rc13, this test's own hook diagnostic session): the hook itself was NEVER
        // the bottleneck — an `os_log` trace confirmed `.task(id: entered)` fires within ~1 s of
        // `entered` going true, `DeepLink.parse` resolves the URL correctly (`title(preview:
        // name="The 100" …)`), and `handleDeepLink` assigns `deepLink` (main+entered branch)
        // immediately after. The real bottleneck was `DetailViewModel.resolveTrailerIfNeeded`
        // ignoring `-debug.trailerForceNoTrailer` (only `InlineTrailerCard.swift` honored it) —
        // this test passes that flag precisely so a trailer never engages, but Detail resolved one
        // anyway, and `scheduleAutoPlayTrailerIfNeeded()` auto-presented it full-screen ~4 s after
        // landing with no user interaction, burying the season shelf/action row under a 1-2 minute
        // video for far longer than any poll budget. Fixed at the source in DetailViewModel.swift;
        // 45 s (up from 30 s) stays as a modest safety margin for the page's own network fetch, and
        // this loop still fails fast via the single-Up-press check below if focus itself regresses.
        var detailReached = false
        for _ in 0..<90 {
            if anyPoster.firstMatch.exists || topBlockLabels.contains(where: { app.buttons[$0].exists })
                || app.descendants(matching: .any)["detail_hero"].exists {
                detailReached = true
                break
            }
            pause(0.5)
        }
        guard detailReached else {
            throw XCTSkip("the -debug.openDeepLink hook never produced a detail page for The 100 within 45 s — network or fixture issue, not the BUG-117 focus bug")
        }
        shot(app, "68a_the100_detail_via_deeplink")

        // Same settle the old row-walk used before reading the shelf: give the season-poster row
        // a moment to lay out and land focus on the selector one Up from the episode row below it.
        press(.down, times: 3, gap: 1.0)
        pause(1.5)
        guard anyPoster.count >= 6 else {
            throw XCTSkip("The 100's detail page did not show a 6+ season poster shelf (found \(anyPoster.count)) — fixture data may not match tt2661044's real season count")
        }
        if !moveFocus(.up, until: anyPoster.firstMatch, max: 3) { _ = moveFocus(.down, until: anyPoster.firstMatch, max: 3) }
        pause(1)
        let posterCount = anyPoster.count
        let lastPoster = anyPoster.element(boundBy: posterCount - 1)
        guard moveFocus(.right, until: lastPoster, max: posterCount + 2) else {
            throw XCTSkip("could not walk focus to the last season poster in the shelf")
        }
        shot(app, "68b_last_season_poster_focused")

        // A single Up press, then poll briefly (not a repeated-press moveFocus walk) — pre-fix,
        // the focus engine found no candidate at all and Up was a no-op, so retrying the press
        // would not distinguish "fixed" from "broken, but eventually landed somewhere else".
        remote.press(.up)
        var landedInTopBlock = false
        for _ in 0..<4 {
            pause(0.25)
            if topBlockHasFocus() {
                landedInTopBlock = true
                break
            }
        }
        shot(app, "68c_after_up_from_last_poster")
        XCTAssertTrue(landedInTopBlock, "Up from the last season poster should reach the top block (the Cinematic hero: Play/Resume, Start Over, Mark Watched, Add to Library or the synopsis teaser) within 1 s, not stay on the shelf or go nowhere")

        // FEAT-35: landing in the hero from any row restores the page top (DetailRowAnchor
        // `heroReturn`): the scroll dim returns to 0, or the probe notes the hero-return pass.
        if landedInTopBlock {
            var heroRestored = false
            var lastProbe = ""
            for _ in 0..<8 {
                pause(0.25)
                let probe = app.staticTexts["debug_ux6"]
                lastProbe = probe.exists ? probe.label : ""
                if lastProbe.contains("dark=0 ") || lastProbe.contains("hero-return") { heroRestored = true; break }
            }
            XCTAssertTrue(heroRestored, "Up into the hero must restore the top (debug_ux6 dark=0 or anchor=hero-return within 2 s), got: \(lastProbe)")
        }
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - BUG-118 → FEAT-54: the row edge fade setting

    /// rc13 (W2-A) began this as an evidence spike for the BUG-118 Developer A/B; the screenshots
    /// showed the three SYSTEM styles render byte-identical on the simulator. beta.19-rc1 verdict
    /// (F, FEAT-54): the A/B is now the Appearance setting `row_edge_fade` (soft / system / off,
    /// Off by default since the 2026-10-04 F.5 gate), and Soft is an eased mask that ramps over 250 pt from the bezel inward
    /// (`EdgeFadeCurve`, `RowEdgeFade.rampLength`). Per leg (`-row_edge_fade <leg>`) this checks
    /// that the setting reaches the row's own `@AppStorage` (the hidden `row_edge_fade_probe`
    /// reads `mode=<leg>`), then compares Soft against Off pixel by pixel on the SAME row in the
    /// SAME state:
    ///
    /// - at rest, trailing edge: 310 pt from the bezel Soft equals Off; 180 pt from it Soft
    ///   differs (alpha ≈ 0.86); the 4 pt column is reported only (the Home hero's art can sit
    ///   behind the row at the right edge, so "≈ background" has no fixed colour there);
    /// - after 12 Rights, leading edge: the card artwork within 24 pt of the bezel is (almost)
    ///   fully faded (its fade alpha, estimated from the artwork's own pixels, ≤ 0.35); 140 pt in is
    ///   partly faded (alpha ≈ 0.61, darker than Off); 280 pt in equals Off;
    /// - both states: the row band from 260 pt to 1660 pt equals Off, and (when this runtime
    ///   reports focus) the focused card's crop equals Off apart from its outer 20 pt.
    ///
    /// Same state (Gate 2 fix): a first run compared the Soft leg focused on card 0 against an Off
    /// leg whose two Downs had landed mid-row on another card, with another hero. Nothing persists
    /// focus or row offsets between launches; the landing card depends on the x the focus engine
    /// carries down from the row above, and on which rows have loaded by the time of each press.
    /// So every leg now presses Left to card 0 of whatever row it reached, and the legs after the
    /// first walk Down/Up until card 0 is the SAME title the first leg found (`debug_hero` `fitem=`),
    /// then press Right exactly 12 times from there. The focused title is recorded for both phases
    /// of every leg, and a leg in a different state fails loudly instead of comparing different
    /// posters. Comparisons stay inside the compared row's own band (its probe top to the next
    /// row's), so neither the hero nor the neighbouring rows enter them.
    func test70RowEdgeFadeSpike() throws {
        defer {
            let restored = launchToHome(forceFreshLaunch: true)
            XCTAssertTrue(restored.state == .runningForeground)
        }

        struct LegCapture {
            let rest: UIImage
            let scrolled: UIImage
            let probeTops: [CGFloat]
            let window: CGSize
            let restItem: String
            let scrolledItem: String
            /// The focused card's frame after the 12 Rights, when this runtime reports focus.
            let scrolledFocusFrame: CGRect?
            /// Gate 2 rerun: the cards' artwork boxes (`poster_artwork` / `landscape_card` under
            /// `-debug.cardGeometryProbe YES`) and the focused card, in each state.
            let restArt: [CGRect]
            let restFocusFrame: CGRect?
            let scrolledArt: [CGRect]
        }
        var captures: [String: LegCapture] = [:]
        /// Card 0 of the compared row, fixed by the first leg.
        var targetFirstItem: String?

        // Gate 3 (main session): the FIRST launch after a cold start rests the pinned rows ~14 pt
        // lower than every later launch, whatever the fade (Off-first then Soft-second rest shots
        // are pixel-identical, shift 0). A throwaway "off" leg absorbs that; its capture is
        // overwritten by the measured "off" leg at the end, and it still fixes the target row.
        for leg in ["off", "soft", "system", "off"] {
            let app = launchToHome(
                extraArguments: ["-row_edge_fade", leg,
                                 "-home_upcoming_row_enabled", "NO",
                                 "-inline_trailers_enabled", "NO",
                                 "-hero_trailer_autoplay", "NO",
                                 // Publishes every card's artwork box (DEBUG, launch-latched; no
                                 // visual change): the comparisons only read pixels inside them.
                                 "-debug.cardGeometryProbe", "YES"],
                forceFreshLaunch: true
            )
            openTab(app, named: "Home")
            pause(2) // the rows' catalogs settle before any walk

            func focusedItem() -> String {
                let probe = app.staticTexts["debug_hero"]
                return probe.exists ? (probeField(probe.label, "fitem") ?? "-") : "-"
            }
            /// Card 0 of the focused row: the row is at offset 0 again and the first card holds focus.
            func toCardZero() {
                press(.left, times: 15, gap: 0.3)
                pause(1)
            }

            // Row 2 (one Down from the hero) — the "skip the hero row" convention other legs use so
            // the hero's own focus/reveal behavior never confuses what is being screenshotted.
            press(.down, times: 2, gap: 0.6)
            pause(1)
            toCardZero()

            if let target = targetFirstItem {
                // Rows load asynchronously, so two Downs can land on a different row than in the
                // first leg. Walk Down (Down from card 0 lands on the next row's card 0), then Up,
                // until card 0 is the first leg's title. Stop going Up when focus leaves the rows
                // (`fitem=-`): Left in the hero would page its carousel.
                var found = focusedItem() == target
                if !found {
                    for _ in 0..<6 where !found {
                        press(.down, times: 1, gap: 0.8)
                        toCardZero()
                        found = focusedItem() == target
                    }
                }
                if !found {
                    for _ in 0..<12 where !found {
                        press(.up, times: 1, gap: 0.8)
                        if focusedItem() == "-" { break }
                        toCardZero()
                        found = focusedItem() == target
                    }
                }
                guard found else {
                    shot(app, "bug118-\(leg)-lost")
                    XCTFail("[\(leg)] could not reach the compared row's card 0 (\(target)); focus is on \(focusedItem())")
                    return
                }
            } else {
                let first = focusedItem()
                guard first != "-", !first.hasPrefix("nuvio-folder://") else {
                    throw XCTSkip("two Downs from the hero did not land on a catalog row (fitem=\(first)); cannot pick a row to compare")
                }
                targetFirstItem = first
            }
            pause(2) // the hero follows the focused title; let its art and text land

            // `.firstMatch` for the label (every row mounts its own copy of this identifier, and
            // reading `.label` off an ambiguous query fails the snapshot resolution outright).
            let probes = app.staticTexts.matching(identifier: "row_edge_fade_probe")
            let probe = probes.firstMatch
            XCTAssertTrue(probe.waitForExistence(timeout: 10), "[\(leg)] row_edge_fade_probe missing — RowEdgeEffectStyleModifier did not mount on this row")
            XCTAssertEqual(Self.probeToken(probe.label, key: "mode"), leg, "[\(leg)] -row_edge_fade \(leg) did not reach the row's @AppStorage (\(probe.label))")
            XCTAssertGreaterThan(Self.probeValue(probe.label, key: "ramp") ?? 0, 0, "[\(leg)] probe carries no ramp length (\(probe.label))")
            let restItem = focusedItem()
            let rest = XCUIScreen.main.screenshot().image
            shot(app, "bug118-\(leg)-0")
            let restArt = artworkFrames(app)
            let restFocusFrame = focusedCardFrame(app)

            press(.right, times: 12, gap: 0.4)
            pause(2.5)
            let scrolledItem = focusedItem()
            let scrolled = XCUIScreen.main.screenshot().image
            shot(app, "bug118-\(leg)-12")
            let scrolledArt = artworkFrames(app)

            let probeTops = probes.allElementsBoundByIndex.map { $0.frame.minY }
            captures[leg] = LegCapture(rest: rest, scrolled: scrolled, probeTops: probeTops,
                                       window: app.windows.firstMatch.frame.size,
                                       restItem: restItem, scrolledItem: scrolledItem,
                                       scrolledFocusFrame: focusedCardFrame(app),
                                       restArt: restArt, restFocusFrame: restFocusFrame,
                                       scrolledArt: scrolledArt)
        }

        guard let soft = captures["soft"], let off = captures["off"] else {
            XCTFail("a leg did not capture")
            return
        }
        let window = soft.window
        let states = XCTAttachment(string: captures.keys.sorted().map { leg in
            "\(leg): rest=\(captures[leg]!.restItem) scrolled=\(captures[leg]!.scrolledItem) focusFrame=\(String(describing: captures[leg]!.scrolledFocusFrame))"
        }.joined(separator: "\n"))
        states.name = "bug118-leg-states"
        states.lifetime = .keepAlways
        add(states)
        // The legs must be in the same state, or the pixels compare different posters.
        guard soft.restItem == off.restItem, soft.scrolledItem == off.scrolledItem else {
            XCTFail("Soft and Off did not reach the same state (rest \(soft.restItem) vs \(off.restItem), scrolled \(soft.scrolledItem) vs \(off.scrolledItem)); pixel comparison skipped")
            return
        }

        /// The band of the row whose probe sits at `top`: from just under its probe to just above
        /// the next row's probe (at most 388 pt), so neither the hero above nor the next row enter.
        func bandRect(top: CGFloat, x: CGFloat, width: CGFloat, probeTops: [CGFloat]) -> CGRect {
            let next = probeTops.filter { $0 > top + 50 }.min()
            let bottom = min(top + 400, (next ?? .greatestFiniteMagnitude) - 4)
            return CGRect(x: x, y: top + 12, width: width, height: max(8, bottom - (top + 12)))
        }

        // Which row was compared. Preferred: the row holding the focused card (its probe is the
        // lowest one at or above the card's top). Fallback when this runtime reports no focus: the
        // usable band that changed most between rest and 12 Rights, measured on its LEFT part only
        // (x 140–600), where the Nuvio-style hero art never sits.
        var chosenTop: CGFloat?
        var method = "focus"
        if let card = soft.scrolledFocusFrame {
            chosenTop = soft.probeTops.filter { $0 <= card.minY + 4 && $0 >= card.minY - 200 }.max()
        }
        if chosenTop == nil {
            method = "change"
            var bestChange = 0.0
            for candidate in soft.probeTops where candidate >= 160 && candidate <= window.height - 300 {
                let band = bandRect(top: candidate, x: 140, width: 460, probeTops: soft.probeTops)
                let change = try meanAbsDiff(soft.rest, soft.scrolled, pointRect: band, windowSize: window)
                if change > bestChange { bestChange = change; chosenTop = candidate }
            }
            if bestChange <= 1.0 / 255 { chosenTop = nil }
        }
        let rowChoice = XCTAttachment(string: "method=\(method) soft probe tops=\(soft.probeTops) off probe tops=\(off.probeTops) chosen=\(String(describing: chosenTop))")
        rowChoice.name = "bug118-row-choice"
        rowChoice.lifetime = .keepAlways
        add(rowChoice)
        guard let top = chosenTop else {
            throw XCTSkip("could not tell which row was scrolled; cannot compare legs")
        }
        try XCTSkipUnless(off.probeTops.contains { abs($0 - top) <= 2 },
                          "Off has no row at the Soft row's height (\(top)); the legs laid out differently and cannot be compared pixel by pixel")

        let rowBand = bandRect(top: top, x: 0, width: window.width, probeTops: soft.probeTops)
        /// A 40 pt strip of the row band centred on `x`: wider than the 28 pt gap between cards, so
        /// it always overlaps some artwork.
        func strip(_ x: CGFloat) -> CGRect {
            CGRect(x: x - 20, y: rowBand.minY, width: 40, height: rowBand.height)
        }
        /// Brightest channel along one column of the row band (the bezel columns).
        func bandColumnMax(_ image: UIImage, x: CGFloat) throws -> Int {
            var peak = 0
            var y = rowBand.minY
            while y < rowBand.maxY {
                let rgb = try pixelRGB(in: image, at: CGPoint(x: x, y: y), windowSize: window)
                peak = max(peak, rgb.max() ?? 0)
                y += 8
            }
            return peak
        }

        let tolerance = 3.0 / 255
        let w = window.width
        let screen = CGRect(origin: .zero, size: window)

        // Gate 2 rerun: the first comparison over whole bands failed at REST (middle 0.094, d310
        // 0.025) while the two rest shots looked identical: the pinned hero's backdrop shows
        // faintly behind and between the cards, and its state differs in time between launches.
        // So every equality / difference check below reads only pixels INSIDE the compared row's
        // card artwork (its `poster_artwork` boxes), inset 4 pt for the ring band and 24 pt on the
        // focused card for its lift and ring. A fade that dims the middle of the row still changes
        // those pixels, so the checks can still fail.
        func rowArt(_ frames: [CGRect], focus: CGRect?) -> [CGRect] {
            frames
                .filter { $0.midY >= rowBand.minY && $0.midY <= rowBand.maxY }
                .map { frame -> CGRect in
                    let focused = focus.map { $0.contains(CGPoint(x: frame.midX, y: frame.midY)) } ?? false
                    return frame.insetBy(dx: focused ? 24 : 4, dy: focused ? 24 : 4)
                }
                .map { $0.intersection(screen) }
                .filter { !$0.isNull && $0.width >= 2 && $0.height >= 2 }
        }
        let restArt = rowArt(soft.restArt, focus: soft.restFocusFrame)
        let scrolledArt = rowArt(soft.scrolledArt, focus: soft.scrolledFocusFrame)
        guard !restArt.isEmpty, !scrolledArt.isEmpty else {
            throw XCTSkip("no card artwork boxes in the compared row (rest \(restArt.count), scrolled \(scrolledArt.count)) — `-debug.cardGeometryProbe YES` did not arm (Release build?)")
        }
        /// Mean absolute difference (0…1 per channel) over the artwork pixels inside `region`,
        /// weighted by area; nil when no artwork falls inside it.
        func artDiff(_ a: UIImage, _ b: UIImage, region: CGRect, art: [CGRect]) throws -> Double? {
            var sum = 0.0
            var area = 0.0
            for box in art {
                let r = box.intersection(region)
                guard !r.isNull, r.width >= 2, r.height >= 2 else { continue }
                let weight = Double(r.width * r.height)
                sum += try meanAbsDiff(a, b, pointRect: r, windowSize: window, downsample: 2) * weight
                area += weight
            }
            return area > 0 ? sum / area : nil
        }
        /// Mean luma (0…1) over the artwork pixels inside `region`; nil when there are none.
        func artLuma(_ image: UIImage, region: CGRect, art: [CGRect]) throws -> Double? {
            var sum = 0.0
            var count = 0
            for box in art {
                let r = box.intersection(region)
                guard !r.isNull, r.width >= 2, r.height >= 2 else { continue }
                let px = try rgbaPixels(image, pointRect: r, windowSize: window, downsample: 2)
                var i = 0
                while i + 2 < px.count {
                    sum += (0.2126 * Double(px[i]) + 0.7152 * Double(px[i + 1]) + 0.0722 * Double(px[i + 2])) / 255
                    count += 1
                    i += 4
                }
            }
            return count > 0 ? sum / Double(count) : nil
        }
        /// The artwork-only diff of the strip centred on `x` (40 pt, widened to 80 pt when a card
        /// gap swallows the narrow one).
        func stripArtDiff(_ a: UIImage, _ b: UIImage, x: CGFloat, art: [CGRect]) throws -> Double? {
            if let d = try artDiff(a, b, region: strip(x), art: art) { return d }
            return try artDiff(a, b, region: CGRect(x: x - 40, y: rowBand.minY, width: 80, height: rowBand.height), art: art)
        }

        // At rest, trailing edge (d = distance from the right bezel).
        let restD310 = try stripArtDiff(soft.rest, off.rest, x: w - 310, art: restArt)
        let restD180 = try stripArtDiff(soft.rest, off.rest, x: w - 180, art: restArt)
        let restD4Soft = try bandColumnMax(soft.rest, x: w - 4)
        let restD4Off = try bandColumnMax(off.rest, x: w - 4)
        // After 12 Rights, leading edge.
        // harness-w4 (2026-10-23): the bezel check reads the CARD ARTWORK, not the row band's x = 4
        // column. That column is mostly the Home backdrop behind the row band (first full run: the
        // blue foliage of the hero art, max channel 62 > 28, while the card itself faded). Inside an
        // artwork box, Soft = a·Art + (1 − a)·B, where Art is the card's picture (Off's pixel there)
        // and B whatever the faded card reveals (the backdrop: another picture, unrelated to this
        // card). So the per-pixel regression slope of Soft's luma on Off's, cov(Soft, Off) / var(Off),
        // estimates the fade alpha `a` without knowing B. The fade reaches the bezel when the
        // artwork within 24 pt of it reads a ≤ 0.35 (the ramp's eased alpha there is ≈ 0); the same
        // estimate at d140 / d280 is reported as a calibration (≈ 0.6 / ≈ 1).
        /// Fade alpha over the artwork inside `region` (slope of Soft luma on Off luma, per pixel),
        /// with the pixel count and Off's luma variance; nil when no artwork falls inside `region`
        /// or Off's art there is too flat to regress on.
        func fadeAlpha(region: CGRect, art: [CGRect]) throws -> (alpha: Double, pixels: Int, varOff: Double)? {
            var softLuma: [Double] = []
            var offLuma: [Double] = []
            for box in art {
                let r = box.intersection(region)
                guard !r.isNull, r.width >= 2, r.height >= 2 else { continue }
                let a = try rgbaPixels(soft.scrolled, pointRect: r, windowSize: window)
                let b = try rgbaPixels(off.scrolled, pointRect: r, windowSize: window)
                guard a.count == b.count else { continue }
                var i = 0
                while i + 2 < a.count {
                    softLuma.append((0.2126 * Double(a[i]) + 0.7152 * Double(a[i + 1]) + 0.0722 * Double(a[i + 2])) / 255)
                    offLuma.append((0.2126 * Double(b[i]) + 0.7152 * Double(b[i + 1]) + 0.0722 * Double(b[i + 2])) / 255)
                    i += 4
                }
            }
            guard offLuma.count >= 50 else { return nil }
            let n = Double(offLuma.count)
            let meanSoft = softLuma.reduce(0, +) / n, meanOff = offLuma.reduce(0, +) / n
            var cov = 0.0, varOff = 0.0
            for (x, y) in zip(offLuma, softLuma) {
                cov += (x - meanOff) * (y - meanSoft)
                varOff += (x - meanOff) * (x - meanOff)
            }
            varOff /= n
            guard varOff > 1e-3 else { return nil }
            return (cov / n / varOff, offLuma.count, varOff)
        }
        let bezelRegion = CGRect(x: 0, y: rowBand.minY, width: 24, height: rowBand.height)
        let bezelArtGap = scrolledArt.map(\.minX).min() ?? .greatestFiniteMagnitude
        let scrolledD4Alpha = try fadeAlpha(region: bezelRegion, art: scrolledArt)
        let scrolledD140Alpha = try fadeAlpha(region: strip(140), art: scrolledArt)
        let scrolledD280Alpha = try fadeAlpha(region: strip(280), art: scrolledArt)
        let scrolledD4Soft = try bandColumnMax(soft.scrolled, x: 4)
        let scrolledD140 = try stripArtDiff(soft.scrolled, off.scrolled, x: 140, art: scrolledArt)
        let scrolledD140SoftLuma = try artLuma(soft.scrolled, region: strip(140), art: scrolledArt)
        let scrolledD140OffLuma = try artLuma(off.scrolled, region: strip(140), art: scrolledArt)
        let scrolledD280 = try stripArtDiff(soft.scrolled, off.scrolled, x: 280, art: scrolledArt)
        // The middle of the row (d ≥ 260 from both bezels) in both states.
        let middle = CGRect(x: 260, y: rowBand.minY, width: w - 520, height: rowBand.height)
        let restMiddle = try artDiff(soft.rest, off.rest, region: middle, art: restArt)
        let scrolledMiddle = try artDiff(soft.scrolled, off.scrolled, region: middle, art: scrolledArt)
        // The focused card apart from its outer 20 pt, when the runtime reports focus.
        var focusedCard: Double?
        if let card = soft.scrolledFocusFrame {
            let inner = card.insetBy(dx: 20, dy: 20).intersection(screen)
            if !inner.isNull, inner.width > 20, inner.height > 20 {
                focusedCard = try meanAbsDiff(soft.scrolled, off.scrolled, pointRect: inner, windowSize: window, downsample: 2)
            }
        }

        func fmt(_ value: Double?) -> String { value.map { String(format: "%.5f", $0) } ?? "nil" }
        let report = XCTAttachment(string: """
            row top=\(top) band=\(rowBand) method=\(method) art boxes rest=\(restArt.count) scrolled=\(scrolledArt.count)
            rest trailing: d310 diff=\(fmt(restD310)) d180 diff=\(fmt(restD180)) d4 max soft=\(restD4Soft) off=\(restD4Off)
            scrolled leading: d4 band max soft=\(scrolledD4Soft) (backdrop, reported only) bezel art alpha=\(fmt(scrolledD4Alpha?.alpha)) px=\(scrolledD4Alpha?.pixels ?? 0) varOff=\(fmt(scrolledD4Alpha?.varOff)) nearest art minX=\(bezelArtGap) | alpha d140=\(fmt(scrolledD140Alpha?.alpha)) d280=\(fmt(scrolledD280Alpha?.alpha))
            scrolled leading: d140 diff=\(fmt(scrolledD140)) luma soft=\(fmt(scrolledD140SoftLuma)) off=\(fmt(scrolledD140OffLuma)) d280 diff=\(fmt(scrolledD280))
            middle diff rest=\(fmt(restMiddle)) scrolled=\(fmt(scrolledMiddle)) focusedCard=\(fmt(focusedCard))
            """)
        report.name = "bug118-soft-vs-off"
        report.lifetime = .keepAlways
        add(report)

        /// A check whose region held no card artwork cannot judge anything: fail loudly rather than
        /// pass vacuously.
        func value(_ v: Double?, _ what: String) -> Double? {
            if v == nil { XCTFail("[soft] no card artwork under \(what); the check could not run") }
            return v
        }
        if let v = value(restD310, "d310 at rest") {
            XCTAssertLessThanOrEqual(v, tolerance, "[soft] 310 pt from the trailing bezel must equal Off (the ramp ends at 250); diff \(v)")
        }
        if let v = value(restD180, "d180 at rest") {
            XCTAssertGreaterThan(v, 2.0 / 255, "[soft] 180 pt from the trailing bezel must be faded (alpha ≈ 0.86), so differ from Off; diff \(v)")
        }
        // The bezel: judged on the card artwork there (see `fadeAlpha`). With no artwork within 24 pt
        // of the bezel (a card gap), or a flat poster there, the check cannot run: it is skipped at
        // the END of the leg (every other check still runs), never passed.
        var bezelSkip: String?
        if let bezel = scrolledD4Alpha {
            XCTAssertLessThanOrEqual(bezel.alpha, 0.35, "[soft] the card artwork within 24 pt of the leading bezel is still drawn after scrolling (fade alpha ≈ \(bezel.alpha) over \(bezel.pixels) px); the fade does not reach the bezel")
        } else {
            bezelSkip = "no card artwork with structure within 24 pt of the leading bezel after 12 Rights (nearest artwork minX \(bezelArtGap)) — the bezel fade could not be judged; every other check ran"
        }
        if let v = value(scrolledD140, "d140 after scrolling") {
            XCTAssertGreaterThan(v, 2.0 / 255, "[soft] 140 pt from the leading bezel must be partly faded (alpha ≈ 0.61), so differ from Off; diff \(v)")
        }
        if let softLuma = value(scrolledD140SoftLuma, "d140 luma (soft)"), let offLuma = value(scrolledD140OffLuma, "d140 luma (off)") {
            XCTAssertLessThan(softLuma, offLuma, "[soft] 140 pt from the leading bezel must be darker than Off (luma \(softLuma) vs \(offLuma))")
        }
        if let v = value(scrolledD280, "d280 after scrolling") {
            XCTAssertLessThanOrEqual(v, tolerance, "[soft] 280 pt from the leading bezel must equal Off; diff \(v)")
        }
        if let v = value(restMiddle, "the middle of the row at rest") {
            XCTAssertLessThan(v, tolerance, "[soft] the cards between 260 pt from each bezel must equal Off at rest; diff \(v)")
        }
        if let v = value(scrolledMiddle, "the middle of the row after scrolling") {
            XCTAssertLessThan(v, tolerance, "[soft] the cards between 260 pt from each bezel must equal Off after scrolling; diff \(v)")
        }
        if let focusedCard {
            XCTAssertLessThan(focusedCard, tolerance, "[soft] the focused card (apart from its outer 20 pt) must equal Off; diff \(focusedCard)")
        }
        if let bezelSkip { throw XCTSkip(bezelSkip) }
    }

    /// beta.19-rc1 verdict (F, Gate 2 rerun): every card artwork box on screen, published by
    /// `DebugAXIdentifier` under `-debug.cardGeometryProbe YES` (`poster_artwork` is the inset
    /// picture of a portrait card, `landscape_card` the box of a 16:9 one). Empty when the probe
    /// is not armed.
    private func artworkFrames(_ app: XCUIApplication) -> [CGRect] {
        guard let root = try? app.snapshot() else { return [] }
        var out: [CGRect] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.identifier == "poster_artwork" || node.identifier == "landscape_card" {
                out.append(node.frame)
            }
            node.children.forEach(walk)
        }
        walk(root)
        return out
    }

    /// beta.19-rc1 verdict (F): the frame of the focused CARD (a focused element sized like a
    /// poster or landscape card), or nil when this runtime does not report focus — the tvOS 27.0
    /// simulator runtime never sets `hasFocus`, so callers need a fallback.
    private func focusedCardFrame(_ app: XCUIApplication) -> CGRect? {
        guard let root = try? app.snapshot() else { return nil }
        var found: CGRect?
        func walk(_ node: XCUIElementSnapshot) {
            guard found == nil else { return }
            let f = node.frame
            if node.hasFocus, f.width >= 150, f.width <= 760, f.height >= 150, f.height <= 760 {
                found = f
                return
            }
            node.children.forEach(walk)
        }
        walk(root)
        return found
    }

    /// RGB (0-255) of one point (window point space) in a full-screen screenshot.
    private func pixelRGB(in image: UIImage, at point: CGPoint, windowSize: CGSize) throws -> [Int] {
        guard let cg = image.cgImage, windowSize.width > 0 else {
            throw XCTSkip("screenshot has no CGImage / zero window size")
        }
        let scale = CGFloat(cg.width) / windowSize.width
        let rect = CGRect(x: point.x * scale, y: point.y * scale, width: 1, height: 1)
        guard let px = cg.cropping(to: rect.integral) else { throw XCTSkip("pixel \(point) off-screen") }
        var buf = [UInt8](repeating: 0, count: 4)
        guard let ctx = CGContext(data: &buf, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { throw XCTSkip("could not build a bitmap context") }
        ctx.draw(px, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        return [Int(buf[0]), Int(buf[1]), Int(buf[2])]
    }

    /// beta.19-rc1 verdict (F/C): RGBA bytes of one window-point rect of a full-screen screenshot,
    /// drawn at 1/`downsample` of its pixel size (CoreGraphics averages while it scales).
    private func rgbaPixels(_ image: UIImage, pointRect: CGRect, windowSize: CGSize,
                            downsample: Int = 1) throws -> [UInt8] {
        guard let cg = image.cgImage, windowSize.width > 0 else {
            throw XCTSkip("screenshot has no CGImage / zero window size")
        }
        let scale = CGFloat(cg.width) / windowSize.width
        let px = CGRect(
            x: pointRect.minX * scale, y: pointRect.minY * scale,
            width: pointRect.width * scale, height: pointRect.height * scale
        ).integral.intersection(CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
        guard !px.isEmpty, let cropped = cg.cropping(to: px) else {
            throw XCTSkip("rect \(pointRect) is off-screen")
        }
        let factor = max(1, downsample)
        let w = max(1, cropped.width / factor)
        let h = max(1, cropped.height / factor)
        var buffer = [UInt8](repeating: 0, count: w * h * 4)
        let drawn: Bool = buffer.withUnsafeMutableBytes { raw in
            guard let ctx = CGContext(
                data: raw.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ) else { return false }
            ctx.interpolationQuality = .medium
            ctx.draw(cropped, in: CGRect(x: 0, y: 0, width: w, height: h))
            return true
        }
        guard drawn else { throw XCTSkip("could not build a bitmap context") }
        return buffer
    }

    /// beta.19-rc1 verdict (F): mean absolute per-channel difference (0…1) between two full-screen
    /// screenshots over one window-point rect. Large rects are compared at 1/4 size by default.
    private func meanAbsDiff(_ a: UIImage, _ b: UIImage, pointRect: CGRect, windowSize: CGSize,
                             downsample: Int = 4) throws -> Double {
        let pa = try rgbaPixels(a, pointRect: pointRect, windowSize: windowSize, downsample: downsample)
        let pb = try rgbaPixels(b, pointRect: pointRect, windowSize: windowSize, downsample: downsample)
        guard pa.count == pb.count, !pa.isEmpty else {
            throw XCTSkip("the two screenshots crop to different sizes; cannot compare")
        }
        var sum = 0
        var channels = 0
        var i = 0
        while i + 2 < pa.count {
            sum += abs(Int(pa[i]) - Int(pb[i])) + abs(Int(pa[i + 1]) - Int(pb[i + 1])) + abs(Int(pa[i + 2]) - Int(pb[i + 2]))
            channels += 3
            i += 4
        }
        return channels == 0 ? 0 : Double(sum) / Double(channels) / 255
    }

    /// beta.19-rc1 verdict (C): the fraction of pixels in one window-point rect whose largest
    /// channel difference from `reference` (RGB 0-255) is above `threshold`.
    private func fractionDiffering(in image: UIImage, pointRect: CGRect, windowSize: CGSize,
                                   from reference: [Int], threshold: Int) throws -> Double {
        guard reference.count >= 3 else { throw XCTSkip("reference colour needs three channels") }
        let px = try rgbaPixels(image, pointRect: pointRect, windowSize: windowSize)
        var hits = 0
        var total = 0
        var i = 0
        while i + 2 < px.count {
            let d = max(abs(Int(px[i]) - reference[0]), abs(Int(px[i + 1]) - reference[1]), abs(Int(px[i + 2]) - reference[2]))
            if d > threshold { hits += 1 }
            total += 1
            i += 4
        }
        return total == 0 ? 0 : Double(hits) / Double(total)
    }

    // MARK: - Orivio batch (2026-10-01): hold menus, first-play auto mode, external-player return

    /// Any element whose accessibility label contains `text` — a tvOS context menu's rows are not
    /// reliably `buttons`, so look across the whole tree.
    private func anyElement(containing text: String, in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS[c] %@", text))
            .firstMatch
    }

    /// True when any element's label contains one of `fragments` (one tree walk for several wordings).
    private func anyLabelExists(_ fragments: [String], in app: XCUIApplication) -> Bool {
        let predicates = fragments.map { NSPredicate(format: "label CONTAINS[c] %@", $0) }
        return app.descendants(matching: .any)
            .matching(NSCompoundPredicate(orPredicateWithSubpredicates: predicates))
            .firstMatch.exists
    }

    /// The full-screen "Finding the best source…" / "Trying another source (n of m)…" cover that
    /// `FirstPlayAutoPlayOverlay` draws over the stream picker while auto mode works.
    private func autoPlayOverlayVisible(_ app: XCUIApplication) -> Bool {
        anyLabelExists(["the best source", "Trying another source"], in: app)
    }

    /// The stream picker's own list: an add-on group header ("<add-on> 12 streams"), the
    /// "Finding streams…" loading line, or the empty state's "Play test stream" row. None of these
    /// exist on Detail, Home or in a player.
    private func streamPickerListVisible(_ app: XCUIApplication) -> Bool {
        let list = NSPredicate(
            format: "label MATCHES '.*[0-9]+ streams?.*' OR label CONTAINS[c] 'Finding streams' OR label CONTAINS[c] 'Play test stream'")
        return app.descendants(matching: .any).matching(list).firstMatch.exists
    }

    /// Deep-links into The 100's Detail page with Auto-Play Best Source on for this launch only
    /// (harness-w4: `-debug.streamAutoPlayModeOverride FIRST_STREAM`, the DEBUG seam the shared
    /// `PlayerSettingsRepository` reads before the persisted `stream_auto_play_mode`; it is held in
    /// memory, never written and never in the sync export), waits for the action row,
    /// and leaves focus on Play. Detail's initial focus is not deterministic on this runtime and
    /// `hasFocus` never reports, so walk Left three times: Play is the leftmost action button.
    /// An earlier probe run can leave the fixture's The 100 marked Watched; restore it first.
    private func launchTheHundredOnPlay(shotPrefix: String) throws -> XCUIApplication {
        let app = launchToHome(extraArguments: [
            "-debug.openDeepLink", "nuviotv://title?id=tt2661044&type=series&name=The%20100",
            "-debug.streamAutoPlayModeOverride", "FIRST_STREAM",
            "-home_upcoming_row_enabled", "NO",
            "-debug.trailerProbe", "YES",
            "-debug.trailerForceNoTrailer", "YES"
        ], forceFreshLaunch: true)
        let actionRowLabels = ["Mark Watched", "Watched", "Add to Library", "In Library"]
        var detailReached = false
        for _ in 0..<90 {
            if actionRowLabels.contains(where: { app.buttons[$0].exists }) { detailReached = true; break }
            pause(0.5)
        }
        guard detailReached else {
            throw XCTSkip("the deep-linked Detail page never appeared within 45 s — fixture/network, not the feature")
        }
        pause(2)
        press(.left, times: 3, gap: 0.8)
        pause(1)
        let playButton = app.buttons.matching(NSPredicate(
            format: "label BEGINSWITH 'Play' OR label BEGINSWITH 'Resume' OR label BEGINSWITH 'Up Next'")).firstMatch
        if playButton.exists, app.buttons["Watched"].exists {
            shot(app, "\(shotPrefix)_fixture_marked_watched")
            // FEAT-35 (Cinematic, D9): the row is Play/Resume, Start Over (only with saved
            // progress), Watch Trailer (absent here: trailers are forced off), then Watched. The
            // secondaries are icon-only but keep their accessibility labels.
            press(.right, times: app.buttons["Start Over"].exists ? 2 : 1, gap: 1.0)
            guard app.buttons["Watched"].hasFocus else {
                throw XCTSkip("focus not on Watched after the Right walk — not un-marking blind (the Select would hit another action)")
            }
            remote.press(.select)
            _ = app.buttons["Mark Watched"].waitForExistence(timeout: 5)
            // Back to Play/Resume: Left ×3 reaches the leftmost button from any secondary.
            press(.left, times: 3, gap: 0.8)
            guard playButton.exists, playButton.hasFocus else {
                throw XCTSkip("focus did not return to Play/Resume after un-marking Watched")
            }
        }
        shot(app, "\(shotPrefix)_detail_on_play")
        return app
    }

    /// Hold menu on posters: a 2 s Select on a catalog poster opens the hold menu with the Library + Watched
    /// actions. A Continue Watching card also ships a hold menu (its own list, "Remove from
    /// Continue Watching" among them), so stepping Down from the top keeps going past one until a
    /// catalog poster answers (max 6 steps); a CW-only result still counts. Focus cannot be read on
    /// this runtime, so the screenshots are the record of which row each press landed on. The Detail
    /// page's own "Add to Library" button exists too, hence the "Mark as …" pairing: only the hold
    /// menu says "Mark as Watched/Unwatched" (Detail says "Mark Watched").
    func test71HoldMenuOnCatalogPoster() throws {
        let app = launchToHome(extraArguments: [
            "-home_upcoming_row_enabled", "NO",
            "-debug.trailerForceNoTrailer", "YES"
        ], forceFreshLaunch: true)
        pause(3)
        var catalogLabel = ""
        var sawContinueWatchingMenu = false
        for step in 0..<6 {
            if step > 0 { press(.down); pause(1.2) }
            shot(app, "71_step\(step)_before_hold")
            // ui-legs: hold only on a focused Home card, read here; a step whose focus is on the
            // hero CTA, a tab or nothing readable passes with no press.
            guard let card = focusedHomeCardLabel(app) else {
                NSLog("[HoldMenu] step \(step): focus not on a Home card (\(focusedLabelList(app))) — no hold")
                continue
            }
            NSLog("[HoldMenu] step \(step): hold on '\(card)'")
            remote.press(.select, forDuration: 2.0)
            pause(1.5)
            shot(app, "71_step\(step)_after_hold")
            let hasWatchedRow = anyElement(containing: "Mark as ", in: app).waitForExistence(timeout: 3)
            if hasWatchedRow {
                if anyElement(containing: "Remove from Library", in: app).exists {
                    catalogLabel = "Remove from Library"
                } else if anyElement(containing: "Add to Library", in: app).exists {
                    catalogLabel = "Add to Library"
                }
            }
            if !catalogLabel.isEmpty {
                // Menu closes the hold menu and nothing else.
                remote.press(.menu)
                pause(1)
                shot(app, "71_menu_closed")
                XCTAssertFalse(anyElement(containing: "Mark as ", in: app).exists, "Menu did not close the hold menu")
                break
            }
            if anyElement(containing: "Remove from Continue Watching", in: app).exists {
                sawContinueWatchingMenu = true
                remote.press(.menu)
                pause(1)
                continue
            }
            // No menu: the press may have fired the link on release (Detail pushed) — pop it.
            if ["Add to Library", "In Library", "Mark Watched", "Watched"].contains(where: { app.buttons[$0].exists }) {
                remote.press(.menu)
                pause(1.5)
            }
        }
        NSLog("[HoldMenu] catalog label=\(catalogLabel.isEmpty ? "none" : catalogLabel) cwMenuSeen=\(sawContinueWatchingMenu)")
        XCTAssertTrue(!catalogLabel.isEmpty || sawContinueWatchingMenu,
                      "no hold menu (catalog Add/Remove from Library, or a Continue Watching menu) opened in 6 steps")
    }

    /// First-play auto mode and hold-Play: with Auto-Play Best Source on, a plain Select on Play shows the "Finding the best
    /// source…" overlay and then either starts a player or lands on the list with the "No source
    /// could start" toast (both fine, the outcome is recorded). Then a fresh launch: a 2 s hold on
    /// Play offers "Choose Source…", which opens the picker's list with no overlay at all. Both
    /// halves close their screen with Menu right away so the fixture profile's Continue Watching
    /// does not pick up progress. The mode is a launch-argument override, so there is no toggle to
    /// turn back off.
    func test72AutoPlayFirstPlayAndHoldPlay() throws {
        // harness-w4 (2026-10-23): the mode comes from the DEBUG seam now
        // (`-debug.streamAutoPlayModeOverride`, see `launchTheHundredOnPlay`), never from the synced
        // `stream_auto_play_mode_<profile>` key, so the ui-legs opt-in gate is gone.
        var app = try launchTheHundredOnPlay(shotPrefix: "72a")
        if app.buttons["Playback unavailable"].exists {
            throw XCTSkip("Play is disabled (no source can serve The 100 on this fixture)")
        }
        try pressVerified(app, "72a_play", when: { app.buttons["detail_action_play"].hasFocus })
        XCTAssertTrue(anyElement(containing: "Finding the best source", in: app).waitForExistence(timeout: 10),
                      "plain Select on Play with auto mode on did not show the \"Finding the best source…\" overlay")
        shot(app, "72a_overlay")

        var outcome = "timeout"
        var listTicks = 0
        var quietTicks = 0
        for _ in 0..<120 {
            if anyElement(containing: "No source could start", in: app).exists { outcome = "list+toast"; break }
            if autoPlayOverlayVisible(app) {
                listTicks = 0; quietTicks = 0
            } else if streamPickerListVisible(app) {
                listTicks += 1; quietTicks = 0
                if listTicks >= 2 { outcome = "list"; break }
            } else {
                quietTicks += 1; listTicks = 0
                if quietTicks >= 3 { outcome = "player"; break }
            }
            pause(0.5)
        }
        NSLog("[AutoPlayLeg] first-play outcome=\(outcome)")
        shot(app, "72a_outcome_\(outcome)")
        XCTAssertNotEqual(outcome, "timeout", "auto mode neither started a player nor returned the list within 60 s")
        // Close right away: Menu once for the list (or the cancelled overlay), twice for a player.
        remote.press(.menu)
        pause(1.5)
        if outcome == "player" { remote.press(.menu); pause(1.5) }

        app = try launchTheHundredOnPlay(shotPrefix: "72b")
        try pressVerified(app, "72b_hold_play", holdFor: 2.0, when: { app.buttons["detail_action_play"].hasFocus })
        pause(1.5)
        shot(app, "72b_after_hold")
        let chooseSource = anyElement(containing: "Choose Source", in: app)
        XCTAssertTrue(chooseSource.waitForExistence(timeout: 4), "a 2 s Select on Play did not offer \"Choose Source…\"")
        guard chooseSource.exists else {
            remote.press(.menu) // the hold fell through to a plain press: leave the picker before it plays
            return
        }
        try pressVerified(app, "72b_choose_source", when: { hasFocusByFrame(app, chooseSource) })
        var sawOverlay = false
        var listSeen = false
        var settledTicks = 0
        for _ in 0..<60 {
            if autoPlayOverlayVisible(app) { sawOverlay = true; break }
            if streamPickerListVisible(app) { listSeen = true; settledTicks += 1 }
            if settledTicks >= 5 { break }
            pause(0.5)
        }
        shot(app, "72b_picker_list")
        XCTAssertFalse(sawOverlay, "\"Choose Source…\" must open the list without the auto-play overlay")
        XCTAssertTrue(listSeen, "\"Choose Source…\" did not open the stream picker's list within 30 s")
        remote.press(.menu)
        pause(1.5)
    }

    /// External-player return: an external-player (Infuse) x-callback for a session this install never prepared
    /// must be swallowed — no cover opens and nothing already open closes. The scheme is the dev
    /// build's own callback scheme on the simulator (Info.plist registers the bundle id, which the
    /// simulator build keeps at the release value). `ContentView.handleDeepLink` consumes the URL
    /// ~1 s after the profile gate, well inside `launchToHome`'s own 10 s Home settle.
    func test73ExternalCallbackDeepLink() throws {
        let callback = "com.nuvio.media.NuvioTV://external-player/infuse/00000000-0000-0000-0000-000000000000/success"
            + "?lastPlayedUrl=https%3A%2F%2Fexample.com%2Fx.mkv&position=600"
        let app = launchToHome(extraArguments: [
            "-debug.openDeepLink", callback,
            "-home_upcoming_row_enabled", "NO",
            "-debug.trailerForceNoTrailer", "YES"
        ], forceFreshLaunch: true)
        pause(4)
        shot(app, "73a_after_callback")

        // H9: in Rail mode there is no tab bar; the rail's always-mounted probe stands in for it.
        let navRailMode = railMode(app)
        XCTAssertTrue(app.state == .runningForeground)
        XCTAssertTrue(app.buttons["Home"].exists || navRailMode, "Home's tab bar / navigation rail is gone — a cover opened over Home")
        for label in ["Mark Watched", "Watched", "Add to Library", "In Library", "Play"] {
            XCTAssertFalse(app.buttons[label].exists, "a Detail/picker screen opened (found \"\(label)\"): the unknown-session callback was not ignored")
        }
        XCTAssertFalse(autoPlayOverlayVisible(app) || streamPickerListVisible(app), "a stream picker opened for the unknown-session callback")

        // Home still takes input afterwards (nothing wedged behind the ignored URL).
        press(.down)
        pause(1)
        shot(app, "73b_home_after_down")
        XCTAssertTrue(app.state == .runningForeground)
    }

    // MARK: - Detail + Settings revamp (FEAT-35 Cinematic Detail, FEAT-50 Settings) — W3-C legs

    /// Deep-links straight into one title's Detail page (the `-debug.openDeepLink` DEBUG hook test68
    /// proved out) with trailers forced off, so no auto-play trailer cover buries the page, and
    /// waits up to 45 s for the page: the Cinematic hero (`detail_hero`), or, for Classic, the
    /// action row. Throws `XCTSkip` when the page never appears (network / fixture, not the layout).
    private func launchDetail(id: String, type: String, name: String, layout: String = "cinematic",
                              extra: [String] = []) throws -> XCUIApplication {
        let encoded = name.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? name
        let app = launchToHome(extraArguments: [
            "-debug.openDeepLink", "nuviotv://title?id=\(id)&type=\(type)&name=\(encoded)",
            "-detail_layout", layout,
            "-home_upcoming_row_enabled", "NO",
            "-debug.trailerProbe", "YES",
            "-debug.trailerForceNoTrailer", "YES",
        ] + extra, forceFreshLaunch: true)
        let actionLabels = ["Mark Watched", "Watched", "Add to Library", "In Library"]
        for _ in 0..<90 {
            if app.descendants(matching: .any)["detail_hero"].exists
                || actionLabels.contains(where: { app.buttons[$0].exists }) {
                return app
            }
            pause(0.5)
        }
        throw XCTSkip("the -debug.openDeepLink hook never produced a Detail page for \(name) within 45 s — network or fixture issue, not the layout")
    }

    /// The Detail page's hidden `debug_detail_hero` probe (Cinematic, DEBUG builds):
    /// `debug_detail_hero h=… logo=180 syn=… trunc=0|1 ratings=… reserved=…`.
    private func detailHeroProbe(_ app: XCUIApplication) -> String {
        let probe = app.staticTexts["debug_detail_hero"]
        if probe.exists { return probe.label }
        return probeBlobLabel(app, identifier: "debug_detail_hero") ?? ""
    }

    private func ux6Label(_ app: XCUIApplication) -> String {
        let probe = app.staticTexts["debug_ux6"]
        return probe.exists ? probe.label : ""
    }

    /// Whether the focused element is the Play / Resume / Up Next button (the primary action keeps
    /// its label in Cinematic, D9).
    private func playHasFocus(_ app: XCUIApplication) -> Bool {
        focusedNodes(app).contains { node in
            ["Play", "Resume", "Up Next"].contains(where: { node.label.hasPrefix($0) })
        }
    }

    /// Visible section-title-sized static texts BELOW the Cinematic hero (the hero's own subtree is
    /// skipped, as are the invisible debug probes): what "the first row peeks" is measured on.
    private func belowHeroTitleFrames(_ app: XCUIApplication) -> [(label: String, frame: CGRect)] {
        guard let root = try? app.snapshot() else { return [] }
        var out: [(String, CGRect)] = []
        func walk(_ node: XCUIElementSnapshot) {
            if node.identifier == "detail_hero" { return }
            if node.elementType == .staticText, !node.label.isEmpty,
               !node.label.hasPrefix("debug_"), !node.identifier.hasPrefix("debug_") {
                let f = node.frame
                if f.height >= 24, f.height <= 80, f.width >= 60 { out.append((node.label, f)) }
            }
            node.children.forEach(walk)
        }
        walk(root)
        return out
    }

    /// FEAT-35 Cinematic landing (P1 §L test77): focus lands on Play; the logo slot is a fixed
    /// 180 pt (± 1) and does not move between 2 s and 8 s (the meta line, ratings strip and
    /// synopsis settle without changing anything above the bottom-anchored stack, corrections F3);
    /// the probe reports `logo=180`; and the first section row peeks above the bottom edge.
    func test77CinematicLanding() throws {
        let app = try launchDetail(id: "tt15239678", type: "movie", name: "Dune")
        let logoSlot = app.descendants(matching: .any)["detail_logo_slot"]
        XCTAssertTrue(logoSlot.waitForExistence(timeout: 6), "detail_logo_slot missing — is the Cinematic layout on?")
        pause(2)
        let logoAt2s = logoSlot.frame
        shot(app, "77a_landing_2s")
        pause(6)
        let logoAt8s = logoSlot.frame
        shot(app, "77b_landing_8s")
        let probe = detailHeroProbe(app)
        let attachment = XCTAttachment(string: "logo@2s=\(logoAt2s) logo@8s=\(logoAt8s) probe=\(probe)")
        attachment.name = "77_logo_and_probe"
        attachment.lifetime = .keepAlways
        add(attachment)

        XCTAssertEqual(logoAt2s.height, 180, accuracy: 1, "logo slot must be 180 pt at 2 s, got \(logoAt2s)")
        XCTAssertEqual(logoAt8s.height, 180, accuracy: 1, "logo slot must be 180 pt at 8 s, got \(logoAt8s)")
        XCTAssertEqual(logoAt2s.minY, logoAt8s.minY, accuracy: 1, "the logo slot moved between 2 s and 8 s (\(logoAt2s.minY) → \(logoAt8s.minY)) — something above it changed height after first paint")
        XCTAssertTrue(probe.contains("logo=180"), "debug_detail_hero must report logo=180, got: '\(probe)'")

        // First row peeks: a section-title-sized text below the hero sits in the bottom 200 pt.
        let peeking = belowHeroTitleFrames(app).filter { $0.frame.minY > 1080 - 200 && $0.frame.minY < 1080 }
        XCTAssertFalse(peeking.isEmpty, "no section title peeks into the bottom 200 pt under the hero — saw \(belowHeroTitleFrames(app).map { "\($0.label)@\(Int($0.frame.minY))" }.prefix(12))")

        // Default focus on Play (corrections F18: `.defaultFocus` on the outermost ZStack). A
        // disabled Play button cannot take focus, so that part is skipped, not failed, on a fixture
        // with no stream source for this title.
        if app.buttons["Playback unavailable"].exists {
            throw XCTSkip("Play is disabled (\"Playback unavailable\": no add-on or plugin can serve Dune on this guest fixture) — cannot check that default focus lands on Play; the logo/peek checks above ran")
        }
        XCTAssertTrue(playHasFocus(app), "default focus must land on Play in Cinematic — focused: \(focusedNodes(app).map { "\($0.identifier)|\($0.label)" })")
    }

    /// FEAT-35 synopsis sheet (P1 §L test78): on a title whose synopsis overflows four lines, Up
    /// from the action row focuses the teaser, Select opens `detail_synopsis_sheet`, and Menu closes
    /// it with Detail still up.
    func test78SynopsisSheetOpenClose() throws {
        let app = try launchDetail(id: "tt0903747", type: "series", name: "Breaking Bad")
        pause(4) // meta + measurement settle
        let probe = detailHeroProbe(app)
        if probe.contains("trunc=0") {
            throw XCTSkip("Breaking Bad's synopsis fits four lines here (debug_detail_hero: \(probe)) — the teaser is plain text, no sheet to open")
        }
        XCTAssertTrue(probe.contains("trunc=1"), "debug_detail_hero must report trunc=0 or trunc=1, got: '\(probe)'")
        func teaserFocused() -> Bool { focusedNodes(app).contains { $0.identifier == "detail_synopsis_teaser" } }
        for _ in 0..<3 where !teaserFocused() {
            remote.press(.up)
            pause(0.8)
        }
        shot(app, "78a_teaser_focused")
        XCTAssertTrue(teaserFocused(), "Up from the action row must focus the synopsis teaser — focused: \(focusedNodes(app).map { "\($0.identifier)|\($0.label)" })")
        try pressVerified(app, "78_teaser", when: teaserFocused)
        let sheet = app.descendants(matching: .any)["detail_synopsis_sheet"]
        XCTAssertTrue(sheet.waitForExistence(timeout: 4), "Select on the teaser must open detail_synopsis_sheet")
        pause(1)
        shot(app, "78b_sheet_open")
        remote.press(.menu)
        pause(2)
        shot(app, "78c_after_menu")
        XCTAssertFalse(sheet.exists, "Menu must close the synopsis sheet")
        XCTAssertTrue(app.descendants(matching: .any)["detail_hero"].exists, "Detail must still be up after the sheet closes (one Menu press = one level)")
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// FEAT-35 hero exit / return (P1 §L test79, corrections F6/F7/F10): Down from the hero to the
    /// first row anchors it in one blended motion (`anchor=… hero-exit`); Up back into the hero
    /// restores the page top (`hero-return`, dim 0) and the logo slot is back where it landed.
    func test79UpFromFirstRowRestoresTop() throws {
        let app = try launchDetail(id: "tt15239678", type: "movie", name: "Dune",
                                   extra: ["-debug.detailScrollProbe", "YES"])
        let logoSlot = app.descendants(matching: .any)["detail_logo_slot"]
        XCTAssertTrue(logoSlot.waitForExistence(timeout: 6), "detail_logo_slot missing — is the Cinematic layout on?")
        pause(4)
        let landingMinY = logoSlot.frame.minY
        shot(app, "79a_landing")
        // A truncated synopsis teaser sits ABOVE the action row; Down from it stays in the hero.
        if focusedNodes(app).contains(where: { $0.identifier == "detail_synopsis_teaser" }) {
            press(.down, times: 1)
        }

        remote.press(.down)
        var exitProbe = ""
        for _ in 0..<12 {
            pause(0.25)
            exitProbe = ux6Label(app)
            if exitProbe.contains("hero-exit") { break }
        }
        shot(app, "79b_first_row")
        XCTAssertTrue(exitProbe.contains("hero-exit"), "Down from the hero must anchor the first row with a hero-exit pass — debug_ux6: '\(exitProbe)'")

        remote.press(.up)
        var returnProbe = ""
        var restored = false
        for _ in 0..<12 {
            pause(0.25)
            returnProbe = ux6Label(app)
            if returnProbe.contains("hero-return") && returnProbe.contains("dark=0 ") { restored = true; break }
        }
        pause(0.8) // let the hero-return motion finish before reading the logo frame
        shot(app, "79c_back_to_hero")
        XCTAssertTrue(restored, "Up from the first row must restore the top (anchor=hero-return … and dark=0) — debug_ux6: '\(returnProbe)'")
        XCTAssertEqual(logoSlot.frame.minY, landingMinY, accuracy: 8, "the logo slot did not return to its landing position (\(landingMinY) → \(logoSlot.frame.minY))")
    }

    /// FEAT-35 Classic invariant (P1 §L test80, §J): `-detail_layout classic` keeps today's page —
    /// the beta.18 synopsis panel — and none of the Cinematic-only pieces (teaser, About section,
    /// Start Over).
    func test80ClassicStillShowsSynopsisPanel() throws {
        let app = try launchDetail(id: "tt15239678", type: "movie", name: "Dune", layout: "classic")
        pause(4)
        shot(app, "80a_classic")
        XCTAssertTrue(app.descendants(matching: .any)["detail_synopsis_panel"].waitForExistence(timeout: 8),
                      "Classic must still show detail_synopsis_panel")
        XCTAssertFalse(app.descendants(matching: .any)["detail_hero"].exists, "the Cinematic hero (detail_hero) must not render in Classic")
        XCTAssertFalse(app.descendants(matching: .any)["detail_synopsis_teaser"].exists, "the Cinematic teaser must not render in Classic")
        XCTAssertFalse(app.descendants(matching: .any)["detail_about"].exists, "the Cinematic About section must not render in Classic")
        XCTAssertFalse(app.buttons["Start Over"].exists || app.descendants(matching: .any)["detail_start_over"].exists,
                       "Start Over is Cinematic-only and must not render in Classic")
    }

    /// FEAT-50 root push / pop (P2 §I new test 1): for Services, Detail Page and Developer, Select
    /// on the root row pushes `settings_pane_<raw>` and Menu pops back to the root with focus on the
    /// same category.
    func test81SettingsRootPushPopReturnsFocus() throws {
        let app = launchToHome(forceFreshLaunch: true)
        for (title, raw) in [("Services", "services"), ("Detail Page", "detailPage"), ("Developer", "developer")] {
            XCTAssertTrue(openSettingsCategory(app, named: title), "Select on \(title) must push settings_pane_\(raw)")
            shot(app, "81_\(raw)_pane")
            XCTAssertFalse(app.descendants(matching: .any)["settings_root_list"].exists, "the root list must leave the screen while \(title) is pushed")
            remote.press(.menu)
            pause(1.5)
            XCTAssertTrue(app.descendants(matching: .any)["settings_root_list"].waitForExistence(timeout: 4),
                          "Menu from \(title) must pop to the root list")
            XCTAssertFalse(app.descendants(matching: .any)["settings_pane_\(raw)"].exists, "settings_pane_\(raw) must be gone after the pop")
            XCTAssertEqual(focusedSettingsRootTitle(app), title, "the pop must return focus to the \(title) row")
            shot(app, "81_\(raw)_popped")
        }
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// FEAT-50 explainer follows focus (P2 §I new test 2): at the root the explainer title tracks the
    /// focused category; inside Home Screen it describes the focused row, not the category summary;
    /// and the Minimal settings style has no explainer at all.
    ///
    /// GitHub #33 device pass (2026-11-20): Player › Seek Preview Pictures' explainer ran past the
    /// bottom of the screen. The DEBUG probe `debug_settings_explainer` compares the laid-out
    /// stack's height with the height its column was given; the row must read `desc_truncated=0`
    /// in English with the system tab bar AND in German with the navigation rail (the narrowest
    /// column, the box's layout). Other rows' truncation is recorded in an attachment only.
    func test82SettingsExplainerFollowsFocus() throws {
        let app = launchToHome(forceFreshLaunch: true)
        XCTAssertTrue(enterSettingsRoot(app), "the Settings root never appeared")
        let explainerTitle = app.staticTexts["settings_explainer_title"]
        let explainerBody = app.staticTexts["settings_explainer_body"]
        func titleBecomes(_ expected: [String]) -> String {
            var last = ""
            for _ in 0..<12 {
                last = explainerTitle.exists ? explainerTitle.label : ""
                if expected.contains(last) { break }
                pause(0.25)
            }
            return last
        }

        // Root: Services, then one Down to Appearance.
        focusSettingsRootRow(app, named: "Services")
        XCTAssertEqual(titleBecomes(["Services"]), "Services", "the root explainer must name the focused category")
        shot(app, "82a_root_services")
        press(.down, times: 1)
        XCTAssertEqual(focusedSettingsRootTitle(app), "Appearance", "Down from Services must land on Appearance")
        XCTAssertEqual(titleBecomes(["Appearance"]), "Appearance", "the root explainer must follow focus to Appearance")

        // Home Screen pane: the first row's own description replaces the category summary.
        focusSettingsRootRow(app, named: "Home Screen")
        _ = titleBecomes(["Home Screen"])
        let summary = explainerBody.exists ? explainerBody.label : ""
        try pressVerified(app, "82_home_screen_row", when: { focusedSettingsRootTitle(app) == "Home Screen" })
        XCTAssertTrue(app.descendants(matching: .any)["settings_pane_homeScreen"].waitForExistence(timeout: 4), "Home Screen pane did not push")
        // Home Stage & Strip (P2 §3.2, §4.4): the pane's first row is now the Home Layout picker
        // (the new Layout section), in both layouts. This run is Classic (`launchToHome`): Home
        // Layout → Collections Layout → Collection Header → Upcoming Episodes → Show Hero (or Refresh Add-ons with no catalogs).
        XCTAssertEqual(titleBecomes(["Home Layout"]), "Home Layout", "on the pane's first row the explainer must describe Home Layout")
        let rowBody = explainerBody.exists ? explainerBody.label : ""
        XCTAssertFalse(rowBody.isEmpty, "the explainer body is empty on the Home Layout row")
        XCTAssertNotEqual(rowBody, summary, "the explainer body still shows the Home Screen summary on a focused row")
        shot(app, "82b_home_layout")
        // ui-legs (2026-10-22): Batch F put Collections Layout directly under Home Layout in both
        // layouts (HomeScreenSettingsPane.layoutSection), one row above Upcoming Episodes.
        // GitHub #28: Collection Header sits directly under Collections Layout in both layouts.
        press(.down, times: 1)
        XCTAssertEqual(titleBecomes(["Collections Layout"]), "Collections Layout", "Classic: Down from Home Layout must move the explainer to Collections Layout (Ambient Background is Stage only)")
        let collectionsBody = explainerBody.exists ? explainerBody.label : ""
        press(.down, times: 1)
        XCTAssertEqual(titleBecomes(["Collection Header"]), "Collection Header", "Classic: Down from Collections Layout must move the explainer to Collection Header")
        let headerBody = explainerBody.exists ? explainerBody.label : ""
        XCTAssertFalse(headerBody.isEmpty, "the explainer body is empty on the Collection Header row")
        XCTAssertNotEqual(headerBody, collectionsBody, "the explainer body still shows the Collections Layout text on Collection Header")
        press(.down, times: 1)
        XCTAssertEqual(titleBecomes(["Upcoming Episodes"]), "Upcoming Episodes", "Classic: Down from Collection Header must move the explainer to Upcoming Episodes")
        shot(app, "82b2_home_upcoming")
        // Home Watchlist (15b860a83, in the base before W4): the Watchlist toggle sits directly
        // under Upcoming Episodes in both layouts (HomeScreenSettingsPane.swift's Home Rows).
        press(.down, times: 1)
        XCTAssertEqual(titleBecomes(["Watchlist"]), "Watchlist", "Classic: Down from Upcoming Episodes must move the explainer to Watchlist")
        // Stage A (dbb160528): Continue Watching On Select sits under Watchlist in both layouts.
        press(.down, times: 1)
        XCTAssertEqual(titleBecomes(["Continue Watching On Select"]), "Continue Watching On Select",
                       "Classic: Down from Watchlist must move the explainer to Continue Watching On Select")
        press(.down, times: 1)
        let next = titleBecomes(["Show Hero", "Refresh Add-ons"])
        XCTAssertTrue(["Show Hero", "Refresh Add-ons"].contains(next), "Classic: Down from Continue Watching On Select must move the explainer to Show Hero (or Refresh Add-ons with no catalogs), got '\(next)'")
        shot(app, "82c_home_next_row")

        // GitHub #33: Player › Seek Preview Pictures, English, system tab bar.
        XCTAssertTrue(openSettingsCategory(app, named: "Player"), "Settings › Player pane did not open")
        let english = walkToExplainerRow(app, title: "Seek Preview Pictures")
        shot(app, "82e_seek_preview_explainer_en")
        recordExplainerProbes(english, name: "82e_player_explainer_probes_en")
        XCTAssertTrue(english.reached, "never reached Seek Preview Pictures walking the Player pane — rows seen: \(english.rows.map(\.title))")
        XCTAssertTrue(english.probe.contains("desc_truncated=0"),
                      "the Seek Preview Pictures explainer must fit its column (English, tab bar), got: '\(english.probe)'")
        // SettingsExplainerFitTests measures every language against these laid-out numbers; a
        // mismatch means its `layouts` table is stale, not that this row broke.
        XCTAssertEqual(Self.probeValue(english.probe, key: "avail"), 766,
                       "explainer column height (tab bar) moved — update SettingsExplainerFitTests.layouts: '\(english.probe)'")
        XCTAssertEqual(Self.probeValue(english.probe, key: "w"), 587,
                       "explainer column width (tab bar) moved — update SettingsExplainerFitTests.layouts: '\(english.probe)'")

        // GitHub #33: the same row in German with the navigation rail (the narrowest column).
        let german = launchToHome(extraArguments: ["-AppleLanguages", "(de)", "-AppleLocale", "de_DE",
                                                   "-sidebar_style", "rail", "-rail_visibility", "always"],
                                  forceFreshLaunch: true)
        XCTAssertTrue(openSettingsCategory(german, named: "Player"), "Settings › Player pane did not open (German, rail)")
        let germanWalk = walkToExplainerRow(german, title: "Vorschaubilder beim Spulen")
        shot(german, "82f_seek_preview_explainer_de_rail")
        recordExplainerProbes(germanWalk, name: "82f_player_explainer_probes_de_rail")
        XCTAssertTrue(germanWalk.reached, "never reached Vorschaubilder beim Spulen walking the Player pane — rows seen: \(germanWalk.rows.map(\.title))")
        XCTAssertTrue(germanWalk.probe.contains("desc_truncated=0"),
                      "the Seek Preview Pictures explainer must fit its column (German, rail), got: '\(germanWalk.probe)'")
        XCTAssertEqual(Self.probeValue(germanWalk.probe, key: "avail"), 766,
                       "explainer column height (rail) moved — update SettingsExplainerFitTests.layouts: '\(germanWalk.probe)'")
        XCTAssertEqual(Self.probeValue(germanWalk.probe, key: "w"), 575,
                       "explainer column width (rail) moved — update SettingsExplainerFitTests.layouts: '\(germanWalk.probe)'")

        // Stage run: Home Layout, Collections Layout, Collection Header, then Ambient Background (Stage only).
        let stage = launchToHome(forceFreshLaunch: true, homeLayout: "stage")
        XCTAssertTrue(openSettingsCategory(stage, named: "Home Screen"), "Settings › Home Screen pane did not open (Stage)")
        let stageTitle = stage.staticTexts["settings_explainer_title"]
        func stageTitleBecomes(_ expected: String) -> String {
            var last = ""
            for _ in 0..<12 {
                last = stageTitle.exists ? stageTitle.label : ""
                if last == expected { break }
                pause(0.25)
            }
            return last
        }
        XCTAssertEqual(stageTitleBecomes("Home Layout"), "Home Layout", "Stage: the pane's first row must be Home Layout")
        press(.down, times: 1)
        XCTAssertEqual(stageTitleBecomes("Collections Layout"), "Collections Layout", "Stage: Down from Home Layout must reach Collections Layout (Batch F)")
        press(.down, times: 1)
        XCTAssertEqual(stageTitleBecomes("Collection Header"), "Collection Header", "Stage: Down from Collections Layout must reach Collection Header (GitHub #28)")
        press(.down, times: 1)
        XCTAssertEqual(stageTitleBecomes("Ambient Background"), "Ambient Background", "Stage: Down from Collection Header must reach Ambient Background")
        shot(stage, "82c2_stage_ambient")

        // Minimal style: no explainer column at the root.
        let minimal = launchToHome(extraArguments: ["-settings_style", "minimal"], forceFreshLaunch: true)
        XCTAssertTrue(enterSettingsRoot(minimal), "the Settings root never appeared (Minimal)")
        pause(1)
        shot(minimal, "82d_minimal_root")
        XCTAssertFalse(minimal.staticTexts["settings_explainer_title"].exists, "Minimal settings style must not show the explainer")
        // Leave the next test a default-style app (the style was only a launch argument).
        _ = launchToHome(forceFreshLaunch: true)
    }

    /// The explainer's DEBUG fit probe (`SettingsExplainerColumn`, `debug_settings_explainer`).
    private func explainerFitProbe(_ app: XCUIApplication) -> String {
        let probe = app.staticTexts["debug_settings_explainer"]
        if probe.exists { return probe.label }
        return probeBlobLabel(app, identifier: "debug_settings_explainer") ?? ""
    }

    /// From a pushed pane's current row, presses Down until the explainer names `title` (at most
    /// `maxPresses`), reading the explainer title and the fit probe on every row passed. Never Select.
    private func walkToExplainerRow(_ app: XCUIApplication, title: String, maxPresses: Int = 45)
        -> (reached: Bool, probe: String, rows: [(title: String, probe: String)]) {
        let explainerTitle = app.staticTexts["settings_explainer_title"]
        var rows: [(title: String, probe: String)] = []
        func read() -> (String, String) {
            pause(0.4) // one layout pass for the probe after the explainer swaps rows
            return (explainerTitle.exists ? explainerTitle.label : "", explainerFitProbe(app))
        }
        var current = read()
        rows.append((current.0, current.1))
        var presses = 0
        while current.0 != title && presses < maxPresses {
            remote.press(.down)
            presses += 1
            pause(0.5)
            current = read()
            if rows.last?.title != current.0 { rows.append((current.0, current.1)) }
        }
        return (current.0 == title, current.1, rows)
    }

    /// Attaches every row's probe from a walk, and lists the rows that read `desc_truncated=1`.
    private func recordExplainerProbes(_ walk: (reached: Bool, probe: String, rows: [(title: String, probe: String)]),
                                       name: String) {
        let lines = walk.rows.map { "\($0.title): \($0.probe)" }
        let truncated = walk.rows.filter { $0.probe.contains("desc_truncated=1") }.map(\.title)
        let attachment = XCTAttachment(string: (lines + ["truncated rows: \(truncated)"]).joined(separator: "\n"))
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        print("[ExplainerFit] \(name) truncated=\(truncated)")
        for line in lines { print("[ExplainerFit] \(name) \(line)") }
    }

    /// FEAT-50 Developer readouts (P2 §I new test 3): with the release-safe `-debug.*` probes on,
    /// the readouts that moved from About into Developer are still reachable — the hero probe blob
    /// and the collection frame probe block.
    func test83DeveloperReadoutsReachable() throws {
        let app = launchToHome(extraArguments: ["-debug.collectionFrameProbe", "YES", "-debug.homeHeroProbe", "YES"],
                               forceFreshLaunch: true)
        pause(6) // let the hero probe log the launch
        XCTAssertTrue(openDeveloper(app), "Settings › Developer pane did not open")
        pause(1)
        func heroReadout() -> Bool {
            probeBlobLabel(app, identifier: "hero_probe_blob").map { !$0.isEmpty } == true
                || app.descendants(matching: .any)["hero_probe_lines"].exists
        }
        let heroSeen = heroReadout()
        shot(app, "83a_developer_top")
        var collectionSeen = app.descendants(matching: .any)["collection_frame_probe_lines"].exists
        for _ in 0..<30 where !collectionSeen {
            remote.press(.down)
            pause(0.5)
            collectionSeen = app.descendants(matching: .any)["collection_frame_probe_lines"].exists
        }
        shot(app, "83b_developer_collection_probe")
        XCTAssertTrue(heroSeen, "hero_probe_blob / hero_probe_lines missing at the top of the Developer pane with -debug.homeHeroProbe YES")
        XCTAssertTrue(collectionSeen, "collection_frame_probe_lines never appeared in the Developer pane with -debug.collectionFrameProbe YES")
        _ = launchToHome(forceFreshLaunch: true)
    }

    /// FEAT-50 Rail mode (corrections F11, carried from FEAT-30's sidebar to the H9 rail, P4 §7.3):
    /// with `-sidebar_style rail`, Menu inside a pane pops back to the Settings root
    /// (`settings_root_list`) with focus on the category it left, and does NOT open the rail (the
    /// pop wins; `rail_state expanded=0`). Settings is reached through the rail itself: a Left from
    /// Stage Home's first card opens it (`openTab`'s rail branch), never a Menu.
    func test84RailModePaneMenuPopsToRoot() throws {
        let app = launchToHome(extraArguments: ["-sidebar_style", "rail"], forceFreshLaunch: true, homeLayout: "stage")
        defer { _ = launchToHome(forceFreshLaunch: true) } // the style was only a launch argument
        pause(1.5)
        guard railMode(app) else {
            XCTFail("rail_state probe missing with -sidebar_style rail — the rail is not on (DEBUG build?)")
            return
        }
        openTab(app, named: "Settings")
        var rootUp = false
        for _ in 0..<8 where !rootUp { rootUp = settingsRootPresent(app); if !rootUp { pause(0.5) } }
        XCTAssertTrue(rootUp, "the Settings root did not appear after selecting rail_item_Settings — \(railState(app))")
        XCTAssertEqual(railToken(app, "tab"), "4", "the rail must report the Settings tab — \(railState(app))")
        focusSettingsRootRow(app, named: "Appearance")
        try pressVerified(app, "84_appearance_row", when: { focusedSettingsRootTitle(app) == "Appearance" })
        XCTAssertTrue(app.descendants(matching: .any)["settings_pane_appearance"].waitForExistence(timeout: 4),
                      "Settings › Appearance pane did not open in Rail mode")
        pause(1)
        shot(app, "84a_rail_mode_pane")
        XCTAssertEqual(railToken(app, "expanded"), "0", "precondition: the rail must be collapsed inside the pane — \(railState(app))")
        remote.press(.menu)
        pause(1.5)
        shot(app, "84b_after_menu")
        XCTAssertTrue(app.state == .runningForeground, "Menu inside a pane must not leave the app in Rail mode")
        XCTAssertTrue(app.descendants(matching: .any)["settings_root_list"].waitForExistence(timeout: 4),
                      "Menu inside a pane must pop to the Settings root in Rail mode")
        XCTAssertEqual(railToken(app, "expanded"), "0",
                       "Menu inside a pane must not open the rail (the pop wins) — \(railState(app))")
        XCTAssertEqual(focusedSettingsRootTitle(app), "Appearance", "the pop must return focus to the Appearance row")
    }
}

// MARK: - S1 W1 (2026-10-04): Search on the system search field

extension NuvioTVUITests {
    /// S1 acceptance (`docs/search-s1-native-search-plan-2026-10-04.md`): results while typing with
    /// no submit, no keyboard or search field over Detail, the query kept on Back, and the query
    /// saved to Recent Searches because a result was opened from it.
    ///
    /// Wave 0 facts this relies on: the field is `app.searchFields` (never `textFields`);
    /// `openTab("Search")` ends with a Down that lands in the inline keyboard; `app.typeText` types
    /// into it; FA87 runs the LINEAR keyboard, so Down leaves the keyboard for the results (Grid
    /// needs Right instead); an empty field's `value` is the prompt plus a keyboard hint.
    func test92SearchLiveResults() throws {
        let app = launchToHome(forceFreshLaunch: true)
        openTab(app, named: "Search")
        pause(2)
        let field = app.searchFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 10), "Search must show the system search field")
        XCTAssertEqual(app.textFields.count, 0, "today's TextField must be gone")
        // The saved-on-open check must not pass vacuously: Recent is most-recent-first and a
        // re-recorded query moves to the front, so pick a query that is NOT the first chip now
        // and require it to BE the first chip afterwards. That never runs out, unlike requiring a
        // query that isn't saved at all (every run saves one; the r6 gate skipped on that).
        let candidates = ["severance", "shogun", "andor", "the bear", "slow horses", "fallout"]
        let firstChipBefore = recentSearchLabels(app).first?.lowercased()
        guard let query = candidates.first(where: { firstChipBefore?.contains($0) != true }) else {
            throw XCTSkip("unreachable: candidates are distinct")
        }

        XCTAssertTrue(focusSearchKeyboard(app), "focus must reach the inline search keyboard before typing")
        app.typeText(query)
        pause(1)
        XCTAssertEqual(searchFieldText(app), query, "typing must reach the system field")
        // No submit: rows must arrive while the keyboard is still up.
        // Search & Discover: a suggestion chip carries the query in its label too, so the results
        // signal is a result container (the Top result card or a grouped / per-add-on row).
        let result = app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier == 'search.topResult' OR identifier BEGINSWITH 'search.group.'")).firstMatch
        XCTAssertTrue(result.waitForExistence(timeout: 15), "results must appear while typing, without a submit")
        shot(app, "test92-typed")

        // Search & Discover (B3 d): the helper steps past the suggestion chips (selecting chip 0
        // would only record the query, never open a result).
        enterSearchResults(app)
        try pressVerified(app, "92_search_result", when: { focusedSearchResultLabel(app) != nil })
        pause(5)
        shot(app, "test92-detail")
        XCTAssertEqual(app.keyboards.count, 0, "no keyboard over Detail (the old .searchable ban's bug)")
        XCTAssertEqual(app.searchFields.count, 0, "no search field over Detail")

        remote.press(.menu)
        pause(3)
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        XCTAssertEqual(searchFieldText(app), query, "the query must survive Back")
        shot(app, "test92-back")

        // Back to the keyboard and clear the field: the Recent chip must be there now.
        returnToSearchKeyboard(app)
        app.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: query.count + 2))
        pause(2)
        XCTAssertEqual(searchFieldText(app), "", "the field must clear")
        shot(app, "test92-cleared")
        let deadline = Date().addingTimeInterval(5)
        while Date() < deadline, recentSearchLabels(app).first?.lowercased().contains(query) != true { pause(0.5) }
        XCTAssertTrue(
            recentSearchLabels(app).first?.lowercased().contains(query) == true,
            "opening a result must save the query to Recent Searches as the most recent (chips: \(recentSearchLabels(app)))"
        )
    }

    // MARK: Search & Discover W3 (2026-10-06): grouped rows, empty states, the rail while typing

    /// Polls `condition` every 0.25 s for up to `timeout` seconds.
    private func searchPoll(_ timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return true }
            pause(0.25)
        }
        return condition()
    }

    private func searchNote(_ name: String, _ text: String) {
        let attachment = XCTAttachment(string: text)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        print("[SearchW3] \(name): \(text)")
    }

    /// `search_state q= rid= mode= rows= people= hold= empty=`, "" when absent (DEBUG only).
    private func searchState(_ app: XCUIApplication) -> String {
        let probe = app.descendants(matching: .any)["search_state"].firstMatch
        return probe.exists ? probe.label : ""
    }

    /// Opens Search, puts focus on the inline keyboard and types `query` (asserting it landed).
    private func typeSearch(_ app: XCUIApplication, _ query: String) {
        openTab(app, named: "Search")
        pause(2)
        XCTAssertTrue(app.searchFields.firstMatch.waitForExistence(timeout: 10), "Search must show the system search field")
        XCTAssertTrue(focusSearchKeyboard(app), "focus must reach the inline search keyboard before typing")
        app.typeText(query)
        pause(1)
        XCTAssertEqual(searchFieldText(app), query, "typing must reach the system field")
    }

    /// B3 (grouped results, the default Search Results mode): "dune" on Cinemeta gives a Top result
    /// card (`search.topResult`) and a Movies row (`search.group.type:movie`), with the suggestion
    /// chips (`search.suggestions`) first under the keyboard. Down×2 (chips, then the Top result)
    /// puts "Found in …" on screen; one more Down reaches the Movies row, whose focused card carries
    /// the same caption (`cardFootnote`). People (`search.people`) appears only when TMDB is on for
    /// the profile — the FA87 guest fixture's TMDB state is not pinned, so that half is recorded,
    /// never asserted.
    func test94SearchGroupedRows() throws {
        let app = launchToHome(forceFreshLaunch: true)
        typeSearch(app, "dune")
        let top = app.descendants(matching: .any)["search.topResult"].firstMatch
        let movies = app.descendants(matching: .any)["search.group.type:movie"].firstMatch
        XCTAssertTrue(top.waitForExistence(timeout: 15), "grouped mode must show a Top result for 'dune' — \(searchState(app))")
        XCTAssertTrue(movies.waitForExistence(timeout: 8), "grouped mode must show a Movies row (search.group.type:movie) — \(searchState(app))")
        XCTAssertTrue(searchSuggestionsShown(app), "the suggestion chips must sit under the keyboard")
        pause(1.5)
        shot(app, "search-typing-dune")
        let state = searchState(app)
        searchNote("94_state", state)
        XCTAssertEqual(Self.probeToken(state, key: "mode"), "grouped", "the default Search Results mode is grouped: \(state)")
        let groups = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'search.group.'"))
        searchNote("94_groups", groups.allElementsBoundByIndex.map(\.identifier).joined(separator: ", "))

        // ui-legs (2026-10-22): since FEAT-72 (Batch B wave 1) the Top result card carries title,
        // year and type only ("Dune, Movie · 2021" on FA87) and the ROWS keep "Found in …"
        // (SearchView: `cardFootnote`), so the caption is asserted on the Movies row, one Down on.
        press(.down, times: 2, gap: 1.0)
        pause(1.0)
        let foundIn = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Found in")).firstMatch
        searchNote("94_found_in_top", foundIn.exists ? foundIn.label : "<none>")
        shot(app, "search-topresult-foundin")

        press(.down, times: 1, gap: 1.2)
        let focusedLabels = focusedNodes(app).map(\.label)
        let footnote = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Found in")).count
        searchNote("94_movies_row", "focused=\(focusedLabels) foundInLabels=\(footnote)")
        shot(app, "94_movies_row_footnote")
        XCTAssertTrue(foundIn.waitForExistence(timeout: 4), "Down×3 (chips → Top result → Movies row) must put a 'Found in …' caption on screen")

        let people = app.descendants(matching: .any)["search.people"].firstMatch
        if people.exists {
            searchNote("94_people", "search.people present (TMDB on): \(people.label)")
        } else {
            searchNote("94_people", "search.people absent — TMDB is off for the fixture profile (people=\(Self.probeToken(searchState(app), key: "people") ?? "?")); not asserted")
        }
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// B3 g: two of the four empty states. (1) A query nothing matches → "No results for ‘…’"
    /// (`empty=no_results`). (2) Every search-capable catalog switched off (Cinemeta's two `top`
    /// catalogs, the fixture's only search sources, through `-search_disabled_catalog_keys` in the
    /// argument domain — `SearchSourceSettings` reads the array with `stringArray(forKey:)`) →
    /// "All search sources are off" with a Settings button that opens Settings › Sources.
    func test95SearchEmptyStates() throws {
        let app = launchToHome(forceFreshLaunch: true)
        typeSearch(app, "zxqvjkwplmq")
        let noResults = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", "No results for")).firstMatch
        XCTAssertTrue(noResults.waitForExistence(timeout: 15), "a nonsense query must settle on 'No results for …' — \(searchState(app))")
        pause(1)
        searchNote("95_no_results", "\(noResults.label) | \(searchState(app))")
        shot(app, "search-empty-noresults")

        let disabled = "(\"com.linvo.cinemeta:movie:top\",\"com.linvo.cinemeta:series:top\")"
        let off = launchToHome(extraArguments: ["-search_disabled_catalog_keys", disabled], forceFreshLaunch: true)
        typeSearch(off, "dune")
        let allOff = off.staticTexts["All search sources are off"]
        XCTAssertTrue(allOff.waitForExistence(timeout: 10), "every search source off must read 'All search sources are off' — \(searchState(off))")
        searchNote("95_all_off", searchState(off))
        shot(off, "search-empty-allsourcesoff")

        let settingsButton = off.descendants(matching: .any)["search.emptyState.settings"].firstMatch
        guard settingsButton.waitForExistence(timeout: 4) else {
            XCTFail("the all-sources-off state must offer a Settings button (search.emptyState.settings)")
            return
        }
        guard moveFocus(off, .down, untilFrameOf: settingsButton, max: 4) else {
            XCTFail("focus never reached search.emptyState.settings — focused: \(focusedNodes(off).map(\.label)); not pressing Select blind")
            return
        }
        remote.press(.select)
        let sources = off.descendants(matching: .any)["settings_pane_sources"].firstMatch
        XCTAssertTrue(sources.waitForExistence(timeout: 6), "Select on the Settings button must land on Settings › Sources")
        pause(1)
        shot(off, "95_settings_sources")
        // Evidence: walk the pane down to the "Search Results" picker (settings.searchRowsMode),
        // never pressing Select.
        let rowsMode = off.descendants(matching: .any)["settings.searchRowsMode"].firstMatch
        for _ in 0..<24 where !hasFocusByFrame(off, rowsMode) {
            remote.press(.down)
            pause(0.5)
        }
        searchNote("95_search_results_row", rowsMode.exists ? "\(rowsMode.label) value=\(rowsMode.value ?? "-") focused=\(hasFocusByFrame(off, rowsMode))" : "absent")
        shot(off, "settings-sources-searchresults")
        XCTAssertTrue(off.state == .runningForeground)
    }

    /// B4: with the rail Always Visible, keyboard focus on Search hides the rail's pill
    /// (`rail_state … shown=0 kb=1`), a Down into the results shows it again (`shown=1 kb=0`), and Up
    /// back to the keyboard hides it again. Read from `rail_state` only; the keyboard's frame is
    /// recorded for the inset A/B (`test96b`).
    func test96RailHidesWhileTyping() throws {
        try railHidesWhileTyping(extra: [], tag: "96")
    }

    /// B4 A/B: the same walk with `-debug.railSearchInsetHold YES` (the shell keeps its reserved
    /// width; only the pill hides). Same token oracle.
    func test96bRailHidesWhileTypingInsetHold() throws {
        try railHidesWhileTyping(extra: ["-debug.railSearchInsetHold", "YES"], tag: "96b")
    }

    private func railHidesWhileTyping(extra: [String], tag: String) throws {
        let app = launchToHome(extraArguments: ["-sidebar_style", "rail", "-rail_visibility", "always"] + extra,
                               forceFreshLaunch: true, homeLayout: "stage")
        defer { _ = launchToHome(forceFreshLaunch: true) } // the style was only a launch argument
        pause(1.5)
        guard railMode(app) else {
            XCTFail("rail_state probe missing with -sidebar_style rail — the rail is not on (DEBUG build?)")
            return
        }
        typeSearch(app, "dune")
        let top = app.descendants(matching: .any)["search.topResult"].firstMatch
        _ = top.waitForExistence(timeout: 15)
        pause(1.0)
        func rs() -> String { railState(app) }
        let typing = searchPoll(4) { railToken(app, "kb") == "1" && railToken(app, "shown") == "0" }
        let kbFrame1 = app.keyboards.firstMatch.exists ? "\(app.keyboards.firstMatch.frame)" : "-"
        searchNote("\(tag)_keyboard", "\(rs()) keyboardFrame=\(kbFrame1)")
        shot(app, tag == "96" ? "rail-hidden-keyboard" : "\(tag)_rail_hidden_keyboard")
        XCTAssertTrue(typing, "keyboard focus must hide the rail: expected shown=0 kb=1 — \(rs())")

        remote.press(.down)
        let results = searchPoll(4) { railToken(app, "kb") == "0" && railToken(app, "shown") == "1" }
        searchNote("\(tag)_results", "\(rs()) focused=\(focusedNodes(app).map(\.label))")
        shot(app, "\(tag)_rail_shown_results")
        XCTAssertTrue(results, "a Down out of the keyboard must show the rail: expected shown=1 kb=0 — \(rs())")

        remote.press(.up)
        let back = searchPoll(4) { railToken(app, "kb") == "1" && railToken(app, "shown") == "0" }
        let kbFrame2 = app.keyboards.firstMatch.exists ? "\(app.keyboards.firstMatch.frame)" : "-"
        searchNote("\(tag)_keyboard_again", "\(rs()) keyboardFrame=\(kbFrame2)")
        XCTAssertTrue(back, "Up back to the keyboard must hide the rail again: expected shown=0 kb=1 — \(rs())")
        XCTAssertEqual(railToken(app, "expanded"), "0", "the rail must never expand on its own here — \(rs())")
    }

    /// The Recent Searches chips, most recent first: the buttons in the row just under the
    /// "Recent Searches" header, left to right. Empty when there is no history.
    private func recentSearchLabels(_ app: XCUIApplication) -> [String] {
        let header = app.staticTexts["Recent Searches"]
        guard header.exists else { return [] }
        let top = header.frame.maxY, bottom = header.frame.maxY + 140
        return app.buttons.allElementsBoundByIndex
            .filter { $0.frame.minY >= top && $0.frame.maxY <= bottom }
            .sorted { $0.frame.minX < $1.frame.minX }
            .map(\.label)
    }
}

// MARK: - S1 W2 (2026-10-04), carried into the H9 rail: Menu from the Search keyboard

extension NuvioTVUITests {
    /// S1 W2 (`docs/search-s1-native-search-plan-2026-10-04.md`), carried from FEAT-30's sidebar into
    /// the H9 navigation rail (P4 §3, §7.3; W2-D's canary). In Rail mode (`-sidebar_style rail`) the
    /// Search tab's system search field keeps the system tab bar alive but HIDDEN. Menu from the
    /// inline keyboard moves focus into that hidden bar, and `HiddenTabBarFocusBlocker`'s redirect
    /// opens the RAIL with an item focused instead (`rail_state … reason=hiddenBarRedirect
    /// expanded=1`). A Right press from the rail hands focus back into Search, the typed query and
    /// the inline keyboard untouched; a second Menu soon after redirects again.
    ///
    /// Never presses Menu while a rail item holds focus: a rail opened by the redirect (like one
    /// opened by Menu) takes no Menu of its own, so the system suspends the app (P4 R4). Each
    /// redirect is closed with Right.
    ///
    /// Keyboard keys never report `hasFocus` reliably on 27.0 (see `typeOnKeyboard`), so "focus is
    /// back in Search" is the rail having LOST focus plus the keyboard and the query being intact,
    /// and on 26.5 a real key-focus read and a typed character. Reaches Search through the rail by
    /// a Left from Stage Home's first card (`openTab`'s rail branch), never by Menu.
    func test93RailMenuFromSearchKeyboard() throws {
        try railMenuFromSearchKeyboard(extra: [])
    }

    /// W3 re-run A/B: test93's walk with the shell's reserved width (Always Visible's UIKit safe
    /// area on the tab controller) switched off by the DEBUG `-debug.railShellInsetOff YES` knob.
    func test93bRailMenuFromSearchKeyboardShellInsetOff() throws {
        try railMenuFromSearchKeyboard(extra: ["-debug.railShellInsetOff", "YES"])
    }

    private func railMenuFromSearchKeyboard(extra: [String]) throws {
        let query = "du"

        let app = launchToHome(extraArguments: ["-sidebar_style", "rail"] + extra, forceFreshLaunch: true, homeLayout: "stage")
        defer { _ = launchToHome(forceFreshLaunch: true) } // the style was only a launch argument
        pause(1.5)
        guard railMode(app) else {
            XCTFail("rail_state probe missing with -sidebar_style rail — the rail is not on (DEBUG build?)")
            return
        }

        func railFocused() -> Bool { railFocusedItem(app) >= 0 }
        // Polls `condition` every 0.25 s for up to `timeout` seconds.
        func waitUntil(_ timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
            let deadline = Date().addingTimeInterval(timeout)
            while Date() < deadline {
                if condition() { return true }
                pause(0.25)
            }
            return condition()
        }

        openTab(app, named: "Search")
        let field = app.searchFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 6), "Search content did not appear after selecting rail_item_Search — \(railState(app))")
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 4), "the inline keyboard must be on screen when Search opens from the rail")
        XCTAssertEqual(railToken(app, "tab"), "1", "the rail must report the Search tab — \(railState(app))")
        XCTAssertTrue(focusSearchKeyboard(app), "focus must reach the inline search keyboard before typing")
        app.typeText(query)
        pause(1)
        XCTAssertEqual(searchFieldText(app), query, "typing must reach the system search field before the Menu press")
        shot(app, "93a_search_open")

        // Menu ONCE: the hidden-tab-bar redirect must open the rail with an item focused.
        remote.press(.menu)
        pause(1.0)
        XCTAssertEqual(app.state, .runningForeground, "Menu from the search keyboard must not suspend the app (the hidden system tab bar swallowed focus and a second Menu left the app)")
        guard app.state == .runningForeground else { return }
        let railOpened = waitUntil(3) { railFocused() }
        shot(app, "93b_after_menu")
        let opened = railState(app)
        guard railOpened else {
            XCTFail("Menu from the search keyboard must open the rail (S1 hidden-tab-bar redirect): no rail item holds focus after one Menu press — \(opened)")
            return
        }
        XCTAssertTrue(opened.contains("reason=hiddenBarRedirect"), "the rail must say the hidden-bar redirect opened it — \(opened)")
        XCTAssertTrue(opened.contains("expanded=1"), "the redirect must expand the rail — \(opened)")

        // Right ONCE: focus must leave the rail back into Search, query and keyboard intact.
        remote.press(.right)
        pause(1.0)
        let leftRail = waitUntil(3) { !railFocused() && railToken(app, "expanded") == "0" }
        shot(app, "93c_after_right")
        XCTAssertTrue(leftRail, "Right from the rail must hand focus back into Search: the rail still holds focus 3 s after the press — \(railState(app))")
        XCTAssertTrue(app.keyboards.firstMatch.exists, "the inline keyboard must be back on screen after Right out of the rail")
        XCTAssertEqual(searchFieldText(app), query, "the typed query must survive the Menu / Right round trip")
        XCTAssertEqual(app.state, .runningForeground, "the app must still be in the foreground after the Menu / Right round trip")
        // "No rail item focused" alone would also pass with focus nowhere, and the hand-off's
        // fallback can re-arm the rail after the first sample: settle past its last check (2.5 s on
        // Search, `SidebarHandOffLadder`), then read real key focus (26.5) and type.
        pause(3.0)
        XCTAssertFalse(railFocused(), "the rail must not take focus back after the hand-off settles — \(railState(app))")
        if ProcessInfo.processInfo.operatingSystemVersion.majorVersion < 27 {
            XCTAssertTrue(searchKeyboardHasFocus(app), "Right must land focus on a key of the search keyboard")
        }
        app.typeText("n")
        pause(1)
        XCTAssertEqual(searchFieldText(app), query + "n", "Right must land focus back in the search keyboard: typing after it must reach the field")

        // A SECOND Menu: the redirect must fire again (a successful redirect never suppresses the
        // next; `StrandedRescueGuardTests` pins the timing).
        pause(0.5)
        remote.press(.menu)
        pause(1.0)
        XCTAssertEqual(app.state, .runningForeground, "a second Menu from the search keyboard must not suspend the app")
        guard app.state == .runningForeground else { return }
        XCTAssertTrue(waitUntil(3) { railFocused() }, "a second Menu from the search keyboard must open the rail again — \(railState(app))")
        XCTAssertTrue(railState(app).contains("reason=hiddenBarRedirect"), "the second opening must be the redirect too — \(railState(app))")
        shot(app, "93d_second_menu")
        remote.press(.right)
        pause(1.5)
    }
}

// MARK: - Home Stage & Strip W3 (2026-10-05): P2 legs — Home Screen settings, ambient wash, folder Rows page

/// Spec P2 §4.3 (`docs/research/home-stage-strip-spec-P2-ambient-collections-settings.md`), the
/// test100–test108 block. Every Stage leg passes `-home_layout stage` explicitly (through
/// `launchToHome(homeLayout:)`) so a value an interrupted picker flip stored cannot leak in; the
/// only exception is test101, which flips the picker itself and must not shadow it.
///
/// Oracles are the DEBUG readouts, never frames of moving things (XCUITest frames ignore SwiftUI
/// offsets, scale and opacity):
///   - `debug_stage` / `debug_stage_folder`: `phase= shown= pending= swaps= maxLive= stageH= stripH=
///     P= fits= rest= row= fitem= disp=` (Home's stage / the folder page's own stage);
///   - `folder_rows_state`: `mode=rows rows= removed= row= tab= docked= disp= state=`;
///   - `debug_wash` / `debug_wash_folder`: `on= oled= id= gen= shown= late= lum= ms=`;
///   - the Tab Bar Geometry blob (`tab_bar_state_probe_blob`, Settings › Developer).
///
/// `maxLive` is a process-wide high-water mark of live stage text blocks: Home's stage alone reads
/// 1, and a folder page pushed over Home adds its own block, so the folder page's "never two titles"
/// bound is 2 (one per stage), never 3.
extension NuvioTVUITests {

    // MARK: Helpers

    private static let folderRowsFolderId = "nuvio-folder://zzfolderrows-collection/zzfolderrows-folder"
    private static let folderRowsFolderIdentity = "nuvio.folder:nuvio-folder://zzfolderrows-collection/zzfolderrows-folder"
    private static let folderRowsFolderTitle = "ZZFolderRowsFolder"

    private func tok(_ line: String, _ key: String) -> String? {
        Self.probeToken(line, key: key)
    }

    /// A DEBUG readout's label by identifier, "" when it is not in the tree. Matched across every
    /// element type, as the Stage evidence harnesses do.
    private func stageProbeLabel(_ app: XCUIApplication, _ identifier: String) -> String {
        let element = app.descendants(matching: .any)[identifier].firstMatch
        return element.exists ? element.label : ""
    }

    /// Polls `condition` every `step` seconds for up to `timeout` seconds.
    private func pollUntil(_ timeout: TimeInterval, step: TimeInterval = 0.25, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return true }
            pause(step)
        }
        return condition()
    }

    /// A system tab bar button holds focus (Tabs mode).
    private func tabBarHasFocus(_ app: XCUIApplication) -> Bool {
        ["Home", "Search", "Library", "Add-ons", "Settings", "Profile"].contains { app.buttons[$0].exists && app.buttons[$0].hasFocus }
    }

    /// Stage Home in Tabs mode lands focus on the tab bar after the profile pick (Gate 1 finding 1);
    /// the first Down enters the strip.
    @discardableResult
    private func enterStageStrip(_ app: XCUIApplication) -> Bool {
        for _ in 0..<3 where tabBarHasFocus(app) {
            remote.press(.down)
            pause(1.5)
        }
        return !tabBarHasFocus(app)
    }

    /// A Detail page is up: the Cinematic hero, or the Classic action row.
    private func detailPageUp(_ app: XCUIApplication) -> Bool {
        app.descendants(matching: .any)["detail_hero"].exists
            || ["Mark Watched", "Watched", "Add to Library", "In Library"].contains { app.buttons[$0].exists }
    }

    /// Stage Home seeded with the P2 folder fixture (`folderRowsSeedJson`). Trailers off and no
    /// Upcoming row keep the walk deterministic; `-folder_layout_grid ""` shadows any stored Grid
    /// choice (`shadowGridChoice: false` is kept for a leg that wants the stored choices live).
    private func launchStageWithFolderRows(extraArguments: [String] = [], shadowGridChoice: Bool = true) -> XCUIApplication {
        var arguments = ["-debug.homeScrollProbe", "YES", "-inline_trailers_enabled", "NO",
                         "-home_upcoming_row_enabled", "NO",
                         "-debug.trailerProbe", "YES", "-debug.trailerForceNoTrailer", "YES"]
        if shadowGridChoice { arguments += ["-folder_layout_grid", ""] }
        // BUG-221 guard (2026-10-23): the folder legs run with Card Depth ON (master + every
        // surface, DEBUG launch override, never written or synced). The W3-13 raster-cache overlay
        // crashed these legs 8 / 8 when an earlier leg had left the synced setting on.
        arguments += ["-debug.cardDepthOn", "YES"]
        return launchToHomeWithSeededCollections(Self.folderRowsSeedJson, extraArguments: arguments + extraArguments,
                                                 homeLayout: "stage")
    }

    /// From Stage Home's tab bar, Down until the strip reports the seeded folder tile
    /// (`debug_stage fitem=nuvio-folder://zzfolderrows…`). The fixture pins its collection to the
    /// top, so the folder tile is the strip's first card.
    private func focusSeededFolderTile(_ app: XCUIApplication) -> Bool {
        func fitem() -> String { tok(stageProbeLabel(app, "debug_stage"), "fitem") ?? "" }
        if fitem() == Self.folderRowsFolderId, !tabBarHasFocus(app) { return true }
        for _ in 0..<4 {
            remote.press(.down)
            if pollUntil(2.0, { fitem() == Self.folderRowsFolderId }) { return true }
        }
        return false
    }

    /// Select on the focused folder tile, then wait for the Rows page to settle on row 0
    /// (`folder_rows_state … state=rows row=0`, the initial focus, P2 §2.3). Returns the readout
    /// (settled or not), or nil when the page never appeared.
    private func openSeededFolderRowsPage(_ app: XCUIApplication) -> String? {
        // ui-legs: Select only while the strip reports the seeded folder tile focused (read here).
        guard pressIfVerified(app, "seeded_folder_tile", when: {
            tok(stageProbeLabel(app, "debug_stage"), "fitem") == Self.folderRowsFolderId && !tabBarHasFocus(app)
        }) else { return nil }
        _ = pollUntil(15, step: 0.5) {
            let line = stageProbeLabel(app, "folder_rows_state")
            return tok(line, "state") == "rows" && tok(line, "row") == "0"
        }
        let line = stageProbeLabel(app, "folder_rows_state")
        return line.isEmpty ? nil : line
    }

    /// The label of a row heading at the top of the strip: a section-title-sized staticText whose
    /// top sits within 60 pt below `stripTop` (the stage height). nil when none is found.
    private func stripHeadingLabel(_ app: XCUIApplication, stripTop: CGFloat) -> String? {
        guard let root = try? app.snapshot() else { return nil }
        var found: String?
        func walk(_ node: XCUIElementSnapshot) {
            guard found == nil else { return }
            let frame = node.frame
            if node.elementType == .staticText, !node.label.isEmpty,
               !node.identifier.hasPrefix("debug_"), !node.label.hasPrefix("debug_"),
               frame.height >= 24, frame.height <= 80, frame.width >= 40,
               frame.minY >= stripTop - 10, frame.minY <= stripTop + 60 {
                found = node.label
                return
            }
            node.children.forEach(walk)
        }
        walk(root)
        return found
    }

    /// Selects `option` in the system Menu that a Select on the focused row opens (a
    /// `SettingsPickerRow`, or the folder Edit menu, whose Layout `Picker` can surface its options
    /// inline or behind a nested `submenu` row). Throws `XCTSkip` when the runtime never publishes
    /// the option as a focusable button — a known soft spot (PinnedRowSettleRegimeTests' Poster
    /// Size leg) — after closing the menu with Menu, so nothing was changed.
    /// `rowFocused` (harness-w4) replaces the default row read for a caller whose row title is the
    /// prefix of another row's ("Edge" / "Edge Coverage"), where a prefix match cannot tell them apart.
    private func chooseMenuOption(_ app: XCUIApplication, _ option: String, submenu: String? = nil, what: String,
                                  onRow rowTitle: String, rowFocused: (() -> Bool)? = nil) throws {
        // ui-legs: the menu opens only from the row it belongs to, read focused here (its Cell's
        // composed label, or the explainer, which names the focused row).
        try pressVerified(app, "menu_row_\(rowTitle)", when: {
            if let rowFocused { return rowFocused() }
            let explainer = app.staticTexts["settings_explainer_title"]
            return focusedNodes(app).contains { $0.label.hasPrefix(rowTitle) }
                || (explainer.exists && explainer.label == rowTitle)
        })
        pause(1.2)
        // A tvOS `Menu`'s options surface as buttons on some runtimes and as menu items or cells on
        // others: take the first type that has the label.
        func menuElement(_ label: String) -> XCUIElement {
            let candidates = [app.collectionViews.otherElements[label], app.buttons[label],
                              app.menuItems[label], app.cells[label]]
            for candidate in candidates where candidate.exists {
                return candidate
            }
            return app.collectionViews.otherElements[label]
        }
        func waitForMenuElement(_ label: String, timeout: TimeInterval) -> XCUIElement? {
            let deadline = Date().addingTimeInterval(timeout)
            repeat {
                let element = menuElement(label)
                if element.exists { return element }
                pause(0.25)
            } while Date() < deadline
            return nil
        }
        var target = waitForMenuElement(option, timeout: 3)
        if target == nil, let submenu, let nested = waitForMenuElement(submenu, timeout: 2) {
            if !moveFocus(app, .down, untilFrameOf: nested, max: 5) { _ = moveFocus(app, .up, untilFrameOf: nested, max: 5) }
            if hasFocusByFrame(app, nested) {
                remote.press(.select)
                pause(1.0)
            }
            target = waitForMenuElement(option, timeout: 3)
        }
        guard let target else {
            // What the open menu looks like on this runtime, for the next fix.
            let tree = XCTAttachment(string: app.debugDescription)
            tree.name = "menu-tree-\(option)"
            tree.lifetime = .keepAlways
            add(tree)
            remote.press(.menu)
            pause(1.0)
            throw XCTSkip("\(what): the menu never exposed a '\(option)' option as a button, menu item or cell on this runtime — nothing was changed")
        }
        if !hasFocusByFrame(app, target), !moveFocus(app, .down, untilFrameOf: target, max: 5) {
            _ = moveFocus(app, .up, untilFrameOf: target, max: 5)
        }
        guard hasFocusByFrame(app, target) else {
            remote.press(.menu)
            pause(1.0)
            throw XCTSkip("\(what): the menu's '\(option)' option would not take focus — nothing was changed")
        }
        remote.press(.select)
        pause(2.0)
    }

    /// Whether the Settings picker row `title` shows `value`: the row's Menu keeps `LabeledContent`
    /// (title + value), so the value surfaces as the element's `.value`, in a Cell's composed
    /// "Title, …, Value" label, or as its own staticText.
    private func pickerRowShows(_ app: XCUIApplication, title: String, value: String) -> Bool {
        let rows = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label BEGINSWITH %@", title))
            .allElementsBoundByIndex
        for row in rows {
            if (row.value as? String) == value { return true }
            if row.label.hasSuffix(", \(value)") || row.label.contains(", \(value),") { return true }
        }
        return app.staticTexts[value].exists
    }

    /// Walks the Home Screen pane from its first row with Down, collecting each row title the
    /// explainer names (the focused row's own title, FEAT-50), until "Catalogs" or 20 presses.
    /// `checks` are (row, value) pairs read while that row holds focus. Precondition: the pane was
    /// just pushed (focus on its first row).
    private func walkHomeScreenRows(_ app: XCUIApplication, checks: [(title: String, value: String)]) -> (titles: [String], valueSeen: [String: Bool]) {
        let explainer = app.staticTexts["settings_explainer_title"]
        func current() -> String { explainer.exists ? explainer.label : "" }
        var title = current()
        for _ in 0..<12 where title.isEmpty || title == "Home Screen" {
            pause(0.25)
            title = current()
        }
        var titles: [String] = []
        var valueSeen: [String: Bool] = [:]
        for _ in 0..<20 {
            title = current()
            if !title.isEmpty, titles.last != title {
                titles.append(title)
                for check in checks where check.title == title {
                    valueSeen[title] = pickerRowShows(app, title: check.title, value: check.value)
                }
            }
            if title == "Catalogs" { break }
            remote.press(.down)
            var next = current()
            for _ in 0..<8 where next == title {
                pause(0.2)
                next = current()
            }
        }
        return (titles, valueSeen)
    }

    /// Settings › Developer's Tab Bar Geometry blob (`tab_bar_state_probe_blob`, the persisted
    /// chronological buffer), walked to with Down. Empty when it never rendered.
    private func readTabBarProbeLines(_ app: XCUIApplication, tag: String) -> [String] {
        XCTAssertTrue(openDeveloper(app), "Settings › Developer pane did not open")
        pause(1.0)
        var blob = probeBlobLabel(app, identifier: "tab_bar_state_probe_blob") ?? ""
        for _ in 0..<30 where blob.isEmpty {
            remote.press(.down)
            pause(0.5)
            blob = probeBlobLabel(app, identifier: "tab_bar_state_probe_blob") ?? ""
        }
        let attachment = XCTAttachment(string: blob)
        attachment.name = "\(tag)_tab_bar_probe_lines"
        attachment.lifetime = .keepAlways
        add(attachment)
        return blob.split(separator: "\n").map(String.init).filter { !$0.isEmpty }
    }

    /// The "never half shown at rest" rule over Tab Bar Geometry lines (T1/BUG-66's `st=` field,
    /// sampled at every crossing and on a 2 s tick that drops repeats). A `st=part` line is a
    /// mid-glide sample only if a non-`part` line follows it within 2.6 s: a bar that RESTED half
    /// shown logs one `part` line and then nothing until the next press (the tick drops repeats).
    /// Returns the offending lines.
    private func tabBarRestsHalfShown(_ lines: [String]) -> [String] {
        func stamp(_ line: String) -> Int? {
            guard let range = line.range(of: "ms ") else { return nil }
            return Int(line[line.startIndex..<range.lowerBound])
        }
        let samples = lines.filter { stamp($0) != nil && !$0.contains("NOT-FOUND") }
        var offenders: [String] = []
        for (index, line) in samples.enumerated() where tok(line, "st") == "part" {
            guard let at = stamp(line) else { continue }
            let settled = samples[(index + 1)...].contains { later in
                guard let t = stamp(later) else { return false }
                return t - at <= 2600 && tok(later, "st") != "part"
            }
            if !settled { offenders.append(line) }
        }
        return offenders
    }

    // MARK: test100–test103: Home Screen settings and the ambient wash

    /// P2 §4.3 test100: in Stage the Home Screen pane opens on Home Layout (value Stage), offers
    /// Ambient Background, labels Trailer Location Background / In Row, and hides the four
    /// Classic-hero rows and the Classic fallback captions; in Classic it shows Show Hero, drops
    /// Ambient Background and reads Trailer Location as Hero.
    func test100StageHomeScreenSettingsRows() throws {
        let trailerArguments = ["-inline_trailers_enabled", "YES", "-trailer_playback_location", "hero"]
        let stage = launchToHome(extraArguments: trailerArguments, forceFreshLaunch: true, homeLayout: "stage")
        XCTAssertTrue(openSettingsCategory(stage, named: "Home Screen"), "Settings › Home Screen pane did not open (Stage)")
        let stageWalk = walkHomeScreenRows(stage, checks: [("Home Layout", "Stage"), ("Trailer Location", "Background")])
        shot(stage, "100a_stage_pane_end")
        let stageTitles = stageWalk.titles
        add(XCTAttachment(string: "Stage rows: \(stageTitles)"))
        XCTAssertEqual(stageTitles.first, "Home Layout", "Stage: the pane's first row must be Home Layout — rows: \(stageTitles)")
        XCTAssertEqual(stageWalk.valueSeen["Home Layout"], true, "Stage: Home Layout must read Stage")
        for expected in ["Ambient Background", "Upcoming Episodes", "Trailers on Focus", "Trailer Location",
                         "Trailer Start Delay", "Show Catalog Type in Titles", "Catalogs"] {
            XCTAssertTrue(stageTitles.contains(expected), "Stage: the walk never reached '\(expected)' — rows: \(stageTitles)")
        }
        XCTAssertEqual(stageWalk.valueSeen["Trailer Location"], true, "Stage: Trailer Location must read Background for the stored \"hero\"")
        for hidden in ["Show Hero", "Nuvio-Style Hero", "Hero Sources", "Autoplay Hero Trailer"] {
            XCTAssertFalse(stageTitles.contains(hidden), "Stage: '\(hidden)' configures Classic's banner and must be hidden — rows: \(stageTitles)")
        }
        XCTAssertFalse(stage.staticTexts["In the classic hero layout, trailers play in the poster."].exists,
                       "Stage: the Classic fallback caption must not render")
        XCTAssertFalse(stage.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", "Hero needs a hero source")).firstMatch.exists,
                       "Stage: the Classic hero-source caption must not render")

        let classic = launchToHome(extraArguments: trailerArguments, forceFreshLaunch: true, homeLayout: "classic")
        XCTAssertTrue(openSettingsCategory(classic, named: "Home Screen"), "Settings › Home Screen pane did not open (Classic)")
        let classicWalk = walkHomeScreenRows(classic, checks: [("Home Layout", "Classic"), ("Trailer Location", "Hero")])
        shot(classic, "100b_classic_pane_end")
        let classicTitles = classicWalk.titles
        add(XCTAttachment(string: "Classic rows: \(classicTitles)"))
        XCTAssertEqual(classicTitles.first, "Home Layout", "Classic: the pane's first row must be Home Layout — rows: \(classicTitles)")
        XCTAssertEqual(classicWalk.valueSeen["Home Layout"], true, "Classic: Home Layout must read Classic")
        XCTAssertTrue(classicTitles.contains("Show Hero"), "Classic: Show Hero must be offered — rows: \(classicTitles)")
        XCTAssertFalse(classicTitles.contains("Ambient Background"), "Classic: Ambient Background is Stage only — rows: \(classicTitles)")
        XCTAssertEqual(classicWalk.valueSeen["Trailer Location"], true, "Classic: Trailer Location must keep its Hero wording")
    }

    /// P2 §4.3 test101: the Home Layout picker is live. No `-home_layout`, so the picker's write is
    /// not shadowed by the argument domain. Classic → Home shows the Classic hero and no stage;
    /// Stage → the stage is back. The persisted choice is put back to Stage on every exit.
    func test101HomeLayoutPickerIsLive() throws {
        let app = launchToHome(forceFreshLaunch: true, homeLayout: nil)
        var stageRestored = false
        defer {
            if !stageRestored, openSettingsCategory(app, named: "Home Screen") {
                _ = try? chooseMenuOption(app, "Stage", what: "test101 restore", onRow: "Home Layout")
            }
        }
        XCTAssertTrue(openSettingsCategory(app, named: "Home Screen"), "Settings › Home Screen pane did not open")
        let explainer = app.staticTexts["settings_explainer_title"]
        XCTAssertTrue(pollUntil(3) { explainer.exists && explainer.label == "Home Layout" },
                      "the pane must open on the Home Layout row")
        try chooseMenuOption(app, "Classic", what: "Home Layout picker", onRow: "Home Layout")
        shot(app, "101a_picked_classic")
        XCTAssertTrue(pollUntil(3) { explainer.exists && explainer.label == "Home Layout" },
                      "after the pick focus must still be on Home Layout — explainer: \(explainer.exists ? explainer.label : "-")")
        XCTAssertTrue(pickerRowShows(app, title: "Home Layout", value: "Classic"), "Home Layout must read Classic after the pick")
        XCTAssertFalse(app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH %@", "Ambient Background")).firstMatch.exists,
                       "Ambient Background is Stage only and must leave the pane once Classic is picked")

        openTab(app, named: "Home")
        pause(3)
        XCTAssertTrue(app.staticTexts["debug_hero"].waitForExistence(timeout: 8), "Home did not come up after picking Classic")
        XCTAssertTrue(pollUntil(5) { !self.stageHomeMounted(app) }, "Classic picked: Home must not mount the stage (debug_stage)")
        shot(app, "101b_home_classic")

        XCTAssertTrue(openSettingsCategory(app, named: "Home Screen"), "Settings › Home Screen pane did not reopen")
        try chooseMenuOption(app, "Stage", what: "Home Layout picker", onRow: "Home Layout")
        stageRestored = true
        openTab(app, named: "Home")
        pause(3)
        XCTAssertTrue(pollUntil(8) { self.stageHomeMounted(app) }, "Stage picked: Home must mount the stage again")
        shot(app, "101c_home_stage")
    }

    /// P2 §4.3 test102: the ambient wash fills the left gutter with the focused title's colours,
    /// and switched off (`-home_ambient_background NO`) the gutter is the theme background. The
    /// wash's own readout must agree with the stage (`debug_wash id=` = `debug_stage disp=`).
    func test102AmbientWashOnOff() throws {
        let base = ["-debug.homeScrollProbe", "YES", "-inline_trailers_enabled", "NO", "-home_upcoming_row_enabled", "NO"]
        let gutter = CGRect(x: 4, y: 600, width: 26, height: 400)

        let on = launchToHome(extraArguments: base, forceFreshLaunch: true, homeLayout: "stage")
        enterStageStrip(on)
        remote.press(.down)
        pause(2.5)
        let onWash = stageProbeLabel(on, "debug_wash")
        let onStage = stageProbeLabel(on, "debug_stage")
        shot(on, "102a_wash_on")
        let onImage = XCUIScreen.main.screenshot().image
        let onRGB = try meanRGB(in: onImage, pointRect: gutter, windowSize: on.frame.size)
        XCTAssertEqual(tok(onWash, "on"), "1", "the wash must be on by default: \(onWash)")
        XCTAssertEqual(tok(onWash, "shown"), "1", "the wash must be showing after a rest: \(onWash)")
        XCTAssertEqual(tok(onWash, "id"), tok(onStage, "disp"), "the wash must show the title the stage displays — wash: \(onWash) | stage: \(onStage)")

        let off = launchToHome(extraArguments: base + ["-home_ambient_background", "NO"], forceFreshLaunch: true, homeLayout: "stage")
        enterStageStrip(off)
        remote.press(.down)
        pause(2.5)
        let offWash = stageProbeLabel(off, "debug_wash")
        shot(off, "102b_wash_off")
        let offImage = XCUIScreen.main.screenshot().image
        let offRGB = try meanRGB(in: offImage, pointRect: gutter, windowSize: off.frame.size)
        XCTAssertEqual(tok(offWash, "on"), "0", "-home_ambient_background NO must switch the wash off: \(offWash)")
        XCTAssertEqual(tok(offWash, "shown"), "0", "a switched-off wash shows nothing: \(offWash)")
        add(XCTAttachment(string: "gutter mean RGB on=\(onRGB) off=\(offRGB) washOn=\(onWash) washOff=\(offWash)"))

        // The theme background: 0x0D0D0D, or pure black with OLED True Black (the readout says).
        let background = tok(offWash, "oled") == "1" ? 0.0 : 13.0 / 255.0
        let tolerance = 3.0 / 255.0
        XCTAssertEqual(offRGB.0, background, accuracy: tolerance, "wash off: the left gutter must be the theme background (red)")
        XCTAssertEqual(offRGB.1, background, accuracy: tolerance, "wash off: the left gutter must be the theme background (green)")
        XCTAssertEqual(offRGB.2, background, accuracy: tolerance, "wash off: the left gutter must be the theme background (blue)")
        if let luma = Double(tok(onWash, "lum") ?? ""), luma < 0.03 {
            throw XCTSkip("the focused title's wash is near black (lum=\(luma)) — no visible difference to measure against the plain background")
        }
        let delta = max(abs(onRGB.0 - offRGB.0), abs(onRGB.1 - offRGB.1), abs(onRGB.2 - offRGB.2))
        XCTAssertGreaterThanOrEqual(delta, 8.0 / 255.0, "wash on: the left gutter must differ from the plain background by ≥ 8/255 in a channel (on=\(onRGB) off=\(offRGB))")
    }

    /// P2 §4.3 test103: the wash follows the stage swap and never runs ahead of it. Two Rights in
    /// quick succession make one swap (the first title never shows); the wash's generation rises by
    /// exactly one, and in no sample does the wash show the new title before the stage does.
    func test103AmbientWashFollowsSwap() throws {
        let app = launchToHome(extraArguments: ["-debug.homeScrollProbe", "YES", "-inline_trailers_enabled", "NO",
                                                "-home_upcoming_row_enabled", "NO"],
                               forceFreshLaunch: true, homeLayout: "stage")
        enterStageStrip(app)
        remote.press(.down)
        pause(3.0)
        let startWash = stageProbeLabel(app, "debug_wash")
        let startStage = stageProbeLabel(app, "debug_stage")
        guard tok(startWash, "on") == "1", let gen0 = Int(tok(startWash, "gen") ?? "") else {
            XCTFail("debug_wash missing or off at the start: '\(startWash)'")
            return
        }
        let startDisp = tok(startStage, "disp") ?? "-"
        remote.press(.right)
        remote.press(.right)
        // One snapshot per sample, so the wash and the stage describe the same instant.
        var samples: [(wash: String, disp: String)] = []
        let deadline = Date().addingTimeInterval(2.5)
        while Date() < deadline {
            if let root = try? app.snapshot() {
                var wash = "", stage = ""
                func walk(_ node: XCUIElementSnapshot) {
                    if node.identifier == "debug_wash" { wash = node.label }
                    if node.identifier == "debug_stage" { stage = node.label }
                    node.children.forEach(walk)
                }
                walk(root)
                samples.append((wash: tok(wash, "id") ?? "-", disp: tok(stage, "disp") ?? "-"))
            }
            pause(0.05)
        }
        pause(1.0)
        let endWash = stageProbeLabel(app, "debug_wash")
        let endStage = stageProbeLabel(app, "debug_stage")
        let target = tok(endStage, "disp") ?? "-"
        add(XCTAttachment(string: "start disp=\(startDisp) end disp=\(target) samples(wash|disp)=\(samples.map { "\($0.wash)|\($0.disp)" })"))
        guard target != startDisp else {
            throw XCTSkip("the two Rights did not change the stage's title (end disp \(target)) — the row has fewer than three titles here")
        }
        XCTAssertEqual(Int(tok(endWash, "gen") ?? ""), gen0 + 1, "two quick Rights are one swap: the wash generation must rise by exactly one (\(startWash) → \(endWash))")
        let firstWash = samples.firstIndex { $0.wash == target }
        let firstDisp = samples.firstIndex { $0.disp == target }
        if let firstWash {
            XCTAssertNotNil(firstDisp, "the wash showed \(target) while the stage never displayed it in the window")
            if let firstDisp {
                XCTAssertGreaterThanOrEqual(firstWash, firstDisp, "the wash showed the new title before the stage did (sample \(firstWash) vs \(firstDisp))")
            }
        }
        XCTAssertEqual(tok(endWash, "id"), target, "end state: the wash must show the stage's title — \(endWash)")
        if let fitem = tok(endStage, "fitem"), fitem != "-" {
            XCTAssertTrue(target.hasSuffix(":" + fitem), "end state: the stage must show the focused title (disp \(target), fitem \(fitem))")
        }
    }

    // MARK: test104–test108: the folder Rows page

    /// P2 §4.3 test104: a folder opened from Stage Home is a stage-and-strip page — one row per
    /// source (All omitted), the failed source removed, the folder on the stage and its title docked
    /// until the first move, then the stage follows focus for good and the title never re-docks
    /// (Q1). Also: one page per Down, and Up returns to the card a row was left on (per-row memory).
    func test104FolderRowsPage() throws {
        let app = launchStageWithFolderRows()
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        guard focusSeededFolderTile(app) else {
            throw XCTSkip("the seeded folder tile never took focus on Stage Home (debug_stage: \(stageProbeLabel(app, "debug_stage"))) — the collections seed is refused on a signed-in account")
        }
        let homeStage = stageProbeLabel(app, "debug_stage")
        XCTAssertLessThanOrEqual(Int(tok(homeStage, "maxLive") ?? "") ?? 99, 1, "Home's stage must never hold two titles: \(homeStage)")
        guard let opened = openSeededFolderRowsPage(app) else {
            XCTFail("the folder Rows page never appeared (folder_rows_state missing) after Select on the folder tile")
            return
        }
        shot(app, "104a_folder_open")
        let openStage = stageProbeLabel(app, "debug_stage_folder")
        add(XCTAttachment(string: "open: \(opened) | \(openStage)"))
        XCTAssertEqual(tok(opened, "mode"), "rows", "Stage opens a folder as the Rows page: \(opened)")
        XCTAssertEqual(tok(opened, "state"), "rows", "\(opened)")
        XCTAssertEqual(tok(opened, "rows"), "3", "three loaded sources make three rows (All omitted): \(opened)")
        XCTAssertEqual(tok(opened, "removed"), "1", "the missing add-on's failed row is removed while nothing below it was visited: \(opened)")
        XCTAssertEqual(tok(opened, "row"), "0", "the page opens on its first row: \(opened)")
        XCTAssertEqual(tok(opened, "tab"), "1", "row 0 is the first source tab (tab 0 is All, omitted): \(opened)")
        XCTAssertEqual(tok(opened, "docked"), "1", "the folder title is docked in the stage until the first move (Q1): \(opened)")
        // FEAT-70 (rc4 verdict): the initial landing seeds the stage with row 0's first item (the
        // folder intro shows only until then) while the folder title stays docked.
        XCTAssertNotEqual(tok(openStage, "fitem"), "-", "the initial landing must seed the stage with row 0's first item (FEAT-70): \(openStage)")
        XCTAssertTrue(pollUntil(4, step: 0.25) {
            self.tok(self.stageProbeLabel(app, "folder_rows_state"), "disp") != Self.folderRowsFolderIdentity
        }, "the stage must leave the folder intro for row 0's first item once the row lands (FEAT-70): \(stageProbeLabel(app, "folder_rows_state"))")
        XCTAssertEqual(tok(stageProbeLabel(app, "folder_rows_state"), "docked"), "1", "the folder title stays docked until the first move (FEAT-70)")
        let logo = app.descendants(matching: .any)["folder_stage_logo"].firstMatch
        XCTAssertTrue(logo.waitForExistence(timeout: 4), "folder_stage_logo is missing")
        XCTAssertTrue(logo.staticTexts[Self.folderRowsFolderTitle].exists, "the folder's title must be a staticText inside folder_stage_logo")
        XCTAssertFalse(app.staticTexts["All"].exists, "the Rows page omits the All tab")

        // The first move: Down pages to row 1 and the title rises at once.
        remote.press(.down)
        var downLine = ""
        let paged = pollUntil(1.0, step: 0.05) {
            downLine = stageProbeLabel(app, "folder_rows_state")
            return tok(downLine, "row") == "1" && tok(downLine, "docked") == "0"
        }
        XCTAssertTrue(paged, "one Down must reach row 1 and undock the folder title within ~0.6 s (Q1): \(downLine)")
        var followStage = ""
        let followed = pollUntil(2.0, step: 0.1) {
            followStage = stageProbeLabel(app, "debug_stage_folder")
            guard let fitem = tok(followStage, "fitem"), fitem != "-", let disp = tok(followStage, "disp") else { return false }
            return disp.hasSuffix(":" + fitem)
        }
        XCTAssertTrue(followed, "after the first move the stage must show the focused card within 1.5 s: \(followStage)")
        pause(1.2)
        let rested = stageProbeLabel(app, "folder_rows_state")
        XCTAssertEqual(tok(rested, "row"), "1", "one Down must page exactly one row: \(rested)")
        XCTAssertTrue(logo.staticTexts[Self.folderRowsFolderTitle].exists, "the folder title must stay in the tree once it has risen (title always visible)")
        shot(app, "104b_row1")

        // Up: the stage follows row 0's card and the title stays compact (no re-dock, Q1).
        remote.press(.up)
        var samples: [String] = []
        let upDeadline = Date().addingTimeInterval(2.0)
        while Date() < upDeadline {
            samples.append(stageProbeLabel(app, "folder_rows_state"))
            pause(0.05)
        }
        add(XCTAttachment(string: "after Up: \(samples)"))
        XCTAssertTrue(samples.allSatisfy { tok($0, "docked") == "0" }, "the folder title must never re-dock once it has risen (Q1): \(samples)")
        XCTAssertFalse(samples.contains { tok($0, "disp") == Self.folderRowsFolderIdentity }, "back at row 0 the stage must follow the focused card, never return to the folder: \(samples)")
        let upLine = samples.last ?? ""
        XCTAssertEqual(tok(upLine, "row"), "0", "Up must return to row 0: \(upLine)")
        let upStage = stageProbeLabel(app, "debug_stage_folder")
        if let fitem = tok(upStage, "fitem"), fitem != "-", let disp = tok(upStage, "disp") {
            XCTAssertTrue(disp.hasSuffix(":" + fitem), "at row 0 the stage must show row 0's focused card: \(upStage)")
        }
        // One stage per page: Home's and this page's text blocks, never a third.
        XCTAssertLessThanOrEqual(Int(tok(upStage, "maxLive") ?? "") ?? 99, 2, "two titles in one stage at once: \(upStage)")
        let wash = stageProbeLabel(app, "debug_wash_folder")
        if tok(wash, "on") == "1" {
            XCTAssertEqual(tok(wash, "shown"), "1", "the folder page's wash must be showing: \(wash)")
        }

        // Per-row memory: leave row 0 on its third card, page Down, Up → the same card.
        remote.press(.right)
        pause(1.0)
        remote.press(.right)
        pause(2.0)
        let remembered = tok(stageProbeLabel(app, "debug_stage_folder"), "fitem") ?? "-"
        remote.press(.down)
        pause(2.5)
        remote.press(.up)
        pause(2.5)
        let back = stageProbeLabel(app, "debug_stage_folder")
        XCTAssertEqual(tok(stageProbeLabel(app, "folder_rows_state"), "row"), "0", "Up must return to row 0")
        XCTAssertEqual(tok(back, "fitem"), remembered, "Up must land on the card row 0 was left on (per-row memory): \(back)")
        shot(app, "104c_memory")
    }

    /// FEAT-71 (Batch B, B7): the Layout picker left the folder page's band for Settings › Home
    /// Screen › Collections Layout (device-local `folder_layout_default`). The setting is driven
    /// through its launch argument (the argument domain shadows the stored value, as the other
    /// device-local keys do in these legs): Grid opens the seeded folder as today's grid with its
    /// chips, Rows (the default) opens the strip, and the band no longer offers a Layout entry.
    func test105FolderRowsDefaultLayoutSetting() throws {
        func gridShowing(_ app: XCUIApplication) -> Bool { app.descendants(matching: .any)["folder_header_state"].exists }
        func rowsShowing(_ app: XCUIApplication) -> Bool { !stageProbeLabel(app, "folder_rows_state").isEmpty }

        let grid = launchStageWithFolderRows(extraArguments: ["-folder_layout_default", "grid"])
        guard focusSeededFolderTile(grid) else {
            throw XCTSkip("the seeded folder tile never took focus on Stage Home — the collections seed is refused on a signed-in account")
        }
        remote.press(.select)
        XCTAssertTrue(pollUntil(15, step: 0.5) { gridShowing(grid) || rowsShowing(grid) }, "the folder page never appeared")
        pause(2.0)
        shot(grid, "105a_default_grid")
        XCTAssertTrue(gridShowing(grid), "Collections Layout = Grid must open the folder as the grid (folder_header_state)")
        XCTAssertTrue(grid.buttons["All"].exists, "the grid's chips must be there, All included")
        XCTAssertFalse(rowsShowing(grid), "folder_rows_state must not be mounted on the grid")
        XCTAssertFalse(grid.descendants(matching: .any)["Layout"].exists, "the band must not offer a Layout entry any more")

        let rows = launchStageWithFolderRows(extraArguments: ["-folder_layout_default", "rows"])
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        guard focusSeededFolderTile(rows) else {
            throw XCTSkip("the seeded folder tile never took focus on the second launch")
        }
        remote.press(.select)
        XCTAssertTrue(pollUntil(15, step: 0.5) { gridShowing(rows) || rowsShowing(rows) }, "the folder page never reappeared")
        pause(2.0)
        shot(rows, "105b_default_rows")
        XCTAssertTrue(rowsShowing(rows), "Collections Layout = Rows must open the strip")
        XCTAssertEqual(tok(stageProbeLabel(rows, "folder_rows_state"), "mode"), "rows")
        XCTAssertFalse(gridShowing(rows), "the grid must not be mounted on the Rows page")
    }

    /// FEAT-71 + review r1 P1-2 (Batch B): the band is invisible at rest but still the page's top
    /// focus section. Up from row 0's first card must land on its pill (`folder.editMenu` with
    /// filter-editable sources, `folder.goBack` without), which then shows; Down returns to row 0.
    /// The 10-16 device pass found an opacity-0 pill unfocusable on hardware (`moveFail heading=up`),
    /// which is why the band rests at `FolderEditMenuBand.hiddenOpacity`, never 0.
    func test107FolderBandReachableFromRow0() throws {
        let app = launchStageWithFolderRows()
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        guard focusSeededFolderTile(app) else {
            throw XCTSkip("the seeded folder tile never took focus on Stage Home — the collections seed is refused on a signed-in account")
        }
        // ui-legs: no Select here — `openSeededFolderRowsPage` presses it (verified); this extra one
        // landed on whatever the folder page had focused.
        guard let opened = openSeededFolderRowsPage(app) else {
            XCTFail("the folder Rows page never appeared")
            return
        }
        XCTAssertEqual(tok(opened, "row"), "0", "the page must settle on row 0 first: \(opened)")
        pause(1.0)
        let pill = app.descendants(matching: .any).matching(NSPredicate(format: "identifier == %@ OR identifier == %@",
                                                                        "folder.editMenu", "folder.goBack")).firstMatch
        XCTAssertTrue(pill.exists, "the band's pill must be mounted (Edit menu or Go Back)")
        XCTAssertTrue(moveFocus(app, .up, untilFrameOf: pill, max: 3),
                      "Up from row 0 must reach the band's pill (it is invisible at rest, never unfocusable)")
        shot(app, "107a_band_focused")
        remote.press(.down)
        pause(1.5)
        XCTAssertEqual(tok(stageProbeLabel(app, "folder_rows_state"), "row"), "0",
                       "Down from the band must return to row 0: \(stageProbeLabel(app, "folder_rows_state"))")
    }

    /// P2 §4.3 test106 (the Stage analogue of test57): the folder stage takes row 0's first item on
    /// the initial landing with the title still docked (FEAT-70; was `fitem=-` until the first move);
    /// back from a Detail opened on row 1 the page is on the same
    /// row and card; leaving the folder returns Home focus to its tile.
    func test106FolderRowsExitRestoresFocus() throws {
        let app = launchStageWithFolderRows()
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        guard focusSeededFolderTile(app) else {
            throw XCTSkip("the seeded folder tile never took focus on Stage Home — the collections seed is refused on a signed-in account")
        }
        guard openSeededFolderRowsPage(app) != nil else {
            XCTFail("the folder Rows page never appeared")
            return
        }
        pause(1.0)
        // FEAT-70: the initial landing seeds the stage (fitem = row 0's first card), docked.
        XCTAssertNotEqual(tok(stageProbeLabel(app, "debug_stage_folder"), "fitem"), "-",
                          "the folder stage must take row 0's first item on the initial landing (FEAT-70)")
        XCTAssertEqual(tok(stageProbeLabel(app, "folder_rows_state"), "docked"), "1",
                       "the folder title stays docked until the first move")
        remote.press(.down)
        pause(2.5)
        XCTAssertEqual(tok(stageProbeLabel(app, "folder_rows_state"), "row"), "1", "Down must page to row 1")
        remote.press(.right)
        pause(2.0)
        let chosen = tok(stageProbeLabel(app, "debug_stage_folder"), "fitem") ?? "-"
        XCTAssertNotEqual(chosen, "-", "after the first move the folder stage must report the focused card")
        try pressVerified(app, "106_folder_card", when: {
            chosen != "-" && tok(stageProbeLabel(app, "debug_stage_folder"), "fitem") == chosen
        })
        guard pollUntil(20, step: 0.5, { self.detailPageUp(app) }) else {
            XCTFail("Select on a folder card did not open its Detail page")
            return
        }
        pause(2.0)
        shot(app, "106a_detail")
        remote.press(.menu)
        XCTAssertTrue(pollUntil(10, step: 0.5) { !self.stageProbeLabel(app, "folder_rows_state").isEmpty }, "Menu from Detail must return to the folder page")
        pause(2.0)
        let back = stageProbeLabel(app, "folder_rows_state")
        let backStage = stageProbeLabel(app, "debug_stage_folder")
        shot(app, "106b_back_on_folder")
        XCTAssertEqual(tok(back, "row"), "1", "back from Detail the strip must be on the row it left: \(back)")
        XCTAssertEqual(tok(backStage, "fitem"), chosen, "back from Detail focus must be on the card it left: \(backStage)")
        remote.press(.menu)
        pause(3.0)
        let home = stageProbeLabel(app, "debug_stage")
        shot(app, "106c_back_home")
        XCTAssertEqual(tok(home, "fitem"), Self.folderRowsFolderId, "leaving the folder must return Home focus to the folder tile: \(home)")
        XCTAssertTrue(app.state == .runningForeground)
    }

    /// P2 §4.3 test107: See All at the end of a folder row pushes that source's catalog grid, titled
    /// with the row's heading; Menu returns to the folder page on row 0.
    func test107FolderRowsSeeAll() throws {
        let app = launchStageWithFolderRows()
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        guard focusSeededFolderTile(app) else {
            throw XCTSkip("the seeded folder tile never took focus on Stage Home — the collections seed is refused on a signed-in account")
        }
        guard openSeededFolderRowsPage(app) != nil else {
            XCTFail("the folder Rows page never appeared")
            return
        }
        pause(1.0)
        let stripTop = CGFloat(Double(tok(stageProbeLabel(app, "debug_stage_folder"), "stageH") ?? "") ?? 520)
        let heading = stripHeadingLabel(app, stripTop: stripTop)
        add(XCTAttachment(string: "row 0 heading: \(heading ?? "<not found>") stripTop=\(stripTop)"))
        let seeAll = seeAllCard(app)
        guard walkRightUntilExists(seeAll, max: 22) else {
            throw XCTSkip("row 0 has no See All tile (its source returned no more than the 18-item preview)")
        }
        for _ in 0..<4 where !seeAll.hasFocus {
            remote.press(.right)
            pause(0.6)
        }
        XCTAssertTrue(seeAll.hasFocus, "could not focus row 0's See All tile")
        try pressVerified(app, "107_see_all", when: { seeAll.hasFocus })
        pause(3.0)
        shot(app, "107a_see_all")
        if let heading {
            // The grid's own title sits at the top of the pushed page; the folder row's heading
            // with the same text sits at the stage's height, so only a top-of-screen match counts.
            let titled = pollUntil(6) {
                app.staticTexts.matching(NSPredicate(format: "label == %@", heading)).allElementsBoundByIndex
                    .contains { $0.frame.minY >= 0 && $0.frame.minY < 260 }
            }
            XCTAssertTrue(titled, "See All must push a grid titled '\(heading)' (row 0's heading)")
        }
        remote.press(.menu)
        let returned = pollUntil(8, step: 0.5) { self.tok(self.stageProbeLabel(app, "folder_rows_state"), "row") == "0" }
        XCTAssertTrue(returned, "Menu from the grid must return to the folder page on row 0: \(stageProbeLabel(app, "folder_rows_state"))")
    }

    /// P2 §4.3 test108 (#9): on the folder page in Tabs mode the system tab bar, linked to the
    /// page's strip, is never left half shown at a rest. Two Downs and two Ups with 4 s rests (two
    /// probe ticks each), back to Home, then the Tab Bar Geometry blob from Settings › Developer.
    func test108FolderRowsTabBarNeverHalfShown() throws {
        let app = launchStageWithFolderRows(extraArguments: ["-debug.tabBarStateProbe", "YES"])
        defer {
            let restored = launchToHomeWithSeededCollections("[]")
            XCTAssertTrue(restored.state == .runningForeground)
        }
        guard focusSeededFolderTile(app) else {
            throw XCTSkip("the seeded folder tile never took focus on Stage Home — the collections seed is refused on a signed-in account")
        }
        guard openSeededFolderRowsPage(app) != nil else {
            XCTFail("the folder Rows page never appeared")
            return
        }
        pause(2.0)
        remote.press(.down)
        pause(4.0)
        remote.press(.down)
        pause(4.0)
        shot(app, "108a_row2")
        remote.press(.up)
        pause(1.2)
        remote.press(.up)
        pause(4.0)
        shot(app, "108b_row0")
        remote.press(.menu)
        pause(3.0)
        let lines = readTabBarProbeLines(app, tag: "108")
        guard !lines.isEmpty else {
            XCTFail("tab_bar_state_probe_blob produced no lines — the probe is not armed (-debug.tabBarStateProbe YES) or the Developer readout did not render")
            return
        }
        // The walk ends where the harness switched to Settings (`r=tab sel=4`).
        let settingsSwitch = lines.firstIndex { tok($0, "r") == "tab" && tok($0, "sel") == "4" } ?? lines.count
        let walk = Array(lines[..<settingsSwitch])
        let halfShown = tabBarRestsHalfShown(Array(lines))
        XCTAssertTrue(halfShown.isEmpty, "the tab bar rested half shown (st=part with no settled sample within 2.6 s): \(halfShown)")
        XCTAssertTrue(walk.contains { tok($0, "st") == "min" }, "the bar never hid while the folder strip was below row 0: \(walk)")
        let lastState = walk.last { tok($0, "st") != nil && !$0.contains("NOT-FOUND") }.flatMap { tok($0, "st") }
        XCTAssertEqual(lastState, "exp", "back at row 0 (and on Home) the bar must rest fully shown: \(walk)")
    }
}
