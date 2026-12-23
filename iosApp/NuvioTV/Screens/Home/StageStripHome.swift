import SharedCore
import SwiftUI
import UIKit

// Home Stage & Strip (P1 §1): the Stage layout of Home, mounted by `HomeView` (E5) in place of
// Classic's rows region when Home Layout is Stage.
//
//     StageStripHome                              ZStack(.topLeading), ignores the safe area
//     ├─ layer 0   AmbientWashLayer               the blurred wash of the stage's title (S8)
//     ├─ StageView                                art (full screen, alpha-masked), text block
//     └─ VStack
//        ├─ Color.clear  stageHeight              the stage block's place: nothing focusable
//        └─ StripPager   stripHeight              one row per page, the next heading peeking
//
// Everything else on `HomeView`'s body still applies and is wanted: its `NavigationStack(path:)`,
// the `.navigationDestination`s, the Continue Watching `.fullScreenCover`, `model.acquire()` /
// `release()`, `startUpcoming()` and `startWatchlist()`. This view must NOT acquire the model.
//
// None of Classic's pinned machinery is mounted here (P1 §1.2): rows get no pinned environment, so
// their reaches stay 0 and their headings are the plain `Text` above the shelf (with the add-on's
// name after a catalog heading, W2-A §5).
//
// W2-A (§7): this view is the ONLY place the stage's background trailer is armed. Every gate it
// depends on arrives through `onReceive` / `onChange` (the swap output's rest, the focus commit, the
// covers, the scene, the setting, the system autoplay preference, the chrome) and goes through one
// funnel, `syncBackgroundTrailer`. No trailer or swap state is read in `body` (only the setting and
// `scenePhase`, neither of which moves with focus), so the strip never re-renders for a rest, an arm
// or a trailer start.

/// What the strip's rows can ask Home's navigation to do.
struct StageHomeActions {
    /// Continue Watching: open the stream picker (`HomeView.resume`).
    let resume: (ResumeTarget) -> Void
    /// Push onto Home's stack (`HomeView.homePath`).
    let push: (TitleRoute) -> Void
}

/// What covers Home from `HomeView`'s own presentation machinery (the shell is read separately).
nonisolated struct StageCover: Equatable {
    /// Something is pushed over Home (`!homePath.isEmpty`).
    var pushed: Bool
    /// The Continue Watching stream picker is up.
    var resume: Bool
}

/// See the file header.
struct StageStripHome: View {
    @ObservedObject var model: HomeViewModel
    let actions: StageHomeActions
    let cover: StageCover
    /// `HomeView.isScrolledDown`: `rowIndex > 0`, written only when it changes (§6).
    @Binding var isScrolledDown: Bool

    /// Held for its lifetime, never observed: it publishes nothing (#5).
    @StateObject private var stage = StageController()
    /// H9 (P4 R2): the Stage rail route's own state (the captured row, Home's cover), in a reference
    /// box so neither write re-renders the strip.
    @State private var railRouteBox = StageRailRouteBox()
    /// R1: the rail's content shift (36 with the rail Always Visible, from `.railTabRoot`; else 0).
    @Environment(\.railLeadingInset) private var railLeadingInset
    @Environment(\.posterStyle) private var posterStyle
    /// Held, never observed (HomeView's rule): read at Menu-press time, in the page-start write and
    /// in the trailer gate only. The rail (H9) is its only observer.
    @Environment(\.navigationChrome) private var navigationChrome
    /// Held, never observed: the shell cover arrives through `onReceive`.
    @Environment(\.tabBarVisibility) private var tabBarVisibility
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// §7: the background trailer plays only while the scene is active (read at the event, and its
    /// changes re-run the trailer funnel).
    @Environment(\.scenePhase) private var scenePhase
    @AppStorage("no_zoom_on_focus") private var noZoomOnFocus = false
    /// B1 (BUG-145 + FEAT-67): Show Catalog Details in Headings (`HeadingDetailsSetting`, default
    /// off) gates the headings' add-on name and the folder previews' "name · N sources" line.
    @AppStorage(HeadingDetailsSetting.defaultsKey) private var catalogDetailsInHeadings = HeadingDetailsSetting.defaultValue
    @AppStorage("home_upcoming_row_enabled") private var upcomingRowEnabled = true
    /// Mirrors HomeView's `home_watchlist_row_enabled` (default ON).
    @AppStorage("home_watchlist_row_enabled") private var watchlistRowEnabled = true
    @AppStorage("inline_trailers_enabled") private var inlineTrailersEnabled = false
    @AppStorage("trailer_playback_location") private var trailerPlaybackLocation = "poster"

