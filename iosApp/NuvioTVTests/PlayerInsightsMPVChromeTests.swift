import SharedCore
import XCTest
@testable import NuvioTV

/// Insights (2026-11-01): the mpv route's Rivulet / AVKit layout — the text pill row, its
/// popovers and shelves, and the remote rules that drive them.
@MainActor
final class PlayerInsightsMPVChromeTests: XCTestCase {
    private let canvas = CGSize(width: 1920, height: 1080)
    private func layout(_ pills: Int = 6) -> TransportBarLayout { TransportBarLayout(canvas: canvas, pillCount: pills) }

    private func model() -> PlayerTopPanelModel {
        let context = PlaybackContext(
            url: URL(string: "https://cdn.example.com/a.mkv")!, title: "Film", contentType: "movie",
            parentMetaId: "tt1", videoId: "tt1", season: nil, episode: nil, poster: nil,
            background: nil, providerName: nil, providerAddonId: nil,
            streamTitle: nil, streamSubtitle: nil, externalSubtitles: [], owner: nil)
        return PlayerTopPanelModel(info: PlayerPanelInfo(header: NativeInfoHeader(context: context)))
    }

    private let person = PlayerPanelPerson(id: 1, name: "Actor", role: "Hero", photo: nil, isCrew: false)

    // MARK: - Pill row: move / clamp

    func testInfoPillMoveStepsAndClamps() {
        let all = PlayerInfoPill.allCases
        XCTAssertEqual(PlayerInfoPill.move(from: .info, by: 1, in: all), .cast)
        XCTAssertEqual(PlayerInfoPill.move(from: .cast, by: -1, in: all), .info)
        XCTAssertEqual(PlayerInfoPill.move(from: .info, by: -1, in: all), .info)        // no wrap left
        XCTAssertEqual(PlayerInfoPill.move(from: .upNext, by: 1, in: all), .upNext)     // no wrap right
        XCTAssertEqual(PlayerInfoPill.move(from: .info, by: 9, in: all), .upNext)
    }

    func testInfoPillMoveOffRowLandsOnFirstAndEmptyRowIsNil() {
        XCTAssertEqual(PlayerInfoPill.move(from: .cast, by: 1, in: [.info, .chapters]), .info)
        XCTAssertNil(PlayerInfoPill.move(from: .info, by: 1, in: []))
    }

    func testReconcileKeepsFocusOnARemainingPill() {
        let r = PlayerInfoPill.reconcile(focused: .chapters, open: .chapters,
                                         old: [.info, .chapters], new: [.info, .cast, .chapters])
        XCTAssertEqual(r.focused, .chapters)
        XCTAssertEqual(r.open, .chapters)
    }

    func testReconcileMovesFocusFromAGonePillAndClosesItsShelf() {
        // Up Next went away (the next episode cleared) while its shelf was open.
        let r = PlayerInfoPill.reconcile(focused: .upNext, open: .upNext,
                                         old: [.info, .chapters, .upNext], new: [.info, .chapters])
        XCTAssertEqual(r.focused, .chapters)        // the old place, clamped
        XCTAssertNil(r.open)
        let empty = PlayerInfoPill.reconcile(focused: .cast, open: nil, old: [.info, .cast], new: [])
        XCTAssertNil(empty.focused)
    }

    // MARK: - Visible pill set

    func testVisiblePillsInfoOnlyByDefault() {
        let m = model()
        m.castEnabled = true
        XCTAssertEqual(PlayerInfoPill.visible(for: m), [.info])
    }

    func testVisiblePillsAllInDisplayOrder() {
        let m = model()
        m.castEnabled = true
        m.people = [person]
        m.chapters = [PlayerPanelChapter(id: 0, title: "One", sec: 0, isCurrent: true)]
        m.upNext = PlayerPanelUpNext(title: "Next", subtitle: "S1 · E2", still: nil)
        XCTAssertEqual(PlayerInfoPill.visible(for: m), [.info, .cast, .chapters, .upNext])
    }

