import XCTest
import Vision

/// Spec S5 3.1 and 8.2 (wave W3 part B1): the in-player Style view inside the Subtitles popover, on
/// mpv and on Aether. Each leg opens Subtitles › Subtitle Style and reads `debug_subtitleStyleProbe`
/// (`SubtitleStyleProbe`): `sub=` the stored sub-view, `eff=` the sub-view the bar derived, `fade=` the
/// bar's chrome fade, `sp=` the stored size, `view=`/`last=`/`pop=`/`discs=` laid-out frames (screen
/// points, never accessibility frames), and on Aether `font=` the overlay's font size, `text=` its
/// bottom text block, `req=`/`sample=` the sample-line flag and whether it was drawn, `cues=` the cues
/// on screen.
///
/// Every leg that changes the size puts it back, so the fixture profile ends as it started.
///
/// Menu is delivered on both paths: `remote.press(.menu)` lands inside the drawn popover (SwiftUI
/// `onExitCommand`), and the Darwin notification `com.nuvio.debug.transport.controllerMenu` runs one
/// press through the controller's own press path (DEBUG), the path a real remote takes while the
/// popover's rows have not taken the focus.
///
/// No picture-subtitle leg: no fixture has a PGS/VobSub/DVB track, and FFmpeg cannot make one from
/// text ("Subtitle encoding currently only possible from text to text or bitmap to bitmap"); the
/// picture status line and the disabled rows are pinned by `PlayerSubtitleStyleViewTests`.
///
/// Gates (pass as `TEST_RUNNER_*`): mpv legs need `PLAYER_BAR_PROBE=1`, `PLAYER_SMOKE_URL` and
/// `PLAYER_SMOKE_SUB_URL` (the Sync Line SRT, so a text track is selected); the badge leg needs
/// `PLAYER_SMOKE_ASS_URL` (`test.ass`, side-loaded as an add-on file); the cover leg also needs
/// `PLAYER_SMOKE_DURATION_SEC`; Aether legs need `AETHER_SMOKE_SUBS_URL` (`aether-subs.mkv`, embedded
/// SRT "Embedded EN": 30-90 s "EMBEDDED ALPHA").
final class SubtitleStyleUITests: XCTestCase {
    private let remote = XCUIRemote.shared
    private static let sampleText = "SUBTITLES WILL LOOK LIKE THIS"

    override func setUp() {
        super.setUp()
        // A failed check must not skip the size restore at the end of a leg.
        continueAfterFailure = true
    }

    // MARK: - Harness

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    private func probe(_ app: XCUIApplication, _ id: String) -> [String: String] {
        PlayerChrome.probe(app, id)
    }

    private func style(_ app: XCUIApplication) -> [String: String] { probe(app, "debug_subtitleStyleProbe") }
    private func styleText(_ app: XCUIApplication) -> String { element(app, "debug_subtitleStyleProbe").label }
    private func barText(_ app: XCUIApplication) -> String { element(app, "debug_transportProbe").label }
    private func seekText(_ app: XCUIApplication) -> String { element(app, "debug_seekProbe").label }
    private func pos(_ app: XCUIApplication) -> Double { Double(probe(app, "debug_seekProbe")["pos"] ?? "") ?? -1 }

