import XCTest
import SharedCore
@testable import NuvioTV

/// Spec S5 3.1 and 7: which sub-view Menu backs out of (`OverlaySubviewRule`), the Menu action it
/// feeds (`MenuPrecedence`), and the two values derived from it (the chrome fade and the Aether sample
/// flag). A stored sub-view counts only while its owner overlay is open.
@MainActor
final class OverlaySubviewRuleTests: XCTestCase {

    private func effective(popover: PillKind? = nil, infoPill: PlayerInfoPill? = nil, actor: Bool = false,
                           sub: SubtitlesSubviewKind? = nil) -> OverlaySubviewRule.Effective? {
        OverlaySubviewRule.effective(openPopover: popover, openInfoPill: infoPill, actorViewOpen: actor,
                                     subtitlesSubview: sub)
    }

    /// Menu with an overlay open exactly when one of `popover`/`infoPill` is set, as the controller asks.
    private func menu(panel: Bool = false, popover: PillKind? = nil, infoPill: PlayerInfoPill? = nil,
                      actor: Bool = false, sub: SubtitlesSubviewKind? = nil, mode: Bool = false,
                      upNext: Bool = false, pill: Bool = false, focusedInfoPill: Bool = false,
                      bar: Bool = true) -> MenuPrecedence.Action {
        MenuPrecedence.resolve(panelOpen: panel,
                               subview: effective(popover: popover, infoPill: infoPill, actor: actor, sub: sub),
                               overlayOpen: popover != nil || infoPill != nil, modeActive: mode,
                               upNextShowing: upNext, pillFocused: pill, infoPillFocused: focusedInfoPill,
                               barUp: bar)
    }

    // MARK: - Effective sub-view

    func testStyleIsEffectiveOnlyWithTheSubtitlesPopoverOpen() {
        XCTAssertEqual(effective(popover: .subtitles, sub: .style), .style)
        for other in PillKind.allCases where other != .subtitles {
            XCTAssertNil(effective(popover: other, sub: .style), "\(other)")
        }
        XCTAssertNil(effective(sub: .style), "no overlay open")
        for pill in PlayerInfoPill.allCases {
            XCTAssertNil(effective(infoPill: pill, sub: .style), "shelf \(pill)")
        }
    }

    func testSyncLineIsEffectiveOnlyWithTheSubtitlesPopoverOpen() {
        XCTAssertEqual(effective(popover: .subtitles, sub: .syncLine), .syncLine)
        XCTAssertNil(effective(popover: .audio, sub: .syncLine))
        XCTAssertNil(effective(sub: .syncLine))
    }

    func testSubtitlesPopoverWithoutASubviewHasNone() {
        XCTAssertNil(effective(popover: .subtitles))
    }

    func testActorViewIsEffectiveOnlyWithTheCastShelfOpen() {
        XCTAssertEqual(effective(infoPill: .cast, actor: true), .actor)
        XCTAssertNil(effective(infoPill: .cast, actor: false))
        for pill in PlayerInfoPill.allCases where pill != .cast {
            XCTAssertNil(effective(infoPill: pill, actor: true), "shelf \(pill)")
        }
        XCTAssertNil(effective(popover: .subtitles, actor: true), "a popover is not the Cast shelf")
        XCTAssertNil(effective(actor: true), "no overlay open")
    }

    func testTodaysCastRuleIsUnchangedWithNoSubtitlesSubview() {
        // The controller passes `subtitlesSubview: nil` in W3 part A: the result is exactly the old
        // `openInfoPill == .cast && actorView != nil`, for every overlay combination.
        let popovers: [PillKind?] = [nil] + PillKind.allCases.map { $0 }
        let pills: [PlayerInfoPill?] = [nil] + PlayerInfoPill.allCases.map { $0 }
        for popover in popovers {
            for pill in pills {
                for actor in [false, true] {
                    let old = pill == .cast && actor
                    XCTAssertEqual(effective(popover: popover, infoPill: pill, actor: actor) != nil, old,
                                   "\(String(describing: popover)) \(String(describing: pill)) \(actor)")
                }
            }
        }
    }

    // MARK: - Menu

    func testStyleWithSubtitlesOpenBacksOutOneLevel() {
        XCTAssertEqual(menu(popover: .subtitles, sub: .style, upNext: true, pill: true), .subviewBack)
    }

    func testStyleWithAnotherPopoverOpenClosesThatPopover() {
        XCTAssertEqual(menu(popover: .audio, sub: .style), .closeOverlay)
        XCTAssertEqual(menu(infoPill: .info, sub: .style), .closeOverlay)
    }

    func testStaleStyleWithNoOverlayOpenNeverTakesMenu() {
        XCTAssertEqual(menu(sub: .style, focusedInfoPill: true), .unfocusInfoPill)
        XCTAssertEqual(menu(sub: .style), .hideBar)
        XCTAssertEqual(menu(sub: .style, bar: false), .exit)
    }

    func testSyncLineBacksOutOneLevel() {
        XCTAssertEqual(menu(popover: .subtitles, sub: .syncLine), .subviewBack)
    }

