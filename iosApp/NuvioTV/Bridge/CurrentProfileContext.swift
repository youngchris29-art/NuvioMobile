import Combine
import Foundation
import SharedCore

/// Ownership spec 2.15 (I2): the one place a progress-showing screen takes both its profile header
/// and its progress rows from. A frame is ONE value of `ProfileRepository.shared.state` paired with
/// ONE value of `WatchStateOwner.shared.view`; the rows (progress, and since O1b D8 watched) are the
/// view's rows only when the view belongs to the profile that state value displays, and empty otherwise. Screens never read
/// `WatchProgressRepository.shared.uiState` / `progressForVideo` themselves
/// (`WatchProgressReadLintTests` fails the build on one outside the allowlist).
struct CurrentProfileFrame {
    let state: ProfileState
    let view: WatchView
    /// `WatchStateOwner.displayedActive(state:)` of `state`: the row the header renders.
    let displayed: DisplayedProfile?

    /// The default displayed-row decision: the owner's own, from the same state value.
    static let ownerDisplayed: (ProfileState) -> DisplayedProfile? = { WatchStateOwner.shared.displayedActive(state: $0) }

    init(state: ProfileState, view: WatchView,
         displayedOf: (ProfileState) -> DisplayedProfile? = CurrentProfileFrame.ownerDisplayed) {
        self.state = state
        self.view = view
        self.displayed = displayedOf(state)
    }

    /// Who this frame belongs to: the displayed row's slot and profile id. A replaced profile changes
    /// it; a playback save re-emitting the same profile does not.
    var identity: String? { displayed.map { "\($0.profile.profileIndex):\($0.profile.id)" } }

    /// Round 4 #1/#4: whether a value derived for profile [ref] (Library's Resume Watching,
    /// Upcoming) may show beside this frame: the frame shows its own rows and names that profile.
    func shows(builtFor ref: ProfileRef?) -> Bool {
        view.shows(displayed: displayed) && (view.baseMode || view.ref == ref)
    }

    /// The profile the header renders its name and avatar from.
    var headerProfile: NuvioProfile? { state.activeProfile }

    /// The progress rows this frame may show: empty unless the rows belong to the displayed profile.
    var progress: WatchProgressUiState { view.progressRows(displayed: displayed) }
    var entries: [WatchProgressEntry] { progress.entries }

    /// `WatchProgressRepository.progressForVideo` over this frame's rows.
    func progressForVideo(videoId: String, parentMetaId: String?, seasonNumber: KotlinInt?,
                          episodeNumber: KotlinInt?) -> WatchProgressEntry? {
        view.progressForVideo(displayed: displayed, videoId: videoId, parentMetaId: parentMetaId,
                              seasonNumber: seasonNumber, episodeNumber: episodeNumber)
    }

    /// `WatchProgressRepository.continueWatchingRow` over this frame's rows.
    func continueWatchingRow(limit: Int32) -> [WatchProgressEntry] {
        view.continueWatchingRow(displayed: displayed, limit: limit)
    }

    /// O1b D8: the watched rows this frame may show, beside `progress` and from the same view: empty
    /// unless the rows belong to the displayed profile, so no tick or "Watched" label sits under
    /// another profile's header.
    var watched: WatchedUiState { view.watchedRows(displayed: displayed) }

    /// `WatchedRepository.isWatched` over this frame's watched rows (false when they are not the
    /// displayed profile's).
    func isWatched(id: String, type: String, season: KotlinInt?, episode: KotlinInt?) -> Bool {
        view.isWatched(displayed: displayed, id: id, type: type, season: season, episode: episode)
    }

    /// Whether an episode reads watched under any of its title's ids, over this frame's rows (`WatchView.isEpisodeWatched`).
    func isEpisodeWatched(type: String, ids: EpisodeWatchIds, season: KotlinInt?, episode: KotlinInt?, videoId: String?) -> Bool {
        view.isEpisodeWatched(displayed: displayed, type: type, ids: ids, season: season, episode: episode, videoId: videoId)
    }

