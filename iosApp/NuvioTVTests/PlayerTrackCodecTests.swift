import XCTest
import NuvioAether
import SharedCore
@testable import NuvioTV

/// Spec S5 W3 (codec on `PlayerTrack`) and 8.2 (the audio label test). Subtitle rows carry the engine's
/// codec; audio rows and the Off row carry none; every label stays byte for byte what it is today, so
/// W4's subtitle-only label change cannot move an audio label by accident.
///
/// The mpv walk itself reads libmpv and is not unit-testable; its label goes through `MPVTrackRows.label`
/// (pinned here) and its subtitle rows get the same trimmed codec string the label used.
final class PlayerTrackCodecTests: XCTestCase {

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
        XCTAssertEqual(rows.map(\.label), ["eng \u{00B7} Stereo (aac)", "eng \u{00B7} Surround (eac3)"])
    }

    // MARK: - Audio labels, byte for byte (today's output; W4 must not change them)

    func testMpvAudioLabelShapes() {
        XCTAssertEqual(MPVTrackRows.label(lang: "eng", title: "Stereo", codec: "aac", fallbackId: 1),
                       "eng \u{00B7} Stereo (aac)")
        XCTAssertEqual(Array(MPVTrackRows.label(lang: "eng", title: "Stereo", codec: "aac", fallbackId: 1).utf8),
                       Array("eng \u{00B7} Stereo (aac)".utf8))
        XCTAssertEqual(MPVTrackRows.label(lang: "eng", title: "", codec: "truehd", fallbackId: 1), "eng (truehd)")
        XCTAssertEqual(MPVTrackRows.label(lang: "", title: "Commentary", codec: "", fallbackId: 1), "Commentary")
        XCTAssertEqual(MPVTrackRows.label(lang: "fre", title: "VF", codec: "", fallbackId: 1), "fre \u{00B7} VF")
    }

    func testMpvTrackFallback() {
        XCTAssertEqual(MPVTrackRows.label(lang: "", title: "", codec: "", fallbackId: 7), "Track 7")
        XCTAssertEqual(MPVTrackRows.label(lang: "", title: "", codec: "ac3", fallbackId: 3), "Track 3 (ac3)")
    }

    func testAetherAudioLabelShapes() {
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: "Stereo", codec: "aac", language: "eng")),
                       "eng \u{00B7} Stereo (aac)")
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: " Stereo ", codec: " aac ", language: " eng ")),
                       "eng \u{00B7} Stereo (aac)", "every part trimmed")
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: "", codec: "eac3", language: "eng")),
                       "eng (eac3)")
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 1, name: "Commentary", codec: "", language: nil)),
                       "Commentary")
    }

    func testAetherTrackFallback() {
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 9, name: "", codec: "", language: nil)), "Track 9")
        XCTAssertEqual(AetherTrackRows.label(AetherTrack(id: 4, name: "  ", codec: "dts", language: "")), "Track 4 (dts)")
    }

    func testSubtitleLabelsAreUnchangedInThisWave() {
        // W3 adds the codec field only; subtitle rows keep today's " (codec)" label until W4.
        let rows = AetherTrackRows.subtitles([AetherTrack(id: 2, name: "English", codec: "subrip", language: "eng")],
                                             activeID: nil)
        XCTAssertEqual(rows.map(\.label), ["Off", "eng \u{00B7} English (subrip)"])
    }

    // MARK: - Equality

    func testCodecIsPartOfRowEquality() {
        // Kept in the synthesized equality: a codec arriving late is already a label change today
        // (" (codec)" appended), so the walks' `!=` publishes are the same as before the field.
        let before = PlayerTrack(id: 2, label: MPVTrackRows.label(lang: "eng", title: "", codec: "", fallbackId: 2),
                                 isSelected: true, codec: "")
        let after = PlayerTrack(id: 2, label: MPVTrackRows.label(lang: "eng", title: "", codec: "ass", fallbackId: 2),
                                isSelected: true, codec: "ass")
        XCTAssertNotEqual(before.label, after.label)
        XCTAssertNotEqual(before, after)
        XCTAssertEqual(after, PlayerTrack(id: 2, label: "eng (ass)", isSelected: true, codec: "ass"))
    }

    func testThreeArgumentRowsHaveNoCodec() {
        XCTAssertEqual(PlayerTrack(id: 1, label: "eng (aac)", isSelected: false).codec, "")
    }
}
