import XCTest
@testable import NuvioTV

/// O1s S6 (S-T8): the survivor classification of the spec's 1.3 as a list, and the source lint that
/// keeps it honest. It proves only that every survivor was classified, not that the ownership claim
/// holds (the lifecycle and seam tests do that). Fails when (a) a `static let shared` outside
/// `#if DEBUG` names a type not in the list, (b) `ContentView` declares `@State`, `@StateObject` or
/// `@ObservedObject` state not in the list, (c) a list entry names a type that no longer exists.
final class ProfileSessionLintTests: XCTestCase {
    enum Kind { case owned, dropsLate, gate, independent }
    struct Entry { let kind: Kind; let reason: String }

    private static func e(_ kind: Kind, _ reason: String) -> Entry { Entry(kind: kind, reason: reason) }

    /// Singletons (`static let shared`), by the type that declares them.
    static let singletons: [String: Entry] = [
        "WatchedBadgeIndex": e(.owned, "per-profile watched keys: seeded at start, emptied and cancelled at end"),
        "AddonHealthStore": e(.owned, "its own snapshots map and a Task hop carrying the emitted map"),
        "TrailerResolutionCache": e(.owned, "answers depend on the Metadata Language and hold playback URLs; cleared with an epoch at end"),
        "ProfileFrameModel": e(.gate, "carries the S4 preflight; watchers re-read current values"),
        "TrackerReturnChain": e(.dropsLate, "holds tracker stops for 20 s; writes gated by PlaybackWriteGate"),
        "IdentityModel": e(.independent, "identity plumbing: account and slot scope"),
        "IdentityCoverWindow": e(.independent, "identity plumbing: the cover window"),
        "TitleLogoStore": e(.independent, "title artwork keyed by title and TMDB scope"),
        "StageLocalizedCopyStore": e(.independent, "localized copy keyed by title and TMDB scope"),
        "TrailerZoomCache": e(.independent, "per trailer, self-expiring"),
        "TrailerPositionHandoff": e(.independent, "per trailer, self-expiring"),
        "TrailerReturnHandoff": e(.independent, "per trailer, self-expiring"),
        "TrailerLocalHLS": e(.independent, "per stream, self-expiring tokens"),
        "InlineTrailerCoordinator": e(.independent, "one player and one extraction at a time, no profile data"),
        "ArtworkColorStore": e(.independent, "image-derived, keyed by URL"),
        "CardDepthRasterCache": e(.independent, "image-derived, keyed by style"),
        "AmbientWashCache": e(.independent, "image-derived, keyed by title"),
        "BadgeImageCache": e(.independent, "image-derived, keyed by badge"),
        "AnimatedGifCache": e(.independent, "NSCache keyed by URL"),
        "AddonsTabActivity": e(.independent, "whether the Add-ons tab is on screen, and the one fetch its opening starts; leaving the profile cancels it"),
        "ViewerInputClock": e(.independent, "input state"),
        "NetworkPathMonitor": e(.independent, "network state"),
        "MenuExitShield": e(.independent, "input state"),
        "TrailerListenerDebug": e(.independent, "diagnostic lines, no profile data"),
        "TrailerPipelineCounters": e(.independent, "diagnostic counters, no profile data"),
        "CollectionFocusFrameSampler": e(.independent, "diagnostic samples, no profile data"),
        "StageStripProbe": e(.independent, "diagnostic samples, no profile data"),
    ]

