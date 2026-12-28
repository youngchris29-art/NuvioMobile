import Combine
import QuartzCore
import SwiftUI
import SharedCore

/// rc14 (Steven rc13 verdict, 2026-09-30): the Detail backdrop was reported softer than the
/// reference app's. The addon/TMDB URL the meta carries is the *medium* rendition, so Detail asks
/// for the larger one first and falls back to the original URL when the larger file does not exist
/// (`CachedAsyncImage(string:fallback:)` retries the fallback once the primary fails).
///
/// Pure string rewrite, `nonisolated` so a unit test can call it synchronously from any isolation
/// domain. Only two well-known path shapes are rewritten; every other URL passes through untouched.
enum DetailBackdropURL {
    /// metahub `/background/medium/…` -> `/background/large/…`; TMDB `/t/p/w1280/…` ->
    /// `/t/p/original/…`. Anything else (including an empty string) is returned unchanged.
    nonisolated static func upgraded(_ url: String) -> String {
        if url.contains("/background/medium/") {
            return url.replacingOccurrences(of: "/background/medium/", with: "/background/large/")
        }
        if url.contains("/t/p/w1280/") {
            return url.replacingOccurrences(of: "/t/p/w1280/", with: "/t/p/original/")
        }
        return url
    }
}

/// BUG-41 (beta.18): pure timing math behind `ScrollDimModel.isScrolling` — deliberately split out
/// of the model so the debounce/hysteresis arithmetic can be exercised in
/// `DetailScrollProbeTests` with fabricated timestamps instead of a real `Task.sleep`/clock.
/// `now`/`lastChange` are any monotonic seconds source; `ScrollDimModel` below feeds it
/// `CACurrentMediaTime()`, matching `HitchCounter`'s `CADisplayLink` timestamps elsewhere in this
/// file.
enum ScrollingLatch {
    /// The ask: "cleared after ~150ms of no further scroll-geometry change."
    nonisolated static let defaultIdle: TimeInterval = 0.15

    /// True while `now` is still inside `idle` seconds of the last recorded change — i.e. a clear
    /// timer armed at `lastChange + idle` has not fired yet. A brand-new change (`now ==
    /// lastChange`) is always scrolling; a change exactly (or more than) `idle` seconds old is
    /// idle — closed lower bound, open upper bound, so a change that lands exactly on the boundary
    /// counts as idle rather than re-arming forever.
    ///
    /// `nonisolated` (matching `DetailScrollProbe.enabled`/`DetailScrollAB.leg` elsewhere in this
    /// file): a pure function of its arguments with no actor-isolated state to protect, so it can
    /// be called from any isolation domain — including `DetailScrollProbeTests`, synchronously,
    /// with no `await`/`@MainActor` ceremony.
    nonisolated static func isScrolling(now: TimeInterval, lastChange: TimeInterval, idle: TimeInterval = defaultIdle) -> Bool {
        now - lastChange < idle
    }
}

/// BUG-41: isolates UX-6's scroll-driven dim value from `DetailView`'s own `@State` so writing it
/// every scroll-geometry frame doesn't invalidate (and re-evaluate) the entire detail page body —
/// see `DetailView.dimModel` and `ScrollDimOverlay` below, its sole observer.
private final class ScrollDimModel: ObservableObject {
    @Published var value: Double = 0
    /// FEAT-60: the Cinematic hero, action row included, has scrolled off the top (drives
    /// `DetailCompactLogo`). Bool, so it publishes only on the crossing.
    @Published var heroGone: Bool = false
    /// D-3: a row's heading or chips sit inside the compact logo's band, so the logo steps aside
    /// (`DetailCompactLogoBand`). Decided at rest (review P2-1: `DetailView.settleCompactLogoBand`
    /// on the `isScrolling` false edge), held mid-glide; false while the hero is still on screen.
    @Published var logoBandBlocked: Bool = false

    /// BUG-41 (beta.18): debounced "the user is actively scrolling right now" flag — true the
    /// instant a scroll-geometry change is observed, false again ~150ms after the last one
    /// (`ScrollingLatch.defaultIdle`). Lives here, not a plain `@State` on `DetailView`, for the
    /// same reason `value` does: writing it every scroll frame must not be a `@State` write on
    /// the whole `DetailView.body`.
    ///
    /// beta.19-rc1 verdict (D2, BUG-140): nothing in the page's look reads this any more. Until
    /// then the chip glass/flat swap (`DetailView.chipGlassFlat`) and Classic's synopsis panel
    /// followed it, so the glass popped flat on every scroll and back ~150 ms after it stopped
    /// (Steven's video, 3:39.9). It now only feeds the `scrolling=` token of the `debug_ux6` probe.
    @Published var isScrolling: Bool = false
    /// BUG-96 diagnostic: the last anchor decision (`row=… h=… vh=… k=…`), surfaced on the
    /// `debug_ux6` probe so a UI leg can read it off the accessibility tree (the tvOS 27 runtime
    /// never reports focus, and simulator NSLog lines do not reach the host's unified log here).
    @Published var anchorNote: String = "-"
    /// BUG-96 diagnostic: live scroll geometry (`off= inset= vis= content=`), probe-gated.
    @Published var scrollGeoNote: String = "-"
    /// BUG-96: live scroll geometry for the anchor — plain fields, NOT published: they are written
    /// on every scroll frame and must not invalidate anything (the BUG-41 rule).
    var contentInsetTop: CGFloat = 0
    var lastContentOffset: CGFloat = 0
    /// W3-15 (BUG-153): the duration the last anchor / hero glide started with; the verify sleeps
    /// wait at least this long plus a slack so a 0.45 s verify never restarts a longer glide mid-way.
    var anchorGlideSeconds: TimeInterval = DetailRowAnchor.anchorDurationFloor
    /// BUG-96 diagnostic sample (plain field); published into `scrollGeoNote` by the anchor pass.
    var geometrySample: String = "-"
    /// BUG-96 blend: armed with the just-focused row the instant `focusedRow` changes, and the
    /// content offset captured at that moment — disarmed (`nil`) the first time the scroll-geometry
    /// handler sees the engine's own reveal actually move the page, which is also the instant the
    /// anchor pass fires. Plain fields, not published: read/written on the per-frame geometry path.
    /// BUG-99: only ever armed on an UP focus change now — a Down change leaves this `nil`, so the
    /// blend trigger in the scroll-geometry handler below is inert for the whole visit; Down has
    /// its own settle-check task instead (see `DetailView.onChange(of: focusedRow)`).
    var awaitingRevealRow: DetailRowID?
    var awaitingRevealStartOffset: CGFloat = 0
    /// FEAT-35 correction 10 (P3 F7): an extra tag for the blend pass the geometry handler fires
    /// for `awaitingRevealRow` — the hero-exit branch sets `"hero-exit"`, so the probe reads
    /// `anchor=… blend+hero-exit`. Cleared whenever `awaitingRevealRow` is. Plain field.
    var awaitingRevealNote: String?
    /// FEAT-35 hero return (any row → Cinematic hero): armed with the offset at the moment focus
    /// entered the hero; the geometry handler fires the scroll to the top the instant the engine's
    /// own reveal starts moving the page (the same blend as `awaitingRevealRow`), with a fallback
    /// timer in `DetailView.armHeroReturn`. Plain fields, written on the per-frame path.
    var awaitingHeroReturn = false
    var awaitingHeroReturnStartOffset: CGFloat = 0
    /// D-3 (review P3-a): set while a Down focus change's settle task is unresolved (the engine's
    /// reveal can rest >150 ms before the 0.35 s straddle check, and a down-straddle anchor may
    /// still glide the row to 108). The scroll latch's false edge does not decide the compact
    /// logo's band while it is set; the task's `.free` branch (or the anchor glide's own rest)
    /// does. A token, so a cancelled task never clears a newer one's mark. Plain field.
    var downSettlePending: UUID?
    /// BUG-96 oracle: timestamped content-offset samples for the current focus visit, capped at
    /// ~600 and reset on every `focusedRow` change — feeds `DetailScrollMotion.segments` for the
    /// `moves=` count appended to `geometrySample`. Timestamped (not just the raw offset) because
    /// `onScrollGeometryChange` delivers CHANGES only — a genuine pause between motions can produce
    /// no samples at all, so the split has to be time-based, not a run of stationary samples (see
    /// `DetailScrollMotion`). Plain field for the same reason as `geometrySample` itself; only ever
    /// grown when `DetailScrollProbe.enabled`.
    var motionSamples: [MotionSample] = []

    /// `CACurrentMediaTime()` at the last `noteScrollChange` call — what `ScrollingLatch` measures
    /// the debounce window against.
    private var lastChangeTime: TimeInterval = 0
    /// The pending "flip back to false" timer. Cancelled and replaced on every new change so a
    /// change inside the 150ms window extends the latch instead of racing a stale clear.
    private var clearTask: Task<Void, Never>?

    /// Called from `DetailView`'s scroll-geometry tracking on every offset change (item 1/3 of the
    /// BUG-41 beta.18 fix). Marks scrolling active immediately and (re)arms a clear after `idle`
    /// seconds.
    func noteScrollChange(idle: TimeInterval = ScrollingLatch.defaultIdle) {
        let now = CACurrentMediaTime()
        lastChangeTime = now
        if !isScrolling { isScrolling = true }
        // One clear task per scroll, not one per frame: `onScrollGeometryChange` fires on every
        // frame the page moves, and cancelling + recreating a Task 60 times a second is exactly the
        // per-frame allocation this fix exists to remove. The task re-checks the latch on every
        // wake and retires itself only once the page has genuinely gone idle.
        guard clearTask == nil else { return }
        clearTask = Task { [weak self] in
            var sleepFor = idle
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(max(sleepFor, 0.005) * 1_000_000_000))
                guard !Task.isCancelled else { return }
                let done: Bool = await MainActor.run {
                    guard let self else { return true }
                    let now = CACurrentMediaTime()
                    if ScrollingLatch.isScrolling(now: now, lastChange: self.lastChangeTime, idle: idle) {
                        // Codex beta.18 r3 (P2): sleep only for what is LEFT of the window measured
                        // from the newest change, so the flag clears ~150 ms after the last frame
                        // moved rather than up to a full extra interval later.
                        sleepFor = idle - (now - self.lastChangeTime)
                        return false
                    }
                    self.isScrolling = false
                    self.clearTask = nil
                    return true
                }
                if done { return }
            }
        }
    }

    /// `DetailView.onDisappear` — cancels any pending clear so the `Task` doesn't outlive the view
    /// (harmless either way, since nothing reads `isScrolling` once the view is gone, but tidy and
    /// stops the closure retaining `self` past the visit for no reason).
    func cancelScrollLatch() {
        clearTask?.cancel()
        clearTask = nil
        // Codex beta.18 r1 (P2): the @StateObject survives a push/cover, so a page that disappears
        // inside the 150 ms window (opening the full-screen trailer, navigating away) must not come
        // back with the chips stuck flat — clear the flag with the only task that would have.
        if isScrolling { isScrolling = false }
    }
}

/// The UX-6 dim overlay + its DEBUG diagnostic Text, as `ScrollDimModel`'s only observer (BUG-41).
/// Kept as a standalone child view so SwiftUI only re-renders THIS small view when `model.value`
/// changes, instead of the whole `DetailView.body` the way writing a `@State` on DetailView did.
/// Honesty note (2026-08-05 sim measurement): the @State variant did NOT measurably re-eval body
/// per scroll frame on the sim's D-pad walk — this isolation is invalidation hygiene, not a
/// confirmed fix for BUG-41's reported choppiness, which needs a real-swipe device before/after
/// (the `[BUG41]` probe below is there for exactly that).
/// BUG-96 (beta.18): the fixed top scrim above the anchored row — see `DetailRowAnchor.topScrimHeight`.
/// Observes the dim model itself so `DetailView.body` keeps not re-rendering per dim step (BUG-41).
private struct DetailTopScrim: View {
    @ObservedObject var model: ScrollDimModel
    /// D: Apple-style runs the scrim bezel to bezel (it left a seam at x = 80 / 1840 while only
    /// the top safe area was ignored). Cinematic and Classic keep the top-only behaviour.
    var spansBezels: Bool = false
    /// The compact logo's `inRows` half while it is mounted (Cinematic and Apple-style), nil when it
    /// is not. While the logo shows, a soft dark fade sits behind it so it never reads over the
    /// captions of the row beneath (`DetailCompactLogoBand.fadeHeight`).
    var compactLogoInRows: Bool? = nil
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var logoShown: Bool {
        guard let compactLogoInRows else { return false }
        return DetailCompactLogoBand.shows(inRows: compactLogoInRows, heroGone: model.heroGone,
                                           bandBlocked: model.logoBandBlocked)
    }

    var body: some View {
        ZStack(alignment: .top) {
            scrim
            if compactLogoInRows != nil {
                LinearGradient(colors: [Color.black.opacity(DetailCompactLogoBand.fadeOpacity), .clear],
                               startPoint: .top, endPoint: .bottom)
                    .frame(height: DetailCompactLogoBand.fadeHeight)
                    .frame(maxWidth: .infinity)
                    .ignoresSafeArea(edges: spansBezels ? [.top, .horizontal] : .top)
                    .allowsHitTesting(false)
                    .opacity(logoShown ? 1 : 0)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.25), value: logoShown)
            }
        }
    }

    private var scrim: some View {
        LinearGradient(colors: [Color.black.opacity(0.96), Color.black.opacity(0.6), .clear],
                       startPoint: .top, endPoint: .bottom)
            .frame(height: DetailRowAnchor.topScrimHeight)
            .frame(maxWidth: .infinity)
            .ignoresSafeArea(edges: spansBezels ? [.top, .horizontal] : .top)
            .allowsHitTesting(false)
            // BUG-178: ramps with the dim (`DetailDim.topScrimOpacity`) instead of on/off, so it
            // fades with the page on the way back up rather than riding it as a solid band. The
            // 0.12 s linear smooths the 0.05 dim steps (the `ScrollDimOverlay` rule).
            .opacity(DetailDim.topScrimOpacity(dim: model.value, stepped: DetailDim.topScrimStepped))
            .animation(.linear(duration: 0.12), value: model.value)
    }
}

/// FEAT-60: the compact title logo pinned at the top of a scrolled Cinematic Detail page. Text
/// title while the logo loads or when there is none (`TitleLogoHeader`). Sits over `DetailTopScrim`,
/// never takes focus or hits. Device pass: the first Down only reveals the next row (BUG-99), so
/// "focus is in the rows" alone showed the logo beside the dimmed action row; it now also waits
/// for the whole hero to have scrolled off (`ScrollDimModel.heroGone`).
private struct DetailCompactLogo: View {
    static let slotHeight: CGFloat = DetailCompactLogoBand.slotHeight
    /// How far past the hero-exit rest the page must scroll (that rest sits at about
    /// `heroHeight − 12 + inset` from the top, `DetailDim.scrolledDistance`, for a row resting at
    /// `screenRest`; Cinematic's chip row, the usual first row, rests 72 pt lower since BUG-217, at about
    /// `heroHeight − 84 + inset`. Either way it leaves the dimmed action row on screen), so the logo
    /// waits for the next row down.
    static let heroClearance: CGFloat = 120
    let title: String
    let logoUrl: String?
    @ObservedObject var model: ScrollDimModel
    let inRows: Bool
    let reduceMotion: Bool

    /// D-3: also steps aside while a row's heading or chips cross its band (`model.logoBandBlocked`).
    private var visible: Bool {
        DetailCompactLogoBand.shows(inRows: inRows, heroGone: model.heroGone, bandBlocked: model.logoBandBlocked)
    }

    var body: some View {
        TitleLogoHeader(title: title, logoUrl: logoUrl, alignment: .center,
                        textFont: Theme.Font.screenTitle, slotHeight: Self.slotHeight,
                        decodeSize: .legacy)
            .frame(maxWidth: 420, maxHeight: Self.slotHeight)
            .lineLimit(1)
            .shadow(color: .black.opacity(0.5), radius: 8)
            .opacity(visible ? 1 : 0)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.25), value: visible)
            .allowsHitTesting(false)
            .accessibilityHidden(!visible)
            // D-3 (review P3-1): the page's own `.accessibilityHidden(bridgePhase != .idle)` (false
            // while idle) wins over the `true` above, so the hidden logo stayed in the AX tree and a
            // leg could not read its visibility. The identifier is carried only while it shows.
            .accessibilityIdentifier(visible ? "detail_compact_logo" : "")
            .padding(.top, DetailCompactLogoBand.topPadding)
            .ignoresSafeArea(edges: .top)
    }
}

private struct ScrollDimOverlay: View {
    @ObservedObject var model: ScrollDimModel
    /// BUG-41: whether the live `AVPlayerLayer` hero trailer is currently mounted underneath this
    /// overlay (`DetailView.trailerLayerVisible`). While it is, the trailer itself is already
    /// re-rendering every frame, so `.animation`'s Core-Animation-server interpolation between the
    /// 0.05 dim steps is pure extra resampling work over a surface that's changing anyway — skip it
    /// and step flat. Once the trailer is gone (scrolled past, or never resolved for this title),
    /// the dim is the only thing moving on screen again, so the smoothing earns its keep back.
    let trailerActive: Bool
    /// BUG-41 diagnostic (item 6): whether the top-block chips are rendering flat material instead
    /// of `.glassEffect` right now (`DetailScrollAB.glassDisabled` OR a live trailer, mirroring
    /// `detailChipBackground`'s own condition) — folded into `debug_ux6` alongside `trailer=`/`ab=`
    /// so a UI test can read all four BUG-41 A/B signals off one accessibility node.
    let glassFlat: Bool
    /// The FEAT-32 trailer cover composes its own copy of this overlay; that copy must not carry
    /// the `debug_ux6` probe, or the page has two matching elements while the cover is up
    /// (test17 "Multiple matching elements found").
    var showsProbe: Bool = true
    /// D-3 probe only: the compact logo is mounted and focus is in the rows (Cinematic, knob off,
    /// `bridgePhase == .idle`) — the `inRows` half of its visibility; the model carries the rest.
    var compactLogoInRows: Bool = false

    var body: some View {
        ZStack {
            // UX-6: darkens the whole backdrop/poster/trailer stack (trailer keeps playing
            // underneath) as the description scrolls down — the scrim above stays untouched.
            // P-2c: `.animation` interpolates between the (now coarser, 0.05-step) quantized
            // values in Core Animation's render server rather than SwiftUI stepping the opacity
            // directly — see the quantization comment on `DetailView`'s `.onScrollGeometryChange`
            // for the full 0.01→0.05 reasoning this pairs with. BUG-41: that smoothing is skipped
            // (nil animation = a flat step) while a trailer is actively mounted — see `trailerActive`.
            Color.black.opacity(model.value).ignoresSafeArea().allowsHitTesting(false)
                .animation(trailerActive ? nil : .linear(duration: 0.12), value: model.value)
            #if DEBUG
            // UX-6/BUG-41 diagnostic (invisible, harness-readable): the live darkening value plus
            // the three A/B signals a UITest needs to attribute choppiness — append-only, `dark=`
            // stays first so pre-existing reads of this token keep working. `scrolling=` (beta.18,
            // BUG-41 item 3) is the newest token, appended last for the same reason.
            if showsProbe {
            Text("debug_ux6 dark=\(Int(model.value * 1000)) trailer=\(trailerActive ? 1 : 0) glass=\(glassFlat ? 1 : 0) ab=\(DetailScrollAB.leg) scrolling=\(model.isScrolling ? 1 : 0) anchor=\(model.anchorNote) geo=\(model.scrollGeoNote) compactLogo=\(compactLogoShown ? "shown" : "hidden") logoBand=\(!model.heroGone ? "hero" : model.logoBandBlocked ? "blocked" : "clear")")
                .font(.system(size: 8))
                .opacity(0.011)
                .accessibilityIdentifier("debug_ux6")
            }
            #endif
        }
    }

    #if DEBUG
    /// D-3: the compact logo's visibility, the same rule `DetailCompactLogo` renders.
    private var compactLogoShown: Bool {
        DetailCompactLogoBand.shows(inRows: compactLogoInRows, heroGone: model.heroGone,
                                    bandBlocked: model.logoBandBlocked)
    }
    #endif
}

/// Runtime knob for DetailView's scroll-diagnostic probes (the BUG-41 body-eval counter and the
/// UX-6 raw scroll-offset log), following the exact house pattern of `HomeGeometryProbe`
/// (`BrowseComponents.swift:76-78`) and `TrailerProbe` (`TrailerDebugProbes.swift:25-26`):
///
///     defaults write com.nuvio.media.NuvioTV debug.detailScrollProbe -bool YES
///
/// Deliberately NOT `#if DEBUG` — house rule recorded on `TrailerProbe`'s doc comment: testers run
/// release sideloads, there is no automated input path to the physical Apple TV, and the console
/// (`log show`) is the only diagnostic that comes back from a device pass. A probe gated behind
/// `#if DEBUG` never runs on the builds that actually reproduce BUG-41.
enum DetailScrollProbe {
    /// BUG-41: a LIVE read (not launch-latched) so the About > Trailer Diagnostics pane's toggle for
    /// this key (F-C's picker) can flip probing on/off without a relaunch — matches
    /// `DetailScrollAB.leg` below.
    nonisolated static var enabled: Bool { UserDefaults.standard.bool(forKey: "debug.detailScrollProbe") }
}

/// FEAT-82 (Steven rc9, D4): the Detail action buttons (Play/Resume, Start Over, Trailer and the
/// compact bordered buttons) go square when Poster › Corners is Square (radius 0); Rounded and Round
/// keep capsules. Chips stay as they are.
enum DetailActionShape {
    nonisolated static func isSquare(cornerRadius: CGFloat) -> Bool {
        cornerRadius == 0
    }
}

/// Batch M Wave 0 (BUG-153 regressed in rc9): launch-latched A/B knobs, one per rc7 → rc9 suspect,
/// set per run with launch arguments (`-debug.detailImmediateTrailerMount YES`, …) and compared
/// under `debug.detailScrollProbe`.
enum DetailBug153Knobs {
    /// Restores rc7's immediate trailer mount (Batch K deferred it until the scroll settles).
    static let immediateTrailerMount = UserDefaults.standard.bool(forKey: "debug.detailImmediateTrailerMount")
    /// Skips the FEAT-60 compact logo overlay (Batch C).
    static let noCompactLogo = UserDefaults.standard.bool(forKey: "debug.detailNoCompactLogo")
    /// Puts Trailers, Episodes and Season tiles back on `TileFocusLift` (BUG-177's ring path off).
    static let noTileRing = UserDefaults.standard.bool(forKey: "debug.detailNoTileRing")
    /// Batch M Wave 1: keeps the tile ring but drops the focused tile's black platter + 22 pt
    /// shadow (`CardArtworkFocusLift.focusShadow`), the main suspect under the SwiftUI scale.
    static let ringNoShadow = UserDefaults.standard.bool(forKey: "debug.detailTileRingNoShadow")
    /// Batch M Wave 1: keeps the tile ring but snaps it: no animation on the ring branch's lift,
    /// ring and band (`DetailTileFocusLift`), nor on the tile's own `value: isFocused` animation.
    static let ringNoAnim = UserDefaults.standard.bool(forKey: "debug.detailTileRingNoAnim")
}

/// BUG-41 item 6: a device-side hitch counter for one Detail visit, armed only while
/// `DetailScrollProbe.enabled`. `CADisplayLink` fires on every vsync (~60 Hz on Apple TV); any gap
/// over 25ms between consecutive ticks (roughly 1.5 frames) is counted as a hitch. Summarized once,
/// on `DetailView`'s `.onDisappear`, rather than logged per-frame — an NSLog on every vsync would
/// itself be exactly the kind of main-thread work this probe exists to detect.
private final class HitchCounter: NSObject, ObservableObject {
    private var displayLink: CADisplayLink?
    private var lastTimestamp: CFTimeInterval?
    private var hitchCount = 0
    private var frameCount = 0
    private var maxGapMs: Double = 0

