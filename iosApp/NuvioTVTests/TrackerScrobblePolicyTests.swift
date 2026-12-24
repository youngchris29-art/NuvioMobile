import XCTest
@testable import NuvioTV
import SharedCore

/// Unit tests for `TrackerScrobblePolicy` (`Screens/PlaybackProgressRecorder.swift`) — the pure
/// decisions behind the non-Trakt scrobble fan-out both player engines run next to their Trakt
/// session: which connected providers receive it, and the short-placeholder guard (shared floor
/// 121 s) applied before `start` and at `stop`, matching the Trakt drivers.
final class TrackerScrobblePolicyTests: XCTestCase {

    // MARK: Recipients

    func testTraktIsExcludedBecauseItHasItsOwnDriverPath() {
        XCTAssertFalse(TrackerScrobblePolicy.receivesFanout(storageId: TrackingProviderId.trakt.storageId))
        XCTAssertFalse(TrackerScrobblePolicy.receivesFanout(storageId: "TRAKT"))
    }

    func testSimklAndMdbListReceiveTheFanout() {
        XCTAssertTrue(TrackerScrobblePolicy.receivesFanout(storageId: TrackingProviderId.simkl.storageId))
        XCTAssertTrue(TrackerScrobblePolicy.receivesFanout(storageId: TrackingProviderId.mdblist.storageId))
    }

    func testEveryProviderExceptTraktReceivesTheFanout() {
        let recipients = TrackingProviderId.entries
            .filter { TrackerScrobblePolicy.receivesFanout(storageId: $0.storageId) }
        XCTAssertEqual(recipients.count, TrackingProviderId.entries.count - 1)
        XCTAssertFalse(recipients.contains(TrackingProviderId.trakt))
    }

    // MARK: Short-placeholder guard

    func testShortPlaceholderNeverOpensASession() {
        XCTAssertFalse(TrackerScrobblePolicy.shouldOpen(durationSec: 30))
        XCTAssertFalse(TrackerScrobblePolicy.shouldOpen(durationSec: 120))
    }

    func testRealContentAndUnknownDurationOpen() {
        XCTAssertTrue(TrackerScrobblePolicy.shouldOpen(durationSec: 2700))
        // Unknown (0 / non-finite) duration is not a placeholder — same as the Trakt drivers.
        XCTAssertTrue(TrackerScrobblePolicy.shouldOpen(durationSec: 0))
        XCTAssertTrue(TrackerScrobblePolicy.shouldOpen(durationSec: .nan))
    }

    func testStopOfALateDetectedPlaceholderReportsZero() {
        XCTAssertEqual(TrackerScrobblePolicy.stopPercent(positionSec: 29, durationSec: 30, isLive: false), 0)
    }

    func testStopReportsClampedPercentage() {
        XCTAssertEqual(TrackerScrobblePolicy.stopPercent(positionSec: 1350, durationSec: 2700, isLive: false), 50, accuracy: 0.001)
        XCTAssertEqual(TrackerScrobblePolicy.stopPercent(positionSec: 3000, durationSec: 2700, isLive: false), 100)
        XCTAssertEqual(TrackerScrobblePolicy.percent(positionSec: -5, durationSec: 2700), 0)
        XCTAssertEqual(TrackerScrobblePolicy.percent(positionSec: 10, durationSec: 0), 0)
    }

    /// Both engines close Trakt (`PlaybackProgressRecorder.stopTrakt`, mpv's `stopTraktScrobble`)
    /// and the Simkl / MDBList fan-out through `stopPercent`. A live stream near the live edge reads
    /// ~100 % of what is loaded: it must close at 0 so no tracker marks it watched.
    func testStopOfALiveStreamReportsZero() {
        XCTAssertEqual(TrackerScrobblePolicy.stopPercent(positionSec: 3_590, durationSec: 3_600, isLive: true), 0)
        XCTAssertEqual(TrackerScrobblePolicy.stopPercent(positionSec: 600, durationSec: 3_600, isLive: true), 0)
        XCTAssertEqual(TrackerScrobblePolicy.stopPercent(positionSec: 3_590, durationSec: 3_600, isLive: false), 99.72,
                       accuracy: 0.01, "the same position on a VOD still closes at its percentage")
    }

    // MARK: O3b-m: the MDBList start band (KK = A)

    private let mdb = TrackingProviderId.mdblist.storageId
    private let simkl = TrackingProviderId.simkl.storageId

    private func to(_ all: [String], _ action: TrackerScrobbleDispatch, _ percent: Double) -> [String] {
        TrackerScrobblePolicy.recipients(all, action: action, percent: percent) { $0 }
    }

    func testMdbListStartLeftOutAtEightyOrMore() {
        XCTAssertEqual(to([simkl, mdb], .start, 79.999), [simkl, mdb], "under 80 % the start still goes")
        for pct in [80.0, 95, 100] {
            XCTAssertEqual(to([simkl, mdb], .start, pct), [simkl], "\(pct) %")
        }
    }

    func testOtherProvidersKeepTheirStart() {
        XCTAssertEqual(to([simkl], .start, 95), [simkl])
        XCTAssertEqual(to(["MDBList", "MDBLIST", simkl], .start, 95), [simkl], "MDBList in any case is left out")
    }

    func testTheStopGoesToEveryRecipient() {
        XCTAssertEqual(to([simkl, mdb], .stop, 95), [simkl, mdb])
        XCTAssertEqual(to([mdb], .stop, 100), [mdb])
    }

    func testRecipientOrderIsKept() {
        XCTAssertEqual(to(["b", mdb, "a", simkl], .start, 90), ["b", "a", simkl])
        XCTAssertEqual(to(["b", mdb, "a", simkl], .start, 10), ["b", mdb, "a", simkl])
    }

    func testUnknownDurationGoesAtZero() {
        let pct = TrackerScrobblePolicy.percent(positionSec: 5_000, durationSec: 0)
        XCTAssertEqual(pct, 0)
        XCTAssertEqual(to([mdb], .start, pct), [mdb])
        XCTAssertEqual(to([mdb], .start, TrackerScrobblePolicy.percent(positionSec: .nan, durationSec: 100)), [mdb])
    }
}
