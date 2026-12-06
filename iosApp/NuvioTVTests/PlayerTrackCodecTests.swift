import XCTest
import NuvioAether
import SharedCore
@testable import NuvioTV

/// Spec S5 W3 (codec on `PlayerTrack`) and 8.2 (the audio label test). Subtitle rows carry the engine's
/// codec; audio rows and the Off row carry none; every label stays byte for byte what it is today, so
/// W4's subtitle-only label change cannot move an audio label by accident.
///
/// The mpv walk reads libmpv and is not unit-testable; it hands its RAW `lang`, `title` and `codec`
/// reads to `MPVTrackRows.row`, which does all the normalization (pinned here) and returns the label
/// and the trimmed codec for the row.
///
/// "Track n" and "Off" are localized in the code; the tests compare those parts against the same
/// lookups (`String(localized:)`, same key, the app's table, as `LanguageOptionsTests` does), so the
/// structure around them stays pinned byte for byte under any test-host language.
@MainActor
final class PlayerTrackCodecTests: XCTestCase {

    private let dot = " \u{00B7} "
    private func track(_ n: Int) -> String { String(localized: "Track \(n)") }
    private var off: String { String(localized: "Off") }

    private func mpv(_ lang: String?, _ title: String?, _ codec: String?, id: Int = 1) -> (label: String, codec: String) {
        MPVTrackRows.row(lang: lang, title: title, codec: codec, fallbackId: id)
    }

    // MARK: - Aether rows

    func testAetherSubtitleRowsCarryTheTrimmedCodec() {
        let tracks = [AetherTrack(id: 2, name: "English", codec: "subrip", language: "eng"),
                      AetherTrack(id: 3, name: "Signs", codec: " ass ", language: "eng"),
                      AetherTrack(id: 4, name: "", codec: "hdmv_pgs_subtitle", language: "jpn"),
                      AetherTrack(id: 5, name: "Unnamed", codec: "", language: nil)]
        let rows = AetherTrackRows.subtitles(tracks, activeID: 3)
        XCTAssertEqual(rows.map(\.id), [-1, 2, 3, 4, 5])
        XCTAssertEqual(rows.map(\.codec), ["", "subrip", "ass", "hdmv_pgs_subtitle", ""],
                       "the Off row has no codec; each track row has its own, trimmed")
    }

    func testAetherAudioRowsCarryNoCodec() {
        let tracks = [AetherTrack(id: 1, name: "Stereo", codec: "aac", language: "eng", channels: 2),
                      AetherTrack(id: 2, name: "Surround", codec: "eac3", language: "eng", channels: 6)]
        let rows = AetherTrackRows.audio(tracks, activeID: 1)
        XCTAssertEqual(rows.map(\.codec), ["", ""])
        // The codec still reaches the audio label exactly as before.
        XCTAssertEqual(rows.map(\.label), ["eng\(dot)Stereo (aac)", "eng\(dot)Surround (eac3)"])
    }

    // MARK: - mpv rows: labels byte for byte (today's output; W4 must not change audio labels)

    func testMpvLabelShapes() {
        XCTAssertEqual(mpv("eng", "Stereo", "aac").label, "eng \u{00B7} Stereo (aac)")
        XCTAssertEqual(Array(mpv("eng", "Stereo", "aac").label.utf8), Array("eng \u{00B7} Stereo (aac)".utf8))
        XCTAssertEqual(mpv("eng", "", "truehd").label, "eng (truehd)")
        XCTAssertEqual(mpv("", "Commentary", "").label, "Commentary")
        XCTAssertEqual(mpv("fre", "VF", "").label, "fre\(dot)VF")
    }

    func testMpvTrackFallback() {
        XCTAssertEqual(mpv("", "", "", id: 7).label, track(7))
        XCTAssertEqual(mpv(nil, nil, nil, id: 7).label, track(7), "missing properties read as empty")
        XCTAssertEqual(mpv("", "", "ac3", id: 3).label, track(3) + " (ac3)")
        XCTAssertNotEqual(track(7), track(3), "the id is part of the fallback")
    }

    func testMpvTrimsSpacesAndTabsAroundEachInput() {
        XCTAssertEqual(mpv("  eng ", "Stereo", "aac").label, "eng\(dot)Stereo (aac)", "lang")
        XCTAssertEqual(mpv("eng", "\tStereo  ", "aac").label, "eng\(dot)Stereo (aac)", "title")
        XCTAssertEqual(mpv("eng", "Stereo", " aac\t").label, "eng\(dot)Stereo (aac)", "codec in the label")
        XCTAssertEqual(mpv("eng", "Stereo", " aac\t").codec, "aac", "codec on the row")
        XCTAssertEqual(mpv(" eng ", " Main Title ", " subrip ").label, "eng\(dot)Main Title (subrip)",
                       "inner spaces kept")
    }