    func start() {
        guard DetailScrollProbe.enabled, displayLink == nil else { return }
        hitchCount = 0
        frameCount = 0
        maxGapMs = 0
        lastTimestamp = nil
        DetailHitchSnapshot.reset()
        let link = CADisplayLink(target: self, selector: #selector(tick))
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    func stopAndLog() {
        guard displayLink != nil else { return }
        displayLink?.invalidate()
        displayLink = nil
        NSLog("[BUG41] hitches=%d frames=%d maxGap=%.1fms", hitchCount, frameCount, maxGapMs)
        TrailerZoomProbe.log(String(format: "hitches=%d frames=%d maxGap=%.1fms", hitchCount, frameCount, maxGapMs))
        // The detail-bg trailer monitor's stop() may run after onDisappear; reset after it has read the snapshot.
        DispatchQueue.main.async { DetailHitchSnapshot.reset() }
    }

    @objc private func tick(_ link: CADisplayLink) {
        frameCount += 1
        if let last = lastTimestamp {
            let gapMs = (link.timestamp - last) * 1000
            if gapMs > 25 { hitchCount += 1 }
            if gapMs > maxGapMs { maxGapMs = gapMs }
        }
        lastTimestamp = link.timestamp
        DetailHitchSnapshot.update(.init(hitches: hitchCount, frames: frameCount, maxGapMs: maxGapMs))
    }

    deinit { displayLink?.invalidate() }
}

/// `debug.detailScrollAB` (Int, LIVE read — not launch-latched, so About's picker, F-C's, can flip
/// legs without a relaunch): a five-leg on-device A/B knob that settles BUG-41's attribution
/// question — is the reported scroll choppiness the UX-6 dim overlay, the Liquid Glass chips in the
/// top block, the action-row button styles/container, or some combination — that the simulator has
/// never been able to answer on its own (BUG-41 history: sim never reproduced the choppiness). One
/// build, five device legs:
///
///     defaults write com.nuvio.media.NuvioTV debug.detailScrollAB -int 1
///
///   - 0: shipping behavior (dim + glass), the default.
///   - 1: dim disabled — the `.onScrollGeometryChange` `of:` closure that feeds `dimModel` always
///     returns 0, so the UX-6 overlay never darkens past its first frame.
///   - 2: glass off in the top block — `metaChip` and the parental-guide chips fall back to a
///     plain translucent capsule fill instead of `.glassEffect`. `actionRow`'s BUTTON styles
///     were left alone (none to flatten since D9: they are `.bordered` outright).
///   - 3: both 1 and 2.
///   - 4: leg 3, plus `actionRow`'s buttons swapped `.glass`/`.glassProminent` for
///     `.bordered`/`.borderedProminent` and its `GlassEffectContainer` for a plain `HStack`.
///     **D9 (BUG-206, 2026-10-22): that swap SHIPS** — the bordered row is the only action row now
///     (`prominentActionButtonStyle` / `compactActionButtonStyle` / `actionRow` below), so leg 4
///     reads exactly as leg 3. The value stays accepted because `DetailScrollProbeTests` pins the
///     live-read contract on it and the Developer pane still offers it.
enum DetailScrollAB {
    nonisolated static var leg: Int { UserDefaults.standard.integer(forKey: "debug.detailScrollAB") }
    nonisolated static var dimDisabled: Bool { leg == 1 || leg == 3 || leg == 4 }
    nonisolated static var glassDisabled: Bool { leg == 2 || leg == 3 || leg == 4 }
}

/// H9 (P4 §2.5): the hero button Detail's rail route captured when the rail armed. A reference box
/// held by the route's closures, so the capture writes no view state.
@MainActor
final class DetailRailFocusBox {
    var focus: DetailHeroFocus?
}

/// Full detail screen for a single title, fed by the shared `MetaDetailsRepository`.
/// Constructed from a `MetaPreview` (the card the user focused), then enriched in place as the
/// repository resolves full metadata.
struct DetailView: View {
    let preview: MetaPreview

    /// Not `@EnvironmentObject`: DetailView can be reached outside the tab shell entirely (a Top
    /// Shelf deep link presents it inside `DeepLinkTitleView`'s own standalone `NavigationStack`,
    /// with no tab bar at all), where an `@EnvironmentObject` would crash for want of an ancestor
    /// that injected one. The custom environment key falls back to a harmless, unconnected default
    /// instance in that case — `pushImmersive`/`popImmersive` still balance correctly, they just
    /// don't affect anything since there's no tab bar to hide.
    @Environment(\.tabBarVisibility) private var tabBarVisibility
    /// FEAT-82 (Steven rc9): Poster › Corners = Square squares the action buttons too
    /// (`DetailActionShape`); Rounded and Round keep the capsules.
    @Environment(\.posterStyle) private var posterStyle

    @StateObject private var model: DetailViewModel
    @State private var showStreams = false
    #if DEBUG
    /// W5 item 4: laid-out heights of the action-row buttons by key (see `probeActionHeight`).
    @State private var debugActionHeights: [String: Int] = [:]
    #endif
    /// Hold-Play "Choose Source…" (movies): the next picker presentation skips auto-play and shows
    /// the list. Reset when the cover goes away. Series carry the same flag on `SeriesPlayRoute`.
    @State private var forceManualPlay = false
    @State private var seriesPlay: SeriesPlayRoute?
    /// P5 B22: the post-play More Like This pick, stored while the player covers close and pushed
    /// from the cover's `onDismiss` (never while a cover is still up: the empty-pushed-view EJECT).
    @State private var postPlayPending: MetaPreview?
    @State private var postPlayRoute: TitleRoute?
    /// Episode shuffle sheet (upstream `23b048c3`), opened from the action row's Shuffle button.
    @State private var showShuffleSheet = false
    /// The shuffle pick the sheet asked to play; presented as `seriesPlay` once the sheet is gone
    /// (a full-screen cover can't present while the sheet is still dismissing).
    @State private var pendingShuffleRoute: SeriesPlayRoute?
    /// Trakt comment ids the user has expanded (reveals spoilers / full text).
    @State private var expandedComments: Set<Int64> = []

    /// Tester ask: auto full-screen the hero trailer a few seconds after opening a title.
    @AppStorage("detail_trailer_autoplay") private var trailerAutoplayEnabled: Bool = true
    /// A2.4 (D2): Apple-style's own full-screen auto-play switch; never set = off. Cinematic and
    /// Classic keep `trailerAutoplayEnabled` (`DetailTrailerFullScreenAutoPlay`).
    @AppStorage(DetailSettingsKeys.trailerFullScreenAutoPlay) private var trailerFullScreenAutoPlayStored: Bool?
    private var fullScreenAutoPlayOn: Bool {
        DetailTrailerFullScreenAutoPlay.isOn(layout: detailLayoutChoice, stored: trailerFullScreenAutoPlayStored,
                                             legacy: trailerAutoplayEnabled)
    }
    /// Tester ask: keep the poster visible on the right, backdrop-style, behind the description.
    @AppStorage("detail_poster_backdrop") private var posterBackdropEnabled: Bool = true
    /// UX-4b (tester ask): the muted trailer looping behind the description previously had no
    /// switch at all — only auto-play did. Off = detail pages stay on the still artwork; the
    /// explicit "Watch Trailer" button and auto-play (if enabled) still work.
    @AppStorage("detail_trailer_background") private var backgroundTrailerEnabled: Bool = true
    /// FEAT-8: how long the muted background trailer plays before fading back to the still
    /// backdrop. 0 = play forever (previous, still-default behavior). Mirrors
    /// AppearanceSettingsPane's "Trailer Duration" chip row (same @AppStorage key).
    @AppStorage("detail_trailer_duration") private var trailerDurationSeconds: Int = 0
    /// FEAT-87: Settings › Detail Page › Trailers › Start Delay (`DetailTrailerStartDelay`).
    /// Default keeps the old timing: the background trailer starts when it resolves, auto-play
    /// goes full screen 4 s after that.
    @AppStorage(DetailSettingsKeys.trailerStartDelay) private var trailerStartDelayRaw = DetailTrailerStartDelay.standard.rawValue
    /// FEAT-9: render the five detail action buttons (Play, Watch Trailer, Mark Watched, Add to
    /// Library) as icon-only pills. Mirrors AppearanceSettingsPane's "Icon-Only Detail Buttons"
    /// toggle (same @AppStorage key).
    @AppStorage("detail_action_icons_only") private var actionIconsOnly = false
    /// FEAT-11: whether a full-screen trailer should start with sound instead of muted. Mirrors
    /// PlaybackSettingsPane's "Trailer Sound by Default" toggle (same @AppStorage key) — read here
    /// only to restore the shared `HeroTrailerAudioState` back to this default once a full-screen
    /// trailer is dismissed (see the `.fullScreenCover(item: $model.trailerPlayback` below).
    @AppStorage("trailer_audio_default_on") private var trailerAudioDefaultOn = false
    /// FEAT-35 (D2): Cinematic (default), Classic or (D1) Apple-style. Classic renders today's
    /// `topBlock`, unchanged.
    @AppStorage(DetailSettingsKeys.layout) private var detailLayoutRaw = DetailLayout.cinematic.rawValue
    /// D1: the user's choice; decides the section order and the trailer policy only.
    private var detailLayoutChoice: DetailLayout { DetailLayout.resolve(detailLayoutRaw) }
    /// The visual layout (Apple-style draws Cinematic). Every `detailLayout == .cinematic` check reads this.
    private var detailLayout: DetailLayout { detailLayoutChoice.visualBase }
    /// FEAT-35 section toggle "Ratings" (closes FEAT-28): the Cinematic ratings strip and the meta
    /// line's IMDb ★ (D10). Classic's chips are untouched.
    @AppStorage(DetailSettingsKeys.sectionRatings) private var sectionRatings = true
    /// FEAT-35 section toggles (P1 §H, default ON, both layouts). Episodes has no toggle; About only
    /// exists in Cinematic. A hidden row's stale `detailRowOffsets` entry is harmless: focus can
    /// never be inside it.
    @AppStorage(DetailSettingsKeys.sectionStudioLogos) private var sectionStudioLogos = true
    @AppStorage(DetailSettingsKeys.sectionParentalGuide) private var sectionParentalGuide = true
    @AppStorage(DetailSettingsKeys.sectionCast) private var sectionCast = true
    @AppStorage(DetailSettingsKeys.sectionCollection) private var sectionCollection = true
    @AppStorage(DetailSettingsKeys.sectionTrailers) private var sectionTrailers = true
    @AppStorage(DetailSettingsKeys.sectionMoreLikeThis) private var sectionMoreLikeThis = true
    @AppStorage(DetailSettingsKeys.sectionComments) private var sectionComments = true
    @AppStorage(DetailSettingsKeys.sectionAbout) private var sectionAbout = true
    /// C5 (A1.3): the episode shelf's "Hide Episode Spoilers" setting; the Cinematic hero must not
    /// reveal an episode synopsis the shelf hides.
    @AppStorage(EpisodeSpoilerRules.defaultsKey) private var hideEpisodeSpoilers = false
    /// FEAT-35 (W2-A): the Cinematic hero's laid-out height, for the dim ramp only. Written by a
    /// rare `onGeometryChange` on the hero (rounded, and only when it changes — about once per visit,
    /// the BUG-41 rule), never per scroll frame. Classic never reads it (`DetailDim.rampDistance`
    /// returns 400 there). Starts at the hero's floor.
    @State private var cinematicHeroHeight: CGFloat = DetailCinematicLayout.heroMinimumHeight
    /// FEAT-35 (D3, correction F8): the full-synopsis cover, opened from the Cinematic teaser. Lives
    /// here, not in the hero, because it also pauses the background trailer (`isTrailerActive`).
    @State private var showSynopsisSheet = false
    /// The About section's full show overview (Select on a truncated About), in the same overlay.
    @State private var showAboutOverviewSheet = false
    /// Apple-style: slots held after a section above focus answered empty (`DetailSlotHold`).
    @State private var slotHold = DetailSlotHoldBox()
    /// BUG-244: the content sections that are one focus stop each because nothing focusable follows
    /// them (`DetailTrailingFocus`); written once per body pass, never invalidates.
    @State private var tailStopBox = DetailTailStopBox()
    /// Review finding A: the Cast cards (with a person link) a `LazyHStack` has built right now, for
    /// the hand-off's target. A reference box: written from `onAppear`/`onDisappear`, never invalidates.
    @State private var realizedCastKeys = DetailRealizedKeysBox()
    /// Review finding A: bumped after a hand-off attempt so the page re-evaluates once more and the
    /// held stop is released (`resolve` drops it on the pass after the hand-off) even when no focus
    /// change follows (the target card was not built). Read once in `body`, so its write is what re-runs the page.
    @State private var tailHandoffTick = 0
    /// Review round 2 (finding 1): the Cast row's horizontal position. A reference box behind a custom
    /// `Binding` (the user's own scrolling writes the box, never this view's body); a programmatic
    /// scroll writes the box and bumps `tailScrollTick`, whose body pass hands the new position to the
    /// ScrollView.
    @State private var castRailBox = DetailRailPositionBox()
    /// Bumped by each scroll attempt of a held Cast stop; `.task(id:)` below waits ~0.4 s (cancelled
    /// with the view, so nothing outlives it) and then re-runs the hand-off check via `tailHandoffTick`.
    @State private var tailScrollTick = 0
    /// Review finding B: what `model.meta` yields that the focus facts and the section availability
    /// read on every body pass (credit cards, studio logos, trailer split, "has any" flags), rebuilt
    /// only when the meta object or an input changes. A reference box: never invalidates.
    @State private var metaDerived = DetailMetaDerivedBox()
    #if DEBUG
    /// `-debug.detailCastIdsDelay <seconds>`: Cast & Crew shows without TMDB ids until the delay has
    /// passed (a late enrichment), so the UI leg can land on the names-only Cast stop first.
    @State private var debugCastIdsReleased = UserDefaults.standard.double(forKey: "debug.detailCastIdsDelay") <= 0
    #endif
    /// FEAT-35 Start Over (movies): the next stream-picker presentation starts from 0. Reset when
    /// the cover goes away, like `forceManualPlay`. Series carry it on `SeriesPlayRoute`.
    @State private var startOverMovie = false
    /// FEAT-82 (Batch P): Play's measured padded label and whole button, from which the equal
    /// square icon buttons are cut when Poster > Corners = Square (side = the button's height, the
    /// style's insets = button minus label; `DetailActionSquare.labelSize`). Whole points, written
    /// only on change (BUG-41).
    @State private var playLabelSize: CGSize = .zero
    @State private var playButtonSize: CGSize = .zero
    /// The tallest icon-only secondary's padded label (whole points, grows only). With Corners =
    /// Rounded or Round, Play and every secondary take this as their label's minimum height so
    /// the capsules and circles stand equally tall (`DetailActionSquare.matchedLabelHeight`).
    @State private var secondaryLabelHeight: CGFloat = 0

    /// FEAT-8: true once `trailerDurationSeconds` has elapsed for the current background trailer —
    /// fades the background player back out to the still backdrop without ever touching
    /// `model.trailerVideoURL` (that still gates the "Watch Trailer" button). Reset per detail visit.
    @State private var backgroundTrailerStopped = false
    @State private var trailerDurationTask: Task<Void, Never>?
    /// FEAT-87: the Start Delay timer fired on this page. Page lifetime, like the two flags below.
    @State private var trailerStartDelayElapsed = false
    /// FEAT-87: a pushed page has returned to this one (set by `onDisappear`; sheets keep the
    /// page on screen, so they don't set it). A return never waits again: no background hold, and
    /// auto-play is back on Default's 4 s.
    @State private var trailerStartDelayReturned = false
    /// FEAT-87: the delay this page latched on its first appearance, and when. Nil until then.
    /// Never the live key: changing the setting on another tab must not reshape an open page.
    @State private var trailerStartDelayLatched: DetailTrailerStartDelay?
    @State private var trailerStartDelayOpenedAt: Date?
    @State private var trailerStartDelayTask: Task<Void, Never>?

    /// UX-6: 0...0.85 darkening applied over the whole backdrop/poster/trailer stack as the user
    /// scrolls the description down, computed once inside `.onScrollGeometryChange`'s `of:` so it
    /// stops firing once fully saturated. BUG-41: lives in `ScrollDimModel` (a tiny
    /// `ObservableObject`), not a plain `@State` on `DetailView` — see that type's doc comment for
    /// why the indirection matters for scroll smoothness.
    // `@State`, not `@StateObject`: holding the model must not subscribe DetailView's whole body to
    // every dim step and scroll latch flip. Only `ScrollDimOverlay` and `DetailTopScrim` observe it.
    @State private var dimModel = ScrollDimModel()

    /// BUG-41: hysteresis latch on `dimModel.value` — true once it reaches 0.80, false again once
    /// it drops below 0.55 (scrolling back up). Gates the hero-trailer `AVPlayerLayer` mount at
    /// `trailerLayerVisible` below: at 0.80 of a ramp that saturates at 0.85 the trailer is
    /// effectively invisible, so tearing it down stops it (and the glass chips re-sampling it) from
    /// doing real GPU work for nothing; the reveal gate already handles the "no restart glitch on
    /// remount" problem this reintroduces (`TrailerHeroPlayer`'s own attach/reveal machinery).
    ///
    /// Codex r3 (P2): the thresholds were 0.5 / 0.3. That dismounted a MOVING trailer and swapped
    /// in the static backdrop while the scrim was only ~59% of the way to its ceiling, so the swap
    /// was plainly visible, and remounting at 0.3 restarted it just as visibly. The BUG-41 saving
    /// was never "stop at half dim", it was "stop once nobody can see it", which 0.80 delivers with
    /// the same GPU relief. 0.80 and 0.55 are 5 quantization steps apart (the ramp is quantized to
    /// 0.05), comfortably past the 4-step minimum, so a scroll parked on the boundary cannot flap.
    /// A gap between the two thresholds (not one shared value) is what avoids that flapping, and it
    /// is deliberately NOT derived inline from `dimModel.value` on every read, which would
    /// re-evaluate `body` on every 0.05 step instead of only the two times this actually flips.
    @State private var trailerDimmedOut = false

    /// BUG-41 item 6 device diagnostic — see `HitchCounter`'s doc comment.
    @StateObject private var hitchCounter = HitchCounter()

    /// One-shot per detail visit — never re-fires after the auto-played trailer is dismissed.
    @State private var didAutoPlayTrailer = false
    /// Set the moment the user swipes/moves focus at all (see `onMoveCommand` below); cancels the
    /// pending auto-play so it never yanks focus away from someone who's already exploring the page.
    @State private var userInteracted = false
    /// BUG-153: see `trailerMountCandidate`.
    @State private var trailerMounted = false
    /// BUG-130 way back: this Detail visit's identity for the trailer hand-off. Created with the
    /// page, so the cover's return position can only reach THIS visit's hero (a reopened title is a
    /// new page with a new token).
    @State private var trailerVisitID = UUID()
    @State private var pageScrolling = false
    /// Review r3 #4: the late Play claim only applies while the page is still settling. A Select on
    /// Watched/Library is not a move command, so a claim that fired after add-ons finished loading
    /// could pull focus away from where the user is working.
    @State private var detailAppearedAt = Date()
    @State private var autoPlayTrailerTask: Task<Void, Never>?
    /// True only while the CURRENT `trailerPlayback` presentation was kicked off by the auto-play
    /// timer (not the explicit "Watch Trailer" button or a "Trailers & Extras" row item) — gates the
    /// "Press Back to exit" hint so it only shows for the surprise entry, not a deliberate tap.
    @State private var trailerPlaybackIsAutoPlay = false
    /// FEAT-32: the bridge between this page and the full-screen trailer (see `TrailerBridge.swift`).
    /// `model.trailerPlayback` is the REQUEST (set by Watch Trailer, auto-play and the extras row,
    /// and what the rest of this view gates on); `presentedTrailer` is what the cover shows, and it
    /// is set only once the leaving choreography has run. Tearing the two apart is the whole change:
    /// nothing else about the request path moved.
    @State private var bridgePhase: TrailerBridgePhase = .idle
    @State private var presentedTrailer: TrailerPlaybackItem?
    @State private var bridgeTask: Task<Void, Never>?
    /// True from the moment the cover is handed an item until its `onDismiss`. Decides who settles
    /// the return: `onDismiss` when a cover was up (so the enlarged still is what its dismissal
    /// reveals), the request's own withdrawal otherwise.
    @State private var bridgeCoverPresented = false
    /// `debug_bridge` probe: every phase the bridge passed through this visit, e.g.
    /// `idle>leaving>playing>returning>idle`. test51 reads it after the settle.
    @State private var bridgeTrace = TrailerBridgePhase.idle.label
    /// Which cast card holds focus — feeds `cardFocusButtonStyle(stillFocused:)`'s generic
    /// still ring in no-zoom mode (CastCard has no border treatment of its own; Codex
    /// 2026-08-29 rounds 3-4).
    /// A4.4: keyed by `DetailCreditItem.key` (stable across reloads), no longer the card's index.
    @FocusState private var focusedCastKey: String?
    /// BUG-111: which company/studio chip holds focus — mirrors the cast row's focus state.
    /// `CompanyChip` has no border treatment of its own either, so it reads this same row-owned
    /// `FocusState` for its `stillFocused`/ring/lift truth instead of installing a second
    /// `.focused` binding of its own (the same collision `focusedFolderId` avoids — see
    /// `cardFocusButtonStyle`'s doc comment).
    @FocusState private var focusedCompanyIndex: Int?
    /// BUG-187: the last card focus held in Cast / Studios / Collection / More Like This, for the
    /// fallback restore after a pop (`DetailFocusMemory`). A reference box: writes never invalidate.
    @State private var focusMemory = DetailFocusMemory()
    /// BUG-194 (Batch P): the row and card of a live pop restore (Back from a biography, a More Like
    /// This title or a collection). While set, the engine's stray landings (Play, the hero) do not
    /// move the page: the forced rungs' request lands the card when the pop transition ends, the
    /// engine's late restoration then lands on Play (the only default candidate), and the gate
    /// re-grabs the card at once (`DetailPopGate.Decision.regrab`). Ended on viewer input or when
    /// the request retires (1.3 s). Only the row and key are view state; the counters, the clock
    /// stamps and the held change live in `focusMemory` so they never re-evaluate the body.
    @State private var popRestoreRow: DetailRowID?
    @State private var popRestoreKey: String?
    /// BUG-187: the restore rung handed to the rows that own their `FocusState` (Collection, More
    /// Like This). Changes only during a restore.
    @State private var detailFocusRestore = DetailFocusRestoreRequest.none
    /// BUG-187: the `debug_detail_focus` probe's card key; written only under `DetailFocusProbe`.
    @State private var detailFocusProbeKey = "-"
    /// BUG-108: read here only to order the focused cast avatar above its neighbours — see
    /// `liftedCastZIndex`. The avatar's own treatments read the same keys inside `CastCard`.
    @AppStorage("no_zoom_on_focus") private var noZoomOnFocus = false
    @AppStorage("accent_focus_ring") private var accentFocusRing = false

    /// BUG-108: ring mode's lift is SwiftUI's own scale, so the raised avatar's platter+shadow can
    /// draw under its unfocused neighbours. On the `LazyHStack`'s child, not inside the label.
    private func liftedCastZIndex(_ key: String) -> Double {
        let raises = CardFocusMode.resolve(accentFocusRing: accentFocusRing,
                                           noZoomOnFocus: noZoomOnFocus).raisesFocusedCard
        return raises && focusedCastKey == key ? 1 : 0
    }
    /// BUG-111: `liftedCastZIndex`'s twin for the company/studio row. BUG-200: read off the chip's
    /// own lift (`PlainLabelRing.smallLabelLift`), which is SwiftUI's scale in the default cell too.
    private func liftedCompanyZIndex(_ index: Int) -> Double {
        let raises = PlainLabelRing.smallLabelLift(accentFocusRing: accentFocusRing,
                                                   noZoomOnFocus: noZoomOnFocus).raisesFocusedCard
        return raises && focusedCompanyIndex == index ? 1 : 0
    }
    /// BUG-96 (beta.18): which detail row focus is inside, if any — see `DetailRowAnchor`.
    /// Codex P2 review finding (BUG-99 follow-up, round 2): `.comments` is now a TRACKED row
    /// (`commentsSection` carries `.detailRowAnchored(.comments, …)` below) like every other row
    /// past the top block, so this reports `.comments` — never nil — while focus is inside it. A
    /// round-1 fix added a separate `lastKnownRow` state field to tell "focus is nil because it's
    /// in the top block" apart from "focus is nil because it's in Comments"; tracking Comments here
    /// retires that field entirely — `onChange(of: focusedRow)`'s own `old` parameter is already
    /// the row that lost focus, real or nil, with no separate bookkeeping needed.
    @FocusState private var focusedRow: DetailRowID?
    /// FEAT-35: lets `.defaultFocus` land on Play/Resume (the Cinematic teaser above it can be
    /// focusable). Bound on both Play buttons in `actionRow`.
    @FocusState private var heroFocus: DetailHeroFocus?
    /// FEAT-35: true while focus is anywhere inside the Cinematic hero (read by the hero-return
    /// scroll in W2-A, so a focus loss to a push or cover never scrolls the page).
    @FocusState private var heroHasFocus: Bool
    /// Review r1 #2: one-shot latch for the late Play claim (`claimLatePlayFocusIfNeeded`).
    @State private var didClaimLatePlayFocus = false
    /// Review r2 #1: a late Play claim is in flight; it latches (`didClaimLatePlayFocus`) only when
    /// `onChange(of: heroFocus)` sees focus arrive on Play.
    @State private var latePlayClaimPending = false
    /// Review r1 #2: focus moved between two hero targets this visit. `onMoveCommand` only sees
    /// moves the focus engine did not consume, so a press from Watched to Library never sets
    /// `userInteracted`; this catches it.
    @State private var userMovedInHero = false
    /// A2: the rows' edge-fade margins as the host sets them; the page adds its wider side inset.
    @Environment(\.rowEdgeMargins) private var rowEdgeMargins
    /// D: the rail's extra leading safe area, added back by Apple-style's bezel-measured inset.
    @Environment(\.railLeadingInset) private var railLeadingInset
    /// BUG-96 (Codex r1 P2): the anchor scroll is not animated under Reduce Motion.
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// BUG-96: each row's top in the scroll content's coordinate space (layout-only changes).
    @State private var detailRowOffsets: [DetailRowID: CGFloat] = [:]
    /// D-3: each row's height, same cadence as `detailRowOffsets`; with it the hero-exit observer
    /// knows where each row's lead sits against the compact logo's band (`DetailCompactLogoBand`).
    @State private var detailRowHeights: [DetailRowID: CGFloat] = [:]
    /// BUG-96: the vertical scroll view's position, driven the way Home's corrector drives its rows.
    @State private var detailScrollPosition = ScrollPosition()
    /// BUG-96: the pending anchor move; a newer focus change cancels the previous one.
    @State private var detailAnchorTask: Task<Void, Never>?
    /// BUG-96: which row the last anchor pass rested, and where. A later layout change that moves
    /// the focused row (cast photos landing, a parental-guide row inserting above) shifts that
    /// row's top away from here, and the focus engine re-reveals the moved card;
    /// `.onChange(of: detailRowOffsets)` re-anchors once on that signal — a layout-settled
    /// trigger, never a polling loop. Codex P2 review finding (BUG-99 follow-up): ownership is now
    /// per ROW, not just a top — the old bare `CGFloat?` compared the new focused row's top against
    /// whatever the PREVIOUS row's anchor pass had left here, so a relayout within 350 ms of a
    /// focus change could anchor a row that was deliberately left `.free`. Cleared at the top of
    /// `.onChange(of: focusedRow)` on every change; set only by `anchorPass`, for the row it
    /// anchored. The relayout pass below only fires when `lastAnchored?.row == focusedRow`.
    @State private var lastAnchored: (row: DetailRowID, top: CGFloat)?

    init(preview: MetaPreview) {
        self.preview = preview
        _model = StateObject(wrappedValue: DetailViewModel(preview: preview))
    }

    /// BUG-41 measurement probe: counts `DetailView.body` evaluations so the main session can
    /// compare before/after this fix. Logs every 10th eval (not every single one) to stay cheap
    /// while still grep-able: `log show --predicate 'eventMessage contains "BUG41"'`. Gated by
    /// `DetailScrollProbe.enabled` rather than `#if DEBUG` — see that enum's doc comment: testers
    /// run release sideloads, so a compile-time gate would stop measuring on exactly the builds
    /// that reproduce the reported choppiness.
    static var bodyEvalCount = 0
    static func logBodyEval() {
        guard DetailScrollProbe.enabled else { return }
        bodyEvalCount += 1
        if bodyEvalCount % 10 == 0 {
            NSLog("[BUG41] detailBodyEval=%d", bodyEvalCount)
        }
    }

    /// P5 B22: runs from the player covers' `onDismiss`, so the push happens after the cover is gone.
    private func openPostPlayPick() {
        guard let pick = postPlayPending else { return }
        postPlayPending = nil
        postPlayRoute = TitleRoute(preview: pick)
    }

    /// FEAT-60: focus is in the rows and no trailer bridge is running — the `inRows` half of the
    /// compact logo's visibility (the D-3 probe reads it too).
    private var compactLogoInRows: Bool { focusedRow != nil && bridgePhase == .idle }

    /// D-3 (review P3-3): only Cinematic has a compact logo, so only Cinematic rows report heights.
    private var compactLogoRowHeights: Binding<[DetailRowID: CGFloat]>? {
        detailLayout == .cinematic ? $detailRowHeights : nil
    }

    /// D-3: the rows' content-space frames for `DetailCompactLogoBand`, read at rest
    /// (`settleCompactLogoBand`). Both maps change on layout only.
    /// Cinematic only (Classic has no compact logo). A row that leaves the hierarchy drops its
    /// height (`DetailRowAnchored`, review P3-2), so only rendered rows reach the band.
    private var compactLogoBandRows: [DetailCompactLogoBand.Row] {
        guard detailLayout == .cinematic else { return [] }
        // Sorted so the `.onChange` below compares like with like (dictionary order can shift).
        return detailRowOffsets.compactMap { id, top in
            detailRowHeights[id].map { DetailCompactLogoBand.Row(top: top, height: $0) }
        }.sorted { $0.top < $1.top }
    }

    /// D-3 (review P2-1): decides the compact logo's band from the rows and the resting content
    /// offset (`lastContentOffset`, the plain per-frame field). Called on the scroll latch's false
    /// edge, on a layout change while still, and on a still hero edge — never per frame.
    private func settleCompactLogoBand() {
        let blocked = DetailCompactLogoBand.bandAtRest(heroGone: dimModel.heroGone, rows: compactLogoBandRows,
                                                       contentOffset: dimModel.lastContentOffset)
        if dimModel.logoBandBlocked != blocked { dimModel.logoBandBlocked = blocked }
    }

    var body: some View {
        // BUG-41 measurement probe, gated at runtime by `DetailScrollProbe.enabled` (see above).
        let _ = Self.logBodyEval()
        // Review finding B: the focus facts are built once per pass and shared by the sections block
        // and the hand-off `onChange` below.
        let facts = detailFocusFacts
        let _ = tailHandoffTick   // read so the hand-off's write re-runs this body (the stop's release pass)
        ZStack(alignment: .topLeading) {
            backdropImage
                // FEAT-32: the still lands enlarged when the trailer cover goes and settles to 1.
                .scaleEffect(TrailerBridgeChoreography.backdropScale(bridgePhase))
                .animation(TrailerBridgeChoreography.backdropAnimation(to: bridgePhase), value: bridgePhase)
            if showPosterBackdrop {
                posterBackdropLayer
                    .transition(.opacity)
            }
            // Tear the trailer's libmpv instance down while the stream player (also libmpv) is open,
            // so two GPU/Vulkan contexts never render at once; it resumes when the player dismisses.
            // Also pause it while a full-screen trailer plays (no doubled decode/audio). BUG-41: also
            // torn down once `trailerDimmedOut` — it's fully hidden under the UX-6 scrim by then, so
            // there's no visible loss, only GPU/decode work saved (and one fewer surface for the
            // glass chips above to re-sample every frame).
            if trailerLayerVisible, let trailer = model.trailerVideoURL {
                // UX-9: the zoom that hides the letterbox bars baked into our YouTube encodes is
                // measured per stream and applied to the player layer itself now
                // (`TrailerLetterboxProbe`, floor `TrailerHeroPlayer.parityZoom`) — no
                // `.scaleEffect` here any more. Full-screen and already ignoring the safe area, so
                // the overscale just pushes the bars past the screen edges — the screen bounds
                // themselves do the clipping. The failure report is ignored: Detail has one hero
                // trailer and no negative cache to scope (that's the inline card's problem).
                TrailerHeroPlayer(urlString: trailer, onFailure: { _ in model.trailerFailed() },
                                  zoomKey: model.trailerZoomKey, videoId: model.trailerVideoId,
                                  surfaceTag: "detail-bg", visitID: trailerVisitID)
                    .ignoresSafeArea()
                    .transition(.opacity)
            }
            // FEAT-35: each layout has its own scrim. Written out at both call sites (here and the
            // trailer cover's copy) so the two always compose the same way (Codex r3 rule).
            if detailLayout == .cinematic {
                cinematicScrimOverlay(posterBackdropVisible: showPosterBackdrop)
            } else {
                scrimOverlay(posterBackdropVisible: showPosterBackdrop)
            }
            // UX-6/BUG-41: the dim overlay + its debug Text live in `ScrollDimOverlay`, the sole
            // observer of `dimModel` — see that type's doc comment for why.
            ScrollDimOverlay(model: dimModel, trailerActive: trailerLayerVisible, glassFlat: chipGlassFlat,
                             compactLogoInRows: compactLogoInRows && detailLayout == .cinematic
                                 && !DetailBug153Knobs.noCompactLogo)
            // FEAT-32: the hero dims to black under the fading chrome before the cover presents, so
            // the trailer cuts in from black. Cleared with no animation on return (hard cut to the
            // still, as in Nuvio), the settle above does the rest.
            Color.black
                .opacity(TrailerBridgeChoreography.blackout(bridgePhase))
                .ignoresSafeArea()
                .allowsHitTesting(false)
                .animation(TrailerBridgeChoreography.blackoutAnimation(to: bridgePhase), value: bridgePhase)
            ScrollView(.vertical) {
                VStack(alignment: .leading, spacing: Theme.Spacing.lg + Theme.Spacing.sm) {
                    let availability = sectionAvailability
                    // Apple-style: a reserved slot whose data answered empty stays while focus is
                    // below it (`DetailSlotHold`).
                    let held = resolveSlotHold(availability)
                    heroBlock
                    // A2: one typed, ordered list per layout (`DetailSectionOrder`). BUG-96: every
                    // row below the top block is anchored inside `detailSection(_:pending:)` — see
                    // `DetailRowAnchor`.
                    let sections = orderedSections(availability)
                    // BUG-244: sections after the last focus stop become one stop each, so Down
                    // reaches (and scrolls to) the end of the page.
                    let pendingOrHeld = Set(sections.filter { availability.state($0) == .pending }).union(held.keys)
                    let tailStops = tailStopBox.resolve(
                        sections: sections,
                        contentless: pendingOrHeld.union(sections.filter {
                            DetailTrailingFocus.kind(of: $0, facts: facts) == .contentless
                        }),
                        focused: DetailSection.section(for: focusedRow),
                        hasOwnStop: { DetailTrailingFocus.kind(of: $0, facts: facts) == .focusable },
                        linkFocused: { section in
                            switch section {
                            case .castAndCrew: return focusedCastKey != nil
                            case .companies: return focusedCompanyIndex != nil
                            default: return false
                            }
                        },
                        targetRealized: { section in
                            // Only the Cast row's cards are built lazily; a studio chip row hands off by index.
                            guard section == .castAndCrew else { return true }
                            let cards = derivedMeta().credits.map { (key: $0.key, hasLink: $0.tmdbId != nil) }
                            // A first link among the opening cards is built by the next main-queue turn (the
                            // hand-off runs then, as before); only a later one needs the row scrolled to it.
                            if let first = DetailTrailingFocus.firstLinkIndex(cards: cards), first <= 2 { return true }
                            return DetailTrailingFocus.handoffTarget(cards: cards, realized: realizedCastKeys.keys) != nil
                        })
                    ForEach(sections, id: \.self) { section in
                        detailSection(section, pending: availability.state(section) == .pending,
                                      heldHeight: held[section], tailStop: tailStops.contains(section))
                    }
                }
                // A2/D: the side insets per layout (`DetailGeometry.pageInsets`): Cinematic and
                // Classic 60 inside the safe area, Apple-style 80 from the bezel. Top and bottom keep
                // `Theme.Spacing.screen`.
                .padding(EdgeInsets(top: Theme.Spacing.screen, leading: pageInsets.leading,
                                    bottom: Theme.Spacing.screen, trailing: pageInsets.trailing))
                // The rows' edge fade measures from their frame to the bezel.
                .environment(\.rowEdgeMargins, pageRowEdgeMargins)
                .frame(maxWidth: .infinity, alignment: .leading)
                .coordinateSpace(name: DetailRowAnchor.contentSpace)
            }
            // D: Apple-style's content spans the bezels (halos and shelves unclipped) and pads
            // itself from them; Cinematic and Classic stay inside the safe area (empty edge set).
            .ignoresSafeArea(edges: pageInsets.ignoresSideSafeArea ? .horizontal : [])
            .scrollPosition($detailScrollPosition)
            // BUG-178 (Steven rc7: scrolling back up, "the shadow that appears going down moves up
            // with" the page): the tvOS 26 system top scroll-edge effect draws its own soft shadow
            // under the top edge while content sits under it, and it follows the content. Home
            // already opts out (`.scrollEdgeEffectStyle(.hard, for: .top)`); Detail has its own
            // fixed scrim (`DetailTopScrim`), so the system one is hidden here. A/B:
            // `-debug.detailEdgeEffectShown YES` puts it back.
            .scrollEdgeEffectHidden(!DetailDim.edgeEffectShown, for: .top)
            // BUG-96: fades whatever of the previous row sits above the anchored rest.
            .overlay(alignment: .top) {
                DetailTopScrim(model: dimModel, spansBezels: pageInsets.ignoresSideSafeArea,
                               compactLogoInRows: detailLayout == .cinematic && !DetailBug153Knobs.noCompactLogo
                                   ? compactLogoInRows : nil)
            }
            // FEAT-60 (Steven rc3, the Apple TV app and Fusion): once focus leaves the Cinematic
            // hero, a small title logo fades in at the top so the page still names what it is.
            .overlay(alignment: .top) {
                if detailLayout == .cinematic, !DetailBug153Knobs.noCompactLogo {
                    DetailCompactLogo(title: title, logoUrl: logoUrl, model: dimModel,
                                      inRows: compactLogoInRows,
                                      reduceMotion: reduceMotion)
                }
            }
            // BUG-96/BUG-99: a focus change is decided by DIRECTION first — see
            // `DetailRowAnchor.Direction`/`decision` and that type's doc comment for the tester
            // reports behind the split. UP always anchors the focused row's top at
            // `DetailRowAnchor.topInset`, exactly as every row did before BUG-99: rc5
            // (u/mrStevenx3) reported the first shipped design waited for the engine's own reveal
            // to FINISH, then slid the row to rest — a visible two-step move on every press. The
            // fix BLENDS: arm a flag here, remember the offset the page is at right now, and let
            // the scroll-geometry handler below fire the anchor pass the instant it sees the
            // engine actually start moving the page, so the two read as one motion, with a short
            // fallback timer for the case where the engine never moves the page at all (the
            // focused card was already fully visible).
            //
            // DOWN does not blend or anchor by default any more (rc6, BUG-99): once the blend fix
            // made one Down press one motion, the row still rested at the anchor every time, which
            // pushed the title, synopsis, buttons and meta fully off screen on the very FIRST Down
            // off the header — official Nuvio's Down instead reveals the next section at the
            // BOTTOM of the screen, description still visible (the engine's own minimal reveal).
            // Christian's call 2026-09-08: keep that minimal reveal on Down, and only pull the row
            // up to `screenRest` when it would otherwise leave the header straddling the top scrim
            // — the ORIGINAL BUG-96 photo, not the two-step motion the blend fix already solved.
            // BUG-244 (round 1): a stop that held focus when its section gained focus targets hands
            // focus to a link in the update that removed it.
            .onChange(of: facts) { _, _ in performTailHandoff() }
            // Review round 2 (finding 1): the check that follows a scroll attempt (and the release pass
            // after an assign) re-runs the hand-off; `takeAction` makes it once per body pass.
            .onChange(of: tailHandoffTick) { _, _ in performTailHandoff() }
            .task(id: tailScrollTick) {
                guard tailScrollTick > 0 else { return }
                do { try await Task.sleep(nanoseconds: 400_000_000) } catch { return }
                tailHandoffTick &+= 1
            }
            .onChange(of: focusedRow) { old, row in
                // BUG-194 (Batch P): during a live pop restore the engine's stray first landing must
                // not move the page (the "up, then down onto the card" Steven filmed). Decided by
                // the ROW the engine lands on, never by timestamps (Batch N's lesson): a landing on the remembered
                // row is the one move; anything else holds until the rung lands it or the viewer
                // presses, and the request's own retire ends it regardless.
                if let liveRow = popRestoreRow, let liveKey = popRestoreKey {
                    let now = ProcessInfo.processInfo.systemUptime
                    let clock = ViewerInputClock.shared
                    // Row only (review r1 P3-1): the rung puts the right card on the row; a landing
                    // on the remembered row is the one move whatever card it hit. The restore ends
                    // on viewer input or at the request's retire (1.3 s), never on a landed window
                    // (review r1 P3-2: that window could not elapse before the retire).
                    // The move count, the decision and its bookkeeping (stray clock, held change,
                    // re-grab budget) are `DetailFocusMemory.report`, shared with the tests (r3 P3-3).
                    switch focusMemory.report(row: row, old: old, target: (liveRow, liveKey),
                                              viewerInput: clock.hasInput(since: focusMemory.popStartedAt),
                                              clockLive: clock.isLive, at: now) {
                    case .release:
                        endPopRestore(reason: "viewer")
                    case .landed:
                        logPopLanding(row: liveRow, key: liveKey, now: now)
                    case .hold:
                        logPopStray(to: row, now: now, regrab: false)
                        return
                    case .regrab:
                        // BUG-194 (Steven rc11): the engine's late restoration put focus on its
                        // default candidate (Play) right after the card landed. Same hold as above,
                        // and the card is taken back now instead of at the 0.8 s free rung.
                        logPopStray(to: row, now: now, regrab: true)
                        regrabPopTarget(row: liveRow, key: liveKey)
                        return
                    }
                }
                handleFocusRowChange(old: old, new: row)
            }
            // Codex BUG-96 r1 (P2): a correction must not land on a page that is leaving or
            // under the trailer cover's 0.6 s leave transition.
            .onChange(of: bridgePhase) { _, phase in
                if phase != .idle {
                    detailAnchorTask?.cancel(); detailAnchorTask = nil
                    dimModel.awaitingRevealRow = nil
                    dimModel.awaitingRevealNote = nil
                    dimModel.awaitingHeroReturn = false
                }
            }
            .onDisappear {
                detailAnchorTask?.cancel(); detailAnchorTask = nil
                dimModel.awaitingRevealRow = nil
                dimModel.awaitingRevealNote = nil
                dimModel.awaitingHeroReturn = false
            }
            // BUG-96 (fixture step 5): late layout under the focused row moved it 470 pt after the
            // pass and the engine re-revealed the card. Re-anchor once per layout change, debounced.
            // Codex P2 review finding (BUG-99 follow-up): gated on `lastAnchored?.row ==
            // focusedRow`, not just `lastAnchored != nil` — the old bare `CGFloat?` compared the
            // newly-focused row's top against whatever the PREVIOUS row's anchor pass had left
            // there, so a relayout within 350 ms of a focus change (`lastAnchoredRowTop` still
            // held the old row's rest) could anchor a row that was deliberately left `.free`. Per
            // row ownership fixes that: a free row's later layout shift never gets pulled up into
            // an anchor it was deliberately left without, and a stale prior row's rest can never be
            // mistaken for the current row's.
            .onChange(of: detailRowOffsets) { _, offsets in
                guard let row = focusedRow, bridgePhase == .idle,
                      let top = offsets[row], let last = lastAnchored, last.row == row,
                      abs(top - last.top) > DetailRowAnchor.verifyTolerance else { return }
                detailAnchorTask?.cancel()
                detailAnchorTask = Task { @MainActor in
                    try? await Task.sleep(nanoseconds: 250_000_000)
                    guard anchorPass(row, note: "relayout") else { return }
                    try? await Task.sleep(nanoseconds: 350_000_000)
                    if !Task.isCancelled, DetailScrollProbe.enabled { dimModel.scrollGeoNote = dimModel.geometrySample }
                }
            }
            // FEAT-32: the chrome fades out ahead of the dim on the way in, and waits for the
            // backdrop settle on the way back.
            .opacity(TrailerBridgeChoreography.chromeOpacity(bridgePhase))
            .animation(TrailerBridgeChoreography.chromeAnimation(to: bridgePhase), value: bridgePhase)
            // Off the accessibility tree while invisible, so test51's "chrome is back" check reads
            // visibility, not mere existence (the tvOS 27 runtime never reports focus).
            .accessibilityHidden(bridgePhase != .idle)
            // FEAT-60: the compact logo waits for the whole hero, action row included, to leave.
            // The first Down only reveals the next row (BUG-99), which leaves the dimmed action row
            // at the top, so the dim ceiling alone was too early (device pass 2026-10-18).
            // D-3 (review P2-1): `heroGone` stays live here; the band itself is decided at rest
            // (`settleCompactLogoBand`), so this observer only hands the hero edge over.
            .onScrollGeometryChange(for: Bool.self, of: { [isCinematic = detailLayout == .cinematic,
                                                           heroHeight = cinematicHeroHeight] geo in
                guard isCinematic, heroHeight > 0 else { return false }
                return DetailDim.scrolledDistance(layout: .cinematic, contentOffset: geo.contentOffset.y,
                                                  contentInsetTop: geo.contentInsets.top)
                    >= heroHeight + geo.contentInsets.top + DetailCompactLogo.heroClearance
            }, action: { _, gone in
                dimModel.heroGone = gone
                // Review P3-b: never decided here — `isScrolling`/`lastContentOffset` can be a frame
                // stale when this runs first (instant jumps: Reduce Motion, pop restore). Past the
                // hero the band holds blocked; the latch edge or a layout change decides it.
                let band = DetailCompactLogoBand.bandOnHeroEdge(heroGone: gone)
                if dimModel.logoBandBlocked != band { dimModel.logoBandBlocked = band }
            })
            // D-3: a row's layout moved while the page is still (late rows, cast photos): re-decide.
            // Mid-glide the rest edge below decides instead. Review P3-c: not while focus is off the
            // page (a push or cover drops the row heights, which would read clear) or while a Down
            // settle is pending (P3-a).
            .onChange(of: compactLogoBandRows) { _, _ in
                if DetailCompactLogoBand.settlesOnLayout(scrolling: dimModel.isScrolling, focusInRows: focusedRow != nil,
                                                         downSettlePending: dimModel.downSettlePending != nil) {
                    settleCompactLogoBand()
                }
            }
            // UX-6: final darkening value computed here (not in `action:`) so saturated scrolling
            // stops firing state updates once fully dark.
            .onScrollGeometryChange(for: Double.self, of: { [dimLayout = detailLayout,
                                                              dimRamp = DetailDim.rampDistance(layout: detailLayout, heroHeight: cinematicHeroHeight,
                                                                                     hasChipRow: sectionRows.first == .companies)] geo in
                // P-2b (BUG-41 attribution knob): leg 1/3 disables the dim outright by pinning
                // this closure's result to a constant, so `action:` fires once with 0 and never
                // again — see `DetailScrollAB`'s doc comment.
                guard !DetailScrollAB.dimDisabled else { return 0 }
                // 0 → 0.85 over the first ~400pt of scroll. Device pass (2026-08-01): the
                // original 0.35 ceiling was invisible over a bright playing trailer on a real
                // TV — the reporter's ask (and upstream's cinematic mode) is a near-black dim
                // once the description scrolls up. Sim-verified via debug_ux6 (test17).
                //
                // FEAT-35 (W2-A): the ramp distance and the scrolled distance come from `DetailDim`.
                // Classic is today's formula exactly (400 pt, `offset − inset`); Cinematic ramps over
                // the hero's height measured from the real top, so it saturates as the hero leaves
                // (see `DetailDim.scrolledDistance`). Same clamp and 0.05 quantisation as before.
                let scrolled = DetailDim.scrolledDistance(layout: dimLayout, contentOffset: geo.contentOffset.y,
                                                          contentInsetTop: geo.contentInsets.top)
                let raw = min(max(Double(scrolled / dimRamp), 0), 1) * 0.85
                // BUG-41: quantized to the nearest 0.05 (was 0.01) — `onScrollGeometryChange`
                // only calls `action:` when the mapped value actually *changes*, so coarsening the
                // step cuts the write rate from ~85 possible values over the 400pt ramp down to
                // ~17, roughly 5x fewer SwiftUI invalidations. P-2c (device revival, 2026-08-23):
                // 0.01 alone was fine-grained enough to read as smooth without help, but 0.05 alone
                // visibly steps — paired with `ScrollDimOverlay`'s
                // `.animation(.linear(duration: 0.12), value:)` below, which interpolates between
                // steps in Core Animation's render server instead of SwiftUI stepping the opacity
                // directly, 0.05 reads as smooth again while writing far less.
                return (raw * 20).rounded() / 20
            }, action: { _, newValue in
                dimModel.value = newValue
            })
            // UX-6 device-verify probe: raw offset/inset so `log show` proves whether tvOS
            // focus-scrolling moves this ScrollView's contentOffset at all. Gated by
            // `DetailScrollProbe.enabled` (not `#if DEBUG` — see that enum's doc comment). The
            // `of:` closure collapses to a constant when disabled so `action:` only fires once
            // (on the first geometry read) instead of on every scroll frame.
            .onScrollGeometryChange(for: String.self, of: { geo in
                guard DetailScrollProbe.enabled else { return "" }
                return "y=\(Int(geo.contentOffset.y)) inset=\(Int(geo.contentInsets.top))"
            }, action: { _, v in
                guard DetailScrollProbe.enabled else { return }
                NSLog("[UX6] %@", v)
            })
            // BUG-41 (beta.18, item 1): feeds `dimModel.isScrolling`. Deliberately its OWN tracker
            // over raw `contentOffset.y` rather than piggybacking on the dim-ramp closure above —
            // that closure quantizes to 0.05 steps and can go a full second without its `action:`
            // firing once the ramp saturates at 0.85 deep in a long description, and it collapses
            // to a constant 0 outright under `DetailScrollAB` legs 1/3. Raw offset changes on
            // (essentially) every scroll frame regardless of ramp state or A/B leg, so "is the user
            // actively scrolling" tracks real scroll motion instead of the dim value's own
            // throttling.
            .onScrollGeometryChange(for: ScrollGeometry.self, of: { $0 }, action: { _, geo in
                // BUG-96: the anchor's live terms, written per frame into plain (non-published)
                // fields — no invalidation. The probe note is the diagnostic mirror.
                dimModel.contentInsetTop = geo.contentInsets.top
                dimModel.lastContentOffset = geo.contentOffset.y
                // Codex BUG-96 r1 (P3): the diagnostic string is SAMPLED here into a plain field and
                // published only from the anchor pass, so the probe never invalidates the page per
                // frame and cannot contaminate its own hitch measurements.
                if DetailScrollProbe.enabled {
                    // BUG-96 oracle: append this frame's timestamped offset and re-derive the
                    // motion-segment count so `moves=` in the probe always reflects every sample
                    // taken since the last focus change, not just the ones seen before the last
                    // publish. Timestamped with `CACurrentMediaTime()` (matches `HitchCounter`
                    // elsewhere in this file) because the split is time-based — see
                    // `DetailScrollMotion`.
                    if dimModel.motionSamples.count < 600 {
                        dimModel.motionSamples.append(MotionSample(time: CACurrentMediaTime(), offset: geo.contentOffset.y))
                    }
                    let moves = DetailScrollMotion.segments(dimModel.motionSamples)
                    dimModel.geometrySample = String(format: "off=%.0f inset=%.0f vis=%.0f content=%.0f moves=%d", geo.contentOffset.y, geo.contentInsets.top, geo.bounds.height, geo.contentSize.height, moves)
                }
                // BUG-96 blend: the instant the engine's own reveal actually moves the page, fire
                // the anchor pass right here instead of waiting for the reveal to finish — the two
                // motions then read as one. `anchorPass` re-checks `focusedRow`/`bridgePhase` itself,
                // so a stale `row` captured just before a newer focus change is harmless.
                // BUG-99: `awaitingRevealRow` is only ever armed on an UP focus change now — see
                // `onChange(of: focusedRow)` above — so this block is inert for the whole duration
                // of a Down-focused visit, which has its own settle-check task instead.
                if let row = dimModel.awaitingRevealRow,
                   abs(geo.contentOffset.y - dimModel.awaitingRevealStartOffset) >= DetailScrollMotion.stationaryThreshold {
                    dimModel.awaitingRevealRow = nil
                    // Correction 10: the hero exit tags its blend (`blend+hero-exit`).
                    let note = dimModel.awaitingRevealNote.map { "blend+\($0)" } ?? "blend"
                    dimModel.awaitingRevealNote = nil
                    _ = anchorPass(row, note: note)
                }
                // FEAT-35 hero return: the twin of the blend above — the engine's reveal of the
                // hero target starts moving the page, and the scroll to the top rides on it.
                if dimModel.awaitingHeroReturn,
                   abs(geo.contentOffset.y - dimModel.awaitingHeroReturnStartOffset) >= DetailScrollMotion.stationaryThreshold {
                    dimModel.awaitingHeroReturn = false
                    _ = heroTopPass("hero-return-blend")
                }
            })
            .onScrollGeometryChange(for: CGFloat.self, of: { $0.contentOffset.y }, action: { _, _ in
                dimModel.noteScrollChange()
            })
            // BUG-41: hysteresis latch driving `trailerLayerVisible` — see `trailerDimmedOut`'s doc
            // comment. Wired on the outer ZStack (not inside `ScrollDimOverlay`) since it needs to
            // reach the trailer-mount `if` above, not just the overlay's own opacity.
            // BUG-153: the deferred trailer mount (see `trailerMountCandidate`).
            .onChange(of: trailerMountCandidate, initial: true) { _, _ in updateTrailerMount() }
            .onReceive(dimModel.$isScrolling.removeDuplicates()) { scrolling in
                if pageScrolling != scrolling { pageScrolling = scrolling }
                updateTrailerMount()
                // D-3 (review P2-1): the scroll has come to rest, so the band is decided now —
                // unless a Down settle may still move the page (review P3-a), which decides itself.
                if DetailCompactLogoBand.settlesOnRest(scrolling: scrolling,
                                                       downSettlePending: dimModel.downSettlePending != nil) {
                    settleCompactLogoBand()
                }
            }
            .onReceive(dimModel.$value) { newValue in
                // Codex r3 (P2): 0.80 / 0.55, not 0.5 / 0.3 — the trailer stays mounted for as
                // long as it is visibly exposed. See `trailerDimmedOut`'s doc comment.
                // FEAT-35 (W2-A): no numeric change. The latch works in dim space; in Cinematic the
                // ramp is the hero's height from the true top, so the trailer tears down at ≈94% of
                // the hero scrolled (the hero-exit rest is past the ramp, dim at the ceiling) and
                // remounts below ≈65% — the hero return's single motion to y = 0 crosses it.
                if newValue >= 0.80 {
                    if !trailerDimmedOut { trailerDimmedOut = true }
                } else if newValue < 0.55 {
                    if trailerDimmedOut { trailerDimmedOut = false }
                }
            }
            // FEAT-32: the title fades in bottom-left with the Back hint while the page leaves; the
            // player draws its own copy for the first seconds of playback. rc2 (u/mrStevenx3): the
            // logo, not plain text, and `placedBottomLeading()` is the shared placement that keeps
            // this copy and the player's in the same rect at the hand-over. The scale removed in
            // rc2/rc5 is back as of 2026-09-08 (his 09-07 ask, "the logo growing while the page
            // fades to dark") — description-side only, the cover-side copy below still never scales.
            TrailerBridgeCaption(title: model.trailerPlayback?.title ?? title, logoURL: logoUrl)
                .placedBottomLeading()
                .opacity(TrailerBridgeChoreography.captionOpacity(bridgePhase))
                .scaleEffect(TrailerBridgeChoreography.captionScale(bridgePhase), anchor: .bottomLeading)
                .animation(TrailerBridgeChoreography.captionAnimation(to: bridgePhase), value: bridgePhase)
                .accessibilityHidden(TrailerBridgeChoreography.captionOpacity(bridgePhase) == 0)
            #if DEBUG
            // FEAT-32 diagnostic (invisible, harness-readable): the phases this visit's bridge went
            // through, so test51 can prove the choreography ran rather than that the cover came
            // and went. Same shape as `debug_trailers`.
            Text("debug_bridge trace=\(bridgeTrace)")
                .font(.system(size: 8))
                .opacity(0.011)
                .accessibilityIdentifier("debug_bridge")
            // BUG-187 probe (launch argument `-debug.detailFocusProbe YES`): the focused row and the
            // last remembered card key, read by the cast/More Like This Back UI leg. `meta=1` once
            // `model.meta` is loaded (the season-tabs leg's fixture check; the hero's slots and a
            // preview synopsis show before it). `play=` is Play's target (`debugPlayTarget`).
            if DetailFocusProbe.enabled {
                Text(verbatim: "debug_detail_focus row=\(focusedRow.map { "\($0)" } ?? "-") idx=\(detailFocusProbeKey) moves=\(focusMemory.popMoves) held=\(focusMemory.heldFocusChange == nil ? 0 : 1) landed=\(focusMemory.popLandedAt.map { Int(($0 - focusMemory.popStartedAt) * 1000) } ?? -1) meta=\(model.meta == nil ? 0 : 1) play=\(debugPlayTarget)")
                    .font(.system(size: 8))
                    .opacity(0.011)
                    .accessibilityIdentifier("debug_detail_focus")
            }
            // W5 item 4 (launch argument `-debug.detailActionGeometry YES`): the LAID-OUT whole-point
            // height of each action-row button (`onGeometryChange` after the style), because XCUITest
            // frames are accessibility frames. Read by `DetailActionRowGeometryUITests`.
            if UserDefaults.standard.bool(forKey: "debug.detailActionGeometry") {
                Text(verbatim: "debug_action_heights " + debugActionHeights.sorted { $0.key < $1.key }
                    .map { "\($0.key)=\($0.value)" }.joined(separator: " "))
                    .font(.system(size: 8))
                    .opacity(0.011)
                    .accessibilityIdentifier("debug_action_heights")
            }
            // BUG-244 probe (`-debug.detailScrollProbe YES`): the laid-out section tops, which sections
            // are focus stops and which are tail stops, the layout constants and the comments list's
            // body count, read by the Down-walk legs in `DetailRowAnchorTests`.
            if UserDefaults.standard.double(forKey: "debug.detailCastIdsDelay") > 0 {
                Color.clear.frame(width: 1, height: 1)
                    .task(id: model.meta != nil) {
                        guard model.meta != nil, !debugCastIdsReleased else { return }
                        try? await Task.sleep(nanoseconds: UInt64(UserDefaults.standard.double(forKey: "debug.detailCastIdsDelay") * 1_000_000_000))
                        debugCastIdsReleased = true
                    }
            }
            if DetailScrollProbe.enabled {
                Text(verbatim: "debug_detail_sections \(debugSectionsNote)")
                    .font(.system(size: 8))
                    .opacity(0.011)
                    .accessibilityIdentifier("debug_detail_sections")
            }
            #endif
        }
        // BUG-187: the fallback restore stands down on a viewer press (`ViewerInputClock`); the
        // clock is installed once per window, so this is a no-op once Home has mounted it.
        .background { ViewerInputClockInstaller().frame(width: 0, height: 0) }
        // BUG-194 (review r1 P2-1): a press that stays inside the held row never changes
        // `focusedRow`, so the live restore also ends on any recorded viewer input.
        .onReceive(NotificationCenter.default.publisher(for: ViewerInputClock.didRecord)) { _ in
            if popRestoreRow != nil { endPopRestore(reason: "viewer") }
        }
        // FEAT-35 (correction F18): land on Play/Resume, not on the Cinematic synopsis teaser above
        // it. On the outermost ZStack, not inside the ScrollView. Classic has nothing focusable
        // above Play, so this names the target the engine already picked there.
        .defaultFocus($heroFocus, .play)
        // BUG-194 device pass (2026-10-20, Test 2): a second `.defaultFocus` at `.userInitiated`
        // priority with a sentinel value is NOT inert. The engine honours it, finds no card and
        // falls to the first focusable item, which on a long synopsis is the teaser above Play
        // (FEAT-35 regressed; proven by an A/B against the pre-batch build). The restore needs no
        // default: the forced rungs' request lands the card when the pop transition ends (~570 ms),
        // and the studios row lands by itself (`moves=1`). Only Play's default stays here. BUG-194
        // (Steven rc11): ~30 ms after the card lands, the engine's late restoration lands on THIS
        // default (Play); the pop gate re-grabs the card at once (`DetailPopGate.Decision.regrab`).
        // FEAT-8: combined into one Bool so the fade also triggers when the trailer-duration timer
        // stops the background player (a `withAnimation(.easeInOut(duration: 1.5))` at the call site
        // overrides this ambient 0.8s for that specific change — see `stopBackgroundTrailer()`).
        // FEAT-87: and when Start Delay lets the trailer in.
        .animation(.easeInOut(duration: 0.8), value: model.trailerVideoURL != nil && !backgroundTrailerStopped && !trailerStartDelayHolds)
        // UX-12 removed the on-screen speaker indicator (FEAT-11's default-audio setting makes it
        // redundant); the Siri Remote's play/pause button remains the mute/unmute control.
        .onPlayPauseCommand {
            if isTrailerActive {
                HeroTrailerAudioState.shared.toggleMuted()
            }
        }
        // Any D-pad swipe means the user is actively navigating the page rather than just reading
        // the description — treat it as "started interacting" and cancel the pending auto-play.
        // This only adds an observer alongside the focus engine's own directional handling (like
        // `onPlayPauseCommand` above), so ordinary focus movement between buttons/rows is unaffected.
        .onMoveCommand { _ in userInteracted = true }
        .onAppear {
            model.start()
            // FEAT-8: one-shot per screen visit — a prior visit's expiry must not carry over.
            backgroundTrailerStopped = false
            cancelTrailerDurationTask()
            armTrailerStartDelayIfNeeded()
            // BUG-41 item 6: no-op unless `DetailScrollProbe.enabled` (checked inside `start()`).
            hitchCounter.start()
            // BUG-187: back from a push off a Cast / Studios / Collection / More Like This card.
            restoreDetailFocusIfArmed()
        }
        .onDisappear {
            // BUG-187: a push from a remembered card arms the restore for the return.
            focusMemory.arm()
            // BUG-130 way back: nothing this visit's cover left may reach another visit.
            discardTrailerReturnHandoff()
            model.stop()
            cancelAutoPlayTrailer()
            cancelTrailerDurationTask()
            // FEAT-87: a push ends the first-appearance delay; the return does not wait again.
            trailerStartDelayTask?.cancel()
            trailerStartDelayTask = nil
            trailerStartDelayReturned = true
            // BUG-41 item 6: logs the visit's `[BUG41] hitches=… frames=… maxGap=…` summary; no-op
            // if `start()` never armed the display link.
            hitchCounter.stopAndLog()
            // BUG-41 (beta.18, item 1): cancels any pending "flip isScrolling back to false" timer
            // so it doesn't fire against a model nobody's reading once this visit's over.
            dimModel.cancelScrollLatch()
        }
        .onChange(of: model.trailerVideoURL) { _, newValue in
            if newValue != nil {
                scheduleAutoPlayTrailerIfNeeded()
                // FEAT-87: while Start Delay holds the trailer, Trailer Duration counts from when
                // it appears (the delay timer schedules it then).
                if !trailerStartDelayHolds { scheduleTrailerDurationTimerIfNeeded() }
            }
        }
        .environment(\.detailCoverPresented, DetailCoverStates(
            streams: showStreams,
            seriesPlay: seriesPlay != nil,
            trailerPlayback: model.trailerPlayback != nil,
            presentedTrailer: presentedTrailer != nil,
            synopsisSheet: showSynopsisSheet,
            aboutOverviewSheet: showAboutOverviewSheet,
            shuffleSheet: showShuffleSheet,
            libraryAlert: model.libraryActionError != nil
        ).isPresented)
        .onChange(of: showStreams) { _, isShowing in
            if isShowing {
                cancelAutoPlayTrailer()
                withdrawTrailerBridgeIfLeaving()
            }
        }
        .onChange(of: seriesPlay?.id) { _, routeId in
            if routeId != nil {
                cancelAutoPlayTrailer()
                withdrawTrailerBridgeIfLeaving()
            }
        }
        .onChange(of: userInteracted) { _, interacted in
            if interacted { cancelAutoPlayTrailer() }
        }
        .onChange(of: heroFocus) { old, new in
            // BUG-187: back in the hero, nothing below is remembered.
            if new != nil { focusMemory.clear() }
            // BUG-194 probe (review r3 P3-2.4): Play focused before the card's first landing sets no
            // `focusedRow` (nil to nil), so no `stray` line and no `away=`; this line shows it.
            logPopHero(new: new)
            if DetailLatePlayFocus.latchesClaim(pending: latePlayClaimPending, new: new) {
                didClaimLatePlayFocus = true
            } else if DetailLatePlayFocus.isUserMove(old: old, new: new) {
                userMovedInHero = true
            }
        }
        // Review r1 #2: the series Play button only mounts once `seriesAction` and `meta` land, so
        // `.defaultFocus` (which runs once) had no target and focus settled on another button.
        // Review r2 #1: a disabled Play is not a target, so also re-check when it turns enabled.
        .onChange(of: isSeries && model.seriesAction != nil && model.meta != nil && model.isPlayEnabled) { _, mounted in
            if mounted { claimLatePlayFocusIfNeeded() }
        }
        // Issue #17: a failed library +. The shared toast controller is a no-op on tvOS.
        .alert(
            String(localized: "Library"),
            isPresented: Binding(
                get: { model.libraryActionError != nil },
                set: { if !$0 { model.libraryActionError = nil } }
            )
        ) {
            Button(String(localized: "OK"), role: .cancel) {
                model.libraryActionError = nil
            }
        } message: {
            Text(model.libraryActionError ?? "")
        }
        .sheet(isPresented: $showShuffleSheet, onDismiss: {
            if let route = pendingShuffleRoute {
                pendingShuffleRoute = nil
                seriesPlay = route
            }
        }) {
            EpisodeShuffleSheet(model: model, title: title) { action in
                guard let meta = model.meta else { return }
                model.noteSeriesPlayStarted(action)
                pendingShuffleRoute = SeriesPlayRoute(meta: meta, action: action)
                showShuffleSheet = false
            }
        }
        .fullScreenCover(isPresented: $showStreams, onDismiss: {
            forceManualPlay = false
            startOverMovie = false
            openPostPlayPick()
        }) {
            // P3.3: the movie's saved entry, looked up the way `DetailViewModel` does for movies.
            // Review r1: a finished entry offers nothing (the players start a completed title from
            // 0, see `MPVPlayerView` / `PlaybackProgressRecorder.resumePositionSec`).
            let entry = CurrentProfileContext.progressForVideo(
                videoId: streamVideoId, parentMetaId: streamVideoId, seasonNumber: nil, episodeNumber: nil)
                .flatMap { $0.isCompleted ? nil : $0 }
            StreamPickerView(type: preview.type, videoId: streamVideoId, title: title,
                             poster: posterUrl, background: backgroundUrl, synopsis: overview, meta: playbackMeta,
                             logoUrl: logoUrl, forceManual: forceManualPlay,
                             startFromBeginning: startOverMovie,
                             resumePositionMs: entry.map { $0.lastPositionMs }.flatMap { $0 > 0 ? $0 : nil },
                             resumeFraction: entry.map { Double($0.progressFraction) },
                             onOpenTitle: { postPlayPending = $0 })
        }
        .navigationDestination(item: $postPlayRoute) { route in
            DetailView(preview: route.preview)
        }
        .fullScreenCover(item: $seriesPlay, onDismiss: openPostPlayPick) { route in
            StreamPickerView(
                type: route.meta.type,
                videoId: route.action.videoId,
                title: route.pickerTitle,
                parentMetaId: route.meta.id,
                season: route.action.seasonNumber?.value,
                episode: route.action.episodeNumber?.value,
                episodes: route.meta.videos,
                poster: route.meta.poster,
                background: backgroundUrl,
                episodeStill: route.episodeStill,
                synopsis: route.synopsis,
                meta: playbackMeta,
                logoUrl: logoUrl,
                forceManual: route.forceManual,
                startFromBeginning: route.startFromBeginning,
                resumePositionMs: route.action.resumePositionMs?.int64Value,
                resumeFraction: nil,
                onOpenTitle: { postPlayPending = $0 }
            )
        }
        // FEAT-32: presented from `presentedTrailer`, which `beginTrailerBridge` sets after the
        // leaving choreography. Dismissal (Back) writes nil back to the request so every
        // `trailerPlayback == nil` gate in this view reads as before.
        .fullScreenCover(item: Binding(
            get: { presentedTrailer },
            set: { newValue in
                if newValue == nil {
                    TrailerZoomProbe.log("bridge cover-binding nil")
                    // Back on the cover. Move to the return values in THIS update so the cover's
                    // dismissal animation reveals the enlarged still, then withdraw the request;
                    // `onDismiss` settles once the cover is gone.
                    endTrailerBridge()
                }
                presentedTrailer = newValue
                if newValue == nil { model.trailerPlayback = nil }
            }
        ), onDismiss: {
            // FEAT-11: returning from ANY full-screen trailer (the hero "Watch Trailer" button
            // above, or a "Trailers & Extras" row item) to the muted background loop — restore the
            // shared audio preference back to the user's configured default (it seeds `isMuted`
            // from this same shared state on re-attach; see
            // `TrailerHeroPlayerView.Coordinator.attach`) so the sound the user just heard doesn't
            // unconditionally carry over into the background player once it reappears.
            HeroTrailerAudioState.shared.setMuted(value: !trailerAudioDefaultOn)
            trailerPlaybackIsAutoPlay = false
            // FEAT-32: the cover is gone, the still is showing enlarged: settle it.
            TrailerZoomProbe.log("bridge onDismiss")
            // BUG-130 way back: the return position only survives if this visit's hero can play now
            // (duration timer not expired, gate open); otherwise nothing is left for a later remount.
            settleTrailerReturnHandoff()
            bridgeCoverPresented = false
            settleTrailerBridge()
        }) { item in
            // UX-9: the player scales itself past fill (parityZoom) to crop baked-in letterbox
            // bars; end-of-playback dismisses back to Detail rather than resting on a black
            // frame, since the controls-free surface has no replay affordance.
            // C3: `item.zoomKey`, not `model.trailerZoomKey` — the hero button/autoplay items carry
            // the canonical title key (same stream as the hero loop), row-clip items carry their
            // own per-trailer-id key (see `TrailerPlaybackItem.zoomKey`).
            ZStack {
                // FEAT-32: the cover's own copy of the enlarged still, under the player. When the
                // dismissal starts the player surface is blanked and THIS is what the system
                // crossfades over the description, which is showing the same image at the same
                // scale: a seamless hard cut without making the cover transparent. (A clear
                // presentation background was tried first: it keeps the presenting view alive
                // under the cover, and one Menu press then both dismissed the cover and popped the
                // detail page, test51 run of 2026-09-05 18:15.)
                backdropImage
                    .scaleEffect(TrailerBridgeChoreography.returnScale)
                // Codex round 3 (P2): composed exactly as the description composes it underneath
                // (scrim, then the scroll dim at its current value; the poster layer is held for
                // the whole bridge), or the crossfade runs between a raw and a darkened frame.
                if detailLayout == .cinematic {
                    cinematicScrimOverlay(posterBackdropVisible: false)
                } else {
                    scrimOverlay(posterBackdropVisible: false)
                }
                ScrollDimOverlay(model: dimModel, trailerActive: false, glassFlat: chipGlassFlat, showsProbe: false)
                trailerCoverPlayer(item)
            }
                .ignoresSafeArea()
                // FEAT-32: title (logo) + Back hint, bottom-left, for a beat after playback starts.
                // The auto-play entry keeps its longer dwell (BUG-18: a 4 s hint was reported as
                // "doesn't stay on the screen" on TVs that blank at playback start). rc2
                // (u/mrStevenx3): placed through `placedBottomLeading()`, the same helper the
                // description's copy uses, so the two coincide exactly during the hand-over instead
                // of showing ~30 px apart for a couple of frames. The alignment lives in the helper,
                // hence the plain `.overlay`.
                .overlay {
                    TrailerBridgeCaption(title: item.title,
                                         logoURL: logoUrl,
                                         dwell: trailerPlaybackIsAutoPlay ? 6 : TrailerBridgeChoreography.captionDwell)
                        .placedBottomLeading()
                }
        }
        .onChange(of: model.trailerPlayback?.id) { _, newId in
            if newId != nil, let item = model.trailerPlayback {
                beginTrailerBridge(item)
            } else {
                endTrailerBridge()
            }
        }
        // Detail is an "immersive" screen: the floating tab bar hides for as long as one is on
        // screen, at any nesting depth (Detail → More Like This → Detail pushes are common, hence
        // a depth counter on the shared TabBarVisibility rather than a plain flag here).
        .onAppear { tabBarVisibility.pushImmersive() }
        .onDisappear {
            tabBarVisibility.popImmersive()
            bridgeTask?.cancel()
            bridgeTask = nil
        }
        // H9 (P4 §2.5): the rail returns focus to the hero button that held it when the rail armed
        // (Play, Trailer, …); from a row below the hero it takes the default hand-off (Play, through
        // `.defaultFocus`). Registered beside the immersive push/pop, keyed by `\.railTabIndex`, so
        // a Detail outside the shell (a Top Shelf deep link) registers nothing. Rail mode only.
        .railReturnRoute { detailRailRoute }
    }

    /// H9: see the `.railReturnRoute` call above. The box lives as long as the route registered on
    /// this appearance.
    private var detailRailRoute: RailReturnRoute {
        let saved = DetailRailFocusBox()
        return RailReturnRoute(
            name: "detail",
            capture: { saved.focus = heroFocus },
            restore: {
                guard let target = saved.focus else { return false }
                heroFocus = target
                return true
            },
            vetoesLeftArm: { false }
        )
    }

    // MARK: - FEAT-32: trailer bridge

    /// The request just landed: run the leaving choreography, then present the cover if the request
    /// still stands. A second request mid-flight (a different trailer id) restarts the timer.
    private func beginTrailerBridge(_ item: TrailerPlaybackItem) {
        bridgeTask?.cancel()
        setBridgePhase(TrailerBridgeChoreography.next(bridgePhase, .trailerRequested))
        bridgeTask = Task { @MainActor in
            try? await Task.sleep(for: .seconds(TrailerBridgeChoreography.leaveDuration))
            guard !Task.isCancelled, model.trailerPlayback?.id == item.id else { return }
            // Codex round 1 (P2): the chrome is only invisible during the leave, not disabled
            // (disabling the focused button can strand tvOS focus, BUG-47's class), so Select can
            // still open the stream picker underneath. Never stack the trailer cover on top of
            // it: withdraw the request instead, which returns the page under the picker.
            guard !showStreams, seriesPlay == nil else {
                model.trailerPlayback = nil
                return
            }
            setBridgePhase(TrailerBridgeChoreography.next(bridgePhase, .leaveFinished))
            bridgeCoverPresented = true
            presentedTrailer = item
        }
    }

    private func setBridgePhase(_ phase: TrailerBridgePhase) {
        guard phase != bridgePhase else { return }
        bridgePhase = phase
        bridgeTrace += ">" + phase.label
        TrailerZoomProbe.log("bridge phase=\(phase.label)")
    }

    /// The request was withdrawn: playback ended, Back was pressed on the cover, or the trailer
    /// went away before the cover presented. The return values apply with NO animation so the
    /// cover's dismissal reveals the enlarged still; `settleTrailerBridge` then animates it home.
    /// Idempotent: the Back path calls it from the cover binding first and again from the
    /// request's `onChange`.
    private func endTrailerBridge() {
        bridgeTask?.cancel()
        bridgeTask = nil
        guard bridgePhase != .idle else { return }
        setBridgePhase(TrailerBridgeChoreography.next(bridgePhase, .trailerEnded))
        if bridgeCoverPresented {
            // `onDismiss` settles once the cover is actually gone.
            presentedTrailer = nil
        } else {
            // Codex round 2 (P3): no cover means no `onDismiss`, which is where this marker is
            // normally cleared; left set, the next manual trailer would keep auto-play's longer
            // caption dwell.
            trailerPlaybackIsAutoPlay = false
            settleTrailerBridge()
        }
    }

    /// Codex round 1 (P2): a stream-picker cover opened while the bridge was leaving (the buttons
    /// stay focusable under the fading chrome). Withdraw the trailer request so the two covers
    /// never stack; the request's `onChange` returns the page.
    private func withdrawTrailerBridgeIfLeaving() {
        guard bridgePhase == .leaving else { return }
        model.trailerPlayback = nil
    }

    private func settleTrailerBridge() {
        guard bridgePhase == .returning else { return }
        setBridgePhase(TrailerBridgeChoreography.next(bridgePhase, .settle))
    }

    // MARK: - Derived values (prefer enriched meta, fall back to the preview card)

    private var isSeries: Bool {
        if let meta = model.meta { return EpisodesSection.isSeriesLike(meta) }
        return preview.type == "series"
    }
    /// A2/D: the page's horizontal placement (`DetailGeometry.pageInsets`).
    private var pageInsets: DetailGeometry.PageInsets {
        DetailGeometry.pageInsets(appleStyle: detailLayoutChoice == .appleStyle,
                                  cinematicBase: detailLayout == .cinematic,
                                  screenPadding: Theme.Spacing.screen,
                                  railLeadingExtra: railLeadingInset)
    }
    private var pageRowEdgeMargins: RowEdgeMargins {
        let m = DetailGeometry.rowEdgeMargins(host: (rowEdgeMargins.leading, rowEdgeMargins.trailing),
                                              insets: pageInsets, screenPadding: Theme.Spacing.screen)
        return RowEdgeMargins(leading: m.leading, trailing: m.trailing)
    }
    /// A2: Apple-style's Trailers/Bonus partition of the title's videos (`DetailTrailerPartition`).
    private var trailerSplit: (trailers: [MetaTrailer], bonus: [MetaTrailer]) { derivedMeta().split }
    /// A2: what each section can show right now (`DetailSectionAvailability`). Reads only what the
    /// row builders read, so Cinematic and Classic render a row iff its toggle is on and it has
    /// content, as before.
    private var sectionAvailability: DetailSectionAvailability {
        // A failed request is finished: its sections read empty, not loading forever.
        let loadingMeta = DetailSectionAvailability.metaLoading(hasMeta: model.meta != nil,
                                                                isLoading: model.isLoading,
                                                                failed: model.errorMessage != nil)
        let enriching = model.meta != nil && model.isLoading
        let appleStyle = detailLayoutChoice == .appleStyle
        let split: (trailers: [MetaTrailer], bonus: [MetaTrailer]) = appleStyle ? trailerSplit : ([], [])
        var states: [DetailSection: DetailSectionState] = [:]
        func set(_ section: DetailSection, _ enabled: Bool, _ hasContent: Bool, _ loading: Bool) {
            states[section] = DetailSectionAvailability.state(enabled: enabled, hasContent: hasContent, loading: loading)
        }
        set(.companies, sectionStudioLogos, !companyLogos.isEmpty, loadingMeta)
        // No "resolved" flag exists for the two late fetches: empty reads as empty (A2 spec §4.4).
        set(.parentalGuide, sectionParentalGuide, !model.parentalWarnings.isEmpty, false)
        set(.episodes, isSeries, model.meta.map { EpisodesSection.isSeriesLike($0) } ?? false, loadingMeta)
        set(.castAndCrew, sectionCast, !creditRowItems.isEmpty, loadingMeta)
        set(.collection, sectionCollection, derivedMeta().hasCollection, loadingMeta)
        let hasTrailers = appleStyle ? !split.trailers.isEmpty : derivedMeta().hasTrailers
        set(.trailers, sectionTrailers, hasTrailers, loadingMeta)
        set(.bonus, sectionTrailers && appleStyle, !split.bonus.isEmpty, loadingMeta)
        set(.moreLikeThis, sectionMoreLikeThis, derivedMeta().hasMoreLikeThis, loadingMeta || enriching)
        set(.comments, sectionComments, !model.comments.isEmpty, false)
        set(.about, aboutSectionEnabled, DetailAboutOverview.hasContent(rows: aboutRows, overview: overview), loadingMeta)
        return DetailSectionAvailability(states: states)
    }
    /// The About section is on and the layout has it (Cinematic and Apple-style, whose visual base
    /// is Cinematic; never Classic). It carries the show overview whenever there is one
    /// (`DetailAboutOverview.hasContent`), so the hero reads this too (`heroSynopsis`).
    private var aboutSectionEnabled: Bool { sectionAbout && detailLayout == .cinematic }
    /// BUG-244: what each section holds right now, counted like its row builder counts it, so the
    /// tail rule classifies a section by whether it ACTUALLY has a focusable item (an Episodes
    /// section with no numbered videos is empty for this; Cast & Crew is focusable only with a TMDB
    /// id; Parental Guide never).
    private var detailFocusFacts: DetailTrailingFocus.Facts {
        var facts = DetailTrailingFocus.Facts()
        let derived = derivedMeta()
        if model.meta != nil {
            let appleStyle = detailLayoutChoice == .appleStyle
            facts.numberedEpisodes = derived.hasNumberedEpisodes
            facts.trailers = appleStyle ? !derived.split.trailers.isEmpty : derived.hasTrailers
            facts.bonus = appleStyle && !derived.split.bonus.isEmpty
            facts.moreLikeThis = derived.hasMoreLikeThis
            facts.collection = derived.hasCollection
        }
        facts.comments = !model.comments.isEmpty
        facts.castItems = !derived.credits.isEmpty
        facts.castWithIds = derived.credits.contains { $0.tmdbId != nil }
        facts.logos = !derived.companies.isEmpty
        facts.logosWithIds = derived.companies.contains { $0.company.tmdbId != nil }
        facts.warnings = !model.parentalWarnings.isEmpty
        return facts
    }
    /// Review finding B: `model.meta`'s derived values, rebuilt only when the meta object (compared by
    /// identity: the Kotlin model is immutable) or the layout/debug inputs change.
    private func derivedMeta() -> DetailMetaDerivedBox {
        #if DEBUG
        let castIdsReleased = debugCastIdsReleased
        #else
        let castIdsReleased = true
        #endif
        metaDerived.refresh(meta: model.meta,
                            inputs: .init(appleStyle: detailLayoutChoice == .appleStyle,
                                          castIdsReleased: castIdsReleased)) { meta in
            DetailMetaDerivedBox.Values(
                credits: buildCreditRowItems(),
                companies: buildCompanyLogos(),
                split: DetailTrailerPartition.split(meta?.trailers ?? []),
                hasNumberedEpisodes: meta?.videos.contains { $0.season != nil || $0.episode != nil } ?? false,
                hasTrailers: !(meta?.trailers ?? []).isEmpty,
                hasMoreLikeThis: !(meta?.moreLikeThis ?? []).isEmpty,
                hasCollection: !(meta?.collectionItems ?? []).isEmpty)
        }
        return metaDerived
    }
    /// Round 1 P2: a stop that held focus when its section gained focus targets is gone after the
    /// next pass; hand focus to a person link (or studio chip) so it never falls to nil.
    ///
    /// Review finding A: an ASSIGN runs on the next main-queue turn (the link exists by then, and no
    /// timer or task outlives the view) and is NOT retried: `DetailTrailingFocus.resolve` holds the
    /// stop for one pass after it only. The target is the first id-bearing card a `LazyHStack` has
    /// realized (`handoffTarget`).
    ///
    /// Review round 2 (finding 1): when no id-bearing card is realized (the first one sits beyond the
    /// built cards) the stop is HELD and the Cast row is scrolled to that card by offset
    /// (`ScrollPosition.scrollTo(x:)`, never by id: id-based scrolling is unreliable on this tvOS);
    /// `.task(id: tailScrollTick)` re-checks 0.4 s later, and the next check either assigns focus to the
    /// now-built card or scrolls again, at most `DetailTrailingFocus.maxScrollAttempts` times, after
    /// which the stop is dropped as before. Leaving the Cast row (focus not on this row any more, or on
    /// a card) ends the hold without touching focus.
    private func performTailHandoff() {
        guard let pending = tailStopBox.takeAction() else { return }
        let section = pending.section
        #if DEBUG
        if DetailFocusProbe.enabled { print("[BUG244] handoff \(section) \(pending.action) attempt=\(pending.attempt) focusedRow=\(focusedRow.map { "\($0)" } ?? "-")") }
        #endif
        if pending.action == .scroll {
            guard section == .castAndCrew, focusedRow == .cast, focusedCastKey == nil else { return }
            let cards = derivedMeta().credits.map { (key: $0.key, hasLink: $0.tmdbId != nil) }
            guard let index = DetailTrailingFocus.firstLinkIndex(cards: cards) else { return }
            let pitch = Double(castAvatarSize + 10 + Theme.Spacing.lg)
            let x = DetailTrailingFocus.scrollOffset(index: index, pitch: pitch, attempt: pending.attempt)
            #if DEBUG
            if DetailFocusProbe.enabled { print("[BUG244] handoff scroll index=\(index) x=\(Int(x)) realized=\(realizedCastKeys.keys.count)") }
            #endif
            if DetailTrailingFocus.issuesScroll(attempt: pending.attempt) { castRailBox.position = ScrollPosition(x: x, y: 0) }
            tailScrollTick &+= 1
            return
        }
        DispatchQueue.main.async {
            switch section {
            case .castAndCrew:
                guard focusedCastKey == nil, focusedRow == .cast else { return }
                let cards = derivedMeta().credits.map { (key: $0.key, hasLink: $0.tmdbId != nil) }
                let target = DetailTrailingFocus.handoffTarget(cards: cards, realized: realizedCastKeys.keys)
                #if DEBUG
                if DetailFocusProbe.enabled { print("[BUG244] handoff target \(target ?? "none") realized=\(realizedCastKeys.keys.count)") }
                #endif
                if let target { focusedCastKey = target }
            case .companies:
                guard focusedCompanyIndex == nil else { return }
                if let index = derivedMeta().companies.firstIndex(where: { $0.company.tmdbId != nil }) { focusedCompanyIndex = index }
            default: break
            }
            tailHandoffTick &+= 1
        }
    }
    #if DEBUG
    /// BUG-244 probe text: `rows=` the rendered sections in order with their laid-out content-space
    /// tops (`?` before a section reports one), `stops=` those with a focus stop of their own,
    /// `tail=` the tail stops now, `gap=`/`pad=` the page's section gap and bottom padding (a
    /// section's bottom is the next top minus `gap`, the last one's `content - pad`), `cbody=` the
    /// comments list's body count.
    private var debugSectionsNote: String {
        let sections = orderedSections(sectionAvailability)
        let rows = sections.map { section -> String in
            let top = section.rowID.flatMap { detailRowOffsets[$0] }
            return "\(section.rawValue):\(top.map { String(Int($0.rounded())) } ?? "?")"
        }.joined(separator: ",")
        let facts = detailFocusFacts
        let stops = sections.filter { DetailTrailingFocus.kind(of: $0, facts: facts) == .focusable }.map(\.rawValue).joined(separator: ",")
        let tail = sections.filter { tailStopBox.stops.contains($0) }.map(\.rawValue).joined(separator: ",")
        return "rows=\(rows) stops=\(stops) tail=\(tail) gap=\(Int(Theme.Spacing.lg + Theme.Spacing.sm)) pad=\(Int(Theme.Spacing.screen)) cast=\(derivedMeta().credits.count)/\(derivedMeta().credits.filter { $0.tmdbId != nil }.count) cbody=\(DetailCommentsBodyCounter.count)"
    }
    #endif
    /// Apple-style: resolves `DetailSlotHold` for this body pass. Focus: a row, the hero (its own
    /// focus state), or neither (a cover or a restore holds it: off the page).
    private func resolveSlotHold(_ availability: DetailSectionAvailability) -> [DetailSection: CGFloat] {
        let focus: DetailSlotHold.Focus
        if let section = DetailSection.section(for: focusedRow) {
            focus = .row(section)
        } else if heroHasFocus {
            focus = .hero
        } else {
            focus = .offPage
        }
        let titlesShown = posterStyle.showTitle
        let heights = detailRowHeights
        return slotHold.resolve(
            order: DetailSectionOrder.preset(layout: detailLayoutChoice, isSeries: isSeries),
            availability: availability, focus: focus,
            reservesSlots: DetailSectionOrder.reservesPendingSlots(detailLayoutChoice),
            height: { section, state in
                switch state {
                case .pending: return DetailSectionOrder.reservedHeight(section, posterTitlesShown: titlesShown)
                case .ready: return section.rowID.flatMap { heights[$0] }
                case .empty, .hidden: return nil
                }
            })
    }
    /// A2: the rows below the hero, in the layout's order (`DetailSectionOrder`).
    private var sectionRows: [DetailSection] { orderedSections(sectionAvailability) }
    private func orderedSections(_ availability: DetailSectionAvailability) -> [DetailSection] {
        DetailSectionOrder.sections(layout: detailLayoutChoice, isSeries: isSeries,
                                    availability: availability, held: Set(slotHold.held.keys)).filter { $0 != .hero }
    }
    private var title: String { model.meta?.name ?? preview.name }
    // Kotlin `description` collides with NSObject.description, so KMP exposes it as `description_`.
    private var overview: String? { model.meta?.description_ ?? preview.description_ }
    private var genres: [String] { model.meta?.genres ?? preview.genres }
    private var backgroundUrl: String? { model.meta?.background ?? preview.banner ?? preview.poster }
    private var logoUrl: String? { model.meta?.logo ?? preview.logo }
    /// Poster art for the right-hand backdrop layer — independent of `backgroundUrl`'s
    /// banner/backdrop preference (tester ask: mirror mobile's "poster stays on the right" layout).
    private var posterUrl: String? { model.meta?.poster ?? preview.poster }

    /// BUG-74: the id a STREAM request must use — the resolved meta's canonical id whenever we
    /// have it, never the catalog preview's. This is the one derived value where the two genuinely
    /// disagree, and it is why it took three weeks and a DM to find.
    ///
    /// Every TMDB-backed surface (collection folders, search, More Like This) hands this screen a
    /// `preview.id` of the form `tmdb:<n>`. `MetaDetailsRepository.resolveMetaLookupId` remaps that
    /// to `tt…` for the META fetch *only*: the addon's canonical id comes back on `meta.id` while
    /// `preview.id` stays `tmdb:` — the divergence `DetailViewModel` already documents where it
    /// explains why the stale-publish guard must not match on `meta.id`. Stream addons declare
    /// `idPrefixes: ["tt"]`, so shipping a `tmdb:` id into `StreamsRepository` filters out every
    /// one of them (`NoCompatibleAddons`) and the user gets no streams at all — on a detail page
    /// that rendered perfectly, which is exactly what hid this.
    ///
    /// The preview fallback still earns its place: Play can be pressed before the meta resolves.
    /// That window is covered by `StreamsRepository`'s own tmdb→imdb retry, not here — this
    /// property must stay a pure read so it can't stall the cover's presentation.
    private var streamVideoId: String { model.meta?.id ?? preview.id }

    /// Same gate the muted background hero player (and its mute button/play-pause toggle) use.
    /// FEAT-8: also false once the trailer-duration timer has stopped the background player, so the
    /// mute button hides and the poster-backdrop layer (below) reclaims the area it faded into.
    private var isTrailerActive: Bool {
        // BUG-198 (GitHub #8): every cover is an input of `DetailTrailerGate`; the series Play
        // cover was missing from the inline rule, so the hero trailer kept playing under the
        // series source picker and the player. FEAT-35 (correction F8): the synopsis cover too.
        DetailTrailerGate.isActive(.init(
            enabled: backgroundTrailerEnabled,
            hasTrailer: model.trailerVideoURL != nil,
            stopped: backgroundTrailerStopped,
            startDelayHeld: trailerStartDelayHolds,
            filmPickerShown: showStreams,
            seriesPlayShown: seriesPlay != nil,
            fullScreenTrailerShown: model.trailerPlayback != nil,
            synopsisSheetShown: showSynopsisSheet || showAboutOverviewSheet,
            // Review r1 P2-2: the sheet's action clears `showShuffleSheet` before `onDismiss` sets
            // `seriesPlay`, so the pending route keeps the gate shut across the dismissal.
            shuffleSheetShown: showShuffleSheet || pendingShuffleRoute != nil))
    }

    /// BUG-41: `isTrailerActive` plus the scroll-dim hysteresis latch — whether the hero-trailer
    /// `AVPlayerLayer` should actually be mounted right now. The single source of truth for both the
    /// trailer's own `if` in `body` and the `trailerActive` flag `ScrollDimOverlay` uses to decide
    /// whether to animate or step (see `trailerDimmedOut`'s doc comment for the "why tear it down"
    /// reasoning).
    private var trailerLayerVisible: Bool { trailerMounted }

    /// BUG-153 (Steven rc3: the first Down on heavy pages stutters). Release Time Profiler on the
    /// Living Room ATV (2026-10-19, Sheriff Country): the first Down's two ~50 ms main-thread bursts
    /// held the rows' first build AND the background trailer's `AVPlayerLayer` creation, the trailer
    /// URL having resolved a beat earlier. A trailer that becomes mountable while the page scrolls
    /// now mounts once the scroll settles (`ScrollDimModel.isScrolling`, ~150 ms debounce); one that
    /// is already mounted is never torn down for scrolling (only by the dim latch, as before).
    private var trailerMountCandidate: Bool { isTrailerActive && !trailerDimmedOut }

    /// The full-screen trailer cover's player. Its own function (it was inline in the cover's
    /// builder): `body`'s modifier chain is at the type-checker's limit, and the visit token made it tip.
    private func trailerCoverPlayer(_ item: TrailerPlaybackItem) -> some View {
        FullScreenTrailerPlayer(urlString: item.url, onPlaybackEnded: {
            model.trailerPlayback = nil
        }, zoomKey: item.zoomKey, videoId: item.videoId, onWillDismiss: {
            // FEAT-32: the system dismissal has begun (Back). SwiftUI only reports it once
            // it has ENDED (cover binding nil, `onDismiss` and the player teardown all
            // land in the same millisecond), so this is the one moment to drop the black
            // and land the enlarged still before the cover reveals the description.
            TrailerZoomProbe.log("bridge cover-will-disappear")
            NotificationCenter.default.post(name: .trailerBridgeCoverWillDismiss, object: nil)
            endTrailerBridge()
        }, visitID: trailerVisitID)
    }

    /// BUG-130 way back: the Detail visit is leaving; nothing its cover left may reach another visit.
    private func discardTrailerReturnHandoff() {
        TrailerReturnHandoff.shared.discard(visit: trailerVisitID)
    }

    /// BUG-130 way back: the cover has closed; the return position survives only if this visit's
    /// hero can mount and play now (duration timer not expired, trailer gate open).
    private func settleTrailerReturnHandoff() {
        TrailerReturnHandoff.shared.settle(visit: trailerVisitID, heroEligible: trailerMountCandidate)
    }

    private func updateTrailerMount() {
        guard trailerMountCandidate else {
            if trailerMounted { trailerMounted = false }
            return
        }
        if !trailerMounted, !pageScrolling || DetailBug153Knobs.immediateTrailerMount { trailerMounted = true }
    }

    /// BUG-96: one anchor pass. Codex r1 (P2): geometry is read HERE, at fire time — the row's
    /// content-space top and the live top inset — never captured before the wait (a parental-guide
    /// row inserting asynchronously moves every row below it). Gated on the page being visible and
    /// the trailer bridge idle; honours Reduce Motion (no animated translation). Returns false when
    /// the pass was skipped for good.
    /// BUG-96 Up blend (extracted unchanged for FEAT-35, which reuses it for the Cinematic hero
    /// exit): arm the blend for `row`, then a fallback pass if the engine never moved the page, one
    /// verify pass, and the at-rest probe sample. `revealNote` tags the geometry handler's blend
    /// pass (correction 10: `blend+hero-exit`); `fallbackNote` names the fallback pass.
    private func startBlendAnchor(_ row: DetailRowID, fallbackNote: String, revealNote: String? = nil) {
        dimModel.awaitingRevealRow = row
        dimModel.awaitingRevealNote = revealNote
        dimModel.awaitingRevealStartOffset = dimModel.lastContentOffset
        detailAnchorTask = Task { @MainActor in
            // Fallback only: if the scroll-geometry handler hasn't already disarmed by
            // the time this fires, the engine never moved the page — fire the pass
            // ourselves.
            try? await Task.sleep(nanoseconds: UInt64(DetailRowAnchor.blendFallbackDelay * 1_000_000_000))
            guard !Task.isCancelled else { return }
            if dimModel.awaitingRevealRow == row {
                dimModel.awaitingRevealRow = nil
                dimModel.awaitingRevealNote = nil
                guard anchorPass(row, note: fallbackNote) else { return }
            }
            // Whether the geometry handler blended in already or the fallback just
            // fired: one verify pass. A card whose thumbnails land after the settle
            // makes the engine re-reveal it and undo the rest. Re-issue once, never
            // loop.
            try? await Task.sleep(nanoseconds: UInt64(DetailRowAnchor.verifyDelay(for: dimModel.anchorGlideSeconds) * 1_000_000_000))
            _ = anchorPass(row, note: "re-issued", onlyIfDrifted: true)
            // Publish the geometry sample once, AT REST, for the probe (never per
            // frame).
            try? await Task.sleep(nanoseconds: 350_000_000)
            if !Task.isCancelled, DetailScrollProbe.enabled { dimModel.scrollGeoNote = dimModel.geometrySample }
        }
    }

    /// FEAT-35 (P1 §F): focus just entered the Cinematic hero from a row. Same shape as the Up
    /// blend: the geometry handler scrolls to the top the instant the engine starts revealing the
    /// hero target; if it never moves the page, a fallback does it; then one verify pass.
    private func armHeroReturn() {
        dimModel.awaitingHeroReturn = true
        dimModel.awaitingHeroReturnStartOffset = dimModel.lastContentOffset
        detailAnchorTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: UInt64(DetailRowAnchor.blendFallbackDelay * 1_000_000_000))
            guard !Task.isCancelled else { return }
            if dimModel.awaitingHeroReturn {
                dimModel.awaitingHeroReturn = false
                guard heroTopPass("hero-return-fallback") else { return }
            }
            try? await Task.sleep(nanoseconds: UInt64(DetailRowAnchor.verifyDelay(for: dimModel.anchorGlideSeconds) * 1_000_000_000))
            _ = heroTopPass("hero-return-reissued", onlyIfDrifted: true)
            try? await Task.sleep(nanoseconds: 350_000_000)
            if !Task.isCancelled, DetailScrollProbe.enabled { dimModel.scrollGeoNote = dimModel.geometrySample }
        }
    }

