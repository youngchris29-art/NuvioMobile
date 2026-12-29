import XCTest
import SwiftUI
import Combine
import UIKit
@testable import NuvioTV

@MainActor
final class PlayerEndTimeTests: XCTestCase {
    /// "20:00:00" in the cases below; 21:00:00 is `t0 + 3600`.
    private let t0 = Date(timeIntervalSince1970: 1_700_000_000 - 1_700_000_000.truncatingRemainder(dividingBy: 86_400) + 20 * 3600)
    private let utc = TimeZone(identifier: "UTC")!
    private var retained: [UIWindow] = []

    override func tearDown() {
        retained.forEach { $0.isHidden = true }
        retained = []
        super.tearDown()
    }

    // MARK: Helpers

    private func input(_ position: Double = 0, at: Date? = nil, duration: Double = 3600, speed: Double = 1,
                       paused: Bool = false, live: Bool = false) -> PlayerEndTime.Input {
        PlayerEndTime.Input(position: position, sampledAt: at ?? t0, duration: duration, speed: speed,
                            isPaused: paused, isLive: live)
    }

    /// The end as seconds after `t0`.
    private func end(_ i: PlayerEndTime.Input, now: Double = 0) -> Double? {
        PlayerEndTime.endDate(now: t0.addingTimeInterval(now), i).map { $0.timeIntervalSince(t0) }
    }

    private func assertEnd(_ i: PlayerEndTime.Input, now: Double = 0, is expected: Double?, _ label: String,
                           file: StaticString = #filePath, line: UInt = #line) {
        let got = end(i, now: now)
        if let expected, let got {
            XCTAssertEqual(got, expected, accuracy: 0.001, label, file: file, line: line)
        } else {
            XCTAssertEqual(got, expected, label, file: file, line: line)
        }
    }

    private func clock(_ date: Date) -> String {
        TransportTimeFormat.clockText(date, locale: Locale(identifier: "en_GB"), timeZone: utc)
    }

    /// A sample whose end is `end`, taken at `at`.
    private func sample(end: Date, at: Date) -> PlayerEndTime.Input {
        input(36_000 - end.timeIntervalSince(at), at: at, duration: 36_000)
    }

    /// 21:42:00 on `t0`'s day.
    private var t2142: Date { t0.addingTimeInterval(3600 + 42 * 60) }

    // MARK: The calculation

    func testEndDateCases() {
        // Fresh sample, evaluated repeatedly; the next sample.
        for now in [0.0, 0.5, 1.5] { assertEnd(input(), now: now, is: 3600, "fresh +\(now)") }
        assertEnd(input(0.5, at: t0.addingTimeInterval(0.5)), now: 0.5, is: 3600, "next sample")
        // Stall, then playback continues.
        assertEnd(input(), now: 1.6, is: 3601.6, "stall +1.6")
        assertEnd(input(), now: 60, is: 3660, "stall +60")
        assertEnd(input(at: t0.addingTimeInterval(60)), now: 60, is: 3660, "after the stall")
        // Late update while playing.
        assertEnd(input(), now: 2, is: 3602, "late, no update yet")
        assertEnd(input(2.4, at: t0.addingTimeInterval(2.4)), now: 2.4, is: 3600, "late update arrives")
        // Paused; resumed with no new sample.
        assertEnd(input(paused: true), now: 0.4, is: 3600.4, "paused +0.4")
        assertEnd(input(paused: true), now: 600, is: 4200, "paused +10 min")
        assertEnd(input(), now: 600, is: 4200, "resumed, old sample")
        // Speed.
        assertEnd(input(speed: 2), is: 1800, "2x")
        assertEnd(input(speed: 0.5), is: 7200, "0.5x")
        for speed in [0, -1, Double.nan, Double.infinity] { assertEnd(input(speed: speed), is: 3600, "speed \(speed)") }
        // Seeks.
        assertEnd(input(0.4), is: 3599.6, "seek of 0.4 s")
        assertEnd(input(10), is: 3590, "seek of 10 s")
        // Clock set back and forward.
        assertEnd(input(), now: -3600, is: 0, "clock back 1 h")
        assertEnd(input(), now: 3600, is: 7200, "clock forward 1 h")
        // Nothing to show.
        for duration in [0, -1, Double.nan, Double.infinity] { assertEnd(input(duration: duration), is: nil, "duration \(duration)") }
        for position in [Double.nan, Double.infinity, -Double.infinity] { assertEnd(input(position), is: nil, "position \(position)") }
        assertEnd(input(-600), is: 3600, "position -600")
        assertEnd(input(4000), is: 0, "position past the end")
        assertEnd(input(duration: 1e300), is: nil, "1e300 s")
        assertEnd(input(speed: 1e-300), is: nil, "speed 1e-300")
        assertEnd(input(duration: 86_401), is: nil, "more than 24 h left")
        assertEnd(input(duration: 86_400), is: 86_400, "24 h left")
        assertEnd(input(live: true), is: nil, "live")
    }

