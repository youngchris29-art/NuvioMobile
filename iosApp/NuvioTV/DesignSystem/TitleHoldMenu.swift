import SwiftUI
import SharedCore

/// Orivio batch, item 3: the long-press ("hold") menu on poster cards.
///
/// - Catalog posters (Home / Search rows, See All, Discover, folder grids, studio and network
///   rails): **Add to Library / Remove from Library** and **Mark as Watched / Mark as Unwatched**
///   via `titleHoldMenu(preview:)`.
/// - Continue Watching cards: the action list in `TitleHoldMenuPolicy.continueWatchingActions`,
///   rendered by `ContinueWatchingRow`.
///
/// - Library grid (Library L1, 2026-10-04): `libraryHoldMenu(preview:extra:)`, the watched action
///   followed by the grid's own list-aware remove. The library toggle is left out there: on a
///   Trakt / Simkl / MDBList list `toggleSaved` flips the provider's watchlist, not that list.
///
/// - Detail episode cards, season posters and season chips (FEAT-83, GitHub #9 item 3): the
///   watched actions in `TitleHoldMenuPolicy.episodeActions` / `seasonActions`, rendered by
///   `EpisodesSection` (mobile's episode and season action sheets).
///
/// Deliberately NOT attached to Detail rails, Person rails, or the Upcoming row.
///
/// Every wording / ordering / state decision lives in `TitleHoldMenuPolicy` as pure functions so
/// `TitleHoldMenuPolicyTests` can pin them; the views below only render what the policy says.
enum TitleHoldMenuPolicy {
    // MARK: - Catalog poster menu

    /// Menu label for the library action. A saved title offers removal, an unsaved one an add.
    static func libraryLabel(isSaved: Bool) -> String {
        isSaved ? String(localized: "Remove from Library") : String(localized: "Add to Library")
    }

    /// SF Symbol for the library action. "Remove" reuses the `trash` glyph the Library tab's own
    /// hold menu already shows for "Remove from Library"; "Add" reuses the Detail action row's
    /// `plus`.
    static func libraryIcon(isSaved: Bool) -> String {
        isSaved ? "trash" : "plus"
    }

    /// Menu label for the watched action. Movies and series share the wording; what differs is the
    /// STATE the caller feeds in, see `effectiveWatched` — a series reads as watched only through
    /// its fully-watched marker (or a title-level mark), never because one episode was seen.
    /// `isSeries` is part of the signature so a future wording split stays a one-line change.
    static func watchedLabel(isWatched: Bool, isSeries: Bool) -> String {
        isWatched ? String(localized: "Mark as Unwatched") : String(localized: "Mark as Watched")
    }

    /// SF Symbol for the watched action: the Detail action row's glyphs (filled once watched).
    static func watchedIcon(isWatched: Bool) -> String {
        isWatched ? "checkmark.circle.fill" : "checkmark.circle"
    }

    /// The watched state the menu label reflects. A movie: its own marker. A series: fully
    /// watched, OR a title-level marker — exactly the "currently watched" test the shared
    /// `WatchingActions.togglePosterWatched` runs before it decides to unmark instead of marking
    /// every released episode, so the label always names what the tap will do.
    static func effectiveWatched(titleMarked: Bool, fullyWatchedSeries: Bool, isSeries: Bool) -> Bool {
        isSeries ? (fullyWatchedSeries || titleMarked) : titleMarked
    }

