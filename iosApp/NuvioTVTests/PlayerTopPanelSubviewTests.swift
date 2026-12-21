import Combine
import SharedCore
import XCTest
@testable import NuvioTV

/// Spec S5 3.1: the panel model's Subtitles sub-view state (the Style view and Sync Line), Menu one
/// level at a time across the actor view and both sub-views, the clearing paths, the selected track's
/// kind and codec, and the Style view's capability and press seam.
@MainActor
final class PlayerTopPanelSubviewTests: XCTestCase {

    private func model() -> PlayerTopPanelModel {
        let context = PlaybackContext(
            url: URL(string: "https://cdn.example.com/a.mkv")!, title: "Film", contentType: "movie",
            parentMetaId: "tt1", videoId: "tt1", season: nil, episode: nil, poster: nil,
            background: nil, providerName: nil, providerAddonId: nil,
            streamTitle: nil, streamSubtitle: nil, externalSubtitles: [], owner: nil)
        return PlayerTopPanelModel(info: PlayerPanelInfo(header: NativeInfoHeader(context: context)))
    }

    private let person = PlayerPanelPerson(id: 1, name: "Actor", role: "Hero", photo: nil, isCrew: false)

    private func session(id: UUID = UUID()) -> SyncLineSession {
        SyncLineSession(id: id, capturedMs: 12_000, delayAtCaptureMs: 0)
    }

    // MARK: - Sub-view state

    func testOpenStyleViewSetsTheStyleSubviewOnce() {
        let m = model()
        XCTAssertNil(m.subtitlesSubview)
        var emissions = 0
        let token = m.$subtitlesSubview.dropFirst().sink { _ in emissions += 1 }
        m.openStyleView()
        m.openStyleView()
        XCTAssertEqual(m.subtitlesSubview?.kind, .style)
        XCTAssertEqual(emissions, 1, "a second open publishes nothing")
        token.cancel()
    }

    func testCloseSubtitlesSubviewIsANoOpWhenNothingIsOpen() {
        let m = model()
        var emissions = 0
        let token = m.$subtitlesSubview.dropFirst().sink { _ in emissions += 1 }
        m.closeSubtitlesSubview()
        XCTAssertEqual(emissions, 0)
        m.openStyleView()
        m.closeSubtitlesSubview()
        XCTAssertNil(m.subtitlesSubview)
        XCTAssertEqual(emissions, 2)
        token.cancel()
    }

    func testSyncLineSessionIsStoredAndUpdatedByIdOnly() {
        let m = model()
        let id = UUID()
        m.startSyncLine(session(id: id))
        XCTAssertEqual(m.subtitlesSubview?.kind, .syncLine)
        m.updateSyncLine(id: id) { $0.failed = true }
        guard case .syncLine(let updated) = m.subtitlesSubview else { return XCTFail("Sync Line closed") }
        XCTAssertTrue(updated.failed)
        XCTAssertEqual(updated.capturedMs, 12_000)

        m.updateSyncLine(id: UUID()) { $0.cues = [] }
        guard case .syncLine(let untouched) = m.subtitlesSubview else { return XCTFail("Sync Line closed") }
        XCTAssertNil(untouched.cues, "another session's update is ignored")

        m.openStyleView()
        m.updateSyncLine(id: id) { $0.failed = false }
        XCTAssertEqual(m.subtitlesSubview?.kind, .style, "a late update never reopens Sync Line over the Style view")
    }

    // MARK: - Menu, one level at a time

    func testMenuBackClosesOnlyTheEffectiveSubview() {
        let m = model()
        m.openStyleView()
        XCTAssertFalse(m.menuBack(.syncLine), "Sync Line is not what is open")
        XCTAssertFalse(m.menuBack(.actor))
        XCTAssertFalse(m.menuBack(nil))
        XCTAssertEqual(m.subtitlesSubview?.kind, .style)
        XCTAssertTrue(m.menuBack(.style))
        XCTAssertNil(m.subtitlesSubview)
        XCTAssertFalse(m.menuBack(.style), "nothing left to back out of")

        m.startSyncLine(session())
        XCTAssertFalse(m.menuBack(.style))
        XCTAssertTrue(m.menuBack(.syncLine))
        XCTAssertNil(m.subtitlesSubview)
    }

    func testMenuBackOnTheActorViewLeavesTheSubtitlesSubview() {
        let m = model()
        m.actorView = person
        m.openStyleView()
        XCTAssertTrue(m.menuBack(.actor))
        XCTAssertNil(m.actorView)
        XCTAssertEqual(m.subtitlesSubview?.kind, .style)
        m.actorView = person
        XCTAssertTrue(m.menuBack(), "the no-argument form is the actor view (the native Cast pill)")
        XCTAssertNil(m.actorView)
        XCTAssertFalse(m.menuBack())
        XCTAssertEqual(m.subtitlesSubview?.kind, .style)
    }