    func testRepeatedEvaluationIsPure() {
        let i = input(12)
        let now = t0.addingTimeInterval(0.3)
        let first = PlayerEndTime.endDate(now: now, i)
        for k in 0..<100 {
            _ = PlayerEndTime.endDate(now: t0.addingTimeInterval(Double(k)), input(Double(k), paused: k % 2 == 0))
            XCTAssertEqual(PlayerEndTime.endDate(now: now, i), first)
        }
    }

    private func steadyEnds(jitter: Double) -> [(speed: Double, ends: [Double])] {
        [0.5, 1, 2].map { speed in
            var ends: [Double] = []
            for step in [0.5, 0.1] {
                for k in 0..<20 {
                    let t = Double(k) * step
                    let stamp = t + (k % 2 == 0 ? jitter : -jitter)
                    for age in stride(from: 0.0, through: 0.5, by: 0.1) {
                        let i = input(speed * t, at: t0.addingTimeInterval(stamp), speed: speed)
                        ends.append(end(i, now: stamp + age) ?? -1)
                    }
                }
            }
            return (speed, ends)
        }
    }

    func testSamplesOfSteadyPlaybackAgree() {
        for run in steadyEnds(jitter: 0) {
            XCTAssertEqual(run.ends.max()!, run.ends.min()!, accuracy: 0.001, "\(run.speed)x")
        }
    }

    func testNoiseIsNotAmplified() {
        for run in steadyEnds(jitter: 0.05) {
            XCTAssertLessThanOrEqual(run.ends.max()! - run.ends.min()!, 0.1 + 0.001, "\(run.speed)x")
        }
    }

    func testStableEndPastTheMinuteShowsIt() {
        let first = sample(end: t2142.addingTimeInterval(59.8), at: t0)
        XCTAssertEqual(clock(PlayerEndTime.endDate(now: t0, first)!), "21:42")
        let endDate = t2142.addingTimeInterval(60.2)
        for k in 0..<1200 {
            let at = t0.addingTimeInterval(0.5 + Double(k) * 0.5)
            XCTAssertEqual(clock(PlayerEndTime.endDate(now: at, sample(end: endDate, at: at))!), "21:43", "sample \(k)")
        }
    }

    func testRepeatedCrossingsShowEachSample() {
        let shown = [59.98, 60.02, 59.98].enumerated().map { k, offset -> String in
            let at = t0.addingTimeInterval(Double(k) * 0.5)
            return clock(PlayerEndTime.endDate(now: at, sample(end: t2142.addingTimeInterval(offset), at: at))!)
        }
        XCTAssertEqual(shown, ["21:42", "21:43", "21:42"])
    }

