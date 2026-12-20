import XCTest

/// O3a-log I4 (brief 1.1, 2.3): the player and session log statements are pinned whole. Each file
/// holds the statement's full text exactly once, so a reverted or appended interpolation fails. The
/// `SessionLog` enum is pinned whole (every helper and `emit`'s `print`), and its two string inputs
/// have closed provenance: `start`'s `via` is passed only `"autoenter"` or `"picker"` through
/// `ContentView.enterProfile`, and `dropLate` is called only with literals, at four callers. A
/// regression aid for the named statements; other `print` lines are not covered.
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

    func testTheSessionLogInputsAreClosed() throws {
        let files = try allSources()
        var starts: [String] = []
        var drops: [String] = []
        var enters: [String] = []
        let dropLate = try NSRegularExpression(pattern: #"SessionLog\.dropLate\(([^)]*)\)"#)
        let enter = try NSRegularExpression(pattern: #"enterProfile\([^)]*via: ([^)]*)\)"#)
        for (name, text) in files {
            let range = NSRange(text.startIndex..., in: text)
            starts += Array(repeating: name, count: count("SessionLog.start(", in: text))
            for match in dropLate.matches(in: text, range: range) {
                drops.append(String(text[Range(match.range(at: 1), in: text)!]))
            }
            for match in enter.matches(in: text, range: range) {
                let via = String(text[Range(match.range(at: 1), in: text)!])
                if via != "String" { enters.append(via) } // the function's own declaration
            }
        }
        XCTAssertEqual(starts, ["ContentView.swift"], "SessionLog.start is called once, from enterProfile")
        let content = try source("ContentView.swift")
        XCTAssertEqual(count("SessionLog.start(next, via: via)", in: content), 1)
        XCTAssertEqual(enters.sorted(), [#""autoenter""#, #""picker""#], "enterProfile's via is one of two literals")
        XCTAssertEqual(
            drops.sorted(),
            [#""addonHealth""#, #""topShelf""#, #""trailerResolutionCache""#, #""watchedBadgeIndex""#],
            "dropLate is called with four literals",
        )
    }
}