    /// Series-like type test. Mirrors the shared `isSeriesLikeType()` that
    /// `WatchingActions.togglePosterWatched` branches on, so the menu and the action can never
    /// disagree about which path a title takes.
    static func isSeries(type: String) -> Bool {
        ["series", "show", "tv", "tvshow"].contains(type.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
    }

    // MARK: - Explicit actions (fix round 1)

    /// What the library button does. Decided from the state its LABEL was built from, never from
    /// whatever the repository says at tap time: a button that reads "Add to Library" adds.
    enum LibraryAction: Equatable {
        case save
        case remove
    }

    /// What the watched button does, on the same rule as `LibraryAction`.
    enum WatchedAction: Equatable {
        case mark
        case unmark
    }

    /// The action a library button labelled with `libraryLabel(isSaved:)` performs.
    static func libraryAction(isSaved: Bool) -> LibraryAction {
        isSaved ? .remove : .save
    }

    /// The action a watched button labelled with `watchedLabel(isWatched:isSeries:)` performs.
    static func watchedAction(isWatched: Bool) -> WatchedAction {
        isWatched ? .unmark : .mark
    }

    /// Guard for the repository entry points that only exist as TOGGLES (`toggleSaved`, which also
    /// routes to the active Trakt / Simkl library provider, and `togglePosterWatchedAsync`, which
    /// marks or unmarks a whole series depending on what it finds when it runs). A toggle flips
    /// whatever the live state is, so it may only run while the live state still equals the state
    /// the label was built from; when something else changed the title in between (Detail,
    /// finished playback, a sync pull) the label is stale and the tap does nothing.
    static func labelStillMatchesLiveState(labelState: Bool, liveState: Bool) -> Bool {
        labelState == liveState
    }

    // MARK: - Detail Play button (hold Play → Choose Source…)

    /// Whether the Detail Play button carries its "Choose Source…" menu. Only while Auto-Play Best
    /// Source is on (with it off a plain press already opens the source list, so the menu would
    /// duplicate it) and only while Play itself is enabled (a disabled Play never carries a menu).
    /// The modifier is attached regardless and renders an empty menu when this is false, so the
    /// Play button's view identity never depends on a setting.
    static func holdPlayMenuAvailable(autoPlayFirstStreamOn: Bool, isPlayEnabled: Bool) -> Bool {
        autoPlayFirstStreamOn && isPlayEnabled
    }

    // MARK: - Continue Watching menu

    /// One entry of a Continue Watching card's hold menu.
    enum CWAction: String, CaseIterable, Hashable {
        case playManually
        case goToDetails
        case markEpisodeWatched
        /// A movie (non-episode) entry: "Mark as Watched" (same string as the Detail watched toggle).
        case markWatched
        case startOver
        case remove

        var title: String {
            switch self {
            case .playManually: return String(localized: "Play Manually")
            case .goToDetails: return String(localized: "Go to Details")
            case .markEpisodeWatched: return String(localized: "Mark Episode Watched")
            case .markWatched: return String(localized: "Mark as Watched")
            case .startOver: return String(localized: "Start Over")
            case .remove: return String(localized: "Remove from Continue Watching")
            }
        }

        var systemImage: String {
            switch self {
            case .playManually: return "list.bullet"
            case .goToDetails: return "info.circle"
            case .markEpisodeWatched, .markWatched: return "checkmark.circle"
            case .startOver: return "arrow.counterclockwise"
            case .remove: return "trash"
            }
        }

        var isDestructive: Bool { self == .remove }
    }

    /// The menu's items, in display order. An episode entry gets "Mark Episode Watched", any other
    /// entry (a movie) "Mark as Watched". `canMarkWatched` is the shared `canMarkWatched` verdict
    /// (false for cloud-library items and unaired Up Next cards), which hides the item. An Up Next
    /// card (FEAT-85) has no "Start Over": it already plays from the beginning, so the item would
    /// repeat a plain press.
    static func continueWatchingActions(isEpisode: Bool, isNextUp: Bool = false, canMarkWatched: Bool = true) -> [CWAction] {
        var actions: [CWAction] = [.playManually, .goToDetails]
        if canMarkWatched { actions.append(isEpisode ? .markEpisodeWatched : .markWatched) }
        if !isNextUp { actions.append(.startOver) }
        actions.append(.remove)
        return actions
    }

    /// An entry is an episode when it carries both a season and an episode number — the same
    /// test the card's `S02E05` badge uses.
    static func isEpisode(season: Int?, episode: Int?) -> Bool {
        season != nil && episode != nil
    }

    // MARK: - Detail episode and season menus (FEAT-83)

    /// One entry of a Detail episode card's or season cover's hold menu (FEAT-83, GitHub #9 item
    /// 3). Each case carries the watched state its LABEL was built from, and that state is exactly
    /// the `isCurrentlyWatched` / `areCurrentlyWatched` flag the shared `WatchingActions` toggle is
    /// called with: a button that reads "… Unwatched" unmarks, whatever the live state is by the
    /// time it is pressed (the `watchedAction(isWatched:)` rule).
    ///
    /// The episode lists behind `previousEpisodes` and `season` are the shared RELEASED lists
    /// (`previousReleasedEpisodesBefore`, `releasedEpisodesForSeason`), as mobile uses: an unaired
    /// episode is never marked watched (nor synced to Trakt / Simkl as watched).
    enum DetailTileAction: Hashable {
        /// The held episode itself.
        case episode(isWatched: Bool)
        /// Every released episode before the held one, earlier seasons included.
        case previousEpisodes(areWatched: Bool)
        /// Every released episode of one season; `seasonLabel` is `EpisodesSection.seasonLabel`
        /// ("Season 2", "Specials").
        case season(seasonLabel: String, isWatched: Bool)

        /// The watched state the label was built from, and the flag the shared toggle receives.
        var labelState: Bool {
            switch self {
            case .episode(let isWatched): return isWatched
            case .previousEpisodes(let areWatched): return areWatched
            case .season(_, let isWatched): return isWatched
            }
        }

        /// What the button does: `watchedAction(isWatched:)` of its own label state.
        var watchedAction: WatchedAction {
            TitleHoldMenuPolicy.watchedAction(isWatched: labelState)
        }

        var title: String {
            switch self {
            case .episode(let isWatched):
                // "Mark Episode Watched" is the Continue Watching key, so its translations carry over.
                return isWatched ? String(localized: "Mark Episode Unwatched") : String(localized: "Mark Episode Watched")
            case .previousEpisodes(let areWatched):
                return areWatched ? String(localized: "Mark Previous Episodes Unwatched")
                    : String(localized: "Mark Previous Episodes Watched")
            case .season(let seasonLabel, let isWatched):
                return isWatched ? String(localized: "Mark \(seasonLabel) Unwatched")
                    : String(localized: "Mark \(seasonLabel) Watched")
            }
        }

        var systemImage: String {
            switch self {
            case .episode(let isWatched), .season(_, let isWatched):
                return TitleHoldMenuPolicy.watchedIcon(isWatched: isWatched)
            case .previousEpisodes:
                return "checklist"
            }
        }
    }

    /// An episode card's menu, in display order: the episode itself, then the previous episodes.
    /// Mobile's rule for the second item: it is left out when nothing released comes before this
    /// episode (the first episode), and it offers "Unwatched" once every previous one is watched.
    static func episodeActions(isEpisodeWatched: Bool, previousCount: Int,
                               arePreviousWatched: Bool) -> [DetailTileAction] {
        var actions: [DetailTileAction] = [.episode(isWatched: isEpisodeWatched)]
        if previousCount > 0 { actions.append(.previousEpisodes(areWatched: arePreviousWatched)) }
        return actions
    }

    /// A season poster's or season chip's menu. Empty for a season with no released episode yet:
    /// the shared toggle returns early on an empty list, so the item would do nothing.
    static func seasonActions(seasonLabel: String, releasedCount: Int,
                              isSeasonWatched: Bool) -> [DetailTileAction] {
        guard releasedCount > 0 else { return [] }
        return [.season(seasonLabel: seasonLabel, isWatched: isSeasonWatched)]
    }

    /// The "season:episode" key `DetailViewModel.watchedEpisodeKeys` uses, in the shared
    /// `watchedKey` form: a missing number is -1, so an entry with only one number ("-1:5", "2:-1")
    /// reads as watched once the shared toggle has marked it (it stores the same nil there; review
    /// r1 P3-8). Nil for an entry with neither number: the shared key for that is the title's own
    /// mark, never an episode, and no episode list (`groupedEpisodes`, the shared released lists)
    /// keeps such an entry.
    nonisolated static func episodeKey(season: Int?, episode: Int?) -> String? {
        guard season != nil || episode != nil else { return nil }
        return "\(season ?? -1):\(episode ?? -1)"
    }

    /// Mobile's `areEpisodesWatchedForActions`: a non-empty list whose every entry is watched.
    /// `watchedKeys` already counts effectively-completed progress as watched, as mobile does.
    nonisolated static func areAllWatched(keys: [String?], watchedKeys: Set<String>) -> Bool {
        !keys.isEmpty && keys.allSatisfy { key in key.map(watchedKeys.contains) ?? false }
    }

    /// A season reads as watched when it has released episodes and every one of them is watched;
    /// an unaired episode never holds the label at "Watched".
    nonisolated static func seasonIsWatched(releasedKeys: [String?], watchedKeys: Set<String>) -> Bool {
        areAllWatched(keys: releasedKeys, watchedKeys: watchedKeys)
    }
}

extension View {
    /// Attaches the catalog poster hold menu (Library + Watched). Place it AFTER
    /// `.posterButtonShape()`, the same order the Library tab's menu uses.
    func titleHoldMenu(preview: MetaPreview) -> some View {
        modifier(TitleHoldMenuModifier(preview: preview))
    }

