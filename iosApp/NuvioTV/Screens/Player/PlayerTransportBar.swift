import SwiftUI
import UIKit

// The mpv player's transport bar (P1, Infuse geometry, D4/D8). Pure geometry, formats and the hide
// rule live up here and are unit-tested; the view below draws them. The bar is always in the tree
// (`state.controlsVisible` only fades and slides it), and it never owns focus: libmpv owns the
// remote, so the pill row is drawn from `TransportBarModel.focusedPill` (see `PlayerPills.swift`).

// MARK: - Geometry

/// Pure layout of the bar on a canvas (1920 × 1080 on every Apple TV, but everything derives from
/// `canvas`). All frames are in the full-screen coordinate space (the bar ignores safe areas).
struct TransportBarLayout: Equatable {
    static let sideInset: CGFloat = 86
    /// 95 + the info pill row (46) and its gap (14) under the times row (Insights, 2026-11-01).
    static let trackCentreFromBottom: CGFloat = 155
    static let trackRestHeight: CGFloat = 10
    static let trackActiveHeight: CGFloat = 14
    static let timesGap: CGFloat = 13
    static let timesHeight: CGFloat = 34
    static let titleHeight: CGFloat = 53
    static let metaHeight: CGFloat = 34
    static let titleAboveTrack: CGFloat = 60
    static let lockupSpacing: CGFloat = 2
    static let pillSize: CGFloat = 62
    static let pillSpacing: CGFloat = 25
    static let lockupPillGap: CGFloat = 40
    static let scrimHeight: CGFloat = 360
    // Info pills (Insights): AVKit tvOS 26's text pills under the times row.
    static let infoPillGap: CGFloat = 14
    static let infoPillHeight: CGFloat = 46
    static let infoPillSpacing: CGFloat = 16
    static let infoPillHorizontalPadding: CGFloat = 26
    // Popovers and shelves (Insights).
    static let popoverGap: CGFloat = 24
    static let popoverMaxHeight: CGFloat = 600
    static let shelfGap: CGFloat = 24
    static let shelfHeight: CGFloat = 420
    static let overlayCornerRadius: CGFloat = 28
    static let labelGap: CGFloat = 16
    // Swipe scrub preview card (P2).
    static let cardSize = CGSize(width: 400, height: 225)
    static let cardGapAboveTrack: CGFloat = 30          // above the 14 pt active track's top
    static let cardCornerRadius: CGFloat = 12
    static let chapterGap: CGFloat = 8
    static let chapterHeight: CGFloat = 34

    let canvas: CGSize
    let pillCount: Int

    var trackMinX: CGFloat { Self.sideInset }
    var trackMaxX: CGFloat { canvas.width - Self.sideInset }
    var trackWidth: CGFloat { trackMaxX - trackMinX }
    /// Global y of the track's centre line.
    var trackCentreY: CGFloat { canvas.height - Self.trackCentreFromBottom }
    var trackRestFrame: CGRect {
        CGRect(x: trackMinX, y: trackCentreY - Self.trackRestHeight / 2, width: trackWidth, height: Self.trackRestHeight)
    }
    static func trackHeight(active: Bool) -> CGFloat { active ? trackActiveHeight : trackRestHeight }

    /// Maps a time to a global x on the track (clamped to the track; unknown duration → left end).
    func x(forSec sec: Double, durationSec: Double) -> CGFloat {
        guard durationSec > 0, sec.isFinite else { return trackMinX }
        let f = min(max(sec / durationSec, 0), 1)
        return trackMinX + trackWidth * CGFloat(f)
    }

    /// Top of the times row: track rest bottom + 13.
    var timesTop: CGFloat { trackRestFrame.maxY + Self.timesGap }
    var timesRowFrame: CGRect { CGRect(x: trackMinX, y: timesTop, width: trackWidth, height: Self.timesHeight) }

    var titleFrameBottom: CGFloat { trackCentreY - Self.titleAboveTrack }

    /// The info pill row's band: under the times row, from the track's left end.
    var infoPillRowFrame: CGRect {
        CGRect(x: trackMinX, y: timesRowFrame.maxY + Self.infoPillGap, width: trackWidth, height: Self.infoPillHeight)
    }

    /// The disc at `index` of the disc row (for anchoring its popover).
    func discFrame(index: Int) -> CGRect {
        let row = pillRowFrame
        let x = row.minX + CGFloat(index) * (Self.pillSize + Self.pillSpacing)
        return CGRect(x: x, y: row.minY, width: Self.pillSize, height: Self.pillSize)
    }

    /// A disc's popover: bottom `popoverGap` above the disc row, centred on the disc and clamped
    /// inside the track span; the height is capped at `popoverMaxHeight`.
    func popoverFrame(discIndex: Int, size: CGSize) -> CGRect {
        let disc = discFrame(index: discIndex)
        let h = min(size.height, Self.popoverMaxHeight)
        let w = min(size.width, trackWidth)
        let x = min(max(disc.midX - w / 2, trackMinX), max(trackMaxX - w, trackMinX))
        return CGRect(x: x, y: pillRowFrame.minY - Self.popoverGap - h, width: w, height: h)
    }