    func testCastActorBacksOutOneLevel() {
        XCTAssertEqual(menu(infoPill: .cast, actor: true, focusedInfoPill: true), .subviewBack)
        XCTAssertEqual(menu(infoPill: .cast, actor: false, focusedInfoPill: true), .closeOverlay)
    }

    func testPresentedPanelBeatsEverySubview() {
        XCTAssertEqual(menu(panel: true, popover: .subtitles, sub: .style, mode: true, upNext: true, pill: true), .panel)
        XCTAssertEqual(menu(panel: true, popover: .subtitles, sub: .syncLine), .panel)
        XCTAssertEqual(menu(panel: true, infoPill: .cast, actor: true), .panel)
    }

    func testOneLevelPerPressFromTheStyleView() {
        // Style view → track list → popover closed (its disc keeps the focus) → bar hidden → exit.
        XCTAssertEqual(menu(popover: .subtitles, sub: .style, pill: true), .subviewBack)
        XCTAssertEqual(menu(popover: .subtitles, pill: true), .closeOverlay)
        XCTAssertEqual(menu(pill: true), .hidePill)
        XCTAssertEqual(menu(bar: false), .exit)
    }

    func testSubviewBackSwallowsItsRelease() {
        XCTAssertTrue(MenuPrecedence.swallowsRelease(.subviewBack))
    }

    // MARK: - Derived values

    func testChromeFadesOnlyWhileStyleIsEffective() {
        XCTAssertTrue(OverlaySubviewRule.chromeFaded(effective(popover: .subtitles, sub: .style)))
        XCTAssertFalse(OverlaySubviewRule.chromeFaded(effective(popover: .subtitles, sub: .syncLine)))
        XCTAssertFalse(OverlaySubviewRule.chromeFaded(effective(infoPill: .cast, actor: true)))
        XCTAssertFalse(OverlaySubviewRule.chromeFaded(effective(popover: .audio, sub: .style)), "popover switch")
        XCTAssertFalse(OverlaySubviewRule.chromeFaded(effective(sub: .style)), "closed")
        XCTAssertFalse(OverlaySubviewRule.chromeFaded(nil))
    }

    /// Decision AK (G2): the popover is 24 pt shorter exactly while the chrome (and the disc row) is
    /// faded, from the same derived value; every effective sub-view and nil.
    func testPopoverTrimFollowsTheChromeFade() {
        let all: [OverlaySubviewRule.Effective?] = [.style, .syncLine, .actor, nil]
        for e in all {
            XCTAssertEqual(OverlaySubviewRule.popoverBottomTrim(e), OverlaySubviewRule.chromeFaded(e) ? 24 : 0, "\(String(describing: e))")
        }
        XCTAssertEqual(OverlaySubviewRule.popoverBottomTrim(effective(popover: .subtitles, sub: .style)), 24)
        XCTAssertEqual(OverlaySubviewRule.popoverBottomTrim(effective(popover: .subtitles, sub: .syncLine)), 0, "Sync Line keeps the full popover")
        XCTAssertEqual(OverlaySubviewRule.popoverBottomTrim(effective(popover: .audio, sub: .style)), 0, "another popover")
    }

    /// The trimmed popover keeps its top, x and width; only the bottom moves up (Subtitles disc, 1080p).
    func testTrimmedPopoverKeepsItsTop() {
        let layout = TransportBarLayout(canvas: CGSize(width: 1920, height: 1080), pillCount: 6)
        let size = CGSize(width: 1180, height: 560)
        for index in 0..<6 {
            let full = layout.popoverFrame(discIndex: index, size: size)
            let trimmed = layout.popoverFrame(discIndex: index, size: size, bottomTrim: 24)
            XCTAssertEqual(trimmed.minY, full.minY)
            XCTAssertEqual(trimmed.minX, full.minX)
            XCTAssertEqual(trimmed.width, full.width)
            XCTAssertEqual(trimmed.maxY, full.maxY - 24)
            XCTAssertEqual(layout.popoverFrame(discIndex: index, size: size, bottomTrim: 0), full)
            XCTAssertEqual(layout.popoverFrame(discIndex: index, size: size, bottomTrim: -5), full, "a negative trim is none")
        }
    }

    func testAetherSampleFlagFollowsStyleAndIsFalseForAPictureTrack() {
        let style = effective(popover: .subtitles, sub: .style)
        for kind in [SubtitleTrackKind.off, .text, .ass, .unknown] {
            XCTAssertTrue(AetherSampleLineRule.requested(effective: style, selectedKind: kind), "\(kind)")
        }
        XCTAssertFalse(AetherSampleLineRule.requested(effective: style, selectedKind: .image))
        for other in [effective(popover: .subtitles, sub: .syncLine), effective(infoPill: .cast, actor: true),
                      effective(popover: .audio, sub: .style), nil] {
            XCTAssertFalse(AetherSampleLineRule.requested(effective: other, selectedKind: .text),
                           String(describing: other))
        }
    }
}
