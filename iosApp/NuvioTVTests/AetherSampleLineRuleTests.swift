import CoreGraphics
import XCTest
import NuvioAether
import SharedCore
@testable import NuvioTV

/// Spec S5 3.1 and 7: the Aether sample line is drawn only when requested and no cue of either kind,
/// text or bitmap, is on screen; a selected picture track never requests it.
final class AetherSampleLineRuleTests: XCTestCase {

    private func textCue(_ id: Int = 1) -> AetherCue {
        AetherCue(id: id, startSec: 1, endSec: 2, body: .text("A line"))
    }

    private func imageCue(_ id: Int = 2) -> AetherCue {
        let ctx = CGContext(data: nil, width: 2, height: 2, bitsPerComponent: 8, bytesPerRow: 0,
                            space: CGColorSpaceCreateDeviceRGB(),
                            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        return AetherCue(id: id, startSec: 1, endSec: 2,
                         body: .image(ctx.makeImage()!, normalizedRect: CGRect(x: 0.1, y: 0.8, width: 0.8, height: 0.1),
                                      canvasSize: CGSize(width: 1920, height: 1080)))
    }

    private var styleOpen: OverlaySubviewRule.Effective? {
        OverlaySubviewRule.effective(openPopover: .subtitles, openInfoPill: nil, actorViewOpen: false,
                                     subtitlesSubview: .style)
    }

    func testRequestedWithNoCueIsDrawn() {
        XCTAssertTrue(AetherSampleLineRule.drawn(requested: true, activeCues: []))
    }

    func testATextCueSuppressesIt() {
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: true, activeCues: [textCue()]))
    }

    func testAnImageCueSuppressesIt() {
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: true, activeCues: [imageCue()]))
    }

    func testMixedCuesSuppressIt() {
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: true, activeCues: [textCue(1), imageCue(2)]))
    }

    func testNotRequestedIsNeverDrawn() {
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: false, activeCues: []))
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: false, activeCues: [textCue()]))
    }

    func testTextTrackWithTheStyleViewOpenDrawsInAGap() {
        let requested = AetherSampleLineRule.requested(effective: styleOpen, selectedKind: .text)
        XCTAssertTrue(AetherSampleLineRule.drawn(requested: requested, activeCues: []))
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: requested, activeCues: [textCue()]))
    }

    func testPictureTrackIsNotDrawnEvenInAGapBetweenBitmapCues() {
        let requested = AetherSampleLineRule.requested(effective: styleOpen, selectedKind: .image)
        XCTAssertFalse(requested)
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: requested, activeCues: []), "the gap")
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: requested, activeCues: [imageCue()]), "a bitmap cue")
    }

    func testStyleViewClosedIsNotDrawn() {
        let closed = OverlaySubviewRule.effective(openPopover: nil, openInfoPill: nil, actorViewOpen: false,
                                                  subtitlesSubview: .style)
        let requested = AetherSampleLineRule.requested(effective: closed, selectedKind: .text)
        XCTAssertFalse(AetherSampleLineRule.drawn(requested: requested, activeCues: []))
    }
}
