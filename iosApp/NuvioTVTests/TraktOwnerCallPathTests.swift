import Foundation
import XCTest
@testable import NuvioTV

/// O2 B1a (docs/batch-open-reports-spec-o2.md 2.4.4 item 9, I3 extended to the Trakt sites, r9b):
/// - every Swift Trakt call names the viewing's owner (`owner:` first), and none reads the slot from
///   ActiveProfileProvider;
/// - B12's skip line is pinned, with no ids;
/// - the SharedCore header (the Debug sim framework, built from this checkout) shows none of the
///   current-profile reads or their answer types, so Swift cannot call them.
final class TraktOwnerCallPathTests: XCTestCase {
    private let ownedCalls = ["scrobbleStart(", "scrobbleStop(", "noteSessionProgress(", "buildItem("]

    func testEveryTraktCallNamesItsOwner() throws {
        var calls = 0
        for (path, text) in try O2Source.all() {
            var search = text.startIndex
            while let found = text.range(of: "TraktScrobbleRepository.shared.", range: search..<text.endIndex) {
                search = found.upperBound
                let rest = text[found.upperBound...]
                guard let name = ownedCalls.first(where: { rest.hasPrefix($0) }) else { continue }
                let open = text.index(found.upperBound, offsetBy: name.count - 1)
                let args = try XCTUnwrap(O2Source.balanced(text, from: open), "\(path): unbalanced \(name)")
                calls += 1
                let firstLabel = args.dropFirst().drop(while: { $0.isWhitespace || $0.isNewline })
                XCTAssertTrue(firstLabel.hasPrefix("owner:"), "\(path): \(name) without owner: first\n\(args.prefix(160))")
                XCTAssertFalse(args.contains("ActiveProfileProvider"), "\(path): \(name) reads the active slot")
            }
        }
        // The recorder's four (note, build, start, stop) and mpv's four.
        XCTAssertEqual(calls, 8, "a Trakt call site was added or removed: review it")
    }

    func testTheUnownedSkipLineCarriesNoIds() {
        XCTAssertEqual(PlaybackProgressRecorder.unownedSkipLine, "[WatchState] tracker skipped reason=unowned provider=trakt")
    }

    func testMpvMakesNoTraktCallForAnUnownedViewing() throws {
        let mpv = try O2Source.text("Screens/MPVPlayerView.swift")
        let start = try O2Source.body(of: "private func startTraktScrobble() {", in: mpv)
        let guardOwner = try XCTUnwrap(start.range(of: "guard let owner = context.owner else"), "the unowned guard")
        let build = try XCTUnwrap(start.range(of: "TraktScrobbleRepository.shared.buildItem("), "the build")
        XCTAssertLessThan(guardOwner.lowerBound, build.lowerBound, "the guard comes before any Trakt call")
        XCTAssertTrue(start.contains("PlaybackProgressRecorder.unownedSkipLine"), "the skip line is logged")
    }

    // MARK: SharedCore header (r9b)

    private var header: URL {
        URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("shared/build/bin/tvosSimulatorArm64/debugFramework/SharedCore.framework/Headers/SharedCore.h")
    }

    func testTheSharedCoreHeaderHidesTheCurrentProfileReads() throws {
        // Declarations only: a doc comment may name a Kotlin function (TraktOwnerPort's points at the issuer).
        let text = try String(contentsOf: header, encoding: .utf8)
            .replacingOccurrences(of: #"/\*[\s\S]*?\*/"#, with: "", options: .regularExpression)
        // The header is current: the owned API B1a adds is there.
        XCTAssertTrue(text.contains("scrobbleStopOwner:"), "stale header: rebuild SharedCore")
        for hidden in ["credentialForCurrent", "credentialForSlot", "currentAccountSlug", "buildItemCurrent",
                       "scrobbleStartCurrent", "scrobbleStopCurrent", "credentialFor", "connectionFor"] {
            XCTAssertFalse(text.contains(hidden), "SharedCore.h shows \(hidden)")
        }
        for type in ["TraktCurrentCredential", "TraktCredential"] {
            let pattern = try NSRegularExpression(pattern: "\\b\\w*\(type)\\b")
            let hits = pattern.matches(in: text, range: NSRange(text.startIndex..., in: text))
                .compactMap { Range($0.range, in: text).map { String(text[$0]) } }
                .filter { $0.hasSuffix(type) }
            XCTAssertEqual(hits, [], "SharedCore.h shows \(type)")
        }
    }
}