    /// Library L1: the Library grid's hold menu. The watched action first, then `extra` (the
    /// grid's remove, which knows which list is open). Place it AFTER `.posterButtonShape()`.
    func libraryHoldMenu<Extra: View>(
        preview: MetaPreview,
        @ViewBuilder extra: @escaping () -> Extra
    ) -> some View {
        modifier(LibraryHoldMenuModifier(preview: preview, extra: extra))
    }
}

/// `TitleHoldMenuModifier` without the library toggle, plus the caller's items. Same revision
/// bump, so the next hold re-reads the watched state after an action.
private struct LibraryHoldMenuModifier<Extra: View>: ViewModifier {
    let preview: MetaPreview
    let extra: () -> Extra
    @State private var revision = 0

    func body(content: Content) -> some View {
        content.contextMenu {
            TitleHoldMenuItems(preview: preview, revision: revision, includesLibraryAction: false) {
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: 400_000_000)
                    revision &+= 1
                }
            }
            extra()
        }
    }
}

private struct TitleHoldMenuModifier: ViewModifier {
    let preview: MetaPreview
    /// Bumped shortly after every menu action. The card never observes the library / watched
    /// stores (a store write would re-render every card and flicker an open menu), so this is what
    /// makes the NEXT hold re-read the state: the menu items take it as an input, so a bump
    /// re-resolves them even if the menu content was built ahead of presentation. It is bumped
    /// from a short `Task` AFTER the action, not before: the series toggle finishes on a
    /// background dispatcher, so an immediate bump would re-read the state it is about to change.
    ///
    /// There is deliberately no `.onAppear` bump. That would be one `@State` write per card mount
    /// on every Home row (a re-render per card at scroll-in), and the buttons no longer depend on
    /// freshness for correctness: each performs the action its own label names and declines to run
    /// when the live state has moved on (`labelStillMatchesLiveState`).
    @State private var revision = 0