    func testLateUpdateStepsAndReturns() {
        let endDate = t2142.addingTimeInterval(59)
        let first = sample(end: endDate, at: t0)
        let onTime = PlayerEndTime.endDate(now: t0, first)!
        let late = PlayerEndTime.endDate(now: t0.addingTimeInterval(2), first)!
        let at = t0.addingTimeInterval(2.4)
        let back = PlayerEndTime.endDate(now: at, input(first.position + 2.4, at: at, duration: first.duration))!
        XCTAssertEqual(late.timeIntervalSince(endDate), 2, accuracy: 0.001)
        XCTAssertEqual(back.timeIntervalSince(endDate), 0, accuracy: 0.001)
        XCTAssertEqual([onTime, late, back].map(clock), ["21:42", "21:43", "21:42"])
    }

    func testNoStepBackWhilePausedOrStalled() {
        for paused in [true, false] {
            var last = -Double.infinity
            for k in 0...600 {
                let e = end(input(paused: paused), now: Double(k) * 0.1)!
                XCTAssertGreaterThanOrEqual(e, last - 0.001, "paused=\(paused) at \(Double(k) * 0.1)")
                last = e
            }
            // And it did move with the clock, so "no step back" is not met by standing still.
            XCTAssertEqual(last, 3660, accuracy: 0.001, "paused=\(paused)")
            let at = t0.addingTimeInterval(60.4)
            let after = end(input(0.4, at: at), now: 60.4)!
            XCTAssertLessThanOrEqual(last - after, 0.4 + 0.001, "paused=\(paused)")
        }
    }

    func testPauseResumeSpeedAndClock() {
        assertEnd(input(paused: true), now: 1, is: 3601, "paused inside the fresh window")
        assertEnd(input(), now: 600, is: 4200, "resume with an old stamp")
        assertEnd(input(), now: 0.5, is: 3600, "1x")
        assertEnd(input(speed: 2), now: 0.5, is: 1800, "2x before the next sample")
        assertEnd(input(), now: -3600, is: 0, "clock -1 h")
        assertEnd(input(), now: 3600, is: 7200, "clock +1 h")
    }

    // MARK: Sample to model

    private func published(_ model: TransportBarModel, _ body: () -> Void) -> Int {
        var count = 0
        let token = model.$positionSec.dropFirst().sink { _ in count += 1 }
        body()
        token.cancel()
        return count
    }

    private func modelEnd(_ model: TransportBarModel, now: Double) -> Double? {
        end(input(model.positionSec, at: model.positionSampledAt), now: now)
    }

    func testSampleReachesTheModel() {
        let model = TransportBarModel()
        let a = t0, b = t0.addingTimeInterval(0.5)
        var s = PositionSample()
        let count = published(model) {
            s.take(100, at: a)
            s.take(100.5, at: b)
            model.setPosition(s)        // the poll, at b + 0.4 s
        }
        XCTAssertEqual(model.positionSec, 100.5)
        XCTAssertEqual(model.positionSampledAt, b)
        XCTAssertEqual(count, 1)
    }

    func testSameValueTwiceAdvancesTheStamp() {
        let model = TransportBarModel()
        var s = PositionSample()
        s.take(100, at: t0)
        model.setPosition(s)
        s.take(101, at: t0.addingTimeInterval(0.5))
        s.take(100, at: t0.addingTimeInterval(1))
        let count = published(model) { model.setPosition(s) }
        XCTAssertEqual(model.positionSec, 100)
        XCTAssertEqual(model.positionSampledAt, t0.addingTimeInterval(1))
        XCTAssertEqual(count, 0)
    }

    func testRepeatedEventDuringAStallKeepsTheStamp() {
        let model = TransportBarModel()
        var s = PositionSample()
        for k in 0...2 {
            s.take(100, at: t0.addingTimeInterval(Double(k)))
            model.setPosition(s)
        }
        XCTAssertEqual(model.positionSampledAt, t0)
        XCTAssertEqual(modelEnd(model, now: 2)!, 2 + 3500, accuracy: 0.001)
    }