    /// The popover's frame with its bottom `trim` points higher and its top unchanged
    /// (`OverlaySubviewRule.popoverBottomTrim`, decision AK).
    func popoverFrame(discIndex: Int, size: CGSize, bottomTrim trim: CGFloat) -> CGRect {
        let full = popoverFrame(discIndex: discIndex, size: size)
        let h = max(full.height - max(trim, 0), 0)
        return CGRect(x: full.minX, y: full.minY, width: full.width, height: h)
    }

    /// The content shelf: full track width, its bottom `shelfGap` above the lockup.
    var shelfFrame: CGRect {
        CGRect(x: trackMinX, y: lockupFrame.minY - Self.shelfGap - Self.shelfHeight,
               width: trackWidth, height: Self.shelfHeight)
    }
    var pillRowWidth: CGFloat {
        guard pillCount > 0 else { return 0 }
        return CGFloat(pillCount) * Self.pillSize + CGFloat(pillCount - 1) * Self.pillSpacing
    }
    var lockupWidth: CGFloat {
        var w = trackWidth
        if pillCount > 0 { w -= pillRowWidth + Self.lockupPillGap }
        return max(w, 0)
    }
    var lockupFrame: CGRect {
        let height = Self.titleHeight + Self.lockupSpacing + Self.metaHeight
        return CGRect(x: trackMinX, y: titleFrameBottom - Self.titleHeight, width: lockupWidth, height: height)
    }
    /// Pill row: trailing edge on the track end, vertically centred on the title.
    var pillRowFrame: CGRect {
        let centreY = titleFrameBottom - Self.titleHeight / 2
        return CGRect(x: trackMaxX - pillRowWidth, y: centreY - Self.pillSize / 2, width: pillRowWidth, height: Self.pillSize)
    }
    var scrimFrame: CGRect {
        CGRect(x: 0, y: canvas.height - Self.scrimHeight, width: canvas.width, height: Self.scrimHeight)
    }

    /// The preview target label, centred under `centreX` and clamped inside the track span.
    func targetLabelFrame(centreX: CGFloat, width: CGFloat) -> CGRect {
        let x = min(max(centreX - width / 2, trackMinX), max(trackMaxX - width, trackMinX))
        return CGRect(x: x, y: timesTop, width: width, height: Self.timesHeight)
    }

    /// The scrub preview card, centred on `centreX` and clamped inside the track span. On a 1080
    /// canvas it spans y 723 … 948 (30 pt above the active track).
    func previewCardFrame(centreX: CGFloat) -> CGRect {
        let w = Self.cardSize.width
        let x = min(max(centreX - w / 2, trackMinX), max(trackMaxX - w, trackMinX))
        let y = trackCentreY - Self.trackActiveHeight / 2 - Self.cardGapAboveTrack - Self.cardSize.height
        return CGRect(x: x, y: y, width: w, height: Self.cardSize.height)
    }

    /// The chapter title above the card, same clamp, `width` wide. One position whether or not a
    /// card frame is shown (`cardShown`), so nothing jumps when a frame arrives.
    func chapterLabelFrame(centreX: CGFloat, width: CGFloat, cardShown: Bool) -> CGRect {
        let x = min(max(centreX - width / 2, trackMinX), max(trackMaxX - width, trackMinX))
        let y = previewCardFrame(centreX: centreX).minY - Self.chapterGap - Self.chapterHeight
        return CGRect(x: x, y: y, width: width, height: Self.chapterHeight)
    }

    /// While a preview shows, the end labels give way to the target label when they would touch it.
    /// `ends` is the end time, left of the time remaining; nil = none drawn.
    static func labelVisibility(target: CGRect, elapsed: CGRect, remaining: CGRect, ends: CGRect? = nil,
                                gap: CGFloat = labelGap) -> (elapsed: Bool, remaining: Bool, ends: Bool) {
        (elapsed: !(target.minX < elapsed.maxX + gap), remaining: !(target.maxX > remaining.minX - gap),
         ends: ends.map { !(target.maxX > $0.minX - gap) } ?? true)
    }
}

// MARK: - Formats

