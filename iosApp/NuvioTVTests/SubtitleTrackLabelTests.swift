import XCTest
import NuvioAether
import SharedCore
@testable import NuvioTV

/// Spec S5 W4 (section 7 `SubtitleTrackLabel`, 8.2): subtitle row labels are "lang · title" with no
/// " (codec)" suffix on mpv and Aether, the "Track n" fallback stays, and the row carries the format
/// badge from the codec or, for an add-on file, from its URL. The audio labels are pinned byte for
/// byte in `PlayerTrackCodecTests` and the audio pin at the end of this file.
@MainActor
final class SubtitleTrackLabelTests: XCTestCase {

    private let dot = " \u{00B7} "
    private func track(_ n: Int) -> String { String(localized: "Track \(n)") }
    private var off: String { String(localized: "Off") }

    // MARK: - Label

    func testMpvShapes() {
        // The mpv walk passes the raw `lang` and `title` reads.
        XCTAssertEqual(SubtitleTrackLabel.label(lang: "eng", title: "English", fallbackId: 3), "eng\(dot)English")
        XCTAssertEqual(Array(SubtitleTrackLabel.label(lang: "eng", title: "English", fallbackId: 3).utf8),
                       Array("eng \u{00B7} English".utf8))
        XCTAssertEqual(SubtitleTrackLabel.label(lang: "en", title: "Smoke EN", fallbackId: 9), "en\(dot)Smoke EN")
        XCTAssertEqual(SubtitleTrackLabel.label(lang: "jpn", title: "", fallbackId: 4), "jpn")
        XCTAssertEqual(SubtitleTrackLabel.label(lang: "", title: "Signs", fallbackId: 4), "Signs")
        XCTAssertEqual(SubtitleTrackLabel.label(lang: "  eng ", title: "\tSigns  ", fallbackId: 4), "eng\(dot)Signs",
                       "spaces and tabs trimmed like the audio label")
    }

    func testAetherShapes() {
        let tracks = [AetherTrack(id: 2, name: "English", codec: "subrip", language: "eng"),
                      AetherTrack(id: 3, name: " Signs ", codec: " ass ", language: " eng "),
                      AetherTrack(id: 4, name: "", codec: "hdmv_pgs_subtitle", language: "jpn"),
                      AetherTrack(id: 5, name: "Unnamed", codec: "", language: nil),
                      AetherTrack(id: 6, name: "", codec: "dvd_subtitle", language: nil)]
        let rows = AetherTrackRows.subtitles(tracks, activeID: 3)
        XCTAssertEqual(rows.map(\.label), [off, "eng\(dot)English", "eng\(dot)Signs", "jpn", "Unnamed", track(6)])
        XCTAssertEqual(rows.map(\.badge), [nil, nil, "ASS", "PGS", nil, "VobSub"])
        XCTAssertEqual(rows.map(\.codec), ["", "subrip", "ass", "hdmv_pgs_subtitle", "", "dvd_subtitle"],
                       "the W3 codec field is unchanged")
    }

    func testEmptyCodecHasNoSuffixAndNoBadge() {
        XCTAssertEqual(SubtitleTrackLabel.label(lang: "eng", title: "English", fallbackId: 1), "eng\(dot)English")
        XCTAssertNil(SubtitleTrackLabel.badge(codec: "", addonSource: nil))
        XCTAssertNil(SubtitleTrackLabel.badge(codec: nil, addonSource: nil))
        XCTAssertNil(SubtitleTrackLabel.badge(codec: "subrip", addonSource: nil))
    }

    func testTrackFallback() {
        XCTAssertEqual(SubtitleTrackLabel.label(lang: "", title: "", fallbackId: 7), track(7))
        XCTAssertEqual(SubtitleTrackLabel.label(lang: nil, title: nil, fallbackId: 7), track(7))
        XCTAssertEqual(SubtitleTrackLabel.label(lang: " ", title: "\t", fallbackId: 5), track(5))
        XCTAssertNotEqual(track(7), track(5))
    }

    // MARK: - Badge

