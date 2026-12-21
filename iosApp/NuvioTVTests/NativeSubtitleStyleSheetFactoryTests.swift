import SharedCore
import XCTest
@testable import NuvioTV

/// S5-fix F2: the Apple sheet's background outcome is read once, before the sheet is built, and
/// belongs to that sheet. A reopen or a replaced player builds a new sheet from a new read; nothing
/// from an older sheet carries over.
@MainActor
final class NativeSubtitleStyleSheetFactoryTests: XCTestCase {

    private func model() -> PlayerTopPanelModel {
        let context = PlaybackContext(
            url: URL(string: "https://cdn.example.com/a.mkv")!, title: "Film", contentType: "movie",
            parentMetaId: "tt1", videoId: "tt1", season: nil, episode: nil, poster: nil,
            background: nil, providerName: nil, providerAddonId: nil,
            streamTitle: nil, streamSubtitle: nil, externalSubtitles: [], owner: nil)
        return PlayerTopPanelModel(info: PlayerPanelInfo(header: NativeInfoHeader(context: context)))
    }

    /// A stub MediaAccessibility reader that counts its calls.
    private final class StubReader {
        var usesContent: Bool
        private(set) var reads = 0
        init(usesContent: Bool) { self.usesContent = usesContent }
        func read() -> AppleCaptionBackgroundRule.Input {
            reads += 1
            return .init(backgroundOpacityUsesContent: usesContent)
        }
    }

    func testOneSheetIsOneReadAndStartsFromIt() {
        for (usesContent, want) in [(false, AppleCaptionBackgroundRule.Outcome.system), (true, .app)] {
            let stub = StubReader(usesContent: usesContent)
            let sheet = NativeSubtitleStyleSheet.make(model: model(), read: stub.read, onDone: {})
            XCTAssertEqual(stub.reads, 1, "one read per sheet, made before it exists")
            XCTAssertEqual(sheet.initialBackgroundOutcome, want)
        }
    }

    func testReopenReadsAgainAndLeavesTheFirstSheetAlone() {
        let m = model()
        let stub = StubReader(usesContent: false)
        let first = NativeSubtitleStyleSheet.make(model: m, read: stub.read, onDone: {})
        stub.usesContent = true
        let second = NativeSubtitleStyleSheet.make(model: m, read: stub.read, onDone: {})
        XCTAssertEqual(stub.reads, 2, "the reopen made a fresh read")
        XCTAssertEqual(second.initialBackgroundOutcome, .app)
        XCTAssertEqual(first.initialBackgroundOutcome, .system, "the first sheet keeps its own value")
    }

    func testReplacedPlayerReadsAfresh() {
        let stub = StubReader(usesContent: true)
        let old = NativeSubtitleStyleSheet.make(model: model(), read: stub.read, onDone: {})
        stub.usesContent = false
        let newModel = model()
        let fresh = NativeSubtitleStyleSheet.make(model: newModel, read: stub.read, onDone: {})
        XCTAssertEqual(stub.reads, 2)
        XCTAssertTrue(fresh.model === newModel)
        XCTAssertEqual(fresh.initialBackgroundOutcome, .system, "nothing from the old sheet")
        XCTAssertEqual(old.initialBackgroundOutcome, .app)
    }

    /// The sheet's re-read (on becoming active) goes through the same reader and the same rule, and
    /// reads nothing until it is called.
    func testTheReReadUsesTheSameReader() {
        let stub = StubReader(usesContent: false)
        let sheet = NativeSubtitleStyleSheet.make(model: model(), read: stub.read, onDone: {})
        XCTAssertEqual(stub.reads, 1)
        stub.usesContent = true
        XCTAssertEqual(sheet.readBackgroundOutcome(), .app)
        XCTAssertEqual(stub.reads, 2)
    }
}
