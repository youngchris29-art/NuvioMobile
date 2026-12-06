import XCTest
import NuvioAether
import SharedCore
@testable import NuvioTV

/// Spec S5 3.3 and 7 (wave W3 rows; the W5 retry rows are not built yet): the selected subtitle kind
/// from a published track snapshot. Every fixture selects a row whose codec would give a DIFFERENT kind
/// from the expected one if the rule under test were skipped, so no case passes by falling through.
final class MPVSubtitleKindTests: XCTestCase {

    private func off(_ selected: Bool) -> PlayerTrack {
        PlayerTrack(id: -1, label: "Off", isSelected: selected)
    }

    private func row(_ id: Int, _ codec: String, selected: Bool = false) -> PlayerTrack {
        PlayerTrack(id: id, label: "eng (\(codec))", isSelected: selected, codec: codec)
    }

    // MARK: - From the snapshot's own selection flags

    func testNoSnapshotYetIsUnknown() {
        XCTAssertEqual(MPVSubtitleKind.selected(in: []), .unknown)
    }

    func testOffRowSelectedIsOff() {
        XCTAssertEqual(MPVSubtitleKind.selected(in: [off(true), row(2, "ass"), row(3, "hdmv_pgs_subtitle")]), .off)
    }

    func testOffRowWinsOverAFlaggedSecondaryTrack() {
        // mpv flags a secondary subtitle `selected` too; with `sid` = no the primary is Off.
        XCTAssertEqual(MPVSubtitleKind.selected(in: [off(true), row(2, "ass", selected: true)]), .off)
    }

    func testNoRowSelectedIsOff() {
        XCTAssertEqual(MPVSubtitleKind.selected(in: [off(false), row(2, "ass"), row(3, "subrip")]), .off)
    }

    func testRowsWithoutAnOffRowAndNoneSelectedIsOff() {
        XCTAssertEqual(MPVSubtitleKind.selected(in: [row(2, "ass")]), .off)
    }

    func testEmptyCodecOnTheSelectedRowIsUnknown() {
        XCTAssertEqual(MPVSubtitleKind.selected(in: [off(false), row(2, "ass"), row(3, "", selected: true)]), .unknown)
    }

    func testAssAndSsaAreAss() {
        for codec in ["ass", "ssa", "ASS"] {
            XCTAssertEqual(MPVSubtitleKind.selected(in: [off(false), row(2, "subrip"), row(3, codec, selected: true)]),
                           .ass, codec)
        }
    }

    func testPictureCodecsAreImage() {
        for codec in ["hdmv_pgs_subtitle", "pgssub", "dvd_subtitle", "dvdsub", "dvb_subtitle", "dvbsub", "xsub", "dvb_teletext"] {
            XCTAssertEqual(MPVSubtitleKind.selected(in: [off(false), row(2, "ass"), row(3, codec, selected: true)]),
                           .image, codec)
        }
    }

    func testOtherCodecsAreText() {
        for codec in ["subrip", "webvtt", "mov_text", "srt"] {
            XCTAssertEqual(MPVSubtitleKind.selected(in: [off(false), row(2, "ass"), row(3, codec, selected: true)]),
                           .text, codec)
        }
    }

    func testTheSelectedRowDecidesNotTheFirstRow() {
        let tracks = [off(false), row(2, "ass"), row(3, "hdmv_pgs_subtitle", selected: true), row(4, "subrip")]
        XCTAssertEqual(MPVSubtitleKind.selected(in: tracks), .image)
    }

    func testAetherRowsGiveTheSameKinds() {
        // Aether's rows have the mpv shape and carry the engine's codec (spec S5 W3).
        let tracks = AetherTrackRows.subtitles([AetherTrackFixture.track(2, codec: "subrip"),
                                                AetherTrackFixture.track(3, codec: "ass"),
                                                AetherTrackFixture.track(4, codec: "hdmv_pgs_subtitle")],
                                               activeID: 3)
        XCTAssertEqual(MPVSubtitleKind.selected(in: tracks), .ass)
        let off = AetherTrackRows.subtitles([AetherTrackFixture.track(3, codec: "ass")], activeID: nil)
        XCTAssertEqual(MPVSubtitleKind.selected(in: off), .off)
        let image = AetherTrackRows.subtitles([AetherTrackFixture.track(4, codec: " hdmv_pgs_subtitle ")], activeID: 4)
        XCTAssertEqual(MPVSubtitleKind.selected(in: image), .image)
    }

    // MARK: - From an engine-reported selected id

    func testSelectedIdNilOrOffIsOff() {
        let tracks = [off(false), row(2, "ass", selected: true)]
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: nil, in: tracks), .off)
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: -1, in: tracks), .off)
    }

    func testSelectedIdMissingFromTheSnapshotIsUnknown() {
        // The walk has not published the new track yet; the snapshot's own flag must not decide.
        let tracks = [off(false), row(2, "ass", selected: true)]
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: 7, in: tracks), .unknown)
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: 7, in: []), .unknown)
    }

    func testSelectedIdReadsThatRowsCodec() {
        // The id decides even where the snapshot's flags still point at another row.
        let tracks = [off(true), row(2, "ass"), row(3, "hdmv_pgs_subtitle"), row(4, "subrip"), row(5, "")]
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: 2, in: tracks), .ass)
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: 3, in: tracks), .image)
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: 4, in: tracks), .text)
        XCTAssertEqual(MPVSubtitleKind.kind(selectedID: 5, in: tracks), .unknown)
    }

    // MARK: - Unknown is applied as text

    func testUnknownIsTreatedAsTextByTheCapabilityRule() {
        for player in [SubtitlePlayer.mpv, .aether] {
            XCTAssertEqual(
                SubtitleStyleCapabilityRule.shared.resolve(player: player, kind: .unknown, routedToMpv: false,
                                                           assSizeAvailable: false),
                SubtitleStyleCapabilityRule.shared.resolve(player: player, kind: .text, routedToMpv: false,
                                                           assSizeAvailable: false),
                "\(player)")
        }
    }

    func testUnknownGivesTheTextPropertySet() {
        let style = MPVSubtitleStyleProps.Input(textARGB: 0xFFFF_FF00, backgroundARGB: 0x8000_0000,
                                                outlineARGB: 0xFF00_0000, outlineEnabled: false, outlineWidth: 3,
                                                bold: true, fontSizeSp: 24, bottomOffset: 120, stripSdh: true)
        XCTAssertEqual(MPVSubtitleStyleProps.resolve(style, kind: .unknown),
                       MPVSubtitleStyleProps.resolve(style, kind: .text))
    }
}

/// `AetherTrack` rows for the track tests.
enum AetherTrackFixture {
    static func track(_ id: Int, codec: String, name: String = "Track", language: String? = "eng") -> AetherTrack {
        AetherTrack(id: id, name: name, codec: codec, language: language)
    }
}
