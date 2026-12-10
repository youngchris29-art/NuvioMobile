import SharedCore
import XCTest
@testable import NuvioTV

/// S5-fix F3: consistency checks of `PlayerSubtitleStyleFocusMap`, the expected Up/Down moves in the
/// Subtitle Style view. They cannot show what the tvOS focus engine does; the UI legs that walk every
/// control on mpv, the Apple sheet and Aether are the proof. These only pin that the table is one row
/// per move, reaches Back, and never lands on a disabled control.
final class PlayerSubtitleStyleFocusMapTests: XCTestCase {

    private typealias Map = PlayerSubtitleStyleFocusMap
    private typealias Focus = PlayerSubtitleStyleRules.Focus

    private let allEnabled: (Focus) -> Bool = { _ in true }
    private let backgroundDimmed: (Focus) -> Bool = { $0 != .backgroundMinus && $0 != .backgroundPlus }
    private let backOnly: (Focus) -> Bool = { $0 == .back }

    private func name(_ f: Focus) -> String {
        switch f {
        case .back: return "back"
        case .sizeMinus: return "size-"
        case .sizePlus: return "size+"
        case .backgroundMinus: return "bg-"
        case .backgroundPlus: return "bg+"
        case .color(let i): return "color\(i)"
        case .bold: return "bold"
        case .outline: return "outline"
        case .reset: return "reset"
        }
    }

    /// The spec's table, literally (measured on the simulator): "from: up, down".
    func testTheMeasuredTableLiterally() {
        let expected: [String: (up: String, down: String)] = [
            "back": ("back", "size-"),
            "size-": ("back", "bg-"),
            "size+": ("back", "bg+"),
            "bg-": ("size-", "color0"),
            "bg+": ("size+", "color3"),
            "color0": ("bg-", "bold"),
            "color1": ("bg-", "bold"),
            "color2": ("bg-", "bold"),
            "color3": ("bg+", "outline"),
            "bold": ("color1", "reset"),
            "outline": ("color3", "reset"),
            "reset": ("bold", "reset"),
        ]
        XCTAssertEqual(Map.allControls.count, expected.count)
        for f in Map.allControls {
            let want = expected[name(f)]
            XCTAssertEqual(name(Map.next(from: f, .up, enabled: allEnabled)), want?.up, "\(name(f)) up")
            XCTAssertEqual(name(Map.next(from: f, .down, enabled: allEnabled)), want?.down, "\(name(f)) down")
        }
    }

    /// Every move from an enabled control lands one enabled row away, or stays only at the top or bottom.
    func testEveryMoveLandsOneEnabledRowAwayOrStaysAtTheEnds() {
        for (label, enabled) in [("all", allEnabled), ("bgDimmed", backgroundDimmed)] {
            let rowsEnabled = Map.rows.indices.filter { r in Map.rows[r].contains(where: enabled) }
            for f in Map.allControls where enabled(f) {
                let row = Map.rowNumber(f)
                for dir in [Map.Direction.up, .down] {
                    let to = Map.next(from: f, dir, enabled: enabled)
                    XCTAssertTrue(enabled(to), "\(label): \(name(f)) \(dir) lands on disabled \(name(to))")
                    let toRow = Map.rowNumber(to)
                    let expectedRow = dir == .up ? rowsEnabled.last { $0 < row } : rowsEnabled.first { $0 > row }
                    if let expectedRow {
                        XCTAssertEqual(toRow, expectedRow, "\(label): \(name(f)) \(dir) skipped or missed a row")
                    } else {
                        XCTAssertEqual(to, f, "\(label): \(name(f)) \(dir) at the end of the view must stay")
                    }
                }
            }
        }
    }

    /// Up repeated from every enabled control reaches Back within its row number of presses.
    func testUpRepeatedReachesBackWithinTheRowNumber() {
        for (label, enabled) in [("all", allEnabled), ("bgDimmed", backgroundDimmed)] {
            for f in Map.allControls where enabled(f) {
                var at = f
                var presses = 0
                while at != .back && presses < 8 {
                    at = Map.next(from: at, .up, enabled: enabled)
                    presses += 1
                }
                XCTAssertEqual(at, .back, "\(label): Up from \(name(f)) never reaches Back")
                XCTAssertLessThanOrEqual(presses, Map.rowNumber(f), "\(label): Up from \(name(f)) took \(presses) presses")
            }
        }
    }

    /// Back's Down lands on the first enabled row; the dimmed Background row is skipped.
    func testDownFromBackLandsOnTheFirstEnabledRow() {
        XCTAssertEqual(Map.next(from: .back, .down, enabled: allEnabled), .sizeMinus)
        XCTAssertEqual(Map.next(from: .back, .down, enabled: backgroundDimmed), .sizeMinus)
        let noSize: (Focus) -> Bool = { $0 != .sizeMinus && $0 != .sizePlus }
        XCTAssertEqual(Map.next(from: .back, .down, enabled: noSize), .backgroundMinus)
    }

    /// The Background-dimmed column (inferred from the same nearest-control rule, walked in F2).
    func testBackgroundDimmedColumn() {
        XCTAssertEqual(Map.next(from: .sizeMinus, .down, enabled: backgroundDimmed), .color(0))
        XCTAssertEqual(Map.next(from: .sizePlus, .down, enabled: backgroundDimmed), .color(3))
        for i in 0...2 { XCTAssertEqual(Map.next(from: .color(i), .up, enabled: backgroundDimmed), .sizeMinus, "color\(i)") }
        XCTAssertEqual(Map.next(from: .color(3), .up, enabled: backgroundDimmed), .sizePlus)
    }

    /// Every row disabled (picture track, styled ASS on mpv): all moves from Back stay.
    func testBackOnlyEverythingStaysOnBack() {
        for dir in [Map.Direction.up, .down] {
            XCTAssertEqual(Map.next(from: .back, dir, enabled: backOnly), .back)
        }
    }

    /// No move from any control, in any pattern, lands on a disabled control.
    func testNoMoveLandsOnADisabledControl() {
        for enabled in [allEnabled, backgroundDimmed, backOnly] {
            for f in Map.allControls {
                for dir in [Map.Direction.up, .down] {
                    let to = Map.next(from: f, dir, enabled: enabled)
                    XCTAssertTrue(to == f || enabled(to), "\(name(f)) \(dir) -> disabled \(name(to))")
                }
            }
        }
    }
}