    /// Classic's row keys, so `pinnedRowUpFallbackTarget(rowKey:)` and the focus memory agree.
    static let continueWatchingKey = HomeTopRowKey.continueWatching
    static let watchlistKey = HomeTopRowKey.watchlist
    static let upcomingKey = HomeTopRowKey.upcoming

    var body: some View {
        #if DEBUG
        let _ = HomeBodyCounter.tick("StageStripHome")
        #endif
        let geo = geometry
        let keys = rowKeys
        ZStack(alignment: .topLeading) {
            // Layer 0 (S8): the ambient wash. It observes the swap driver's wash feed itself, so
            // this view never re-renders on a swap (#5); switched off, it draws nothing and the
            // page background shows through.
            AmbientWashLayer(feed: stage.swap.washFeed)
            StageView(controller: stage, geometry: geo)
            VStack(spacing: 0) {
                // The stage block's place. Nothing focusable lives here, so Up from row 0 goes to
                // the tab bar (in Rail mode Up has no target there and never reveals, §6).
                Color.clear
                    .frame(height: geo.stageHeight)
                    .allowsHitTesting(false)
                strip(keys: keys, geometry: geo)
                    .frame(height: geo.stripHeight)
            }
            #if DEBUG
            StripDebugLabel(debug: stage.swap.debug)
            StripFitDebugLabel(debug: stage.swap.debug)
            StageTrailerDebugLabel(debug: stage.swap.debug)
            #endif
        }
        // Kept exactly as the spike had it: the strip's page arithmetic is in full-screen points.
        .ignoresSafeArea()
        // The stage frame changes only with a settings change (Poster Size, Hide Titles, No Zoom,
        // font), animated like Classic's plan animation; never with a swap or a page.
        .animation(.easeInOut(duration: 0.28), value: geo)
        .onAppear {
            stage.start()
            stage.swap.setReduceMotion(reduceMotion)
            stage.bgTrailer.prefersReducedMotion = reduceMotion
            // §7: where Trailers on Focus plays in Stage, stated once on mount and once per actual
            // flip (`.onChange` below), never per render.
            Self.logTrailerLocation(background: backgroundTrailerMode)
        }
        .onDisappear {
            // Home Layout switched to Classic (or the shell went away): the player slot goes back.
            stage.stopBackgroundTrailer(reason: "disappear")
        }
        .onChange(of: reduceMotion) { _, motion in
            stage.swap.setReduceMotion(motion)
            stage.bgTrailer.prefersReducedMotion = motion
        }
        // §5: Home's Continue Watching row, as the stage copy's lookup (the folder page installs
        // none). `@Published` emits on willSet: use the payload. An unchanged republish is a no-op.
        .onReceive(model.$continueWatching) { entries in
            stage.setContinueWatching(entries)
        }
        // §7 arm/teardown. The swap output's `restingKey` going non-nil is the rest the trailer arms
        // on; any focus activity or page start clears it, which tears the trailer down. Payload, not
        // the property (willSet).
        .onReceive(stage.swap.$output) { output in
            stageOutputChanged(output)
        }
        // §7: the focus commit the arming rule checks the rest against (a See All tile or an
        // art-less folder leaves the stage on the previous title).
        .onReceive(stage.focusModel.$focusedItem) { item in
            syncBackgroundTrailer(reason: "focus", focused: .some(item))
        }
        // §7: the chrome taking focus stops the trailer (the rail, H9; R2's teardown).
        .onReceive(navigationChrome.$isFocusedChrome) { focused in
            syncBackgroundTrailer(reason: "chrome", chromeFocused: focused)
        }
        // §7: tvOS Accessibility ▸ Motion ▸ Auto-Play Video Previews, read live by the funnel; its
        // change notification re-runs it (HomeView's `systemVideoAutoplayEnabled` rule, without the
        // `@State` mirror: nothing here reads it in `body`).
        .onReceive(NotificationCenter.default.publisher(
            for: UIAccessibility.videoAutoplayStatusDidChangeNotification)) { _ in
            syncBackgroundTrailer(reason: "autoplay")
        }
        .onChange(of: scenePhase) { _, phase in
            syncBackgroundTrailer(reason: "scene", scene: phase)
        }
        .onChange(of: backgroundTrailerMode) { _, mode in
            Self.logTrailerLocation(background: mode)
            syncBackgroundTrailer(reason: "mode")
        }
        // §4.3 seed: once the rows gate opens, the first strip row's first item (the card tvOS
        // focuses at launch), so the first commit is a silent gap-fill: no double paint.
        .onChange(of: seedSignature, initial: true) { _, _ in
            stage.seed(seedItem, rowHeading: seedRowHeading)
        }
        .onChange(of: keys) { _, newKeys in
            stage.memory.prune(keeping: Set(newKeys))
        }
        .onChange(of: geo, initial: true) { _, newGeometry in
            StageStripProbe.shared.logGeometry(newGeometry)
        }
        // HomeView's `syncHeroFocusCover` rule: a push or the stream picker restores row focus when it
        // lifts; the shell alone (a tab switch, a cross-stack cover) does not.
        .onChange(of: cover, initial: true) { _, _ in
            syncCover(shell: nil)
        }
        .onReceive(tabBarVisibility.$homeSurfaceCovered) { covered in
            // `@Published` emits on willSet: use the payload, not the property.
            syncCover(shell: covered)
        }
        // H9 (P4 §2.5, R2): Stage's rail return route, registered while the Stage layout is mounted.
        // Rail mode only; nothing is registered in Tabs mode.
        .railReturnRoute { stageRailRoute }
    }