    func body(content: Content) -> some View {
        content.contextMenu {
            TitleHoldMenuItems(preview: preview, revision: revision) {
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: 400_000_000)
                    revision &+= 1
                }
            }
        }
    }
}

/// The two menu buttons. Repository state is read in THIS body, i.e. when the menu content is
/// built, not by the card.
private struct TitleHoldMenuItems: View {
    let preview: MetaPreview
    /// Only here so a bump from `TitleHoldMenuModifier` changes this view's inputs.
    let revision: Int
    /// False on the Library grid, which brings its own list-aware remove (Library L1).
    var includesLibraryAction = true
    let didAct: () -> Void

    var body: some View {
        let isSeries = TitleHoldMenuPolicy.isSeries(type: preview.type)
        // Captured once per build: the labels below and the actions the buttons perform both come
        // from these two values, so they cannot disagree.
        // Not read on the Library grid, which shows no library toggle: the read runs the library's
        // `ensureLoaded`, which kicks a provider refresh on every hold.
        let isSaved = includesLibraryAction ? Self.liveSaved(preview) : false
        // O1b review round 2 (2b5-1): the watched label and the ref its action writes for come from one
        // frame, read once here; the press never reads a later frame's ref.
        let frame = ProfileFrameModel.shared.frame
        let watched = frame.action(Self.liveWatched(preview, isSeries: isSeries, in: frame))
        // BUG-125 probe: tvOS evaluates this body when it is about to PRESENT the menu, so this line
        // proves the hold was recognised as a long press; its absence on a hold means the press
        // never became one (Orivio's split). Log-only, keys nothing but the title id.
        let _ = NSLog("[HoldMenu] menu built id=%@", preview.id)

        if includesLibraryAction {
            Button {
                performLibraryAction(labelIsSaved: isSaved)
                didAct()
            } label: {
                Label(TitleHoldMenuPolicy.libraryLabel(isSaved: isSaved),
                      systemImage: TitleHoldMenuPolicy.libraryIcon(isSaved: isSaved))
            }
        }

        Button {
            performWatchedAction(watched, isSeries: isSeries)
            didAct()
        } label: {
            Label(TitleHoldMenuPolicy.watchedLabel(isWatched: watched.label, isSeries: isSeries),
                  systemImage: TitleHoldMenuPolicy.watchedIcon(isWatched: watched.label))
        }
    }