    /// An episode's newest progress row under any of its title's ids, over this frame's rows (`WatchView.episodeProgress`).
    func episodeProgress(ids: EpisodeWatchIds, season: KotlinInt?, episode: KotlinInt?, videoId: String?) -> WatchProgressEntry? {
        view.episodeProgress(displayed: displayed, ids: ids, season: season, episode: episode, videoId: videoId)
    }

    /// `WatchedRepository.isFullyWatchedSeries` over this frame's watched rows (false when they are
    /// not the displayed profile's).
    func isFullyWatchedSeries(id: String, type: String) -> Bool {
        view.isFullyWatchedSeries(displayed: displayed, id: id, type: type)
    }

    /// The profile the view's rows belong to (`WatchView.ref`), for an action to name the profile it
    /// writes for. It is the view's, not the header's: nil when nothing is loaded or in base mode, and
    /// it may name another profile while the list runs ahead of the owner, so an action pairs it with
    /// `shows(builtFor:)` before acting.
    var ref: ProfileRef? { view.ref }

    /// O1b D5: the ref an action passes, nil unless the view's rows are this frame's own profile's (no
    /// ref, or one the list ran ahead of). Passed as is: a nil is refused and logged in Kotlin, in one place.
    var actionRef: ProfileRef? { shows(builtFor: view.ref) ? view.ref : nil }

    /// O1b review round 2 (2b5-1, 2b-3): [label] paired with this frame's `actionRef`, so the state a
    /// button shows and the profile its action writes for come from this one frame, never from a
    /// later one read when the button is pressed.
    func action<Label: Equatable>(_ label: Label) -> FrameAction<Label> { FrameAction(label: label, ref: actionRef) }
}

/// O1b review round 2 (2b5-1, 2b-3): what an action button showed and the ref its action passes, taken
/// together from ONE frame when the label was built. Built only by `CurrentProfileFrame.action(_:)` (or
/// with no ref, by `noFrame(_:)`), so a ref read later, from a frame that replaced the label's, cannot be
/// paired with the label. Kotlin refuses an action whose ref is no longer the loaded profile's
/// (WatchedActionsCaptureTest), so a press after a switch changes neither profile.
struct FrameAction<Label: Equatable>: Equatable {
    let label: Label
    let ref: ProfileRef?

    fileprivate init(label: Label, ref: ProfileRef?) {
        self.label = label
        self.ref = ref
    }

    /// No frame yet: the label stands alone and the action passes no ref, which Kotlin refuses and logs.
    static func noFrame(_ label: Label) -> FrameAction<Label> { FrameAction(label: label, ref: nil) }
}

extension Optional where Wrapped == CurrentProfileFrame {
    /// `action(_:)` of the frame, or `noFrame(_:)` before the first frame.
    func action<Label: Equatable>(_ label: Label) -> FrameAction<Label> {
        map { $0.action(label) } ?? .noFrame(label)
    }
}

/// The pairing decision as a pure value: remembers the last state and view it was given and yields a
/// frame once it has both. A test feeds the two emissions in either order.
struct CurrentProfilePairing {
    private(set) var state: ProfileState?
    private(set) var view: WatchView?
    var displayedOf: (ProfileState) -> DisplayedProfile? = CurrentProfileFrame.ownerDisplayed

    var frame: CurrentProfileFrame? {
        guard let state, let view else { return nil }
        return CurrentProfileFrame(state: state, view: view, displayedOf: displayedOf)
    }

    mutating func receive(state: ProfileState) -> CurrentProfileFrame? {
        self.state = state
        return frame
    }

    mutating func receive(view: WatchView) -> CurrentProfileFrame? {
        self.view = view
        return frame
    }
}