    /// FEAT-35: one scroll to the page top (`DetailRowAnchor.heroTopScrollTarget`). Refuses unless
    /// focus is genuinely inside the hero and the bridge is idle: a focus loss to a push (Cast →
    /// Person) or a cover also reads row → nil, and must never scroll the page under it. Animates
    /// exactly like `anchorPass`, Reduce Motion included. The probe note carries no `top=` token,
    /// so the UI anchor oracle never counts it as a residual.
    @discardableResult
    private func heroTopPass(_ note: String, onlyIfDrifted: Bool = false) -> Bool {
        guard !Task.isCancelled, focusedRow == nil, heroHasFocus, bridgePhase == .idle else { return false }
        let inset = dimModel.contentInsetTop
        let target = DetailRowAnchor.heroTopScrollTarget
        if onlyIfDrifted, DetailRowAnchor.isAtTop(contentOffset: dimModel.lastContentOffset, contentInsetTop: inset) {
            return true
        }
        // W3-15 (BUG-153): the glide's duration scales with its travel (0.3 s up to 380 pt, ~0.6 s
        // for the ~766 pt hero return), so press 1 no longer starts at twice the engine's speed.
        let glide = reduceMotion ? 0 : DetailRowAnchor.anchorDuration(
            travel: DetailRowAnchor.expectedOffset(scrollTarget: target, contentInsetTop: inset) - dimModel.lastContentOffset)
        dimModel.anchorGlideSeconds = glide
        if reduceMotion {
            var transaction = Transaction()
            transaction.disablesAnimations = true
            withTransaction(transaction) { detailScrollPosition.scrollTo(y: target) }
        } else {
            withAnimation(.easeOut(duration: glide)) { detailScrollPosition.scrollTo(y: target) }
        }
        if DetailScrollProbe.enabled {
            dimModel.anchorNote = "hero-return y=0 \(note)"
        }
        return true
    }