    func testCastHiddenWhenSettingOffOrNobodyKnown() {
        let m = model()
        m.castEnabled = false
        m.people = [person]
        XCTAssertEqual(PlayerInfoPill.visible(for: m), [.info])
        m.castEnabled = true
        m.people = []
        XCTAssertEqual(PlayerInfoPill.visible(for: m), [.info])
    }

    func testUpNextCardFromEpisode() {
        let ep = MetaVideo(id: "tt1:1:2", title: "Second", released: nil, available: true,
                           thumbnail: "https://img.example/still.jpg", seasonPoster: nil,
                           season: KotlinInt(int: 1), episode: KotlinInt(int: 2), overview: nil,
                           runtime: nil, rating: nil, streams: [])
        let card = MPVPlayerPanelAdapter.upNextCard(ep)
        XCTAssertEqual(card, PlayerPanelUpNext(title: "Second", subtitle: "S1 · E2",
                                               still: URL(string: "https://img.example/still.jpg")))
    }

    // MARK: - Transport model

    func testOverlayOpenIsPopoverOrShelf() {
        let t = TransportBarModel()
        XCTAssertFalse(t.overlayOpen)
        t.openPopover = .subtitles
        XCTAssertTrue(t.overlayOpen)
        t.openPopover = nil
        t.openInfoPill = .info
        XCTAssertTrue(t.overlayOpen)
    }

    func testOnlyToolDiscsWithListsOpenPopovers() {
        XCTAssertNil(PillKind.aspect.popoverSize)       // cycles in place
        XCTAssertNil(PillKind.more.popoverSize)         // opens the Info shelf
        for kind in [PillKind.subtitles, .audio, .speed, .sources, .episodes] {
            XCTAssertNotNil(kind.popoverSize, "\(kind)")
        }
    }

    // MARK: - Layout

    func testInfoPillRowSitsUnderTheTimesRow() {
        let l = layout()
        XCTAssertEqual(l.infoPillRowFrame, CGRect(x: 86, y: 991, width: 1748, height: 46))
        XCTAssertEqual(l.infoPillRowFrame.minY, l.timesRowFrame.maxY + TransportBarLayout.infoPillGap)
        XCTAssertEqual(canvas.height - l.infoPillRowFrame.maxY, 43)    // the old times-row margin
    }

    func testDiscFramesFollowTheRow() {
        let l = layout(6)
        XCTAssertEqual(l.discFrame(index: 0), CGRect(x: 1337, y: 807.5, width: 62, height: 62))
        XCTAssertEqual(l.discFrame(index: 5).maxX, 1834)
    }

    func testPopoverAnchorsAboveItsDiscAndClamps() {
        let l = layout(6)
        let first = l.popoverFrame(discIndex: 0, size: CGSize(width: 820, height: 560))
        XCTAssertEqual(first, CGRect(x: 958, y: 223.5, width: 820, height: 560))
        XCTAssertEqual(first.maxY, l.pillRowFrame.minY - TransportBarLayout.popoverGap)
        // The last disc's popover is held inside the track's right end.
        XCTAssertEqual(l.popoverFrame(discIndex: 5, size: CGSize(width: 820, height: 560)).maxX, 1834)
        // Height capped.
        XCTAssertEqual(l.popoverFrame(discIndex: 0, size: CGSize(width: 820, height: 900)).height, 600)
    }

    func testShelfSpansTheTrackAboveTheLockup() {
        let l = layout()
        XCTAssertEqual(l.shelfFrame, CGRect(x: 86, y: 368, width: 1748, height: 420))
        XCTAssertEqual(l.shelfFrame.maxY, l.lockupFrame.minY - TransportBarLayout.shelfGap)
    }

    func testHideBlockedWhileOverlayOpen() {
        // The controller passes `holdsBar(...)` as `pillFocused`.
        XCTAssertFalse(TransportHideRule.mayHide(pillFocused: true, chromeCompact: false))
    }

    func testAFocusedTextPillHoldsTheBar() {
        // Device pass 2026-11-01: the bar hid under a focused text pill after 4–5 s, paused too.
        XCTAssertTrue(TransportHideRule.holdsBar(discFocused: false, infoPillFocused: true, overlayOpen: false))
        XCTAssertTrue(TransportHideRule.holdsBar(discFocused: true, infoPillFocused: false, overlayOpen: false))
        XCTAssertTrue(TransportHideRule.holdsBar(discFocused: false, infoPillFocused: false, overlayOpen: true))
        XCTAssertFalse(TransportHideRule.holdsBar(discFocused: false, infoPillFocused: false, overlayOpen: false))
    }