enum TransportTimeFormat {
    /// `m:ss` or `h:mm:ss`; non-finite or negative → `0:00`.
    static func elapsed(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "0:00" }
        let total = Int(seconds)
        let h = total / 3600, m = (total % 3600) / 60, s = total % 60
        return h > 0 ? String(format: "%d:%02d:%02d", h, m, s) : String(format: "%d:%02d", m, s)
    }

    /// `-` + the remaining time; `--:--` while the duration is unknown.
    static func remaining(position: Double, duration: Double) -> String {
        guard duration > 0 else { return "--:--" }
        return "-" + elapsed(max(duration - position, 0))
    }

    /// The format of the clock on the same bar (`PlayerTransportClock`): `.shortened` drops the leading zero in German.
    static func clockText(_ date: Date, locale: Locale, timeZone: TimeZone) -> String {
        date.formatted(Date.FormatStyle(locale: locale, timeZone: timeZone).hour().minute())
    }

    /// The wall-clock time the file would end at: now + remaining / speed. nil when there is no end time.
    static func endClock(now: Date, position: Double, duration: Double, speed: Double,
                         locale: Locale = .current, timeZone: TimeZone = .current) -> String? {
        let input = PlayerEndTime.Input(position: position, sampledAt: now, duration: duration, speed: speed,
                                        isPaused: false, isLive: false)
        return PlayerEndTime.endDate(now: now, input).map { clockText($0, locale: locale, timeZone: timeZone) }
    }
}

// MARK: - Skip spans, hide rule

enum TransportSpanMath {
    /// Fractions (0…1) of a span on the track; nil when the duration is unknown or the span is empty.
    static func fractions(_ span: TransportSpan, durationSec: Double) -> (start: Double, end: Double)? {
        guard durationSec > 0 else { return nil }
        let s = min(max(span.start / durationSec, 0), 1)
        let e = min(max(span.end / durationSec, 0), 1)
        return e > s ? (s, e) : nil
    }
}

enum TransportHideRule {
    /// Seconds after the last input until the bar hides; nil = never (paused with the pause card off).
    static func delay(isPaused: Bool, pauseCardEnabled: Bool) -> TimeInterval? {
        if !isPaused { return 4 }
        return pauseCardEnabled ? 5 : nil
    }

    /// A hide timer that fires while a pill is focused (disc or text pill), a shelf or popover is
    /// open, or the chrome is compact (`TransportChromeRule`: a seek mode, or a click's card in the
    /// slot) does nothing; the next input, or the compact chrome ending, re-arms it.
    static func mayHide(pillFocused: Bool, chromeCompact: Bool) -> Bool { !pillFocused && !chromeCompact }

    /// What counts as "a pill focused" for `mayHide` on the mpv route: a disc, a text pill (Insights
    /// device pass 2026-11-01: the bar must not hide under a focused text pill), or an open popover
    /// or shelf.
    static func holdsBar(discFocused: Bool, infoPillFocused: Bool, overlayOpen: Bool) -> Bool {
        discFocused || infoPillFocused || overlayOpen
    }
}

/// The bar's one "chrome is compact" decision (GitHub #33 review r6): the lockup, the disc row and
/// the text pill row step aside and the track takes its active height. Compact while a seek mode is
/// active (hold, scan, scrub, a press before its first tick) and while a preview card body sits in
/// the card slot, which a click's landing card does after the press is up (`model.mode` is idle
/// again then). A landing with no card body (previews off, no capability: the time label only)
/// leaves the chrome as it is. Every chrome, pill-focus and hide decision reads this value.
enum TransportChromeRule {
    /// The card slot above the track holds a body: a picture or the placeholder, exactly as the bar
    /// draws them (`PlayerTransportBar.previewCard`; a `.frame` render without an image draws none).
    static func cardOccupiesSlot(_ render: SeekPreviewRender) -> Bool {
        guard render.cardTargetSec != nil else { return false }
        switch render.content {
        case .frame: return render.image != nil
        case .placeholder: return true
        case .timeOnly, .none: return false
        }
    }

    static func compact(mode: TransportPreview.Mode, render: SeekPreviewRender) -> Bool {
        mode.isActive || cardOccupiesSlot(render)
    }
}

/// Where the focus goes when an mpv popover or shelf closes (review r3).
enum OverlayCloseFocus {
    enum Reason: Equatable {
        /// Menu, or Select on the open text pill: one level back, to the pill row.
        case back
        /// A pick inside closed it (chapter seek, episode jump, source switch, Play Now), or its
        /// pill left the row: the interaction is over.
        case selection
    }

    /// True: the overlay's pill keeps the focus (and so holds the bar, `TransportHideRule.holdsBar`).
    /// False: back to the track, and the bar hides on its timer.
    static func pillKeepsFocus(_ reason: Reason) -> Bool { reason == .back }
}

// MARK: - Fonts

/// The bar's literal sizes, in one place (the HIG contract bans fixed sizes at call sites, and no
/// `Theme.Font` token is 44 or 28). They follow the font family and Larger Text.
enum PlayerTransportMetrics {
    private static func font(size: CGFloat, weight: Font.Weight, style: Font.TextStyle, ui: UIFont.TextStyle) -> Font {
        switch Theme.Font.family {
        case .system:
            return .system(size: UIFontMetrics(forTextStyle: ui).scaledValue(for: size), weight: weight)
        case .openSans:
            return .custom("Open Sans", size: size * Theme.Font.openSansScale, relativeTo: style).weight(weight)
        }
    }
    static var title: Font { font(size: 44, weight: .semibold, style: .title3, ui: .title3) }
    static var meta: Font { font(size: 28, weight: .regular, style: .body, ui: .body) }
    static var time: Font { meta.monospacedDigit() }
}

