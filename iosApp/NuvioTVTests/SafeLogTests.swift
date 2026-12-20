import XCTest
@testable import NuvioTV

/// O3a-log (brief 2.3, M145): `SafeLog.scheme` is a closed map: `http`, `https`, `other` or `none`.
/// No host, path or query ever comes out. The markers are made up.
final class SafeLogTests: XCTestCase {
    func testTheSchemeIsAClosedWord() {
        XCTAssertEqual(SafeLog.scheme(nil), "none")
        XCTAssertEqual(SafeLog.scheme("https://cdn7f3aSECRET.example.invalid/v/SECRET.m3u8?token=SECRET"), "https")
        XCTAssertEqual(SafeLog.scheme("HTTP://host.example.invalid/SECRET"), "http")
        XCTAssertEqual(SafeLog.scheme("file:///private/SECRET/stream.ts"), "other")
        XCTAssertEqual(SafeLog.scheme("magnet:?xt=urn:btih:SECRET"), "other")
        XCTAssertEqual(SafeLog.scheme("not a url SECRET"), "none")
        XCTAssertEqual(SafeLog.scheme(""), "none")
    }

    func testNoInputLeaksIntoTheWord() {
        let inputs = ["https://SECRET:SECRET@SECRET.example.invalid:8443/SECRET", "SECRET://x", "SECRET", "//SECRET.example.invalid/a"]
        for input in inputs {
            XCTAssertFalse(SafeLog.scheme(input).contains("SECRET"), "scheme(\(input.count) chars) leaked its input")
            XCTAssertTrue(["http", "https", "other", "none"].contains(SafeLog.scheme(input)))
        }
    }
}
