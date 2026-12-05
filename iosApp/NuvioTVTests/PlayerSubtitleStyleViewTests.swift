import SharedCore
import XCTest
@testable import NuvioTV

/// Spec S5 3.1 and 7: the in-player Style view's pure decisions (`PlayerSubtitleStyleRules`): which
/// rows are enabled for each capability, the status line per engine and track kind, the mpv background
/// hint, the default focus and the Subtitle Style row's summary. The capability itself comes from the
/// shared `SubtitleStyleCapabilityRule` (Kotlin tests pin it); these tests pin what the view does with it.
@MainActor
final class PlayerSubtitleStyleViewTests: XCTestCase {

    private typealias Rules = PlayerSubtitleStyleRules

    private let players: [SubtitlePlayer] = [.mpv, .aether, .apple]
    private let kinds: [SubtitleTrackKind] = [.off, .text, .ass, .image, .unknown]

    private func capability(_ player: SubtitlePlayer, _ kind: SubtitleTrackKind,
                            assSize: Bool = false) -> SubtitleStyleCapability {
        SubtitleStyleCapabilityRule.shared.resolve(player: player, kind: kind, routedToMpv: false,
                                                  assSizeAvailable: assSize)
    }

    private func capability(size: Bool = false, background: Bool = false, textColor: Bool = false,
                            bold: Bool = false, outline: Bool = false, reset: Bool = false,
                            status: SubtitleStyleStatus = .showsNow) -> SubtitleStyleCapability {
        SubtitleStyleCapability(sizeEnabled: size, backgroundEnabled: background, textColorEnabled: textColor,
                                boldEnabled: bold, outlineEnabled: outline, resetEnabled: reset,
                                sizeEditsAssSize: false, status: status)
    }

    // MARK: - Rows enabled per capability

    /// Each row reads its own flag and no other: one flag on at a time enables exactly that row.
    func testEachRowReadsOnlyItsOwnFlag() {
        let single: [(Rules.Row, SubtitleStyleCapability)] = [
            (.size, capability(size: true)),
            (.background, capability(background: true)),
            (.textColor, capability(textColor: true)),
            (.bold, capability(bold: true)),
            (.outline, capability(outline: true)),
            (.reset, capability(reset: true)),
        ]
        XCTAssertEqual(single.count, Rules.Row.allCases.count)
        for (row, cap) in single {
            for other in Rules.Row.allCases {
                XCTAssertEqual(Rules.enabled(other, cap), other == row, "flag \(row), row \(other)")
            }
        }
        for row in Rules.Row.allCases {
            XCTAssertFalse(Rules.enabled(row, capability()), "all off: \(row)")
        }
    }

    /// Every player and kind (and the W5 flag both ways): the rows follow the shared capability.
    func testRowsFollowTheSharedCapabilityForEveryPlayerAndKind() {
        for player in players {
            for kind in kinds {
                for assSize in [false, true] {
                    let cap = capability(player, kind, assSize: assSize)
                    let expected: [Rules.Row: Bool] = [
                        .size: cap.sizeEnabled, .background: cap.backgroundEnabled,
                        .textColor: cap.textColorEnabled, .bold: cap.boldEnabled,
                        .outline: cap.outlineEnabled, .reset: cap.resetEnabled,
                    ]
                    for row in Rules.Row.allCases {
                        XCTAssertEqual(Rules.enabled(row, cap), expected[row], "\(player) \(kind) ass=\(assSize) \(row)")
                    }
                }
            }
        }
    }

    /// The cases the view's layout depends on: text on both engines enables everything; a picture
    /// track disables everything; mpv ASS without W5 disables everything, with W5 Size only.
    func testRowsEnabledOnTheCasesThatMatter() {
        for player in [SubtitlePlayer.mpv, .aether] {
            for kind in [SubtitleTrackKind.text, .unknown, .off] {
                for row in Rules.Row.allCases {
                    XCTAssertTrue(Rules.enabled(row, capability(player, kind)), "\(player) \(kind) \(row)")
                }
            }
            for row in Rules.Row.allCases {
                XCTAssertFalse(Rules.enabled(row, capability(player, .image)), "\(player) image \(row)")
            }
        }
        for row in Rules.Row.allCases {
            XCTAssertTrue(Rules.enabled(row, capability(.aether, .ass)), "Aether draws ASS as text: \(row)")
            XCTAssertFalse(Rules.enabled(row, capability(.mpv, .ass)), "mpv ASS keeps its look: \(row)")
            XCTAssertEqual(Rules.enabled(row, capability(.mpv, .ass, assSize: true)), row == .size, "mpv ASS + W5: \(row)")
        }
    }

