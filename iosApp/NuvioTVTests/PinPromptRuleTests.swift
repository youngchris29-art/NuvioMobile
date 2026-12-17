import XCTest
import SharedCore
@testable import NuvioTV

/// 9f fixtures: rows built as `EditorAuthorisationRuleTests` does, from a `ProfileState` with a token.
private enum PinFixture {
    static let tokenA = AccountToken(account: AccountKeyAccount(userId: "a"), authSerial: 1)
    static let tokenB = AccountToken(account: AccountKeyAccount(userId: "b"), authSerial: 2)

    static func profile(_ slot: Int32, id: String, pin: Bool = false, name: String = "P") -> NuvioProfile {
        NuvioProfile(id: id, userId: "u", profileIndex: slot, name: name, avatarColorHex: "#E53935",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: pin, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    static func rows(_ profiles: [NuvioProfile], _ token: AccountToken?) -> [DisplayedProfile] {
        ProfileState(profiles: profiles, activeProfile: nil, isLoaded: true, hasEverSelectedProfile: false,
                     rememberLastProfileEnabled: false, listToken: token, activeRowRevision: 0).displayed
    }

    /// A's list: slot 1 open, slot 2 locked, slot 3 locked.
    static let listA = rows([profile(1, id: "a1"), profile(2, id: "a2", pin: true), profile(3, id: "a3", pin: true)], tokenA)
    static var a1: DisplayedProfile { listA[0] }
    static var a2: DisplayedProfile { listA[1] }
    static var a3: DisplayedProfile { listA[2] }
    /// B's list: slot 1 open, slot 2 locked.
    static let listB = rows([profile(1, id: "b1"), profile(2, id: "b2", pin: true)], tokenB)
    static var b2: DisplayedProfile { listB[1] }
    /// A's list with slot 2's profile replaced (same slot, another id).
    static let listAReplaced = rows([profile(1, id: "a1"), profile(2, id: "a2-new", pin: true), profile(3, id: "a3", pin: true)], tokenA)
    /// A's list without slot 2.
    static let listAGone = rows([profile(1, id: "a1"), profile(3, id: "a3", pin: true)], tokenA)
    /// A's list with slot 2 unlocked elsewhere.
    static let listAUnlocked = rows([profile(1, id: "a1"), profile(2, id: "a2"), profile(3, id: "a3", pin: true)], tokenA)
    /// A's slot-2 row as listed earlier, before the profile was replaced (a stale shown row).
    static let a2Stale = rows([profile(2, id: "a2-old", pin: true)], tokenA)[0]
}

final class StartupUnlockTests: XCTestCase {
    private typealias F = PinFixture

    func testDecidedSetsTheTargetAndBumpsTheRevision() {
        var unlock = StartupUnlock()
        XCTAssertNil(unlock.target)
        XCTAssertEqual(unlock.revision, 0)
        unlock.apply(.decided(F.a2))
        XCTAssertEqual(unlock.target, F.a2)
        XCTAssertEqual(unlock.revision, 1)
    }

    func testEveryOtherEventClearsTheTargetAndBumpsTheRevision() {
        let events: [StartupUnlock.Event] = [.userPicked, .cancelled, .unlocked, .refused, .dropped,
                                             .accountChanged, .leftMain, .entered]
        for event in events {
            var unlock = StartupUnlock()
            unlock.apply(.decided(F.a2))
            let before = unlock.revision
            unlock.apply(event)
            XCTAssertNil(unlock.target, "\(event) clears the target")
            XCTAssertEqual(unlock.revision, before + 1, "\(event) bumps the revision")
            // Also with no target: the revision still moves.
            unlock.apply(event)
            XCTAssertNil(unlock.target)
            XCTAssertEqual(unlock.revision, before + 2)
        }
    }

    /// Round 1 #1 (c): re-deciding a row equal to an earlier cleared target still moves the key.
    func testRedecidingAnEqualRowMovesTheRevision() {
        var unlock = StartupUnlock()
        unlock.apply(.decided(F.a2))
        let first = unlock
        unlock.apply(.dropped)
        unlock.apply(.decided(F.a2))
        XCTAssertEqual(unlock.target, first.target)
        XCTAssertNotEqual(unlock, first)
        XCTAssertGreaterThan(unlock.revision, first.revision)
    }
}

final class PinPromptRuleTests: XCTestCase {
    private typealias F = PinFixture
    private typealias Rule = PinPromptRule

    private func shown(_ row: DisplayedProfile, _ action: Rule.Action = .select, nonce: UUID = UUID(),
                       startup: Bool = true) -> Rule.ShownPrompt {
        Rule.ShownPrompt(row: row, action: action, nonce: nonce, isStartup: startup)
    }

    /// `authoritative` nil = the repository agrees with the published list (no lag).
    private func inputs(target: DisplayedProfile? = nil, list: Rule.ListState, authoritative: Rule.ListState? = nil,
                        current: Bool = true, blocked: Bool = false, shown: Rule.ShownPrompt? = nil, revision: Int = 0,
                        identityRevision: Int = 0) -> Rule.Inputs {
        Rule.Inputs(unlockRevision: revision, target: target, list: list, authoritative: authoritative ?? list,
                    shownAccountCurrent: current, identityRevision: identityRevision, interactionBlocked: blocked,
                    shown: shown)
    }

    // MARK: - step, the 6.2 table in order

    func testRow1AnAccountNoLongerCurrentDismissesWhateverTheList() {
        let pad = shown(F.a2)
        for list: Rule.ListState in [.notLoaded, .loaded(token: F.tokenA, rows: F.listA), .loaded(token: F.tokenA, rows: []),
                                     .loaded(token: F.tokenB, rows: F.listB)] {
            XCTAssertEqual(Rule.step(inputs(target: F.a2, list: list, current: false, shown: pad)), .dismissShown)
        }
        // Row 1 beats row 5 even with .notLoaded.
        XCTAssertEqual(Rule.step(inputs(list: .notLoaded, current: false, shown: pad)), .dismissShown)
        XCTAssertEqual(Rule.step(inputs(list: .notLoaded, current: true, shown: pad)), .none)
    }

    func testRow2AListOfAnotherAccountDismissesEvenEmpty() {
        let pad = shown(F.a2)
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenB, rows: F.listB), shown: pad)), .dismissShown)
        // Row 2 beats row 3: another token's empty list.
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenB, rows: []), shown: pad)), .dismissShown)
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: nil, rows: []), shown: pad)), .dismissShown)
    }

    func testRow3TheSameAccountWithoutTheRowDismisses() {
        let pad = shown(F.a2)
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenA, rows: F.listAGone), shown: pad)), .dismissShown, "slot gone")
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenA, rows: F.listAReplaced), shown: pad)), .dismissShown, "row replaced")
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenA, rows: []), shown: pad)), .dismissShown, "list emptied")
    }

    func testRow4UnlockedElsewhereDismisses() {
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenA, rows: F.listAUnlocked), shown: shown(F.a2))), .dismissShown)
    }

    func testRow5AValidPadIsKeptAndTheTargetIsNotTouched() {
        let pad = shown(F.a2)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listA), shown: pad)), .none)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .notLoaded, shown: pad)), .none)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listA), blocked: true, shown: pad)), .none)
    }

    func testRow6NoTargetIsNone() {
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenA, rows: F.listA))), .none)
        XCTAssertEqual(Rule.step(inputs(list: .notLoaded)), .none)
    }

    func testRow7NotLoadedOrBlockedWaits() {
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .notLoaded)), .wait)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listA), blocked: true)), .wait)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .notLoaded, blocked: true)), .wait)
    }

    func testRow8TheTargetWithNoMatchIsDropped() {
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenB, rows: F.listB))), .dropTarget, "other token")
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listAReplaced))), .dropTarget, "other id")
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listAGone))), .dropTarget, "gone")
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: []))), .dropTarget, "empty list")
        // Row 8 beats row 10 when the token differs: the same slot and id, locked, under token B.
        let sameRowUnderB = F.rows([F.profile(1, id: "a1"), F.profile(2, id: "a2", pin: true)], F.tokenB)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenB, rows: sameRowUnderB))), .dropTarget)
    }

    func testRow9APinRemovedElsewhereDropsToThePlainPickerNeverEnters() {
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listAUnlocked))), .dropTarget)
    }

    func testRow10PresentsTheLiveRow() {
        let renamed = F.rows([F.profile(1, id: "a1"), F.profile(2, id: "a2", pin: true, name: "Renamed")], F.tokenA)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: renamed))), .present(renamed[1]))
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listA))), .present(F.a2))
    }

    // MARK: - review r8: the published list lags the repository

    /// The extended table: the authoritative state decides whether the target stands, the published
    /// list only when the pad can show. Every pair of states, against the prose rule.
    func testR8TargetOverAuthoritativeAndPublishedStates() {
        let target = F.listAReplaced[1]    // decided from the repository: slot 2 is now "a2-new", locked
        let states: [(String, Rule.ListState)] = [
            ("not loaded", .notLoaded),
            ("A, a2-new locked", .loaded(token: F.tokenA, rows: F.listAReplaced)),
            ("A, old a2", .loaded(token: F.tokenA, rows: F.listA)),
            ("A, slot gone", .loaded(token: F.tokenA, rows: F.listAGone)),
            ("A, a2-new unlocked", .loaded(token: F.tokenA, rows: F.rows([F.profile(1, id: "a1"), F.profile(2, id: "a2-new")], F.tokenA))),
            ("A, empty", .loaded(token: F.tokenA, rows: [])),
            ("B", .loaded(token: F.tokenB, rows: F.listB)),
        ]
        for (authName, auth) in states {
            for (listName, list) in states {
                for blocked in [false, true] {
                    let got = Rule.step(inputs(target: target, list: list, authoritative: auth, blocked: blocked))
                    let authLive: DisplayedProfile?? = {
                        guard case .loaded(_, let rows) = auth else { return .none }      // unknown
                        return .some(Rule.match(target, in: rows))
                    }()
                    let want: Rule.Step
                    if blocked {
                        want = .wait                               // the picker busy: nothing decided
                    } else if case .some(let row) = authLive, row == nil || row?.profile.pinEnabled == false {
                        want = .dropTarget                         // gone, account changed, or unlocked
                    } else if case .loaded(_, let rows) = list {
                        if let live = Rule.match(target, in: rows), live.profile.pinEnabled { want = .present(live) }
                        else { want = authLive == nil ? .dropTarget : .wait }   // stale only if the repository vouches
                    } else {
                        want = .wait
                    }
                    XCTAssertEqual(got, want, "auth=\(authName) list=\(listName) blocked=\(blocked)")
                    if case .present(let row) = got { XCTAssertTrue(row.profile.pinEnabled, "never a pad for an open row") }
                }
            }
        }
    }

    /// The finding's ordering: the decision reads the new locked row from the repository while the
    /// published snapshot still holds the old one. That is a wait, not a drop; the target stays.
    func testR8AStaleSnapshotWaitsInsteadOfDroppingTheTarget() {
        var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
        let repository = Rule.ListState.loaded(token: F.tokenA, rows: F.listAReplaced)
        let staleSnapshot = Rule.ListState.loaded(token: F.tokenA, rows: F.listA)
        session.unlock.apply(.decided(F.listAReplaced[1]))
        let k = session.inputs(list: staleSnapshot, authoritative: repository, isCurrentAccount: { _ in true },
                               identityRevision: 0, interactionBlocked: false)
        XCTAssertEqual(session.evaluate(k), .wait)
        XCTAssertEqual(session.unlock.target, F.listAReplaced[1], "the target was dropped on a stale snapshot")
        XCTAssertNil(session.shown, "no pad on the stale row")
    }

    /// ...then the snapshot catches up: the key moves and the pad opens on the live locked row.
    func testR8TheSnapshotCatchesUpAndThePadOpens() {
        var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
        let repository = Rule.ListState.loaded(token: F.tokenA, rows: F.listAReplaced)
        session.unlock.apply(.decided(F.listAReplaced[1]))
        let k1 = session.inputs(list: .loaded(token: F.tokenA, rows: F.listA), authoritative: repository,
                                isCurrentAccount: { _ in true }, identityRevision: 0, interactionBlocked: false)
        XCTAssertEqual(session.evaluate(k1), .wait)
        let k2 = session.inputs(list: repository, authoritative: repository, isCurrentAccount: { _ in true },
                                identityRevision: 0, interactionBlocked: false)
        XCTAssertNotEqual(k2, k1, "the snapshot's delivery moves the key")
        XCTAssertEqual(session.evaluate(k2), .present(F.listAReplaced[1]))
        XCTAssertEqual(session.shown?.row, F.listAReplaced[1])
        XCTAssertEqual(session.shown?.isStartup, true)
        XCTAssertEqual(session.shown?.action, .select, "a pad, never an enter")
    }

    /// The repository lost the row (or changed account) while the snapshot still shows it: dropped,
    /// never a pad over a removed row.
    func testR8TheRepositoryLosingTheRowDropsEvenIfTheSnapshotStillHasIt() {
        let stale = Rule.ListState.loaded(token: F.tokenA, rows: F.listA)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: stale, authoritative: .loaded(token: F.tokenA, rows: F.listAGone))), .dropTarget)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: stale, authoritative: .loaded(token: F.tokenB, rows: F.listB))), .dropTarget)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: stale, authoritative: .loaded(token: F.tokenA, rows: F.listAUnlocked))), .dropTarget)
    }

    // MARK: - ordering (round 1 #1)

    /// (a) Decided first, then the rows load.
    func testOrderingDecidedThenRowsLoad() {
        var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
        let k0 = session.inputs(list: .notLoaded, isCurrentAccount: { _ in true }, identityRevision: 0, interactionBlocked: false)
        XCTAssertEqual(Rule.step(k0), .none)
        session.unlock.apply(.decided(F.a2))
        let k1 = session.inputs(list: .notLoaded, isCurrentAccount: { _ in true }, identityRevision: 0, interactionBlocked: false)
        XCTAssertNotEqual(k1, k0)
        XCTAssertEqual(session.evaluate(k1), .wait)
        let k2 = session.inputs(list: .loaded(token: F.tokenA, rows: F.listA), isCurrentAccount: { _ in true },
                                identityRevision: 0, interactionBlocked: false)
        XCTAssertNotEqual(k2, k1)
        XCTAssertEqual(session.evaluate(k2), .present(F.a2))
        XCTAssertEqual(session.shown?.row, F.a2)
        XCTAssertEqual(session.shown?.action, .select)
        XCTAssertEqual(session.shown?.isStartup, true)
    }

    /// (b) The rows are already loaded (picker mounted), then decided.
    func testOrderingRowsLoadedThenDecided() {
        var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
        let list = Rule.ListState.loaded(token: F.tokenA, rows: F.listA)
        let k0 = session.inputs(list: list, isCurrentAccount: { _ in true }, identityRevision: 0, interactionBlocked: false)
        XCTAssertEqual(session.evaluate(k0), .none)
        session.unlock.apply(.decided(F.a2))
        let k1 = session.inputs(list: list, isCurrentAccount: { _ in true }, identityRevision: 0, interactionBlocked: false)
        XCTAssertNotEqual(k1, k0)
        XCTAssertEqual(session.evaluate(k1), .present(F.a2))
    }

    /// (c) A re-decided row equal to an earlier cleared target still moves the key.
    func testOrderingRedecidedEqualRowMovesTheKey() {
        var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
        let list = Rule.ListState.loaded(token: F.tokenA, rows: F.listA)
        session.unlock.apply(.decided(F.a2))
        let k1 = session.inputs(list: list, isCurrentAccount: { _ in true }, identityRevision: 0, interactionBlocked: false)
        session.unlock.apply(.dropped)
        session.unlock.apply(.decided(F.a2))
        let k2 = session.inputs(list: list, isCurrentAccount: { _ in true }, identityRevision: 0, interactionBlocked: false)
        XCTAssertEqual(k1.target, k2.target)
        XCTAssertNotEqual(k1, k2)
    }

    func testAnIdentityPublishAloneMovesTheKey() {
        let session = PinPromptSession(shown: shown(F.a2), unlock: StartupUnlock())
        let list = Rule.ListState.loaded(token: F.tokenA, rows: F.listA)
        let k0 = session.inputs(list: list, isCurrentAccount: { _ in true }, identityRevision: 4, interactionBlocked: false)
        let k1 = session.inputs(list: list, isCurrentAccount: { _ in false }, identityRevision: 5, interactionBlocked: false)
        XCTAssertNotEqual(k0, k1)
        XCTAssertEqual(Rule.step(k1), .dismissShown)
    }

    // MARK: - open pad on an account change (round 1 #2)

    func testOpenPadOnAnAccountOrRowChange() {
        let pad = shown(F.a2)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenB, rows: F.listB), shown: pad)), .dismissShown)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listAReplaced), shown: pad)), .dismissShown)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listAGone), shown: pad)), .dismissShown)
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listAUnlocked), shown: pad)), .dismissShown)
        // Matching and still locked: kept, target kept.
        var session = PinPromptSession(shown: pad, unlock: StartupUnlock())
        session.unlock.apply(.decided(F.a2))
        let step = session.evaluate(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: F.listA), shown: pad))
        XCTAssertEqual(step, .none)
        XCTAssertEqual(session.shown, pad)
        XCTAssertEqual(session.unlock.target, F.a2)
    }

    func testADismissedStartupPadDropsTheTarget() {
        var session = PinPromptSession(shown: shown(F.a2), unlock: StartupUnlock())
        session.unlock.apply(.decided(F.a2))
        XCTAssertEqual(session.evaluate(inputs(target: F.a2, list: .loaded(token: F.tokenB, rows: F.listB), shown: session.shown)),
                       .dismissShown)
        XCTAssertNil(session.shown)
        XCTAssertNil(session.unlock.target)
        // A tapped (not startup) pad dismissed leaves an unrelated target alone (none can coexist in
        // practice: a tap clears it).
        var tapped = PinPromptSession(shown: shown(F.a3, startup: false), unlock: StartupUnlock())
        tapped.evaluate(inputs(list: .loaded(token: F.tokenA, rows: []), shown: tapped.shown))
        XCTAssertNil(tapped.shown)
        XCTAssertEqual(tapped.unlock.revision, 0)
    }

    // MARK: - empty-list transition (round 2 #1)

    func testEmptyListTransition() {
        let pad = shown(F.a2)
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenA, rows: []), shown: pad)), .dismissShown, "(i)")
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenB, rows: []), shown: pad)), .dismissShown, "(ii)")
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: nil, rows: []), shown: pad)), .dismissShown, "(iii)")
        XCTAssertEqual(Rule.step(inputs(list: .notLoaded, current: false, shown: pad)), .dismissShown, "(iv)")
        XCTAssertEqual(Rule.step(inputs(list: .notLoaded, current: true, shown: pad)), .none, "(v)")
        XCTAssertEqual(Rule.step(inputs(list: .loaded(token: F.tokenA, rows: [F.a2]), shown: pad)), .none, "(vi)")
        XCTAssertEqual(Rule.step(inputs(target: F.a2, list: .loaded(token: F.tokenA, rows: []))), .dropTarget, "target alone")
    }

    func testListStateFromASnapshot() {
        XCTAssertEqual(Rule.listState(nil), .notLoaded)
        let unloaded = ProfileState(profiles: [], activeProfile: nil, isLoaded: false, hasEverSelectedProfile: false,
                                    rememberLastProfileEnabled: false, listToken: F.tokenA, activeRowRevision: 0)
        XCTAssertEqual(Rule.listState(unloaded), .notLoaded)
        let empty = ProfileState(profiles: [], activeProfile: nil, isLoaded: true, hasEverSelectedProfile: false,
                                 rememberLastProfileEnabled: false, listToken: F.tokenA, activeRowRevision: 0)
        XCTAssertEqual(Rule.listState(empty), .loaded(token: F.tokenA, rows: []), "an empty loaded list stays loaded")
    }

    // MARK: - callback admission

    func testAcceptsCallbackOnlyForTheShownNonce() {
        let n1 = UUID(), n2 = UUID()
        XCTAssertFalse(Rule.acceptsCallback(askedNonce: n1, shownNonce: nil))
        XCTAssertFalse(Rule.acceptsCallback(askedNonce: n1, shownNonce: n2))
        XCTAssertTrue(Rule.acceptsCallback(askedNonce: n1, shownNonce: n1))
    }

    /// The admitCallback table: rows 1–7, each with a single condition false.
    func testAdmitCallbackTable() {
        let asked = shown(F.a2)
        let good = Rule.ListState.loaded(token: F.tokenA, rows: F.listA)
        func admit(nonce: UUID? = asked.nonce, current: Bool = true, list: Rule.ListState = good) -> Rule.Admission {
            Rule.admitCallback(asked: asked, shownNonce: nonce, accountCurrent: current, list: list)
        }
        XCTAssertEqual(admit(nonce: nil), .dropAndDismiss, "1: dismissed")
        XCTAssertEqual(admit(nonce: UUID()), .dropAndDismiss, "1: replaced")
        XCTAssertEqual(admit(current: false), .dropAndDismiss, "2")
        XCTAssertEqual(admit(list: .notLoaded), .dropAndDismiss, "3")
        XCTAssertEqual(admit(list: .loaded(token: F.tokenB, rows: F.listB)), .dropAndDismiss, "4")
        XCTAssertEqual(admit(list: .loaded(token: F.tokenA, rows: F.listAGone)), .dropAndDismiss, "5: gone")
        XCTAssertEqual(admit(list: .loaded(token: F.tokenA, rows: F.listAReplaced)), .dropAndDismiss, "5: replaced")
        XCTAssertEqual(admit(list: .loaded(token: F.tokenA, rows: [])), .dropAndDismiss, "5: empty")
        XCTAssertEqual(admit(list: .loaded(token: F.tokenA, rows: F.listAUnlocked)), .dropAndDismiss, "6")
        XCTAssertEqual(admit(), .admit, "7")
    }

    func testAfterUnlockKeepsTheActionForAllThree() {
        for action in [Rule.Action.select, .edit, .delete] {
            let pad = shown(F.a3, action, startup: false)
            let (kept, row) = Rule.afterUnlock(pad, refreshed: nil)
            XCTAssertEqual(kept, action)
            XCTAssertEqual(row, F.a3)
            let refreshed = F.rows([F.profile(3, id: "a3", pin: true, name: "Fresh")], F.tokenA)[0]
            let (kept2, row2) = Rule.afterUnlock(pad, refreshed: refreshed)
            XCTAssertEqual(kept2, action, "the original action, not a forced select")
            XCTAssertEqual(row2, refreshed)
        }
    }

    // MARK: - PinPromptSession driver

    private let listAState = Rule.ListState.loaded(token: PinFixture.tokenA, rows: PinFixture.listA)

    /// A session with the startup pad for A2 up (decided, then evaluated against A's loaded list).
    private func startupSession() -> PinPromptSession {
        var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
        session.unlock.apply(.decided(F.a2))
        let step = session.evaluate(session.inputs(list: listAState, isCurrentAccount: { _ in true },
                                                   identityRevision: 0, interactionBlocked: false))
        XCTAssertEqual(step, .present(F.a2))
        return session
    }

    private struct Record {
        var performed: [(Rule.Action, DisplayedProfile)] = []
        var errorShown = false
        mutating func apply(_ effect: Rule.AnswerEffect) {
            switch effect {
            case .perform(let action, let row): performed.append((action, row))
            case .showError: errorShown = true
            case .drop, .close: break
            }
        }
    }

    func testControlAVerifiedStartupPadSelects() throws {
        var session = startupSession()
        let asked = try XCTUnwrap(session.shown)
        var record = Record()
        record.apply(session.answer(.unlocked(refreshed: nil), asked: asked, accountCurrent: true, list: listAState))
        XCTAssertEqual(record.performed.count, 1)
        XCTAssertEqual(record.performed.first?.0, .select)
        XCTAssertEqual(record.performed.first?.1, F.a2)
        XCTAssertNil(session.shown)
        XCTAssertNil(session.unlock.target)
    }

    func testAccountChangeDismissThenAnswerPerformsNothing() throws {
        for answer in [Rule.Answer.unlocked(refreshed: nil), .wrong, .refused] {
            var session = startupSession()
            let asked = try XCTUnwrap(session.shown)
            // The identity moves to B: the evaluation dismisses the pad.
            XCTAssertEqual(session.evaluate(session.inputs(list: listAState, isCurrentAccount: { _ in false },
                                                           identityRevision: 1, interactionBlocked: false)), .dismissShown)
            XCTAssertNil(session.shown)
            var record = Record()
            let effect = session.answer(answer, asked: asked, accountCurrent: false, list: listAState)
            record.apply(effect)
            XCTAssertEqual(effect, .drop, "\(answer)")
            XCTAssertTrue(record.performed.isEmpty)
            XCTAssertFalse(record.errorShown)
        }
    }

    /// Round 2 #1: a callback during the empty-list transition (or an identity move to B).
    func testCallbackDuringTheEmptyListTransition() throws {
        let causes: [(Rule.ListState, Bool)] = [(.loaded(token: F.tokenA, rows: []), true), (listAState, false)]
        for (list, current) in causes {
            for answer in [Rule.Answer.unlocked(refreshed: nil), .wrong, .refused] {
                var session = startupSession()
                let asked = try XCTUnwrap(session.shown)
                XCTAssertEqual(session.evaluate(session.inputs(list: list, isCurrentAccount: { _ in current },
                                                               identityRevision: 1, interactionBlocked: false)),
                               .dismissShown)
                XCTAssertNil(session.shown)
                var record = Record()
                let effect = session.answer(answer, asked: asked, accountCurrent: current, list: list)
                record.apply(effect)
                XCTAssertEqual(effect, .drop)
                XCTAssertTrue(record.performed.isEmpty)
                XCTAssertFalse(record.errorShown)
                XCTAssertNil(session.unlock.target)
            }
        }
    }

    /// Round 3 #2: verified, then the identity or list changed, then the queued callback runs before any
    /// dismissal evaluation (the pad is still shown with the asked nonce).
    func testVerifiedThenChangedThenQueuedCallbackBeforeDismissal() throws {
        let causes: [(String, Rule.ListState, Bool)] = [
            ("identity moved to B", listAState, false),
            ("A2 replaced", .loaded(token: F.tokenA, rows: F.listAReplaced), true),
            ("A2 gone", .loaded(token: F.tokenA, rows: F.listAGone), true),
            ("empty list", .loaded(token: F.tokenA, rows: []), true),
            ("not loaded", .notLoaded, true),
            ("unlocked elsewhere", .loaded(token: F.tokenA, rows: F.listAUnlocked), true),
        ]
        for (name, list, current) in causes {
            for answer in [Rule.Answer.unlocked(refreshed: F.a2), .wrong, .refused] {
                var session = startupSession()
                let asked = try XCTUnwrap(session.shown)
                XCTAssertEqual(session.shown?.nonce, asked.nonce, "no evaluation ran yet")
                var record = Record()
                let effect = session.answer(answer, asked: asked, accountCurrent: current, list: list)
                record.apply(effect)
                XCTAssertEqual(effect, .drop, "\(name) \(answer)")
                XCTAssertTrue(record.performed.isEmpty, name)
                XCTAssertFalse(record.errorShown, "\(name): no wrong-PIN message")
                XCTAssertNil(session.shown, "\(name): the pad is dismissed")
                XCTAssertNil(session.unlock.target, "\(name): the startup target is dropped")
            }
        }
        // Control: nothing changed.
        var session = startupSession()
        let asked = try XCTUnwrap(session.shown)
        var record = Record()
        record.apply(session.answer(.unlocked(refreshed: F.a2), asked: asked, accountCurrent: true, list: listAState))
        XCTAssertEqual(record.performed.map { $0.0 }, [.select])
        XCTAssertEqual(record.performed.first?.1, F.a2)
    }

    func testAWrongPinKeepsThePadAndTheTarget() throws {
        var session = startupSession()
        let asked = try XCTUnwrap(session.shown)
        XCTAssertEqual(session.answer(.wrong, asked: asked, accountCurrent: true, list: listAState), .showError)
        XCTAssertEqual(session.shown, asked)
        XCTAssertEqual(session.unlock.target, F.a2)
    }

    func testARefusedCheckClosesAndClearsTheTarget() throws {
        var session = startupSession()
        let asked = try XCTUnwrap(session.shown)
        XCTAssertEqual(session.answer(.refused, asked: asked, accountCurrent: true, list: listAState), .close)
        XCTAssertNil(session.shown)
        XCTAssertNil(session.unlock.target)
    }

    func testCancelClosesAndClearsTheTargetAndNeverEnters() {
        var session = startupSession()
        session.cancel()
        XCTAssertNil(session.shown)
        XCTAssertNil(session.unlock.target)
        // The cleared target does not come back on the next evaluation.
        XCTAssertEqual(session.evaluate(session.inputs(list: listAState, isCurrentAccount: { _ in true },
                                                       identityRevision: 0, interactionBlocked: false)), .none)
        XCTAssertNil(session.shown)
    }

    /// Round 2 #2: a verified tapped prompt carries out its own action.
    func testTappedPromptsKeepTheirAction() throws {
        for action in [Rule.Action.edit, .delete, .select] {
            var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
            XCTAssertTrue(session.pick(F.a3, action: action))
            let asked = try XCTUnwrap(session.shown)
            XCTAssertFalse(asked.isStartup)
            var record = Record()
            record.apply(session.answer(.unlocked(refreshed: nil), asked: asked, accountCurrent: true, list: listAState))
            XCTAssertEqual(record.performed.map { $0.0 }, [action])
            XCTAssertEqual(record.performed.first?.1, F.a3)
        }
    }

    func testAPickClearsTheTargetAndAnOpenTileNeedsNoPrompt() {
        var session = PinPromptSession(shown: nil, unlock: StartupUnlock())
        session.unlock.apply(.decided(F.a2))
        XCTAssertFalse(session.pick(F.a1, action: .select), "no PIN: performed at once")
        XCTAssertNil(session.shown)
        XCTAssertNil(session.unlock.target)
        session.unlock.apply(.decided(F.a2))
        session.addTapped()
        XCTAssertNil(session.unlock.target)
    }

    func testAPresentedPromptHasAFreshNonceAndId() throws {
        let one = try XCTUnwrap(startupSession().shown)
        let two = try XCTUnwrap(startupSession().shown)
        XCTAssertNotEqual(one.nonce, two.nonce)
        XCTAssertNotEqual(one.id, two.id)
        XCTAssertTrue(one.id.hasPrefix("2-select-"))
    }

    // MARK: - exhaustive loop

    func testExhaustiveStepLoop() {
        let a2Locked: DisplayedProfile = F.a2
        let a1Open: DisplayedProfile = F.a1
        let b2Locked: DisplayedProfile = F.b2
        let targets: [(String, DisplayedProfile?)] = [("nil", nil), ("A-locked", a2Locked), ("A-unlocked", a1Open), ("B-locked", b2Locked)]
        let pads: [(String, Rule.ShownPrompt?)] = [("nil", nil), ("A2 valid", shown(F.a2)), ("A2 stale", shown(F.a2Stale))]
        let lists: [(String, Rule.ListState)] = [
            ("notLoaded", .notLoaded),
            ("A rows", .loaded(token: F.tokenA, rows: F.listA)),
            ("A empty", .loaded(token: F.tokenA, rows: [])),
            ("B rows", .loaded(token: F.tokenB, rows: F.listB)),
        ]
        var count = 0
        for (tName, target) in targets {
            for (pName, pad) in pads {
                for (lName, list) in lists {
                    for current in [true, false] {
                        for blocked in [true, false] {
                            count += 1
                            let label = "target \(tName), pad \(pName), list \(lName), current \(current), blocked \(blocked)"
                            let step = Rule.step(inputs(target: target, list: list, current: current, blocked: blocked, shown: pad))
                            if case .present(let row) = step {
                                XCTAssertNil(pad, label)
                                XCTAssertFalse(blocked, label)
                                XCTAssertTrue(row.profile.pinEnabled, label)
                                // A's target presents only on A's loaded rows; B's only on B's own list.
                                if tName == "A-locked" {
                                    XCTAssertEqual(lName, "A rows", label)
                                } else {
                                    XCTAssertEqual(tName, "B-locked", label)
                                    XCTAssertEqual(lName, "B rows", label)
                                }
                            }
                            if tName == "A-unlocked" { XCTAssertNotEqual(step, .present(a1Open), label) }
                            if let pad {
                                // A shown pad: never present, never touch the target.
                                let stale = pad.row.profile.id != F.a2.profile.id
                                let expected: Rule.Step
                                if !current { expected = .dismissShown }
                                else if lName == "notLoaded" { expected = .none }
                                else if lName == "A rows" { expected = stale ? .dismissShown : .none }
                                else { expected = .dismissShown } // empty list or another account
                                XCTAssertEqual(step, expected, label)
                            } else if target == nil {
                                XCTAssertEqual(step, .none, label)
                            } else if lName == "notLoaded" || blocked {
                                XCTAssertEqual(step, .wait, label)
                            } else if (tName == "A-locked" && lName == "A rows") || (tName == "B-locked" && lName == "B rows") {
                                XCTAssertEqual(step, .present(target!), label)
                            } else {
                                XCTAssertEqual(step, .dropTarget, label)
                            }
                        }
                    }
                }
            }
        }
        XCTAssertEqual(count, 4 * 3 * 4 * 2 * 2)
    }
}