    // MARK: - Info content fits its host's height

    func testInfoRowsShowOnlyTheWholeRowsThatFit() {
        let cells: [CGFloat] = Array(repeating: 40, count: 9)   // 5 rows of 2
        // 3 rows = 40 + 8 + 40 + 8 + 40 = 136
        XCTAssertEqual(PlayerInfoFitGridLayout.fittingRows(cellHeights: cells, columns: 2, spacing: 8, maxHeight: 140),
                       [40, 40, 40])
        XCTAssertEqual(PlayerInfoFitGridLayout.fittingRows(cellHeights: cells, columns: 2, spacing: 8, maxHeight: 39),
                       [])
        XCTAssertEqual(PlayerInfoFitGridLayout.fittingRows(cellHeights: cells, columns: 2, spacing: 8, maxHeight: nil).count,
                       5)
    }

    func testInfoRowHeightIsItsTallestCell() {
        XCTAssertEqual(PlayerInfoFitGridLayout.fittingRows(cellHeights: [30, 50, 20], columns: 2, spacing: 0,
                                                           maxHeight: nil), [50, 20])
    }

    func testSubtitlesAndAudioPopoversFitTheirRows() {
        // Device pass 2026-11-01: the Subtitles rows ran past an 820 pt popover.
        XCTAssertEqual(PillKind.subtitles.popoverSize?.width, 1180)
        XCTAssertEqual(PillKind.audio.popoverSize?.width, 1180)
        XCTAssertLessThanOrEqual(layout().popoverFrame(discIndex: 0, size: PillKind.subtitles.popoverSize!).maxX,
                                 layout().trackMaxX)
    }

    // MARK: - MenuPrecedence, the new levels

    private func menu(panel: Bool = false, actor: Bool = false, overlay: Bool = false, mode: Bool = false,
                      upNext: Bool = false, pill: Bool = false, infoPill: Bool = false,
                      bar: Bool = false) -> MenuPrecedence.Action {
        MenuPrecedence.resolve(panelOpen: panel, subview: actor ? .actor : nil, overlayOpen: overlay, modeActive: mode,
                               upNextShowing: upNext, pillFocused: pill, infoPillFocused: infoPill, barUp: bar)
    }

    func testPresentedControllerStillWinsOverEverything() {
        XCTAssertEqual(menu(panel: true, actor: true, overlay: true, mode: true, upNext: true, pill: true,
                            infoPill: true, bar: true), .panel)
    }

    func testActorViewBacksOutFirstInsideTheShelf() {
        XCTAssertEqual(menu(actor: true, overlay: true, upNext: true, infoPill: true, bar: true), .subviewBack)
    }

    func testActorViewWithoutAnOpenShelfIsIgnored() {
        // A stale actor view never takes Menu once its shelf is closed.
        XCTAssertEqual(menu(actor: true, infoPill: true, bar: true), .unfocusInfoPill)
    }

    func testOverlayClosesBeforeUpNextChipAndPills() {
        XCTAssertEqual(menu(overlay: true, upNext: true, pill: true, infoPill: true, bar: true), .closeOverlay)
        XCTAssertEqual(menu(overlay: true, mode: true, bar: true), .closeOverlay)
    }

    func testUpNextChipBeatsTheTextPillRow() {
        XCTAssertEqual(menu(upNext: true, infoPill: true, bar: true), .dismissUpNext)
    }

    func testTextPillLetsGoOfTheFocusAndTheBarStays() {
        // Device pass 2026-11-01: Menu on a focused text pill used to hide the bar too.
        XCTAssertEqual(menu(infoPill: true, bar: true), .unfocusInfoPill)
    }

    func testFocusedDiscStillHidesTheBar() {
        // Base behaviour for the disc row is unchanged.
        XCTAssertEqual(menu(pill: true, bar: true), .hidePill)
        XCTAssertEqual(menu(pill: true, infoPill: true, bar: true), .hidePill)
    }