    func testBadgeFromTheCodec() {
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: "ass", addonSource: nil), "ASS")
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: " SSA ", addonSource: nil), "ASS")
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: "hdmv_pgs_subtitle", addonSource: nil), "PGS")
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: "dvd_subtitle", addonSource: nil), "VobSub")
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: "dvb_subtitle", addonSource: nil), "DVB")
    }

    func testBadgeFromAnAddonFileWhenTheCodecDoesNotName() {
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: "", addonSource: "https://subs.example/x/Show.S01E01.ASS?token=1"), "ASS")
        XCTAssertNil(SubtitleTrackLabel.badge(codec: "", addonSource: "https://subs.example/x/Show.S01E01.srt"))
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: "subrip", addonSource: "https://subs.example/a.ssa"), "ASS",
                       "a codec with no badge falls back to the add-on URL")
        XCTAssertEqual(SubtitleTrackLabel.badge(codec: "hdmv_pgs_subtitle", addonSource: "https://subs.example/a.ass"), "PGS",
                       "the codec wins when it names a badge")
    }

    func testAetherAddonRowsTakeTheBadgeFromTheirURL() {
        let base = AetherTrack.externalTrackIDBase
        let tracks = [AetherTrack(id: base, name: "Add-on EN", codec: "", language: "en"),
                      AetherTrack(id: base + 1, name: "Add-on FR", codec: "", language: "fr")]
        let rows = AetherTrackRows.subtitles(tracks, activeID: nil,
                                             externalSources: [base: "https://subs.example/en.ass",
                                                               base + 1: "https://subs.example/fr.srt"])
        XCTAssertEqual(rows.map(\.badge), [nil, "ASS", nil])
        XCTAssertEqual(rows.map(\.label), [off, "en\(dot)Add-on EN", "fr\(dot)Add-on FR"])
    }

    // MARK: - The row model (both engines feed the popover through the same mapping)

    func testBadgeReachesThePopoverRowsForEmbeddedAndAddonRows() {
        let tracks = [PlayerTrack(id: -1, label: off, isSelected: false),
                      PlayerTrack(id: 2, label: "eng\(dot)Signs", isSelected: true, codec: "ass", badge: "ASS"),
                      PlayerTrack(id: 3, label: "eng\(dot)English", isSelected: false, codec: "subrip"),
                      PlayerTrack(id: 9, label: "en\(dot)Add-on", isSelected: false, codec: "", badge: "ASS")]
        let options = MPVPlayerPanelAdapter.subtitleOptions(tracks)
        XCTAssertEqual(options.map(\.id), ["off", "2", "3", "9"])
        XCTAssertEqual(options.map(\.title), [off, "eng\(dot)Signs", "eng\(dot)English", "en\(dot)Add-on"])
        XCTAssertEqual(options.map(\.badge), [nil, "ASS", nil, "ASS"])
        XCTAssertEqual(options.map(\.isSelected), [false, true, false, false])
        XCTAssertTrue(MPVPlayerPanelAdapter.subtitleOptions([]).isEmpty)
    }

    func testVoiceOverReadsTheFullTitleThenTheBadgeAsOneLabel() {
        let long = "en\(dot)A very long add-on subtitle title that cannot fit in the popover row"
        XCTAssertEqual(PlayerPanelOption(id: "9", title: long, group: .embedded, isSelected: true, badge: "ASS").spokenLabel,
                       long + ", ASS", "the full title, never the truncated text, then the badge")
        XCTAssertEqual(PlayerPanelOption(id: "4", title: "jpn", detail: "Forced", group: .embedded, isSelected: false,
                                         badge: "PGS").spokenLabel, "jpn, PGS, Forced")
        XCTAssertNil(PlayerPanelOption(id: "3", title: "eng", group: .embedded, isSelected: false).spokenLabel,
                     "an unbadged row keeps the button's own label")
        XCTAssertNil(PlayerPanelOption(id: "off", title: off, group: .off, isSelected: false).spokenLabel)
    }

    func testBadgeChangeAloneMakesRowsUnequal() {
        // A late codec redraws the badge through the walks' `!=` checks.
        XCTAssertNotEqual(PlayerTrack(id: 2, label: "x", isSelected: false, codec: "ass", badge: nil),
                          PlayerTrack(id: 2, label: "x", isSelected: false, codec: "ass", badge: "ASS"))
    }

    // MARK: - Audio label pin (spec 8.2): byte for byte what it was before W4

    func testAudioLabelsArePinned() {
        let mpvAudio = MPVTrackRows.row(lang: "eng", title: "Stereo", codec: "aac", fallbackId: 1).label
        XCTAssertEqual(Array(mpvAudio.utf8), Array("eng \u{00B7} Stereo (aac)".utf8))
        XCTAssertEqual(MPVTrackRows.row(lang: "", title: "", codec: "", fallbackId: 7).label, track(7))
        XCTAssertEqual(MPVTrackRows.row(lang: "", title: "", codec: "ac3", fallbackId: 3).label, track(3) + " (ac3)")
        let aetherAudio = AetherTrackRows.label(AetherTrack(id: 1, name: "Stereo", codec: "aac", language: "eng"))
        XCTAssertEqual(Array(aetherAudio.utf8), Array("eng \u{00B7} Stereo (aac)".utf8))
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 9, name: "", codec: "", language: nil)), track(9))
        XCTAssertEqual(AetherTrackRows.audio([AetherTrack(id: 1, name: "Stereo", codec: "aac", language: "eng")], activeID: 1)
                        .map(\.badge), [nil], "audio rows carry no badge")
    }
}