    /// `ContentView`'s state, by property name.
    static let contentViewState: [String: Entry] = [
        "auth": e(.independent, "account level; its changes leave through EnteredScopeRule"),
        "profiles": e(.independent, "the picker's list; selectAndEnter carries EntryAdmission"),
        "profileFrame": e(.gate, "the session gate"),
        "posterStyle": e(.owned, "reseeded at session start"),
        "cardDepth": e(.owned, "reseeded at session start"),
        "appTheme": e(.owned, "reseeded at session start"),
        "home": e(.owned, "stopped at session end"),
        "topShelf": e(.owned, "empty snapshot at session end"),
        "entered": e(.independent, "the session's own flag"),
        "identity": e(.independent, "account and slot scope"),
        "enteredIdentity": e(.independent, "the identity the shell entered under; replaced by session.key"),
        "session": e(.independent, "the session itself"),
        "autoEnterLatch": e(.independent, "once-per-launch latch"),
        "startupUnlock": e(.independent, "the remembered PIN row, reset by its own events"),
        "selectedTab": e(.owned, "reset at a new session"),
        "settingsPath": e(.owned, "reset at a new session"),
        "settingsLastCategory": e(.owned, "reset at a new session"),
        "pendingThemeSwatchFocus": e(.owned, "reset at a new session"),
        "pendingAppearanceRowFocus": e(.owned, "reset at a new session"),
        "deepLink": e(.owned, "nil at session end"),
        "heldLink": e(.independent, "a link waiting for an entry; HeldLinkLatch binds it to its account"),
        "pendingExternalReturnURL": e(.independent, "an external player's return, owned by O1c"),
    ]

    // MARK: matchers (pure, so the self-test can plant violations)

    private enum Branch { case debug, notDebug, other }

