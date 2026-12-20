import XCTest

/// O3a-log I4 (brief 1.1, 2.3): the player and session log statements are pinned whole. Each file
/// holds the statement's full text exactly once, so a reverted or appended interpolation fails. The
/// `SessionLog` enum is pinned whole (every helper and `emit`'s `print`). As read from the code, its
/// two string inputs are spelled as literals today: `enterProfile` is called with `via:` `"autoenter"`
/// or `"picker"` and passes it to `SessionLog.start`, and `dropLate` is called with literals at four
/// callers. A regression aid for the named statements; other `print` lines are not covered.
///
/// The caller scans count ordinary calls and check each argument's spelling; they do not establish
/// the type or origin of a value. Stated limits (Codex r2 and r3, decision GI):
/// - an escaped identifier: a name in backticks is skipped as a doc reference, though it is also
///   valid code;
/// - another receiver spelling (`SessionLog.self` bound to a variable, an alias) or an unqualified
///   call inside an extension is not seen as a mention;
/// - a forwarding helper that passes a free value to an unchanged call is not seen (the `start`
///   check pins the call's text and file, not its enclosing function or the value passed);
/// - a value is matched by spelling, not type.
final class LogStatementPinTests: XCTestCase {
    private static let appRoot = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("NuvioTV")

    private func source(_ path: String) throws -> String {
        try String(contentsOf: Self.appRoot.appendingPathComponent(path), encoding: .utf8)
    }

    private func count(_ needle: String, in text: String) -> Int { text.components(separatedBy: needle).count - 1 }

    private func allSources() throws -> [(name: String, text: String)] {
        let walker = try XCTUnwrap(FileManager.default.enumerator(at: Self.appRoot, includingPropertiesForKeys: nil))
        var files: [(String, String)] = []
        for case let file as URL in walker where file.pathExtension == "swift" {
            files.append((file.lastPathComponent, try String(contentsOf: file, encoding: .utf8)))
        }
        XCTAssertGreaterThan(files.count, 50, "the pin found the sources")
        return files
    }

    func testThePlayerLinesArePinnedWhole() throws {
        let player = try source("Screens/NativePlaybackCoordinator.swift")
        let pinned = [
            #"print("[NativePlayer] errorLog: status=\(event.errorStatusCode) scheme=\(SafeLog.scheme(event.uri))")"#,
            #"print("[NativePlayer] accessLog: scheme=\(SafeLog.scheme(access.uri)) bytes=\(access.numberOfBytesTransferred) stalls=\(access.numberOfStalls)")"#,
            #"if let url { self.servedURL = url; print("[NativePlayer] serving local port=\(url.port ?? 0) (restart)") }"#,
            #"print("[NativePlayer] serving local port=\(url.port ?? 0)")"#,
        ]
        for statement in pinned {
            XCTAssertEqual(count(statement, in: player), 1, "pinned once: \(statement)")
        }
        for gone in [#"serving \(url.absoluteString)"#, " uri=", "errorComment"] {
            XCTAssertEqual(count(gone, in: player), 0, "the old form is back: \(gone)")
        }
    }

    func testTheSessionLogIsPinnedWhole() throws {
        let session = try source("Bridge/ProfileSession.swift")
        let pinned = #"""
        enum SessionLog {
            static func start(_ session: ProfileSession, via: String) {
                emit("start slot=\(session.key.slot) kind=\(session.key.profileId == nil ? "guest" : "server") gen=\(session.generation) via=\(via)")
            }
            static func end(_ session: ProfileSession, reason: SessionEndReason) { emit("end gen=\(session.generation) reason=\(reason.rawValue)") }
            static func mountRefused(_ reason: EntryAdmission.Reason) { emit("mount refused reason=\(reason.rawValue)") }
            static func unverified() { emit("unverified list (no token)") }
            static func dropLate(_ object: String) { emit("drop late \(object)") }
            private static func emit(_ line: String) { print("[Identity] session \(line)") }
        }
        """#
        XCTAssertEqual(count(pinned, in: session), 1, "the SessionLog enum is pinned whole")
    }

    /// The count rule (Codex r1): every mention of a scanned name outside backticks, less its one
    /// declaration, must be a validated call, so a call the pattern cannot parse (a nested argument,
    /// a function reference) fails the test instead of slipping past.
    func testTheSessionLogInputsAreClosed() throws {
        let files = try allSources()
        func captures(_ pattern: String) throws -> [(name: String, groups: [String])] {
            let regex = try NSRegularExpression(pattern: pattern)
            return files.flatMap { file in
                regex.matches(in: file.text, range: NSRange(file.text.startIndex..., in: file.text)).map { match in
                    (file.name, (0..<match.numberOfRanges).map { String(file.text[Range(match.range(at: $0), in: file.text)!]) })
                }
            }
        }
        func mentions(_ name: String) throws -> Int { try captures(#"(?<!`)\b"# + name + #"\b(?!`)"#).count }

        let enterDeclarations = try captures(#"\bfunc enterProfile\("#).count
        let enters = try captures(#"\benterProfile\(\w+, \w+, via: ("[a-z]+")\)"#)
        XCTAssertEqual(enterDeclarations, 1, "enterProfile is declared once")
        XCTAssertEqual(try mentions("enterProfile") - enterDeclarations, enters.count, "an enterProfile mention is not a validated call")
        XCTAssertEqual(enters.map { $0.groups[1] }.sorted(), [#""autoenter""#, #""picker""#], "enterProfile's via is one of two literals")

        let starts = try captures(#"\bSessionLog\.start\(next, via: via\)"#)
        XCTAssertEqual(try mentions(#"SessionLog\.start"#), starts.count, "a SessionLog.start mention is not the validated call")
        XCTAssertEqual(starts.map(\.name), ["ContentView.swift"], "SessionLog.start is called once, from enterProfile")

        let dropDeclarations = try captures(#"\bstatic func dropLate\("#).count
        let drops = try captures(#"\bSessionLog\.dropLate\(("[A-Za-z]+")\)"#)
        XCTAssertEqual(dropDeclarations, 1, "dropLate is declared once")
        XCTAssertEqual(try mentions("dropLate") - dropDeclarations, drops.count, "a dropLate mention is not a validated call")
        XCTAssertEqual(
            drops.map { $0.groups[1] }.sorted(),
            [#""addonHealth""#, #""topShelf""#, #""trailerResolutionCache""#, #""watchedBadgeIndex""#],
            "dropLate is called with four literals",
        )
    }
}