    // MARK: Geometry

    private var geometry: StripGeometry {
        // BUG-278: Tabs draws the system bar over the stage's top; the Rail does not.
        StripGeometry.make(.live(style: posterStyle, noZoom: noZoomOnFocus, leadingInset: railLeadingInset,
                                 tabBarAtTop: !NavigationChrome.isRail()))
    }

    // MARK: Rows

    /// Classic's row order and keys: Continue Watching (non-empty), the Watchlist (on and non-empty), Upcoming (on and non-empty), then
    /// `model.rows` as `section.key` / the bare `collection.id`. Deduplicated defensively: a repeated
    /// key would break the strip's `ForEach`.
    private var rowKeys: [String] {
        HomeRowOrder.live(model: model, upcomingEnabled: upcomingRowEnabled, watchlistEnabled: watchlistRowEnabled).stripKeys
    }

    /// Perf review 2026-10-17 (#10): a dictionary lookup (`HomeViewModel.rowsByKey`) instead of a
    /// linear, Kotlin-bridged scan per mounted row.
    private func homeRow(for key: String) -> HomeRow? {
        model.rowsByKey[key]
    }

    @ViewBuilder
    private func strip(keys: [String], geometry geo: StripGeometry) -> some View {
        if keys.isEmpty {
            StageStripPlaceholder(model: model)
                .padding(.leading, geo.contentLeading)
                .padding(.top, Theme.Spacing.lg)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                // Review r1 (B P3-6): Menu with the add-on error's Retry focused opens the rail in
                // Rail mode, as at the strip's row 0 (and Classic's top). nil in Tabs mode.
                .onExitCommand(perform: atTopExit)
        } else {
            StripPager(rowKeys: keys,
                       geometry: geo,
                       controller: stage,
                       linksTabBar: true,
                       reportsTab: "Home",
                       menuPagesToTop: true,
                       atTopExit: atTopExit,
                       onRowChange: { index, key in
                           let down = index > 0
                           if isScrolledDown != down { isScrolledDown = down }
                           // §7: a strip row owns focus again (also when focus comes back from the
                           // tab bar, the rail or a pushed page); the trailer re-arms at the rest.
                           stage.stripFocusGained()
                           // BUG-156: a late engine restoration moving the strip off the pop
                           // restore's row re-grabs it once (`StageController.noteStripRowChanged`).
                           stage.noteStripRowChanged(key: key)
                       },
                       // H9 (#8, R4): Hide While Browsing moves with the strip's page — its curve
                       // and duration, no resting settle. This write owns the rail; the strip's
                       // `reportsScrollToTabBar` mirror (kept for TabBarStateProbe) writes the same
                       // value at its later crossing, a no-op under write-on-change.
                       onPageStart: { index, seconds in
                           guard NavigationChrome.isRail() else { return }
                           navigationChrome.setScrolledDown(tab: 0, index > 0, motion: .page(seconds: seconds))
                       },
                       onStripFocusLost: { stage.stripFocusLost() }) { key in
                rowView(key).onAppear { model.noteHomeRowDrawn() }
            }
            // #23: a synced Poster Size too tall for the stage's 420 pt floor is laid out at the
            // largest height that fits, a re-layout of every row (they all read `\.posterStyle`).
            .environment(\.posterStyle, geo.fits ? posterStyle : posterStyle.withHeight(geo.layoutPosterHeight))
            // D1: settings only (Trailers on Focus + Background), never per focus (the BUG-19 rule).
            .environment(\.trailerPlaysInHero, backgroundTrailerMode)
            // §5 (Stage only): catalog headings carry their add-on's name ("Popular · Cinemeta"),
            // B1: only with Show Catalog Details in Headings on (Steven's rc4 no-go, default off).
            .environment(\.rowHeadingShowsAddon, catalogDetailsInHeadings)
        }
    }