/// Ownership spec 2.15 (I2), review finding 4: the ONE source of `CurrentProfileFrame` for the whole
/// shell. It holds the pairing and the only two Kotlin watchers; the rail's profile header
/// (`header`) and every screen model's rows (`CurrentProfileContext` subscriptions, the static
/// readers) come from the same `frame` value, assigned and pushed to every subscriber in the same
/// main-thread turn, so no render pairs the rail from frame N with rows from frame N-1 or from the
/// live flows. `static let shared`, like `IdentityModel.shared`: the frame is app-wide state, not
/// per-screen, and screen models are created outside the view tree (`home` in `ContentView`).
///
/// Only `header` is `@Published`: the app root observes this model, and the frame itself changes on
/// every playback save (the owner's view re-emits), which must not re-evaluate the app root.
@MainActor
final class ProfileFrameModel: ObservableObject {
    static let shared = ProfileFrameModel()

    /// The profile the rail renders; nil until the first frame. Written only when it changes.
    @Published private(set) var header: NuvioProfile?
    private(set) var frame: CurrentProfileFrame?

    private var pairing = CurrentProfilePairing()
    nonisolated(unsafe) private var stateWatcher: FlowWatcher?
    nonisolated(unsafe) private var viewWatcher: FlowWatcher?
    /// Guarded by `lock`: `unsubscribe` runs from screen models' nonisolated `deinit`.
    nonisolated(unsafe) private var subscribers: [UUID: (generation: Int, onChange: (CurrentProfileFrame) -> Void)] = [:]
    private nonisolated let lock = NSLock()
    private var started = false
    private let watchesKotlin: Bool

    /// `watchesKotlin: false` is for tests, which feed `receive(state:)` / `receive(view:)` themselves.
    init(watchesKotlin: Bool = true, displayedOf: @escaping (ProfileState) -> DisplayedProfile? = CurrentProfileFrame.ownerDisplayed) {
        self.watchesKotlin = watchesKotlin
        pairing.displayedOf = displayedOf
    }

    /// Idempotent. Seeds both halves from the flows' current values, then watches both. O1s S5:
    /// a delivery ignores the emitted value and re-reads both flows, so deliveries arriving out of
    /// order can never put an older value in the frame.
    func ensureStarted() {
        guard !started, watchesKotlin else { return }
        started = true
        resync()
        stateWatcher = FlowWatcherKt.watch(ProfileRepository.shared.state) { [weak self] _ in self?.resync() }
        viewWatcher = FlowWatcherKt.watch(WatchStateOwner.shared.view) { [weak self] _ in self?.resync() }
    }

    /// Both halves from the flows' current values, then one publish (entry admission calls it first).
    func resync() {
        guard watchesKotlin else { return }
        if let state = ProfileRepository.shared.state.value_ as? ProfileState { _ = pairing.receive(state: state) }
        if let view = WatchStateOwner.shared.view.value_ as? WatchView { _ = pairing.receive(view: view) }
        publish(pairing.frame)
    }

