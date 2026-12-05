import UIKit
import XCTest
@testable import NuvioTV

/// S5 W3 B1 review r2 P2-1: the ONE decision for a delayed focus landing (`FocusLandingRule`),
/// shared by the in-player Style view's default focus and the pushed Settings lists' landing, and
/// the session that runs it (`FocusLandingSession`).
@MainActor
final class FocusLandingTests: XCTestCase {
    private let directions: [UIFocusHeading] = [.up, .down, .left, .right, .next, .previous]

    // MARK: - Rule

    /// Exhaustive over every combination of the six directional headings (64), alone and with the
    /// non-directional bits: any directional bit is the user's move, none is not.
    func testUserMoveIsAnyDirectionalHeading() {
        for mask in 0..<(1 << directions.count) {
            var heading: UIFocusHeading = []
            for (bit, direction) in directions.enumerated() where mask & (1 << bit) != 0 {
                heading.insert(direction)
            }
            XCTAssertEqual(FocusLandingRule.isUserMove(heading: heading), mask != 0, "mask \(mask)")
            let withOthers = heading.union([.first, .last])
            XCTAssertEqual(FocusLandingRule.isUserMove(heading: withOthers), mask != 0, "mask \(mask) + first/last")
        }
        XCTAssertFalse(FocusLandingRule.isUserMove(heading: []), "a programmatic write or the engine's own pick")
    }

    /// Exhaustive truth table, steps up to one past the budget.
    func testMayActTruthTable() {
        for budget in 0...3 {
            for shown in [false, true] {
                for acted in [false, true] {
                    for done in 0...(budget + 1) {
                        XCTAssertEqual(FocusLandingRule.mayAct(shown: shown, userActed: acted, stepsDone: done, budget: budget),
                                       shown && !acted && done < budget,
                                       "budget=\(budget) shown=\(shown) acted=\(acted) done=\(done)")
                    }
                }
            }
        }
    }

    func testDelayScaleIsOneWithoutTheDebugArgument() {
        UserDefaults.standard.removeObject(forKey: "debug.focusLandingDelayScale")
        XCTAssertEqual(FocusLandingRule.delayScale, 1)
    }

    // MARK: - Session

    /// Steps count against the budget, and each step needs a live landing.
    func testSessionStepsStopAtTheBudget() async {
        let session = FocusLandingSession(budget: 2)
        var acted: [Bool] = []
        let done = expectation(description: "landing ran")
        session.start { s in
            acted = [s.mayAct(), s.mayAct(), s.mayAct()]
            done.fulfill()
        }
        await fulfillment(of: [done], timeout: 2)
        XCTAssertEqual(acted, [true, true, false])
        XCTAssertEqual(session.stepsDone, 2)
        session.end()
    }

    /// A directional focus update (the user's move) cancels the landing: the step after its wait
    /// never acts. A heading-less update (the landing's own write, the push transition) does not.
    func testUserMoveEndsTheLandingAndTheLandingsOwnUpdatesDoNot() async {
        let session = FocusLandingSession(budget: 5)
        var after: Bool?
        let done = expectation(description: "landing ended")
        session.start { s in
            _ = s.mayAct()
            let alive = await s.wait(0.2)
            after = alive && s.mayAct()
            done.fulfill()
        }
        session.noteFocusUpdate(heading: [])
        XCTAssertFalse(session.userActed, "a heading-less update is not the user's move")
        session.noteFocusUpdate(heading: .down)
        XCTAssertTrue(session.userActed)
        await fulfillment(of: [done], timeout: 2)
        XCTAssertEqual(after, false)
    }

    /// The page going (`end`) and a pick (`userPicked`) both stop the landing before its next step.
    func testEndAndPickStopTheLanding() async {
        for stop in ["end", "pick"] {
            let session = FocusLandingSession(budget: 5)
            var after: Bool?
            let done = expectation(description: "landing ended \(stop)")
            session.start { s in
                let alive = await s.wait(0.2)
                after = alive && s.mayAct()
                done.fulfill()
            }
            if stop == "end" { session.end() } else { session.userPicked() }
            await fulfillment(of: [done], timeout: 2)
            XCTAssertEqual(after, false, stop)
            XCTAssertFalse(session.mayAct(), "\(stop): no step outside a landing")
        }
    }