    @ViewBuilder
    private func rowView(_ key: String) -> some View {
        if key == Self.continueWatchingKey {
            continueWatchingRow
        } else if key == Self.watchlistKey {
            watchlistRow
        } else if key == Self.upcomingKey {
            upcomingRow
        } else if let row = homeRow(for: key) {
            switch row {
            case .catalog(let section):
                catalogRow(section)
            case .collection(let collection):
                collectionRow(collection)
            }
        }
    }

    private var continueWatchingRow: some View {
        ContinueWatchingRow(
            entries: model.continueWatching,
            onSelect: { actions.resume(ResumeTarget(entry: $0)) },
            // Up Next cards are dismissed, progress cards cleared (`ContinueWatchingNextUp`).
            onRemove: ContinueWatchingMark.press(from: model) { ContinueWatchingMark.remove($0, $1) },
            onGoToDetails: { actions.push(TitleRoute(preview: HomeRowPreviews.entry($0))) },
            onPlayManually: { actions.resume(ResumeTarget(entry: $0, forceManual: true)) },
            onStartOver: { actions.resume(ResumeTarget(entry: $0, startFromBeginning: true)) },
            onMarkWatched: ContinueWatchingMark.press(from: model) { ContinueWatchingMark.perform($0, $1) },
            shuffleParentIds: model.shuffleParentIds,
            posterPattern: model.continueWatchingPosterPattern,
            onItemFocusChange: { entry in
                stage.report(entry.map { StageCopy.preview(from: $0) },
                             source: Self.continueWatchingKey,
                             prefetch: { model.continueWatching.prefix(8).flatMap { heroBackdropPrefetchURLs(for: $0) } })
            }
        )
    }

    private var upcomingRow: some View {
        UpcomingRow(items: model.upcoming, onItemFocusChange: { item in
            stage.report(item?.toMetaPreview(),
                         source: Self.upcomingKey,
                         prefetch: { model.upcoming.prefix(8).flatMap { heroBackdropPrefetchURLs(for: $0.toMetaPreview()) } })
        })
    }

    /// Home Watchlist row: a catalog-style poster row. A focused card reports like a catalog card
    /// (decision G): logo candidates and backdrop prefetch, so the stage shows its backdrop, logo,
    /// meta line and synopsis, and the background trailer runs under its gate. Select opens Detail
    /// (the card's own `NavigationLink(value: TitleRoute)`), and a title in Continue Watching reads
    /// its progress copy through `StageCopy.progressLookup`, as in every row.
    @ViewBuilder
    private var watchlistRow: some View {
        if let section = model.watchlistSection {
            CatalogRowView(
                section: section,
                previewLimit: CatalogRowView.homePreviewLimit,
                onItemFocusChange: { item in
                    stage.report(item,
                                 source: Self.watchlistKey,
                                 logoCandidates: { Array(section.items.prefix(CatalogRowView.homePreviewLimit)) },
                                 prefetch: { section.items.prefix(8).flatMap { heroBackdropPrefetchURLs(for: $0) } })
                }
            )
        }
    }