    /// The controller's whole Menu walk on the Subtitles popover: first press backs out of the Style
    /// view (level one), the second closes the popover (level two). Same for Sync Line.
    func testMenuLevelsOnTheSubtitlesPopover() {
        for open in [SubtitlesSubviewKind.style, .syncLine] {
            let m = model()
            if open == .style { m.openStyleView() } else { m.startSyncLine(session()) }
            func action() -> MenuPrecedence.Action {
                let effective = OverlaySubviewRule.effective(openPopover: .subtitles, openInfoPill: nil,
                                                             actorViewOpen: m.actorView != nil,
                                                             subtitlesSubview: m.subtitlesSubview?.kind)
                return MenuPrecedence.resolve(panelOpen: false, subview: effective, overlayOpen: true,
                                              modeActive: false, upNextShowing: false, pillFocused: false,
                                              barUp: true)
            }
            XCTAssertEqual(action(), .subviewBack, "\(open) level one")
            let effective = OverlaySubviewRule.effective(openPopover: .subtitles, openInfoPill: nil,
                                                         actorViewOpen: false,
                                                         subtitlesSubview: m.subtitlesSubview?.kind)
            XCTAssertTrue(m.menuBack(effective))
            XCTAssertEqual(action(), .closeOverlay, "\(open) level two")
        }
    }

    // MARK: - Clearing paths

    func testClearSubviewsClosesEveryOwnedSubview() {
        let m = model()
        m.actorView = person
        m.openStyleView()
        m.clearSubviews()
        XCTAssertNil(m.actorView)
        XCTAssertNil(m.subtitlesSubview)
    }

    func testClearSubviewsKeepingTheActorClosesOnlyTheSubtitlesSubview() {
        let m = model()
        m.actorView = person
        m.startSyncLine(session())
        m.clearSubviews(keepActor: true)
        XCTAssertEqual(m.actorView, person, "the Cast shelf opening keeps its actor view")
        XCTAssertNil(m.subtitlesSubview)
    }

    // MARK: - Selected track

    func testSelectedSubtitleKindAndCodecFromTheRows() {
        let m = model()
        m.setSelectedSubtitle(from: [])
        XCTAssertEqual(m.selectedSubtitleKind, .unknown)
        XCTAssertEqual(m.selectedSubtitleCodec, "")

        let off = PlayerTrack(id: -1, label: "Off", isSelected: true)
        let srt = PlayerTrack(id: 1, label: "English", isSelected: false, codec: "subrip")
        let pgs = PlayerTrack(id: 2, label: "English", isSelected: false, codec: "hdmv_pgs_subtitle")
        let ass = PlayerTrack(id: 3, label: "Signs", isSelected: false, codec: "ass")
        m.setSelectedSubtitle(from: [off, srt, pgs, ass])
        XCTAssertEqual(m.selectedSubtitleKind, .off)
        XCTAssertEqual(m.selectedSubtitleCodec, "")

        let pick: (Int) -> [PlayerTrack] = { id in
            [off, srt, pgs, ass].map { PlayerTrack(id: $0.id, label: $0.label, isSelected: $0.id == id, codec: $0.codec) }
        }
        m.setSelectedSubtitle(from: pick(1))
        XCTAssertEqual(m.selectedSubtitleKind, .text)
        XCTAssertEqual(m.selectedSubtitleCodec, "subrip")
        m.setSelectedSubtitle(from: pick(2))
        XCTAssertEqual(m.selectedSubtitleKind, .image)
        XCTAssertEqual(m.selectedSubtitleCodec, "hdmv_pgs_subtitle")
        m.setSelectedSubtitle(from: pick(3))
        XCTAssertEqual(m.selectedSubtitleKind, .ass)
        m.setSelectedSubtitle(from: [PlayerTrack(id: 4, label: "Late", isSelected: true)])
        XCTAssertEqual(m.selectedSubtitleKind, .unknown, "a codec not yet named")
        XCTAssertEqual(m.selectedSubtitleCodec, "")
    }

    // MARK: - Capability and presses

    func testStyleCapabilityFollowsTheEngineAndKind() {
        let m = model()
        XCTAssertNil(m.styleCapability, "no engine: the Subtitle Style row is hidden")
        m.styleEngine = .mpv
        m.selectedSubtitleKind = .text
        XCTAssertEqual(m.styleCapability?.status, .nextLine)
        m.selectedSubtitleKind = .image
        XCTAssertEqual(m.styleCapability?.status, .picture)
        XCTAssertEqual(m.styleCapability?.allDisabled, true)
        m.selectedSubtitleKind = .ass
        XCTAssertEqual(m.styleCapability?.status, .assKeepsLook, "W5 is not built: no ASS size")
        m.styleEngine = .aether
        XCTAssertEqual(m.styleCapability?.status, .showsNow)
        m.selectedSubtitleKind = .off
        XCTAssertEqual(m.styleCapability?.status, .noSubtitle)
    }

    func testStyleEditGoesThroughTheSeamOnly() {
        let m = model()
        var edits: [SubtitleStyleEdit] = []
        m.onStyleEdit = { edits.append($0) }
        m.styleEdit(SubtitleStyleEdit.SizeStep(delta: 1))
        m.styleEdit(SubtitleStyleEdit.SetBold(enabled: true))
        XCTAssertEqual(edits.count, 2)
        XCTAssertEqual((edits.first as? SubtitleStyleEdit.SizeStep)?.delta, 1)
        XCTAssertNil(m.subtitleStyle, "a press never writes the view's value; the repository's flow does")
    }

    func testSetSubtitleStylePublishesOnlyOnChange() {
        let m = model()
        var emissions = 0
        let token = m.$subtitleStyle.dropFirst().sink { _ in emissions += 1 }
        let style = SubtitleStyleState.companion.DEFAULT
        m.setSubtitleStyle(style)
        m.setSubtitleStyle(style)
        XCTAssertEqual(emissions, 1)
        XCTAssertEqual(m.subtitleStyle, style)
        token.cancel()
    }
}
