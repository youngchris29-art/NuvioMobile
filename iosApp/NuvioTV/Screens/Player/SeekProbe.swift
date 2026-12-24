#if DEBUG
import Combine
import SwiftUI

/// DEBUG-only probe for the mpv transport legs (`debug_seekProbe`): what the controller last
/// committed and what it last wrote to mpv. Always present in DEBUG builds.
@MainActor final class SeekProbe: ObservableObject {
    @Published var commits = 0
    @Published var lastTarget: Double = 0
    @Published var stages = "-"
    @Published var speed: Double = 1
    @Published var chip = false
    @Published var paused = false
    @Published var modeName = "idle"
    @Published var pos: Double = 0
    /// Swipe scrubs that ended in a commit (each also bumps `commits` through `issueCommit`).
    @Published var scrubs = 0
    /// Exact stages a newer press cancelled while they were still pending (S6 review r2): a keyframes
    /// rejection or the stage running clears the pending stage without counting.
    @Published var exactCancels = 0
    /// Aether only: the engine's session-cache ledger and the resident span (`AetherCacheProbe.text`);
    /// empty on mpv.
    @Published var cache = ""
    /// Aether only (return from background): the rule's mode, the last restore outcome, the picture and
    /// the restored delay, shaping and tracks; empty on mpv.
    @Published var ret = ""
    /// Skip / up-next chip's laid-out global frame in whole points (R7 geometry leg), 0 until drawn.
    @Published var chipMinX = 0
    @Published var chipMaxX = 0
    @Published var chipW = 0
    @Published var chipH = 0
    /// Whether the chip draws its "Press Down" hint (`DownPressRule.reachesChip`), R7 Codex r1.
    @Published var chipHint = false
    /// O3b-m: the position mpv's tracker start carried (`ts=`), nil before it.
    @Published var trackerStart: Double?

    func note(commit target: Double, stages: String) {
        commits += 1
        lastTarget = target
        self.stages = stages
    }

    func noteChip(frame: CGRect) {
        chipMinX = Int(frame.minX.rounded())
        chipMaxX = Int(frame.maxX.rounded())
        chipW = Int(frame.width.rounded())
        chipH = Int(frame.height.rounded())
    }
}

struct SeekProbeLabel: View {
    @ObservedObject var probe: SeekProbe

    var body: some View {
        Text(verbatim: "commits=\(probe.commits) lastTarget=\(String(format: "%.0f", probe.lastTarget)) stages=\(probe.stages) speed=\(String(format: "%.1f", probe.speed)) mode=\(probe.modeName) chip=\(probe.chip ? 1 : 0) chipMinX=\(probe.chipMinX) chipMaxX=\(probe.chipMaxX) chipW=\(probe.chipW) chipH=\(probe.chipH) chipHint=\(probe.chipHint ? 1 : 0) paused=\(probe.paused ? 1 : 0) pos=\(String(format: "%.1f", probe.pos)) scrubs=\(probe.scrubs) xcancel=\(probe.exactCancels) ts=\(probe.trackerStart.map { String(format: "%.1f", $0) } ?? "-")\(probe.cache.isEmpty ? "" : " " + probe.cache)\(probe.ret.isEmpty ? "" : " " + probe.ret)")
            .font(.system(size: 8))
            .opacity(0.011)
            .accessibilityIdentifier("debug_seekProbe")
            .allowsHitTesting(false)
    }
}
#endif