    func testDelayedLanding() {
        // Read at t0, delivered and polled 1 s later: the end counts from the read.
        let model = TransportBarModel()
        var s = PositionSample()
        s.take(100, at: t0)
        model.setPosition(s)
        XCTAssertEqual(modelEnd(model, now: 1)!, 3500, accuracy: 0.001)
        // Delivered 3 s late: 3 s late until the next event, then right.
        XCTAssertEqual(modelEnd(model, now: 3)!, 3503, accuracy: 0.001)
        s.take(103, at: t0.addingTimeInterval(3))
        model.setPosition(s)
        XCTAssertEqual(modelEnd(model, now: 3)!, 3500, accuracy: 0.001)
    }

    // MARK: The label

    private final class LabelHostModel: ObservableObject {
        @Published var input: PlayerEndTime.Input
        @Published var ticking: Bool
        var now: Date
        var calls = 0
        init(input: PlayerEndTime.Input, ticking: Bool, now: Date) {
            self.input = input; self.ticking = ticking; self.now = now
        }
    }

    private struct LabelHost: View {
        @ObservedObject var model: LabelHostModel
        let probe: SubtitleStyleProbe
        var body: some View {
            PlayerEndTimeLabel(input: model.input, ticking: model.ticking,
                               now: { model.calls += 1; return model.now })
                .environment(\.subtitleStyleProbe, probe)
        }
    }

    private func host(_ model: LabelHostModel) -> SubtitleStyleProbe {
        let probe = SubtitleStyleProbe()
        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 1920, height: 1080))
        window.rootViewController = UIHostingController(rootView: LabelHost(model: model, probe: probe))
        window.makeKeyAndVisible()
        retained.append(window)
        spin(0.5)
        return probe
    }

    private func spin(_ seconds: TimeInterval) { RunLoop.current.run(until: Date().addingTimeInterval(seconds)) }

    private func localText(_ date: Date) -> String {
        let clock = TransportTimeFormat.clockText(date, locale: .current, timeZone: .current)
        return String(localized: "Ends \(clock)")
    }

    func testPausedLabelTicks() {
        let model = LabelHostModel(input: input(paused: true), ticking: true, now: t0)
        let probe = host(model)
        XCTAssertEqual(probe.endsText, localText(t0.addingTimeInterval(3600)))
        model.now = t0.addingTimeInterval(60)      // nothing is published
        spin(2.5)
        XCTAssertEqual(probe.endsText, localText(t0.addingTimeInterval(3660)))
    }

    func testHideAndRaiseNearAMinute() {
        let first = t2142.addingTimeInterval(59.8)
        let model = LabelHostModel(input: sample(end: first, at: t0), ticking: false, now: t0)
        let probe = host(model)
        XCTAssertEqual(probe.endsText, localText(first))
        let calls = model.calls
        spin(2.5)
        XCTAssertEqual(model.calls, calls, "the clock was read while the bar is hidden")
        let second = t2142.addingTimeInterval(60.2)
        model.input = sample(end: second, at: t0)
        model.ticking = true
        spin(0.3)
        XCTAssertEqual(probe.endsText, localText(second))
    }

    // MARK: Live

    func testGrowingDurationHidesTheEnd() {
        func fold(_ durations: [Double]) -> [(holds: Bool, grew: Bool, shown: Bool)] {
            var growth = LivePlaybackPolicy.DurationGrowth()
            return durations.enumerated().map { k, duration in
                growth = LivePlaybackPolicy.nextDurationGrowth(growth, mediaKey: "a", durationSec: duration,
                                                               nowSec: Double(k) * 6, fromRequestedMedia: true)
                let live = LivePlaybackPolicy.holdsProgress(reportsLive: false, growth: growth)
                return (live, growth.grew, PlayerEndTime.wait(input(duration: duration, live: live)) != nil)
            }
        }
        let growing = fold([100, 106, 112, 118])
        XCTAssertEqual(growing.map(\.shown), [true, false, false, false])
        XCTAssertEqual(growing.map(\.grew), [false, false, false, true])
        XCTAssertEqual(fold([100, 100, 100, 100]).map(\.shown), [true, true, true, true])
    }
}
