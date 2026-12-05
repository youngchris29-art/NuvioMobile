import XCTest
import SharedCore
@testable import NuvioTV

/// Spec S5 3.2 and 8.2: the Apple player's style snapshot and live apply, through the coordinator's
/// seam (`NativeSubtitleStyleFollower`, owned by `NativePlaybackCoordinator`). The repository read and
/// the item write are injected: `published` stands in for `PlayerSettingsRepository.uiState.value`,
/// `applied` records each `textStyleRules` set on the current item.
@MainActor
final class NativeSubtitleStyleFollowerTests: XCTestCase {
    private var published: SubtitleStyleState?
    private var applied: [NativeSubtitleStyle.Input] = []

    private func makeFollower() -> NativeSubtitleStyleFollower {
        NativeSubtitleStyleFollower(read: { [unowned self] in self.published },
                                    applyToCurrentItem: { [unowned self] in self.applied.append($0) })
    }

    private func style(sp: Int32 = 18, background: Int64 = 0) -> SubtitleStyleState {
        SubtitleStyleState(textColor: 0xFFFF_FFFF, backgroundColor: background, outlineColor: 0xFF00_0000,
                           outlineEnabled: true, outlineWidth: 2, bold: false, fontSizeSp: sp, bottomOffset: 20,
                           stripSdh: false, useForcedSubtitles: false, showOnlyPreferredLanguages: false)
    }

    func testAdoptReadsThePublishedStyleWhenItRuns() {
        let follower = makeFollower()
        XCTAssertEqual(follower.snapshot, .default)
        XCTAssertFalse(follower.adoptLatest(), "nothing published yet: the default stays")
        published = style(sp: 24)
        XCTAssertTrue(follower.adoptLatest())
        XCTAssertEqual(follower.snapshot.fontSizeSp, 24)
        XCTAssertEqual(applied.map(\.fontSizeSp), [24])
        XCTAssertFalse(follower.adoptLatest(), "the same style again applies nothing")
        XCTAssertEqual(applied.count, 1)
    }

    /// A watcher emission queued before `stop()` does nothing after it.
    func testAnEmissionQueuedBeforeStopDoesNothingAfterIt() {
        let follower = makeFollower()
        published = style(sp: 18, background: 0x8000_0000)
        follower.adoptLatest()
        let queuedGeneration = follower.generation
        published = style(sp: 30)
        follower.stop()
        XCTAssertFalse(follower.deliver(generation: queuedGeneration))
        XCTAssertNotEqual(follower.generation, queuedGeneration, "stop bumps the generation")
        XCTAssertEqual(follower.snapshot.fontSizeSp, 18, "the snapshot keeps the value from before the stop")
        XCTAssertEqual(applied.count, 1)
        XCTAssertFalse(follower.adoptLatest(), "nothing adopts after the session ended")
    }

    /// An older queued callback, run after a newer `adoptLatest()`, leaves the newer value: it reads
    /// the repository when it runs and finds nothing new.
    func testAnOlderCallbackAfterANewerAdoptLeavesTheNewerValue() {
        let follower = makeFollower()
        published = style(sp: 18)
        follower.adoptLatest()
        let generation = follower.generation
        // The watcher emitted 20 (callback queued), then 26 was published and adopted directly.
        published = style(sp: 26)
        XCTAssertTrue(follower.adoptLatest())
        XCTAssertFalse(follower.deliver(generation: generation), "the queued callback finds no change")
        XCTAssertEqual(follower.snapshot.fontSizeSp, 26)
        XCTAssertEqual(applied.map(\.fontSizeSp), [18, 26])
    }

    /// Callbacks in any order converge on the latest published value.
    func testCallbacksConvergeOnTheLatestValue() {
        let follower = makeFollower()
        let generation = follower.generation
        for sp: Int32 in [20, 22, 21] {
            published = style(sp: sp)
        }
        XCTAssertTrue(follower.deliver(generation: generation))
        XCTAssertFalse(follower.deliver(generation: generation))
        XCTAssertFalse(follower.deliver(generation: generation))
        XCTAssertEqual(follower.snapshot.fontSizeSp, 21)
        XCTAssertEqual(applied.map(\.fontSizeSp), [21])
    }

    func testACallbackFromAnotherGenerationIsIgnored() {
        let follower = makeFollower()
        published = style(sp: 30)
        XCTAssertFalse(follower.deliver(generation: follower.generation + 1))
        XCTAssertEqual(follower.snapshot, .default)
        XCTAssertTrue(applied.isEmpty)
    }

    /// A rebuild or retry item is decorated from the snapshot, which holds the latest adopted value,
    /// including a finer background alpha and an off-menu size.
    func testDecorationReadsTheLatestSnapshot() {
        let follower = makeFollower()
        published = style(sp: 18)
        follower.adoptLatest()
        published = style(sp: 37, background: 0x4D00_0000)
        follower.deliver(generation: follower.generation)
        let expected = NativeSubtitleStyle.input(from: style(sp: 37, background: 0x4D00_0000))
        XCTAssertEqual(follower.snapshot, expected)
        XCTAssertEqual(NativeSubtitleStyle.logLine(follower.snapshot),
                       "[Subs] style rule fg=#FFFFFFFF bg=#4D000000 edge=uniform bold=0 size=206%")
        XCTAssertEqual(NativeSubtitleStyle.rules(follower.snapshot).count, 1)
    }
}