    // MARK: - Live state

    private static func liveSaved(_ preview: MetaPreview) -> Bool {
        // Not `isSaved`: a title only in a custom list would read as saved, and the press adds it.
        LibraryRepository.shared.isInDefaultList(
            id: preview.id, type: preview.type, item: preview.toLibraryItem(savedAtEpochMs: 0))
    }

    private static func liveWatched(_ preview: MetaPreview, isSeries: Bool, in frame: CurrentProfileFrame?) -> Bool {
        TitleHoldMenuPolicy.effectiveWatched(
            titleMarked: frame?.isWatched(id: preview.id, type: preview.type, season: nil, episode: nil) ?? false,
            fullyWatchedSeries: isSeries
                ? frame?.isFullyWatchedSeries(id: preview.id, type: preview.type) ?? false
                : false,
            isSeries: isSeries
        )
    }

    // MARK: - Actions

    /// "Add to Library" / "Remove from Library". `LibraryRepository.save(item:)` and `remove(id:)`
    /// only touch the LOCAL library; `toggleSaved(item:)` is the one entry that also routes to the
    /// active Trakt / Simkl library provider (and `isInDefaultList` reads the list it flips), so
    /// it stays the call here. It flips the live state, hence the guard: it runs only while the
    /// live state still equals what the label said, which makes it exactly `libraryAction(isSaved:)`.
    private func performLibraryAction(labelIsSaved: Bool) {
        let liveIsSaved = Self.liveSaved(preview)
        guard TitleHoldMenuPolicy.labelStillMatchesLiveState(labelState: labelIsSaved, liveState: liveIsSaved) else {
            print("[HoldMenu] library action skipped for \(preview.type):\(preview.id): label offered \(TitleHoldMenuPolicy.libraryAction(isSaved: labelIsSaved)), saved is now \(liveIsSaved)")
            return
        }
        // The repo stamps `savedAtEpochMs` itself, so 0 (same as Detail's toggleLibrary).
        LibraryRepository.shared.toggleSaved(item: preview.toLibraryItem(savedAtEpochMs: 0))
    }

    /// "Mark as Watched" / "Mark as Unwatched".
    private func performWatchedAction(_ watched: FrameAction<Bool>, isSeries: Bool) {
        let labelIsWatched = watched.label
        if isSeries {
            // Mark-all / unmark-all across the released episodes. The shared side only has the
            // toggle (it fetches the series' meta first, so it is fire-and-forget), and it decides
            // mark vs unmark from the live state when it starts: guard it like the library toggle.
            let liveIsWatched = Self.liveWatched(preview, isSeries: true, in: ProfileFrameModel.shared.frame)
            guard TitleHoldMenuPolicy.labelStillMatchesLiveState(labelState: labelIsWatched, liveState: liveIsWatched) else {
                print("[HoldMenu] watched action skipped for \(preview.type):\(preview.id): label offered \(TitleHoldMenuPolicy.watchedAction(isWatched: labelIsWatched)), watched is now \(liveIsWatched)")
                return
            }
            // E1: the label's state goes with it; the shared side drops the toggle if the state changed before it acts.
            WatchingActions.shared.togglePosterWatchedAsync(preview: preview, ref: watched.ref, expectWatched: labelIsWatched)
            return
        }
        // Movies have explicit entry points, so no live read is needed. The repo stamps
        // `markedAtEpochMs` itself, so 0 (same as Detail's toggleWatched).
        let item = preview.toWatchedItem(markedAtEpochMs: 0)
        switch TitleHoldMenuPolicy.watchedAction(isWatched: labelIsWatched) {
        case .mark: WatchedRepository.shared.markWatched(item: item, ref: watched.ref)
        case .unmark: WatchedRepository.shared.unmarkWatched(item: item, ref: watched.ref)
        }
    }
}
