import Combine
import SwiftUI
import UIKit

/// A delayed focus landing: a screen that scrolls or writes focus some time after it appears (the
/// Style view's 0.35 s default on Size +, the pushed Settings list's scroll-then-focus and its
/// 0.45 s re-claim after the push transition, the Subtitles tab's return to the row that opened a
/// sub-view and its Sync Line focus). S5 W3 B1 review r2 P2-1 and r3 P2-1: every such delayed step
/// must stand down once the screen has gone, once the user has moved or picked something, or once
/// its step budget is spent. `FocusLandingRule` is that ONE decision, pure; `FocusLandingSession`
/// runs one cancellable landing per screen and asks the rule before every step.
///
/// How a user move is told apart from the landing's own focus changes: UIKit's focus update
/// context carries a `focusHeading` only for a directional move (a swipe or an arrow press on the
/// remote). A programmatic write (`focused = x`), the focus engine's own initial pick and the push
/// transition's pick all arrive with an empty heading, so they never count as the user's move.
enum FocusLandingRule {
    /// The headings a remote press or swipe produces.
    static let userHeadings: UIFocusHeading = [.up, .down, .left, .right, .next, .previous]

    /// A focus update with any directional heading is the user's move.
    static func isUserMove(heading: UIFocusHeading) -> Bool {
        !heading.intersection(userHeadings).isEmpty
    }

    /// Whether a delayed landing step may still act: the screen is still shown, the user has not
    /// moved or picked anything, and fewer than `budget` steps have acted.
    static func mayAct(shown: Bool, userActed: Bool, stepsDone: Int, budget: Int) -> Bool {
        shown && !userActed && stepsDone < budget
    }

    #if DEBUG
    /// `-debug.focusLandingDelayScale <x>` (UI legs only): every landing delay is multiplied by x, so
    /// a leg can press inside the window through XCUITest's remote latency. Not in Release.
    static var delayScale: Double {
        let scale = UserDefaults.standard.double(forKey: "debug.focusLandingDelayScale")
        return scale > 0 ? scale : 1
    }
    #else
    static let delayScale: Double = 1
    #endif
}

/// One screen's delayed landing (see `FocusLandingRule`). `start` runs the landing as one Task and
/// listens for focus updates; a directional one (the user's move) or `end()` (the screen went, or
/// the user picked a row) cancels the Task, and every step re-checks the rule through `mayAct()`
/// before it scrolls or writes focus. Main actor only.
@MainActor
final class FocusLandingSession: ObservableObject {
    let budget: Int
    /// Steps granted by `extend` on top of `budget`, reset by `start`.
    private var extraSteps = 0
    private(set) var shown = false
    private(set) var userActed = false
    private(set) var stepsDone = 0
    private var task: Task<Void, Never>?
    private var observer: NSObjectProtocol?
    /// Bumped by every `start`, so a Task left over from an earlier landing never acts.
    private var generation = 0

    init(budget: Int) {
        self.budget = budget
    }

    /// Starts a landing (any earlier one ends first). `body` awaits `wait(_:)` between steps and
    /// calls `mayAct()` right before each one.
    func start(_ body: @escaping @MainActor (FocusLandingSession) async -> Void) {
        stop()
        generation += 1
        shown = true
        userActed = false
        stepsDone = 0
        extraSteps = 0
        observer = NotificationCenter.default.addObserver(
            forName: UIFocusSystem.didUpdateNotification, object: nil, queue: .main
        ) { [weak self] note in
            let heading = (note.userInfo?[UIFocusSystem.focusUpdateContextUserInfoKey] as? UIFocusUpdateContext)?
                .focusHeading ?? []
            MainActor.assumeIsolated { self?.noteFocusUpdate(heading: heading) }
        }
        let started = generation
        task = Task { @MainActor [weak self] in
            guard let self, self.generation == started else { return }
            await body(self)
        }
    }

    /// One more step in the SAME landing (the Sync Line list's jump to the anchored cue once the cues
    /// load): it runs only while the screen is shown, the user has not moved or picked since `start`,
    /// and the landing has already acted at least once. Nothing happens after `end()`, a user move or
    /// a pick, when no landing was started, or while its first step is still waiting (that step
    /// decides its target when it acts, so it already sees what prompted the extension).
    func extend(_ body: @escaping @MainActor (FocusLandingSession) async -> Void) {
        guard shown, !userActed, observer != nil, stepsDone > 0 else { return }
        task?.cancel()
        generation += 1
        extraSteps += 1
        let started = generation
        task = Task { @MainActor [weak self] in
            guard let self, self.generation == started else { return }
            await body(self)
        }
    }

    /// A focus update: a directional one is the user's move and ends the landing.
    func noteFocusUpdate(heading: UIFocusHeading) {
        guard shown, FocusLandingRule.isUserMove(heading: heading) else { return }
        userActed = true
        stop()
    }

    /// The user picked something (a row's Select): the landing ends.
    func userPicked() {
        userActed = true
        stop()
    }

    /// The screen went: the landing ends.
    func end() {
        shown = false
        stop()
    }

    /// Asked right before each step: true means act now (and counts the step).
    func mayAct() -> Bool {
        guard !Task.isCancelled,
              FocusLandingRule.mayAct(shown: shown, userActed: userActed, stepsDone: stepsDone,
                                      budget: budget + extraSteps)
        else { return false }
        stepsDone += 1
        return true
    }

    /// Waits `seconds` (times the DEBUG delay scale); false when the landing was cancelled meanwhile.
    /// Zero waits for the next turn of the main run loop (the old code's `DispatchQueue.main.async`).
    func wait(_ seconds: TimeInterval) async -> Bool {
        if seconds <= 0 {
            await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
                DispatchQueue.main.async { done.resume() }
            }
        } else {
            try? await Task.sleep(nanoseconds: UInt64(seconds * FocusLandingRule.delayScale * 1_000_000_000))
        }
        return !Task.isCancelled
    }

    private func stop() {
        task?.cancel()
        task = nil
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
    }
}