    private func catalogRow(_ section: HomeCatalogSection) -> some View {
        CatalogRowView(
            section: section,
            previewLimit: CatalogRowView.homePreviewLimit,
            onItemFocusChange: { item in
                stage.report(item,
                             source: section.key,
                             // BUG-151: unfiltered — `warmRow` filters the logo half itself and
                             // warms every leading item's localized copy.
                             logoCandidates: {
                                 Array(section.items.prefix(CatalogRowView.homePreviewLimit))
                             },
                             prefetch: { section.items.prefix(8).flatMap { heroBackdropPrefetchURLs(for: $0) } })
            }
        )
        // BUG-35: localize this row's leading items when it scrolls into view.
        .onAppear { model.rowAppeared(sectionKey: section.key) }
    }

    private func collectionRow(_ collection: NuvioCollection) -> some View {
        CollectionRowView(collection: collection, onFolderFocusChange: { folder in
            // A folder with neither a backdrop nor a logo reports nil, and the stage keeps its title.
            stage.report(folder.flatMap { HomeRowPreviews.folder(collection: collection, folder: $0,
                                                                 showsDetails: catalogDetailsInHeadings) },
                         source: collection.id,
                         // BUG-173: `CollectionRowView` draws `collection.title` as this row's heading.
                         rowHeading: collection.title,
                         prefetch: { HomeRowPreviews.collectionArtURLs(collection) })
        })
        // Wave H: warm every folder's hero art when the ROW appears, not on first focus.
        .onAppear { stage.rowAppeared(collection: collection) }
    }

    // MARK: Seed (§4.3)

    /// The first strip row's first item once the rows gate is open; when that item has no stage
    /// preview (a collection folder with neither a backdrop nor a logo), the next row's, so a
    /// collection-first Home still opens on a title.
    private var seedItem: MetaPreview? {
        guard model.rowsGateOpen else { return nil }
        for key in rowKeys {
            if let item = firstPreview(ofRow: key) { return item }
        }
        return nil
    }

    /// BUG-173: the seed's row heading when the seed is a collection folder (the collection's title,
    /// which its row draws as the heading), so a collection-first Home does not print it twice.
    private var seedRowHeading: String? {
        guard let item = seedItem, StageCopy.isFolderPreview(item) else { return nil }
        for key in rowKeys {
            if case .collection(let collection)? = homeRow(for: key),
               item.id.hasPrefix("\(collectionHeroIdScheme)\(collection.id)/") {
                return collection.title
            }
        }
        return nil
    }

    private var seedSignature: String {
        guard let item = seedItem else { return "-" }
        return "\(item.type):\(item.id)"
    }

    private func firstPreview(ofRow key: String) -> MetaPreview? {
        if key == Self.continueWatchingKey {
            return model.continueWatching.first.map { StageCopy.preview(from: $0) }
        }
        if key == Self.watchlistKey { return model.watchlistSection?.items.first }
        if key == Self.upcomingKey {
            return model.upcoming.first?.toMetaPreview()
        }
        guard let row = homeRow(for: key) else { return nil }
        switch row {
        case .catalog(let section):
            return section.items.first
        case .collection(let collection):
            return collection.folders.first.flatMap {
                HomeRowPreviews.folder(collection: collection, folder: $0, showsDetails: catalogDetailsInHeadings)
            }
        }
    }

    // MARK: Chrome

    /// Menu at row 0 (§6, P4 R3): in Rail mode, open the rail (HomeView's `railMenuRevealHandler`
    /// rule); in Tabs mode nil, so the system default applies (focus to the tab bar, then exit). From
    /// any later row Menu still pages to row 0 first (the strip's own handler). Inside a rail Menu
    /// opened, Menu is the system default (R4). Up at row 0 has no target in Rail mode and never
    /// reveals (BUG-98).
    private var atTopExit: (() -> Void)? {
        guard NavigationChrome.isRail() else { return nil }
        let chrome = navigationChrome
        return {
            // Read at press time, not as a body dependency.
            guard !chrome.isFocusedChrome else { return }
            chrome.requestReveal(.menu)
        }
    }

