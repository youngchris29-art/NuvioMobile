import Foundation

/// O3b-m: when mpv's tracker and Trakt starts may go out. The start carries the reported position,
/// read at the first moment after the start-up stage is `started` at which (1) a restart that
/// completed one of our seeks has had its landing written, and (2) a checked return's outcome has
/// moved the reported position off the held target. One fire per controller. Pure; tested over
/// every input sequence (`MPVTrackingStartGateTests`).
nonisolated struct MPVTrackingStartGate: Sendable, Equatable {
    private var admitted = false
    private var started = false
    private var awaitingLanding = false
    private var awaitingChecked = false
    private var fired = false

    /// The flow's start at file load: the session may start.
    mutating func admit() -> Bool {
        admitted = true
        return fire()
    }

    /// The stage became `started`. Only the first call counts. `landingFollows`: the restart that
    /// completed one of our seeks, whose landing block follows. `checkedLandingPending`: a checked
    /// return whose outcome is not yet in the reported position.
    mutating func stageStarted(landingFollows: Bool, checkedLandingPending: Bool) -> Bool {
        guard !started else { return false }
        started = true
        awaitingLanding = landingFollows
        awaitingChecked = checkedLandingPending
        return fire()
    }

    /// The landing block wrote this restart's landing. An early one is not remembered.
    mutating func landingWritten() -> Bool {
        guard awaitingLanding else { return false }
        awaitingLanding = false
        return fire()
    }

    /// The checked return's outcome is in the reported position. An early one is not remembered.
    mutating func checkedLandingWritten() -> Bool {
        guard awaitingChecked else { return false }
        awaitingChecked = false
        return fire()
    }

    private mutating func fire() -> Bool {
        guard admitted, started, !awaitingLanding, !awaitingChecked, !fired else { return false }
        fired = true
        return true
    }
}
