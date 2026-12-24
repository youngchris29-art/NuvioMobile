import Foundation
import SharedCore
import XCTest
@testable import NuvioTV

/// O2 Stage A (docs/batch-open-reports-spec-o2.md revision 5, section 9, NuvioTVTests): the pieces the
/// Stage A Swift tests share. A recording `PlaybackRecorderBackend` (no repositories, no network), a
/// context builder that takes the viewing's owner, and a source reader for the lints. Ids are made up.
///
/// Step 1 (tests first): these tests are red by compile until step 2 adds `PlaybackContext.owner`,
/// `PlaybackSaveKind`, `SaveKindRule`, `record(…, kind:, …)`, `writeProgress(…, kind:)`, the ledger's
/// kind and `MPVTrackingFlow` (the names and signatures are listed in the step 1 report).
enum O2Fixture {
    /// A signed-in owner (slot 1, a server row).
    static func owner(slot: Int32 = 1, account: String = "user-fake-o2", row: String = "srv-fake-o2") -> PlaybackOwner {
        PlaybackOwner(ref: ProfileRef(account: AccountKeyAccount(userId: account), slot: slot,
                                      incarnation: IncarnationServer(id: row)))
    }

    /// A movie context owned by `owner` (nil: an unowned viewing, the capture was refused).
    static func context(owner: PlaybackOwner?, videoId: String = "tt-o2") -> PlaybackContext {
        PlaybackContext(
            url: URL(string: "https://example.invalid/\(videoId).mkv")!, title: "Movie", contentType: "movie",
            parentMetaId: videoId, videoId: videoId, season: nil, episode: nil, poster: nil, background: nil,
            providerName: nil, providerAddonId: nil, streamTitle: nil, streamSubtitle: nil, externalSubtitles: [],
            owner: owner)
    }
}

/// Records every dispatch the recorder makes, the save kind included; the Trakt build completes on demand.
@MainActor
final class O2RecordingBackend: PlaybackRecorderBackend {
    final class Targets: TrackerScrobbleTargets {}

    struct Write: Equatable {
        let positionMs: Int64
        let kind: PlaybackSaveKind
    }

    /// Rev 2.1: every note, write, start and stop, in the order the recorder made them (percents as sent).
    enum Event: Equatable {
        case note(percent: Float)
        case write(positionMs: Int64, kind: PlaybackSaveKind)
        case traktStart
        case traktStop(percent: Float)
        case tracker(TrackerScrobbleDispatch, percent: Double)
    }

    var trail: [Event] = []
    var writes: [Write] = []
    var startProfiles: [Int32] = []
    var stopProfiles: [Int32] = []
    var trackerDispatches: [(TrackerScrobbleDispatch, Int32)] = []
    private var buildCompletion: (@MainActor (TraktItemBox?) -> Void)?

    var kinds: [PlaybackSaveKind] { writes.map(\.kind) }

    func noteSessionProgress(owner: PlaybackOwner, item: TraktItemBox, percent: Float) { trail.append(.note(percent: percent)) }
    func writeProgress(context: PlaybackContext, snapshot: PlayerPlaybackSnapshot, kind: PlaybackSaveKind) {
        writes.append(Write(positionMs: snapshot.positionMs, kind: kind))
        trail.append(.write(positionMs: snapshot.positionMs, kind: kind))
    }
    func buildTraktItem(context: PlaybackContext, completion: @escaping @MainActor (TraktItemBox?) -> Void) {
        buildCompletion = completion
    }
    func scrobbleStart(owner: PlaybackOwner, item: TraktItemBox, percent: Float) { startProfiles.append(owner.ref.slot); trail.append(.traktStart) }
    func scrobbleStop(owner: PlaybackOwner, item: TraktItemBox, percent: Float) {
        stopProfiles.append(owner.ref.slot)
        trail.append(.traktStop(percent: percent))
    }
    func openTrackerTargets(context: PlaybackContext) -> TrackerScrobbleTargets? { Targets() }
    func dispatchTracker(_ action: TrackerScrobbleDispatch, targets: TrackerScrobbleTargets, owner: PlaybackOwner,
                         percent: Double, completion: (@MainActor () -> Void)?) {
        trackerDispatches.append((action, owner.ref.slot))
        trail.append(.tracker(action, percent: percent))
        completion?()
    }

    func finishBuild() { let c = buildCompletion; buildCompletion = nil; c?(TraktItemBox(nil)) }
}

/// The app's Swift sources, read from the checkout (as LogStatementPinTests).
enum O2Source {
    static let appRoot = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("NuvioTV")