    /// A new start resets the session; the earlier landing never acts (its Task either never runs
    /// its body, the generation having moved on, or finds itself cancelled after its wait).
    func testRestartCancelsTheEarlierLanding() async {
        let session = FocusLandingSession(budget: 5)
        var firstActed = false
        var second: Bool?
        let two = expectation(description: "second")
        session.start { s in
            let alive = await s.wait(0.2)
            firstActed = alive && s.mayAct()
        }
        session.start { s in
            second = s.mayAct()
            two.fulfill()
        }
        await fulfillment(of: [two], timeout: 2)
        try? await Task.sleep(nanoseconds: 400_000_000)   // past the first landing's wait
        XCTAssertFalse(firstActed)
        XCTAssertEqual(second, true)
        XCTAssertFalse(session.userActed)
        session.end()
    }

    // MARK: - extend (review r3 P2-1: the Sync Line list's second step)

    /// `extend` adds one step to the SAME landing: it acts while the user has not moved or picked.
    func testExtendAddsOneStepToAnUntouchedLanding() async {
        let session = FocusLandingSession(budget: 1)
        var first: Bool?, second: Bool?, third: Bool?
        let one = expectation(description: "first")
        session.start { s in first = s.mayAct(); one.fulfill() }
        await fulfillment(of: [one], timeout: 2)
        let two = expectation(description: "second")
        session.extend { s in second = s.mayAct(); third = s.mayAct(); two.fulfill() }
        await fulfillment(of: [two], timeout: 2)
        XCTAssertEqual(first, true)
        XCTAssertEqual(second, true, "extend grants one more step")
        XCTAssertEqual(third, false, "and only one")
        session.end()
    }

    /// After the user's move, a pick or `end`, or before any `start`, `extend` never runs its body.
    func testExtendDoesNothingOnceTheLandingHasEnded() async {
        for stop in ["move", "pick", "end", "never started"] {
            let session = FocusLandingSession(budget: 1)
            if stop != "never started" {
                let one = expectation(description: "first \(stop)")
                session.start { s in _ = s.mayAct(); one.fulfill() }
                await fulfillment(of: [one], timeout: 2)
            }
            switch stop {
            case "move": session.noteFocusUpdate(heading: .up)
            case "pick": session.userPicked()
            case "end": session.end()
            default: break
            }
            var ran = false
            session.extend { _ in ran = true }
            try? await Task.sleep(nanoseconds: 100_000_000)
            XCTAssertFalse(ran, stop)
        }
    }

    /// A user move while the extended step waits cancels it.
    func testUserMoveCancelsTheExtendedStep() async {
        let session = FocusLandingSession(budget: 1)
        let one = expectation(description: "first")
        session.start { s in _ = s.mayAct(); one.fulfill() }
        await fulfillment(of: [one], timeout: 2)
        var acted: Bool?
        let two = expectation(description: "extended")
        session.extend { s in
            let alive = await s.wait(0.2)
            acted = alive && s.mayAct()
            two.fulfill()
        }
        session.noteFocusUpdate(heading: .right)
        await fulfillment(of: [two], timeout: 2)
        XCTAssertEqual(acted, false)
    }

    /// `start` after `extend` resets the extra steps to the base budget.
    func testStartResetsTheExtraSteps() async {
        let session = FocusLandingSession(budget: 1)
        let one = expectation(description: "first")
        session.start { s in _ = s.mayAct(); one.fulfill() }
        await fulfillment(of: [one], timeout: 2)
        let two = expectation(description: "extended")
        session.extend { _ in two.fulfill() }
        await fulfillment(of: [two], timeout: 2)
        var steps: [Bool] = []
        let three = expectation(description: "restart")
        session.start { s in steps = [s.mayAct(), s.mayAct()]; three.fulfill() }
        await fulfillment(of: [three], timeout: 2)
        XCTAssertEqual(steps, [true, false])
        session.end()
    }

    // MARK: - SubtitlesTabLanding (review r3 P2-1)