// MARK: - View

struct PlayerTransportBar: View {
    @ObservedObject var model: TransportBarModel
    @ObservedObject var state: MPVPlaybackState
    /// The Subtitles popover's sub-view lives here (spec S5 3.1): the bar fades its chrome while the
    /// Style view is effective, derived each render and never stored.
    @ObservedObject var panelModel: PlayerTopPanelModel
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    #if DEBUG
    @Environment(\.subtitleStyleProbe) private var styleProbe
    #endif
    @State private var trackGlobal: CGRect = .zero
    @State private var elapsedWidth: CGFloat = 80
    @State private var remainingWidth: CGFloat = 100
    @State private var endsWidth: CGFloat = 0
    @State private var targetWidth: CGFloat = 80
    @State private var chapterWidth: CGFloat = 0

    private var visible: Bool { state.controlsVisible }

    /// The sub-view Menu would back out of, as the controller's Menu path computes it.
    private var effectiveSubview: OverlaySubviewRule.Effective? {
        OverlaySubviewRule.effective(openPopover: model.openPopover, openInfoPill: model.openInfoPill,
                                     actorViewOpen: panelModel.actorView != nil,
                                     subtitlesSubview: panelModel.subtitlesSubview?.kind)
    }

    var body: some View {
        GeometryReader { geo in
            let layout = TransportBarLayout(canvas: geo.size, pillCount: model.pills.count)
            ZStack(alignment: .topLeading) {
                chrome(layout)
                    .opacity(visible ? 1 : 0)
                    .offset(y: visible || reduceMotion ? 0 : 24)
                    .animation(.easeInOut(duration: 0.25), value: visible)
                    .allowsHitTesting(visible)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("player.bar")
                #if DEBUG
                probe(layout, canvasHeight: geo.size.height)
                #endif
            }
            .frame(width: geo.size.width, height: geo.size.height, alignment: .topLeading)
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
    }

    // MARK: Chrome

    private func chrome(_ layout: TransportBarLayout) -> some View {
        // One value for the whole layout (review r6): a seek mode, or a click's card in the slot
        // after the press is up. Repeated clicks keep it true throughout (the latch replaces the
        // card), so the lockup does not flash between them.
        let compact = model.chromeCompact
        // Spec S5 3.1 (S5-J): while the Style view is effective the lockup, track, times and text
        // pills fade so the real subtitle line under the popover is seen; decision AK (G2) fades
        // the disc row with them, from the same value. The popover stays. Any close makes the
        // condition false and the chrome returns.
        let effective = effectiveSubview
        let faded = OverlaySubviewRule.chromeFaded(effective)
        let fadeAnimation: Animation? = reduceMotion ? nil : .easeInOut(duration: 0.2)
        return ZStack(alignment: .topLeading) {
            LinearGradient(colors: [.black.opacity(0), .black.opacity(0.55)], startPoint: .top, endPoint: .bottom)
                .frame(width: layout.scrimFrame.width, height: layout.scrimFrame.height)
                .position(x: layout.scrimFrame.midX, y: layout.scrimFrame.midY)

            lockup(layout)
                .opacity(compact ? 0 : 1)
                .animation(reduceMotion ? nil : .easeInOut(duration: 0.15), value: compact)
                .opacity(faded ? 0 : 1)
                .animation(fadeAnimation, value: faded)
            PlayerPillRow(model: model)
                .frame(width: layout.pillRowFrame.width, height: layout.pillRowFrame.height)
                #if DEBUG
                // The disc row's laid-out frame in the screen space (the probe's `discs=`).
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { styleProbe?.discRow = $0 }
                #endif
                .position(x: layout.pillRowFrame.midX, y: layout.pillRowFrame.midY)
                .opacity(compact ? 0 : 1)
                .animation(reduceMotion ? nil : .easeInOut(duration: 0.15), value: compact)
                .opacity(faded ? 0 : 1)
                .animation(fadeAnimation, value: faded)
                #if DEBUG
                .onChange(of: faded, initial: true) { _, hidden in styleProbe?.discRowHidden = hidden }
                #endif

            Group {
                track(layout, active: compact)
                timesRow(layout)
                PlayerInfoPillRow(model: model)
                    .frame(width: layout.infoPillRowFrame.width, height: layout.infoPillRowFrame.height,
                           alignment: .leading)
                    .position(x: layout.infoPillRowFrame.midX, y: layout.infoPillRowFrame.midY)
                    .opacity(compact ? 0 : 1)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.15), value: compact)
                previewCard(layout)
            }
            .opacity(faded ? 0 : 1)
            .animation(fadeAnimation, value: faded)
        }
        .foregroundStyle(.white)
        #if DEBUG
        .onChange(of: ChromeDrawn(model: model, compact: compact), initial: true) { _, drawn in
            model.noteChromeDrawn(compact: drawn.compact, dwell: drawn.dwell, episode: drawn.episode)
        }
        .onChange(of: StyleProbeDrawn(effective: effective, faded: faded), initial: true) { _, drawn in
            styleProbe?.effective = drawn.effectiveName
            styleProbe?.faded = drawn.faded
        }
        #endif
    }

    private func lockup(_ layout: TransportBarLayout) -> some View {
        VStack(alignment: .leading, spacing: TransportBarLayout.lockupSpacing) {
            Text(verbatim: model.title)
                .font(PlayerTransportMetrics.title)
                .lineLimit(1).truncationMode(.tail)
                .frame(height: TransportBarLayout.titleHeight, alignment: .bottomLeading)
            Text(verbatim: model.metaLine)
                .font(PlayerTransportMetrics.meta)
                .foregroundStyle(.white.opacity(0.75))
                .lineLimit(1).truncationMode(.tail)
                .frame(height: TransportBarLayout.metaHeight, alignment: .topLeading)
        }
        .frame(width: layout.lockupFrame.width, height: layout.lockupFrame.height, alignment: .topLeading)
        .position(x: layout.lockupFrame.midX, y: layout.lockupFrame.midY)
    }

    private func track(_ layout: TransportBarLayout, active: Bool) -> some View {
        let h = TransportBarLayout.trackHeight(active: active)
        let duration = model.durationSec
        let playedSec = model.previewSec ?? model.positionSec
        let playedX = layout.x(forSec: playedSec, durationSec: duration) - layout.trackMinX
        let container = CGRect(x: layout.trackMinX, y: layout.trackCentreY - TransportBarLayout.trackActiveHeight / 2,
                               width: layout.trackWidth, height: TransportBarLayout.trackActiveHeight)
        return ZStack(alignment: .leading) {
            Capsule().fill(.white.opacity(0.20)).frame(height: h)
            ForEach(Array(model.bufferedRanges.enumerated()), id: \.offset) { _, r in
                let x0 = layout.x(forSec: r.start, durationSec: duration) - layout.trackMinX
                let x1 = layout.x(forSec: r.end, durationSec: duration) - layout.trackMinX
                Capsule().fill(.white.opacity(0.35)).frame(width: max(x1 - x0, 0), height: h).offset(x: x0)
            }
            Capsule().fill(.white).frame(width: max(playedX, 0), height: h)
            ForEach(Array(model.skipSpans.enumerated()), id: \.offset) { _, span in
                if let f = TransportSpanMath.fractions(span, durationSec: duration) {
                    Rectangle().fill(.white.opacity(0.6))
                        .frame(width: layout.trackWidth * CGFloat(f.end - f.start), height: 4)
                        .offset(x: layout.trackWidth * CGFloat(f.start))
                }
            }
            ForEach(Array(model.chapters.enumerated()), id: \.offset) { _, chapter in
                Rectangle().fill(.white.opacity(0.6)).frame(width: 2, height: h * 2)
                    .offset(x: layout.x(forSec: chapter.sec, durationSec: duration) - layout.trackMinX - 1)
            }
            if model.previewSec != nil {
                let dotX = layout.x(forSec: model.positionSec, durationSec: duration) - layout.trackMinX
                Circle().fill(.white)
                    .overlay(Circle().stroke(.black.opacity(0.4), lineWidth: 2))
                    .frame(width: 16, height: 16)
                    .offset(x: dotX - 8)
            }
        }
        .frame(width: container.width, height: container.height, alignment: .leading)
        .animation(.easeInOut(duration: 0.15), value: active)
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { trackGlobal = $0 }
        .accessibilityElement(children: .ignore)
        .accessibilityIdentifier("player.bar.track")
        .position(x: container.midX, y: container.midY)
    }

    // MARK: Preview card (P2; GitHub #33: clicks, holds and swipe scrub)

    /// The bar's own scrub rule (the times row): not a preview decision.
    private var scrubbing: Bool {
        if case .scrubbing = model.mode { return true }
        return false
    }

    /// The frame you will land on (letterboxed on a black body, never cropped), with the chapter
    /// title above it. No frame yet with previews on: a solid dark placeholder card of the same
    /// size (BUG-181), never an empty slot. Previews off: no card body, the title keeps its position.
    /// Drawn from `model.previewRender` alone: the coordinator already decided target and content.
    @ViewBuilder
    private func previewCard(_ layout: TransportBarLayout) -> some View {
        let render = model.previewRender
        let fade: Animation? = reduceMotion ? nil : .easeInOut(duration: 0.15)
        ZStack(alignment: .topLeading) {
            if let target = render.cardTargetSec {
                let cx = layout.x(forSec: target, durationSec: model.durationSec)
                if render.content == .frame, let frame = render.image {
                    let f = layout.previewCardFrame(centreX: cx)
                    let shape = RoundedRectangle(cornerRadius: TransportBarLayout.cardCornerRadius, style: .continuous)
                    ZStack {
                        Color.black
                        Image(decorative: frame, scale: 1)
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                    }
                    .frame(width: f.width, height: f.height)
                    .clipShape(shape)
                    .overlay(shape.strokeBorder(.white.opacity(0.4), lineWidth: 2))
                    .cardProbe(model, render, body: true, frame: true)
                    .position(x: f.midX, y: f.midY)
                    .transition(.opacity)
                    .accessibilityIdentifier("player.bar.previewCard")
                    .accessibilityHidden(true)
                } else if render.content == .placeholder {
                    // BUG-181 (Steven rc7): Dolby Vision had an empty box here until a harvested
                    // frame existed. Same frame, corners and stroke as the real card.
                    let f = layout.previewCardFrame(centreX: cx)
                    let shape = RoundedRectangle(cornerRadius: TransportBarLayout.cardCornerRadius, style: .continuous)
                    shape.fill(Color(white: 0.08).opacity(0.92))
                        .overlay(shape.strokeBorder(.white.opacity(0.4), lineWidth: 2))
                        .frame(width: f.width, height: f.height)
                        .cardProbe(model, render, body: true, frame: false)
                        .position(x: f.midX, y: f.midY)
                        .transition(.opacity)
                        .accessibilityIdentifier("player.bar.previewPlaceholder")
                        .accessibilityHidden(true)
                }
                if let title = model.chapterTitle(at: target) {
                    let w = min(chapterWidth, TransportBarLayout.cardSize.width)
                    let f = layout.chapterLabelFrame(centreX: cx, width: w, cardShown: render.cardShown)
                    Text(verbatim: title)
                        .font(PlayerTransportMetrics.meta)
                        .lineLimit(1).truncationMode(.tail)
                        .frame(width: w, height: f.height)
                        .background(
                            // The natural width, measured off-screen (the visible text is clamped).
                            Text(verbatim: title).font(PlayerTransportMetrics.meta).lineLimit(1)
                                .fixedSize().hidden()
                                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { chapterWidth = $0 }
                        )
                        .position(x: f.midX, y: f.midY)
                        .transition(.opacity)
                        .accessibilityIdentifier("player.bar.previewChapter")
                }
            }
        }
        .animation(fade, value: render.content == .frame)
        .animation(fade, value: render.cardTargetSec != nil)
    }

    /// Speed from the player state: the model's copy follows up to half a second later.
    private var endTimeInput: PlayerEndTime.Input {
        PlayerEndTime.Input(position: model.positionSec, sampledAt: model.positionSampledAt,
                            duration: model.durationSec, speed: state.playbackSpeed,
                            isPaused: model.isPaused, isLive: model.isLive)
    }

    private func timesRow(_ layout: TransportBarLayout) -> some View {
        let row = layout.timesRowFrame
        let render = model.previewRender
        // A click's card keeps the landing time under it once the press is up (`previewSec` is
        // only set while a key is down or a commit lands).
        let landingSec = render.kind == .landing ? render.cardTargetSec : nil
        let preview = model.previewSec ?? landingSec
        let endInput = endTimeInput
        let hasEnd = PlayerEndTime.wait(endInput) != nil
        var showElapsed = true, showRemaining = true, showEnds = true
        var targetFrame: CGRect = .zero
        if let p = preview {
            targetFrame = layout.targetLabelFrame(centreX: layout.x(forSec: p, durationSec: model.durationSec), width: targetWidth)
            let vis = TransportBarLayout.labelVisibility(
                target: targetFrame,
                elapsed: CGRect(x: row.minX, y: row.minY, width: elapsedWidth, height: row.height),
                remaining: CGRect(x: row.maxX - remainingWidth, y: row.minY, width: remainingWidth, height: row.height),
                ends: hasEnd ? CGRect(x: row.maxX - remainingWidth - Theme.Spacing.lg - endsWidth, y: row.minY,
                                      width: endsWidth, height: row.height) : nil)
            showElapsed = vis.elapsed; showRemaining = vis.remaining; showEnds = vis.ends
        }
        // While scrubbing, the target label is the only time on the row.
        let scrubbing = self.scrubbing
        if scrubbing { showElapsed = false; showRemaining = false; showEnds = false }
        let labelFade: Animation? = reduceMotion ? nil : .easeInOut(duration: 0.15)
        let elapsedText = TransportTimeFormat.elapsed(model.positionSec)
        let remainingText = TransportTimeFormat.remaining(position: model.positionSec, duration: model.durationSec)
        return ZStack(alignment: .topLeading) {
            ZStack {
                HStack {
                    Text(verbatim: elapsedText)
                        .font(PlayerTransportMetrics.time)
                        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { elapsedWidth = $0 }
                        .opacity(showElapsed ? 1 : 0)
                        .animation(labelFade, value: scrubbing)
                        .accessibilityIdentifier("player.bar.time.elapsed")
                        .accessibilityValue(elapsedText)
                    Spacer(minLength: 0)
                    HStack(spacing: Theme.Spacing.lg) {
                        if hasEnd {
                            PlayerEndTimeLabel(input: endInput, ticking: visible)
                                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { endsWidth = $0 }
                                .opacity(showEnds ? 1 : 0)
                                .animation(labelFade, value: scrubbing)
                                #if DEBUG
                                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { styleProbe?.timesEnds = $0 }
                                .onChange(of: showEnds, initial: true) { _, shown in styleProbe?.timesEndsShown = shown }
                                #endif
                        }
                        Text(verbatim: remainingText)
                            .font(PlayerTransportMetrics.time)
                            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { remainingWidth = $0 }
                            .opacity(showRemaining ? 1 : 0)
                            .animation(labelFade, value: scrubbing)
                            .accessibilityIdentifier("player.bar.time.remaining")
                            .accessibilityValue(remainingText)
                            #if DEBUG
                            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { styleProbe?.timesRemaining = $0 }
                            #endif
                    }
                }
                // Insights device pass (2026-11-01): the "Swipe down for info" hint is gone with
                // the top panel; the text pill row under this row is the visible affordance.
            }
            .frame(width: row.width, height: row.height)
            .position(x: row.midX, y: row.midY)

            if let p = preview {
                let text = TransportTimeFormat.elapsed(p)
                Text(verbatim: text)
                    .font(PlayerTransportMetrics.time)
                    .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { targetWidth = $0 }
                    // A time-only click card is this label (and the chapter title): it counts as laid out.
                    .cardProbe(model, render, body: false, frame: false,
                               enabled: render.kind == .landing && render.content == .timeOnly)
                    .accessibilityIdentifier("player.bar.time.target")
                    .accessibilityValue(text)
                    .position(x: targetFrame.midX, y: targetFrame.midY)
            }
        }
    }

    // MARK: Probe (DEBUG)

    #if DEBUG
    private func probe(_ layout: TransportBarLayout, canvasHeight: CGFloat) -> some View {
        let focus: String
        if !visible { focus = "none" }
        else if let p = model.focusedPill { focus = "pill:\(p.rawValue)" }
        else { focus = "track" }
        let prev = model.previewSec.map { String(format: "%.1f", $0) } ?? "nil"
        let render = model.previewRender
        let scrub: String
        if case .scrubbing(let t) = model.mode { scrub = String(format: "%.1f", t) } else { scrub = "nil" }
        let hasEndTime = visible && !scrubbing && PlayerEndTime.wait(endTimeInput) != nil
        let text = "mode=\(model.mode.probeName) pos=\(String(format: "%.1f", model.positionSec)) prev=\(prev) "
            + "buf=\(model.bufferedRanges.count) focus=\(focus) y=\(String(format: "%.0f", canvasHeight - trackGlobal.midY)) "
            + "x0=\(String(format: "%.0f", trackGlobal.minX)) x1=\(String(format: "%.0f", trackGlobal.maxX)) "
            + "vis=\(visible ? 1 : 0) ends=\(hasEndTime ? 1 : 0) pills=\(model.pills.count)"
            + " stamp=\(String(format: "%.2f", model.positionSampledAt.timeIntervalSinceReferenceDate))"
            + " scrub=\(scrub) curve=\(model.scrubCurveCode) frame=\(render.content == .frame ? 1 : 0) arb=\(model.debugArbiter)"
            + " chapters=\(model.chapters.count) ct=\(model.showsChapterTitle ? 1 : 0) spans=\(model.skipSpans.count) aspect=\(model.aspectMode.rawValue)"
            + " thumbs=\(model.previewFrames) stored=\(model.debugAspectStored.rawValue) aw=\(model.debugAspectWrites)"
            + " decoded=\(model.decodedFrames) fsec=\(render.frameSec.map { String(format: "%.1f", $0) } ?? "nil")"
            + " card=\(render.content.probeCode) cardw=\(Int(model.debugCardWidth.rounded())) hcard=\(model.debugHoldCards)"
            + " ccard=\(model.debugClickCards) cap=\(render.capabilityAny ? 1 : 0)"
            + " cc=\(model.debugChromeCompactDrawn ? 1 : 0) ccd=\(model.debugDwellCompact) ccx=\(model.debugDwellFull)"
        return Text(verbatim: text)
            .font(.system(size: 8))
            .opacity(0.011)
            .allowsHitTesting(false)
            .accessibilityIdentifier("debug_transportProbe")
    }
    /// DEBUG: the sub-view the bar derived and whether it drew the chrome faded (the Style probe).
    private struct StyleProbeDrawn: Equatable {
        let effective: OverlaySubviewRule.Effective?
        let faded: Bool
        var effectiveName: String {
            switch effective {
            case .none: return "none"
            case .actor: return "actor"
            case .style: return "style"
            case .syncLine: return "sync"
            }
        }
    }
    /// DEBUG: what the chrome was drawn with, keyed for `onChange`: compact or not, and whether a
    /// click's card body is up after the release (the dwell) and for which click.
    private struct ChromeDrawn: Equatable {
        let compact: Bool
        let dwell: Bool
        let episode: Int
        @MainActor init(model: TransportBarModel, compact: Bool) {
            let render = model.previewRender
            self.compact = compact
            dwell = render.kind == .landing && TransportChromeRule.cardOccupiesSlot(render) && !model.mode.isActive
            episode = render.episode
        }
    }
    #endif
}