    private func wait(_ timeout: TimeInterval = 5, _ cond: () -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if cond() { return true }
            Thread.sleep(forTimeInterval: 0.25)
        }
        return cond()
    }

    private func waitStyle(_ app: XCUIApplication, timeout: TimeInterval = 5, _ cond: ([String: String]) -> Bool) -> Bool {
        wait(timeout) { cond(style(app)) }
    }

    private func waitSeek(_ app: XCUIApplication, timeout: TimeInterval = 5, _ cond: ([String: String]) -> Bool) -> Bool {
        wait(timeout) { cond(probe(app, "debug_seekProbe")) }
    }

    /// The profile slot the leg's size writes go to, captured with the start size (S5 W4 r1 P2-1).
    private var sizeSlot: String?

    /// Captures the slot and size from the Style probe before the leg's first write and registers the
    /// one fixture restore (`FixtureSizeRestore`): no player, no media fixture, the named slot only.
    private func restoreSizeInTeardown(_ app: XCUIApplication) throws -> Int {
        // Scope .style (S5-fix review r1 P2): the size legs restore every field Reset writes too.
        let captured = try FixtureSizeRestore.register(self, probe: { self.style(app) }, scope: .style)
        sizeSlot = String(captured.slot)
        return captured.sp
    }

    private func waitGone(_ el: XCUIElement, timeout: TimeInterval = 4) -> Bool {
        XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: el)],
                         timeout: timeout) == .completed
    }

    /// "x,y,w,h" → CGRect.
    private func rect(_ text: String?) -> CGRect? {
        guard let parts = text?.split(separator: ",").compactMap({ Double($0) }), parts.count == 4 else { return nil }
        return CGRect(x: parts[0], y: parts[1], width: parts[2], height: parts[3])
    }

    private func controllerMenu() {
        CFNotificationCenterPostNotification(CFNotificationCenterGetDarwinNotifyCenter(),
                                             CFNotificationName("com.nuvio.debug.transport.controllerMenu" as CFString),
                                             nil, nil, true)
    }

    private func shot(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// Everything Vision reads in the lower 45 % of the screen right now, upper-cased (the Aether
    /// overlay is hidden from accessibility; `AetherSubtitleUITests` reads it the same way).
    private func lowerScreenText() -> String {
        guard let image = XCUIScreen.main.screenshot().image.cgImage else { return "" }
        let h = image.height
        let band = CGRect(x: 0, y: Int(Double(h) * 0.55), width: image.width, height: Int(Double(h) * 0.45))
        guard let crop = image.cropping(to: band) else { return "" }
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.usesLanguageCorrection = false
        try? VNImageRequestHandler(cgImage: crop, options: [:]).perform([request])
        return (request.results ?? []).compactMap { $0.topCandidates(1).first?.string }.joined(separator: " | ").uppercased()
    }

    /// S5 W4 r1 P3-1: the text Vision reads inside `frame` (screen points), each with its box's left
    /// edge in points, left to right. The screenshot is in pixels; the scale comes from its width.
    private func screenText(in frame: CGRect) -> [(text: String, minX: Double)] {
        let shot = XCUIScreen.main.screenshot()
        guard let image = shot.image.cgImage, frame.width > 0 else { return [] }
        let scale = Double(image.width) / Double(shot.image.size.width)
        let px = CGRect(x: frame.minX * scale, y: frame.minY * scale, width: frame.width * scale, height: frame.height * scale)
        guard let crop = image.cropping(to: px.integral) else { return [] }
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.usesLanguageCorrection = false
        try? VNImageRequestHandler(cgImage: crop, options: [:]).perform([request])
        return (request.results ?? []).compactMap { obs in
            obs.topCandidates(1).first.map { ($0.string, Double(frame.minX) + Double(obs.boundingBox.minX) * Double(frame.width)) }
        }.sorted { $0.minX < $1.minX }
    }

    private func waitForText(_ needle: String, present: Bool = true, timeout: TimeInterval = 8) -> (ok: Bool, seen: String) {
        let end = Date().addingTimeInterval(timeout)
        var seen = ""
        repeat {
            seen = lowerScreenText()
            if seen.contains(needle) == present { return (true, seen) }
            Thread.sleep(forTimeInterval: 0.5)
        } while Date() < end
        return (false, seen)
    }

    /// The Subtitles popover's option row whose title contains `title`.
    private func subtitleRow(_ app: XCUIApplication, _ title: String) -> XCUIElement {
        app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier BEGINSWITH 'player.panel.subtitle.' AND NOT identifier BEGINSWITH 'player.panel.subtitleDelay' AND NOT identifier BEGINSWITH 'player.panel.subtitleStyle' AND label CONTAINS %@", title))
            .firstMatch
    }

    /// With the Subtitles popover open: picks the row titled `title` (it reads "selected" after).
    private func pick(_ app: XCUIApplication, _ title: String, file: StaticString = #filePath, line: UInt = #line) throws {
        let row = subtitleRow(app, title)
        try PlayerChrome.require(row.waitForExistence(timeout: 20), "no \(title) row in the Subtitles popover", file: file, line: line)
        try PlayerChrome.require(PlayerChrome.focusWalk(app, to: row), "focus never reached the \(title) row", file: file, line: line)
        remote.press(.select)
        XCTAssertTrue(wait(5) { (row.value as? String) == "selected" }, "\(title) not selected after the pick", file: file, line: line)
        Thread.sleep(forTimeInterval: 1.0)
    }

    /// With the Subtitles popover open: walks to the Subtitle Style row and opens the Style view.
    private func openStyleView(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) throws {
        let row = element(app, "player.panel.subtitleStyle")
        try PlayerChrome.require(row.waitForExistence(timeout: 5), "no Subtitle Style row", file: file, line: line)
        try PlayerChrome.require(PlayerChrome.focusWalk(app, to: row), "focus never reached the Subtitle Style row", file: file, line: line)
        remote.press(.select)
        let opened = element(app, "player.panel.style.back").waitForExistence(timeout: 5)
        if !opened {
            print("[StyleLeg] not opened: probe=\(styleText(app)) bar=\(barText(app)) rowExists=\(row.exists)")
            print("[StyleLeg] tree: \(app.debugDescription.split(separator: "\n").filter { $0.contains("player.") || $0.contains("Style") }.prefix(60).joined(separator: "\n"))")
        }
        try PlayerChrome.require(opened, "the Style view did not open", file: file, line: line)
        try PlayerChrome.require(waitStyle(app) { $0["sub"] == "style" && $0["eff"] == "style" && $0["fade"] == "1" },
                                 "Style view open but the probe reads \(styleText(app))", file: file, line: line)
        Thread.sleep(forTimeInterval: 0.8)   // the default focus lands on Size + 0.35 s after the view
    }

    /// Steps the size by `presses` on the focused Size control ("+" by default; `minus` presses Left
    /// first) and waits for the stored value to reach `expected`.
    private func stepSize(_ app: XCUIApplication, presses: Int, minus: Bool, expected: Int,
                          file: StaticString = #filePath, line: UInt = #line) throws {
        // S5 W4 r2: a size press needs the teardown restore installed and the focus on the control.
        try PlayerChrome.require(sizeSlot != nil, "no fixture restore registered before a size press", file: file, line: line)
        let target = element(app, minus ? "player.panel.style.size.minus" : "player.panel.style.size.plus")
        try PlayerChrome.require(PlayerChrome.focusWalk(app, to: target), "focus never reached Size \(minus ? "−" : "+")",
                                 file: file, line: line)
        for _ in 0..<presses {
            remote.press(.select)
            Thread.sleep(forTimeInterval: 0.35)
        }
        XCTAssertTrue(waitStyle(app) { Int($0["sp"] ?? "") == expected },
                      "stored size never reached \(expected): \(styleText(app))", file: file, line: line)
        // The write went to the slot the teardown restores (no profile change during the leg).
        if let sizeSlot {
            XCTAssertEqual(style(app)["slot"], sizeSlot, "the stored size moved to another profile slot", file: file, line: line)
        }
    }

    /// The player is still on screen 1 s after a consumed Menu. A strict check (review r1 P2-3): no
    /// run of these legs has seen the simulator dismiss the cover here, so a dismissal is a defect.
    private func assertPlayerStillPresented(_ app: XCUIApplication, _ id: String, _ message: String,
                                            file: StaticString = #filePath, line: UInt = #line) {
        Thread.sleep(forTimeInterval: 1.0)
        XCTAssertTrue(app.otherElements[id].exists, message, file: file, line: line)
    }

    /// One in-process return-from-background cycle now (`DebugBackgroundCycle.runOnDemand`, 3 s away).
    private func backgroundCycle() {
        CFNotificationCenterPostNotification(CFNotificationCenterGetDarwinNotifyCenter(),
                                             CFNotificationName("com.nuvio.debug.backgroundCycle" as CFString),
                                             nil, nil, true)
    }

    // MARK: - mpv

    private func launchMpv(resumeSec: Double? = nil, subURL: String? = nil, extra: [String] = []) throws -> XCUIApplication {
        let env = ProcessInfo.processInfo.environment
        try XCTSkipUnless(env["PLAYER_BAR_PROBE"] == "1", "PLAYER_BAR_PROBE not set")
        guard let url = env["PLAYER_SMOKE_URL"], !url.isEmpty else { throw XCTSkip("PLAYER_SMOKE_URL not set") }
        guard let sub = subURL ?? env["PLAYER_SMOKE_SUB_URL"], !sub.isEmpty else { throw XCTSkip("PLAYER_SMOKE_SUB_URL not set") }
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-player.nativeDolbyVision", "NO",
                                "-player.bufferMB", "8", "-debug.mpvSmokeSubtitleURL", sub]
        if let resumeSec {
            app.launchArguments += ["-debug.mpvSmokeResumeSec", String(Int(resumeSec)),
                                    "-debug.postPlayStubTitles", "3", "-debug.mpvSmokePostPlay", "YES"]
        } else {
            app.launchArguments += ["-debug.mpvSmokeStartOver", "YES"]
        }
        app.launchArguments += extra
        app.launch()
        XCTAssertTrue(app.otherElements["player.mpv"].waitForExistence(timeout: 40), "player did not appear")
        let floor = (resumeSec ?? 0) + 1
        XCTAssertTrue(waitSeek(app, timeout: 40) { (Double($0["pos"] ?? "") ?? 0) > floor }, "playback never started: \(seekText(app))")
        XCTAssertTrue(PlayerChrome.waitBar(app, timeout: 20) { $0["vis"] == "0" }, "bar never hid: \(barText(app))")
        return app
    }

    /// mpv: the Style view opens from the Subtitles popover with "Smoke EN" (SRT) selected, says changes
    /// show on the next line, fades the bar's chrome, and Size + twice stores two steps more (then put
    /// back). G1: the view fits the popover. Menu backs out one level (the track list, chrome back),
    /// the next closes the popover, and the player stays.
    func testMpvStyleViewStepsSizeAndMenuBacksOutOneLevel() throws {
        let app = try launchMpv()
        let popover = PlayerChrome.openDisc(app, "subtitles")
        try pick(app, "Smoke EN")
        try openStyleView(app)
        shot("mpv_style_open")

        let status = element(app, "player.panel.style.status")
        XCTAssertEqual(status.label, "Changes show on the next subtitle line and are saved to this profile.")
        XCTAssertEqual(element(app, "player.panel.style.back").label, "‹ Subtitles", "decision AN: mpv keeps the Subtitles back label")
        XCTAssertFalse(element(app, "player.panel.style.hint").exists, "the background hint is gone")

        // G1: measured through the probe (laid-out frames, screen points).
        let s = style(app)
        let view = try XCTUnwrap(rect(s["view"]), "no Style view frame: \(styleText(app))")
        let pop = try XCTUnwrap(rect(s["pop"]), "no popover frame: \(styleText(app))")
        let last = try XCTUnwrap(Double(s["last"] ?? ""), "no last-row edge: \(styleText(app))")
        print("[StyleGeom] G1 mpv view=\(view) pop=\(pop) lastMaxY=\(last) discs=\(s["discs"] ?? "-")")
        XCTAssertLessThanOrEqual(view.height, pop.height - 48, "G1: the Style view is taller than the popover's content box")
        XCTAssertLessThanOrEqual(last, Double(pop.maxY) - 24, "G1: the last row runs into the popover's bottom padding")
        XCTAssertGreaterThanOrEqual(view.minY, pop.minY + 24 - 0.5, "G1: the Style view starts above the popover's content box")
        // Decision AK: with the Style view open the popover is 24 pt shorter (560 → 536, top kept)
        // and the disc row is faded.
        XCTAssertEqual(pop.height, 536, accuracy: 0.5, "the popover is not 24 pt shorter with the Style view open: \(styleText(app))")
        XCTAssertEqual(s["discsHidden"], "1", "the disc row is drawn with the Style view open: \(styleText(app))")

        // Size + twice (− twice near the top of the scale), then back.
        let start = try restoreSizeInTeardown(app)
        let down = start > 38
        let target = down ? start - 2 : start + 2
        try stepSize(app, presses: 2, minus: down, expected: target)
        let value = element(app, "player.panel.style.size.value")
        XCTAssertTrue(wait(3) { value.label.hasPrefix("\(Int((Double(target) * 100 / 18).rounded()))%") },
                      "Size value reads \(value.label) for \(target) sp")
        shot("mpv_style_stepped")
        try stepSize(app, presses: 2, minus: !down, expected: start)

        // Menu level one: back to the track list, chrome back, popover still open.
        remote.press(.menu)
        XCTAssertTrue(waitStyle(app) { $0["sub"] == "none" && $0["eff"] == "none" && $0["fade"] == "0" },
                      "Menu did not back out of the Style view: \(styleText(app))")
        XCTAssertTrue(waitGone(element(app, "player.panel.style.back")), "the Style view is still drawn")
        XCTAssertTrue(popover.exists, "Menu in the Style view closed the whole popover")
        XCTAssertTrue(element(app, "player.panel.subtitleStyle").waitForExistence(timeout: 3), "the track list did not come back")
        // Decision AK: leaving the Style view gives the popover its full height back, same top, and
        // draws the disc row again; focus is back on the Subtitle Style row.
        XCTAssertTrue(waitStyle(app) { (rect($0["pop"])?.height ?? 0) > 559.5 && $0["discsHidden"] == "0" },
                      "the popover height or the disc row did not come back: \(styleText(app))")
        if let back = rect(style(app)["pop"]) {
            XCTAssertEqual(back.minY, pop.minY, accuracy: 0.5, "the popover's top moved")
        }
        XCTAssertTrue(wait(3) { self.element(app, "player.panel.subtitleStyle").hasFocus },
                      "focus is not on the Subtitle Style row after Menu")
        assertPlayerStillPresented(app, "player.mpv", "Menu in the Style view must not exit the player")

        // Menu level two: the popover closes, the player stays.
        remote.press(.menu)
        XCTAssertTrue(waitGone(popover), "the second Menu did not close the popover")
        assertPlayerStillPresented(app, "player.mpv", "Menu in a popover must not exit the player")
    }

    // MARK: - mpv background box (S5-fix F1)

    /// Pixel bounds, in device pixels (inclusive), of the pixels one scan selected.
    private struct PixelBounds: Equatable, CustomStringConvertible {
        var minX: Int, maxX: Int, minY: Int, maxY: Int
        var description: String { "x \(minX)…\(maxX) y \(minY)…\(maxY)" }
        /// True when every edge is within `tolerance` device pixels of `other`'s.
        func matches(_ other: PixelBounds, tolerance: Int) -> Bool {
            abs(minX - other.minX) <= tolerance && abs(maxX - other.maxX) <= tolerance
                && abs(minY - other.minY) <= tolerance && abs(maxY - other.maxY) <= tolerance
        }
    }

    /// One screenshot as sRGB RGBA bytes. `scale` is device pixels per screen point (`width / 1920`).
    /// Every reading is a ratio to the row's reference: the player keeps a dark gradient over the video, and
    /// a black layer at some opacity scales every pixel of a row by the same factor, so ratios survive it.
    private struct PixelFrame {
        let width: Int, height: Int, scale: Double
        let rgba: [UInt8]

        init?(_ shot: XCUIScreenshot) {
            guard let image = shot.image.cgImage, let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
            let w = image.width, h = image.height
            width = w
            height = h
            scale = Double(w) / 1920
            var data = [UInt8](repeating: 0, count: w * h * 4)
            let drawn = data.withUnsafeMutableBytes { buffer -> Bool in
                guard let ctx = CGContext(data: buffer.baseAddress, width: w, height: h, bitsPerComponent: 8,
                                          bytesPerRow: w * 4, space: space,
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
                ctx.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
                return true
            }
            guard drawn else { return nil }
            rgba = data
        }

        func luma(_ x: Int, _ y: Int) -> Double {
            let i = (y * width + x) * 4
            return 0.299 * Double(rgba[i]) + 0.587 * Double(rgba[i + 1]) + 0.114 * Double(rgba[i + 2])
        }

        /// The row's reference: the median luma over the columns from 2 % to 12 % of the width (video
        /// under the gradient only, left of the popover and of the caption).
        func rowReference(_ y: Int) -> Double {
            let x0 = Int(Double(width) * 0.02), x1 = Int(Double(width) * 0.12)
            let values = (x0..<x1).map { luma($0, y) }.sorted()
            return values[values.count / 2]
        }

        /// `luma / row reference`; 1 where the reference is too dark to divide by.
        func ratio(_ x: Int, _ y: Int, reference: Double) -> Double {
            reference < 2 ? 1 : luma(x, y) / reference
        }

        /// First scanned row: below the popover's laid-out bottom edge plus 8 pt.
        func firstRow(popoverMaxYPt: Double) -> Int { Int(((popoverMaxYPt + 8) * scale).rounded(.up)) }

        /// The bounds of the pixels that satisfy `test` on their ratio, scanning rows from `firstRow` and
        /// columns 20 % to 80 % of the width, or nil.
        func bounds(firstRow: Int, _ test: (Double) -> Bool) -> PixelBounds? {
            var out: PixelBounds?
            let c0 = Int(Double(width) * 0.2), c1 = Int(Double(width) * 0.8)
            for y in max(0, firstRow)..<height {
                let reference = rowReference(y)
                for x in c0..<c1 where test(ratio(x, y, reference: reference)) {
                    if var b = out {
                        b.minX = min(b.minX, x); b.maxX = max(b.maxX, x); b.minY = min(b.minY, y); b.maxY = max(b.maxY, y)
                        out = b
                    } else {
                        out = PixelBounds(minX: x, maxX: x, minY: y, maxY: y)
                    }
                }
            }
            return out
        }

        /// Ink: a ratio outside 0.8 to 1.2 (glyphs, outline, box).
        func inkBounds(firstRow: Int) -> PixelBounds? { bounds(firstRow: firstRow) { $0 < 0.8 || $0 > 1.2 } }
        /// White glyph cores: white over grey is 2.0, so above 1.5; neither the outline nor a box reaches it.
        func whiteBounds(firstRow: Int) -> PixelBounds? { bounds(firstRow: firstRow) { $0 > 1.5 } }

        /// S5-fix review r4: how much of the glyphs' edge is outlined. An edge pixel is a white glyph pixel
        /// (ratio above 1.5) with a 4-neighbour that is not; it counts as outlined when a pixel within
        /// `radius` device pixels (a square window) reads below `dark` (the black outline reads near 0,
        /// a 50 % box 0.50, the grey video 1.00, so only an outline gets below 0.25). Scanned inside
        /// `glyphs` grown by `radius`. Returns the edge count and the outlined count.
        func outlineCoverage(glyphs: PixelBounds, radius: Int = 4, dark: Double = 0.25) -> (edges: Int, outlined: Int) {
            let x0 = max(0, glyphs.minX - radius), x1 = min(width - 1, glyphs.maxX + radius)
            let y0 = max(0, glyphs.minY - radius), y1 = min(height - 1, glyphs.maxY + radius)
            let w = x1 - x0 + 1, h = y1 - y0 + 1
            var r = [Double](repeating: 1, count: w * h)
            for y in 0..<h {
                let reference = rowReference(y0 + y)
                for x in 0..<w { r[y * w + x] = ratio(x0 + x, y0 + y, reference: reference) }
            }
            // Prefix sums of the dark mask, so each window is four lookups.
            var sum = [Int](repeating: 0, count: (w + 1) * (h + 1))
            for y in 0..<h {
                var row = 0
                for x in 0..<w {
                    row += r[y * w + x] < dark ? 1 : 0
                    sum[(y + 1) * (w + 1) + x + 1] = sum[y * (w + 1) + x + 1] + row
                }
            }
            func darkIn(_ ax: Int, _ ay: Int, _ bx: Int, _ by: Int) -> Int {
                let a = max(0, ax), b = max(0, ay), c = min(w - 1, bx), d = min(h - 1, by)
                return sum[(d + 1) * (w + 1) + c + 1] - sum[b * (w + 1) + c + 1] - sum[(d + 1) * (w + 1) + a] + sum[b * (w + 1) + a]
            }
            var edges = 0, outlined = 0
            for y in 1..<(h - 1) {
                for x in 1..<(w - 1) where r[y * w + x] > 1.5 {
                    let edge = r[y * w + x - 1] <= 1.5 || r[y * w + x + 1] <= 1.5 || r[(y - 1) * w + x] <= 1.5 || r[(y + 1) * w + x] <= 1.5
                    guard edge else { continue }
                    edges += 1
                    if darkIn(x - radius, y - radius, x + radius, y + radius) > 0 { outlined += 1 }
                }
            }
            return (edges, outlined)
        }

        /// Mean ratio over a patch given in screen points (x range, y range).
        func meanRatio(xPt: ClosedRange<Double>, yPt: ClosedRange<Double>) -> Double {
            let x0 = max(0, Int((xPt.lowerBound * scale).rounded())), x1 = min(width - 1, Int((xPt.upperBound * scale).rounded()))
            let y0 = max(0, Int((yPt.lowerBound * scale).rounded())), y1 = min(height - 1, Int((yPt.upperBound * scale).rounded()))
            guard x1 >= x0, y1 >= y0 else { return -1 }
            var sum = 0.0
            for y in y0...y1 {
                let reference = rowReference(y)
                for x in x0...x1 { sum += ratio(x, y, reference: reference) }
            }
            return sum / Double((x1 - x0 + 1) * (y1 - y0 + 1))
        }
    }

    /// F1: the embedded-track fixture `box-grey.mkv` (flat 0x808080), resumed inside its first cue.
    private func launchMpvBox(resumeSec: Double) throws -> XCUIApplication {
        let env = ProcessInfo.processInfo.environment
        try XCTSkipUnless(env["PLAYER_BAR_PROBE"] == "1", "PLAYER_BAR_PROBE not set")
        let url = try PlayerChrome.boxFixtureURL()
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-debug.mpvSmokeEngine", "mpv", "-player.nativeDolbyVision", "NO",
                                "-player.bufferMB", "8", "-debug.mpvSmokeResumeSec", String(Int(resumeSec)),
                                "-debug.postPlayStubTitles", "3", "-debug.mpvSmokePostPlay", "YES"]
        app.launch()
        XCTAssertTrue(app.otherElements["player.mpv"].waitForExistence(timeout: 40), "player did not appear")
        XCTAssertTrue(waitSeek(app, timeout: 40) { (Double($0["pos"] ?? "") ?? 0) > resumeSec + 1 },
                      "playback never started: \(seekText(app))")
        XCTAssertTrue(PlayerChrome.waitBar(app, timeout: 20) { $0["vis"] == "0" }, "bar never hid: \(barText(app))")
        return app
    }

    /// The box fixture at 120 s with "BOX SRT" picked and the Style view open.
    private func openBoxStyleView() throws -> XCUIApplication {
        let app = try launchMpvBox(resumeSec: 120)
        let popover = PlayerChrome.openDisc(app, "subtitles")
        XCTAssertTrue(popover.exists, "no Subtitles popover")
        try pick(app, "BOX SRT")
        XCTAssertTrue(subtitleRow(app, "BOX SRT").value as? String == "selected", "BOX SRT not selected")
        try openStyleView(app)
        return app
    }

    /// Presses the Background control (`plus` or `minus`) `presses` times and waits for the stored alpha.
    private func stepBackground(_ app: XCUIApplication, plus: Bool, presses: Int, expectedAlpha: Int,
                                file: StaticString = #filePath, line: UInt = #line) throws {
        let target = element(app, plus ? "player.panel.style.background.plus" : "player.panel.style.background.minus")
        try PlayerChrome.require(PlayerChrome.focusWalk(app, to: target), "focus never reached Background \(plus ? "+" : "−")",
                                 file: file, line: line)
        for _ in 0..<presses {
            remote.press(.select)
            Thread.sleep(forTimeInterval: 0.35)
        }
        try PlayerChrome.require(waitStyle(app) { Int($0["bga"] ?? "") == expectedAlpha },
                                 "stored background alpha never reached \(expectedAlpha): \(styleText(app))", file: file, line: line)
    }

    /// Presses the Style view's Outline toggle, as a user would, until the stored value is `on`.
    private func setOutline(_ app: XCUIApplication, on: Bool, file: StaticString = #filePath, line: UInt = #line) throws {
        let toggle = element(app, "player.panel.style.outline")
        try PlayerChrome.require(PlayerChrome.focusWalk(app, to: toggle), "focus never reached Outline", file: file, line: line)
        remote.press(.select)
        try PlayerChrome.require(waitStyle(app) { $0["ol"] == (on ? "1" : "0") },
                                 "stored outline never became \(on ? "on" : "off"): \(styleText(app))", file: file, line: line)
        XCTAssertEqual(toggle.value as? String, on ? "On" : "Off", "the Outline toggle does not read \(on ? "On" : "Off")",
                       file: file, line: line)
    }

    /// F1 (spec S5-fix, revisions 3 and 4): with the outline on, a background draws ONE box behind the mpv
    /// caption, and the glyphs do not move. Fixture `box-grey.mkv` (flat grey video, back-to-back 4 s
    /// one-line cues for 10 min), resumed at 120 s with the explicitly picked "BOX SRT". Measured in
    /// screen points on the screenshot (scale = width / 1920) as ratios to a per-row reference (the
    /// player's bottom gradient scales every pixel of a row alike). Ink bounds and white-glyph bounds are
    /// taken with Background Off and kept; at each opacity a patch inside the box (6 to 18 pt above the
    /// ink top, where the 100 % box reaches 24 pt) must read the expected ratio, a patch 48 to 60 pt above
    /// the ink must stay 1.00, and the white-glyph bounds must equal the kept ones within 1 device pixel.
    /// S5-fix review r4: the outline is measured as well (`PixelFrame.outlineCoverage`). At Background Off
    /// and at 50 % the glyphs' edge is outlined; the Style view's own Outline toggle then turns it off
    /// (the outline goes, the box patch and the glyph bounds stay) and on again (it comes back).
    ///
    /// S5-fix review r3: the leg never measures the profile's stored style. After registering the
    /// `.style` restore it seeds `KnownStyle.measuring` (white text, black 2-wide outline on, Bold off,
    /// Background Off, 18 sp, bottom offset 20: mpv `sub-pos` 98, where run m5 measured the caption)
    /// and measures only once the probe shows it whole. `STYLE_LEG_PROOF_PRESET=hostile` (gate manifest
    /// env, proof runs only) first stores `KnownStyle.hostileProof` the same way, so the run shows the
    /// seed overrides a hostile profile and teardown puts it back.
    func testMpvBackgroundDrawsABoxWithTheOutlineOn() throws {
        var app = try openBoxStyleView()
        if ProcessInfo.processInfo.environment["STYLE_LEG_PROOF_PRESET"] == "hostile" {
            let first = app
            app = try FixtureSizeRestore.seed(self, .hostileProof, app: first, probe: { self.style(first) },
                                              relaunch: { let a = try self.openBoxStyleView(); return (a, { self.style(a) }) }).app
            print("[BoxLeg] proof preset stored: \(styleText(app))")
        }
        let unseeded = app
        let seeded = try FixtureSizeRestore.seed(self, .measuring, app: unseeded, probe: { self.style(unseeded) },
                                                 relaunch: { let a = try self.openBoxStyleView(); return (a, { self.style(a) }) })
        app = seeded.app
        sizeSlot = String(seeded.slot)
        print("[BoxLeg] measuring on: \(styleText(app))")
        XCTAssertFalse(element(app, "player.panel.style.hint").exists, "the background hint is gone")
        XCTAssertEqual(element(app, "player.panel.style.outline").value as? String, "On", "the seed did not turn the outline on")
        XCTAssertEqual(Int(style(app)["sp"] ?? ""), 18, "the leg measures at sp 18: \(styleText(app))")
        try PlayerChrome.require(waitStyle(app) { $0["bga"] == "0" }, "Background is not Off: \(styleText(app))")
        let position = pos(app)
        XCTAssertTrue(position >= 110 && position <= 590, "not inside the one-line cues: pos \(position)")
        Thread.sleep(forTimeInterval: 1.0)

        // The scan starts below the popover's laid-out bottom edge plus 8 pt.
        let pop = try XCTUnwrap(rect(style(app)["pop"]), "no popover frame: \(styleText(app))")
        let popMaxY = Double(pop.maxY)

        // Kept for the rest of the leg (Background Off). No caption within 8 s fails here, with the screenshot.
        var frame0: PixelFrame?
        var white: PixelBounds?
        let deadline = Date().addingTimeInterval(8)
        repeat {
            if let f = PixelFrame(XCUIScreen.main.screenshot()) {
                frame0 = f
                white = f.whiteBounds(firstRow: f.firstRow(popoverMaxYPt: popMaxY))
            }
            if white != nil { break }
            Thread.sleep(forTimeInterval: 0.5)
        } while Date() < deadline
        shot("box_off_start")
        guard let frame0, let white else {
            XCTFail("no white glyph within 8 s of opening the Style view (no caption on screen): \(styleText(app))")
            return
        }
        let firstRow = frame0.firstRow(popoverMaxYPt: popMaxY)
        let scale = frame0.scale
        let ink = try XCTUnwrap(frame0.inkBounds(firstRow: firstRow), "no caption ink with Background Off")
        let inkTopPt = Double(ink.minY) / scale
        let centrePt = (Double(ink.minX) + Double(ink.maxX)) / 2 / scale

        // Sanity of the reference before trusting any ratio: a caption-free pixel mid-band reads 1.00, the
        // white glyph reads about 2.0 on the same gradient.
        let midY = (ink.minY + ink.maxY) / 2
        let freeX = Int(Double(frame0.width) * 0.25)
        let freeRatio = frame0.ratio(freeX, midY, reference: frame0.rowReference(midY))
        let refTop = frame0.rowReference(ink.minY), refBottom = frame0.rowReference(ink.maxY)
        var glyphRatios: [Double] = []
        for y in stride(from: white.minY, through: white.maxY, by: 3) {
            let reference = frame0.rowReference(y)
            for x in stride(from: white.minX, through: white.maxX, by: 3) {
                let r = frame0.ratio(x, y, reference: reference)
                if r > 1.5 { glyphRatios.append(r) }
            }
        }
        glyphRatios.sort()
        let glyphMedian = glyphRatios.isEmpty ? 0 : glyphRatios[glyphRatios.count / 2]
        print("[BoxLeg] scale=\(scale) firstRow=\(firstRow) ink=\(ink) white=\(white) inkTopPt=\(inkTopPt) centrePt=\(centrePt) "
              + "refTop=\(refTop) refBottom=\(refBottom) freeRatio=\(freeRatio) glyphMedianRatio=\(glyphMedian)")
        XCTAssertEqual(freeRatio, 1.0, accuracy: 0.03, "the row reference is not sound: a caption-free pixel reads \(freeRatio)")
        XCTAssertEqual(glyphMedian, 2.0, accuracy: 0.25, "the gradient does not scale the glyph and the video alike: median glyph ratio \(glyphMedian)")
        XCTAssertEqual(inkTopPt, 938.5, accuracy: 12, "the caption is not where run m5 measured it (sp 18)")
        let insideX = (centrePt - 50)...(centrePt + 50)
        let insideY = (inkTopPt - 18)...(inkTopPt - 6)
        let outsideY = (inkTopPt - 60)...(inkTopPt - 48)

        // Review r4: the outline is measured too (`outlineCoverage`): the fraction of the glyphs' edge
        // pixels with a dark (< 0.25) pixel within 4 device pixels. Measured (gate-s5-fix-r4fix-1, 2x
        // screenshot): on 6411/6411 = 1.000 at Background Off, 10 %, 50 % and 100 %; off 0/6422 at 50 % and
        // 0/6431 at Off. Thresholds: on ≥ 0.95, off ≤ 0.05.
        let outlineOnMin = 0.95, outlineOffMax = 0.05
        func check(_ label: String, insideWant: Double, insideTol: Double, outline: Bool? = nil) {
            var frame = PixelFrame(XCUIScreen.main.screenshot())
            var whiteNow = frame?.whiteBounds(firstRow: firstRow)
            if whiteNow == nil {                       // a cue boundary: retry once after 1 s
                Thread.sleep(forTimeInterval: 1.0)
                frame = PixelFrame(XCUIScreen.main.screenshot())
                whiteNow = frame?.whiteBounds(firstRow: firstRow)
            }
            shot("box_\(label)")
            guard let frame else { return XCTFail("\(label): no screenshot pixels") }
            let inRatio = frame.meanRatio(xPt: insideX, yPt: insideY)
            let outRatio = frame.meanRatio(xPt: insideX, yPt: outsideY)
            let coverage = frame.outlineCoverage(glyphs: whiteNow ?? white)
            let outlined = coverage.edges == 0 ? 0 : Double(coverage.outlined) / Double(coverage.edges)
            print("[BoxLeg] \(label) inside=\(inRatio) outside=\(outRatio) white=\(whiteNow.map(\.description) ?? "-") "
                  + "outline=\(coverage.outlined)/\(coverage.edges) (\(String(format: "%.3f", outlined)))")
            if outline == true {
                XCTAssertGreaterThanOrEqual(outlined, outlineOnMin,
                                            "\(label): outline on, but only \(coverage.outlined) of \(coverage.edges) glyph edge pixels "
                                            + "(\(String(format: "%.3f", outlined))) have a dark outline pixel beside them; want ≥ \(outlineOnMin)")
            } else if outline == false {
                XCTAssertLessThanOrEqual(outlined, outlineOffMax,
                                         "\(label): outline off, but \(coverage.outlined) of \(coverage.edges) glyph edge pixels "
                                         + "(\(String(format: "%.3f", outlined))) still have a dark pixel beside them; want ≤ \(outlineOffMax)")
            }
            if insideWant <= 0.08 {
                XCTAssertLessThanOrEqual(inRatio, 0.08, "\(label): the inside patch is not black: \(inRatio)")
            } else {
                XCTAssertEqual(inRatio, insideWant, accuracy: insideTol, "\(label): inside patch \(inRatio), expected \(insideWant) ± \(insideTol)")
            }
            XCTAssertEqual(outRatio, 1.0, accuracy: 0.06, "\(label): the outside patch is not 1.00: \(outRatio)")
            if let whiteNow {
                XCTAssertTrue(whiteNow.matches(white, tolerance: 1), "cue changed or glyphs moved: \(white) → \(whiteNow) at \(label)")
            } else {
                XCTFail("cue changed or glyphs moved: \(white) → none at \(label)")
            }
        }

        check("off", insideWant: 1.0, insideTol: 0.06, outline: true)

        try stepBackground(app, plus: true, presses: 1, expectedAlpha: 26)        // 10 %
        Thread.sleep(forTimeInterval: 1.0)
        check("10pct", insideWant: 0.90, insideTol: 0.05)

        try stepBackground(app, plus: true, presses: 4, expectedAlpha: 128)       // 50 %
        Thread.sleep(forTimeInterval: 1.0)
        check("50pct", insideWant: 0.50, insideTol: 0.08, outline: true)

        // Review r4: Outline Off with the box drawn: the outline goes, the box and the glyphs stay; then back.
        try setOutline(app, on: false)
        Thread.sleep(forTimeInterval: 1.0)
        check("50pct_outline_off", insideWant: 0.50, insideTol: 0.08, outline: false)
        try setOutline(app, on: true)
        Thread.sleep(forTimeInterval: 1.0)
        check("50pct_outline_on_again", insideWant: 0.50, insideTol: 0.08, outline: true)

        try stepBackground(app, plus: true, presses: 5, expectedAlpha: 255)       // 100 %
        Thread.sleep(forTimeInterval: 1.0)
        check("100pct", insideWant: 0.0, insideTol: 0.08)

        try stepBackground(app, plus: false, presses: 10, expectedAlpha: 0)       // back to Off
        Thread.sleep(forTimeInterval: 1.0)
        check("off_again", insideWant: 1.0, insideTol: 0.06, outline: true)

        // Review r4: the same with Background Off.
        try setOutline(app, on: false)
        Thread.sleep(forTimeInterval: 1.0)
        check("off_outline_off", insideWant: 1.0, insideTol: 0.06, outline: false)
        try setOutline(app, on: true)
        Thread.sleep(forTimeInterval: 1.0)
        check("off_outline_on_again", insideWant: 1.0, insideTol: 0.06, outline: true)
        XCTAssertEqual(Int(style(app)["sp"] ?? ""), 18, "the size moved during the leg: \(styleText(app))")
    }

    /// The identifier of the focused Style view control, or nil.
    // MARK: - Format badge (S5 W4)

    /// Long enough that no popover width at 1080p fits it beside the badge.
    private static let longAddonTitle =
        "Long Addon Subtitle From A Community Source With Signs And Songs Fully Timed For The Extended Cut Edition"

    /// One badged row as `PlayerPanelOptionRow` measured it (laid-out widths, screen points).
    private struct BadgeGeometry { let title, titleIdeal, badge, line, spacing, row: Double }

    /// `badges=id:title/titleIdeal/badge/line/spacing/row;…` from `debug_subtitleStyleProbe`.
    private func badgeRows(_ app: XCUIApplication) -> [String: BadgeGeometry] {
        guard let text = style(app)["badges"], text != "-" else { return [:] }
        var out: [String: BadgeGeometry] = [:]
        for entry in text.split(separator: ";") {
            let idAndValues = entry.split(separator: ":", maxSplits: 1).map(String.init)
            guard idAndValues.count == 2 else { continue }
            let v = idAndValues[1].split(separator: "/").compactMap { Double($0) }
            guard v.count == 6 else { continue }
            out[idAndValues[0]] = BadgeGeometry(title: v[0], titleIdeal: v[1], badge: v[2], line: v[3], spacing: v[4], row: v[5])
        }
        return out
    }

    /// S5 W4 (spec 4.2, 8.1, 8.2 G5): a side-loaded add-on `.ass` file with a long title shows in the
    /// Subtitles popover as "en · <title>" (no codec suffix) with an "ASS" badge after it. VoiceOver
    /// reads one element: the full title, then the badge (label), value "selected"/"". G5 at 1080p:
    /// the title truncates (laid-out width below its ideal width), the badge keeps its full width,
    /// and title + gap + badge fit inside the title line, which fits inside the row.
    func testMpvAddonRowShowsTheFormatBadgeAndTheTitleTruncatesFirst() throws {
        // S5 W4 r2 P2-1: the player gate first, then the optional ASS fixture; both skip, like the other legs.
        let env = ProcessInfo.processInfo.environment
        try XCTSkipUnless(env["PLAYER_BAR_PROBE"] == "1", "PLAYER_BAR_PROBE not set")
        guard let ass = env["PLAYER_SMOKE_ASS_URL"], !ass.isEmpty else { throw XCTSkip("PLAYER_SMOKE_ASS_URL not set") }
        let app = try launchMpv(subURL: ass, extra: ["-debug.mpvSmokeSubtitleName", Self.longAddonTitle])
        _ = PlayerChrome.openDisc(app, "subtitles")
        let row = subtitleRow(app, "Long Addon Subtitle")
        try PlayerChrome.require(row.waitForExistence(timeout: 20), "no add-on row in the Subtitles popover")
        let id = String(row.identifier.dropFirst("player.panel.subtitle.".count))
        XCTAssertTrue(wait(10) { (badgeRows(app)[id]?.row ?? 0) > 0 && (badgeRows(app)[id]?.titleIdeal ?? 0) > 0 },
                      "no laid-out badge for row \(id): \(styleText(app))")
        Thread.sleep(forTimeInterval: 1.0)
        shot("mpv_subtitles_popover_badge")

        // The row: label without " (codec)", the badge, and how VoiceOver reads it.
        print("[BadgeLeg] row id=\(row.identifier) label='\(row.label)' value='\(row.value as? String ?? "")'")
        XCTAssertTrue(row.label.hasSuffix("\(Self.longAddonTitle), ASS"),
                      "VoiceOver label is not the full title then the badge: '\(row.label)'")
        XCTAssertFalse(row.label.contains("(ass)"), "the subtitle row still carries the codec suffix: '\(row.label)'")
        XCTAssertEqual(app.descendants(matching: .any).matching(NSPredicate(format: "identifier == %@", row.identifier)).count, 1,
                       "the badged row is not one element")

        // P3-1: the badge is drawn, not only labelled: Vision reads "ASS" inside the row, after the title.
        let read = screenText(in: row.frame)
        print("[BadgeLeg] Vision in the row: \(read.map { "\($0.text)@\(Int($0.minX))" }.joined(separator: " | "))")
        let titleX = read.first { $0.text.contains("Long Addon") }?.minX
        let badgeX = read.first { $0.text.trimmingCharacters(in: .whitespaces) == "ASS" || $0.text.hasSuffix(" ASS") }?.minX
        XCTAssertNotNil(titleX, "Vision did not read the title in the row: \(read.map(\.text))")
        XCTAssertNotNil(badgeX, "Vision did not read the ASS badge in the row: \(read.map(\.text))")
        if let titleX, let badgeX { XCTAssertGreaterThanOrEqual(badgeX, titleX, "the badge is not after the title") }

        // G5, through the probe (laid-out views, never accessibility frames).
        let g = try XCTUnwrap(badgeRows(app)[id], "no badge geometry for row \(id): \(styleText(app))")
        print(String(format: "[BadgeGeom] G5 title=%.1f titleIdeal=%.1f badge=%.1f gap=%.1f line=%.1f row=%.1f title+gap+badge=%.1f",
                     g.title, g.titleIdeal, g.badge, g.spacing, g.line, g.row, g.title + g.spacing + g.badge))
        XCTAssertGreaterThan(g.badge, 40, "G5: the badge is not at its full width")
        XCTAssertLessThan(g.title + 1, g.titleIdeal, "G5: the long title did not truncate (the fixture no longer exercises G5)")
        XCTAssertLessThanOrEqual(g.title + g.spacing + g.badge, g.line + 0.5, "G5: title + badge overflow the title line")
        XCTAssertLessThanOrEqual(g.line, g.row + 0.5, "G5: the title line is wider than the row")
        XCTAssertLessThanOrEqual(g.title + g.badge, g.row, "G5: title + badge wider than the row")
    }

    private func focusedStyleControl(_ app: XCUIApplication) -> String? {
        guard let root = try? app.snapshot() else { return nil }
        var found: String?
        func walk(_ node: XCUIElementSnapshot) {
            if found == nil, node.hasFocus, node.identifier.hasPrefix("player.panel.style.") { found = node.identifier }
            node.children.forEach(walk)
        }
        walk(root)
        return found
    }

    /// Review r2 P3-2: a move inside the delayed default's window keeps the focus where the user put
    /// it. `-debug.focusLandingDelayScale 8` (DEBUG only) stretches the 0.35 s default to 2.8 s so the
    /// Down presses land inside it through XCUITest's latency; the leg checks they did. Without
    /// the guard the default pulls the focus back to Size + at 2.8 s (fail-without-fix log in the
    /// batch research folder).
    func testMpvMoveInsideTheDelayedDefaultKeepsFocus() throws {
        let window = 0.35 * 8
        let app = try launchMpv(extra: ["-debug.focusLandingDelayScale", "8"])
        PlayerChrome.openDisc(app, "subtitles")
        let row = element(app, "player.panel.subtitleStyle")
        XCTAssertTrue(row.waitForExistence(timeout: 5), "no Subtitle Style row")
        XCTAssertTrue(PlayerChrome.focusWalk(app, to: row), "focus never reached the Subtitle Style row")
        remote.press(.select)
        let opened = Date()
        XCTAssertTrue(element(app, "player.panel.style.back").waitForExistence(timeout: 2), "the Style view did not open")
        let landed = focusedStyleControl(app)
        // Down until the focus leaves where it landed (the first press can be taken by the popover's
        // own focus request), and once more if that is Size + itself; all inside the window.
        var moved = landed
        while Date().timeIntervalSince(opened) < window - 0.8 {
            remote.press(.down)
            Thread.sleep(forTimeInterval: 0.3)
            moved = focusedStyleControl(app)
            if moved != landed && moved != "player.panel.style.size.plus" { break }
        }
        let movedAt = Date().timeIntervalSince(opened)
        print("[StyleLeg] delayed default: landed=\(landed ?? "-") moved=\(moved ?? "-") at \(String(format: "%.2f", movedAt)) s of \(window) s")
        XCTAssertLessThan(movedAt, window - 0.4, "the move did not land inside the delayed default's window")
        let target = try XCTUnwrap(moved, "no Style control reports focus after the move")
        XCTAssertNotEqual(target, landed, "Down did not move the focus inside the window")
        XCTAssertNotEqual(target, "player.panel.style.size.plus", "the move ended on the default target, the leg proves nothing")
        Thread.sleep(forTimeInterval: window - movedAt + 1.5)   // past the deadline
        XCTAssertEqual(focusedStyleControl(app), target, "the delayed default took the focus back from the user")
        shot("mpv_style_move_inside_default")
    }

    /// The identifier of the focused Subtitles popover control (`player.panel.*`), or nil.
    private func focusedPanelControl(_ app: XCUIApplication) -> String? {
        guard let root = try? app.snapshot() else { return nil }
        var found: String?
        func walk(_ node: XCUIElementSnapshot) {
            if found == nil, node.hasFocus, node.identifier.hasPrefix("player.panel.") { found = node.identifier }
            node.children.forEach(walk)
        }
        walk(root)
        return found
    }

    /// Review r3 P2-1: Menu out of the Style view, then a move inside the tab's return window, keeps
    /// the focus where the user put it (the return to the Subtitle Style row stands down). The tab
    /// is the same `PlayerSubtitlesTab` on mpv and Aether, so mpv alone covers the code path.
    /// `-debug.focusLandingDelayScale 8` (DEBUG only) stretches the 0.35 s return to 2.8 s; the leg
    /// checks the move landed inside it. Fail-without-fix log in the batch research folder.
    func testMpvMoveInsideTheReturnWindowKeepsFocus() throws {
        let window = 0.35 * 8
        let app = try launchMpv(extra: ["-debug.focusLandingDelayScale", "8"])
        let popover = PlayerChrome.openDisc(app, "subtitles")
        let row = element(app, "player.panel.subtitleStyle")
        XCTAssertTrue(row.waitForExistence(timeout: 5), "no Subtitle Style row")
        XCTAssertTrue(PlayerChrome.focusWalk(app, to: row), "focus never reached the Subtitle Style row")
        remote.press(.select)
        XCTAssertTrue(element(app, "player.panel.style.back").waitForExistence(timeout: 5), "the Style view did not open")
        Thread.sleep(forTimeInterval: 1.0)

        remote.press(.menu)
        let closed = Date()
        XCTAssertTrue(row.waitForExistence(timeout: 2), "the track list did not come back")
        XCTAssertTrue(popover.exists, "Menu in the Style view closed the whole popover")
        let landed = focusedPanelControl(app)
        // Down until the focus is on a track row (not where it landed, not the Subtitle Style row
        // the return would write), all inside the window.
        var moved = landed
        while Date().timeIntervalSince(closed) < window - 0.8 {
            remote.press(.down)
            Thread.sleep(forTimeInterval: 0.3)
            moved = focusedPanelControl(app)
            if moved != landed && moved != "player.panel.subtitleStyle" { break }
        }
        let movedAt = Date().timeIntervalSince(closed)
        print("[ReturnLeg] tab return: landed=\(landed ?? "-") moved=\(moved ?? "-") at \(String(format: "%.2f", movedAt)) s of \(window) s")
        XCTAssertLessThan(movedAt, window - 0.4, "the move did not land inside the return window")
        let target = try XCTUnwrap(moved, "no popover control reports focus after the move")
        XCTAssertNotEqual(target, landed, "Down did not move the focus inside the window")
        XCTAssertNotEqual(target, "player.panel.subtitleStyle", "the move ended on the return target, the leg proves nothing")
        Thread.sleep(forTimeInterval: window - movedAt + 1.5)   // past the deadline
        XCTAssertEqual(focusedPanelControl(app), target, "the return to the Subtitle Style row took the focus back from the user")
        shot("mpv_style_move_inside_return")
    }

    /// mpv: the same two levels with Menu delivered through the controller's press path.
    func testMpvControllerMenuBacksOutOneLevel() throws {
        let app = try launchMpv()
        let popover = PlayerChrome.openDisc(app, "subtitles")
        try openStyleView(app)
        controllerMenu()
        XCTAssertTrue(waitStyle(app) { $0["sub"] == "none" && $0["fade"] == "0" },
                      "controller Menu did not back out of the Style view: \(styleText(app))")
        XCTAssertTrue(popover.exists, "controller Menu in the Style view closed the whole popover")
        controllerMenu()
        XCTAssertTrue(waitGone(popover), "the second controller Menu did not close the popover")
        XCTAssertTrue(app.otherElements["player.mpv"].exists, "controller Menu in a popover left the player")
    }

    /// mpv (review r1 P2-1): going to the background with the Style view open ends it. The in-process
    /// cycle parks and returns (on a fresh controller, `ctl >= 2`); after the return the probe reads no
    /// sub-view and no fade, and the Style view is not drawn.
    func testMpvBackgroundReturnEndsTheStyleView() throws {
        let app = try launchMpv()
        PlayerChrome.openDisc(app, "subtitles")
        try openStyleView(app)
        // The seek probe carries `ctl=` only once a controller has published a return phase
        // (`debugPublishReturnProbe`), so before the first cycle it is absent by design: baseline 0.
        // A value that is present but not a number fails the leg.
        let before = probe(app, "debug_seekProbe")
        let ctl0: Int
        if let raw = before["ctl"] {
            ctl0 = try XCTUnwrap(Int(raw), "unreadable controller serial before the cycle: \(seekText(app))")
        } else {
            ctl0 = 0
        }
        print("[StyleLeg] mpv before the cycle: \(seekText(app))")
        backgroundCycle()
        XCTAssertTrue(waitSeek(app, timeout: 60) { (Int($0["ctl"] ?? "") ?? 0) > ctl0 && $0["ret"] == "settled" },
                      "the background cycle never settled: \(seekText(app))")
        XCTAssertTrue(app.otherElements["player.mpv"].exists, "the player is gone after the return")
        XCTAssertTrue(waitStyle(app, timeout: 6) { $0["sub"] == "none" && $0["eff"] == "none" && $0["fade"] == "0" },
                      "the Style view or the fade survived the background return: \(styleText(app))")
        XCTAssertFalse(element(app, "player.panel.style.back").exists, "the Style view is still drawn after the return")
        shot("mpv_style_after_return")
    }

    /// mpv: the post-play cover over an open Style view ends it: under the cover the probe reads no
    /// sub-view and no fade. (Play Again itself is a known baseline failure, `PostPlayUITests`: the
    /// cover does not restart the item, so this leg reads the probe under the cover.)
    func testMpvReplayCoverEndsTheStyleView() throws {
        let env = ProcessInfo.processInfo.environment
        guard let duration = env["PLAYER_SMOKE_DURATION_SEC"].flatMap(Double.init) else {
            throw XCTSkip("PLAYER_SMOKE_DURATION_SEC not set")
        }
        let app = try launchMpv(resumeSec: max(duration - 40, 12))
        PlayerChrome.openDisc(app, "subtitles")
        try openStyleView(app)
        let replay = element(app, "postplay.replay")
        XCTAssertTrue(replay.waitForExistence(timeout: 70), "the post-play screen never appeared")
        shot("mpv_style_cover")
        XCTAssertTrue(waitStyle(app, timeout: 8) { $0["sub"] == "none" && $0["eff"] == "none" && $0["fade"] == "0" },
                      "the Style view or the fade survived the cover: \(styleText(app))")
    }

    // MARK: - Focus map (S5-fix F3)

    /// F3, mpv: every Up and Down in the Style view moves one row, compared with the table. Fixture
    /// `box-grey.mkv` (25 min, so the walk never meets the post-play card), resumed at 120 s.
    /// Pattern all enabled ("BOX SRT"): for every control, reach it along the left column, press Up and
    /// compare with the table; reach it again, press Down and compare; from every control Up repeated
    /// reaches Back within its row number. Pattern Back only ("BOX ASS", the styled track keeps its
    /// look): Up, Down, Left and Right from Back all stay. The walk never presses Select.
    func testMpvUpAndDownMoveOneRowFromEveryControl() throws {
        let app = try launchMpvBox(resumeSec: 120)
        PlayerChrome.openDisc(app, "subtitles")
        try pick(app, "BOX SRT")
        try openStyleView(app)
        let notEnabled = StyleFocusWalk.disabledControls(app)
        try PlayerChrome.require(notEnabled.isEmpty, "the all-enabled pattern needs every control enabled; not enabled: \(notEnabled)")
        shot("mpv_focus_walk_open")
        let all = StyleFocusWalk.walkAllEnabled(app, tag: "mpv-all", countUpToBack: true)
        print("[FocusMap] mpv-all summary: \(all.moves.filter { $0.ok }.count)/\(all.moves.count) moves match; position \(pos(app))")
        for f in all.failures { XCTFail(f) }
        XCTAssertLessThan(pos(app), 1500 - 60, "the walk ran into the end of the fixture: pos \(pos(app))")

        // Styled ASS keeps its look: every row disabled, only Back takes focus.
        remote.press(.menu)
        Thread.sleep(forTimeInterval: 1.5)
        try pick(app, "BOX ASS")
        try openStyleView(app)
        let enabled = StyleFocusWalk.onlyBackEnabled(app)
        try PlayerChrome.require(enabled.ok, "the Back-only pattern needs every other control disabled; still enabled: \(enabled.enabled)")
        shot("mpv_focus_walk_ass")
        for f in StyleFocusWalk.walkBackOnly(app, tag: "mpv-ass") { XCTFail(f) }
    }

    // MARK: - Aether

    /// Aether on the subtitles fixture at `resume` s, paused, bar hidden, with "Embedded EN" picked and
    /// the Subtitles popover open.
    private func launchAether(resume: Double) throws -> XCUIApplication {
        let env = ProcessInfo.processInfo.environment
        guard let url = env["AETHER_SMOKE_SUBS_URL"], !url.isEmpty else { throw XCTSkip("AETHER_SMOKE_SUBS_URL not set") }
        let app = XCUIApplication()
        app.launchArguments += ["-debug.mpvSmokeURL", url, "-debug.mpvSmokeEngine", "aether",
                                "-debug.mpvSmokeResumeSec", String(Int(resume))]
        app.launch()
        XCTAssertTrue(app.otherElements["player.aether"].waitForExistence(timeout: 30), "the Aether controller did not appear")
        XCTAssertTrue(waitSeek(app, timeout: 40) { (Double($0["pos"] ?? "") ?? 0) >= resume - 0.5 }, "playback never reached the resume point: \(seekText(app))")
        remote.press(.playPause)
        XCTAssertTrue(waitSeek(app, timeout: 4) { $0["paused"] == "1" }, "did not pause: \(seekText(app))")
        XCTAssertTrue(PlayerChrome.waitBar(app, timeout: 14) { $0["vis"] == "0" }, "the paused bar never hid: \(barText(app))")
        PlayerChrome.openDisc(app, "subtitles")
        try pick(app, "Embedded EN")
        return app
    }

    /// Aether, paused in the silence before the first cue: the Style view shows "changes show now",
    /// the overlay draws the sample line, Size + twice grows the overlay's font and stores two steps
    /// more. At 222 % (G2) playback runs into the first cue: the sample line goes, the cue shows, and
    /// the cue's text block clears the popover and the disc row (the rest of the chrome is faded).
    /// The size is put back at the end.
    ///
    /// S5-fix review r3: seeded with `KnownStyle.measuring` before any check (Vision reads white text on
    /// no background; the G2 blocks sit at bottom offset 20 with Bold off; the size steps start at 18 sp).
    func testAetherStyleViewSampleLineAndSize() throws {
        let unseeded = try launchAether(resume: 14)
        try openStyleView(unseeded)
        let seeded = try FixtureSizeRestore.seed(self, .measuring, app: unseeded, probe: { self.style(unseeded) },
                                                 relaunch: { let a = try self.launchAether(resume: 14); try self.openStyleView(a)
                                                             return (a, { self.style(a) }) })
        let app = seeded.app
        sizeSlot = String(seeded.slot)
        XCTAssertEqual(element(app, "player.panel.style.status").label, "Changes show now and are saved to this profile.")
        XCTAssertFalse(element(app, "player.panel.style.hint").exists, "the background hint is gone on Aether")

        // The sample line, during silence.
        XCTAssertTrue(waitStyle(app) { $0["req"] == "1" && $0["sample"] == "1" && $0["cues"] == "0" },
                      "no sample line in the silence: \(styleText(app))")
        let sample = waitForText(Self.sampleText, timeout: 8)
        XCTAssertTrue(sample.ok, "Vision did not read the sample line: \(sample.seen)")
        shot("aether_sample_line")

        // G1 on Aether (same popover).
        let s = style(app)
        let view = try XCTUnwrap(rect(s["view"]), "no Style view frame: \(styleText(app))")
        let pop = try XCTUnwrap(rect(s["pop"]), "no popover frame: \(styleText(app))")
        let last = try XCTUnwrap(Double(s["last"] ?? ""), "no last-row edge: \(styleText(app))")
        print("[StyleGeom] G1 aether view=\(view) pop=\(pop) lastMaxY=\(last)")
        XCTAssertLessThanOrEqual(view.height, pop.height - 48, "G1: the Style view is taller than the popover's content box")
        XCTAssertLessThanOrEqual(last, Double(pop.maxY) - 24, "G1: the last row runs into the popover's bottom padding")

        // Size + twice: stored value and the overlay's font (from the seeded 18 sp).
        let start = FixtureSizeRestore.KnownStyle.measuring.sp
        XCTAssertEqual(Int(style(app)["sp"] ?? ""), start, "the leg starts at the seeded size: \(styleText(app))")
        let font0 = try XCTUnwrap(Double(s["font"] ?? ""), "no overlay font: \(styleText(app))")
        let sampleRect0 = rect(s["text"])
        try stepSize(app, presses: 2, minus: false, expected: start + 2)
        XCTAssertTrue(waitStyle(app) { (Double($0["font"] ?? "") ?? 0) > font0 + 0.5 },
                      "the overlay font did not grow with the size: \(font0) → \(styleText(app))")
        let font2 = try XCTUnwrap(Double(style(app)["font"] ?? ""), "no overlay font after the step: \(styleText(app))")
        let ratio = font2 / font0
        let expectedRatio = Double(start + 2) / Double(start)
        XCTAssertEqual(ratio, expectedRatio, accuracy: 0.03, "the overlay font is not proportional to the stored size")
        print("[StyleGeom] aether font \(start)sp=\(font0) \(start + 2)sp=\(font2) sample0=\(String(describing: sampleRect0)) sample2=\(style(app)["text"] ?? "-")")

        // To 222 % (40 sp) for G2.
        let toMax = 40 - (start + 2)
        if toMax > 0 { try stepSize(app, presses: toMax, minus: false, expected: 40) }
        let atMax = style(app)
        print("[StyleGeom] G2 sample at 222%: text=\(atMax["text"] ?? "-") font=\(atMax["font"] ?? "-") pop=\(atMax["pop"] ?? "-") discs=\(atMax["discs"] ?? "-")")
        shot("aether_sample_222")
        // G2, two lines: in English the sample line wraps to two lines at 222 % (183 pt), so its block is
        // the two-line case measured as laid out.
        let twoLine = try XCTUnwrap(rect(atMax["text"]), "no sample block at 222 %: \(styleText(app))")
        let popMax = try XCTUnwrap(rect(atMax["pop"]), "no popover frame: \(styleText(app))")
        let discsMax = try XCTUnwrap(rect(atMax["discs"]), "no disc row frame: \(styleText(app))")
        XCTAssertEqual(atMax["fade"], "1", "the chrome is not faded with the Style view open")
        // Decision AK: the disc row fades with the chrome, so it counts for G2 only while drawn.
        XCTAssertEqual(atMax["discsHidden"], "1", "the disc row is still drawn with the Style view open: \(styleText(app))")
        let discsDrawn = atMax["discsHidden"] != "1"
        XCTAssertFalse(twoLine.intersects(popMax), "G2: the two-line block at 222 % (\(twoLine)) runs under the popover (\(popMax))")
        XCTAssertFalse(discsDrawn && twoLine.intersects(discsMax), "G2: the two-line block at 222 % (\(twoLine)) runs under the drawn disc row (\(discsMax))")

        // Play into the first cue (30 s): the sample line goes while the cue shows.
        remote.press(.playPause)
        XCTAssertTrue(waitSeek(app, timeout: 30) { (Double($0["pos"] ?? "") ?? 0) >= 31.5 }, "playback never reached the first cue: \(seekText(app))")
        remote.press(.playPause)
        XCTAssertTrue(waitSeek(app, timeout: 4) { $0["paused"] == "1" }, "did not pause in the cue: \(seekText(app))")
        XCTAssertTrue(waitStyle(app, timeout: 6) { $0["sample"] == "0" && (Int($0["cues"] ?? "") ?? 0) >= 1 },
                      "the sample line is still drawn over a cue: \(styleText(app))")
        XCTAssertEqual(style(app)["req"], "1", "the Style view is still open: the flag stays requested")
        let cue = waitForText("EMBEDDED", timeout: 8)   // at 222 % Vision can misread "ALPHA"
        XCTAssertTrue(cue.ok, "Vision did not read the cue at \(pos(app)) s: \(cue.seen)")
        XCTAssertFalse(cue.seen.contains("LOOK LIKE THIS"), "the sample line shows with a cue on screen: \(cue.seen)")
        shot("aether_cue_222")

        // G2: the cue's text block at 222 % against the popover and the disc row.
        let g2 = style(app)
        let text = try XCTUnwrap(rect(g2["text"]), "no text block frame: \(styleText(app))")
        let pop2 = try XCTUnwrap(rect(g2["pop"]), "no popover frame: \(styleText(app))")
        let discs = try XCTUnwrap(rect(g2["discs"]), "no disc row frame: \(styleText(app))")
        print("[StyleGeom] G2 aether cue text=\(text) pop=\(pop2) discs=\(discs) font=\(g2["font"] ?? "-") fade=\(g2["fade"] ?? "-")")
        XCTAssertFalse(text.intersects(pop2), "G2: the one-line cue at 222 % runs under the popover")
        XCTAssertEqual(g2["discsHidden"], "1", "the disc row is drawn over the cue with the Style view open: \(styleText(app))")
        XCTAssertFalse(g2["discsHidden"] != "1" && text.intersects(discs), "G2: the one-line cue at 222 % runs under the drawn disc row")

        // Put the size back.
        try stepSize(app, presses: 40 - start, minus: true, expected: start)
        XCTAssertTrue(app.otherElements["player.aether"].exists, "the Aether player is gone")
    }

    /// Aether: Menu backs out one level on both paths, and the sample line goes with the Style view.
    func testAetherMenuLevelsOnBothPaths() throws {
        let app = try launchAether(resume: 14)
        let popover = element(app, "player.popover.subtitles")
        try openStyleView(app)
        XCTAssertTrue(waitStyle(app) { $0["req"] == "1" && $0["sample"] == "1" }, "no sample line: \(styleText(app))")

        // Inside the popover.
        remote.press(.menu)
        XCTAssertTrue(waitStyle(app) { $0["sub"] == "none" && $0["fade"] == "0" && $0["req"] == "0" && $0["sample"] == "0" },
                      "Menu did not back out of the Style view and its sample line: \(styleText(app))")
        XCTAssertTrue(popover.exists, "Menu in the Style view closed the whole popover")
        let gone = waitForText("LOOK LIKE THIS", present: false, timeout: 6)
        XCTAssertTrue(gone.ok, "the sample line is still on screen: \(gone.seen)")
        assertPlayerStillPresented(app, "player.aether", "Menu in the Style view must not exit the player")

        // Through the controller's press path.
        try openStyleView(app)
        controllerMenu()
        XCTAssertTrue(waitStyle(app) { $0["sub"] == "none" && $0["req"] == "0" },
                      "controller Menu did not back out of the Style view: \(styleText(app))")
        XCTAssertTrue(popover.exists, "controller Menu in the Style view closed the whole popover")
        controllerMenu()
        XCTAssertTrue(waitGone(popover), "the second controller Menu did not close the popover")
        XCTAssertTrue(app.otherElements["player.aether"].exists, "controller Menu in a popover left the player")
    }

    /// Aether (review r1 P2-1): the pause-in-place return keeps the controller, so the Style view, the
    /// chrome fade and the sample line must end when the app goes to the background. The in-process
    /// cycle runs with the Style view open and its sample line drawn; after the return (rule idle with
    /// an outcome) the same player is up with no sub-view, no fade and no sample line.
    func testAetherBackgroundReturnEndsTheStyleView() throws {
        let app = try launchAether(resume: 14)
        try openStyleView(app)
        XCTAssertTrue(waitStyle(app) { $0["req"] == "1" && $0["sample"] == "1" }, "no sample line: \(styleText(app))")
        print("[StyleLeg] aether before the cycle: \(seekText(app))")
        backgroundCycle()
        let ret: ([String: String]) -> (mode: String, outcome: String) = { p in
            let parts = (p["ret"] ?? "-").components(separatedBy: "/")
            return (parts.first ?? "-", parts.dropFirst().first ?? "-")
        }
        XCTAssertTrue(waitSeek(app, timeout: 10) { ret($0).mode != "idle" || ret($0).outcome != "-" },
                      "the background cycle never reached the return rule: \(seekText(app))")
        XCTAssertTrue(waitSeek(app, timeout: 45) { ret($0).mode == "idle" && ret($0).outcome != "-" && $0["picture"] == "1" },
                      "the return never settled: \(seekText(app))")
        print("[StyleLeg] aether after the return: \(seekText(app))")
        XCTAssertTrue(app.otherElements["player.aether"].exists, "the Aether player is gone after the return")
        XCTAssertTrue(waitStyle(app, timeout: 6) { $0["sub"] == "none" && $0["fade"] == "0" && $0["req"] == "0" && $0["sample"] == "0" },
                      "the Style view, the fade or the sample line survived the return: \(styleText(app))")
        XCTAssertFalse(element(app, "player.panel.style.back").exists, "the Style view is still drawn after the return")
        let gone = waitForText("LOOK LIKE THIS", present: false, timeout: 6)
        XCTAssertTrue(gone.ok, "the sample line is still on screen after the return: \(gone.seen)")
        shot("aether_style_after_return")
    }

    /// F3, Aether: every Up and Down in the Style view's popover moves one row, compared with the same
    /// table (pattern all enabled, "Embedded EN"). Paused at 14 s, so nothing moves under the walk.
    func testAetherUpAndDownMoveOneRow() throws {
        let app = try launchAether(resume: 14)
        try openStyleView(app)
        let notEnabled = StyleFocusWalk.disabledControls(app)
        try PlayerChrome.require(notEnabled.isEmpty, "the all-enabled pattern needs every control enabled; not enabled: \(notEnabled)")
        shot("aether_focus_walk_open")
        let all = StyleFocusWalk.walkAllEnabled(app, tag: "aether-all", countUpToBack: false)
        print("[FocusMap] aether-all summary: \(all.moves.filter { $0.ok }.count)/\(all.moves.count) moves match")
        for f in all.failures { XCTFail(f) }
    }
}