    // MARK: - Controls (what the view's `.disabled` reads)

    /// Every focusable control the view draws: Back, the two steppers, one per swatch, the two
    /// toggles and Reset.
    private var allControls: [Rules.Focus] {
        [.back, .sizeMinus, .sizePlus, .backgroundMinus, .backgroundPlus]
            + SubtitleTextColorSwatch.all.indices.map { Rules.Focus.color($0) }
            + [.bold, .outline, .reset]
    }

    func testEveryControlBelongsToItsRow() {
        let expected: [Rules.Focus: Rules.Row?] = [
            .back: nil, .sizeMinus: .size, .sizePlus: .size, .backgroundMinus: .background,
            .backgroundPlus: .background, .bold: .bold, .outline: .outline, .reset: .reset,
        ]
        for control in allControls {
            if case .color = control {
                XCTAssertEqual(Rules.row(for: control), .textColor, "\(control)")
            } else {
                XCTAssertEqual(Rules.row(for: control), expected[control] ?? nil, "\(control)")
            }
        }
        // Every row has at least one control.
        for row in Rules.Row.allCases {
            XCTAssertTrue(allControls.contains { Rules.row(for: $0) == row }, "\(row) has no control")
        }
    }

    /// Exhaustive over every player, kind and the W5 flag: each control is enabled exactly when its
    /// row's capability flag is on; Back always.
    func testControlEnabledFollowsTheCapabilityForEveryControl() {
        for player in players {
            for kind in kinds {
                for assSize in [false, true] {
                    let cap = capability(player, kind, assSize: assSize)
                    for control in allControls {
                        let expected = Rules.row(for: control).map { Rules.enabled($0, cap) } ?? true
                        XCTAssertEqual(Rules.controlEnabled(control, cap), expected,
                                       "\(player) \(kind) ass=\(assSize) \(control)")
                    }
                }
            }
        }
    }

    /// A picture track: every control but Back is disabled, and the status line names the format.
    func testPictureTrackDisablesEveryControlButBack() {
        for player in [SubtitlePlayer.mpv, .aether] {
            let cap = capability(player, .image)
            for control in allControls {
                XCTAssertEqual(Rules.controlEnabled(control, cap), control == .back, "\(player) \(control)")
            }
            XCTAssertEqual(Rules.status(cap, codec: "hdmv_pgs_subtitle"), picture("PGS"))
            XCTAssertEqual(Rules.defaultFocus(cap), .back)
        }
    }

    // MARK: - Delayed default focus

    /// Exhaustive: the delayed default applies only while the view is open and the user has not moved.
    func testDelayedDefaultFocusAppliesOnlyBeforeTheUserMoves() {
        for open in [false, true] {
            for moved in [false, true] {
                XCTAssertEqual(Rules.delayedDefaultApplies(viewStillOpen: open, userMoved: moved), open && !moved,
                               "open=\(open) moved=\(moved)")
            }
        }
    }

    /// Exhaustive over every pair of controls (and nil): a move is a change from a landing to a
    /// different control. The engine's first landing (no landing yet), losing focus (nil) and staying
    /// on the landing are not moves. The sim case: the engine lands on Back, the default moves on.
    func testUserMoveIsAChangeFromTheLandingToAnotherControl() {
        let values: [Rules.Focus?] = [nil] + allControls.map { Optional($0) }
        for landing in values {
            for now in values {
                let expected = landing != nil && now != nil && now != landing
                XCTAssertEqual(Rules.isUserMove(landing: landing, now: now), expected,
                               "landing=\(String(describing: landing)) now=\(String(describing: now))")
            }
        }
        XCTAssertFalse(Rules.isUserMove(landing: .back, now: .back), "still on the engine's pick")
        XCTAssertTrue(Rules.isUserMove(landing: .sizePlus, now: .backgroundPlus), "Size to Background")
    }

    // MARK: - Status line per engine and kind