private extension View {
    /// DEBUG: reports the laid-out card (its real width, never an accessibility frame) to the probe
    /// counters (`TransportBarModel.noteCardLaidOut`). The sample carries the render's episode, so a
    /// second click on an unchanged card still reports. Release builds: the view unchanged.
    @ViewBuilder
    func cardProbe(_ model: TransportBarModel, _ render: SeekPreviewRender, body: Bool, frame: Bool,
                   enabled: Bool = true) -> some View {
        #if DEBUG
        if enabled {
            onGeometryChange(for: TransportBarModel.CardLayoutSample.self) { proxy in
                TransportBarModel.CardLayoutSample(width: proxy.size.width, kind: render.kind,
                                                   episode: render.episode, body: body, frame: frame)
            } action: { model.noteCardLaidOut($0) }
        } else {
            self
        }
        #else
        self
        #endif
    }
}

/// The optional wall clock (Settings → player.showClock), top-trailing; the screen stacks it above
/// the stream-info card and fades it with the bar.
struct PlayerTransportClock: View {
    var body: some View {
        TimelineView(.everyMinute) { context in
            Text(context.date, format: .dateTime.hour().minute())
                .font(Theme.Font.sectionTitle.monospacedDigit())
                .foregroundStyle(.white)
                .accessibilityIdentifier("player.bar.clock")
        }
    }
}

