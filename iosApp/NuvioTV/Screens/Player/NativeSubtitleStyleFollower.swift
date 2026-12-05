import AVFoundation
import SharedCore

/// Spec S5 3.2 (S5-H): the Apple player's one subtitle style snapshot and its live apply, owned by
/// `NativePlaybackCoordinator` and split out as the coordinator's test seam
/// (`NativeSubtitleStyleFollowerTests`).
///
/// - `snapshot` is what item decoration reads (`decorate(_:)`), so a retry or rebuild item gets the latest
///   value; `adoptLatest()` is the only writer.
/// - `adoptLatest()` reads the repository's published style WHEN IT RUNS (never a value carried by a
///   callback), returns if it maps to the snapshot, else stores it and applies it to the current item.
///   Callbacks in any order therefore converge on the latest value.
/// - A style watcher's callback captures `generation` when the watcher starts and calls
///   `deliver(generation:)`; it runs `adoptLatest()` only while not stopped and only for the current
///   generation. `stop()` (the end of the session) makes every queued callback a no-op.
@MainActor
final class NativeSubtitleStyleFollower {
    /// The snapshot item decoration reads. The default until the first `adoptLatest()`.
    private(set) var snapshot = NativeSubtitleStyle.Input.default
    /// Bumped by `stop()`; a watcher's callbacks carry the value they started with.
    private(set) var generation = 0
    private(set) var isStopped = false

    /// The repository's current published style, or nil before settings load.
    private let read: () -> SubtitleStyleState?
    /// Sets the new snapshot's rules on the current item (no item: does nothing).
    private let applyToCurrentItem: (NativeSubtitleStyle.Input) -> Void

    init(read: @escaping () -> SubtitleStyleState?,
         applyToCurrentItem: @escaping (NativeSubtitleStyle.Input) -> Void) {
        self.read = read
        self.applyToCurrentItem = applyToCurrentItem
    }

    /// Reads the latest style now; when it differs from the snapshot, stores it and applies it to the
    /// current item. Returns whether the snapshot changed. After `stop()` it does nothing.
    @discardableResult
    func adoptLatest() -> Bool {
        guard !isStopped, let style = read() else { return false }
        let input = NativeSubtitleStyle.input(from: style)
        guard input != snapshot else { return false }
        snapshot = input
        applyToCurrentItem(input)
        return true
    }

    /// A style watcher's callback, already on the main actor: runs `adoptLatest()` only when the
    /// callback belongs to the current generation and the session is not stopped.
    @discardableResult
    func deliver(generation callbackGeneration: Int) -> Bool {
        guard !isStopped, callbackGeneration == generation else { return false }
        return adoptLatest()
    }

    /// Item decoration's style step (`NativePlaybackCoordinator.decorate`, for the first item, a retry
    /// and a B17 rebuild): the item gets the CURRENT snapshot's rules.
    func decorate(_ item: AVPlayerItem) {
        Self.setRules(snapshot, on: item)
    }

    /// The one place an item's `textStyleRules` are set from a style, shared by decoration and the
    /// live apply.
    static func setRules(_ input: NativeSubtitleStyle.Input, on item: AVPlayerItem) {
        item.textStyleRules = NativeSubtitleStyle.rules(input)
    }

    /// The end of the session: queued callbacks become no-ops.
    func stop() {
        isStopped = true
        generation &+= 1
    }
}