    /// The types declaring a `static let shared` outside `#if DEBUG`.
    static func sharedDeclarers(in source: String) -> [String] {
        let lines = source.components(separatedBy: "\n")
        var stack: [Branch] = []
        var found: [String] = []
        for (index, line) in lines.enumerated() {
            let t = line.trimmingCharacters(in: .whitespaces)
            if t.hasPrefix("#if") {
                stack.append(t == "#if DEBUG" ? .debug : (t == "#if !DEBUG" ? .notDebug : .other))
            } else if t.hasPrefix("#else"), let last = stack.popLast() {
                stack.append(last == .debug ? .notDebug : (last == .notDebug ? .debug : .other))
            } else if t.hasPrefix("#endif") {
                _ = stack.popLast()
            } else if t.range(of: #"\bstatic let shared\b"#, options: .regularExpression) != nil, !stack.contains(.debug),
                      !t.hasPrefix("//"), !t.hasPrefix("///") {
                found.append(enclosingType(lines: lines, at: index))
            }
        }
        return found
    }

    private static func indent(_ line: String) -> Int { line.prefix { $0 == " " }.count }

    private static func enclosingType(lines: [String], at index: Int) -> String {
        let own = indent(lines[index])
        let pattern = #"^\s*(?:[@\w]+\s+)*(?:class|struct|enum|actor|extension)\s+(\w+)"#
        for i in stride(from: index - 1, through: 0, by: -1) where indent(lines[i]) < own {
            let line = lines[i]
            guard let range = line.range(of: pattern, options: .regularExpression),
                  let name = line[range].split(whereSeparator: { !($0.isLetter || $0.isNumber || $0 == "_") }).last
            else { continue }
            return String(name)
        }
        return "?"
    }

    /// The names of `@State`, `@StateObject` and `@ObservedObject` properties `ContentView` declares
    /// outside `#if DEBUG`.
    static func contentViewStateNames(in source: String) -> [String] {
        guard let start = source.range(of: "struct ContentView") else { return [] }
        var stack: [Branch] = []
        var names: [String] = []
        for line in source[start.lowerBound...].components(separatedBy: "\n") {
            if line.hasPrefix("}") { break }
            let t = line.trimmingCharacters(in: .whitespaces)
            if t.hasPrefix("#if") {
                stack.append(t == "#if DEBUG" ? .debug : .other)
            } else if t.hasPrefix("#endif") {
                _ = stack.popLast()
            } else if !stack.contains(.debug), !t.hasPrefix("//"), indent(line) == 4,
                      let range = t.range(of: #"^@(?:State|StateObject|ObservedObject)\s+(?:private\s+)?var\s+(\w+)"#, options: .regularExpression),
                      let name = t[range].split(separator: " ").last {
                names.append(String(name))
            }
        }
        return names
    }

    // MARK: lint

    private static let sourceRoot = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("NuvioTV")

    private func sources() throws -> [(name: String, text: String)] {
        let walker = try XCTUnwrap(FileManager.default.enumerator(at: Self.sourceRoot, includingPropertiesForKeys: nil))
        var files: [(String, String)] = []
        for case let file as URL in walker where file.pathExtension == "swift" {
            files.append((file.lastPathComponent, try String(contentsOf: file, encoding: .utf8)))
        }
        XCTAssertGreaterThan(files.count, 50, "the lint found the sources")
        return files
    }

    func testEveryStaticSharedIsClassified() throws {
        var unclassified: [String] = []
        for (name, text) in try sources() {
            for type in Self.sharedDeclarers(in: text) where Self.singletons[type] == nil {
                unclassified.append("\(name): \(type)")
            }
        }
        XCTAssertEqual(unclassified, [], "classify each in ProfileSessionLintTests.singletons (owned, drops late or independent, with a reason)")
    }

    func testEveryContentViewStateIsClassified() throws {
        let text = try String(contentsOf: Self.sourceRoot.appendingPathComponent("ContentView.swift"), encoding: .utf8)
        let declared = Self.contentViewStateNames(in: text)
        XCTAssertGreaterThan(declared.count, 10, "the matcher found ContentView's state")
        XCTAssertEqual(declared.filter { Self.contentViewState[$0] == nil }, [],
                       "classify each in ProfileSessionLintTests.contentViewState")
    }

    func testNoListEntryNamesAThatNoLongerExists() throws {
        let all = try sources().map(\.text).joined(separator: "\n")
        let declaredState = Set(Self.contentViewStateNames(in: try String(
            contentsOf: Self.sourceRoot.appendingPathComponent("ContentView.swift"), encoding: .utf8)))
        var stale: [String] = Self.singletons.keys.filter {
            all.range(of: #"\b(?:class|struct|enum|actor)\s+\#($0)\b"#, options: .regularExpression) == nil
        }
        stale += Self.contentViewState.keys.filter { !declaredState.contains($0) }
        XCTAssertEqual(stale.sorted(), [], "remove the entry or restore the type")
    }

    /// BUG-267: the appearance values are set once, after the deep-link cover, so the cover's content
    /// gets them too (`DetailActionSquareUITests.testADeepLinkedDetailHasSquareButtons` reads the effect).
    func testAppearanceIsSetOutsideTheDeepLinkCover() throws {
        let text = try String(contentsOf: Self.sourceRoot.appendingPathComponent("ContentView.swift"), encoding: .utf8)
        let cover = try XCTUnwrap(text.range(of: ".fullScreenCover(item: $deepLink)"))
        for line in [".environment(\\.posterStyle, posterStyle.style)", ".environment(\\.cardDepthStyle, cardDepth.style)",
                     ".environment(WatchedBadgeIndex.shared)"] {
            XCTAssertEqual(text.components(separatedBy: line).count - 1, 1, "\(line): set in one place")
            let place = try XCTUnwrap(text.range(of: line))
            XCTAssertGreaterThan(place.lowerBound, cover.lowerBound, "\(line): inside the cover's presenter, the cover gets the default")
        }
    }

    /// Every link goes through `HeldLinkLatch`: one function opens it, from the three places that can
    /// make it ready, and a started sign-in reaches the latch.
    func testTheHeldLinkIsWired() throws {
        let text = try String(contentsOf: Self.sourceRoot.appendingPathComponent("ContentView.swift"), encoding: .utf8)
        func count(_ s: String) -> Int { text.components(separatedBy: s).count - 1 }
        XCTAssertEqual(count("DeepLink.resolve("), 1, "one opener")
        XCTAssertEqual(count("DeepLink.parse("), 0, "never without the owner check")
        XCTAssertEqual(count("heldLink.take("), 1)
        XCTAssertEqual(count("heldLink.hold("), 1)
        XCTAssertEqual(count("heldLink.userStartedSignIn()"), 1)
        XCTAssertEqual(count(" openHeldLink()"), 4, "its declaration, arrival, entry and every identity change")
    }

    /// The shelf's owner tag is set before the session that writes under it starts, and the picker's
    /// account change reaches the clear.
    func testTheShelfOwnerIsWired() throws {
        let text = try String(contentsOf: Self.sourceRoot.appendingPathComponent("ContentView.swift"), encoding: .utf8)
        let owner = try XCTUnwrap(text.range(of: "topShelf.owner = TopShelfOwner.tag(for: key)"))
        let start = try XCTUnwrap(text.range(of: "next.start()"))
        XCTAssertLessThan(owner.lowerBound, start.lowerBound)
        XCTAssertNotNil(text.range(of: "if TopShelfOwner.clearsOnAccountChange(from: oldKey, sessionActive: session != nil) { topShelf.clearForSignOut() }"))
    }

    /// Leaving the profile cancels the fetch an opening of Add-ons is waiting to make, and the app
    /// becoming active reaches the tab only after the entered-profile check.
    func testTheAddonsTabFetchIsWired() throws {
        let text = try String(contentsOf: Self.sourceRoot.appendingPathComponent("ContentView.swift"), encoding: .utf8)
        func only(_ s: String) throws -> Range<String.Index> {
            XCTAssertEqual(text.components(separatedBy: s).count - 1, 1, s)
            return try XCTUnwrap(text.range(of: s))
        }
        let leave = try only("private func leaveProfile(")
        let next = try only("private func applyIdentity(")
        let off = try only("\n        AddonsTabActivity.shared.isActive = false\n")
        XCTAssertTrue(leave.upperBound < off.lowerBound && off.upperBound < next.lowerBound, "inside leaveProfile")
        let active = try only("case .active:")
        let call = try only("\n                AddonsTabActivity.shared.appBecameActive()\n")
        let entered = try XCTUnwrap(text.range(of: "guard auth.gate == .main, entered else { return }", range: active.upperBound..<text.endIndex))
        let background = try XCTUnwrap(text.range(of: "case .background:", range: active.upperBound..<text.endIndex))
        XCTAssertTrue(entered.upperBound <= call.lowerBound && call.upperBound < background.lowerBound, "inside .active, after the check")
    }

    func testOwnedEntriesAreSessionOwnedObjects() {
        // The owned singletons and ContentView models conform to `SessionOwned` (compile-time).
        let owned: [SessionOwned.Type] = [WatchedBadgeIndex.self, AddonHealthStore.self, AppThemeModel.self,
                                          PosterStyleModel.self, CardDepthStyleModel.self, HomeViewModel.self,
                                          TopShelfUpdater.self]
        XCTAssertEqual(owned.count, 7)
    }

    /// The matchers catch a planted violation and skip `#if DEBUG`.
    func testThePlantedViolationsAreFound() {
        let planted = """
        final class Planted {
            static let shared = Planted()
        }
        #if DEBUG
        final class DebugOnly {
            static let shared = DebugOnly()
        }
        #else
        final class ReleaseSide {
            static let shared = ReleaseSide()
        }
        #endif
        """
        XCTAssertEqual(Self.sharedDeclarers(in: planted), ["Planted", "ReleaseSide"])
        let view = """
        struct ContentView: View {
            @State private var known = 0
            #if DEBUG
            @State private var debugOnly = 0
            #endif
            @StateObject private var plantedModel = Model()
            @ObservedObject private var plantedShared = Other.shared
            let plain = 1
        }
        @State private var outside = 0
        """
        XCTAssertEqual(Self.contentViewStateNames(in: view), ["known", "plantedModel", "plantedShared"])
    }
}
