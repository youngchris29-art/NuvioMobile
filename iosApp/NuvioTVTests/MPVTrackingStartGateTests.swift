import XCTest
@testable import NuvioTV

/// O3b-m: `MPVTrackingStartGate`, the moment mpv's tracker and Trakt starts go out. The rule: fire once,
/// at the first input after which the session was admitted, the stage is `started`, the landing that
/// `started` waits on (if any) has been written since, and the checked outcome it waits on (if any) too.
final class MPVTrackingStartGateTests: XCTestCase {

    private enum Input: CaseIterable, CustomStringConvertible {
        case admit, started(Bool, Bool), landing, checked
        static var allCases: [Input] {
            [.admit, .started(false, false), .started(true, false), .started(false, true), .started(true, true),
             .landing, .checked]
        }
        var description: String {
            switch self {
            case .admit: return "admit"
            case .started(let l, let c): return "started(\(l ? 1 : 0),\(c ? 1 : 0))"
            case .landing: return "landing"
            case .checked: return "checked"
            }
        }
    }

    private func apply(_ input: Input, to gate: inout MPVTrackingStartGate) -> Bool {
        switch input {
        case .admit: return gate.admit()
        case .started(let l, let c): return gate.stageStarted(landingFollows: l, checkedLandingPending: c)
        case .landing: return gate.landingWritten()
        case .checked: return gate.checkedLandingWritten()
        }
    }

    /// The rule stated over a prefix, independently of the gate's state: admitted somewhere; the first
    /// `started` present; a landing after it when that `started` waits on one; a checked outcome after it
    /// when it waits on one.
    private func ruleHolds(_ prefix: ArraySlice<Input>) -> Bool {
        guard prefix.contains(where: { if case .admit = $0 { return true }; return false }),
              let first = prefix.firstIndex(where: { if case .started = $0 { return true }; return false }),
              case .started(let waitsLanding, let waitsChecked) = prefix[first] else { return false }
        let after = prefix[(first + 1)...]
        let landed = after.contains(where: { if case .landing = $0 { return true }; return false })
        let checked = after.contains(where: { if case .checked = $0 { return true }; return false })
        return (!waitsLanding || landed) && (!waitsChecked || checked)
    }

    private func sequences(upTo length: Int) -> [[Input]] {
        var all: [[Input]] = []
        var level: [[Input]] = [[]]
        for _ in 1...length {
            level = level.flatMap { s in Input.allCases.map { s + [$0] } }
            all += level
        }
        return all
    }

    private func fires(_ inputs: [Input]) -> [Bool] {
        var gate = MPVTrackingStartGate()
        return inputs.map { apply($0, to: &gate) }
    }

    func testExhaustiveSequences() {
        let all = sequences(upTo: 5)
        XCTAssertEqual(all.count, 19_607)
        for s in all {
            let got = fires(s)
            XCTAssertLessThanOrEqual(got.filter { $0 }.count, 1, "fired twice: \(s)")
            for i in s.indices {
                let want = ruleHolds(s[...i]) && (i == 0 || !ruleHolds(s[..<i]))
                if got[i] != want {
                    XCTFail("step \(i) of \(s): fired=\(got[i]), the rule says \(want)")
                    break
                }
            }
        }
    }

    func testFiresAtStageWhenNoLandingFollows() {
        XCTAssertEqual(fires([.admit, .started(false, false)]), [false, true])
    }

    func testWaitsForTheLandingAfterATaggedRestart() {
        XCTAssertEqual(fires([.admit, .started(true, false), .landing]), [false, false, true])
    }

    /// Codex design r1-5: an early landing changes nothing; only a landing after `started` counts.
    func testALandingBeforeTheStageDoesNotCount() {
        XCTAssertEqual(fires([.landing, .admit, .started(true, false)]), [false, false, false])
        XCTAssertEqual(fires([.landing, .admit, .started(true, false), .landing]), [false, false, false, true])
    }

    func testACheckedReturnWaitsForItsOutcome() {
        XCTAssertEqual(fires([.admit, .started(true, true), .landing]), [false, false, false])
        XCTAssertEqual(fires([.admit, .started(true, true), .landing, .checked]), [false, false, false, true])
    }

    func testACheckedOutcomeBeforeTheStageDoesNotCount() {
        XCTAssertEqual(fires([.checked, .admit, .started(false, true)]), [false, false, false])
        XCTAssertEqual(fires([.checked, .admit, .started(false, true), .checked]), [false, false, false, true])
    }

    func testBothWaitsInEitherOrder() {
        XCTAssertEqual(fires([.admit, .started(true, true), .checked, .landing]), [false, false, false, true])
        XCTAssertEqual(fires([.admit, .started(true, true), .landing, .checked]), [false, false, false, true])
    }

    func testASecondStageIsIgnored() {
        XCTAssertEqual(fires([.admit, .started(true, false), .started(false, false)]), [false, false, false])
        XCTAssertEqual(fires([.admit, .started(false, true), .started(false, false), .landing]),
                       [false, false, false, false])
    }

    func testFiresOnce() {
        XCTAssertEqual(fires([.admit, .started(false, false), .admit, .started(false, false), .landing, .checked]),
                       [false, true, false, false, false, false])
    }

    func testAdmitAfterTheStageFires() {
        XCTAssertEqual(fires([.started(false, false), .admit]), [false, true])
        XCTAssertEqual(fires([.started(true, false), .landing, .admit]), [false, false, true])
    }
}
