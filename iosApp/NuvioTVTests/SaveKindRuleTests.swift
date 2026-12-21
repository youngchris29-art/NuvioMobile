import XCTest
@testable import NuvioTV

/// O2 Stage A, A2 and section 4: `SaveKindRule.classify(engine:event:isLive:everShowedFrame:durationSec:)`,
/// exhaustive over every engine × every event of A2's table, then with a live stream, no frame shown and no
/// duration on each. `nil` = no save. An event that is not that engine's (a cover on Native) is `nil` too.
final class SaveKindRuleTests: XCTestCase {
    private typealias Event = SaveKindRule.Event

    /// One of every event, the dispositions of mpv's latch included.
    private let events: [Event] = [
        .periodic,
        .cover,
        .disappear(.normal),
        .disappear(.replaced(positionSec: 42)),
        .disappear(.discard),
        .deinitialize,
        .stop(handedOff: false),
        .stop(handedOff: true),
        .ended,
        .ledgerFlush(fromHandOff: false),
        .ledgerFlush(fromHandOff: true),
    ]

    /// A2's table, row by row; every pair not listed is nil.
    private func expected(_ engine: SaveKindRule.Engine, _ event: Event) -> PlaybackSaveKind? {
        switch (engine, event) {
        case (.mpv, .periodic): return .periodic                       // poll save while playing (MPV:2904-2908)
        case (.mpv, .disappear(.normal)): return .final                // exit, or any cover (A4, HE)
        case (.mpv, .disappear(.replaced(_))): return .replaced          // the return replacement, owner valid
        case (.mpv, .ended): return .final                             // end of file under the Up Next card (HW)
        case (.native, .periodic): return .periodic                    // tick (NPC:1597-1603)
        case (.native, .stop(handedOff: true)): return .handoff        // stop() after onFallback
        case (.native, .stop(handedOff: false)): return .final         // stop() otherwise
        case (.native, .ended): return .final                          // the item's end (code r1 P2 1)
        case (.aether, .periodic): return .periodic                    // AE:866-868, :1224
        case (.aether, .cover): return .cover                          // the cover flush (AE:387-399)
        case (.aether, .ledgerFlush(fromHandOff: true)): return .handoff
        case (.aether, .ledgerFlush(fromHandOff: false)): return .final  // end, exit, deinit
        default: return nil                                            // mpv discard and deinit: the stop half only
        }
    }

    func testEveryEngineAndEventAsA2Lists() {
        for engine in SaveKindRule.Engine.allCases {
            for event in events {
                XCTAssertEqual(SaveKindRule.classify(engine: engine, event: event, isLive: false, everShowedFrame: true,
                                                     durationSec: 3_600),
                               expected(engine, event), "\(engine) \(event)")
            }
        }
    }

    func testALiveStreamNoFrameOrNoDurationSavesNothingOnEveryRow() {
        for engine in SaveKindRule.Engine.allCases {
            for event in events {
                XCTAssertNil(SaveKindRule.classify(engine: engine, event: event, isLive: true, everShowedFrame: true,
                                                   durationSec: 3_600), "live: \(engine) \(event)")
                XCTAssertNil(SaveKindRule.classify(engine: engine, event: event, isLive: false, everShowedFrame: false,
                                                   durationSec: 3_600), "no frame: \(engine) \(event)")
                for duration in [0, -1, Double.nan] {
                    XCTAssertNil(SaveKindRule.classify(engine: engine, event: event, isLive: false, everShowedFrame: true,
                                                       durationSec: duration), "duration \(duration): \(engine) \(event)")
                }
            }
        }
    }

    func testOnlyAFinalIsEverAFinal() {
        // The kinds that never send (I2): the rule must return each of them somewhere, and `final` only on the exits.
        var seen = Set<PlaybackSaveKind>()
        for engine in SaveKindRule.Engine.allCases {
            for event in events {
                if let kind = SaveKindRule.classify(engine: engine, event: event, isLive: false, everShowedFrame: true,
                                                    durationSec: 3_600) { seen.insert(kind) }
            }
        }
        XCTAssertEqual(seen, Set(PlaybackSaveKind.allCases), "every kind is reachable from A2's table")
        XCTAssertEqual(PlaybackSaveKind.allCases.count, 5, "periodic, cover, handoff, replaced, final")
    }

    /// A4: `MPVTeardownStop`'s one call site maps `.flushAndStop` by the latch's disposition: `.normal` is a
    /// `final`, `.replaced` a `replaced`; a discard (or a replacement whose owner changed) saves nothing.
    func testTheMPVTeardownLatchMapsToFinalOrReplaced() {
        func kindAtTeardown(_ disposition: MPVTeardownStop.Disposition, ownerValid: Bool) -> PlaybackSaveKind? {
            var latch = MPVTeardownStop()
            latch.prepare(disposition)
            guard case .flushAndStop = latch.next(.viewDidDisappear, livePositionSec: 300, ownerValid: ownerValid) else {
                return nil
            }
            return SaveKindRule.classify(engine: .mpv, event: .disappear(latch.disposition), isLive: false,
                                         everShowedFrame: true, durationSec: 3_600)
        }
        XCTAssertEqual(kindAtTeardown(.normal, ownerValid: true), .final)
        XCTAssertEqual(kindAtTeardown(.normal, ownerValid: false), .final,
                       "a normal exit saves; the owner-bound save decides admission (A5), not the latch")
        XCTAssertEqual(kindAtTeardown(.replaced(positionSec: 120), ownerValid: true), .replaced)
        XCTAssertNil(kindAtTeardown(.replaced(positionSec: 120), ownerValid: false), "an owner change discards")
        XCTAssertNil(kindAtTeardown(.discard, ownerValid: true))
    }
}