    @discardableResult
    private func anchorPass(_ row: DetailRowID, note: String, onlyIfDrifted: Bool = false) -> Bool {
        // Codex BUG-96 r2 (P2): the sleeps swallow cancellation (`try?`), so the pass itself must
        // refuse to run once cancelled (disappear, bridge leaving idle, a newer focus change).
        guard !Task.isCancelled, focusedRow == row, bridgePhase == .idle, let rowTop = detailRowOffsets[row] else { return false }
        let inset = dimModel.contentInsetTop
        let target = DetailRowAnchor.scrollTarget(rowTop: rowTop, contentInsetTop: inset,
                                                   screenRest: DetailRowAnchor.screenRest(for: row, layout: detailLayout))
        let expected = DetailRowAnchor.expectedOffset(scrollTarget: target, contentInsetTop: inset)
        if onlyIfDrifted, abs(dimModel.lastContentOffset - expected) <= DetailRowAnchor.verifyTolerance { return true }
        // W3-15 (BUG-153): distance-scaled glide; see `heroTopPass`.
        let glide = reduceMotion ? 0 : DetailRowAnchor.anchorDuration(travel: expected - dimModel.lastContentOffset)
        dimModel.anchorGlideSeconds = glide
        if reduceMotion {
            var transaction = Transaction()
            transaction.disablesAnimations = true
            withTransaction(transaction) { detailScrollPosition.scrollTo(y: target) }
        } else {
            withAnimation(.easeOut(duration: glide)) { detailScrollPosition.scrollTo(y: target) }
        }
        lastAnchored = (row, rowTop)
        if DetailScrollProbe.enabled {
            dimModel.anchorNote = String(format: "%@ top=%.0f y=%.0f %@", String(describing: row), rowTop, target, note)
        }
        return true
    }

    /// beta.19-rc1 verdict (D2, BUG-140): ONE glass rule for the page — scrolling never changes
    /// glass. This says whether the top-block chips (`metaChip`, the parental-guide chips) and
    /// Classic's synopsis panel render flat translucent material instead of `.glassEffect`, and it
    /// is true for exactly two reasons:
    ///   - a background trailer is live behind them (`isTrailerActive`, BUG-41 item 4: re-sampling a
    ///     playing video frame every render is real GPU work for a barely visible effect), a steady
    ///     state rather than a scroll transition; or
    ///   - `DetailScrollAB` leg 2/3/4, the on-device A/B for BUG-41's attribution question.
    /// Until this change it also followed `dimModel.isScrolling`, so the chips and the panel went
    /// flat on every scroll and snapped back about 150 ms after it stopped (Steven's video, 3:39.9),
    /// while the action buttons never changed. "Neither flat" was chosen over "both flat" because
    /// flattening the buttons means swapping the button style of a FOCUSED button (an identity
    /// change) or replacing the system glass focus look. Mirrors `detailChipBackground`'s own
    /// condition; also folded into the `debug_ux6` diagnostic's `glass=` token.
    ///
    /// Covers the chips and the panel only: the action row has no glass to flatten since D9
    /// (BUG-206) made its bordered styles the shipped ones.
    private var chipGlassFlat: Bool {
        Self.chipGlassFlat(trailerActive: isTrailerActive, glassDisabled: DetailScrollAB.glassDisabled)
    }

    /// Pure truth table backing `chipGlassFlat` above, extracted so `DetailScrollProbeTests` can
    /// exhaustively cover all 4 combinations without standing up a `DetailView`/`DetailViewModel`.
    /// `nonisolated` for the same reason as `ScrollingLatch.isScrolling`: no instance/actor state
    /// involved, so tests can call it directly with no `@MainActor` hop.
    ///
    /// beta.19-rc1 verdict (D2, BUG-140): the `scrolling:` input is gone — scrolling never changes
    /// glass (see the property above).
    nonisolated static func chipGlassFlat(trailerActive: Bool, glassDisabled: Bool) -> Bool {
        trailerActive || glassDisabled
    }

    /// beta.18 verdict (BUG-127): the synopsis panel flattens under exactly the same rule as the
    /// chips (BUG-41), so the truth table is shared and testable via `DetailScrim`. beta.19-rc1
    /// verdict (D2, BUG-140): that now includes the new rule — the panel stops flattening while the
    /// page scrolls, like the chips.
    nonisolated static func panelUsesFlatFill(trailerActive: Bool, glassDisabled: Bool) -> Bool {
        chipGlassFlat(trailerActive: trailerActive, glassDisabled: glassDisabled)
    }

    /// The poster-backdrop layer only earns its keep when it would show something the plain
    /// backdrop doesn't already — skip when they're the same URL (`backgroundUrl` already falls
    /// back to poster art itself) — and only while the hero trailer isn't occupying that same area.
    private var showPosterBackdrop: Bool {
        // FEAT-32: `!isTrailerActive` is also true for the whole full-screen trailer bridge (the
        // request pauses the background loop), which used to mount this layer unseen under the
        // opaque cover. The cover is transparent on its way out now, so the layer would show
        // through the reveal as a second artwork fading over the settling still. Idle only.
        posterBackdropEnabled && posterUrl != nil && posterUrl != backgroundUrl && !isTrailerActive
            && bridgePhase == .idle
    }

    // MARK: - Sections

    private var backdropImage: some View {
        GeometryReader { geo in
            // rc14 (Steven rc13 verdict, 2026-09-30): try the larger rendition first (sharper on a
            // 4K panel); the original URL is the fallback if that file does not exist. No fallback
            // when the URL had no larger rendition to ask for (it would just repeat the same fetch).
            //
            // beta.19-rc1 verdict (I1, BUG-134): decoded at screen resolution (3840 px wide on a 4K
            // Apple TV) instead of the old fixed 1920 px cap, which stretched a 1920 px bitmap 2× on
            // a 4K panel (Steven's Oak Street pair). The URL chain above is unchanged. A pushed
            // Detail stack would otherwise pin one ~33 MB bitmap per page outside the cache, so the
            // image is released while this view is off screen and reloaded (normally a memory hit)
            // when it returns.
            CachedAsyncImage(
                string: backgroundUrl.map(DetailBackdropURL.upgraded),
                fallback: backgroundUrl.flatMap { DetailBackdropURL.upgraded($0) == $0 ? nil : $0 },
                decodeSize: .fullBleed,
                releasesWhenHidden: true
            )
                .frame(width: geo.size.width, height: geo.size.height)
                .clipped()
        }
        .ignoresSafeArea()
        // Purely decorative full-bleed background — the title/overview text drawn over it
        // already carries the same information for VoiceOver.
        .accessibilityHidden(true)
    }

