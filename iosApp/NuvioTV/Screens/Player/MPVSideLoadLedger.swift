import Foundation

/// The current-playback marker of the mpv subtitle side-loads (spec
/// `docs/research/mpv-sidecar-headers-2026-12-14/spec.md`, design r3): a generation that a live
/// reconnect advances and a closed flag that leaving the player sets. Both change on main, at once.
/// Work issued for a generation is allowed only while that generation is current and the player is
/// open. Pure.
nonisolated struct MPVPlaybackMarkerState: Equatable, Sendable {
    private(set) var generation = 0
    private(set) var closed = false

    func allows(_ issued: Int) -> Bool { !closed && issued == generation }

    /// A live reconnect: work of the old generation is refused from now on. Returns the new one.
    @discardableResult
    mutating func advance() -> Int {
        if !closed { generation += 1 }
        return generation
    }

    /// The player is leaving: every generation is refused from now on (terminal).
    mutating func close() { closed = true }
}

/// The marker shared by the three queues that act on side-loads (main decides, `eventQueue` issues
/// `sub-add` and `sid`, the downloader's queue writes files). `perform` runs its body under the same
/// lock `advance` and `close` take, so a check and the act it guards are one step: no `sub-add` or
/// file write can slip in after a reconnect or a leave has been decided on main (design r3 P2 #1,
/// #2). Bodies are short and never wait on mpv: an async command submission, a rename.
///
/// A `sid` write is a synchronous mpv call, which can take seconds while mpv is busy, so it is NOT
/// made under the lock (code r4 P2 #1) and NOT made asynchronous (async calls may be reordered,
/// code r5 P2 #1). It checks `allows` on `eventQueue` and then writes synchronously there. That is
/// the same guarantee for what matters: everything a reconnect or a leave does to mpv (the reconnect's
/// `loadfile`, `mpv_terminate_destroy`) also runs on the serial `eventQueue`, so a write that passed
/// the check finishes before it, and a write that runs after `advance`/`close` is refused.
nonisolated final class MPVPlaybackMarker: @unchecked Sendable {
    private let lock = NSLock()
    private var state = MPVPlaybackMarkerState()

    var current: MPVPlaybackMarkerState { lock.withLock { state } }
    var generation: Int { current.generation }

    func allows(_ issued: Int) -> Bool { lock.withLock { state.allows(issued) } }

    @discardableResult
    func advance() -> Int { lock.withLock { state.advance() } }

    func close() { lock.withLock { state.close() } }

    /// Runs `body` only if `issued` is still allowed, atomically with the check. Returns whether it ran.
    @discardableResult
    func perform(ifCurrent issued: Int, _ body: () -> Void) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard state.allows(issued) else { return false }
        body()
        return true
    }
}

/// Main-thread bookkeeping of the side-loads (spec §4): which sources this playback already handed to
/// mpv, the hand-offs still on their way to the queue, and which local copy stands for which add-on
/// URL. Scoped to the marker's generation: a reconnect starts over, a leave closes it. Pure.
nonisolated struct MPVSideLoadLedger: Equatable {
    private(set) var marker = MPVPlaybackMarkerState()
    private(set) var handoffsInFlight = 0
    private(set) var added: Set<String> = []
    private(set) var originalBySource: [String: String] = [:]

    var generation: Int { marker.generation }

    /// Effects of work stamped `issued` (a settlement, a hand-off, a walk) apply only for the current
    /// generation of an open player.
    func accepts(_ issued: Int) -> Bool { marker.allows(issued) }

    /// First sight of `source` in this generation (dedupe; first wins). False after a leave.
    mutating func admit(_ source: String) -> Bool {
        guard !marker.closed else { return false }
        return added.insert(source).inserted
    }

    /// A batch leaves main for the queue: counted until it arrives. Returns its generation stamp.
    mutating func handOff() -> Int {
        if !marker.closed { handoffsInFlight += 1 }
        return marker.generation
    }

    /// The batch stamped `issued` reached the queue. True when it was the last one of the current
    /// generation (walk now). A batch of an older generation never touches the new count.
    mutating func handoffArrived(_ issued: Int) -> Bool {
        guard accepts(issued) else { return false }
        handoffsInFlight = max(0, handoffsInFlight - 1)
        return handoffsInFlight == 0
    }

    /// `local` (a downloaded copy) stands for the add-on URL `original`, from before mpv can load it.
    mutating func map(local: String, original: String) {
        guard !marker.closed else { return }
        originalBySource[local] = original
    }

    func original(for source: String) -> String { originalBySource[source] ?? source }

    /// Mirror of `MPVPlaybackMarker.advance()`: called with the generation it returned.
    mutating func beginReconnect(generation: Int) {
        while marker.generation < generation, !marker.closed { marker.advance() }
        handoffsInFlight = 0
        added.removeAll()
        originalBySource.removeAll()
    }

    mutating func close() {
        marker.close()
        handoffsInFlight = 0
    }
}
