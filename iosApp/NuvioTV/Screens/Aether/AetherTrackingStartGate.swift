/// When Aether's Trakt and tracker starts go out: once, after the first frame, with a positive duration,
/// or at a load's return with the best duration known then. Pure (`AetherTrackingStartGateTests`).
nonisolated struct AetherTrackingStartGate: Sendable, Equatable {
    private var frameShown = false
    private var returned = false
    private var durationSec = 0.0
    private var fired = false

    mutating func firstFrameShown(durationSec: Double) { frameShown = true; note(durationSec) }
    /// A rebuild or restore lowered the frame: a pending start waits for the new picture (its playhead).
    mutating func frameLost() { frameShown = false }
    mutating func durationKnown(_ sec: Double) { note(sec) }
    mutating func loadReturned(durationSec: Double) { returned = true; note(durationSec) }

    /// The duration to start with, once, as soon as the start may go out; nil otherwise.
    mutating func take() -> Double? {
        guard frameShown, durationSec > 0 || returned, !fired else { return nil }
        fired = true
        return durationSec
    }

    private mutating func note(_ sec: Double) { if sec.isFinite, sec > 0 { durationSec = sec } }
}