#if DEBUG
extension Notification.Name {
    /// Reposted from the Darwin notification `com.nuvio.debug.transport.lightTap` (UI legs).
    static let nuvioDebugTransportLightTap = Notification.Name("nuvio.debug.transport.lightTap")
    /// Reposted from `com.nuvio.debug.transport.scrubInject` (UI legs): run `-debug.scrubInject`.
    static let nuvioDebugTransportScrubInject = Notification.Name("nuvio.debug.transport.scrubInject")
    /// Reposted from `com.nuvio.debug.transport.controllerMenu` (UI legs): run one Menu press
    /// through the controller's own press path (`menuPressBegan` + `menuPressEnded`), the path a
    /// real remote takes when no SwiftUI view consumes the press first.
    static let nuvioDebugTransportControllerMenu = Notification.Name("nuvio.debug.transport.controllerMenu")
}
#endif

#if DEBUG
/// DEBUG: reposts the Darwin notifications `com.nuvio.debug.transport.lightTap` and
/// `com.nuvio.debug.transport.scrubInject` (posted by the UI test runner, which has no touch
/// surface) as `NotificationCenter` notifications. Process-wide and installed once; the
/// controller's block observers are the part that is torn down.
enum TransportDebugDarwinBridge {
    private static var installed = false
    static func install() {
        guard !installed else { return }
        installed = true
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil,
            { _, _, _, _, _ in
                DispatchQueue.main.async {
                    NotificationCenter.default.post(name: .nuvioDebugTransportLightTap, object: nil)
                }
            },
            "com.nuvio.debug.transport.lightTap" as CFString, nil, .deliverImmediately)
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil,
            { _, _, _, _, _ in
                DispatchQueue.main.async {
                    NotificationCenter.default.post(name: .nuvioDebugTransportScrubInject, object: nil)
                }
            },
            "com.nuvio.debug.transport.scrubInject" as CFString, nil, .deliverImmediately)
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil,
            { _, _, _, _, _ in
                DispatchQueue.main.async {
                    NotificationCenter.default.post(name: .nuvioDebugTransportControllerMenu, object: nil)
                }
            },
            "com.nuvio.debug.transport.controllerMenu" as CFString, nil, .deliverImmediately)
        // One return-from-background cycle now (`DebugBackgroundCycle.runOnDemand`).
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil,
            { _, _, _, _, _ in
                DispatchQueue.main.async {
                    MainActor.assumeIsolated { DebugBackgroundCycle.runOnDemand() }
                }
            },
            "com.nuvio.debug.backgroundCycle" as CFString, nil, .deliverImmediately)
    }
}
#endif