    private let showsNow = "Changes show now and are saved to this profile."
    private let nextLine = "Changes show on the next subtitle line and are saved to this profile."
    private let noSubtitle = "No subtitle is on. Changes apply when you pick one."
    private let assKeepsLook = "Styled subtitles (ASS) keep their own look. Style applies to plain text subtitles."
    private let assSizeOnly = "Styled subtitles (ASS) keep their own colours and outline. Size changes their scale on this Apple TV."

    private func picture(_ format: String) -> String {
        "This subtitle is a picture (\(format)), so style settings can't change it."
    }

    func testStatusLineOnMpv() {
        XCTAssertEqual(Rules.status(capability(.mpv, .text), codec: "subrip"), nextLine)
        XCTAssertEqual(Rules.status(capability(.mpv, .unknown), codec: ""), nextLine, "unknown counts as text")
        XCTAssertEqual(Rules.status(capability(.mpv, .off), codec: ""), noSubtitle)
        XCTAssertEqual(Rules.status(capability(.mpv, .ass), codec: "ass"), assKeepsLook)
        XCTAssertEqual(Rules.status(capability(.mpv, .ass, assSize: true), codec: "ass"), assSizeOnly)
        XCTAssertEqual(Rules.status(capability(.mpv, .image), codec: "hdmv_pgs_subtitle"), picture("PGS"))
    }

    func testStatusLineOnAether() {
        XCTAssertEqual(Rules.status(capability(.aether, .text), codec: "subrip"), showsNow)
        XCTAssertEqual(Rules.status(capability(.aether, .unknown), codec: ""), showsNow)
        XCTAssertEqual(Rules.status(capability(.aether, .ass), codec: "ass"), showsNow, "Aether draws ASS as plain text")
        XCTAssertEqual(Rules.status(capability(.aether, .off), codec: ""), noSubtitle)
        XCTAssertEqual(Rules.status(capability(.aether, .image), codec: "dvd_subtitle"), picture("VobSub"))
    }

    func testStatusLineOnTheApplePlayerIsAlwaysShowsNow() {
        for kind in kinds {
            XCTAssertEqual(Rules.status(capability(.apple, kind), codec: ""), showsNow, "\(kind)")
        }
    }

    /// Every status the shared rule can produce has its own line (no two share one).
    func testEveryStatusHasItsOwnLine() {
        let statuses: [SubtitleStyleStatus] = [.showsNow, .nextLine, .noSubtitle, .picture, .assSizeOnly, .assKeepsLook]
        let lines = statuses.map { Rules.status(capability(status: $0), codec: "dvb_subtitle") }
        XCTAssertEqual(Set(lines).count, statuses.count, "\(lines)")
    }

    /// The picture line names the format from the badge table, case and space ignored; a codec the
    /// table does not know is shown as given, upper-cased.
    func testPictureLineNamesTheFormat() {
        let cap = capability(status: .picture)
        XCTAssertEqual(Rules.status(cap, codec: "hdmv_pgs_subtitle"), picture("PGS"))
        XCTAssertEqual(Rules.status(cap, codec: "pgssub"), picture("PGS"))
        XCTAssertEqual(Rules.status(cap, codec: " DVD_SUBTITLE "), picture("VobSub"))
        XCTAssertEqual(Rules.status(cap, codec: "dvdsub"), picture("VobSub"))
        XCTAssertEqual(Rules.status(cap, codec: "dvb_subtitle"), picture("DVB"))
        XCTAssertEqual(Rules.status(cap, codec: "dvbsub"), picture("DVB"))
        XCTAssertEqual(Rules.status(cap, codec: "xsub"), picture("XSUB"))
    }

    // MARK: - Background hint (mpv only)

    /// Exhaustive: the hint shows only on mpv, with the background control enabled, the outline on
    /// and a visible background.
    func testBackgroundHintTruthTable() {
        let alphas: [(Int64, Bool)] = [(0x0000_0000, false), (0x0100_0000, true), (0x8C00_0000, true), (0xFF00_0000, true)]
        for player in players {
            for backgroundEnabled in [false, true] {
                for outline in [false, true] {
                    for (argb, visible) in alphas {
                        let cap = capability(background: backgroundEnabled)
                        let expected = player == .mpv && backgroundEnabled && outline && visible
                        XCTAssertEqual(
                            Rules.showsBackgroundHint(engine: player, capability: cap, outlineEnabled: outline,
                                                      backgroundARGB: argb),
                            expected, "\(player) bg=\(backgroundEnabled) outline=\(outline) argb=\(String(argb, radix: 16))")
                    }
                }
            }
        }
    }