    /// H9 (P4 §2.5, R2): where a rail exit puts focus back on Stage Home. `capture` records the row
    /// that owns the strip (`currentRowKey`, kept after focus leaves the strip); `restore` asks the
    /// pager for that row's remembered card through P1's rungs (`requestFocus(rowKey:itemId:)`
    /// moves the mounted window to the row before asking it for focus). A Left entry comes from card
    /// 0, which the memory then holds. Declines while a push or the Continue Watching picker covers
    /// Home. A tab switch back to Home with nothing captured this session falls to the live row.
    private var stageRailRoute: RailReturnRoute {
        let controller = stage
        let box = railRouteBox
        return RailReturnRoute(
            name: "home",
            capture: { box.savedRow = controller.currentRowKey },
            restore: {
                guard !box.covered, let row = box.savedRow ?? controller.currentRowKey else { return false }
                controller.requestFocus(rowKey: row, itemId: controller.memory.itemId(for: row))
                return true
            },
            vetoesLeftArm: { false }
        )
    }

    /// D1: the rows skip the in-row morph when the trailer plays in the stage (W2-A).
    private var backgroundTrailerMode: Bool {
        inlineTrailersEnabled && trailerPlaybackLocation == "hero"
    }

    private func syncCover(shell: Bool?) {
        let restoresFocus = cover.pushed || cover.resume
        // H9: the Stage rail route declines while Home is covered by a push or the stream picker.
        railRouteBox.covered = restoresFocus
        // BUG-156 (P2; Steven, beta.19-rc3 follow-ups 2026-10-09 and 10-14: "Home doesn't come back
        // to where I was after a collection"): the strip relied on the focus engine's restoration
        // alone when a pushed folder page or Detail popped. The engine restores the VIEW it last
        // focused; when that view was replaced while Home was covered (the In Row trailer's morphed
        // card collapsing back to a poster when the cover tore the trailer down is one), or the
        // pager had moved its mounted window, it falls back to its default candidate instead. So
        // the push edge captures the strip row (`currentRowKey`, a row change during the cover
        // cannot redirect it), and the pop edge asks the pager for that row's remembered card
        // through the rail route's rungs (`StageController.restoreAfterUncover`), once per pop. The
        // Continue Watching picker lifting is not a pop and restores nothing here (its cover keeps
        // the strip mounted and focus where it was).
        if cover.pushed != railRouteBox.wasPushed {
            railRouteBox.wasPushed = cover.pushed
            if cover.pushed {
                railRouteBox.pushOriginRow = stage.currentRowKey
                railRouteBox.pushOriginItem = stage.currentRowKey.flatMap { stage.memory.itemId(for: $0) }
                stage.cancelUncoverRestore()
            } else if !cover.resume, let row = railRouteBox.pushOriginRow {
                let item = railRouteBox.pushOriginItem
                railRouteBox.pushOriginRow = nil
                railRouteBox.pushOriginItem = nil
                stage.restoreAfterUncover(rowKey: row, itemId: item)
            }
        }
        stage.setCovered(restoresFocus || (shell ?? tabBarVisibility.homeSurfaceCovered),
                         restoresFocus: restoresFocus)
        // §7: any cover stops the background trailer; lifting one lets the next rest arm it again.
        syncBackgroundTrailer(reason: "cover", shellCovered: shell)
    }

    // MARK: Background trailer (W2-A, §7)

    /// `[TrailerPipeline] trailerLocation stage=bg|row`: `bg` = the stage's background trailer
    /// (Trailer Location "hero"), `row` = the in-row morph (or nothing, with Trailers on Focus off).
    /// Classic's own `trailerLocation heroMode=` line is HomeView's.
    private static func logTrailerLocation(background: Bool) {
        NSLog("[TrailerPipeline] trailerLocation stage=%@", background ? "bg" : "row")
    }

    /// The swap output changed (a payload from willSet). `restingKey` going non-nil is the rest the
    /// trailer arms on; any focus activity or page start clears it, which tears the trailer down.
    private func stageOutputChanged(_ output: StageSwapOutput) {
        let reason = output.restingKey == nil ? "activity" : "rest"
        syncBackgroundTrailer(reason: reason, output: output)
    }