    func testOneLevelPerPressSequence() {
        // actor view → shelf → pill row unfocused (bar stays) → bar hidden → exit
        XCTAssertEqual(menu(actor: true, overlay: true, infoPill: true, bar: true), .subviewBack)
        XCTAssertEqual(menu(overlay: true, infoPill: true, bar: true), .closeOverlay)
        XCTAssertEqual(menu(infoPill: true, bar: true), .unfocusInfoPill)
        XCTAssertEqual(menu(bar: true), .hideBar)
        XCTAssertEqual(menu(), .exit)
    }

    func testPopoverSequenceFromADisc() {
        // popover → disc focused (hides the bar with it, base behaviour) → exit
        XCTAssertEqual(menu(overlay: true, pill: true, bar: true), .closeOverlay)
        XCTAssertEqual(menu(pill: true, bar: true), .hidePill)
        XCTAssertEqual(menu(), .exit)
    }

    func testOldCasesUnchangedThroughTheNewSignature() {
        XCTAssertEqual(menu(mode: true, upNext: true, pill: true, bar: true), .cancelMode)
        XCTAssertEqual(menu(upNext: true, pill: true, bar: true), .dismissUpNext)
        XCTAssertEqual(menu(pill: true, bar: true), .hidePill)
        XCTAssertEqual(menu(bar: true), .hideBar)
        XCTAssertEqual(menu(), .exit)
    }

    func testNewLevelsSwallowTheirRelease() {
        XCTAssertTrue(MenuPrecedence.swallowsRelease(.subviewBack))
        XCTAssertTrue(MenuPrecedence.swallowsRelease(.closeOverlay))
        XCTAssertTrue(MenuPrecedence.swallowsRelease(.unfocusInfoPill))
    }

    // MARK: - Down-press decision table (`DownPressRule.route`, the one decision; R7 Codex r2)

    private typealias Route = DownPressRule.Route
    private typealias Input = DownPressRule.Input

    func testDownWithNothingElseFocusesTheTextPills() {
        XCTAssertEqual(DownPressRule.route(Input()), .focusInfoPills)
    }

    func testDownFromADiscGoesBackToTheTrackBeforeEitherChip() {
        XCTAssertEqual(DownPressRule.route(Input(discFocused: true, upNextOffered: true, skipChip: true)), .discToTrack)
    }

    func testDownOnTheTextPillsStaysThere() {
        XCTAssertEqual(DownPressRule.route(Input(infoPillFocused: true, upNextOffered: true, skipChip: true)),
                       .stayOnInfoPills)
    }

    func testDownWithAnOverlayOpenGoesToTheOverlay() {
        XCTAssertEqual(DownPressRule.route(Input(overlayOpen: true, discFocused: true, upNextOffered: true)), .overlay)
    }

    func testUpNextThenSkipKeepTheirPrecedence() {
        XCTAssertEqual(DownPressRule.route(Input(upNextOffered: true, skipChip: true)), .upNext)
        XCTAssertEqual(DownPressRule.route(Input(upNextOffered: false, skipChip: true)), .skip)
    }

    func testAScrubOrAScanTakesDownFirstAndAStepDoesNot() {
        XCTAssertEqual(DownPressRule.route(Input(mode: .scrubbing(targetSec: 9), chipRevealed: true, skipChip: true)),
                       .endGesture)
        XCTAssertEqual(DownPressRule.route(Input(mode: .scanning(rate: 2), upNextOffered: true)), .endGesture)
        XCTAssertEqual(DownPressRule.route(Input(mode: .stepping(direction: 1, accumulatedSec: 10, ticks: 1),
                                                 skipChip: true)), .skip)
    }

    func testARevealOnlyBringsTheHiddenSkipChipBack() {
        XCTAssertEqual(DownPressRule.route(Input(chipRevealed: true, skipChip: true)), .revealChip)
        XCTAssertEqual(DownPressRule.route(Input(chipRevealed: true, discFocused: true)), .revealChip)
    }