    /// The poster pinned to the right 40% of the screen, behind the description (tester ask, mirrors
    /// mobile's Detail layout). Its own leading edge fades to transparent so it blends into the plain
    /// backdrop underneath instead of showing a hard seam.
    private var posterBackdropLayer: some View {
        GeometryReader { geo in
            // beta.19-rc1 verdict (I1, BUG-134): this layer fills 40 % of the screen, so it asks for
            // the larger poster file (TMDB `original`, metahub `large`; the given URL is the
            // automatic fallback) and decodes it for the size it is drawn at. A zero-sized first
            // GeometryReader pass normalizes to the old decode, so it never decodes a tiny bucket
            // and reloads.
            CachedAsyncImage(string: posterUrl,
                             decodeSize: .points(width: geo.size.width * 0.4, height: geo.size.height),
                             upgrade: .posterLarge)
                .frame(width: geo.size.width * 0.4, height: geo.size.height, alignment: .trailing)
                .clipped()
                .mask(
                    LinearGradient(
                        stops: [
                            .init(color: .clear, location: 0),
                            .init(color: .black, location: 0.3),
                            .init(color: .black, location: 1)
                        ],
                        startPoint: .leading, endPoint: .trailing
                    )
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
        }
        .ignoresSafeArea()
        // Same reasoning as backdropImage — decorative right-edge poster art, not a control.
        .accessibilityHidden(true)
    }

    /// Gradient scrims for text legibility, drawn over the backdrop (and the trailer, when present).
    /// `posterBackdropVisible` raises the trailing (right-edge) stop slightly so the poster-backdrop
    /// layer behind it (pinned to the right 40%) reads through instead of going nearly opaque black.
    /// rc14 (Steven rc13 verdict, 2026-09-30): a tester said a black overlay dulled the background
    /// image. The left 0.92 stop is what keeps the text readable and stays; the right side no longer
    /// sits under 0.85 black (now 0.30, or 0.40 over the poster layer), and the bottom fade starts
    /// at 55% of the height instead of the middle so the lower half of the art is not darkened early.
    ///
    /// beta.18 verdict (BUG-127): the horizontal stops lifted off black (0.80 / 0.30 / 0.18, 0.26
    /// over the poster layer) and the vertical fade ends at 0.70 instead of 0.85, because the
    /// synopsis now sits on its own tinted glass panel (`synopsisPanel`) and no longer needs the
    /// wall-to-wall scrim for legibility. All values live in `DetailScrim`.
    private func scrimOverlay(posterBackdropVisible: Bool) -> some View {
        ZStack {
            LinearGradient(
                colors: [
                    .black.opacity(DetailScrim.horizontalLeading),
                    .black.opacity(DetailScrim.horizontalMid),
                    .black.opacity(posterBackdropVisible ? DetailScrim.horizontalTrailingOverPoster : DetailScrim.horizontalTrailing)
                ],
                startPoint: .leading, endPoint: .trailing
            )
            LinearGradient(
                stops: [
                    .init(color: .clear, location: DetailScrim.verticalClearUntil),
                    .init(color: .black.opacity(DetailScrim.verticalBottom), location: 1.0)
                ],
                startPoint: .top, endPoint: .bottom
            )
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
    }

    /// FEAT-35 (D2): the layout switch point. Classic is today's `topBlock`, untouched.
    @ViewBuilder
    private var heroBlock: some View {
        switch detailLayout {
        case .classic:
            topBlock
        case .cinematic, .appleStyle:
            cinematicHero
        }
    }

    /// A2: one section below the hero (`DetailSectionOrder`), each call site moved as it was.
    /// A `.pending` section (Apple-style only) holds its slot unanchored until its data answers.
    @ViewBuilder
    private func detailSection(_ section: DetailSection, pending: Bool, heldHeight: CGFloat? = nil,
                               tailStop: Bool = false) -> some View {
        if let heldHeight {
            // Apple-style: emptied above focus; keeps its last on-screen height (`DetailSlotHold`).
            DetailSectionSlot(height: heldHeight)
        } else if pending {
            DetailSectionSlot(height: DetailSectionOrder.reservedHeight(section,
                                                                         posterTitlesShown: posterStyle.showTitle))
        } else {
            switch section {
            case .hero:
                // Not reached: the hero stays the page VStack's first child (`heroBlock`).
                EmptyView()
            case .companies:
                companyLogosRow(tailStop: tailStop)
                    .detailRowAnchored(.logos, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .parentalGuide:
                parentalGuideSection(tailStop: tailStop)
                    .detailRowAnchored(.parental, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .episodes:
                if let meta = model.meta {
                    EpisodesSection(
                        meta: meta,
                        episodeRatings: model.episodeRatings,
                        episodeRatingsVisibility: model.episodeRatingsVisibility,
                        episodeAction: model.episodeAction,
                        onPostPlayTitle: { postPlayRoute = TitleRoute(preview: $0) },
                        appleStyle: detailLayoutChoice == .appleStyle,
                        // Follow-up 1A: Menu in the Apple-style episodes section → hero Play; the
                        // row → nil change runs the FEAT-35 hero return (scroll to the top).
                        onMenuToHero: { heroFocus = EpisodeSectionMenu.heroTarget(playEnabled: model.isPlayEnabled) }
                    )
                    // A discrete focus region: vertical D-pad moves must land here instead of
                    // geometrically skipping from the info/network chips down to the cast row.
                    .focusSection()
                    .detailRowAnchored(.episodes, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
                }
            case .castAndCrew:
                castRow(tailStop: tailStop)
                    .detailRowAnchored(.cast, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .collection:
                collectionRow
                    .detailRowAnchored(.collection, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .trailers:
                trailersRow
                    .detailRowAnchored(.trailers, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .bonus:
                bonusRow
                    .detailRowAnchored(.bonus, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .moreLikeThis:
                moreLikeThisRow
                    .detailRowAnchored(.moreLikeThis, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .comments:
                // Codex P2 review finding (BUG-99 follow-up, round 2): TRACKED but never
                // ANCHORED. Round-1 left this section out of `detailRowAnchored` entirely —
                // "a vertical list of expandable cards whose focus moves never change
                // `focusedRow`" — which was true only because nothing here reported focus
                // in the first place; that left `focusedRow` nil both here and in the top
                // block, indistinguishable to `DetailRowAnchor.direction`. Tracking this
                // section resolves that ambiguity structurally (see `DetailRowID`'s and
                // `direction`'s doc comments); it still must never anchor — a pending
                // correction could scroll back to the section top under a later comment —
                // so `DetailView.onChange(of: focusedRow)` bails out for `row == .comments`
                // before any anchor decision runs.
                commentsSection
                    .detailRowAnchored(.comments, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
            case .about:
                // FEAT-35 (P1 §G): Cinematic's last row. Takes the normal anchor path (it is
                // not a Comments-style bail).
                // Select on a truncated About opens the full show overview in the hero's overlay
                // (same backdrop, info line and Ratings gate), owned here like every page cover.
                DetailAboutSection(rows: aboutRows, overview: overview, isFocused: focusedRow == .about,
                                   onOpenOverview: {
                                       userInteracted = true
                                       withdrawTrailerBridgeIfLeaving()
                                       showAboutOverviewSheet = true
                                   })
                    .detailRowAnchored(.about, focusedRow: $focusedRow, offsets: $detailRowOffsets, heights: compactLogoRowHeights)
                    .fullScreenCover(isPresented: $showAboutOverviewSheet) {
                        DetailSynopsisSheet(title: title, logoURL: logoUrl, overview: overview ?? "",
                                            backdropURL: backgroundUrl.map(DetailBackdropURL.upgraded),
                                            backdropFallbackURL: backgroundUrl.flatMap {
                                                DetailBackdropURL.upgraded($0) == $0 ? nil : $0
                                            },
                                            info: heroMetaLine, ratingsOn: sectionRatings)
                    }
            }
        }
    }

    /// C5 (A1.3): the Cinematic hero's synopsis (and its full-synopsis cover): for a series, the
    /// overview of the episode Play/Resume targets (`model.seriesAction`), else the show overview.
    /// See `DetailHeroSynopsis`. Classic and every other consumer keep `overview`. With About off,
    /// the hero keeps the show overview (About is where it moved).
    private var heroSynopsis: String? {
        var target: MetaVideo? = nil
        if isSeries, let action = model.seriesAction, let meta = model.meta {
            // The shared `nextUpVideoFor` rule: numbers first, then the action's video id (a Play
            // target with missing numbers is picked by id).
            let videos = meta.videos
            let refs = videos.map {
                DetailHeroSynopsis.EpisodeRef(id: $0.id, season: $0.season?.value, episode: $0.episode?.value)
            }
            if let index = DetailHeroSynopsis.playTargetIndex(
                refs, contentId: meta.id, season: action.seasonNumber?.value,
                episode: action.episodeNumber?.value, videoId: action.videoId) {
                target = videos[index]
            }
        }
        let targetOverview: String? = target?.overview
        let watched: Bool = target.map { video in
            TitleHoldMenuPolicy.episodeKey(season: video.season?.value, episode: video.episode?.value)
                .map { model.watchedEpisodeKeys.contains($0) } ?? false
        } ?? false
        return DetailHeroSynopsis.text(
            isSeries: isSeries,
            showOverview: overview,
            playTargetEpisodeOverview: targetOverview,
            episodeSpoilerHidden: EpisodeSpoilerRules.hidesSpoilers(settingOn: hideEpisodeSpoilers, isWatched: watched),
            aboutShowsOverview: aboutSectionEnabled
        )
    }

    #if DEBUG
    /// The `debug_detail_focus` probe's `play=` token: the video Play / Resume would start, as
    /// `<videoId>|s<season>e<episode>` for a series (`model.seriesAction`) or the stream video id for
    /// a movie, whitespace folded so it stays one token; `-` before the series action is known. Set
    /// even when Play is disabled (no stream source), so the season-tabs leg can see the target.
    private var debugPlayTarget: String {
        let raw: String
        if isSeries {
            guard let action = model.seriesAction else { return "-" }
            raw = "\(action.videoId)|s\(action.seasonNumber.map { "\($0.intValue)" } ?? "-")e\(action.episodeNumber.map { "\($0.intValue)" } ?? "-")"
        } else {
            raw = streamVideoId
        }
        let folded = raw.split(whereSeparator: { $0.isWhitespace }).joined(separator: "_")
        return folded.isEmpty ? "-" : folded
    }
    #endif

    /// What the format badge row asks the probe about. Movie: the title's stream video id and the
    /// type the stream picker is opened with (`preview.type`). Series: the episode Play/Resume
    /// targets (`model.seriesAction`, resolved by the same `playTargetIndex` rule as `heroSynopsis`),
    /// typed and numbered exactly as the series picker route is (`meta.type`, `action.videoId`,
    /// the action's season/episode), so the picker's live fold matches by request token. Nil until
    /// `meta` (and for a series `seriesAction`) is known: no S1E1 fallback, and a movie's embedded
    /// streams (which replace the add-on fan-out, as in the picker) are known before any probe.
    private var formatRequest: TitleFormatRequest? {
        if !isSeries {
            guard model.meta != nil else { return nil }
            return TitleFormatRequest(type: preview.type, videoId: streamVideoId, season: nil, episode: nil)
        }
        guard let action = model.seriesAction, let meta = model.meta else { return nil }
        let season = action.seasonNumber?.value
        let episode = action.episodeNumber?.value
        return TitleFormatRequest(
            type: meta.type,
            videoId: action.videoId,
            season: season.map { KotlinInt(int: Int32($0)) },
            episode: episode.map { KotlinInt(int: Int32($0)) }
        )
    }

    /// The hero's meta line facts, shared with the About overview's overlay.
    private var heroMetaLine: DetailMetaLineModel {
        let year: String? = model.meta?.releaseInfo ?? preview.releaseInfo
        let runtime: String? = model.meta?.runtime
        let ageRating: String? = model.meta?.ageRating
        let imdbRating: String? = model.meta?.imdbRating ?? preview.imdbRating
        return DetailMetaLineModel(year: year, runtime: runtime, genres: genres,
                                   ageRating: ageRating, imdbRating: imdbRating)
    }

    /// FEAT-35 "Cinematic Clean": see `DetailCinematicHero`. The action row is `actionRow` itself,
    /// so every closure, label and identifier is shared with Classic.
    private var cinematicHero: some View {
        let ratings = DetailRatings.ordered((model.meta?.externalRatings ?? []).map { DetailRatingInput($0) })
        // Review r1 #1: the reserved slot comes from settings alone (no meta-dependent id check),
        // so it never appears after first paint.
        let ratingsGateOn = DetailRatings.reservesSlot(sectionRatings: sectionRatings,
                                                       mdbListActive: model.mdbListRatingsActive)
        let synopsis: String? = heroSynopsis
        return DetailCinematicHero(
            title: title,
            logoURL: logoUrl,
            backdropURL: backgroundUrl.map(DetailBackdropURL.upgraded),
            backdropFallbackURL: backgroundUrl.flatMap { DetailBackdropURL.upgraded($0) == $0 ? nil : $0 },
            meta: heroMetaLine,
            formatRequest: formatRequest,
            formatReady: !model.isLoading,
            ratings: ratings,
            ratingsGateOn: ratingsGateOn,
            ratingsSectionOn: sectionRatings,
            overview: synopsis,
            synopsisSlotVisible: !(model.meta != nil && (synopsis ?? "").isEmpty),
            credits: DetailCredits.make(
                cast: (model.meta?.cast ?? []).map { $0.name },
                director: model.meta?.director ?? [],
                writer: model.meta?.writer ?? [],
                isSeries: isSeries,
                creators: (model.meta?.creators ?? []).map { $0.name }
            ),
            showSynopsisSheet: $showSynopsisSheet,
            heroFocus: $heroFocus,
            onOpenSynopsis: {
                userInteracted = true
                withdrawTrailerBridgeIfLeaving()
            },
            peekBand: DetailGeometry.peekBand(appleStyle: detailLayoutChoice == .appleStyle)
        ) {
            actionRow
        }
        .focused($heroHasFocus)
        // BUG-187: the Cinematic teaser is in the hero but not in `heroFocus`; forget the card too.
        .onChange(of: heroHasFocus) { _, inHero in if inHero { focusMemory.clear() } }
        // W2-A: the hero's real height for the dim ramp. Rounded, and written only on a change,
        // which happens about once per visit (the BUG-41 rule: no per-frame state writes).
        .onGeometryChange(for: CGFloat.self, of: { $0.size.height.rounded() }, action: { height in
            if height > 0, cinematicHeroHeight != height { cinematicHeroHeight = height }
        })
    }

    /// FEAT-35: the Cinematic scrim — a lighter horizontal/vertical pair plus a radial darkening
    /// centred bottom-leading under the text block. Values and the "never darker than Classic"
    /// rule live in `DetailScrim`. `scrimOverlay` (Classic) is not touched.
    private func cinematicScrimOverlay(posterBackdropVisible: Bool) -> some View {
        ZStack {
            LinearGradient(
                colors: [
                    .black.opacity(DetailScrim.cinematicHorizontalLeading),
                    .black.opacity(DetailScrim.cinematicHorizontalMid),
                    .black.opacity(posterBackdropVisible
                                   ? DetailScrim.cinematicHorizontalTrailingOverPoster
                                   : DetailScrim.cinematicHorizontalTrailing)
                ],
                startPoint: .leading, endPoint: .trailing
            )
            LinearGradient(
                stops: [
                    .init(color: .clear, location: DetailScrim.cinematicVerticalClearUntil),
                    .init(color: .black.opacity(DetailScrim.cinematicVerticalBottom), location: 1.0)
                ],
                startPoint: .top, endPoint: .bottom
            )
            GeometryReader { geo in
                RadialGradient(
                    colors: [.black.opacity(DetailScrim.cinematicRadialOpacity), .clear],
                    center: .bottomLeading,
                    startRadius: 0,
                    endRadius: geo.size.width * DetailScrim.cinematicRadialEndRadiusFraction
                )
            }
            // UX-18 (design review 2026-10-22): the meta line (year · runtime · genres · rating) and
            // the ratings line sit ABOVE the synopsis block the Batch C band was tuned for, at
            // y ≈ 0.47 and 0.52, where the composite fell to ~0.32 and both lines vanished over The
            // Simpsons' yellow key art and a white trailer frame. A shelf under the text column
            // only: black at `cinematicShelfOpacity` on the left edge fading to clear by
            // `cinematicShelfEndX` of the width, inside y `cinematicShelfTop…Bottom` with
            // `cinematicShelfSoftEdge` ramps. No box, no text shadow; still under the Classic
            // ceiling above y = 0.4 and under build 284 everywhere the tests measure.
            // Review r1 (P2-6): drawn as ONE small bitmap baked once from `cinematicShelfAlpha`
            // (the test oracle) and stretched, not a masked gradient: a `.mask` is a CALayer mask,
            // an offscreen pass at native resolution every frame on the GPU-bound page (BUG-206).
            Image(uiImage: DetailScrimShelf.image)
                .resizable()
                .interpolation(.medium)
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
    }

    /// BUG-44: header/metaLine/actionRow/genres/overview/info as ONE focus region — the same
    /// pattern as `PersonDetailView`'s BUG-34 fix (read that file's `topBlock` first for the full
    /// story). Previously each of these lived loose in the page's outer `VStack`, with only the
    /// lower rows (episodes, cast, collection, trailers, more-like-this, comments) individually
    /// `.focusSection()`'d — so from some scroll positions the focus engine found no upward
    /// candidate at all in the current column, and the tester had to detour the cursor all the way
    /// left to escape. Grouping the whole top-of-page run into one section means vertical D-pad Up
    /// from anywhere below (a horizontal row, or scrolled past the non-focusable overview `Text`)
    /// always finds a landing target in here. Unlike `PersonDetailView`'s inert `topBlock`, this one
    /// is already interactive (`actionRow`'s buttons), so no extra `.focusable()` /
    /// `.prefersDefaultFocus` scaffolding is needed — but that also means the section is never
    /// empty: `actionRow` always renders at least "Mark Watched" and "Add to Library", so it anchors
    /// the section's focusability even when Play, Watch Trailer, genres, overview and infoSection
    /// are all absent (`.focusSection()` requires *something* focusable inside it).
    private var topBlock: some View {
        // beta.18 verdict (BUG-127): the synopsis moved out of the left column into its own tinted
        // glass panel on the right (full FEAT-35 redesign comes later). Content width 1800 − panel
        // 560 − gap 40 leaves 1200 for the left column.
        HStack(alignment: .top, spacing: Theme.Spacing.xl) {
            VStack(alignment: .leading, spacing: Theme.Spacing.lg + Theme.Spacing.sm) {
                header
                metaLine
                DetailFormatBadgeRow(request: formatRequest, ready: !model.isLoading)
                actionRow
                if !genres.isEmpty {
                    Text(genres.joined(separator: " \u{2022} "))
                        // beta.18 verdict (FEAT-44): 23 -> 25 pt (`caption` -> `metaStrong`) on
                        // purpose, so the genres line matches the meta chips above it.
                        .font(Theme.Font.metaStrong)
                        .foregroundStyle(Theme.Palette.textSecondary)
                }
                infoSection
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if let overview, !overview.isEmpty {
                synopsisPanel(overview)
            }
        }
        // BUG-117: this VStack used to hug its widest child (≈1100 pt — the overview `Text`'s
        // `maxWidth: 1100` and `infoSection`'s own cap), while the season-poster shelf a few rows
        // down spans the full ≈1800 pt content width. A season poster past ≈1100 pt (Season 6/7 on
        // a long-running series) had no view directly above it inside this `.focusSection()`, so
        // D-pad Up from those posters found no candidate at all. Stretching the section to the full
        // content width gives the engine something to land on from anywhere along the shelf.
        .frame(maxWidth: .infinity, alignment: .leading)
        .focusSection()
    }

    @ViewBuilder
    private var header: some View {
        if let logoUrl, !logoUrl.isEmpty {
            // BUG-41: CachedAsyncImage over the raw AsyncImage — main-thread, uncached decodes on
            // every scroll-triggered re-render were one of the choppiness suspects. The failure
            // builder keeps the title-text fallback a plain AsyncImage gave on a bad logo URL; the
            // shimmer-during-load is the one deliberate visual delta from before (see report).
            //
            // beta.19-rc1 verdict (I1, BUG-134): Classic's logo asks for the TMDB `original` file
            // (the data keeps w500; the w500 file is the automatic fallback) and decodes it for the
            // 600×180 box it is drawn in, instead of upscaling a 500 px logo about 2.4× on 4K.
            CachedAsyncImage(string: logoUrl, contentMode: .fit,
                             decodeSize: .points(width: 600, height: 180), upgrade: .logo,
                             // BUG-152 (Steven, beta.19-rc3 verdict 2026-10-06): the title while the
                             // logo downloads instead of a grey shimmer block.
                             loading: {
                Text(title).font(Theme.Font.hero).foregroundStyle(Theme.Palette.textPrimary)
            }, failure: {
                Text(title).font(Theme.Font.hero).foregroundStyle(Theme.Palette.textPrimary)
            })
            .frame(maxWidth: 600, maxHeight: 180, alignment: .leading)
        } else {
            Text(title).font(Theme.Font.hero).foregroundStyle(Theme.Palette.textPrimary)
        }
    }

    /// Title facts handed to the player for its Info tab chips (same sources as `metaLine`).
    private var playbackMeta: PlaybackMeta {
        PlaybackMeta(
            year: { let s: String? = model.meta?.releaseInfo ?? preview.releaseInfo; return (s ?? "").isEmpty ? nil : s }(),
            runtime: { let s: String? = model.meta?.runtime; return (s ?? "").isEmpty ? nil : s }(),
            imdbRating: { let s: String? = model.meta?.imdbRating ?? preview.imdbRating; return (s ?? "").isEmpty ? nil : s }(),
            ageRating: { let s: String? = model.meta?.ageRating; return (s ?? "").isEmpty ? nil : s }(),
            genres: genres
        )
    }

    private var metaLine: some View {
        HStack(spacing: Theme.Spacing.md + 2) {
            if let year = model.meta?.releaseInfo ?? preview.releaseInfo, !year.isEmpty {
                metaChip { Text(year) }
            }
            if let runtime = model.meta?.runtime, !runtime.isEmpty {
                metaChip { Text(runtime) }
            }
            if let rating = model.meta?.imdbRating ?? preview.imdbRating, !rating.isEmpty {
                metaChip {
                    HStack(spacing: Theme.Spacing.xs - 2) {
                        Image(systemName: "star.fill").foregroundStyle(Theme.Palette.star)
                        Text(RatingFormat.oneDecimal(rating))
                    }
                }
            }
            if let age = model.meta?.ageRating, !age.isEmpty {
                // Outlined rating chip (e.g. "TV-MA"), mirroring mobile's bordered pill.
                metaChip(stroked: true) { Text(age) }
            }
            if model.isLoading { ProgressView() }
        }
        // beta.18 verdict (FEAT-44): chips read in the semibold meta token.
        .font(Theme.Font.metaStrong)
        .foregroundStyle(Theme.Palette.textSecondary)
    }

    /// P-2b (BUG-41 attribution knob) + item 4 (BUG-41 fix candidate #4): wraps padded chip content
    /// in either the shipping Liquid Glass capsule or a plain translucent capsule fill — flat
    /// whenever a trailer is actually playing behind these chips (re-sampling a live video frame
    /// every render is real GPU work for a barely-visible effect) OR on `DetailScrollAB` leg 2/3/4
    /// (`chipGlassFlat`). The single swap point shared by `metaChip` and the parental-guide chips
    /// below so the two don't duplicate the conditional. `actionRow`'s buttons are `.bordered`
    /// outright since D9 (BUG-206) and have no part in this swap.
    ///
    /// BUG-41 (beta.18): the hybrid HIG contract (`docs/design/hig-hybrid-contract.md`) treats glass
    /// as this page's RESTING-state material, so the swap back to glass when `chipGlassFlat` flips
    /// to false (the background trailer ending or being dismissed) should read as "it was there all
    /// along," not a visible pop/morph back in. `.transaction { $0.animation = nil }` forces a nil
    /// transaction on this specific swap regardless of any ambient animation up the tree (e.g.
    /// `.animation` modifiers elsewhere in `body` keyed to unrelated values) — belt-and-suspenders
    /// alongside the fact that nothing here calls `withAnimation` in the first place.
    ///
    /// beta.19-rc1 verdict (D2, BUG-140): scrolling no longer flips `chipGlassFlat` (it used to, and
    /// the glass popped flat and back on every scroll — Steven's video, 3:39.9), so the swap only
    /// happens when a background trailer starts or stops playing behind the chips. The remaining
    /// edge, by design: with a trailer playing the chips are flat while the action buttons stay
    /// glass — a steady state, not a transition during scrolling.
    @ViewBuilder
    private func detailChipBackground(@ViewBuilder _ content: () -> some View) -> some View {
        Group {
            if chipGlassFlat {
                content().background(Color.white.opacity(0.12), in: .capsule)
            } else {
                content().glassEffect(.regular, in: .capsule)
            }
        }
        .transaction { $0.animation = nil }
    }

    /// beta.18 verdict (BUG-127): fixed width of the synopsis panel (matches `DetailScrim.panelWidth`).
    /// If the four-button action row ever cannot fit the remaining 1200 pt with the longest
    /// localized labels, drop this to 520.
    private static let synopsisPanelWidth: CGFloat = DetailScrim.panelWidth

    /// beta.18 verdict (BUG-127): the synopsis on its own tinted Liquid Glass panel (flat black fill
    /// under `chipGlassFlat`, same BUG-41 rule as the chips). The panel sits over the poster
    /// backdrop layer's right 40 %; the frost showing the poster through is intended. Fallback if
    /// that reads too busy (not built): tint 0.20 while `showPosterBackdrop`.
    /// review r1 (P3-6): capped at `DetailScrim.panelMaxLines` (18, ~850 chars at 560 pt / 25 pt
    /// caption). Trade-off: the panel is not focusable, so anything past the cap is unreadable;
    /// 18 lines keeps the panel from growing into the action row while covering nearly all
    /// overviews the old 1100 pt text showed in full.
    private func synopsisPanel(_ overview: String) -> some View {
        detailPanelBackground(flat: chipGlassFlat) {
            Text(overview)
                .accessibilityIdentifier("detail_synopsis_text")
                .font(Theme.Font.synopsis)
                .foregroundStyle(Theme.Palette.textPrimary)
                .lineLimit(DetailScrim.panelMaxLines) // review r1 (P3-6): was 12
                .multilineTextAlignment(.leading)
                .frame(maxWidth: .infinity, alignment: .topLeading)
                .padding(28)
        }
        .frame(width: Self.synopsisPanelWidth)
        .fixedSize(horizontal: false, vertical: true)
        // The panel is a real AX container (the identifier on a bare background-wrapped Text was not
        // reachable from XCUITest in the first test17 run); the text carries its own id too.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("detail_synopsis_panel")
    }

    /// Mirrors `detailChipBackground` for a rounded-rect panel.
    @ViewBuilder
    private func detailPanelBackground(flat: Bool, @ViewBuilder _ content: () -> some View) -> some View {
        Group {
            if flat {
                content().background(Color.black.opacity(DetailScrim.panelFlatFill),
                                     in: .rect(cornerRadius: DetailScrim.panelCornerRadius))
            } else {
                content().glassEffect(.regular.tint(.black.opacity(DetailScrim.panelGlassTint)),
                                      in: .rect(cornerRadius: DetailScrim.panelCornerRadius))
            }
        }
        .transaction { $0.animation = nil }
    }

    /// A small Liquid Glass capsule around one metadata item (year / runtime / rating).
    private func metaChip(stroked: Bool = false, @ViewBuilder content: () -> some View) -> some View {
        detailChipBackground {
            content()
                .padding(.horizontal, Theme.Spacing.md)
                .padding(.vertical, Theme.Spacing.xs - 2)
        }
        .overlay {
            if stroked {
                Capsule().stroke(Theme.Palette.textSecondary, lineWidth: 1)
            }
        }
    }

    /// The Play / series-primary button's style: `.borderedProminent`. It was `.glassProminent`
    /// from rc8 (the teaser-glass work) until **D9 (BUG-206, 2026-10-22)**: on the Apple TV the
    /// Liquid Glass action row (`.glass` buttons inside a `GlassEffectContainer`) was the Cinematic
    /// page's largest single cost on Steven's walk (knob A/B, `docs/research/bug206-cause-hunt-
    /// 2026-10-22.md` §9, leg 4 = this swap + chips flat + dim off: 98 → 51 hitches; this swap
    /// alone, `docs/research/d9-walks-2026-10-22/`: 99 → 70 / 69 on the same walk), and Christian
    /// chose to drop the glass on this row and keep the tile-lift shadow. The bordered
    /// styles were BUG-41's leg 4 and are proven on hardware. `prominentAccentLabel()` inside the
    /// label (BUG-4, BUG-14) covers both states, so the swap is purely the button chrome.
    /// FEAT-82: `actionButtonBorderShape` keeps Start Over (a compact button) and the icon
    /// buttons following Corners.
    private func prominentActionButtonStyle<Content: View>(_ content: Content) -> some View {
        content.buttonStyle(.borderedProminent)
            .buttonBorderShape(actionButtonBorderShape)
    }

    /// FEAT-82: square with Corners = Square, the capsule otherwise.
    private var actionButtonBorderShape: ButtonBorderShape {
        DetailActionShape.isSquare(cornerRadius: posterStyle.cornerRadius) ? .roundedRectangle(radius: 0) : .capsule
    }

    /// `prominentActionButtonStyle`'s companion for the compact action-row buttons (Watch Trailer,
    /// Mark Watched, Add to Library, Start Over, Shuffle): `.bordered`, `.glass` until D9.
    private func compactActionButtonStyle<Content: View>(_ content: Content) -> some View {
        content.buttonStyle(.bordered)
            .buttonBorderShape(actionButtonBorderShape)
    }

    /// Play + library/watched controls in a plain `HStack`. Until D9 (BUG-206) this was a
    /// `GlassEffectContainer` so the glass shapes could blend as focus moved between them; the
    /// container is glass-only machinery and, with the bordered styles above, it had nothing left
    /// to coordinate and cost the page its offscreen passes.
    /// BUG-44: not its own `.focusSection()` — folded into `topBlock`'s single top-of-page section
    /// (header/metaLine/actionRow/genres/overview/info) so the section boundary can't fragment
    /// vertical navigation between this row and the content around it.
    private var actionRow: some View {
        HStack(spacing: Theme.Spacing.md) {
            if !isSeries {
                prominentActionButtonStyle(
                    Button {
                        showStreams = true
                    } label: {
                        // BUG-14: a prominent style's unfocused fill is the raw accent tint (not
                        // lifted/inverted the way focus is), so on the White theme that fill is
                        // near-white and an unmanaged label defaults to unreadable white-on-white.
                        // `prominentAccentLabel()` (proven for `.borderedProminent` sites, BUG-4;
                        // the row's style since D9) covers both states: accent-contrasting text
                        // unfocused, dark text on the near-white focus lift.
                        // beta.19-rc1 verdict (D1, BUG-137): both labels are localized
                        // (`actionLabel` takes a `LocalizedStringResource`); "Play" used to be a
                        // bare String literal, which `Label` never looks up.
                        actionButtonPadding(
                            actionLabel(
                                model.isPlayEnabled ? "Play" : "Playback unavailable",
                                systemImage: DetailActionSymbol.play,
                                primary: true
                            )
                            .font(Theme.Font.meta)
                            .prominentAccentLabel(),
                            horizontal: Theme.Spacing.lg,
                            primary: true
                        )
                    }
                )
                .tint(Theme.Palette.accent)
                .onGeometryChange(for: CGSize.self, of: { DetailActionSquare.whole($0.size) },
                                  action: { playButtonSize = $0 })
                .accessibilityIdentifier("detail_action_play")
                #if DEBUG
                .probeActionHeight("play", $debugActionHeights)
                #endif
                // C (upstream `972109f9`): grey out instead of letting the user tap into an empty
                // Streams screen when no addon/plugin/embedded/download source can serve this title.
                .disabled(!model.isPlayEnabled)
                .modifier(HoldPlayChooseSourceMenu(autoPlayFirstStreamOn: model.autoPlayFirstStreamOn,
                                                   isPlayEnabled: model.isPlayEnabled) {
                    forceManualPlay = true
                    showStreams = true
                })
                // FEAT-35: the `.defaultFocus` target (no visual effect; Classic lands here anyway).
                .focused($heroFocus, equals: .play)
            } else if let action = model.seriesAction, let meta = model.meta {
                prominentActionButtonStyle(
                    Button {
                        model.noteSeriesPlayStarted(action)
                        seriesPlay = SeriesPlayRoute(meta: meta, action: action)
                    } label: {
                        // BUG-14: see the non-series Play button above.
                        // beta.19-rc1 verdict (D1, BUG-137): `action.label` is already localized by
                        // Kotlin (`SeriesContinuity.kt`), so it goes through `actionLabel(verbatim:)`;
                        // the unavailable caption is a localized resource.
                        actionButtonPadding(
                            Group {
                                if model.isPlayEnabled {
                                    actionLabel(verbatim: action.label, systemImage: DetailActionSymbol.play, primary: true)
                                } else {
                                    actionLabel("Playback unavailable", systemImage: DetailActionSymbol.play, primary: true)
                                }
                            }
                            .font(Theme.Font.meta)
                            .prominentAccentLabel(),
                            horizontal: Theme.Spacing.lg,
                            primary: true
                        )
                    }
                )
                .tint(Theme.Palette.accent)
                .onGeometryChange(for: CGSize.self, of: { DetailActionSquare.whole($0.size) },
                                  action: { playButtonSize = $0 })
                .accessibilityIdentifier("detail_action_play")
                #if DEBUG
                .probeActionHeight("play", $debugActionHeights)
                #endif
                // C (upstream `972109f9`): same gate as the movie Play button above.
                .disabled(!model.isPlayEnabled)
                .modifier(HoldPlayChooseSourceMenu(autoPlayFirstStreamOn: model.autoPlayFirstStreamOn,
                                                   isPlayEnabled: model.isPlayEnabled) {
                    model.noteSeriesPlayStarted(action)
                    seriesPlay = SeriesPlayRoute(meta: meta, action: action, forceManual: true)
                })
                // FEAT-35: same `.defaultFocus` target as the movie Play button.
                .focused($heroFocus, equals: .play)
            }

            // FEAT-35: Cinematic only, and only with a saved position to discard. Right after
            // Play/Resume, before Watch Trailer.
            if showsStartOver {
                startOverButton
            }

            if model.trailerVideoURL != nil {
                // Explicit, focusable "watch it full screen" entry point (tester request — the
                // background hero loop below is muted and deliberately NON-focusable, since a
                // floating control over the hero area would be unreachable once the focus engine
                // routes Up-navigation to the tab bar; see `TrailerHeroPlayerView.swift`). Living
                // in the ordinary action-row focus flow instead, this just hands the already-
                // resolved hero trailer URL to the same `trailerPlayback` full-screen-cover
                // machinery the "Trailers & Extras" row uses below, which also takes care of
                // pausing/tearing down the background player for free (both are gated on
                // `trailerPlayback == nil`).
                compactActionButtonStyle(
                    Button {
                        if let trailer = model.trailerVideoURL {
                            // C3: same video as the Detail hero background loop — the canonical
                            // title key is correct here (see `TrailerPlaybackItem.zoomKey`).
                            model.trailerPlayback = TrailerPlaybackItem(
                                id: "hero-trailer", url: trailer, title: title, zoomKey: model.trailerZoomKey,
                                videoId: model.trailerVideoId
                            )
                        }
                    } label: {
                        actionButtonPadding(
                            actionLabel("Watch Trailer", systemImage: DetailActionSymbol.trailer)
                                .font(Theme.Font.meta),
                            horizontal: Theme.Spacing.md
                        )
                    }
                )
                .focused($heroFocus, equals: .trailer)
                .accessibilityIdentifier("detail_action_trailer")
                #if DEBUG
                .probeActionHeight("trailer", $debugActionHeights)
                #endif
            }

            // O1b review round 2 (2b-3): the label and the press take the same value, read once per build.
            let watched = model.watchedAction
            compactActionButtonStyle(
                Button {
                    model.toggleWatched(watched)
                } label: {
                    actionButtonPadding(
                        actionLabel(
                            watched.label ? "Watched" : "Mark Watched",
                            systemImage: watched.label ? DetailActionSymbol.watchedOn : DetailActionSymbol.watchedOff
                        )
                        .font(Theme.Font.meta)
                        // W3-17 (BUG-205): the active colour lives on the glyph, not on a button
                        // tint, so focus leaving the button restores at the same speed as its neighbours.
                        .detailActiveGlyph(active: watched.label),
                        horizontal: Theme.Spacing.md
                    )
                }
            )
            // Review r1 #2: identity only (a move between hero buttons is user input).
            .focused($heroFocus, equals: .watched)
            .accessibilityIdentifier("detail_action_watched")
            #if DEBUG
            .probeActionHeight("watched", $debugActionHeights)
            #endif

            compactActionButtonStyle(
                Button {
                    model.toggleLibrary()
                } label: {
                    actionButtonPadding(
                        actionLabel(
                            model.isSaved ? "In Library" : "Add to Library",
                            systemImage: model.isSaved ? DetailActionSymbol.libraryIn : DetailActionSymbol.libraryAdd
                        )
                        .font(Theme.Font.meta)
                        .detailActiveGlyph(active: model.isSaved),
                        horizontal: Theme.Spacing.md
                    )
                }
            )
            .focused($heroFocus, equals: .library)
            .accessibilityIdentifier("detail_action_library")
            #if DEBUG
            .probeActionHeight("library", $debugActionHeights)
            #endif

            // Episode shuffle: series only, and only while the global switch is on. Last in the
            // row so the existing buttons keep their positions. On for this show = the accent on
            // the glyph plus the filled shuffle symbol (W3-17), the same active treatment as
            // Watched / In Library.
            if model.shuffleOffered {
                compactActionButtonStyle(
                    Button {
                        // Opening the sheet counts as interacting: no auto-play trailer over it,
                        // and a trailer bridge still leaving is withdrawn rather than stacked.
                        userInteracted = true
                        withdrawTrailerBridgeIfLeaving()
                        showShuffleSheet = true
                    } label: {
                        actionButtonPadding(
                            actionLabel(
                                model.shuffleSettings.enabled ? "Shuffle On" : "Shuffle",
                                systemImage: DetailActiveGlyph.glyph(active: model.shuffleSettings.enabled,
                                                                     onGlyph: DetailActiveGlyph.shuffleOnGlyph,
                                                                     offGlyph: DetailActiveGlyph.shuffleOffGlyph)
                            )
                            .font(Theme.Font.meta)
                            .detailActiveGlyph(active: model.shuffleSettings.enabled),
                            horizontal: Theme.Spacing.md
                        )
                    }
                )
                .focused($heroFocus, equals: .shuffle)
                .accessibilityIdentifier("detail_action_shuffle")
                #if DEBUG
                .probeActionHeight("shuffle", $debugActionHeights)
                #endif
            }
        }
    }

    /// FEAT-35 (D9): in Cinematic the secondary buttons are always round icon-only buttons and
    /// Play/Resume always keeps its label, so the row fits the 900 pt text column beside the
    /// credits. Classic keeps FEAT-9's setting for every button, exactly as before.
    private func usesIconOnlyLabel(primary: Bool) -> Bool {
        detailLayout == .cinematic ? !primary : actionIconsOnly
    }

    /// Review r1 #2: once, when the series Play button first mounts (enabled), move focus onto it —
    /// Cinematic only, only while focus is still in the hero where the engine first put it and the
    /// user has not pressed anything. Re-checked after one runloop turn so the new button is
    /// focusable. Review r2 #1: the claim latches only when `onChange(of: heroFocus)` sees focus
    /// land on Play (or Play is read back after the retry delay); if it did not land, one retry
    /// while the rules still hold, then it gives up. Every attempt re-checks the user-input gates.
    private func claimLatePlayFocusIfNeeded() {
        func shouldClaim() -> Bool {
            DetailLatePlayFocus.shouldClaim(isCinematic: detailLayout == .cinematic,
                                            alreadyClaimed: didClaimLatePlayFocus,
                                            userInteracted: userInteracted,
                                            userMovedInHero: userMovedInHero,
                                            heroHasFocus: heroHasFocus,
                                            playEnabled: model.isPlayEnabled,
                                            currentFocus: heroFocus)
        }
        guard !latePlayClaimPending,
              Date().timeIntervalSince(detailAppearedAt) < DetailLatePlayFocus.claimWindow,
              shouldClaim() else { return }
        latePlayClaimPending = true
        Task { @MainActor in
            defer { latePlayClaimPending = false }
            await Task.yield()
            for _ in 0..<DetailLatePlayFocus.maxClaimAttempts {
                guard shouldClaim() else { return }
                heroFocus = .play
                try? await Task.sleep(for: DetailLatePlayFocus.retryDelay)
                if didClaimLatePlayFocus { return }
                if heroFocus == .play, heroHasFocus {
                    didClaimLatePlayFocus = true
                    return
                }
            }
        }
    }

    /// `.onChange(of: focusedRow)`'s body (everything the BUG-194 gate may hold and replay).
    private func handleFocusRowChange(old: DetailRowID?, new row: DetailRowID?) {
        // BUG-187: focus settled on a row with no remembered card; forget the last one.
        if let row, !DetailFocusRestore.tracks(row) { focusMemory.clear() }
        // Batch G device pass: leaving the hero for a row is interacting (see
        // `fireAutoPlayTrailer`); the auto-play trailer must not start under the rows.
        if row != nil, !userInteracted { userInteracted = true }
        dimModel.motionSamples.removeAll(keepingCapacity: true)
        // D-3 (review P3-a): a pending Down settle belongs to the focus visit that armed it.
        dimModel.downSettlePending = nil
        // FEAT-35: a pending hero return belongs to the focus visit that armed it.
        dimModel.awaitingHeroReturn = false
        // Codex P2 review finding (BUG-99 follow-up): ownership of the last anchor pass is
        // cleared on EVERY focus change, whichever direction it turns out to be — a stale
        // `lastAnchored` from the row that just lost focus must never let the relayout pass
        // below anchor the newly-focused row on its behalf.
        lastAnchored = nil
        guard let row else {
            detailAnchorTask?.cancel()
            detailAnchorTask = nil
            dimModel.awaitingRevealRow = nil
            dimModel.awaitingRevealNote = nil
            // FEAT-35 (P1 §F): any row → Cinematic hero scrolls back to y = 0 (dim → 0).
            // A focus loss to a push or a cover also lands here; `heroTopPass` refuses it
            // unless focus is genuinely inside the hero (`heroHasFocus`).
            if detailLayout == .cinematic, DetailRowAnchor.heroReturn(old: old, new: nil) {
                armHeroReturn()
                return
            }
            if DetailScrollProbe.enabled { dimModel.anchorNote = "none" }
            return
        }
        detailAnchorTask?.cancel()
        // Codex P2 review finding (BUG-99 follow-up, round 2): Comments is now a TRACKED
        // row (`commentsSection` carries `.detailRowAnchored(.comments, …)` above) but must
        // still never anchor or straddle-check — bail out here, before `DetailRowAnchor
        // .direction` runs at all, exactly like the `guard let row else` branch above does
        // for the top block.
        guard row != .comments else {
            dimModel.awaitingRevealRow = nil
            dimModel.awaitingRevealNote = nil
            if DetailScrollProbe.enabled { dimModel.anchorNote = "comments free" }
            return
        }
        // FEAT-35 (P1 §F + correction 9): Down out of the Cinematic hero anchors the first
        // row at its rest (`DetailRowAnchor.screenRest(for:layout:)`) in ONE blended motion, replacing the BUG-99 Down settle for
        // this transition only. Only when the page is at its top: focus restored to a deep
        // row after a push or cover also reads nil → row and must take the ordinary path.
        if detailLayout == .cinematic,
           DetailRowAnchor.heroExit(old: old, new: row,
                                    pageAtTop: DetailRowAnchor.isAtTop(contentOffset: dimModel.lastContentOffset,
                                                                       contentInsetTop: dimModel.contentInsetTop)) {
            startBlendAnchor(row, fallbackNote: "blend-fallback+hero-exit", revealNote: "hero-exit")
            return
        }
        // `focusedRow` now reports `.comments` (never nil) while focus is inside it, so
        // `old == nil` unambiguously means "first entry from the top block" — see
        // `DetailRowAnchor.direction`'s doc comment for why the old
        // `contentOffset`/`lastKnownTop` heuristic this replaced was wrong.
        let direction = DetailRowAnchor.direction(
            old: old,
            oldTop: old.flatMap { detailRowOffsets[$0] },
            newTop: detailRowOffsets[row] ?? 0
        )
        switch direction {
        case .up:
            startBlendAnchor(row, fallbackNote: "blend-fallback")
        case .down:
            // BUG-99: no blend arm, no fallback pass, no verify pass — leave the engine's
            // own reveal running unmodified. One task waits for it to settle, then
            // straddle-checks the result and anchors only if the header needs rescuing.
            dimModel.awaitingRevealRow = nil
            dimModel.awaitingRevealNote = nil
            let settleToken = UUID()
            dimModel.downSettlePending = settleToken
            detailAnchorTask = Task { @MainActor in
                // D-3 (review P3-a): however this task ends, it releases only its own mark.
                defer { if dimModel.downSettlePending == settleToken { dimModel.downSettlePending = nil } }
                try? await Task.sleep(nanoseconds: UInt64(DetailRowAnchor.settleCheckDelay * 1_000_000_000))
                guard !Task.isCancelled, focusedRow == row, bridgePhase == .idle,
                      let rowTop = detailRowOffsets[row] else {
                    // D-3 (review P3-a): not superseded (no newer focus change cancelled it) and the
                    // page is still, so the latch edge this mark held back is decided here instead.
                    if !Task.isCancelled, bridgePhase == .idle, !dimModel.isScrolling { settleCompactLogoBand() }
                    return
                }
                // The row's on-screen top is `rowTop − contentOffset` on this runtime: the
                // anchor's own `scrollTo(y: rowTop + inset − rest)` lands at `y − inset`,
                // i.e. `contentOffset == rowTop − rest` at rest, which is also the
                // `(top − off) − screenRest(for: row, layout:)` residual the UI test reads. No inset term here — with
                // it the check would overshoot by the inset (157 pt on the fixture) and a
                // header sitting under the scrim would read as free.
                let screenTop = rowTop - dimModel.lastContentOffset
                // D-3 (review P3-a): resolved — release the mark before deciding so the anchor
                // glide's own latch edge (below) is free to settle the compact logo's band.
                if dimModel.downSettlePending == settleToken { dimModel.downSettlePending = nil }
                let decision = DetailRowAnchor.decision(direction: .down, screenTop: screenTop,
                                                        screenRest: DetailRowAnchor.screenRest(for: row, layout: detailLayout))
                switch decision {
                case .anchor:
                    _ = anchorPass(row, note: "down-straddle")
                case .free:
                    // The engine's reveal is this visit's rest: the band is decided here.
                    settleCompactLogoBand()
                    // A free row is not this pass's rest — a later layout change under it
                    // must not pull it up to the anchor either. `lastAnchored` is already
                    // nil (cleared at the top of this handler and never set by this branch,
                    // since `anchorPass` was not called), so the relayout pass below's
                    // `lastAnchored?.row == focusedRow` guard already excludes this row (see
                    // `.onChange(of: detailRowOffsets)` below).
                    if DetailScrollProbe.enabled {
                        // `top=` stays in CONTENT space like `anchorPass`'s note: the UI test derives the
                        // on-screen rest as `(top − off) − screenRest(for: row, layout:)`. `screen=` is the settled on-screen top.
                        dimModel.anchorNote = String(format: "%@ top=%.0f screen=%.0f free", String(describing: row), rowTop, screenTop)
                    }
                }
                // Publish the geometry sample once, AT REST, for the probe (never per
                // frame) — same as the Up path, so the UI test still gets a sample per
                // step regardless of direction.
                try? await Task.sleep(nanoseconds: 350_000_000)
                if !Task.isCancelled, DetailScrollProbe.enabled { dimModel.scrollGeoNote = dimModel.geometrySample }
                // D-3 (review P3-a): an anchor that did not move the page (already at its rest)
                // has no latch edge to settle on; a moving one settles there (idempotent).
                if !Task.isCancelled, decision == .anchor, !dimModel.isScrolling { settleCompactLogoBand() }
            }
        }
    }

    /// BUG-187: a tracked row's card took (or left) focus. Writes the box, never view state —
    /// except the probe's key, and only under `DetailFocusProbe`.
    private func noteDetailFocus(_ row: DetailRowID, _ key: String?) {
        focusMemory.note(row: row, key: key)
        #if DEBUG
        if DetailFocusProbe.enabled, let key, detailFocusProbeKey != key { detailFocusProbeKey = key }
        #endif
    }

    /// BUG-187 fallback: back from a push off a remembered card, put focus back on it if the
    /// engine's own restoration does not. FEAT-79's rungs (`DetailFocusRestore.rungs`); every rung
    /// stands down after a viewer press or swipe (`ViewerInputClock`) or a newer appearance, and
    /// the row request is retired afterwards so a row remounting later never re-applies it.
    private func restoreDetailFocusIfArmed() {
        let memory = focusMemory
        guard let target = memory.takeArmedTarget() else { return }
        let generation = memory.beginRestore()
        let started = ProcessInfo.processInfo.systemUptime
        memory.goLive((target.row, target.key), startedAt: started)
        popRestoreRow = target.row
        popRestoreKey = target.key
        // Device-pass probe (Test 2 reads the console, not the label), every build: the restore went live.
        if DetailFocusProbe.enabled { NSLog("[DetailPop] live row=%@ key=%@", "\(target.row)", target.key) }
        for rung in DetailFocusRestore.rungs {
            DispatchQueue.main.asyncAfter(deadline: .now() + rung.delay) {
                guard memory.isCurrent(generation),
                      !ViewerInputClock.shared.hasInput(since: started) else { return }
                applyDetailFocusRung(row: target.row, key: target.key, force: rung.force, via: "ladder")
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + DetailFocusRestore.retireDelay) {
            guard memory.isCurrent(generation) else { return }
            detailFocusRestore = .none
            endPopRestore(reason: "retire")
        }
    }

    /// BUG-194 (Steven rc11; his config and the Wave 1 config both logged `moves=3`): the engine's
    /// late pop restoration took focus off the card with no viewer input since the pop
    /// (`DetailPopGate.Decision.regrab`). Take the card back on the next runloop turn, once the rows'
    /// own focus state has caught up with the move, instead of at the 0.8 s free rung: the stray
    /// now lasts a frame or two, not ~230 ms on Play. The late rungs stay as the fallback for a
    /// dropped write; a viewer input or a newer restore in between stands this down.
    /// It runs one run-loop turn after the stray, not after Home's 0.15 s `regrabDefer`: the input clock
    /// stamps Siri Remote presses and swipes at begin, ahead of the focus move they cause. What it
    /// cannot see (VoiceOver, a thumbstick) is undone, and strays before the first landing spend the
    /// budget; see the residuals at `DetailPopGate.maxRegrabs`.
    private func regrabPopTarget(row: DetailRowID, key: String) {
        let memory = focusMemory
        let generation = memory.currentGeneration
        let n = memory.popRegrabs
        DispatchQueue.main.async {
            guard DetailPopGate.regrabStillWanted(
                current: memory.isCurrent(generation), restoreLive: memory.restoreLive,
                inputSincePop: ViewerInputClock.shared.hasInput(since: memory.popStartedAt)) else { return }
            applyDetailFocusRung(row: row, key: key, force: true, via: "regrab-\(n)")
        }
    }

    /// BUG-194: the live pop restore is over; the page anchors normally again. A focus change the
    /// gate held is replayed now, but only when focus is still where that change left it (a later
    /// change has already run the handler for itself).
    /// `reason`: `retire` (the request's 1.3 s retire) or `viewer` (a recorded viewer input), for the probe.
    private func endPopRestore(reason: String) {
        guard popRestoreRow != nil || focusMemory.restoreLive else { return }
        // Every build (BUG-194 rc11): `regrabs=` stray landings re-grabbed, `away=` ms focus spent off
        // the card after its first landing (the "second move"; ~230 ms before the re-grab).
        if DetailFocusProbe.enabled {
            // `input=` (review r3 P3-2.1): which input ended it. A resting thumb that rolls 40 pt on the
            // clickpad records `.swipe`, releases the restore and leaves the engine's Play stray in
            // place (the BUG-187 symptom): `via=viewer input=swipe` with no deliberate press. `-` for a
            // retire, where the clock's last kind is older than the pop.
            NSLog("[DetailPop] end row=%@ key=%@ moves=%d held=%d landed=%d regrabs=%d away=%d via=%@ input=%@ focused=%@ idx=%@",
                  popRestoreRow.map { "\($0)" } ?? "-", popRestoreKey ?? "-", focusMemory.popMoves,
                  focusMemory.heldFocusChange == nil ? 0 : 1,
                  focusMemory.popLandedAt.map { Int(($0 - focusMemory.popStartedAt) * 1000) } ?? -1,
                  focusMemory.popRegrabs,
                  Int(focusMemory.awayTime(at: ProcessInfo.processInfo.systemUptime) * 1000), reason,
                  reason == "viewer" ? ViewerInputClock.shared.lastKindLabel : "-",
                  focusedRow.map { "\($0)" } ?? "-", popProbeFocusedKey)
        }
        let held = focusMemory.endRestore()
        popRestoreRow = nil
        popRestoreKey = nil
        if let held, focusedRow == held.new { handleFocusRowChange(old: held.old, new: held.new) }
    }

    /// BUG-187: one rung. Cast and Studios focus states live here; Collection and More Like This
    /// own theirs, so they get the request and apply the same rule (`DetailFocusRestore.shouldApply`).
    /// `via`: `ladder` (the timed rungs) or `regrab-<n>` (BUG-194 rc11, the gate's re-grab), for the probe.
    private func applyDetailFocusRung(row: DetailRowID, key: String, force: Bool, via: String) {
        switch row {
        case .cast:
            // A4.4: the card's stable key (`DetailCreditItem.key`), applied as is.
            let current = focusedCastKey
            guard DetailFocusRestore.shouldApply(force: force, current: current, target: key) else {
                logPopRungSkipped(row: row, key: key, force: force, via: via, current: current)
                return
            }
            logPopRung("applied", row: row, key: key, force: force, via: via)
            focusedCastKey = key
        case .logos:
            let current = focusedCompanyIndex.map(String.init)
            guard let index = Int(key),
                  DetailFocusRestore.shouldApply(force: force, current: current, target: key) else {
                logPopRungSkipped(row: row, key: key, force: force, via: via, current: current)
                return
            }
            logPopRung("applied", row: row, key: key, force: force, via: via)
            focusedCompanyIndex = index
        case .collection, .moreLikeThis:
            // The row applies it (or not) with the same rule; logged only when focus is not already
            // on that card, where the row would apply nothing.
            if !(focusedRow == row && focusMemory.row == row && focusMemory.key == key) {
                logPopRung("sent", row: row, key: key, force: force, via: via)
            } else {
                logPopRungSkipped(row: row, key: key, force: force, via: via, current: key)
            }
            detailFocusRestore = DetailFocusRestoreRequest(row: row, key: key, force: force,
                                                           generation: detailFocusRestore.generation + 1)
        default:
            break
        }
    }

    // MARK: BUG-194 `[DetailPop]` probe lines (`-debug.detailFocusProbe YES`, every build)

    /// Milliseconds since the pop: every line's `t=`.
    private func popProbeMs(_ now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Int {
        Int((now - focusMemory.popStartedAt) * 1000)
    }

    /// The focused card's key in the focused row, read from the rows' own focus state (the DEBUG
    /// label's `detailFocusProbeKey` is never written in Release).
    private var popProbeFocusedKey: String {
        switch focusedRow {
        case .cast: focusedCastKey ?? "-"
        case .logos: focusedCompanyIndex.map(String.init) ?? "-"
        case .collection, .moreLikeThis: (focusMemory.row == focusedRow ? focusMemory.key : nil) ?? "-"
        default: "-"
        }
    }

    private func logPopRung(_ verb: String, row: DetailRowID, key: String, force: Bool, via: String) {
        guard DetailFocusProbe.enabled else { return }
        NSLog("[DetailPop] rung %@ row=%@ key=%@ force=%d t=%d via=%@", verb, "\(row)", key, force ? 1 : 0,
              popProbeMs(), via)
    }

    /// A rung that applies nothing, logged for the gate's re-grab only (`via=regrab-<n>`; the timed
    /// ladder's refusals are the normal case and stay silent). A re-grab that `shouldApply` refuses
    /// still spends one of the three, so without this line it is a `stray … regrab=1` followed by
    /// nothing (review r3 P3-2.3). `current=` is the row's focused card key (`-` when none): the
    /// rows' focus state not yet nil, or a cast index gone after the reload.
    private func logPopRungSkipped(row: DetailRowID, key: String, force: Bool, via: String, current: String?) {
        guard DetailFocusProbe.enabled, via.hasPrefix("regrab") else { return }
        NSLog("[DetailPop] rung skipped row=%@ key=%@ force=%d t=%d via=%@ current=%@", "\(row)", key,
              force ? 1 : 0, popProbeMs(), via, current ?? "-")
    }

    /// The hero's focus changed while a restore is live (review r3 P3-2.4). `new=` the hero button
    /// (`-` when focus left the hero). Probe-only.
    private func logPopHero(new: DetailHeroFocus?) {
        guard DetailFocusProbe.enabled, focusMemory.restoreLive else { return }
        NSLog("[DetailPop] hero new=%@ t=%d", new.map { "\($0)" } ?? "-", popProbeMs())
    }

    /// A landing on the target row: `n=` counts landings, `away=` is the time off the card so far,
    /// `idx=` the card the row's own focus state reports (`-` when focus sits on a row stand-in such
    /// as BUG-188's `UIKitFocusableFillerItem`, where the row binding is set and the card state is
    /// nil; the landing still counts, so no re-grab runs, and `idx=-` is the tell).
    private func logPopLanding(row: DetailRowID, key: String, now: TimeInterval) {
        guard DetailFocusProbe.enabled else { return }
        NSLog("[DetailPop] land row=%@ key=%@ t=%d n=%d away=%d idx=%@", "\(row)", key, popProbeMs(now),
              focusMemory.popLandings, Int(focusMemory.awayTime(at: now) * 1000), popProbeFocusedKey)
    }

    /// Focus went off the target: where (`to=` the row, `hero`, or `-` outside the page's rows; `item=`
    /// the UIKit item and its window origin), whether the card had landed, and whether it is re-grabbed.
    private func logPopStray(to row: DetailRowID?, now: TimeInterval, regrab: Bool) {
        guard DetailFocusProbe.enabled else { return }
        NSLog("[DetailPop] stray to=%@ item=%@ t=%d landed=%d regrab=%d n=%d",
              row.map { "\($0)" } ?? (heroHasFocus ? "hero" : "-"), DetailFocusProbe.focusedItemSummary(),
              popProbeMs(now), focusMemory.popLandedAt == nil ? 0 : 1, regrab ? 1 : 0, focusMemory.popRegrabs)
    }

    /// FEAT-35: Start Over sits in the row only in Cinematic, and only when there is a saved
    /// position (`DetailViewModel.hasResumableProgress`).
    private var showsStartOver: Bool {
        detailLayout == .cinematic && model.hasResumableProgress
    }

    /// FEAT-35 Start Over: the Orivio batch's Continue Watching "Start Over" path, reached from
    /// Detail — the same stream-picker covers as Play/Resume with `startFromBeginning: true`.
    private var startOverButton: some View {
        compactActionButtonStyle(
            Button {
                if isSeries {
                    guard let action = model.seriesAction, let meta = model.meta else { return }
                    model.noteSeriesPlayStarted(action)
                    seriesPlay = SeriesPlayRoute(meta: meta, action: action, startFromBeginning: true)
                } else {
                    startOverMovie = true
                    showStreams = true
                }
            } label: {
                actionButtonPadding(
                    actionLabel("Start Over", systemImage: DetailActionSymbol.startOver)
                        .font(Theme.Font.meta),
                    horizontal: Theme.Spacing.md
                )
            }
        )
        .disabled(!model.isPlayEnabled)
        .focused($heroFocus, equals: .startOver)
        .accessibilityIdentifier("detail_start_over")
        #if DEBUG
        .probeActionHeight("startover", $debugActionHeights)
        #endif
    }

    /// FEAT-9: the underlying `Label` for one action-row button — icon + text normally, icon-only
    /// (with the title preserved for VoiceOver) when `actionIconsOnly` is on.
    ///
    /// beta.19-rc1 verdict (D1, BUG-137; Steven's French screenshot showed Play, Watch Trailer, Mark
    /// Watched and Add to Library in English): the title is a `LocalizedStringResource`, resolved
    /// with `String(localized:)`. It used to be a `String`, and `Label(String, …)` never looks a
    /// `String` up in the catalog — so only the one label that was already wrapped in
    /// `String(localized:)` (Playback unavailable) was translated. Every key used here already has a
    /// translation; the call sites pass plain literals (English in code).
    @ViewBuilder
    private func actionLabel(_ title: LocalizedStringResource, systemImage: String, primary: Bool = false) -> some View {
        actionLabelBody(String(localized: title), systemImage: systemImage, primary: primary)
    }

    /// D1: the same label for a title that is already localized text, such as the series Play/Resume
    /// caption Kotlin builds (`SeriesContinuity.kt`). Shown exactly as given.
    @ViewBuilder
    private func actionLabel(verbatim title: String, systemImage: String, primary: Bool = false) -> some View {
        actionLabelBody(title, systemImage: systemImage, primary: primary)
    }

    /// D1: the one body behind both `actionLabel` overloads (icon + text, or icon-only with the
    /// title kept for VoiceOver).
    @ViewBuilder
    private func actionLabelBody(_ title: String, systemImage: String, primary: Bool) -> some View {
        if usesIconOnlyLabel(primary: primary) {
            // FEAT-82: icon-only secondary glyphs are scaled to one optical size (see
            // `DetailActionGlyphScale`); a `scaleEffect` changes no layout, so the platters stay.
            Label {
                Text(title)
            } icon: {
                Image(systemName: systemImage)
                    .scaleEffect(DetailActionGlyphScale.scale(for: systemImage))
            }
            .labelStyle(.iconOnly)
            .accessibilityLabel(Text(title))
        } else {
            Label(title, systemImage: systemImage)
        }
    }

    /// FEAT-9: shared padding for action-row buttons — the normal asymmetric horizontal/vertical
    /// padding, or symmetric padding (pills go square-ish around the bare icon) when icons-only.

    /// FEAT-82: the fixed label frame for a SECONDARY icon-only button (Corners = Square and Play
    /// measured), else nil; the style's insets around it make the button a square as tall as Play.
    /// Play never takes it (it is the measure), and Classic's text labels never do (review r1 P1: a
    /// square frame on "Watch Trailer" squashed it).
    private var squareLabelSize: CGSize? {
        guard let side = DetailActionSquare.side(playHeight: playButtonSize.height),
              DetailActionSquare.applies(isSquare: DetailActionShape.isSquare(cornerRadius: posterStyle.cornerRadius),
                                         iconOnly: usesIconOnlyLabel(primary: false), side: side) else { return nil }
        return DetailActionSquare.labelSize(side: side, playLabel: playLabelSize, playButton: playButtonSize)
    }
    /// Rounded / Round: the shared minimum label height (nil in Square, which cuts the secondaries
    /// to Play's height instead, and until a secondary has been measured).
    private var matchedLabelHeight: CGFloat? {
        DetailActionSquare.matchedLabelHeight(
            isSquare: DetailActionShape.isSquare(cornerRadius: posterStyle.cornerRadius),
            tallestSecondaryLabel: secondaryLabelHeight)
    }
    private func actionButtonPadding<Content: View>(_ content: Content, horizontal: CGFloat, primary: Bool = false) -> some View {
        Group {
            if usesIconOnlyLabel(primary: primary) {
                // FEAT-82 device pass (2026-10-20): the square is cut on the LABEL (icon + padding),
                // so the button style adds the same insets to every button and the secondaries come
                // out equal and as tall as Play. A fixed frame on the Button itself did not do that
                // on hardware: the style drew its platter outside the frame, so the squares
                // overlapped their gaps and sat shorter than Play.
                content.padding(Theme.Spacing.md)
                    // Read before any frame below, so it is the label's natural height.
                    .onGeometryChange(for: CGFloat.self, of: { primary ? 0 : $0.size.height.rounded() },
                                      action: { if !primary, $0 > secondaryLabelHeight { secondaryLabelHeight = $0 } })
                    .modifier(DetailActionSquareLabel(size: primary ? nil : squareLabelSize))
                    .frame(minHeight: matchedLabelHeight)
            } else {
                content
                    .padding(.horizontal, horizontal)
                    .padding(.vertical, Theme.Spacing.xxs + 2)
                    // Rounded / Round: Play's text label is as tall as the icon buttons beside it.
                    .frame(minHeight: primary ? matchedLabelHeight : nil)
            }
        }
        // FEAT-82 (wave3 UI leg, 2026-10-22): Play's padded label is measured in BOTH branches.
        // Cinematic's Play is a text label, never icon-only; measured only in the icon-only branch
        // (rc11, 3cf873994), it was never read there, so the squares never applied in Cinematic.
        .onGeometryChange(for: CGSize.self, of: { primary ? DetailActionSquare.whole($0.size) : .zero },
                          action: { if primary { playLabelSize = $0 } })
    }

    /// A4.4 (C10): the Cast row's cards, cast then crew (`DetailCreditRow`), every layout.
    private var creditRowItems: [DetailCreditItem] { derivedMeta().credits }
    private func buildCreditRowItems() -> [DetailCreditItem] {
        let items = DetailCreditRow.items(cast: model.meta?.cast ?? [], crew: model.meta?.crew ?? [],
                                          creators: model.meta?.creators ?? [],
                                          actorLimit: detailLayoutChoice == .appleStyle ? Self.appleStyleActorLimit : nil)
        #if DEBUG
        if !debugCastIdsReleased {
            return items.map { DetailCreditItem(key: $0.key, kind: $0.kind, name: $0.name, subtitle: $0.subtitle,
                                                photo: $0.photo, tmdbId: nil) }
        }
        // `-debug.detailCastIdsFromCard <n>`: once released, only cards from index n on carry an id
        // (the first id card beyond the built cards, review finding A's late-card scenario).
        let firstWithId = UserDefaults.standard.integer(forKey: "debug.detailCastIdsFromCard")
        if firstWithId > 0 {
            return items.enumerated().map { index, item in
                DetailCreditItem(key: item.key, kind: item.kind, name: item.name, subtitle: item.subtitle,
                                 photo: item.photo, tmdbId: index >= firstWithId ? item.tmdbId : nil)
            }
        }
        #endif
        return items
    }

    /// Apple-style's Cast & Crew row shows this many actors before the creator and crew cards
    /// (Christian, 2026-11-06); Cinematic and Classic show every actor.
    static let appleStyleActorLimit = 20

    /// Cast & Crew avatar diameter: Apple-style's person card is `DetailGeometry.personCardWidth` wide
    /// (the avatar plus the caption's 10 pt of slack); Cinematic and Classic keep `castAvatar`.
    private var castAvatarSize: CGFloat {
        detailLayoutChoice == .appleStyle ? DetailGeometry.personCardWidth - 10 : Theme.Size.castAvatar
    }

    @ViewBuilder
    private func castRow(tailStop: Bool) -> some View {
        let items = creditRowItems
        if !items.isEmpty {
            VStack(alignment: .leading, spacing: Theme.Spacing.md) {
                // A4.4: Apple-style names the row for both halves; Cinematic and Classic keep "Cast".
                Group {
                    if detailLayoutChoice == .appleStyle {
                        Text("Cast & Crew")
                    } else {
                        Text("Cast")
                    }
                }
                    .font(Theme.Font.sectionTitle)
                    .foregroundStyle(Theme.Palette.textPrimary)
                // BUG-244: the names-only band is ONE focus stop when nothing focusable follows it
                // (`DetailTailFocusStop`). Applied to this wrapper, never to the ScrollView itself (a
                // focusable scroll view changes how tvOS routes Left/Right); the heading stays outside.
                VStack(spacing: 0) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        // Top-aligned so an avatar with no role line below it still lines up with its neighbours.
                        LazyHStack(alignment: .top, spacing: Theme.Spacing.lg) {
                            // A4.4: identity and focus by the card's stable key, not its index, so a
                            // reload that adds crew or reorders cast keeps the remembered card.
                            ForEach(items) { item in
                                let person = MetaPerson(name: item.name, role: item.subtitle, photo: item.photo,
                                                        tmdbId: item.tmdbId.map { KotlinInt(int: Int32(truncatingIfNeeded: $0)) },
                                                        creditCategory: nil)
                                // Cast and crew carry a TMDB id only when TMDB enrichment is on; make those
                                // tappable to a person page, leave the rest as plain (non-focusable) cards.
                                if let personId = item.tmdbId {
                                    NavigationLink(value: PersonRoute(id: personId, name: item.name)) {
                                        // stillFocused: CastCard draws its own no-zoom still ring on
                                        // the avatar circle (Codex 2026-08-29 rounds 3-5) — focus
                                        // truth from the row's FocusState, not a second binding.
                                        CastCard(person: person, stillFocused: focusedCastKey == item.key,
                                                 avatarSize: castAvatarSize)
                                    }
                                    // Card-like navigation element: joins the no-zoom sweep so the
                                    // setting stills every card on the page, not most (Codex 2026-08-29).
                                    // BUG-108: same as FolderTile — the avatar owns its ring-mode lift now,
                                    // so ring mode must take the native lift away (`.card`, the default).
                                    // No `.posterButtonShape()` here on purpose: it sets a rounded-RECT
                                    // border shape that only a system button style consumes, and the
                                    // avatar is a circle.
                                    .cardFocusButtonStyle()
                                    // BUG-200: in the default cell (bare `.borderless`, a system
                                    // style) the avatar wears the system highlight, whose platter
                                    // takes the BUTTON's border shape, not the avatar's content shape:
                                    // without this it stood as a rounded square around every avatar
                                    // and the lifted photo lost its circle (sim, 2026-10-21). The ring
                                    // and still styles are custom and ignore it.
                                    .buttonBorderShape(.circle)
                                    .focused($focusedCastKey, equals: item.key)
                                    .zIndex(liftedCastZIndex(item.key))
                                    .onAppear { realizedCastKeys.keys.insert(item.key) }
                                    .onDisappear { realizedCastKeys.keys.remove(item.key) }
                                } else {
                                    CastCard(person: person, avatarSize: castAvatarSize)
                                }
                            }
                        }
                        .padding(.vertical, Theme.Spacing.xs)
                        // Look change (round 1): the row's measured height stops short of a role line
                        // ("Writer"), which then hung across the platter's bottom edge; a stop
                        // reserves that line so the caption sits fully inside (0 while inactive).
                        .padding(.bottom, tailStop && items.contains { !($0.subtitle ?? "").isEmpty }
                                 ? Theme.Font.uiFont(for: .caption1).lineHeight + Theme.Spacing.xs : 0)
                        // Look change (round 1): the visible platter hugs the names, inside the
                        // scrolling content, while the focus target below stays page-wide.
                        .detailTailPlatter(active: tailStop, isFocused: focusedRow == .cast)
                    }
                    // Review round 2 (finding 1): lets a held Cast stop scroll the row to its first link card.
                    .scrollPosition(Binding(get: { castRailBox.position }, set: { castRailBox.position = $0 }))
                    // BUG-187: remember the card a push to a person page leaves from (A4.4: its key).
                    .onChange(of: focusedCastKey) { _, key in noteDetailFocus(.cast, key) }
                    .scrollClipDisabled()
                    // beta.19-rc1 verdict (F, FEAT-54): the Appearance "Row Edge Fade" setting reaches
                    // the Detail rows too (Cast, More Like This, Collection, Trailers & Extras and the
                    // Episodes rows). The page's rows sit at the same 140 pt margin from the bezel as
                    // Home's, so the standard environment margins are right and no overrides are passed.
                    .rowEdgeEffectStyle()
                }
                .detailTailFocusStop(active: tailStop, isFocused: focusedRow == .cast,
                                     label: castStopLabel(items), identifier: "detail_tail_stop_castAndCrew",
                                     drawsPlatter: false)
            }
            // Follow-up 5A (device: Down from a More Like This poster right of the last Cast &
            // Crew card skipped the row, Up from Comments likewise): the row's focus section is
            // pinned to the full content width (`focusRow`, the BUG-117 / logos-row rule) instead
            // of relying on the horizontal ScrollView's own width, so a vertical press from any x
            // lands on the nearest card (or the remembered one). A row with no focusable card
            // (no TMDB ids) has an empty section, which the engine passes over.
            .focusRow(alignment: .leading)
        }
    }

    /// BUG-244: the names-only Cast stop reads every name (a `LazyHStack` builds only the visible cards).
    /// Review round 2 (finding 2): each name is followed by the line its card shows (character,
    /// "Director", "Writer"), since the cards themselves are hidden from VoiceOver while the stop is active.
    private func castStopLabel(_ items: [DetailCreditItem]) -> Text {
        Text(detailLayoutChoice == .appleStyle ? "Cast & Crew" : "Cast")
            + Text(verbatim: ", " + DetailTrailingFocus.castStopPeopleLabel(items.map { (name: $0.name, subtitle: $0.subtitle) }))
    }

    @ViewBuilder
    private var moreLikeThisRow: some View {
        let items = model.meta?.moreLikeThis ?? []
        if !items.isEmpty {
            // BUG-187: a child view owning its `FocusState`, so the remembered card costs
            // `DetailView` no new focus state (and no body re-run per Left/Right).
            DetailPosterLinkRow(row: .moreLikeThis, title: String(localized: "More Like This"),
                                items: items, restore: detailFocusRestore,
                                onFocus: { noteDetailFocus(.moreLikeThis, $0) },
                                posterMetrics: DetailPosterShelfCard.metrics(appleStyle: detailLayoutChoice == .appleStyle))
        }
    }

    // MARK: - Info section (director / writers / studios / networks / country / etc.)

    /// A block of label/value rows for the metadata that isn't already on the meta line. Only the
    /// fields that are populated are shown — director/writer/country come from the addon; studios,
    /// networks, awards, language, status and external ratings fill in when TMDB enrichment is on.
    @ViewBuilder
    private var infoSection: some View {
        let rows = infoRows
        if !rows.isEmpty {
            VStack(alignment: .leading, spacing: Theme.Spacing.sm) {
                Text("Details")
                    .font(Theme.Font.sectionTitle)
                    .foregroundStyle(Theme.Palette.textPrimary)
                ForEach(rows) { row in
                    HStack(alignment: .top, spacing: Theme.Spacing.md) {
                        Text(row.label)
                            .font(Theme.Font.meta)
                            .foregroundStyle(Theme.Palette.textSecondary)
                            .frame(width: 180, alignment: .leading)
                        Text(row.value)
                            // rc14 (Steven rc13 verdict, 2026-09-30): the value reads as prose, so
                            // it takes the regular-weight token; the label above stays `meta`.
                            .font(Theme.Font.detail)
                            .foregroundStyle(Theme.Palette.textPrimary)
                            .frame(maxWidth: 900, alignment: .leading)
                            // D-5: a long value (the Ratings line) wraps instead of truncating
                            // ("… letterboxd 2.2 au…" in the design review's Classic shot).
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
        }
    }

    private var infoRows: [InfoRow] {
        guard let meta = model.meta else { return [] }
        var rows: [InfoRow] = []
        func add(_ label: String, _ value: String) {
            if !value.isEmpty { rows.append(InfoRow(label: label, value: value)) }
        }
        add(String(localized: "Director"), meta.director.joined(separator: ", "))
        add(String(localized: "Writers"), meta.writer.joined(separator: ", "))
        add(String(localized: "Studios"), meta.productionCompanies.map { $0.name }.joined(separator: ", "))
        add(String(localized: "Network"), meta.networks.map { $0.name }.joined(separator: ", "))
        // Bare Kotlin `String?` reads can bridge as non-optional in this framework — widen before use.
        let country: String? = meta.country;   add(String(localized: "Country"), country ?? "")
        let language: String? = meta.language;  add(String(localized: "Language"), language ?? "")
        // beta.19-rc1 verdict (D1, BUG-137): known status words ("Released", "Ended", …) go through
        // `DetailStatusText` so they translate; an unknown value shows as the add-on gave it.
        let status: String? = meta.status;      add(String(localized: "Status"), DetailStatusText.localized(status) ?? "")
        let awards: String? = meta.awards;      add(String(localized: "Awards"), awards ?? "")
        // D-5 (design review 2026-10-22): Cinematic's labels and order, joined so the line wraps.
        let ratings = DetailRatings.ordered(meta.externalRatings.map { DetailRatingInput($0) })
        if !ratings.isEmpty {
            add(String(localized: "Ratings"), DetailRatings.detailsLine(ratings))
        }
        return rows
    }

    /// FEAT-35 (P1 §G): the Cinematic About rows, from the same fields as Classic's `infoRows`.
    private var aboutRows: [DetailAboutRow] {
        guard let meta = model.meta else { return [] }
        // Bare Kotlin `String?` reads can bridge as non-optional in this framework — widen before use.
        let country: String? = meta.country
        let language: String? = meta.language
        let status: String? = meta.status
        let awards: String? = meta.awards
        return DetailAboutRows.make(
            director: meta.director,
            writer: meta.writer,
            studios: meta.productionCompanies.map { $0.name },
            networks: meta.networks.map { $0.name },
            country: country,
            language: language,
            status: status,
            awards: awards,
            ratings: DetailRatings.ordered(meta.externalRatings.map { DetailRatingInput($0) }),
            showRatings: sectionRatings,
            isSeries: isSeries
        )
    }

    // MARK: - Collection row ("Part of the X Collection")

    /// The title's collection (e.g. sequels/prequels) as a saga row. TMDB-backed via
    /// `collectionItems` — stays hidden until TMDB enrichment is on.
    ///
    /// FEAT-34 (2026-09-08, Christian's decision, tester photo
    /// `docs/research/steven-beta18-photos/2026-09-08-official-nuvio-saga-row-landscape.jpg`):
    /// official Nuvio renders this row as 16:9 backdrop cards with the franchise's title-logo
    /// composited bottom-leading and film name + year captioned underneath, not the portrait
    /// `PosterCard` this row used before (see the superseded rc2 note below). `SagaCard`
    /// (`DesignSystem/SagaCard.swift`) is the dedicated card for this — it always shows its
    /// caption regardless of Hide Labels, same as the row's prior `showTitle: true` override, so
    /// the rc2 fix below carries forward unchanged.
    ///
    /// rc2 (u/mrStevenx3, 2026-09-06): "saga/franchise titles missing in the description — only
    /// images". He runs Hide Labels ON, and a row of bare sequel artwork says nothing about which
    /// film is which. On the description page this row is informational — like the Cast row,
    /// whose names always show — so it opts out of the setting.
    @ViewBuilder
    private var collectionRow: some View {
        let items = model.meta?.collectionItems ?? []
        if !items.isEmpty {
            // BUG-187: a child view owning its `FocusState` — see `moreLikeThisRow`.
            DetailPosterLinkRow(row: .collection, title: collectionTitle,
                                items: items, restore: detailFocusRestore,
                                onFocus: { noteDetailFocus(.collection, $0) })
        }
    }

    private var collectionTitle: String {
        let name: String? = model.meta?.collectionName
        if let name, !name.isEmpty { return name }
        return String(localized: "Collection")
    }

    // MARK: - Company logos (studios & networks with TMDB logo art)

    /// Logo strip for the production companies/networks that carry TMDB logo art (the info rows
    /// above already list all of them by name). White chips keep the mostly-dark logos readable.
    /// Chips with a TMDB id push the studio/network browse page (`EntityRoute`).
    @ViewBuilder
    private func companyLogosRow(tailStop: Bool) -> some View {
        let companies = companyLogos
        if !companies.isEmpty {
            // BUG-111: row spacing stays `Spacing.md` (16pt), unchanged — the widest chip is 180pt
            // of content plus `Spacing.md` (16pt) padding on each side (`CompanyChip`'s own
            // `.frame(maxWidth: 180)` + `.padding(.horizontal, Spacing.md)`) = 212pt, and its
            // growth per side in either zoom-on mode (ring, and since BUG-200 the default cell) is
            // `212 × 0.12 / 2 = 12.7pt` — inside the 16pt gap with room to spare, so a lifted
            // widest chip never touches its row neighbour.
            HStack(spacing: Theme.Spacing.md) {
                ForEach(Array(companies.enumerated()), id: \.offset) { index, entry in
                    if let tmdbId = entry.company.tmdbId?.value {
                        NavigationLink(value: EntityRoute(
                            id: tmdbId,
                            name: entry.company.name,
                            isNetwork: entry.isNetwork,
                            sourceType: model.meta?.type ?? preview.type
                        )) {
                            // stillFocused: CompanyChip draws its own ring/lift off the row's
                            // FocusState, same rule as CastCard above (Codex 2026-08-29
                            // rounds 3-5) — focus truth from the row, not a second binding.
                            companyChip(entry.company, stillFocused: focusedCompanyIndex == index)
                        }
                        // BUG-111: this used to be deliberately NOT cardFocusButtonStyle() (Codex
                        // 2026-08-29 P1) — the chip had no isFocused-dependent treatment of its
                        // own, so disabling the system effect in no-zoom mode would have left
                        // remote focus on this link with NO visible indication at all. The chip
                        // now owns a treatment in every non-default mode (`CompanyChip`'s ring +
                        // `.manualScale` lift), so it joins the same sweep `CastCard`/`FolderTile`
                        // already made — No Zoom now reaches this row too, and ring mode's manual
                        // lift replaces the native `.borderless` lift here exactly as it does for
                        // those two (see `CardButtonLift`).
                        // BUG-200: `.manual` — the chip lifts itself in the default cell too
                        // (`PlainLabelRing.smallLabelLift`), so no zoom-on cell is `.borderless`.
                        .cardFocusButtonStyle(lift: .manual)
                        .focused($focusedCompanyIndex, equals: index)
                        .zIndex(liftedCompanyZIndex(index))
                    } else {
                        companyChip(entry.company)
                    }
                }
            }
            // BUG-244: with no TMDB id on any chip nothing here is focusable, so a last Studio Logos
            // row is one focus stop (`DetailTailFocusStop`; dead today, logos come only from TMDB).
            .detailTailFocusStop(active: tailStop, isFocused: focusedRow == .logos,
                                 label: Text(verbatim: companies.map(\.company.name).joined(separator: ", ")),
                                 identifier: "detail_tail_stop_companies")
            // Full-width: a section that hugs its chips was skipped by Up/Down from the right side.
            .focusRow(alignment: .leading)
            // BUG-187: remember the chip a push to a studio/network page leaves from.
            .onChange(of: focusedCompanyIndex) { _, index in noteDetailFocus(.logos, index.map(String.init)) }
        }
    }

    private func companyChip(_ company: MetaCompany, stillFocused: Bool = false) -> some View {
        CompanyChip(company: company, stillFocused: stillFocused)
    }

    private var companyLogos: [(company: MetaCompany, isNetwork: Bool)] { derivedMeta().companies }
    private func buildCompanyLogos() -> [(company: MetaCompany, isNetwork: Bool)] {
        guard let meta = model.meta else { return [] }
        var seen = Set<String>()
        let tagged = meta.productionCompanies.map { (company: $0, isNetwork: false) }
            + meta.networks.map { (company: $0, isNetwork: true) }
        return tagged.filter { entry in
            let logo: String? = entry.company.logo
            guard let logo, !logo.isEmpty, !seen.contains(entry.company.name) else { return false }
            seen.insert(entry.company.name)
            return true
        }
        .prefix(6).map { $0 }
    }

    // MARK: - Parental guide (IMDb parents-guide severities)

    @ViewBuilder
    private func parentalGuideSection(tailStop: Bool) -> some View {
        let warnings = model.parentalWarnings
        if !warnings.isEmpty {
            VStack(alignment: .leading, spacing: Theme.Spacing.md) {
                Text("Parental Guide")
                    .font(Theme.Font.sectionTitle)
                    .foregroundStyle(Theme.Palette.textPrimary)
                HStack(spacing: Theme.Spacing.md) {
                    ForEach(Array(warnings.enumerated()), id: \.offset) { _, warning in
                        detailChipBackground {
                            HStack(spacing: Theme.Spacing.xs) {
                                Circle()
                                    .fill(severityColor(warning.severity))
                                    .frame(width: 12, height: 12)
                                Text(warning.label)
                                    .foregroundStyle(Theme.Palette.textPrimary)
                                Text(warning.severity)
                                    .foregroundStyle(Theme.Palette.textSecondary)
                            }
                            .font(Theme.Font.caption)
                            .padding(.horizontal, Theme.Spacing.md)
                            .padding(.vertical, Theme.Spacing.xs)
                        }
                    }
                }
                // BUG-244: plain chips are never focusable, so with nothing focusable below, the
                // chip row is ONE focus stop (`DetailTailFocusStop`).
                .detailTailFocusStop(active: tailStop, isFocused: focusedRow == .parental,
                                     label: Text("Parental Guide")
                                         + Text(verbatim: ", " + warnings.map { "\($0.label) \($0.severity)" }
                                             .joined(separator: ", ")),
                                     identifier: "detail_tail_stop_parentalGuide")
            }
            // BUG-244: a stop's focus reach spans the page (a full-width focus section routing to the
            // chip row's stop), so Up/Down from any x reaches it; the platter still hugs the chips.
            // Only while it is a stop: an inactive section stays today's tree.
            .detailTailFocusReach(active: tailStop)
        }
    }

    /// Severity strings come back as the labels we supplied (`parentalGuideLabels`).
    private func severityColor(_ severity: String) -> Color {
        switch severity {
        case "Severe": return .red
        case "Moderate": return .orange
        default: return .yellow
        }
    }

    // MARK: - Trailers & extras

    @ViewBuilder
    private var trailersRow: some View {
        // A2: Apple-style shows only Trailer/Teaser videos here (the rest go to `bonusRow`);
        // Cinematic and Classic keep the single "Trailers & Extras" row of every video.
        let appleStyle = detailLayoutChoice == .appleStyle
        let trailers = appleStyle ? trailerSplit.trailers : (model.meta?.trailers ?? [])
        if !trailers.isEmpty {
            // BUG-153 (Batch M): a child view, so the row's focus state re-runs only the row.
            DetailTrailersRow(trailers: trailers,
                              title: appleStyle ? String(localized: "Trailers") : String(localized: "Trailers & Extras"),
                              probeID: "debug_trailers",
                              resolvingTrailerId: model.resolvingTrailerId,
                              onPlay: { model.playTrailer($0) },
                              cardMetrics: DetailWideCard.metrics(appleStyle: appleStyle))
        }
    }

    /// A2: Apple-style's Bonus row: the title's non-trailer videos (`DetailTrailerPartition`).
    @ViewBuilder
    private var bonusRow: some View {
        let bonus = detailLayoutChoice == .appleStyle ? trailerSplit.bonus : []
        if !bonus.isEmpty {
            DetailTrailersRow(trailers: bonus,
                              title: String(localized: "Bonus"),
                              probeID: "debug_bonus",
                              resolvingTrailerId: model.resolvingTrailerId,
                              onPlay: { model.playTrailer($0) },
                              cardMetrics: DetailWideCard.metrics(appleStyle: true))
        }
    }

    // MARK: - Trakt community comments

    @ViewBuilder
    private var commentsSection: some View {
        let comments = model.comments
        if !comments.isEmpty {
            VStack(alignment: .leading, spacing: Theme.Spacing.md) {
                Text("Comments")
                    .font(Theme.Font.sectionTitle)
                    .foregroundStyle(Theme.Palette.textPrimary)
                // BUG-244: eager cards in their own equatable view, never a `LazyVStack` (see
                // `DetailCommentsList`): every card exists so Down can enter the section.
                DetailCommentsList(comments: Array(comments.prefix(DetailCommentsList.maxCards)),
                                   expanded: expandedComments,
                                   onToggle: { id in
                                       if expandedComments.contains(id) {
                                           expandedComments.remove(id)
                                       } else {
                                           expandedComments.insert(id)
                                       }
                                   })
                    .equatable()
                Text("From Trakt")
                    .font(Theme.Font.caption)
                    .foregroundStyle(Theme.Palette.textSecondary)
            }
            #if DEBUG
            // BUG-244 probe: the section's bottom edge in screen space (`DetailCommentFocusMarker`).
            .overlay(alignment: .bottom) {
                if DetailScrollProbe.enabled { DetailCommentsSectionEndProbe() }
            }
            #endif
            .frame(maxWidth: 1100, alignment: .leading)
            // Section full-width (content still capped at 1100): comments are the last row, and
            // Down from a card right of 1100 pt found nothing.
            .focusRow(alignment: .leading)
        }
    }

    // MARK: - Auto-play hero trailer

    /// (Re)starts the countdown (4 s, or FEAT-87's Start Delay) once `model.trailerVideoURL` resolves. Every cancellation
    /// condition is re-checked once the timer actually fires, since a lot can change in 4 seconds.
    private func scheduleAutoPlayTrailerIfNeeded() {
        guard fullScreenAutoPlayOn, !didAutoPlayTrailer, !userInteracted,
              !showStreams, seriesPlay == nil, model.trailerPlayback == nil else { return }
        autoPlayTrailerTask?.cancel()
        // FEAT-87: Start Delay on the first appearance, composed with the background clock when
        // the background trailer is on; else Default's 4 s.
        let seconds = (trailerStartDelayLatched ?? .standard).autoPlaySeconds(
            returned: trailerStartDelayReturned,
            backgroundEnabled: backgroundTrailerEnabled,
            sinceOpen: trailerStartDelayOpenedAt.map { Date().timeIntervalSince($0) } ?? 0)
        autoPlayTrailerTask = Task {
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            guard !Task.isCancelled else { return }
            await MainActor.run { fireAutoPlayTrailer() }
        }
    }

    private func fireAutoPlayTrailer() {
        // Device pass (Batch G, 2026-10-18): a Down off the hero is the engine's move, which
        // `onMoveCommand` never sees, so the trailer went full screen under a viewer scrolling the
        // rows. Focus anywhere below the hero counts as interacting.
        guard focusedRow == nil else { return }
        guard fullScreenAutoPlayOn, !didAutoPlayTrailer, !userInteracted,
              !showStreams, seriesPlay == nil, model.trailerPlayback == nil,
              let trailer = model.trailerVideoURL else { return }
        didAutoPlayTrailer = true
        trailerPlaybackIsAutoPlay = true
        // The exact same assignment the "Watch Trailer" button makes (see the action row above) —
        // reuses its whole `fullScreenCover` path (background-player teardown, the
        // mute-reset-on-dismiss dance) for free. Neither this nor the button touches
        // `HeroTrailerAudioState`: `FullScreenTrailerPlayer` is a brand-new `AVPlayer` instance that
        // is never muted, so both entries already play with sound without any extra unmuting.
        // C3: same video as the Detail hero background loop — the canonical title key is correct
        // here (see `TrailerPlaybackItem.zoomKey`).
        model.trailerPlayback = TrailerPlaybackItem(
            id: "hero-trailer", url: trailer, title: title, zoomKey: model.trailerZoomKey,
            videoId: model.trailerVideoId
        )
    }

    // MARK: - FEAT-87: Start Delay

    /// Whether Start Delay still holds the background trailer (`DetailTrailerGate.startDelayHeld`).
    /// Reads the latched value only (nil before the first appearance: nothing to hold yet).
    private var trailerStartDelayHolds: Bool {
        trailerStartDelayLatched?.holdsBackground(elapsed: trailerStartDelayElapsed, returned: trailerStartDelayReturned) ?? false
    }

    /// First appearance only: counts the delay from the page opening (the URL may resolve before or
    /// after it ends), then starts the FEAT-8 duration countdown if a trailer is already waiting.
    /// Default arms nothing. The fade-in rides the ambient 0.8 s crossfade (its value includes
    /// `trailerStartDelayHolds`).
    private func armTrailerStartDelayIfNeeded() {
        guard trailerStartDelayLatched == nil else { return }
        let delay = DetailTrailerStartDelay.resolve(trailerStartDelayRaw)
        trailerStartDelayLatched = delay
        trailerStartDelayOpenedAt = Date()
        guard let seconds = delay.seconds else { return }
        trailerStartDelayTask = Task {
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            guard !Task.isCancelled else { return }
            await MainActor.run {
                trailerStartDelayTask = nil
                trailerStartDelayElapsed = true
                if model.trailerVideoURL != nil { scheduleTrailerDurationTimerIfNeeded() }
            }
        }
    }

    private func cancelAutoPlayTrailer() {
        autoPlayTrailerTask?.cancel()
        autoPlayTrailerTask = nil
    }

    // MARK: - FEAT-8: background-trailer duration

    /// One-shot per detail visit — starts the configured countdown once the background trailer
    /// becomes active (mirrors `scheduleAutoPlayTrailerIfNeeded`'s shape). `trailerDurationSeconds
    /// == 0` means "play forever" (the original behavior), so nothing is scheduled.
    private func scheduleTrailerDurationTimerIfNeeded() {
        guard trailerDurationSeconds > 0, !backgroundTrailerStopped else { return }
        trailerDurationTask?.cancel()
        let seconds = trailerDurationSeconds
        trailerDurationTask = Task {
            try? await Task.sleep(nanoseconds: UInt64(seconds) * 1_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run { stopBackgroundTrailer() }
        }
    }

    /// Fades the background trailer back to the still backdrop. Deliberately slower than the
    /// ordinary 0.8s crossfade — the slow 1.5s fade back to the still artwork IS the "smoother
    /// return to backdrop" this feature asks for. Never touches `model.trailerVideoURL`: that still
    /// gates the "Watch Trailer" button, so the trailer stays one tap away after it stops.
    private func stopBackgroundTrailer() {
        withAnimation(.easeInOut(duration: 1.5)) {
            backgroundTrailerStopped = true
        }
    }

    private func cancelTrailerDurationTask() {
        trailerDurationTask?.cancel()
        trailerDurationTask = nil
    }

    /// "Press Back to exit the trailer" — shown only for the auto-play entry (not the explicit
    /// "Watch Trailer" button or a "Trailers & Extras" item), fading out on its own after ~4s.

}

/// One label/value pair in the Detail info block. `id` is the label (unique within the block).
private struct InfoRow: Identifiable {
    let label: String
    let value: String
    var id: String { label }
}

/// BUG-187: the More Like This and Collection rows, pulled out of `DetailView` so each owns the
/// `FocusState` the fallback restore needs (`DetailFocusMemory`) without adding one to the page.
/// The cards, spacings and styles are the ones the two rows had inline.
private struct DetailPosterLinkRow: View {
    /// `.moreLikeThis` (portrait `PosterCard`s) or `.collection` (FEAT-34's 16:9 `SagaCard`s).
    let row: DetailRowID
    let title: String
    let items: [MetaPreview]
    let restore: DetailFocusRestoreRequest
    /// BUG-194: the live pop restore's card key when it names this row, else nil (review r2: the
    let onFocus: (String?) -> Void
    /// Poster card size and gap: `DetailPosterShelfCard`'s Apple-style tokens, else the mini posters.
    var posterMetrics: DetailPosterShelfCard.Metrics = DetailPosterShelfCard.metrics(appleStyle: false)

    @FocusState private var focusedId: String?

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.md) {
            Text(title)
                .font(Theme.Font.sectionTitle)
                .foregroundStyle(Theme.Palette.textPrimary)
            ScrollView(.horizontal, showsIndicators: false) {
                // BUG-106: the ring-mode lift grows a 16:9 card ≈71 pt in width, so `lg` (24)
                // put the raised saga card onto its neighbour — see `landscapeLiftRowGap`.
                LazyHStack(spacing: row == .collection ? Theme.Spacing.landscapeLiftRowGap : posterMetrics.gap) {
                    ForEach(items, id: \.id) { item in
                        NavigationLink(value: TitleRoute(preview: item)) {
                            if row == .collection {
                                SagaCard(item: item)
                            } else {
                                PosterCard(
                                    title: item.name,
                                    imageURL: item.poster,
                                    fallbackImageURL: item.rawPosterUrl,
                                    width: posterMetrics.width,
                                    height: posterMetrics.height
                                )
                            }
                        }
                        .cardFocusButtonStyle()
                        .posterButtonShape()
                        .focused($focusedId, equals: item.id)
                    }
                }
                .padding(.vertical, Theme.Spacing.md)
            }
            .scrollClipDisabled()
            // beta.19-rc1 verdict (F, FEAT-54): row edge fade, see the Cast row.
            .rowEdgeEffectStyle()
        }
        // Follow-up 5A: full-width focus section, the Cast & Crew row's rule (More Like This,
        // Collection).
        .focusRow(alignment: .leading)
        .onChange(of: focusedId) { _, id in onFocus(id) }
        .onChange(of: restore) { _, request in
            guard request.row == row, let key = request.key,
                  DetailFocusRestore.shouldApply(force: request.force, current: focusedId, target: key) else { return }
            focusedId = key
        }
    }
}

/// BUG-153 (Batch M): the Trailers & Extras row, pulled out of `DetailView` so the row's own
/// `FocusState` (BUG-177's zIndex raise) invalidates only this row on Left/Right, not the whole
/// Detail body. `.detailRowAnchored(.trailers, …)` stays on the call site.
private struct DetailTrailersRow: View {
    let trailers: [MetaTrailer]
    /// A2: "Trailers & Extras" (Cinematic, Classic), or Apple-style's "Trailers" / "Bonus".
    let title: String
    /// The DEBUG probe's identifier: `debug_trailers` on the trailers row only (the UX-10 leg reads
    /// it), `debug_bonus` on Bonus, so no two elements share one.
    let probeID: String
    let resolvingTrailerId: String?
    let onPlay: (MetaTrailer) -> Void
    /// Card size and gap (`DetailWideCard`): Apple-style's tokens, else today's 420/28.
    var cardMetrics: DetailWideCard.Metrics = DetailWideCard.metrics(appleStyle: false)

    /// BUG-177: which Trailers & Extras card holds focus — only to raise it over its neighbours.
    @FocusState private var focusedIndex: Int?
    @Environment(\.focusAppearance) private var focusAppearance

    var body: some View {
        let anyDescription = trailers.prefix(10).contains { $0.descriptionText != nil }
        VStack(alignment: .leading, spacing: Theme.Spacing.md) {
            Text(title)
                .font(Theme.Font.sectionTitle)
                .foregroundStyle(Theme.Palette.textPrimary)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: cardMetrics.gap) {
                    ForEach(Array(trailers.prefix(10).enumerated()), id: \.element.id) { index, trailer in
                        Button {
                            onPlay(trailer)
                        } label: {
                            TrailerThumbCard(trailer: trailer, isResolving: resolvingTrailerId == trailer.id,
                                             cardSize: cardMetrics.size,
                                             reservesDescriptionLine: anyDescription)
                        }
                        // BUG-177 (Steven rc7): TrailerThumbCard owns its ring-mode lift now
                        // (`DetailTileFocusLift`), so the default `.card` style takes the native
                        // lift away in ring mode; ring off is the same `.borderless` as before.
                        .cardFocusButtonStyle()
                        .posterButtonShape() // BUG-32: honor the Corners setting
                        .focused($focusedIndex, equals: index)
                        // BUG-177: the lifted card draws over its right neighbour.
                        // BUG-153 (Batch M): only when SwiftUI draws the lift.
                        .zIndex(DetailTileFocus.raisedZIndex(
                            isFocused: focusedIndex == index,
                            accentFocusRing: focusAppearance.accentFocusRing,
                            noZoomOnFocus: focusAppearance.noZoomOnFocus))
                    }
                }
                .padding(.vertical, Theme.Spacing.md)
            }
            .scrollClipDisabled()
            // beta.19-rc1 verdict (F, FEAT-54): row edge fade, see the Cast row.
            .rowEdgeEffectStyle()
            #if DEBUG
            // UX-10 diagnostic (invisible, harness-readable): rendered trailer count vs. how
            // many resolved a YouTube thumbnail, so a UITest can prove the shelf switched from
            // text rows to thumbnail cards without depending on pixel comparison.
            let rendered = Array(trailers.prefix(10))
            Text("\(probeID) n=\(rendered.count) thumbs=\(rendered.filter { $0.thumbnailURLString != nil }.count)")
                .font(.system(size: 8))
                .opacity(0.011)
                .accessibilityIdentifier(probeID)
            #endif
        }
        // Follow-up 5A: full-width focus section, the Cast & Crew row's rule (Trailers, Bonus,
        // Trailers & Extras).
        .focusRow(alignment: .leading)
    }
}

/// BUG-200 (GitHub #9 item 1, erdist: on the Detail page the Cast and Production rows "lift only
/// the picture"): the lift `CastCard` draws on its own avatar.
///
/// `CastCard` used to resolve through `PlainLabelRing.lift`, which maps the DEFAULT cell (Accent
/// Focus Ring off, zoom on) to `.still` — a no-op — on the assumption that the `.borderless`
/// button around it lifts the whole label. It does not: on tvOS `.borderless` lifts only the
/// `Image` inside a label (device finding 2026-10-17, `SwatchFocusLift` in
/// `ProfileSelectionView.swift`), so the photo grew inside its static circle clip and the name
/// stayed behind.
///
/// This is `CardFocusMode.resolve` — the rule every poster card already uses — and it differs
/// from `PlainLabelRing.lift` in that one cell only: default → `.systemLift`, which
/// `CardArtworkFocusLift` renders as the system highlight on the avatar circle (`PosterCard`'s
/// own default treatment under the same `.borderless` button), and which `CardCaptionFocusDrop`
/// answers by dropping the name and role 20 pt with it. Ring mode stays `.manualScale` and both
/// No Zoom cells stay `.still(ringed:)`, byte-identical to before. `PlainLabelRing.lift` itself
/// is untouched; `FolderTile` stopped resolving through it with BUG-216 (`FolderLabelLift`).
///
/// Measured on the tvOS 27 simulator (a one-off Wave 3b UI measurement leg, 2026-10-21, since
/// removed from the tree; the readings are kept here): the system
/// lift scales the 140 pt avatar ×1.32 (22.6 pt per side, symmetric), inside the cast row's 34 pt
/// gap; its platter is a circle only because `castRow` sets `.buttonBorderShape(.circle)` on the
/// link (the system takes the button's border shape, not the avatar's content shape). The same
/// lift on the 52 × 212 pt studio capsule measured ×1.19 (20 pt per side against a 16 pt row gap),
/// over the ×1.15 ceiling, so the chip does NOT take this resolver: it draws its own manual lift
/// in the default cell (`PlainLabelRing.smallLabelLift`: `.manualScale` with `smallLabelRise`,
/// ×1.12, no platter), under `cardFocusButtonStyle(lift: .manual)`, the `CardButtonLift` case that
/// drops `.borderless` for it.
enum DetailLabelLift {
    static func lift(accentFocusRing: Bool, noZoomOnFocus: Bool) -> CardFocusMode {
        CardFocusMode.resolve(accentFocusRing: accentFocusRing, noZoomOnFocus: noZoomOnFocus)
    }
}

/// Circular cast avatar + name/role. Platter-free: used inside a `.poster`-styled NavigationLink
/// when tappable, so it supplies its own focus visuals (ring + scale + shadow); rendered bare for
/// non-tappable cast, where `isFocused` simply never fires.
struct CastCard: View {
    let person: MetaPerson
    /// Caller-supplied focus truth for the no-zoom still ring (Codex 2026-08-29 rounds 3-5):
    /// with the system focus effect disabled this card's only treatment was caption opacity, and
    /// the generic outer-bounds ring wrapped the whole lockup — the ring belongs on the avatar
    /// circle, whose geometry only this view knows.
    var stillFocused: Bool = false
    /// The avatar's diameter. Apple-style passes a larger one so the card is `DetailGeometry.personCardWidth`
    /// wide; the default is today's `Theme.Size.castAvatar`, so every other caller is unchanged.
    var avatarSize: CGFloat = Theme.Size.castAvatar

    @AppStorage("no_zoom_on_focus") private var noZoomOnFocus = false
    /// BUG-102 (rc9): same gap as `FolderTile` — the avatar only knew the no-zoom still ring, so
    /// with zoom on and the accent ring on it drew nothing. Resolved through `PlainLabelRing`.
    @AppStorage("accent_focus_ring") private var accentFocusRing = false
    @Environment(\.isFocused) private var isFocused
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var reservesRingBand: Bool {
        PlainLabelRing.reservesBand(accentFocusRing: accentFocusRing, noZoomOnFocus: noZoomOnFocus)
    }

    /// BUG-108: same architecture as `FolderTile` — ring mode takes the native `.borderless` lift
    /// away from this label, so the avatar lifts itself and carries its ring up with it.
    /// BUG-200: and in the default cell the avatar wears the system lift itself (`.systemLift`),
    /// because `.borderless` only lifts the photo inside the circle; see `DetailLabelLift`.
    private var artworkLift: CardFocusMode {
        DetailLabelLift.lift(accentFocusRing: accentFocusRing, noZoomOnFocus: noZoomOnFocus)
    }

    var body: some View {
        VStack(spacing: Theme.Spacing.xs) {
            // BUG-41: CachedAsyncImage over the raw AsyncImage (cast rows re-decoded every photo on
            // every scroll-triggered re-render before this). `person.photo` empty/nil is guarded
            // outside the image (matching the old `URL(string: "")` == nil no-fetch behavior) so the
            // person glyph appears immediately rather than after a load attempt.
            Group {
                if let photo = person.photo, !photo.isEmpty {
                    CachedAsyncImage(string: photo, contentMode: .fill, failure: { CastCard.personFallback })
                } else {
                    CastCard.personFallback
                }
            }
            .frame(width: avatarSize, height: avatarSize)
            .clipShape(Circle())
            .nuvioCardDepth(Circle(), surface: .cast)
            // 2026-08-30 no-zoom investigation: same overpaint/fix as TileFocusLift/FolderTile —
            // the ring used to strokeBorder straight over the avatar's own true edge. Static,
            // never-focus-linked shrink (matches `ringInset`'s "always reserved, never pops"
            // contract) so the `.overlay` below measures the avatar's TRUE, unscaled bounds. A
            // single scalar is enough — the avatar is always a perfect circle/square.
            // BUG-102: band reserved whenever a ring may draw (`ringInset`'s rule), as FolderTile.
            .scaleEffect(reservesRingBand && avatarSize > 0
                ? max(0, avatarSize - 2 * ringWidth) / avatarSize
                : 1)
            .overlay {
                if let ring = PlainLabelRing.resolve(accentFocusRing: accentFocusRing,
                                                     noZoomOnFocus: noZoomOnFocus,
                                                     focused: stillFocused) {
                    Circle().strokeBorder(ring.color, lineWidth: ringWidth)
                }
            }
            // BUG-200: the avatar's layout box for a geometry probe (DEBUG +
            // `-debug.cardGeometryProbe YES` only), as `company_artwork` is for the studio chip.
            .modifier(DebugAXIdentifier("cast_artwork"))
            .modifier(CardArtworkFocusLift(
                mode: artworkLift,
                isFocused: stillFocused,
                artworkHeight: avatarSize,
                // `CardArtworkFocusLift.manualScale` draws its platter as a
                // `RoundedRectangle(cornerRadius:)` at the attached view's bounds. The bounds here
                // are the avatar's 140×140 square, and a rounded rect of half that side IS that
                // square's inscribed circle — so the platter and its shadow follow the photo's own
                // edge instead of a square behind it. Derived from the constant, never literal 70.
                cornerRadius: avatarSize / 2
            ))
            VStack(spacing: Theme.Spacing.xs) {
                Text(person.name)
                    .font(Theme.Font.caption)
                    .foregroundStyle(isFocused ? Theme.Palette.textPrimary : Theme.Palette.textPrimary.opacity(0.9))
                    .lineLimit(1)
                    .frame(width: avatarSize + 10)
                if let role = person.role, !role.isEmpty {
                    Text(role)
                        .font(Theme.Font.caption)
                        .foregroundStyle(Theme.Palette.textSecondary)
                        .lineLimit(1)
                        .frame(width: avatarSize + 10)
                }
            }
            // BUG-108: the avatar grows downward by the same 20pt it rises, so name+role follow it
            // together — one modifier on the pair, so the two lines can never drift apart. 0 in
            // both other modes.
            .modifier(CardCaptionFocusDrop(mode: artworkLift, isFocused: stillFocused,
                                           artworkHeight: avatarSize))
        }
        // BUG-108: gated on Reduce Motion now that this wraps a manual `.scaleEffect` — see
        // `CardArtworkFocusLift`, which passes a nil animation there and would be overridden here.
        .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: isFocused)
    }

    /// BUG-41 failure/no-photo fallback — pulled out of `body` so both the "no `person.photo`"
    /// branch and `CachedAsyncImage`'s `failure:` builder render the identical glyph.
    @ViewBuilder
    static var personFallback: some View {
        ZStack {
            Theme.Palette.surface
            Image(systemName: "person.fill")
                .font(Theme.Font.screenTitle)
                .foregroundStyle(Theme.Palette.textSecondary)
        }
    }
}

/// BUG-111: geometry constants `CompanyChip` derives its ring/lift geometry from, pulled out so
/// `PlainLabelRingTests` can assert the derived numbers directly against a named source of truth
/// instead of hand-deriving them from literals buried inside the view. `internal` (not `private`)
/// for exactly that reason — `@testable import` needs to reach it — but the values remain one
/// view's own implementation detail; nothing else in the app should reference these.
enum CompanyChipMetrics {
    /// The logo/name content's fixed height — `CompanyChip`'s pre-existing `.frame(height:)`.
    static let logoHeight: CGFloat = 36
    /// The capsule's true rendered height: the logo height plus the vertical padding on both
    /// edges (`Theme.Spacing.xs`, 8pt) `CompanyChip` already applies outside that frame. This, not
    /// `logoHeight`, is the artwork height the ring/lift geometry must key off — the ring traces
    /// the CAPSULE `CompanyChip.body` backgrounds itself with, not the logo image inside it.
    /// 36 + 2×8 = 52.
    static let capsuleHeight: CGFloat = logoHeight + 2 * Theme.Spacing.xs
    /// The chip's platter is a `Capsule()` — a rounded rect whose corner radius is exactly half
    /// its own height. 52 / 2 = 26.
    static let platterCornerRadius: CGFloat = capsuleHeight / 2
    /// BUG-111: this chip's own small-label rise — see `PlainLabelRing.smallLabelRise`, whose
    /// existence this chip is the reason for. ≈3.12pt at this capsule's 52pt height, which is
    /// exactly the height at which the derived scale (`cardLiftScale`) equals
    /// `PlainLabelRing.smallLabelScaleCeiling` (1.12).
    static let focusRise: CGFloat = PlainLabelRing.smallLabelRise(height: capsuleHeight)
}

/// Studio/network logo chip. Keeps the intentional white capsule (logo legibility); focus reads as
/// scale + the brand focus ring, platter-free like every other tile.
///
/// BUG-111 (rc12, u/mrStevenx3: focusing a studio chip "zooms in on the poster instead of the
/// description"): until this fix the chip was the ONLY card-like site left on a bare
/// `.buttonStyle(.borderless)` (see the 2026-08-29 comment this replaced at the row's call site) —
/// it drew no ring and no lift of its own, so `.borderless`'s system treatment always won, and
/// turning No Zoom on reached every other card on the page except this one. It now joins the same
/// `PlainLabelRing` architecture `FolderTile`/`CastCard` got in BUG-102/BUG-108, scaled down to
/// its own much shorter capsule via `CompanyChipMetrics`/`PlainLabelRing.smallLabelRise`.
private struct CompanyChip: View {
    let company: MetaCompany
    /// Caller-supplied focus truth — same rule as `CastCard.stillFocused` (Codex 2026-08-29
    /// rounds 3-5): the row owns one `FocusState` (`focusedCompanyIndex`), and this label draws
    /// its ring/lift off that instead of installing a second `.focused` binding that would
    /// collide with it.
    var stillFocused: Bool = false

    @AppStorage("no_zoom_on_focus") private var noZoomOnFocus = false
    /// BUG-111: same gap BUG-102 closed for `FolderTile`/`CastCard` — resolved through
    /// `PlainLabelRing`, shared precedence.
    @AppStorage("accent_focus_ring") private var accentFocusRing = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// BUG-111: same architecture as `FolderTile`/`CastCard` — ring mode takes the native
    /// `.borderless` lift away from this label, so the chip draws its own there.
    /// BUG-200 (GitHub #9 item 1): and in the default cell too. Under `.borderless` only the logo
    /// lifted out of the white capsule (a name-only chip got no cue at all), and the system lift
    /// measured ×1.19 on this capsule (see `DetailLabelLift`), past the 16 pt row gap. So the row
    /// passes `cardFocusButtonStyle(lift: .manual)` (a custom style in both zoom-on cells) and the
    /// chip scales itself ×1.12 (`smallLabelRise`) in both; No Zoom stays the still ring.
    private var artworkLift: CardFocusMode {
        PlainLabelRing.smallLabelLift(accentFocusRing: accentFocusRing, noZoomOnFocus: noZoomOnFocus)
    }

    var body: some View {
        // BUG-41: CachedAsyncImage over the raw AsyncImage (company logos re-decoded on every
        // scroll-triggered re-render before this). `company.logo` empty/nil guarded outside the
        // image, matching the old `URL(string: "")` == nil no-fetch behavior.
        Group {
            if let logo = company.logo, !logo.isEmpty {
                CachedAsyncImage(string: logo, contentMode: .fit, failure: { CompanyChip.nameFallback(company.name) })
            } else {
                CompanyChip.nameFallback(company.name)
            }
        }
        .frame(height: CompanyChipMetrics.logoHeight)
        .frame(minWidth: 60, maxWidth: 180)
        .padding(.horizontal, Theme.Spacing.md)
        .padding(.vertical, Theme.Spacing.xs)
        .background(Color.white.opacity(0.92), in: Capsule())
        // BUG-111: deliberately NO band inset here, unlike `FolderTile`/`CastCard`'s `ringInset`
        // shrink. This chip's outer band is already white PADDING, not artwork: the vertical
        // margin is `Theme.Spacing.xs` (8pt) and the horizontal is `Theme.Spacing.md` (16pt),
        // both ≥ `ringWidth` (4pt), so the ring lands inside the capsule's own filler and never
        // overpaints the logo — the BUG-64 overpaint `ringInset` exists to avoid never had a
        // chance to happen here in the first place. Reserving a second band on top of that would
        // ALSO break capsule/ring concentricity: unlike the avatar's perfect circle, this capsule
        // is not square, so a per-axis shrink (the mechanism `FolderTile`/`CastCard` use) would
        // turn the shrunk capsule into a different aspect ratio than the platter it sits inside.
        .overlay {
            if let ring = PlainLabelRing.resolve(accentFocusRing: accentFocusRing,
                                                 noZoomOnFocus: noZoomOnFocus,
                                                 focused: stillFocused) {
                // BUG-111 review finding 1: this capsule is a WHITE surface
                // (`Color.white.opacity(0.92)` above) — the only one among the plain-label ring
                // sites (`FolderTile`, `CastCard` both sit on dark artwork), so the still-mode
                // ring needs the light-surface neutral, not `stillHighlight`'s near-white. The
                // accent ring is unaffected — `ring.color` still drives it.
                Capsule().strokeBorder(
                    ring == .accent ? ring.color : PlainLabelRing.stillColor(onLightSurface: true),
                    lineWidth: ringWidth
                )
            }
        }
        .modifier(DebugAXIdentifier("company_artwork"))
        .modifier(CardArtworkFocusLift(
            mode: artworkLift,
            isFocused: stillFocused,
            // `CompanyChipMetrics.capsuleHeight`/`.platterCornerRadius`: the CAPSULE's true
            // rendered box, not the 36pt logo frame inside it — the same "measure the box the
            // ring traces" convention `FolderTile`/`CastCard` follow.
            artworkHeight: CompanyChipMetrics.capsuleHeight,
            cornerRadius: CompanyChipMetrics.platterCornerRadius,
            // BUG-111: the whole reason `CardArtworkFocusLift.rise` and
            // `PlainLabelRing.smallLabelRise` exist — the flat 20pt every other card class rises
            // by would more than double this 52pt capsule (`1 + 2×20/52 ≈ 1.77`) inside a 16pt
            // row gap; see `PlainLabelRing.smallLabelScaleCeiling`'s doc comment for the math.
            rise: CompanyChipMetrics.focusRise,
            // BUG-200: the black platter + shadow in ring mode only; the default cell scales the
            // capsule alone (the platter is a black capsule of the chip's own shape that greys
            // the 0.92-white fill and adds a shadow; whether scale alone reads is a device look).
            focusShadow: PlainLabelRing.smallLabelPlatter(accentFocusRing: accentFocusRing,
                                                          noZoomOnFocus: noZoomOnFocus)
        ))
        .modifier(DebugAXIdentifier("company_card"))
        // No `CardCaptionFocusDrop` — the chip has no caption slot below it to drop. No
        // `.posterButtonShape()` — that sets a rounded-RECT border shape only a system button
        // style consumes, and ring mode installs `RingCardButtonStyle`, a custom style that
        // receives no system treatment at all (same reasoning `CastCard`'s circular avatar rests
        // on, just applied to this capsule instead). No `.nuvioCardDepth` — the shared Kotlin
        // `NuvioCardDepthSurface` enum (mirrored here as `CardDepthSurface`) has no `.companies`
        // case, so there is nothing for this chip to opt into; the depth-rail contract is
        // untouched by this fix.
        .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: stillFocused)
    }

    @ViewBuilder
    private static func nameFallback(_ name: String) -> some View {
        Text(name)
            .font(Theme.Font.caption)
            .foregroundStyle(.black)
    }
}

/// Identifiable wrapper so the series primary action can drive `.fullScreenCover(item:)`.
private struct SeriesPlayRoute: Identifiable {
    let meta: MetaDetails
    let action: SeriesPrimaryAction
    /// Hold-Play "Choose Source…": the picker skips auto-play and shows the list. Carried on the
    /// route (not read from view state) so the cover's content closure is self-contained.
    var forceManual: Bool = false
    /// FEAT-35 Start Over: the picker plays from 0 instead of the saved position.
    var startFromBeginning: Bool = false
    var id: String { action.videoId }

    /// The resolved episode (by season/episode number) — the Info header shows ITS still +
    /// overview, not the series poster/synopsis, matching the EpisodesSection launch path.
    private var episode: MetaVideo? {
        guard let s = action.seasonNumber?.value, let e = action.episodeNumber?.value else { return nil }
        return meta.videos.first { $0.season?.value == s && $0.episode?.value == e }
    }
    /// Episode still (action's, else the resolved episode's); blank addon values count as missing.
    var episodeStill: String? {
        let still: String? = action.episodeThumbnail
        if let still, !still.isEmpty { return still }
        let epStill: String? = episode?.thumbnail
        return (epStill ?? "").isEmpty ? nil : epStill
    }
    var synopsis: String? {
        let overview: String? = episode?.overview
        if let overview, !overview.isEmpty { return overview }
        let d: String? = meta.description_
        return d
    }

    /// "S1E1 · Pilot"-style picker title (falls back to the action label).
    var pickerTitle: String {
        if let s = action.seasonNumber?.value, let e = action.episodeNumber?.value {
            let name: String? = action.episodeTitle
            if let name, !name.isEmpty { return "S\(s)E\(e) \u{00B7} \(name)" }
            return "S\(s)E\(e)"
        }
        return action.label
    }
}

/// Hold Play (long Select press) → "Choose Source…", for the Detail Play button. The menu only has
/// an item while Settings → Playback → Auto-Play Best Source is on (with it off a plain press
/// already opens the source list) and Play is enabled (`TitleHoldMenuPolicy.holdPlayMenuAvailable`).
/// The button's own tap action still fires on a normal press; the menu is a `.contextMenu`, which
/// tvOS opens on a long Select press.
///
/// The `.contextMenu` is attached UNCONDITIONALLY and only its content varies. An `if` around the
/// modifier changed the Play button's view identity whenever the setting flipped, rebuilding the
/// focused button after the first render.
private struct HoldPlayChooseSourceMenu: ViewModifier {
    let autoPlayFirstStreamOn: Bool
    let isPlayEnabled: Bool
    let chooseSource: () -> Void

    func body(content: Content) -> some View {
        content.contextMenu {
            if TitleHoldMenuPolicy.holdPlayMenuAvailable(autoPlayFirstStreamOn: autoPlayFirstStreamOn,
                                                         isPlayEnabled: isPlayEnabled) {
                Button(action: chooseSource) {
                    Label("Choose Source…", systemImage: "list.and.film")
                }
            }
        }
    }
}


/// beta.18 verdict (BUG-127): Detail scrim stops + synopsis-panel constants, lifted out of
/// `DetailView` so tests can pin them.
/// UX-18 (review r1 P2-6): the Cinematic shelf as one bitmap, `DetailScrim.cinematicShelfAlpha`
/// sampled on a 192 × 108 grid (a 20 px cell on the 3840 × 2160 box, well under the shelf's 0.04
/// ramps) and rendered once per process; the overlay stretches it over the screen. A single texture
/// draw where the masked pair of gradients cost an offscreen pass per frame.
nonisolated enum DetailScrimShelf {
    static let width = 192
    static let height = 108

    static let image: UIImage = {
        let size = CGSize(width: width, height: height)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = false
        return UIGraphicsImageRenderer(size: size, format: format).image { context in
            let cg = context.cgContext
            for row in 0..<height {
                let y = (Double(row) + 0.5) / Double(height)
                for col in 0..<width {
                    let x = (Double(col) + 0.5) / Double(width)
                    let alpha = DetailScrim.cinematicShelfAlpha(x: x, y: y)
                    guard alpha > 0 else { continue }
                    cg.setFillColor(UIColor(white: 0, alpha: alpha).cgColor)
                    cg.fill(CGRect(x: col, y: row, width: 1, height: 1))
                }
            }
        }
    }()
}

nonisolated enum DetailScrim {
    static let horizontalLeading: Double = 0.80
    static let horizontalMid: Double = 0.30
    static let horizontalTrailing: Double = 0.18
    static let horizontalTrailingOverPoster: Double = 0.26
    static let verticalClearUntil: Double = 0.60
    static let verticalBottom: Double = 0.70
    static let panelGlassTint: Double = 0.30
    static let panelFlatFill: Double = 0.55
    static let panelWidth: CGFloat = 560
    static let panelCornerRadius: CGFloat = 24
    /// review r1 (P3-6): synopsis panel line cap (was 12, truncating long overviews).
    static let panelMaxLines = 18

    /// beta.19-rc1 verdict (D2, BUG-140): no `scrolling:` input — scrolling never changes glass.
    static func panelUsesFlatFill(trailerActive: Bool, glassDisabled: Bool) -> Bool {
        DetailView.panelUsesFlatFill(trailerActive: trailerActive, glassDisabled: glassDisabled)
    }

    // MARK: FEAT-35 Cinematic scrim

    /// FEAT-35 (Detail revamp, Cinematic only): a lighter horizontal + vertical pair plus a radial
    /// darkening centred bottom-leading under the text block, so the rest of the art stays brighter.
    /// The classic stops above are the CEILING for the art: `cinematicCompositeAlpha` must never
    /// exceed `classicCompositeAlpha` above y = 0.4 (`DetailScrimCinematicTests`). Batch C made the
    /// bottom band darker than Classic on purpose; see the Batch C note below.
    ///
    /// beta.19-rc1 verdict (D3, BUG-127; Steven's Oak Street and Monstre photos): the Cinematic art
    /// still read darkened, so every stop is at or below its beta.18 value (the trailing stop and
    /// the vertical start are unchanged) and the darkness now sits under the text column instead of
    /// across the whole left half:
    ///   - leading 0.55 → 0.30 and mid 0.15 → 0.06: the top-left composite goes 0.599 → 0.332;
    ///   - over-poster trailing 0.10 → 0.06;
    ///   - vertical bottom 0.60 → 0.55;
    ///   - radial opacity 0.55 → 0.50 and end radius 0.70 → 0.62 of the width: the bottom-left
    ///     corner goes 0.919 → 0.8425 and the synopsis/meta block (x 0.03–0.30, y 0.55–0.75) goes
    ///     from a mean of 0.646 to 0.485 (minimum 0.477 → 0.311), which is the floor the text still
    ///     needs (`DetailScrimCinematicTests.testTextBlockFloor`); the art region (x 0.5–1, y 0–0.6)
    ///     goes from a mean of 0.081 to 0.031.
    ///
    /// Batch C (Steven's rc2 reference photo, 2026-10-18): the vertical band starts at 0.40 and ends
    /// at 0.85, so the text block's mean is 0.638 (minimum 0.457), the bottom quarter's mean 0.746
    /// and the bottom-left corner 0.9475. Above y = 0.4 nothing changed (art mean 0.031 there); the
    /// right edge at y = 0.6 now reads 0.28.
    static let cinematicHorizontalLeading: Double = 0.30
    static let cinematicHorizontalMid: Double = 0.06
    static let cinematicHorizontalTrailing: Double = 0.00
    static let cinematicHorizontalTrailingOverPoster: Double = 0.06
    /// Batch C (Steven, rc2 2026-10-04, with a reference photo: "a darker area behind the synopsis
    /// and at the bottom of the page"): the full-width bottom band starts higher and ends much
    /// darker, so the meta line, synopsis, buttons and the row under them read on any art. Above
    /// `cinematicVerticalClearUntil` nothing changed: the art keeps rc1's lighter look (D3).
    static let cinematicVerticalClearUntil: Double = 0.40
    static let cinematicVerticalBottom: Double = 0.85
    /// Black at this opacity at the bottom-leading corner, fading linearly to clear.
    static let cinematicRadialOpacity: Double = 0.50
    /// The radial's end radius as a fraction of the screen WIDTH.
    static let cinematicRadialEndRadiusFraction: Double = 0.62
    /// UX-18 (2026-10-22): the shelf under the meta and ratings lines (see `cinematicScrimOverlay`).
    /// Chosen on the composite grid: the meta band (x 0.03–0.30, y 0.44–0.54) goes from a mean of
    /// 0.473 / minimum 0.323 to 0.594 / 0.417, the synopsis block and the art region do not move,
    /// and no grid point exceeds the Classic ceiling (y ≤ 0.4) or build 284 (`DetailScrimCinematicTests`).
    static let cinematicShelfOpacity: Double = 0.35
    /// The shelf is clear from this fraction of the width rightward.
    static let cinematicShelfEndX: Double = 0.50
    static let cinematicShelfTop: Double = 0.42
    static let cinematicShelfBottom: Double = 0.56
    /// Linear ramps of this height above the top and below the bottom.
    static let cinematicShelfSoftEdge: Double = 0.04
    /// The aspect the composite math measures radial distance in (the tvOS screen).
    static let compositeAspectWidth: Double = 1920
    static let compositeAspectHeight: Double = 1080

    /// Composite darkness (1 − Π(1 − aᵢ)) of the classic scrim at unit point (x, y), y = 0 at top.
    static func classicCompositeAlpha(x: Double, y: Double, overPoster: Bool) -> Double {
        let horizontal = threeStop(x, horizontalLeading, horizontalMid,
                                   overPoster ? horizontalTrailingOverPoster : horizontalTrailing)
        let vertical = verticalRamp(y, clearUntil: verticalClearUntil, bottom: verticalBottom)
        return 1 - (1 - horizontal) * (1 - vertical)
    }

    /// Composite darkness of the Cinematic scrim at unit point (x, y), y = 0 at top.
    static func cinematicCompositeAlpha(x: Double, y: Double, overPoster: Bool) -> Double {
        let horizontal = threeStop(x, cinematicHorizontalLeading, cinematicHorizontalMid,
                                   overPoster ? cinematicHorizontalTrailingOverPoster : cinematicHorizontalTrailing)
        let vertical = verticalRamp(y, clearUntil: cinematicVerticalClearUntil, bottom: cinematicVerticalBottom)
        let dx = x * compositeAspectWidth
        let dy = (1 - y) * compositeAspectHeight
        let endRadius = cinematicRadialEndRadiusFraction * compositeAspectWidth
        let distance = (dx * dx + dy * dy).squareRoot()
        let radial = cinematicRadialOpacity * max(0, 1 - distance / endRadius)
        return 1 - (1 - horizontal) * (1 - vertical) * (1 - radial) * (1 - cinematicShelfAlpha(x: x, y: y))
    }

    /// UX-18: the shelf's own alpha at (x, y); `DetailScrimShelf.image` is this function sampled.
    static func cinematicShelfAlpha(x: Double, y: Double) -> Double {
        let tx = min(max(x, 0), 1)
        let horizontal = tx >= cinematicShelfEndX ? 0 : cinematicShelfOpacity * (1 - tx / cinematicShelfEndX)
        let ty = min(max(y, 0), 1)
        let top = cinematicShelfTop, bottom = cinematicShelfBottom, soft = cinematicShelfSoftEdge
        let vertical: Double
        if ty < top - soft || ty > bottom + soft { vertical = 0 }
        else if ty < top { vertical = (ty - (top - soft)) / soft }
        else if ty <= bottom { vertical = 1 }
        else { vertical = 1 - (ty - bottom) / soft }
        return horizontal * vertical
    }

    /// Piecewise-linear through three equally spaced stops (x = 0, 0.5, 1), as `LinearGradient`
    /// draws three colours.
    private static func threeStop(_ x: Double, _ leading: Double, _ mid: Double, _ trailing: Double) -> Double {
        let t = min(max(x, 0), 1)
        return t <= 0.5 ? leading + (mid - leading) * (t / 0.5) : mid + (trailing - mid) * ((t - 0.5) / 0.5)
    }

    /// Clear until `clearUntil`, then linear to `bottom` at y = 1.
    private static func verticalRamp(_ y: Double, clearUntil: Double, bottom: Double) -> Double {
        let t = min(max(y, 0), 1)
        guard t > clearUntil, clearUntil < 1 else { return 0 }
        return bottom * (t - clearUntil) / (1 - clearUntil)
    }
}

#if DEBUG
/// W5 item 4: writes a button's laid-out whole-point height into `heights[key]` (DEBUG only).
private struct ProbeActionHeight: ViewModifier {
    let key: String
    @Binding var heights: [String: Int]

    func body(content: Content) -> some View {
        content.onGeometryChange(for: Int.self, of: { Int($0.size.height.rounded()) },
                                 action: { if heights[key] != $0 { heights[key] = $0 } })
    }
}

private extension View {
    func probeActionHeight(_ key: String, _ heights: Binding<[String: Int]>) -> some View {
        modifier(ProbeActionHeight(key: key, heights: heights))
    }
}
#endif

/// Review finding A: the keys of the Cast cards (with a person link) that are built right now.
final class DetailRealizedKeysBox {
    var keys: Set<String> = []
}

/// Review round 2 (finding 1): the Cast row's `ScrollPosition`, held outside the view's state so the
/// user's own scrolling (which writes it back through the binding) never re-runs `DetailView.body`.
final class DetailRailPositionBox {
    var position = ScrollPosition()
}

/// Review finding B: the values `DetailView` derives from `model.meta` and reads several times per
/// body pass. Rebuilt only when the meta object (identity: Kotlin's model is immutable) or an input
/// changes; a reference in `@State`, written during the body pass like `DetailTailStopBox`.
final class DetailMetaDerivedBox {
    struct Inputs: Equatable {
        var appleStyle: Bool
        var castIdsReleased: Bool
    }
    struct Values {
        var credits: [DetailCreditItem] = []
        var companies: [(company: MetaCompany, isNetwork: Bool)] = []
        var split: (trailers: [MetaTrailer], bonus: [MetaTrailer]) = ([], [])
        var hasNumberedEpisodes = false
        var hasTrailers = false
        var hasMoreLikeThis = false
        var hasCollection = false
    }

    private var meta: MetaDetails?
    private var inputs: Inputs?
    private var values = Values()

    var credits: [DetailCreditItem] { values.credits }
    var companies: [(company: MetaCompany, isNetwork: Bool)] { values.companies }
    var split: (trailers: [MetaTrailer], bonus: [MetaTrailer]) { values.split }
    var hasNumberedEpisodes: Bool { values.hasNumberedEpisodes }
    var hasTrailers: Bool { values.hasTrailers }
    var hasMoreLikeThis: Bool { values.hasMoreLikeThis }
    var hasCollection: Bool { values.hasCollection }

    func refresh(meta newMeta: MetaDetails?, inputs newInputs: Inputs, build: (MetaDetails?) -> Values) {
        if let inputs, inputs == newInputs, meta === newMeta { return }
        meta = newMeta
        inputs = newInputs
        values = build(newMeta)
    }
}
