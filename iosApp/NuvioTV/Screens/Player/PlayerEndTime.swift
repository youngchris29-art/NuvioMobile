import SwiftUI

/// The wall-clock time the file ends at. All pure.
enum PlayerEndTime {
    struct Input: Equatable {
        var position: Double, sampledAt: Date
        var duration: Double, speed: Double
        var isPaused: Bool, isLive: Bool
    }
    static let maxSampleAgeSec: TimeInterval = 1.5
    static let maxAheadSec: TimeInterval = 86_400

    /// Wall-clock seconds from the sample to the end. nil: show no end time. Never depends on now.
    static func wait(_ i: Input) -> TimeInterval? {
        guard !i.isLive, i.duration.isFinite, i.duration > 0, i.position.isFinite else { return nil }
        let speed = i.speed.isFinite && i.speed > 0 ? i.speed : 1
        let wait = (i.duration - min(max(i.position, 0), i.duration)) / speed
        return wait.isFinite && wait <= maxAheadSec ? wait : nil
    }

    /// While playing, counted from the moment the position was true, so a sample's age does not move
    /// the end. Paused, stalled (the sample is old) or after a clock change, counted from now.
    static func endDate(now: Date, _ i: Input) -> Date? {
        guard let wait = wait(i) else { return nil }
        let age = now.timeIntervalSince(i.sampledAt)
        let playing = !i.isPaused && age >= 0 && age <= maxSampleAgeSec
        return (playing ? i.sampledAt : now).addingTimeInterval(wait)
    }
}

/// A position and the moment it was true, kept together.
nonisolated struct PositionSample: Equatable, Sendable {
    private(set) var sec: Double = 0
    private(set) var at: Date = .distantPast
    init() {}
    init(_ sec: Double, at: Date) { self.sec = sec; self.at = at }

    /// New evidence only: a repeated value keeps its old moment, so an unmoved position ages into a stall.
    mutating func take(_ sec: Double, at: Date) {
        guard sec != self.sec else { return }
        self.sec = sec; self.at = at
    }
}

/// "Ends 21:42". Holds no state; while `ticking` it re-reads the clock once a second, which is what
/// moves it when nothing else is published (paused, or stalled).
struct PlayerEndTimeLabel: View {
    let input: PlayerEndTime.Input
    /// The bar is visible.
    let ticking: Bool
    /// Tests only.
    var now: () -> Date = { Date() }
    /// Fixed, so re-rendering the bar does not restart the schedule.
    private static let tickStart = Date()
    #if DEBUG
    @Environment(\.subtitleStyleProbe) private var styleProbe
    #endif

    var body: some View {
        if ticking {
            TimelineView(.periodic(from: Self.tickStart, by: 1)) { _ in text }.transition(.identity)
        } else {
            text.transition(.identity)
        }
    }

    /// Reads `now()`, not the timeline's date, which can be a second old when a new position renders.
    private var text: some View {
        let string = PlayerEndTime.endDate(now: now(), input).map { end in
            let clock = TransportTimeFormat.clockText(end, locale: .current, timeZone: .current)
            return String(localized: "Ends \(clock)")
        } ?? ""
        return Text(verbatim: string)
            .font(PlayerTransportMetrics.time)
            .lineLimit(1)
            .fixedSize()
            .accessibilityIdentifier("player.bar.time.ends")
            .accessibilityValue(string)
            #if DEBUG
            .onChange(of: string, initial: true) { _, value in styleProbe?.endsText = value }
            #endif
    }
}
