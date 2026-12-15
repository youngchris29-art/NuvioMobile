import Foundation
import SharedCore

/// Ownership spec 2.15 (I2): the one place a progress-showing screen takes both its profile header
/// and its progress rows from. A frame is ONE value of `ProfileRepository.shared.state` paired with
/// ONE value of `WatchStateOwner.shared.view`; the rows are the view's rows only when the view
/// belongs to the profile that state value displays, and empty otherwise. Screens never read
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

/// Watches the profile state and the owner's view and hands `onChange` a recomputed frame on either.
/// One per screen model; synchronous one-off reads (a view body, a button handler) use `current()`.
@MainActor
final class CurrentProfileContext {
    private(set) var frame: CurrentProfileFrame?
    private var pairing = CurrentProfilePairing()
    nonisolated(unsafe) private var stateWatcher: FlowWatcher?
    nonisolated(unsafe) private var viewWatcher: FlowWatcher?
    private let onChange: (CurrentProfileFrame) -> Void

    init(onChange: @escaping (CurrentProfileFrame) -> Void) {
        self.onChange = onChange
    }

    /// One frame from the flows' current values (nil only before the Kotlin singletons publish).
    nonisolated static func current() -> CurrentProfileFrame? {
        guard let state = ProfileRepository.shared.state.value_ as? ProfileState,
              let view = WatchStateOwner.shared.view.value_ as? WatchView else { return nil }
        return CurrentProfileFrame(state: state, view: view)
    }

    /// The saved entry for one video under the profile now displayed; nil when the rows are not that
    /// profile's. Replaces `WatchProgressRepository.shared.progressForVideo` in screens.
    nonisolated static func progressForVideo(videoId: String, parentMetaId: String?, seasonNumber: KotlinInt?,
                                 episodeNumber: KotlinInt?) -> WatchProgressEntry? {
        current()?.progressForVideo(videoId: videoId, parentMetaId: parentMetaId,
                                    seasonNumber: seasonNumber, episodeNumber: episodeNumber)
    }

    func start() {
        stop()
        // Seed both halves from the current values so the first emission of either flow already
        // pairs with the other half instead of waiting for it.
        if let state = ProfileRepository.shared.state.value_ as? ProfileState { _ = pairing.receive(state: state) }
        if let view = WatchStateOwner.shared.view.value_ as? WatchView { _ = pairing.receive(view: view) }
        stateWatcher = FlowWatcherKt.watch(ProfileRepository.shared.state) { [weak self] emitted in
            guard let self, let state = emitted as? ProfileState else { return }
            self.publish(self.pairing.receive(state: state))
        }
        viewWatcher = FlowWatcherKt.watch(WatchStateOwner.shared.view) { [weak self] emitted in
            guard let self, let view = emitted as? WatchView else { return }
            self.publish(self.pairing.receive(view: view))
        }
    }

    nonisolated func stop() {
        stateWatcher?.cancel()
        viewWatcher?.cancel()
        stateWatcher = nil
        viewWatcher = nil
    }

    private func publish(_ next: CurrentProfileFrame?) {
        guard let next else { return }
        frame = next
        onChange(next)
    }

    deinit {
        stateWatcher?.cancel()
        viewWatcher?.cancel()
    }
}