    /// Codex r2: in a long outro the skip chip auto-hides behind a drawn up-next chip; the first
    /// Down must play the next episode, not reveal the undrawn skip chip.
    func testADrawnUpNextChipOutranksRevealingTheHiddenSkipChip() {
        XCTAssertEqual(DownPressRule.route(Input(chipRevealed: true, upNextOffered: true, skipChip: true)), .upNext)
        XCTAssertEqual(DownPressRule.route(Input(chipRevealed: true, discFocused: true, upNextOffered: true)),
                       .discToTrack)
    }

    // MARK: - R7: the new route against beta.30's Down handler (Christian 12-21 21:59: keep going)

    /// What one Down press does, as the player performs it.
    private enum DownOutcome: Equatable {
        case overlay, cancelScrubToPills, endScan, revealOnly, discToTrack, stayOnPills, playedUpNext, skip, focusPills
    }

    /// beta.30 (`89fb59a986`, `PlayerTransportInput.pressesBegan`, `.downArrow`), transcribed: the
    /// reveal consumed the press before anything but a scrub or a scan, and `playUpNext` ran after
    /// the disc and text-pill checks. `plays`: what `upNextPlayNow` returned.
    private func beta30Down(_ i: Input, plays: Bool) -> DownOutcome {
        if i.overlayOpen { return .overlay }
        switch i.mode {
        case .scrubbing: return .cancelScrubToPills
        case .scanning: return .endScan
        case .idle, .stepping: break
        }
        if i.chipRevealed { return .revealOnly }
        if i.discFocused { return .discToTrack }
        if i.infoPillFocused { return .stayOnPills }
        if plays { return .playedUpNext }
        if i.skipChip { return .skip }
        return .focusPills
    }

    /// The tip: `route`, and the handler's fallback when an offered up-next cannot play this instant.
    private func tipDown(_ i: Input, plays: Bool) -> DownOutcome {
        var input = i
        var route = DownPressRule.route(input)
        if route == .upNext, !plays {
            input.upNextOffered = false
            route = DownPressRule.route(input)
        }
        switch route {
        case .overlay: return .overlay
        case .endGesture:
            if case .scrubbing = i.mode { return .cancelScrubToPills }
            return .endScan
        case .revealChip: return .revealOnly
        case .discToTrack: return .discToTrack
        case .stayOnInfoPills: return .stayOnPills
        case .upNext: return .playedUpNext
        case .skip: return .skip
        case .focusInfoPills: return .focusPills
        }
    }

    /// Every state (384: up-next can play only when offered, as `NextEpisodeEngine.playNow`
    /// and `UpNextAction(phase:)` agree): the tip differs from beta.30 exactly when the press reveals
    /// the hidden skip chip while an up-next chip is drawn, no overlay is open, no scrub or scan
    /// runs, and the press has somewhere else to go (a focused disc or text pill, or up-next plays).
    /// Then it goes there at once; beta.30 spent it on the reveal. Nowhere else.
    func testRouteDiffersFromBeta30OnlyWhereADrawnUpNextChipMeetsAReveal() {
        var differing = 0
        for overlay in [false, true] { for mode in Self.modes { for revealed in [false, true] {
            for disc in [false, true] { for info in [false, true] { for skip in [false, true] {
                for (offered, plays) in [(false, false), (true, false), (true, true)] {
                    let input = Input(overlayOpen: overlay, mode: mode, chipRevealed: revealed, discFocused: disc,
                                      infoPillFocused: info, upNextOffered: offered, skipChip: skip)
                    let old = beta30Down(input, plays: plays)
                    let tip = tipDown(input, plays: plays)
                    var gestureFree = true
                    if case .scrubbing = mode { gestureFree = false }
                    if case .scanning = mode { gestureFree = false }
                    let expectDiff = !overlay && gestureFree && revealed && offered && (disc || info || plays)
                    let label = "overlay=\(overlay) mode=\(mode.probeName) revealed=\(revealed) disc=\(disc) "
                        + "info=\(info) skip=\(skip) offered=\(offered) plays=\(plays): beta30=\(old) tip=\(tip)"
                    XCTAssertEqual(old != tip, expectDiff, label)
                    if expectDiff {
                        differing += 1
                        XCTAssertEqual(old, .revealOnly, label)
                        XCTAssertEqual(tip, disc ? .discToTrack : (info ? .stayOnPills : .playedUpNext), label)
                    }
                }
            } } }
        } } }
        // Per (idle or stepping) × (skip chip or not): offered-but-not-playing with a disc and/or a
        // text pill focused (3 focus combos) plus offered-and-playing with any focus (4): 2 × 2 × 7.
        XCTAssertEqual(differing, 28)
    }

