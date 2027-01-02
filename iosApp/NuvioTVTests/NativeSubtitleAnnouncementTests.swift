import XCTest
import SharedCore
@testable import NuvioTV

/// GitHub issue 46: the flags and the order with which the app offers subtitle tracks to the Apple
/// player. No track is announced as forced, so Off means no subtitles.
final class NativeSubtitleAnnouncementTests: XCTestCase {
    private typealias A = NativeSubtitleAnnouncement
    private typealias Track = (language: String?, forced: Bool)
    private let no = SubtitleRenditionFlags(autoselect: false, isDefault: false)
    private let may = SubtitleRenditionFlags(autoselect: true, isDefault: false)
    private let start = SubtitleRenditionFlags(autoselect: true, isDefault: true)

    private let off = A.Plan(subtitlesOff: true)
    private let english = A.Plan(targets: ["en"])
    private let noAudioKnown = A.Plan(targets: ["en"], leaveToPlayer: true)
    private let forcedOnly = A.Plan(targets: ["en"], forcedOnly: true)

    private func flags(_ tracks: [Track], _ plan: A.Plan, taken: Bool = false) -> [SubtitleRenditionFlags] {
        A.flags(for: tracks, plan: plan, defaultTaken: taken,
                matches: { PlayerLanguagePreferencesKt.languageMatchesPreference(trackLanguage: $0, targetLanguage: $1) })
    }

    /// Every plan × full / forced × language fits / does not / is missing × a DEFAULT is taken or not.
    func testTheWholeTable() {
        struct Row { let plan: A.Plan, name: String, full: (SubtitleRenditionFlags, SubtitleRenditionFlags), fullOther: SubtitleRenditionFlags
                     let forced: (SubtitleRenditionFlags, SubtitleRenditionFlags), forcedOther: SubtitleRenditionFlags }
        // (free, taken) for a track whose language fits; one value for a track whose language does not.
        let rows = [
            Row(plan: off, name: "off", full: (no, no), fullOther: no, forced: (no, no), forcedOther: no),
            Row(plan: english, name: "language", full: (start, may), fullOther: no, forced: (no, no), forcedOther: no),
            Row(plan: noAudioKnown, name: "no audio known", full: (may, may), fullOther: may, forced: (no, no), forcedOther: no),
            Row(plan: forcedOnly, name: "forced only", full: (no, no), fullOther: no, forced: (start, no), forcedOther: no),
        ]
        for row in rows {
            XCTAssertEqual(flags([("en", false)], row.plan), [row.full.0], row.name)
            XCTAssertEqual(flags([("en", false)], row.plan, taken: true), [row.full.1], row.name)
            XCTAssertEqual(flags([("en", true)], row.plan), [row.forced.0], row.name)
            XCTAssertEqual(flags([("en", true)], row.plan, taken: true), [row.forced.1], row.name)
            for other in ["fr", nil] as [String?] {
                for taken in [false, true] {
                    XCTAssertEqual(flags([(other, false)], row.plan, taken: taken), [row.fullOther], row.name)
                    XCTAssertEqual(flags([(other, true)], row.plan, taken: taken), [row.forcedOther], row.name)
                }
            }
        }
    }

    /// Full tracks keep the flags they had before issue 46, except in the forced-only plan.
    func testFullTracksKeepTheirFlags() {
        let tracks: [Track] = [("fr", false), ("en", false), (nil, false), ("en-US", false)]
        for plan in [off, english, noAudioKnown] {
            for taken in [false, true] {
                XCTAssertEqual(flags(tracks, plan, taken: taken), flagsBeforeIssue46(tracks, plan, taken: taken))
            }
        }
        XCTAssertEqual(flagsBeforeIssue46(tracks, forcedOnly, taken: false), [no, may, no, may])
        XCTAssertEqual(flags(tracks, forcedOnly), [no, no, no, no])
    }