    #if DEBUG
    /// `-debug.identityReplaceActiveRowAfterSec`: after the delay, feeds the pairing the same list with the
    /// active slot's row under a new id (same token), so the S4 preflight ends the session with `replaced`.
    /// A guest session tracks no row id (guest rows have none), so for a guest the row is dropped instead
    /// (`noDisplayed`): the only list change a guest session can see.
    func debugReplaceActiveRow(afterSec: Double) {
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: UInt64(afterSec * 1_000_000_000))
            guard let state = frame?.state, let a = state.activeProfile else { return }
            let row = a.doCopy(id: a.id + "-replaced", userId: a.userId, profileIndex: a.profileIndex, name: a.name + " X", avatarColorHex: a.avatarColorHex, avatarId: a.avatarId, avatarUrl: a.avatarUrl, usesPrimaryAddons: a.usesPrimaryAddons, usesPrimaryPlugins: a.usesPrimaryPlugins, pinEnabled: a.pinEnabled, pinLockedUntil: a.pinLockedUntil, createdAt: a.createdAt, updatedAt: a.updatedAt)
            let signedIn = state.listToken?.account is AccountKeyAccount
            receive(state: state.doCopy(profiles: state.profiles.compactMap { $0.profileIndex == a.profileIndex ? (signedIn ? row : nil) : $0 }, activeProfile: signedIn ? row : a, isLoaded: state.isLoaded, hasEverSelectedProfile: state.hasEverSelectedProfile, rememberLastProfileEnabled: state.rememberLastProfileEnabled, listToken: state.listToken, activeRowRevision: state.activeRowRevision))
        }
    }
    #endif

    /// O1s S4: installed by `ContentView`; may end the session before a frame is assigned.
    var preflight: ((CurrentProfileFrame) -> Void)?

    func receive(state: ProfileState) { publish(pairing.receive(state: state)) }
    func receive(view: WatchView) { publish(pairing.receive(view: view)) }

    /// Registers `onChange`; it is called at once with the current frame when there is one, then
    /// synchronously on every later frame, after `frame` and `header` already hold that frame.
    func subscribe(_ onChange: @escaping (CurrentProfileFrame) -> Void) -> UUID {
        ensureStarted()
        let id = UUID()
        lock.lock(); subscribers[id] = (ProfileSession.currentGeneration, onChange); lock.unlock()
        if let frame { onChange(frame) }
        return id
    }

    nonisolated func unsubscribe(_ id: UUID) { lock.lock(); subscribers[id] = nil; lock.unlock() }

    /// O1s S4: the preflight runs first (it may end the session); delivery then skips a subscription
    /// that was removed meanwhile or that belongs to a session no longer current.
    private func publish(_ next: CurrentProfileFrame?) {
        guard let next else { return }
        preflight?(next)
        frame = next
        if header != next.headerProfile { header = next.headerProfile }
        lock.lock(); let ids = Array(subscribers.keys); lock.unlock()
        for id in ids {
            lock.lock(); let subscription = subscribers[id]; lock.unlock()
            guard let subscription, subscription.generation == 0 || ProfileSession.isCurrent(subscription.generation) else { continue }
            subscription.onChange(next)
        }
    }

    deinit {
        stateWatcher?.cancel()
        viewWatcher?.cancel()
    }
}

/// One screen model's subscription to the shared frame (no watchers of its own). Synchronous
/// one-off reads (a view body, a button handler) use the statics, which read the shared frame, never
/// the flows, so a body cannot pair a rail rendered from one frame with rows from a newer one.
@MainActor
final class CurrentProfileContext {
    nonisolated(unsafe) private var token: UUID?
    private let source: ProfileFrameModel
    private let onChange: (CurrentProfileFrame) -> Void

    /// `source` is the shared model except in tests, which hand in one they feed themselves.
    init(source: ProfileFrameModel = .shared, onChange: @escaping (CurrentProfileFrame) -> Void) {
        self.source = source
        self.onChange = onChange
    }

    var frame: CurrentProfileFrame? { source.frame }

    /// The shared frame the rail renders from (nil only before the Kotlin singletons publish).
    static func current() -> CurrentProfileFrame? {
        ProfileFrameModel.shared.ensureStarted()
        return ProfileFrameModel.shared.frame
    }

    /// The saved entry for one video under the profile now displayed; nil when the rows are not that
    /// profile's. Replaces `WatchProgressRepository.shared.progressForVideo` in screens.
    static func progressForVideo(videoId: String, parentMetaId: String?, seasonNumber: KotlinInt?,
                                 episodeNumber: KotlinInt?) -> WatchProgressEntry? {
        current()?.progressForVideo(videoId: videoId, parentMetaId: parentMetaId,
                                    seasonNumber: seasonNumber, episodeNumber: episodeNumber)
    }

    /// The saved entry for one episode under any of its title's ids; nil as in `progressForVideo`.
    static func episodeProgress(ids: EpisodeWatchIds, season: KotlinInt?, episode: KotlinInt?, videoId: String?) -> WatchProgressEntry? {
        current()?.episodeProgress(ids: ids, season: season, episode: episode, videoId: videoId)
    }

    func start() {
        stop()
        token = source.subscribe(onChange)
    }

    nonisolated func stop() {
        if let token { source.unsubscribe(token) }
        token = nil
    }
}