    // MARK: - R7 chip hint: drawn and spoken only when Down reaches the chip

    private static let modes: [TransportPreview.Mode] = [
        .idle, .stepping(direction: 1, accumulatedSec: 10, ticks: 1), .scanning(rate: 2), .scrubbing(targetSec: 30),
    ]

    /// Every focus, mode and reveal combination: the hint agrees with the route of that Down. For
    /// the up-next chip the hint must hold whether or not the press would also reveal the hidden
    /// skip chip; the skip chip is drawn only while not hidden, so it never meets a reveal.
    func testChipHintMatchesTheDownRouteExhaustively() {
        for overlay in [false, true] { for disc in [false, true] { for info in [false, true] {
            for mode in Self.modes {
                let upNextHint = DownPressRule.reachesChip(upNextChip: true, overlayOpen: overlay, discFocused: disc,
                                                           infoPillFocused: info, mode: mode)
                let skipHint = DownPressRule.reachesChip(upNextChip: false, overlayOpen: overlay, discFocused: disc,
                                                         infoPillFocused: info, mode: mode)
                let label = "overlay=\(overlay) disc=\(disc) info=\(info) mode=\(mode.probeName)"
                for revealed in [false, true] { for skipBehind in [false, true] {
                    let route = DownPressRule.route(Input(overlayOpen: overlay, mode: mode, chipRevealed: revealed,
                                                          discFocused: disc, infoPillFocused: info,
                                                          upNextOffered: true, skipChip: skipBehind))
                    XCTAssertEqual(upNextHint, route == .upNext, "up-next chip, \(label) revealed=\(revealed)")
                } }
                let skipRoute = DownPressRule.route(Input(overlayOpen: overlay, mode: mode, chipRevealed: false,
                                                          discFocused: disc, infoPillFocused: info, skipChip: true))
                XCTAssertEqual(skipHint, skipRoute == .skip, "skip chip, \(label)")
            }
        } } }
    }

    func testChipHintHidesOnAFocusedDiscOrTextPillAndDuringAGesture() {
        for upNext in [false, true] {
            XCTAssertTrue(DownPressRule.reachesChip(upNextChip: upNext, overlayOpen: false, discFocused: false,
                                                    infoPillFocused: false, mode: .idle))
            XCTAssertFalse(DownPressRule.reachesChip(upNextChip: upNext, overlayOpen: false, discFocused: true,
                                                     infoPillFocused: false, mode: .idle))
            XCTAssertFalse(DownPressRule.reachesChip(upNextChip: upNext, overlayOpen: false, discFocused: false,
                                                     infoPillFocused: true, mode: .idle))
            XCTAssertFalse(DownPressRule.reachesChip(upNextChip: upNext, overlayOpen: true, discFocused: false,
                                                     infoPillFocused: false, mode: .idle))
            XCTAssertFalse(DownPressRule.reachesChip(upNextChip: upNext, overlayOpen: false, discFocused: false,
                                                     infoPillFocused: false, mode: .scrubbing(targetSec: 5)))
            XCTAssertFalse(DownPressRule.reachesChip(upNextChip: upNext, overlayOpen: false, discFocused: false,
                                                     infoPillFocused: false, mode: .scanning(rate: 4)))
            XCTAssertTrue(DownPressRule.reachesChip(upNextChip: upNext, overlayOpen: false, discFocused: false,
                                                    infoPillFocused: false,
                                                    mode: .stepping(direction: -1, accumulatedSec: 20, ticks: 2)))
        }
    }

    // MARK: - Review r3