    /// The hint reads the alpha byte only: a coloured but transparent background shows none.
    func testBackgroundHintIgnoresTheColourChannels() {
        let cap = capability(background: true)
        XCTAssertFalse(Rules.showsBackgroundHint(engine: .mpv, capability: cap, outlineEnabled: true,
                                                 backgroundARGB: 0x00FF_FFFF))
        XCTAssertTrue(Rules.showsBackgroundHint(engine: .mpv, capability: cap, outlineEnabled: true,
                                                backgroundARGB: 0x1A00_0000))
    }

    // MARK: - Default focus

    func testDefaultFocusIsSizePlusWhenSizeIsEnabledElseBack() {
        XCTAssertEqual(Rules.defaultFocus(capability(size: true)), .sizePlus)
        XCTAssertEqual(Rules.defaultFocus(capability(background: true, textColor: true, bold: true,
                                                     outline: true, reset: true)), .back)
        for player in players {
            for kind in kinds {
                for assSize in [false, true] {
                    let cap = capability(player, kind, assSize: assSize)
                    XCTAssertEqual(Rules.defaultFocus(cap), cap.sizeEnabled ? .sizePlus : .back, "\(player) \(kind) \(assSize)")
                }
            }
        }
        XCTAssertEqual(Rules.defaultFocus(capability(.mpv, .image)), .back, "a picture track: every control is disabled")
    }

    // MARK: - Summary

    func testSummaryOfTheDefaultStyle() {
        XCTAssertEqual(Rules.summary(SubtitleStyleState.companion.DEFAULT), "100% · White · Background Off")
    }

    private func style(text: Int64 = 0xFFFF_FFFF, background: Int64 = 0x0000_0000, sp: Int32 = 18) -> SubtitleStyleState {
        SubtitleStyleState(textColor: text, backgroundColor: background, outlineColor: 0xFF00_0000,
                           outlineEnabled: true, outlineWidth: 2, bold: false, fontSizeSp: sp,
                           bottomOffset: 20, stripSdh: false, useForcedSubtitles: false,
                           showOnlyPreferredLanguages: false)
    }

    func testSummaryFollowsSizeColourAndBackground() {
        XCTAssertEqual(Rules.summary(style(text: 0xFFFF_FF00, background: 0x8C00_0000, sp: 24)),
                       "133% · Yellow · Background 55%")
        XCTAssertEqual(Rules.summary(style(text: 0xFF00_FFFF, sp: 14)), "78% · Cyan · Background Off")
        XCTAssertEqual(Rules.summary(style(text: 0xFF00_FF00, background: 0xFF00_0000, sp: 40)),
                       "222% · Green · Background 100%")
    }

    /// A stored colour that none of the swatches is leaves the colour part out.
    func testSummaryLeavesOutAColourNoSwatchIs() {
        XCTAssertEqual(Rules.summary(style(text: 0xFFFF_00FF)), "100% · Background Off")
    }

    func testOnOff() {
        XCTAssertEqual(Rules.onOff(true), "On")
        XCTAssertEqual(Rules.onOff(false), "Off")
    }

    // MARK: - Swatches

    func testSwatchesMatchOnTheLow32Bits() {
        XCTAssertEqual(SubtitleTextColorSwatch.all.map(\.name), ["White", "Yellow", "Cyan", "Green"])
        for swatch in SubtitleTextColorSwatch.all {
            XCTAssertTrue(swatch.matches(swatch.argb))
            // The same colour as a signed 32-bit value widened to Int64 (how a stored Int can arrive).
            let signed = Int64(Int32(bitPattern: UInt32(truncatingIfNeeded: swatch.argb)))
            XCTAssertTrue(swatch.matches(signed), "\(swatch.name)")
            XCTAssertEqual(SubtitleTextColorSwatch.matching(signed), swatch)
        }
        XCTAssertNil(SubtitleTextColorSwatch.matching(0xFFFF_00FF))
    }
}
