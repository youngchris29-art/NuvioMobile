import XCTest
@testable import NuvioTV

/// S5: the subtitle body decision (`Screens/Player/SubtitleBodyPlan.swift`). A known body is either
/// the existing converter's exact output or the empty WebVTT track, never a 404.
final class SubtitleBodyPlanTests: XCTestCase {
    private let srt = Data("1\n00:00:01,000 --> 00:00:02,000\nHello\n\n2\n00:00:03,000 --> 00:00:04,500\n<i>World</i>\n".utf8)
    private let ass = Data("""
    [Script Info]
    ScriptType: v4.00+

    [V4+ Styles]
    Format: Name, Fontname, Fontsize, PrimaryColour, Alignment
    Style: Default,Arial,64,&H00FFFFFF,2

    [Events]
    Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
    Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello

    """.utf8)
    private let ssa = Data("""
    [Script Info]
    ScriptType: v4.00

    [V4 Styles]
    Format: Name, Fontname, Fontsize, PrimaryColour, Alignment
    Style: Default,Arial,64,16777215,2

    [Events]
    Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
    Dialogue: Marked=0,0:00:01.00,0:00:02.00,Default,,0000,0000,0000,,Hello

    """.utf8)
    private let vtt = Data("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello\n".utf8)
    private let tabSettingsVTT = Data("WEBVTT\n\n00:01.000 --> 00:02.000\talign:start\nHello\n".utf8)

    private func outcome(_ status: Int, _ data: Data?) -> SubtitleBodyPlan.Outcome {
        SubtitleBodyPlan.outcome(status: status, data: data, stripSdh: false)
    }

    func testStatusZeroIsTransport() {
        XCTAssertEqual(outcome(0, nil), .empty(.transport))
        XCTAssertEqual(outcome(0, srt), .empty(.transport))
    }

    func testHttp404IsHttp() {
        XCTAssertEqual(outcome(404, srt), .empty(.http(404)))
    }

    func testHttp500IsHttp() {
        XCTAssertEqual(outcome(500, nil), .empty(.http(500)))
    }

    func testAssBodyIsUnconvertible() {
        XCTAssertNil(SubtitleVTT.webVTT(from: ass, stripSdh: false), "fixture premise: the converter rejects ASS")
        XCTAssertEqual(outcome(200, ass), .empty(.unconvertible))
    }

    func testSsaBodyIsUnconvertible() {
        XCTAssertNil(SubtitleVTT.webVTT(from: ssa, stripSdh: false), "fixture premise: the converter rejects SSA")
        XCTAssertEqual(outcome(200, ssa), .empty(.unconvertible))
    }

    func testEmptyDataIsUnconvertible() {
        XCTAssertEqual(outcome(200, Data()), .empty(.unconvertible))
    }

    func testNilDataWith200IsUnconvertible() {
        XCTAssertEqual(outcome(200, nil), .empty(.unconvertible))
    }

    func testSrtConvertsToConverterOutput() throws {
        let expected = try XCTUnwrap(SubtitleVTT.webVTT(from: srt, stripSdh: false))
        XCTAssertEqual(outcome(200, srt), .vtt(expected))
        let stripped = try XCTUnwrap(SubtitleVTT.webVTT(from: srt, stripSdh: true))
        XCTAssertEqual(SubtitleBodyPlan.outcome(status: 206, data: srt, stripSdh: true), .vtt(stripped))
    }

    func testValidVTTEqualsConverterOutput() throws {
        let expected = try XCTUnwrap(SubtitleVTT.webVTT(from: vtt, stripSdh: false))
        XCTAssertEqual(outcome(200, vtt), .vtt(expected))
    }

    func testTabSettingsVTTEqualsConverterOutput() throws {
        let expected = try XCTUnwrap(SubtitleVTT.webVTT(from: tabSettingsVTT, stripSdh: false))
        XCTAssertEqual(outcome(200, tabSettingsVTT), .vtt(expected))
    }

    func testEmptyVTTShiftIsNoop() {
        XCTAssertEqual(SubtitleBodyPlan.emptyVTT, "WEBVTT\n\n")
        XCTAssertEqual(SubtitleVTT.shift(SubtitleBodyPlan.emptyVTT, offsetMs: 1500), SubtitleBodyPlan.emptyVTT)
        XCTAssertEqual(SubtitleVTT.shift(SubtitleBodyPlan.emptyVTT, offsetMs: -1500), SubtitleBodyPlan.emptyVTT)
    }
}
