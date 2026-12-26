import XCTest
@testable import NuvioTV

/// `AetherTrackingStartGate`: Aether's Trakt and tracker starts go out once per player, after the first frame,
/// with a positive duration; at a load's return they go out with the best duration known then, even 0.
final class AetherTrackingStartGateTests: XCTestCase {

    /// The 12-26 box order on the native route: the frame first, the item's duration next, the load's return last.
    func testFirstFrameBeforeTheDurationWaitsForIt() {
        var gate = AetherTrackingStartGate()
        gate.firstFrameShown(durationSec: 0)
        XCTAssertNil(gate.take(), "no start with a zero duration before the load returns")
        gate.durationKnown(2856)
        XCTAssertEqual(gate.take(), 2856)
        gate.loadReturned(durationSec: 2856)
        XCTAssertNil(gate.take(), "one start per player")
    }

    /// The software route: the demuxer's duration is known before any frame.
    func testDurationBeforeTheFirstFrameStartsAtTheFrame() {
        var gate = AetherTrackingStartGate()
        gate.durationKnown(1500)
        XCTAssertNil(gate.take(), "no start before the first frame")
        gate.firstFrameShown(durationSec: 1500)
        XCTAssertEqual(gate.take(), 1500)
    }

    /// The bound: a load that returns with the duration still unknown starts with 0 (best-effort).
    func testLoadReturnedWithTheDurationUnknownStartsWithZero() {
        var gate = AetherTrackingStartGate()
        gate.firstFrameShown(durationSec: 0)
        XCTAssertNil(gate.take())
        gate.loadReturned(durationSec: 0)
        XCTAssertEqual(gate.take(), 0)
    }

    /// The load returned before the frame: the frame starts at once, with the probe's duration.
    func testLoadReturnedBeforeTheFrameStartsAtTheFrame() {
        var gate = AetherTrackingStartGate()
        gate.loadReturned(durationSec: 2400)
        XCTAssertNil(gate.take(), "no start before the first frame")
        gate.firstFrameShown(durationSec: 0)
        XCTAssertEqual(gate.take(), 2400, "the best duration known, not the frame's 0")
    }

    /// Review r1: a rebuild after the first frame and before the duration lowers the frame. A duration that
    /// arrives while the rebuild has no picture (its clock may read 0) waits for the rebuilt first frame.
    func testFrameLostBeforeTheDurationWaitsForTheNewFrame() {
        var gate = AetherTrackingStartGate()
        gate.firstFrameShown(durationSec: 0)
        gate.frameLost()
        gate.durationKnown(2856)
        XCTAssertNil(gate.take(), "no start without a picture")
        gate.loadReturned(durationSec: 2856)
        XCTAssertNil(gate.take(), "the rebuild's return alone does not start it")
        gate.firstFrameShown(durationSec: 2856)
        XCTAssertEqual(gate.take(), 2856)
    }

    /// A frame lost after the start changes nothing: the start went out once.
    func testFrameLostAfterTheStartSendsNoSecond() {
        var gate = AetherTrackingStartGate()
        gate.durationKnown(1800)
        gate.firstFrameShown(durationSec: 1800)
        XCTAssertEqual(gate.take(), 1800)
        gate.frameLost()
        gate.firstFrameShown(durationSec: 1800)
        XCTAssertNil(gate.take())
    }

    /// A quit before the frame or the duration: nothing is ever taken, so no start (and no stop) goes out.
    func testQuitBeforeEitherTakesNothing() {
        var gate = AetherTrackingStartGate()
        XCTAssertNil(gate.take())
        gate.durationKnown(1800)
        XCTAssertNil(gate.take())
        gate.loadReturned(durationSec: 1800)
        XCTAssertNil(gate.take())
    }

    func testNoSecondStart() {
        var gate = AetherTrackingStartGate()
        gate.durationKnown(1800)
        gate.firstFrameShown(durationSec: 1800)
        XCTAssertEqual(gate.take(), 1800)
        gate.firstFrameShown(durationSec: 1800)   // a rebuild's frame
        gate.durationKnown(1900)
        gate.loadReturned(durationSec: 1900)
        XCTAssertNil(gate.take())
    }

    /// Zero and non-finite durations never count as known, and never overwrite a known one.
    func testZeroAndNonFiniteDurationsAreIgnored() {
        var gate = AetherTrackingStartGate()
        gate.durationKnown(.nan)
        gate.durationKnown(.infinity)
        gate.firstFrameShown(durationSec: -1)
        XCTAssertNil(gate.take())
        gate.durationKnown(2000)
        gate.durationKnown(0)
        XCTAssertEqual(gate.take(), 2000)
    }

    /// Every order of the three events: a start before the load returns always carries a positive duration,
    /// at most one start is taken, and once frame and load are both in, one start has been taken.
    func testEveryOrderOfTheThreeEvents() {
        let durations: [Double] = [0, 2856]
        for order in [[0, 1, 2], [0, 2, 1], [1, 0, 2], [1, 2, 0], [2, 0, 1], [2, 1, 0]] {
            for frameDuration in durations {
                for loadDuration in durations {
                    var gate = AetherTrackingStartGate()
                    var takes: [(Double, Bool)] = []
                    var returned = false
                    for event in order {
                        switch event {
                        case 0: gate.firstFrameShown(durationSec: frameDuration)
                        case 1: gate.durationKnown(2856)
                        default: gate.loadReturned(durationSec: loadDuration); returned = true
                        }
                        if let sec = gate.take() { takes.append((sec, returned)) }
                    }
                    let label = "order \(order) frame \(frameDuration) load \(loadDuration)"
                    XCTAssertEqual(takes.count, 1, label)
                    for (sec, afterReturn) in takes where !afterReturn {
                        XCTAssertGreaterThan(sec, 0, "a start before the return carries a duration: \(label)")
                    }
                }
            }
        }
    }
}
