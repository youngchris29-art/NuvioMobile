import Foundation
import SharedCore

/// 9f (upstream 1749b49d52): "Open Last Profile at Launch" for a PIN-locked profile. Cold launch does
/// not enter it; it opens the picker with that profile's PIN pad up. `ContentView` owns this value
/// (above the theme rebuild boundary) and `ProfileSelectionView` reads it through `PinPromptRule`.
/// The target is the remembered locked row; every event other than `.decided` clears it, and every
/// event bumps `revision`, so the picker's single onChange key moves even when the target is re-set
/// to an equal row (round 1 #1). Pure; unit tested (`StartupUnlockTests`).
nonisolated struct StartupUnlock: Equatable {
    private(set) var target: DisplayedProfile?
    /// Bumped by every apply, so the picker's onChange key moves even when the target is re-set to an equal row.
    private(set) var revision = 0

    enum Event: Equatable {
        case decided(DisplayedProfile)
        case userPicked, cancelled, unlocked, refused, dropped, accountChanged, leftMain, entered
    }

    mutating func apply(_ event: Event) {
        if case .decided(let row) = event { target = row } else { target = nil }
        revision += 1
    }
}

/// 9f: the one decision over the picker's PIN state, for the startup pad and any tapped prompt alike
/// (round 1 #2, round 2 #1, round 3 #2). It never enters a profile: `Step` has no enter case, and a
/// verified prompt carries out only its own action. Pure; unit tested (`PinPromptRuleTests`).
nonisolated enum PinPromptRule {
    /// The picker's list as published (`ProfilesViewModel.snapshot`). An empty loaded list stays loaded.
    enum ListState: Equatable {
        /// Snapshot nil, or `ProfileState.isLoaded` false.
        case notLoaded
        /// `isLoaded` true; rows may be EMPTY.
        case loaded(token: AccountToken?, rows: [DisplayedProfile])
    }

    enum Action: Equatable { case select, edit, delete }

    struct ShownPrompt: Equatable {
        var row: DisplayedProfile
        var action: Action
        var nonce: UUID
        var isStartup: Bool
    }

    /// The picker's single onChange key (round 1 #1).
    struct Inputs: Equatable {
        var unlockRevision: Int
        var target: DisplayedProfile?
        var list: ListState
        /// Review r8: the repository's current state (`ProfileRepository.state`, read synchronously when the
        /// key is built). `list` reaches the picker later through an async watcher, so it can lag this.
        /// The startup target stands or falls by this one; `list` only decides when the pad can show.
        var authoritative: ListState
        /// Authoritative: is the shown prompt's account still the current one?
        /// (`IdentityGate.isCurrentAccountToken`); true when no prompt is shown.
        var shownAccountCurrent: Bool
        /// `IdentityModel.revision`: moves the key on any identity publish.
        var identityRevision: Int
        /// `model.isSwitching || identity.coverVisible`.
        var interactionBlocked: Bool
        /// The pad on screen, nil when none.
        var shown: ShownPrompt?
    }

    enum Step: Equatable { case none, wait, present(DisplayedProfile), dismissShown, dropTarget }

    /// The list state of a published snapshot.
    static func listState(_ snapshot: ProfileState?) -> ListState {
        guard let snapshot, snapshot.isLoaded else { return .notLoaded }
        return .loaded(token: snapshot.listToken, rows: snapshot.displayed)
    }

    /// The live row standing for `row` in `rows`: the same slot, the same list token and the same profile id.
    static func match(_ row: DisplayedProfile, in rows: [DisplayedProfile]) -> DisplayedProfile? {
        rows.first {
            $0.profile.profileIndex == row.profile.profileIndex && $0.listToken == row.listToken
                && $0.profile.id == row.profile.id
        }
    }

    /// Evaluated in table order (spec 6.2); the first row that applies wins.
    static func step(_ i: Inputs) -> Step {
        if let shown = i.shown {
            // 1. The shown prompt's account is no longer current, whatever the list shows.
            if !i.shownAccountCurrent { return .dismissShown }
            if case .loaded(let token, let rows) = i.list {
                // 2. A list of another account, including an empty one.
                if token != shown.row.listToken { return .dismissShown }
                // 3. The same account's list without the row (slot gone, list emptied, row replaced).
                guard let live = match(shown.row, in: rows) else { return .dismissShown }
                // 4. Unlocked elsewhere.
                if !live.profile.pinEnabled { return .dismissShown }
            }
            // 5. Keep the pad (a same-account reload is not a reason to close it).
            return .none
        }
        // 6.
        guard let target = i.target else { return .none }
        // 7a. The picker busy (a switch, the cover): nothing is decided until it settles.
        if i.interactionBlocked { return .wait }
        // 7. Review r8: the authoritative state decides whether the target still stands. No match there
        // (other account token, other id, slot gone, empty list) drops it; so does a PIN removed elsewhere
        // (the plain picker, never enter). Not loaded yet: nothing is known, the published list decides.
        if case .loaded(_, let authRows) = i.authoritative {
            guard let auth = match(target, in: authRows) else { return .dropTarget }
            if !auth.profile.pinEnabled { return .dropTarget }
        }
        // 8. The published list not loaded yet.
        guard case .loaded(_, let rows) = i.list else { return .wait }
        // 9. The published list does not show the target as a locked row. When the authoritative state
        // still has it, the list is stale (its watcher has not delivered the newer state): wait for it.
        // With no authoritative state loaded, the published list's answer stands (the pre-r8 rule).
        guard let live = match(target, in: rows), live.profile.pinEnabled else {
            if case .loaded = i.authoritative { return .wait }
            return .dropTarget
        }
        // 10. Present the pad on the published row (locked, so entering still needs the verified PIN).
        return .present(live)
    }

    /// A verifyPin answer is used only if the prompt it was asked for is still the one shown.
    static func acceptsCallback(askedNonce: UUID, shownNonce: UUID?) -> Bool { askedNonce == shownNonce }

    enum Admission: Equatable { case admit, dropAndDismiss }

    /// Round 3 #2: admission of a verifyPin answer, from inputs re-read inside the callback (never the
    /// last evaluation's). Every condition must hold before any select, edit, delete or wrong-PIN message.
    static func admitCallback(asked: ShownPrompt, shownNonce: UUID?, accountCurrent: Bool,
                              list: ListState) -> Admission {
        guard acceptsCallback(askedNonce: asked.nonce, shownNonce: shownNonce) else { return .dropAndDismiss } // 1
        guard accountCurrent else { return .dropAndDismiss }                                                 // 2
        guard case .loaded(let token, let rows) = list else { return .dropAndDismiss }                       // 3
        guard token == asked.row.listToken else { return .dropAndDismiss }                                   // 4
        guard let live = rows.first(where: {
            $0.profile.profileIndex == asked.row.profile.profileIndex && $0.profile.id == asked.row.profile.id
        }) else { return .dropAndDismiss }                                                                   // 5
        guard live.profile.pinEnabled else { return .dropAndDismiss }                                        // 6
        return .admit                                                                                        // 7
    }

    /// Round 2 #2: what a verified prompt does: its own action, never a forced select.
    static func afterUnlock(_ shown: ShownPrompt, refreshed: DisplayedProfile?) -> (Action, DisplayedProfile) {
        (shown.action, refreshed ?? shown.row)
    }

    /// A verifyPin answer as the picker receives it.
    enum Answer: Equatable {
        case unlocked(refreshed: DisplayedProfile?)
        /// A wrong PIN (the pad stays and shows the error).
        case wrong
        /// The check was refused (the identity moved), never a wrong PIN.
        case refused
    }

    /// What the picker does with an answer. Admission first, for every answer kind.
    enum AnswerEffect: Equatable {
        /// Not admitted: nothing performed, no message; close the pad if it is still the asked one.
        case drop
        /// Verified and admitted: close the pad, then carry out `action` on `row`.
        case perform(Action, DisplayedProfile)
        /// Wrong PIN, admitted: show the error; the pad stays.
        case showError
        /// Refused, admitted: close the pad onto the picker.
        case close
    }

    static func resolveAnswer(_ answer: Answer, asked: ShownPrompt, shownNonce: UUID?, accountCurrent: Bool,
                              list: ListState) -> AnswerEffect {
        guard admitCallback(asked: asked, shownNonce: shownNonce, accountCurrent: accountCurrent,
                            list: list) == .admit else { return .drop }
        switch answer {
        case .unlocked(let refreshed):
            let (action, row) = afterUnlock(asked, refreshed: refreshed)
            return .perform(action, row)
        case .wrong: return .showError
        case .refused: return .close
        }
    }
}

