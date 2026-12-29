import SwiftUI
import XCTest
@testable import NuvioTV

/// The audio tab's track rows as laid out, hosted at the audio popover's content size.
@MainActor
final class PlayerAudioRowLayoutTests: XCTestCase {

    private static let pane = CGSize(width: 1132, height: 472)
    private static let reporter = "fre · French Québécois AC-3 5.1 @ 448 Kb/s (ac3)"
    private static let longer = "fre · French Québécois (VFQ) DTS-HD MA + DTS:X 7.1 @ 4608 kbps - Commentary (dts)"
    private static let veryLong = String(String(repeating: "fre · French Québécois commentary with the director and cast ", count: 5)
        .prefix(244)) + " (dts)"

    private var retained: [UIWindow] = []

    override func tearDown() {
        retained.forEach { $0.isHidden = true }
        retained = []
        super.tearDown()
    }

    private func model() -> PlayerTopPanelModel {
        let context = PlaybackContext(
            url: URL(string: "https://cdn.example.com/a.mkv")!, title: "Film", contentType: "movie",
            parentMetaId: "tt1", videoId: "tt1", season: nil, episode: nil, poster: nil,
            background: nil, providerName: nil, providerAddonId: nil,
            streamTitle: nil, streamSubtitle: nil, externalSubtitles: [], owner: nil)
        return PlayerTopPanelModel(info: PlayerPanelInfo(header: NativeInfoHeader(context: context)))
    }

    private func spin(_ seconds: TimeInterval) { RunLoop.current.run(until: Date().addingTimeInterval(seconds)) }

    private func host(_ view: some View) -> UIWindow {
        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 1920, height: 1080))
        window.rootViewController = UIHostingController(
            rootView: view.frame(width: Self.pane.width, height: Self.pane.height, alignment: .topLeading))
        window.makeKeyAndVisible()
        retained.append(window)
        spin(0.6)
        return window
    }

    /// The audio tab as mpv shows it (with the Sound rows), one track row per title.
    private func audioTab(_ titles: [String]) -> SubtitleStyleProbe {
        let m = model()
        m.audioEffects = PlayerAudioEffectsState(boostDb: 0, mode: .off)
        m.audio = titles.enumerated().map {
            PlayerPanelOption(id: "\($0.offset + 1)", title: $0.element, group: .audio, isSelected: $0.offset == 0)
        }
        let probe = SubtitleStyleProbe()
        _ = host(PlayerAudioTab(model: m).environment(\.subtitleStyleProbe, probe))
        return probe
    }

    private func sizes(_ probe: SubtitleStyleProbe, _ id: String = "1") throws -> (title: CGSize, full: CGSize, line: CGFloat) {
        let title = try XCTUnwrap(probe.audioTitles[id], "no laid-out title")
        let full = try XCTUnwrap(probe.audioTitlesFull[id], "no full copy")
        XCTAssertGreaterThan(probe.audioLineHeight, 0, "no one-line height")
        return (title, full, probe.audioLineHeight)
    }

    private func assertGeometry(_ probe: SubtitleStyleProbe, file: StaticString = #filePath, line: UInt = #line) throws {
        let view = try XCTUnwrap(probe.audioViewport, "no viewport", file: file, line: line)
        // The track list takes what the 520 pt column and the gap leave.
        XCTAssertEqual(view.width, Self.pane.width - 520 - Theme.Spacing.screen, accuracy: 1, "right column", file: file, line: line)
        XCTAssertFalse(probe.audioTitles.isEmpty, file: file, line: line)
        for (id, title) in probe.audioTitles {
            let row = try XCTUnwrap(probe.audioRows[id], "no row \(id)", file: file, line: line)
            XCTAssertLessThanOrEqual(title.width, row.width, "title \(id) wider than its row", file: file, line: line)
        }
    }

    func testReporterTitleIsShownWhole() throws {
        let probe = audioTab([Self.reporter, Self.longer])
        let s = try sizes(probe)
        print("AUDIOROW reporter title=\(s.title) full=\(s.full) line=\(s.line) row=\(probe.audioRows["1"] ?? .zero) view=\(probe.audioViewport ?? .zero)")
        XCTAssertEqual(s.title.height, s.full.height, accuracy: 0.5, "the title is cut")
        XCTAssertGreaterThan(s.title.height, s.line * 1.5, "expected at least two lines")
        let second = try sizes(probe, "2")
        print("AUDIOROW longer (\(Self.longer.count)) title=\(second.title) full=\(second.full)")
        // Three lines measure a point or two over three times the rounded one-line height.
        XCTAssertLessThanOrEqual((second.title.height / second.line).rounded(), 3, "more than three lines")
        try assertGeometry(probe)
    }

    func testVeryLongTitleStopsAtThreeLines() throws {
        XCTAssertEqual(Self.veryLong.count, 250)
        let probe = audioTab([Self.veryLong])
        let s = try sizes(probe)
        print("AUDIOROW veryLong title=\(s.title) full=\(s.full) line=\(s.line)")
        XCTAssertEqual((s.title.height / s.line).rounded(), 3, "not three lines: \(s.title.height) of \(s.line)")
        XCTAssertGreaterThan(s.full.height, s.title.height)
        try assertGeometry(probe)
    }

    // MARK: Rows that keep one line

    /// The height of one row as a caller that passes no line limit builds it (`lineLimit` for the control).
    private func rowHeight(_ prefix: String, _ title: String, lineLimit: Int? = nil) -> CGFloat {
        let option = PlayerPanelOption(id: "1", title: title, group: .audio, isSelected: false)
        var row = PlayerPanelOptionRow(option: option, identifierPrefix: prefix) {}
        if let lineLimit { row.titleLineLimit = lineLimit }
        return UIHostingController(rootView: row).sizeThatFits(in: CGSize(width: 500, height: 1000)).height
    }

    /// SwiftUI's scroll view cannot be measured from here, so this pins the row the three lists build,
    /// not the lists.
    func testSubtitleChapterAndModeRowsStayOneLine() {
        for prefix in ["player.panel.subtitle", "player.panel.chapter", "player.panel.audioFx.mode"] {
            XCTAssertEqual(rowHeight(prefix, Self.veryLong), rowHeight(prefix, "A"), accuracy: 0.5, "\(prefix) wrapped")
        }
        // Control: the measurement does see a wrapped title.
        XCTAssertGreaterThan(rowHeight("player.panel.audio", Self.veryLong, lineLimit: 3),
                             rowHeight("player.panel.audio", "A") + 20)
    }
}