    func testMpvInputsEmptyAfterTrimAreDropped() {
        XCTAssertEqual(mpv("   ", "Stereo", "aac").label, "Stereo (aac)", "lang dropped")
        XCTAssertEqual(mpv("eng", " \t ", "aac").label, "eng (aac)", "title dropped")
        XCTAssertEqual(mpv("eng", "Stereo", "  ").label, "eng\(dot)Stereo", "codec dropped from the label")
        XCTAssertEqual(mpv("eng", "Stereo", "  ").codec, "", "codec empty on the row")
        XCTAssertEqual(mpv(" ", "\t", " ", id: 5).label, track(5), "all empty → fallback")
        XCTAssertEqual(mpv(nil, "Stereo", nil).codec, "")
    }

    func testMpvTrimsOnlySpacesAndTabs() {
        // `.whitespaces`, as the walk always trimmed: a newline is not removed.
        XCTAssertEqual(mpv("eng\n", "", "").label, "eng\n")
    }

    // MARK: - Aether labels byte for byte

    func testAetherAudioLabelShapes() {
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: "Stereo", codec: "aac", language: "eng")),
                       "eng \u{00B7} Stereo (aac)")
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: " Stereo ", codec: " aac ", language: " eng ")),
                       "eng\(dot)Stereo (aac)", "every part trimmed")
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: "", codec: "eac3", language: "eng")),
                       "eng (eac3)")
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: "Commentary", codec: "", language: nil)),
                       "Commentary")
    }

    func testAetherTrackFallback() {
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 9, name: "", codec: "", language: nil)), track(9))
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 4, name: "  ", codec: "dts", language: "")),
                       track(4) + " (dts)")
    }

    func testW4DropsTheCodecFromSubtitleRowsOnly() {
        // W4: subtitle rows read "lang · title" (`SubtitleTrackLabel`); the audio label function
        // (`MPVTrackRows.row`, `AetherTrackRows.label`) still appends " (codec)".
        let rows = AetherTrackRows.subtitles([AetherTrack(id: 2, name: "English", codec: "subrip", language: "eng")],
                                             activeID: nil)
        XCTAssertEqual(rows.map(\.label), [off, "eng\(dot)English"])
        XCTAssertEqual(mpv("eng", "English", "subrip").label, "eng\(dot)English (subrip)", "the audio-row function is unchanged")
        XCTAssertEqual(AetherTrackRows.audio([AetherTrack(id: 1, name: "Stereo", codec: "aac", language: "eng")], activeID: nil)
                        .map(\.label), ["eng\(dot)Stereo (aac)"])
    }

    // MARK: - Equality

    func testCodecAloneMakesRowsUnequal() {
        // Same id, label and selection; only the codec differs. This is the case a title ending in the
        // codec suffix produces ("English (ass)" with no codec, then "English" with codec "ass"), and the
        // late-codec publish W5 relies on once W4 drops " (codec)" from subtitle labels.
        let titled = mpv("", "English (ass)", "")
        let coded = mpv("", "English", "ass")
        XCTAssertEqual(titled.label, coded.label)
        let before = PlayerTrack(id: 2, label: titled.label, isSelected: true, codec: titled.codec)
        let after = PlayerTrack(id: 2, label: coded.label, isSelected: true, codec: coded.codec)
        XCTAssertNotEqual(before, after)
        XCTAssertNotEqual(PlayerTrack(id: 2, label: "x", isSelected: false, codec: ""),
                          PlayerTrack(id: 2, label: "x", isSelected: false, codec: "subrip"))
        XCTAssertEqual(PlayerTrack(id: 2, label: "x", isSelected: false, codec: "subrip"),
                       PlayerTrack(id: 2, label: "x", isSelected: false, codec: "subrip"))
    }

    func testLateCodecWithTodaysLabelChangesBoth() {
        let before = mpv("eng", "", "")
        let after = mpv("eng", "", "ass")
        XCTAssertNotEqual(before.label, after.label)
        XCTAssertNotEqual(PlayerTrack(id: 2, label: before.label, isSelected: true, codec: before.codec),
                          PlayerTrack(id: 2, label: after.label, isSelected: true, codec: after.codec))
    }

    func testThreeArgumentRowsHaveNoCodec() {
        XCTAssertEqual(PlayerTrack(id: 1, label: "eng (aac)", isSelected: false).codec, "")
    }
}