    /// The background trailer's one funnel: builds the gate from what this view knows and hands it,
    /// with the swap output and the committed focus, to `StageController.syncBackgroundTrailer`,
    /// which arms or tears down on change only. A caller fed by a `@Published` publisher passes the
    /// value it was handed (the publisher fires in willSet, so the property still holds the old
    /// value); everything else is read live, here, at the event, never through `body`.
    ///
    /// Arm: the trailer setting, the system autoplay preference, an active scene, nothing covering
    /// Home, a strip row owning focus, the chrome not holding it, and the stage at rest on the
    /// focused, non-folder title (`StageTrailerGate`). Trailer Start Delay then runs as the dwell
    /// (M4): Automatic starts it 1 s after the strip's rest, a fixed N counts from this arm.
    private func syncBackgroundTrailer(reason: String,
                                       output: StageSwapOutput? = nil,
                                       focused: MetaPreview?? = nil,
                                       shellCovered: Bool? = nil,
                                       chromeFocused: Bool? = nil,
                                       scene: ScenePhase? = nil) {
        let gate = StageTrailerGate(
            modeOn: backgroundTrailerMode,
            autoplayAllowed: UIAccessibility.isVideoAutoplayEnabled,
            sceneActive: (scene ?? scenePhase) == .active,
            covered: cover.pushed || cover.resume || (shellCovered ?? tabBarVisibility.homeSurfaceCovered),
            stripOwnsFocus: stage.stripOwnsFocus,
            chromeHoldsFocus: chromeFocused ?? navigationChrome.isFocusedChrome
        )
        stage.syncBackgroundTrailer(gate,
                                    output: output ?? stage.swap.output,
                                    focused: focused ?? stage.focusModel.focusedItem,
                                    reason: reason)
    }
}

/// H9 (P4 R2): the Stage rail route's state. A reference box (never observed), so the captured row
/// and the cover flag never re-render the strip.
@MainActor
final class StageRailRouteBox {
    /// The strip row that owned focus when the rail armed (nil until the first capture).
    var savedRow: String?
    /// A push or the Continue Watching picker covers Home (`StageCover`).
    var covered = false
    /// BUG-156: the last `StageCover.pushed` `syncCover` saw (edge detection) and the strip row the
    /// push left from (captured on the push edge, consumed on the pop edge).
    var wasPushed = false
    var pushOriginRow: String?
    /// BUG-156 (a): the card the push left from, snapshotted with the row (the memory is frozen
    /// under the cover, and the engine's own restoration on the pop can write it before our request
    /// goes out).
    var pushOriginItem: String?
}

/// Before any strip row exists: a copy of `HomeView`'s private `placeholder` (loading, error, the
/// add-on error with its focusable Retry chip — the BUG-47 anchor — and setting up).
struct StageStripPlaceholder: View {
    @ObservedObject var model: HomeViewModel

    var body: some View {
        if model.isLoading {
            HStack(spacing: Theme.Spacing.md) {
                ProgressView()
                Text("Loading catalogs\u{2026}")
                    .font(Theme.Font.body)
                    .foregroundStyle(Theme.Palette.textSecondary)
            }
            .padding(.vertical, Theme.Spacing.xl)
        } else if let message = model.errorMessage {
            Text(message)
                .font(Theme.Font.body)
                .foregroundStyle(Theme.Palette.accent)
                .padding(.vertical, Theme.Spacing.xl)
        } else if let message = model.addonManifestError {
            VStack(alignment: .leading, spacing: Theme.Spacing.md) {
                Text("Couldn't load your add-ons.")
                    .font(Theme.Font.body)
                    .foregroundStyle(Theme.Palette.accent)
                Text(message)
                    .font(Theme.Font.meta)
                    .foregroundStyle(Theme.Palette.textSecondary)
                    .lineLimit(2)
                Button {
                    AddonRepository.shared.refreshAll()
                } label: {
                    Label("Retry", systemImage: "arrow.clockwise")
                        .font(Theme.Font.meta)
                        .padding(.horizontal, Theme.Spacing.md)
                        .padding(.vertical, Theme.Spacing.xs)
                }
                .buttonStyle(.chip)
            }
            .padding(.vertical, Theme.Spacing.xl)
        } else {
            Text("Setting up your catalogs\u{2026}")
                .font(Theme.Font.body)
                .foregroundStyle(Theme.Palette.textSecondary)
                .padding(.vertical, Theme.Spacing.xl)
        }
    }
}