    /// Sources / Episodes rows that arrive after the open-time focus retries ask again, once, on
    /// the first rows only.
    func testOverlayRefocusesOnlyWhenTheFirstRowsArrive() {
        XCTAssertTrue(PlayerOverlayRowFocus.shouldRefocus(oldRowCount: 0, newRowCount: 1))
        XCTAssertTrue(PlayerOverlayRowFocus.shouldRefocus(oldRowCount: 0, newRowCount: 12))
        XCTAssertFalse(PlayerOverlayRowFocus.shouldRefocus(oldRowCount: 3, newRowCount: 7), "more rows: focus may be in")
        XCTAssertFalse(PlayerOverlayRowFocus.shouldRefocus(oldRowCount: 2, newRowCount: 0))
        XCTAssertFalse(PlayerOverlayRowFocus.shouldRefocus(oldRowCount: 0, newRowCount: 0))
    }

    /// A pick inside a shelf (a chapter seek) returns to the track so the bar can hide; backing out
    /// keeps the pill focused, which holds the bar (the pill-row level).
    func testOverlayCloseFocusAndTheBarHold() {
        XCTAssertTrue(OverlayCloseFocus.pillKeepsFocus(.back))
        XCTAssertFalse(OverlayCloseFocus.pillKeepsFocus(.selection))
        let afterPick = OverlayCloseFocus.pillKeepsFocus(.selection)
        XCTAssertTrue(TransportHideRule.mayHide(
            pillFocused: TransportHideRule.holdsBar(discFocused: false, infoPillFocused: afterPick, overlayOpen: false),
            chromeCompact: false), "after a chapter pick the bar hides on its timer")
        let afterBack = OverlayCloseFocus.pillKeepsFocus(.back)
        XCTAssertFalse(TransportHideRule.mayHide(
            pillFocused: TransportHideRule.holdsBar(discFocused: false, infoPillFocused: afterBack, overlayOpen: false),
            chromeCompact: false), "Menu out of a shelf leaves the pill focused and the bar up")
    }

    /// B4: the first focus entry into the Chapters list lands on the current chapter.
    func testChapterListFirstEntryGoesToTheCurrentChapter() {
        XCTAssertEqual(PlayerChapterFocus.entryRedirect(entered: 0, current: 2), 2)
        XCTAssertNil(PlayerChapterFocus.entryRedirect(entered: 2, current: 2))
        XCTAssertNil(PlayerChapterFocus.entryRedirect(entered: 1, current: nil))
    }

    // MARK: - Review r4 (P3): chapter rows follow a shelf-to-shelf move

    private final class PanelFlag: ObservableObject { @Published var open = false }

    /// The Chapters shelf rebuilds its rows (current tick, entry focus) when the panel opens AND
    /// when Left/Right moves onto it from another shelf, which keeps `panelOpen` true. Synchronous,
    /// so the rows are fresh before SwiftUI draws the shelf.
    func testChapterRowsRebuildWhenTheChaptersShelfOpensFromAnotherShelf() {
        let flag = PanelFlag()
        let transport = TransportBarModel()
        var rebuilds = 0
        let sub = MPVPlayerPanelAdapter.chapterRebuildTriggers(panelOpen: flag.$open,
                                                               openInfoPill: transport.$openInfoPill)
            .sink { rebuilds += 1 }
        defer { sub.cancel() }
        XCTAssertEqual(rebuilds, 0, "the initial closed / nil values trigger nothing")

        transport.openInfoPill = .info
        flag.open = true
        XCTAssertEqual(rebuilds, 1, "panel open")
        transport.openInfoPill = .cast
        XCTAssertEqual(rebuilds, 1, "another shelf: no rebuild")
        transport.openInfoPill = .chapters
        XCTAssertEqual(rebuilds, 2, "shelf to shelf onto Chapters, panel still open")
        transport.openInfoPill = .chapters
        XCTAssertEqual(rebuilds, 2, "no duplicate for the same shelf")
        transport.openInfoPill = .upNext
        transport.openInfoPill = .chapters
        XCTAssertEqual(rebuilds, 3)
        flag.open = true
        XCTAssertEqual(rebuilds, 3, "panelOpen re-set to true is not a new open")
    }
}