    /// Every list of up to four tracks in every plan: at most one DEFAULT, none when one is taken, and a
    /// forced track is free for the system only when the app starts it.
    func testInvariantsOverEveryShortList() {
        let kinds: [Track] = [("en", false), ("en", true), ("fr", false), ("fr", true)]
        var lists: [[Track]] = [[]]
        for _ in 0..<4 { lists += lists.flatMap { list in kinds.map { list + [$0] } } }
        for plan in [off, english, noAudioKnown, forcedOnly] {
            for list in lists {
                for taken in [false, true] {
                    let out = flags(list, plan, taken: taken)
                    XCTAssertEqual(out.count, list.count)
                    XCTAssertLessThanOrEqual(out.filter(\.isDefault).count, taken ? 0 : 1)
                    for (track, flag) in zip(list, out) where track.forced { XCTAssertEqual(flag.autoselect, flag.isDefault) }
                    if plan == off { XCTAssertTrue(out.allSatisfy { $0 == no }) }
                }
            }
        }
    }

    func testAFullTrackStartsWhenTheForcedOneStandsFirst() {
        XCTAssertEqual(flags([("en", true), ("en", false)], english), [no, start])
    }

    func testOnlyAForcedTrackInTheLanguageDoesNotStart() {
        XCTAssertEqual(flags([("fr", false), ("en", true)], english), [no, no])
    }

    func testForcedOnlyPlanStartsTheFirstForcedTrack() {
        XCTAssertEqual(flags([("en", false), ("en", true), ("en", true)], forcedOnly), [no, start, no])
    }

    func testLineOrder() {
        XCTAssertEqual(A.lineOrder(forced: [true, false, true, false]), [1, 3, 0, 2])
        XCTAssertEqual(A.lineOrder(forced: [false, false]), [0, 1])
        XCTAssertEqual(A.lineOrder(forced: [true, true]), [0, 1])
        XCTAssertEqual(A.lineOrder(forced: []), [])
    }

    /// Which settings lead to which plan: none only when no audio track is known; an audio track whose
    /// language cannot be told gets the ordinary plan.
    func testTheSharedPlanWithAnUnknownAudioLanguage() throws {
        func plan(_ audio: AudioTrack?) -> SubtitleAutoSelectionPlan? {
            PlayerTrackSelectionKt.resolveSubtitleAutoSelectionPlan(
                selectedAudioTrack: audio, preferredAudioTargets: ["en"], preferredSubtitleTargets: ["en"], useForcedSubtitles: true)
        }
        XCTAssertNil(plan(nil))
        let untold = try XCTUnwrap(plan(AudioTrack(index: 0, id: "1", label: "", language: nil, isSelected: true)))
        XCTAssertEqual(untold.targets, ["en"])
        XCTAssertTrue(untold.mode == .normalOnly)
        let told = try XCTUnwrap(plan(AudioTrack(index: 0, id: "1", label: "English", language: "en", isSelected: true)))
        XCTAssertTrue(told.mode == .forcedOnly)
    }

    /// The table as it was before issue 46, written out again.
    private func flagsBeforeIssue46(_ tracks: [Track], _ plan: A.Plan, taken: Bool) -> [SubtitleRenditionFlags] {
        var defaultTaken = plan.leaveToPlayer || taken
        return tracks.map { track in
            guard !plan.subtitlesOff else { return SubtitleRenditionFlags(autoselect: track.forced, isDefault: false) }
            guard !plan.leaveToPlayer else { return .legacy }
            let matches = plan.targets.contains {
                PlayerLanguagePreferencesKt.languageMatchesPreference(trackLanguage: track.language ?? "", targetLanguage: $0)
            }
            let isDefault = matches && (plan.forcedOnly ? track.forced : !track.forced) && !defaultTaken
            if isDefault { defaultTaken = true }
            return SubtitleRenditionFlags(autoselect: matches || track.forced, isDefault: isDefault)
        }
    }
}