    static func text(_ path: String) throws -> String {
        try String(contentsOf: appRoot.appendingPathComponent(path), encoding: .utf8)
    }

    /// Every `.swift` file under `NuvioTV/`, by its path relative to it.
    static func all() throws -> [(path: String, text: String)] {
        let walker = try XCTUnwrap(FileManager.default.enumerator(at: appRoot, includingPropertiesForKeys: nil))
        var files: [(String, String)] = []
        let rootPath = appRoot.standardizedFileURL.path
        for case let file as URL in walker where file.pathExtension == "swift" {
            let path = String(file.standardizedFileURL.path.dropFirst(rootPath.count + 1))
            files.append((path, try String(contentsOf: file, encoding: .utf8)))
        }
        XCTAssertGreaterThan(files.count, 50, "the lint found the sources")
        return files
    }

    static func count(_ needle: String, in text: String) -> Int { text.components(separatedBy: needle).count - 1 }

    /// The call or declaration opened by the first `(` at or after `from`, through its matching `)`.
    static func balanced(_ text: String, from: String.Index) -> Substring? {
        guard let open = text[from...].firstIndex(of: "(") else { return nil }
        var depth = 0
        var index = open
        while index < text.endIndex {
            switch text[index] {
            case "(": depth += 1
            case ")":
                depth -= 1
                if depth == 0 { return text[from...index] }
            default: break
            }
            index = text.index(after: index)
        }
        return nil
    }

    /// Every `PlaybackContext(` construction in `text` (the struct's own declaration excluded), call text included.
    static func contextConstructions(in text: String) -> [Substring] {
        var result: [Substring] = []
        var search = text.startIndex
        while let range = text.range(of: "PlaybackContext(", range: search..<text.endIndex) {
            if let call = balanced(text, from: range.lowerBound) { result.append(call) }
            search = range.upperBound
        }
        return result
    }

    /// `text` as a Release build for the Apple TV device compiles it (O3b-m code r2 and r3): the lines under
    /// `#if DEBUG` and `#if targetEnvironment(simulator)` (and under the `#else` or `#elseif` of their negations)
    /// are left out, and so is every directive line. Any other condition keeps both of its sides. Nesting-aware;
    /// a comment after a directive is ignored.
    static func releaseActive(_ text: String) -> String {
        enum Kind { case off, on, other }   // off: false on the device in Release; on: true there
        var frames: [(kind: Kind, otherSide: Bool)] = []
        var kept: [Substring] = []
        for line in text.split(separator: "\n", omittingEmptySubsequences: false) {
            var directive = line.trimmingCharacters(in: .whitespaces)
            if let comment = directive.range(of: "//") { directive = String(directive[..<comment.lowerBound]) }
            directive = directive.trimmingCharacters(in: .whitespaces)
            if directive.hasPrefix("#if") {
                let condition = directive.dropFirst(3).trimmingCharacters(in: .whitespaces)
                let kind: Kind = ["DEBUG", "targetEnvironment(simulator)"].contains(condition) ? .off
                    : ["!DEBUG", "!targetEnvironment(simulator)"].contains(condition) ? .on : .other
                frames.append((kind, false))
                continue
            }
            if directive.hasPrefix("#else") || directive.hasPrefix("#elseif") {
                if !frames.isEmpty { frames[frames.count - 1].otherSide = true }
                continue
            }
            if directive.hasPrefix("#endif") {
                if !frames.isEmpty { frames.removeLast() }
                continue
            }
            let compiled = frames.allSatisfy { frame in
                switch frame.kind {
                case .off: return frame.otherSide
                case .on: return !frame.otherSide
                case .other: return true
                }
            }
            if compiled { kept.append(line) }
        }
        return kept.joined(separator: "\n")
    }

    /// `text` with every run of whitespace (line breaks included) as one space, so a statement matches whole
    /// whatever its line wrapping.
    static func squashed(_ text: String) -> String {
        text.split(whereSeparator: \.isWhitespace).joined(separator: " ")
    }

    /// A function's body: from the line declaring `signature` to the first line that is exactly `indent}`.
    static func body(of signature: String, in text: String, indent: String = "    ") throws -> Substring {
        let start = try XCTUnwrap(text.range(of: signature), "no \(signature)")
        let end = try XCTUnwrap(text.range(of: "\n\(indent)}\n", range: start.upperBound..<text.endIndex), "no end of \(signature)")
        return text[start.lowerBound..<end.upperBound]
    }
}