extension PinPromptRule.ShownPrompt: Identifiable {
    /// The nonce is part of the id, so a re-presented prompt is a new cover.
    var id: String { "\(row.profile.profileIndex)-\(action)-\(nonce)" }
}

/// 9f: the picker's PIN state and the startup target, with the handlers `ProfileSelectionView` runs.
/// The view builds one from its `pinPrompt` and the `startupUnlock` binding, calls one handler and
/// writes both back, so the handlers are the tested code (`PinPromptRuleTests`). Never enters a
/// profile: a verified answer returns `.perform` with the prompt's own action.
nonisolated struct PinPromptSession: Equatable {
    var shown: PinPromptRule.ShownPrompt?
    var unlock: StartupUnlock

    /// The evaluation key, from the inputs read now.
    func inputs(list: PinPromptRule.ListState,
                authoritative: PinPromptRule.ListState? = nil,
                isCurrentAccount: (AccountToken?) -> Bool,
                identityRevision: Int,
                interactionBlocked: Bool) -> PinPromptRule.Inputs {
        PinPromptRule.Inputs(
            unlockRevision: unlock.revision,
            target: unlock.target,
            list: list,
            authoritative: authoritative ?? list,
            shownAccountCurrent: shown.map { isCurrentAccount($0.row.listToken) } ?? true,
            identityRevision: identityRevision,
            interactionBlocked: interactionBlocked,
            shown: shown
        )
    }

    /// Applies `PinPromptRule.step(inputs)` and returns it.
    @discardableResult
    mutating func evaluate(_ inputs: PinPromptRule.Inputs) -> PinPromptRule.Step {
        let step = PinPromptRule.step(inputs)
        switch step {
        case .present(let row):
            shown = PinPromptRule.ShownPrompt(row: row, action: .select, nonce: UUID(), isStartup: true)
        case .dismissShown:
            if shown?.isStartup == true { unlock.apply(.dropped) }
            shown = nil
        case .dropTarget:
            unlock.apply(.dropped)
        case .wait, .none:
            break
        }
        return step
    }

    /// A tile tap, edit or delete. True: a PIN prompt is now shown; false: perform the action at once.
    mutating func pick(_ row: DisplayedProfile, action: PinPromptRule.Action) -> Bool {
        unlock.apply(.userPicked)
        guard row.profile.pinEnabled else { return false }
        shown = PinPromptRule.ShownPrompt(row: row, action: action, nonce: UUID(), isStartup: false)
        return true
    }

    /// The Add tile.
    mutating func addTapped() { unlock.apply(.userPicked) }

    /// A select refused because the row was locked since the tap: ask for its PIN.
    mutating func promptForNewlyLocked(_ row: DisplayedProfile) {
        shown = PinPromptRule.ShownPrompt(row: row, action: .select, nonce: UUID(), isStartup: false)
    }

    mutating func cancel() {
        if shown?.isStartup == true { unlock.apply(.cancelled) }
        shown = nil
    }

    /// A verifyPin answer for `asked`, with the account and list read when it runs.
    mutating func answer(_ answer: PinPromptRule.Answer, asked: PinPromptRule.ShownPrompt,
                         accountCurrent: Bool, list: PinPromptRule.ListState) -> PinPromptRule.AnswerEffect {
        let effect = PinPromptRule.resolveAnswer(answer, asked: asked, shownNonce: shown?.nonce,
                                                 accountCurrent: accountCurrent, list: list)
        switch effect {
        case .drop:
            if shown?.nonce == asked.nonce { shown = nil }
            if asked.isStartup { unlock.apply(.dropped) }
        case .perform:
            if asked.isStartup { unlock.apply(.unlocked) }
            shown = nil
        case .close:
            if asked.isStartup { unlock.apply(.refused) }
            shown = nil
        case .showError:
            break
        }
        return effect
    }
}