    /// Every (old, new) sub-view pair: where the Subtitles tab lands, or nil (no landing; the pending
    /// one ends).
    func testSubtitlesTabLandingForEveryChange() {
        let kinds: [SubtitlesSubviewKind?] = [nil, .style, .syncLine]
        for old in kinds {
            for new in kinds {
                let expected: SubtitlesTabLanding?
                switch (old, new) {
                case (.style?, nil): expected = .styleRow
                case (.syncLine?, nil): expected = .syncLineButton
                case (nil, .syncLine?), (.style?, .syncLine?): expected = .syncLineList
                default: expected = nil
                }
                XCTAssertEqual(SubtitlesTabLanding.target(from: old, to: new), expected,
                               "\(String(describing: old)) -> \(String(describing: new))")
            }
        }
        XCTAssertEqual(SubtitlesTabLanding.delaySec, 0.35)
    }

    // MARK: - Sync Line landing order (review r4 P2-1)

    func testSyncLineFocusForEveryState() {
        for loaded in [false, true] {
            for failed in [false, true] {
                for anchor in [nil, 0, 7] as [Int?] {
                    let expected: SubtitlesTabLanding.SyncLineFocus =
                        (loaded && !failed && anchor != nil) ? .cue(anchor!) : .cancel
                    XCTAssertEqual(SubtitlesTabLanding.syncLineFocus(cuesLoaded: loaded, failed: failed, anchor: anchor),
                                   expected, "loaded=\(loaded) failed=\(failed) anchor=\(String(describing: anchor))")
                }
            }
        }
    }

    /// The tab's Sync Line protocol on a bare session; both steps read the state when they act.
    @MainActor private final class SyncLineHarness {
        let session = FocusLandingSession(budget: 1)
        var loaded = false
        var landed: [SubtitlesTabLanding.SyncLineFocus] = []
        private var focusNow: SubtitlesTabLanding.SyncLineFocus {
            SubtitlesTabLanding.syncLineFocus(cuesLoaded: loaded, failed: false, anchor: loaded ? 3 : nil)
        }
        func listOpened(wait: TimeInterval = 0.05) {
            session.start { [self] s in
                guard await s.wait(wait), s.mayAct() else { return }
                landed.append(focusNow)
            }
        }
        func cuesLoaded() {
            loaded = true
            session.extend { [self] s in
                guard await s.wait(0.05), s.mayAct() else { return }
                landed.append(focusNow)
            }
        }
    }

    private func settle() async { try? await Task.sleep(nanoseconds: 300_000_000) }

    /// The cues load before the list's landing has started (the Sync Line press stopped the old one,
    /// SwiftUI's onChange has not run yet): the first step lands on the cue in one step.
    func testCuesLoadedBeforeTheLandingStartsLandOnTheCue() async {
        let h = SyncLineHarness()
        h.listOpened(); await settle()    // an earlier landing on the tab, already acted
        h.landed = []
        h.session.userPicked()            // the Sync Line button's press
        h.cuesLoaded(); await settle()    // nothing yet: the session was stopped
        XCTAssertEqual(h.landed, [], "a stopped session must not take a step")
        h.listOpened(); await settle()    // onChange starts the list's landing
        XCTAssertEqual(h.landed, [.cue(3)])
        h.session.end()
    }

    /// The cues load after the first step acted: Cancel, then the cue.
    func testCuesLoadedAfterTheFirstStepMoveToTheCue() async {
        let h = SyncLineHarness()
        h.listOpened(); await settle()
        XCTAssertEqual(h.landed, [.cancel])
        h.cuesLoaded(); await settle()
        XCTAssertEqual(h.landed, [.cancel, .cue(3)])
        h.session.end()
    }

    /// The cues load while the first step still waits: no second step, the first lands on the cue.
    func testCuesLoadedWhileTheFirstStepWaitsLandOnceOnTheCue() async {
        let h = SyncLineHarness()
        h.listOpened(wait: 0.15)
        h.cuesLoaded()
        await settle()
        XCTAssertEqual(h.landed, [.cue(3)])
        h.session.end()
    }

    /// The user moved between the first step and the load: no second step.
    func testUserMoveBeforeTheLoadBlocksTheSecondStep() async {
        let h = SyncLineHarness()
        h.listOpened(); await settle()
        h.session.noteFocusUpdate(heading: .down)
        h.cuesLoaded(); await settle()
        XCTAssertEqual(h.landed, [.cancel])
    }
}
