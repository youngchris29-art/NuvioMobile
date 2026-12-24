import XCTest
@testable import NuvioTV

/// `O2Source.releaseActive` and `O2Source.squashed`, the readers the O3b-m start anchors use
/// (PlayerSaveCallPathTests): the source as a Release build for the device compiles it, and a statement matched whatever
/// its wrapping.
final class O2SourceReleaseActiveTests: XCTestCase {
    func testADebugBlockIsLeftOut() {
        XCTAssertEqual(O2Source.releaseActive("a\n#if DEBUG\nb\n#endif\nc"), "a\nc")
    }

    func testTheElseSideOfDebugIsKept() {
        XCTAssertEqual(O2Source.releaseActive("#if DEBUG\nb\n#else\nr\n#endif\nc"), "r\nc")
    }

    func testAnElseifAfterDebugIsKept() {
        XCTAssertEqual(O2Source.releaseActive("#if DEBUG\nb\n#elseif os(tvOS)\nr\n#endif"), "r")
    }

    func testNotDebugKeepsItsFirstSideOnly() {
        XCTAssertEqual(O2Source.releaseActive("#if !DEBUG\nr\n#else\nb\n#endif"), "r")
    }

    func testAnotherConditionKeepsBothSides() {
        XCTAssertEqual(O2Source.releaseActive("#if os(tvOS)\nt\n#else\no\n#endif\nc"), "t\no\nc")
    }

    /// Code r3: the anchors read the device's Release text, so a simulator-only line is left out.
    func testASimulatorOnlyLineIsLeftOut() {
        XCTAssertEqual(O2Source.releaseActive("#if targetEnvironment(simulator)\ns\n#else\nd\n#endif\nc"), "d\nc")
        let wrapped = "func f() {\n    #if targetEnvironment(simulator)\n    call()\n    #endif\n}"
        XCTAssertEqual(O2Source.squashed(O2Source.releaseActive(wrapped)), "func f() { }")
    }

    func testADeviceOnlyLineIsKept() {
        XCTAssertEqual(O2Source.releaseActive("#if !targetEnvironment(simulator)\nd\n#else\ns\n#endif\nc"), "d\nc")
    }

    func testNestingIsFollowed() {
        let text = "#if os(tvOS)\na\n#if DEBUG\nb\n#if os(tvOS)\nc\n#endif\nd\n#endif\ne\n#endif\nf"
        XCTAssertEqual(O2Source.releaseActive(text), "a\ne\nf")
        XCTAssertEqual(O2Source.releaseActive("#if DEBUG\n#if os(tvOS)\nb\n#else\nb2\n#endif\n#else\nr\n#endif"), "r")
    }

    func testIndentedDirectivesAndTrailingCommentsCount() {
        XCTAssertEqual(O2Source.releaseActive("    a\n        #if DEBUG // probe\n        b\n        #endif // DEBUG\n    c"),
                       "    a\n    c")
    }

    /// The shape of `fireTrackingStart`: a DEBUG flag, then the shipped call. An `#endif` moved one line down
    /// takes the call out of Release.
    func testAMovedEndifTakesTheNextLineOutOfRelease() {
        let shipped = "func f() {\n    #if DEBUG\n    flag = true\n    #endif\n    call()\n}"
        let moved = "func f() {\n    #if DEBUG\n    flag = true\n    call()\n    #endif\n}"
        XCTAssertEqual(O2Source.squashed(O2Source.releaseActive(shipped)), "func f() { call() }")
        XCTAssertEqual(O2Source.squashed(O2Source.releaseActive(moved)), "func f() { }")
    }

    func testSquashedJoinsWrappedLines() {
        XCTAssertEqual(O2Source.squashed("  if a(x: 1,\n         y: 2) {\n\tf()\n  }\n"), "if a(x: 1, y: 2) { f() }")
    }
}
