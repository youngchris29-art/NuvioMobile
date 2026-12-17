import SharedCore
import XCTest
@testable import NuvioTV

/// Scope identity W2 (spec 8.2 "Cover ownership", P13): one owner, one observable.
@MainActor
final class CoverOwnershipTests: XCTestCase {
    private var cover: FakeCover!
    private var root: FakeRoot!
    private var model: IdentityModel!
    private var sent: [Int64] = []

    override func setUp() async throws {
        cover = FakeCover()
        root = FakeRoot()
        model = IdentityModel(cover: cover, root: root)
        sent = []
        model.sendTeardown = { [weak self] in self?.sent.append($0) }
    }

    func testCoverFollowsLocalSelectAndTransitioningExactly() {
        let kinds: [TransitionKind?] = [nil, .profileselect, .activeprofiledelete, .slotremoved, .signout,
                                        .deleteaccount, .serverswitch, .accountwipe, .accountpublished]
        for kind in kinds {
            for local in [false, true] {
                let state = kind.map { IdentityFixture.draining($0) } ?? IdentityFixture.state()
                let expected: IdentityCoverKind?
                if local {
                    expected = .switching
                } else {
                    switch kind {
                    case .some(.profileselect), .some(.activeprofiledelete), .some(.slotremoved): expected = .switching
                    case .some(.signout), .some(.deleteaccount), .some(.serverswitch), .some(.accountwipe): expected = .signingOut
                    default: expected = nil
                    }
                }
                XCTAssertEqual(IdentityModel.coverKind(state: state, localSelectInFlight: local), expected,
                               "kind=\(String(describing: kind)) local=\(local)")
            }
        }
    }

    func testModelShowsAndHidesTheWindowWithItsInputs() {
        model.setState(IdentityFixture.state())
        XCTAssertFalse(model.coverVisible)
        model.localSelectInFlight = true
        XCTAssertTrue(model.coverVisible)
        XCTAssertTrue(cover.visible)
        model.localSelectInFlight = false
        XCTAssertFalse(cover.visible)
        model.setState(IdentityFixture.draining(.signout))
        XCTAssertEqual(model.coverKind, .signingOut)
        model.setState(IdentityFixture.state(account: AccountKeyNone.shared, epoch: 2))
        XCTAssertFalse(cover.visible)
    }

    /// B3a: a failed-closed switch publishes Open with the SAME epoch; the cover still hides.
    func testSameEpochOpenHidesTheCoverAndRecoversToRoot() {
        model.setState(IdentityFixture.draining(.profileselect, epoch: 4))
        XCTAssertTrue(cover.visible)
        model.setState(IdentityFixture.state(epoch: 4))
        XCTAssertFalse(cover.visible)
        XCTAssertEqual(root.recoveries, 1, "not entered: the picker must be the front screen")
    }

    func testNoRecoveryToRootWhileEntered() {
        model.isEntered = true
        model.setState(IdentityFixture.draining(.signout))
        model.setState(IdentityFixture.state(epoch: 2))
        XCTAssertEqual(root.recoveries, 0)
    }

    /// Review r2 #3: a failed server switch from Welcome keeps its screen (and its error).
    func testFailedServerSwitchKeepsItsScreen() {
        model.serverSwitchFailed = { true }
        model.setState(IdentityFixture.draining(.serverswitch))
        XCTAssertTrue(cover.visible)
        model.setState(IdentityFixture.state(account: AccountKeyNone.shared, epoch: 2))
        XCTAssertFalse(cover.visible)
        XCTAssertEqual(root.recoveries, 0)
    }

    func testSucceededServerSwitchAndSignOutDismiss() {
        model.serverSwitchFailed = { false }
        model.setState(IdentityFixture.draining(.serverswitch))
        model.setState(IdentityFixture.state(account: AccountKeyNone.shared, epoch: 2))
        XCTAssertEqual(root.recoveries, 1)
        model.serverSwitchFailed = { true } // a stale failure never keeps a sign-out's presentations
        model.setState(IdentityFixture.draining(.signout, epoch: 2))
        model.setState(IdentityFixture.state(account: AccountKeyNone.shared, epoch: 3))
        XCTAssertEqual(root.recoveries, 2)
    }

    func testAccountPublishedWindowHasNoCover() {
        model.setState(IdentityFixture.state(phase: IdentityPhaseClosed(from: IdentityEpoch(value: 1)), kind: .accountpublished))
        XCTAssertFalse(model.coverVisible)
        XCTAssertTrue(cover.shown.isEmpty)
    }

    func testRevokeIsFalseWhenTheCoverCannotShow() {
        cover.canShow = false
        XCTAssertFalse(model.revoke(IdentityFixture.draining(.profileselect)))
        XCTAssertTrue(model.revoke(IdentityFixture.state(phase: IdentityPhaseClosed(from: IdentityEpoch(value: 1)), kind: .accountpublished)),
                      "a kind without a cover never fails on the window")
    }

    func testRevokeRunsTheShellRevocationSynchronously() {
        var revoked: [IdentityState] = []
        model.onRevoke = { revoked.append($0) }
        let state = IdentityFixture.draining(.slotremoved)
        XCTAssertTrue(model.revoke(state))
        XCTAssertEqual(revoked.count, 1)
        XCTAssertTrue(cover.visible, "visible before revoke returns")
    }

    // MARK: Teardown acknowledgement (4.6, revision 8)

    func testTeardownWaitsForTheShellAndTheDeepLinkCover() {
        model.surfaceAppeared(.shell)
        model.surfaceAppeared(.deepLinkCover)
        _ = model.revoke(IdentityFixture.draining(.profileselect, transitionId: 11))
        model.surfaceDisappeared(.shell)
        XCTAssertEqual(sent, [])
        model.surfaceDisappeared(.deepLinkCover)
        XCTAssertEqual(sent, [11])
    }

    /// A theme `.id()` rebuild mounts the new shell before the old one disappears: still mounted.
    func testRebuildOverlapKeepsTheShellCounted() {
        model.surfaceAppeared(.shell)
        model.surfaceAppeared(.shell) // the incoming tree
        model.surfaceDisappeared(.shell) // the outgoing tree
        _ = model.revoke(IdentityFixture.draining(.slotremoved, transitionId: 13))
        let tick = expectation(description: "tick")
        DispatchQueue.main.async { tick.fulfill() }
        wait(for: [tick], timeout: 1)
        XCTAssertEqual(sent, [], "the shell is still mounted")
        model.surfaceDisappeared(.shell)
        XCTAssertEqual(sent, [13])
    }

    func testNothingMountedAcknowledgesAfterTheRevoke() {
        _ = model.revoke(IdentityFixture.draining(.profileselect, transitionId: 12))
        XCTAssertEqual(sent, [], "never inside the revoke")
        let done = expectation(description: "ack")
        DispatchQueue.main.async { done.fulfill() }
        wait(for: [done], timeout: 1)
        XCTAssertEqual(sent, [12])
    }

    func testWindowsAreNotAcknowledged() {
        _ = model.revoke(IdentityFixture.state(phase: IdentityPhaseClosed(from: IdentityEpoch(value: 1)), kind: .accountwipe, transitionId: 0))
        let done = expectation(description: "tick")
        DispatchQueue.main.async { done.fulfill() }
        wait(for: [done], timeout: 1)
        XCTAssertEqual(sent, [])
    }

    // MARK: Recovery (decision AA)

    func testFailedPublishShowsTheSplashThenWelcomeAfterTheRetries() async {
        var retries = 0
        let recovering = IdentityFixture.state(phase: IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), recovery: .failedpublish)
        model.retrySpacingNanoseconds = 1_000_000
        model.retryRecovery = { retries += 1 }
        model.currentStateForRetry = { recovering }
        model.setState(recovering)
        XCTAssertEqual(model.recoveryScreen, .splash)
        for _ in 0..<200 where model.recoveryScreen != .welcome {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertEqual(model.recoveryScreen, .welcome)
        XCTAssertEqual(retries, IdentityModel.maxRecoveryRetries)
    }

    /// Audit #7: a retry still awaiting when recovery cleared and came back never clears or
    /// restarts the newer loop: at most one retry runs at a time.
    func testASupersededRetryNeverStartsASecondLoop() async {
        let recovering = IdentityFixture.state(phase: IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), recovery: .failedpublish)
        let cleared = IdentityFixture.state(epoch: 2)
        var running = 0
        var maxRunning = 0
        var calls = 0
        model.retrySpacingNanoseconds = 1_000_000
        model.currentStateForRetry = { recovering }
        model.retryRecovery = { [weak self] in
            calls += 1
            running += 1
            maxRunning = max(maxRunning, running)
            if calls == 1 {
                // While the first retry runs: recovery clears, then fails again (a new loop).
                self?.model.setState(cleared)
                self?.model.setState(recovering)
            } else {
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
            running -= 1
        }
        model.setState(recovering)
        for _ in 0..<400 where model.recoveryScreen != .welcome {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertEqual(model.recoveryScreen, .welcome)
        XCTAssertEqual(maxRunning, 1, "one retry loop at a time")
    }

    func testFailedWipeGoesStraightToWelcomeAndApplyHasNoScreen() {
        model.setState(IdentityFixture.state(phase: IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), recovery: .failedwipe))
        XCTAssertEqual(model.recoveryScreen, .welcome)
        model.setState(IdentityFixture.state(phase: IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), recovery: .failedapply))
        XCTAssertEqual(model.recoveryScreen, .none)
        model.setState(IdentityFixture.state(epoch: 2))
        XCTAssertEqual(model.recoveryScreen, .none)
    }
}

/// Scope identity W2 (spec 8.0.3): the select sequence, one fake barrier per result.
@MainActor
final class SelectAndEnterSequenceTests: XCTestCase {
    private var cover: FakeCover!
    private var root: FakeRoot!
    private var model: IdentityModel!
    private var ports: FakeSelectPorts!

    override func setUp() async throws {
        cover = FakeCover()
        root = FakeRoot()
        model = IdentityModel(cover: cover, root: root)
        ports = FakeSelectPorts()
        ports.current = IdentityFixture.state(slot: 1, epoch: 1)
    }

    private func run(slot: Int32 = 2, bound: AccountToken? = IdentityFixture.token) async -> (entered: Bool, coverDuringEnter: Bool?) {
        var coverDuringEnter: Bool?
        var coverDuringSelect = false
        ports.duringSelect = { coverDuringSelect = self.cover.visible }
        let entered = await ProfilesViewModel.selectAndEnter(request: IdentityFixture.request(slot, bound), identity: model, ports: ports) { _, _ in
            coverDuringEnter = self.cover.visible
        }
        XCTAssertTrue(coverDuringSelect, "the cover shows at the tap")
        XCTAssertFalse(model.localSelectInFlight, "the flag is always cleared")
        XCTAssertFalse(cover.visible, "the cover always hides")
        return (entered, coverDuringEnter)
    }

    func testDoneEntersAndTheCoverHidesOnlyAfterEntry() async {
        let final = IdentityFixture.state(slot: 2, epoch: 2)
        ports.currentAfterSelect = final
        ports.result = { TransitionResultDone(final: final) }
        let outcome = await run()
        XCTAssertTrue(outcome.entered)
        XCTAssertEqual(outcome.coverDuringEnter, true, "entered while the cover was still up")
        XCTAssertEqual(root.recoveries, 0, "recoverToRoot never runs after a successful select")
        XCTAssertEqual(ports.syncs, [2])
    }

    private func assertNotEntered(file: StaticString = #filePath, line: UInt = #line) async {
        let outcome = await run()
        XCTAssertFalse(outcome.entered, file: file, line: line)
        XCTAssertNil(outcome.coverDuringEnter, file: file, line: line)
        XCTAssertEqual(root.recoveries, 1, "the picker becomes the front screen once", file: file, line: line)
        XCTAssertEqual(ports.syncs, [], file: file, line: line)
    }

    func testPreempted() async {
        ports.result = { TransitionResultPreempted(final: IdentityFixture.state(slot: 1, epoch: 1), rejection: nil) }
        await assertNotEntered()
    }

    func testFailed() async {
        ports.result = { TransitionResultFailed(error: "teardown unconfirmed", final: IdentityFixture.state(slot: 1, epoch: 1)) }
        await assertNotEntered()
    }

    func testThrow() async {
        ports.result = { throw NSError(domain: "kotlin", code: 2) }
        await assertNotEntered()
    }

    func testStaleFinal() async {
        let final = IdentityFixture.state(slot: 2, epoch: 2)
        ports.currentAfterSelect = IdentityFixture.state(slot: 3, epoch: 3) // a later transition completed
        ports.result = { TransitionResultDone(final: final) }
        await assertNotEntered()
    }

    func testDoneUnderAnotherAccount() async {
        let final = IdentityFixture.state(account: IdentityFixture.other, slot: 2, epoch: 2)
        ports.currentAfterSelect = final
        ports.result = { TransitionResultDone(final: final) }
        await assertNotEntered()
    }

    func testRequested() async {
        ports.result = { TransitionResultRequested.shared }
        await assertNotEntered()
        XCTAssertEqual(ports.impossible.count, 1)
    }

    /// An account restore's gate can turn .main while its window (still naming None) is closing:
    /// auto-enter is bound to the restored account (the auth state's), so it waits and enters.
    func testTapDuringAClosingWindowReadsTheAccountAfterIt() async {
        let restored = IdentityFixture.state(slot: 1, epoch: 1)
        ports.current = IdentityFixture.state(account: AccountKeyNone.shared, phase: IdentityPhaseClosed(from: IdentityEpoch(value: 0)),
                                              kind: .accountpublished)
        let ports = self.ports!
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 150_000_000)
            ports.current = restored
        }
        let final = IdentityFixture.state(slot: 2, epoch: 2)
        ports.currentAfterSelect = final
        ports.result = { TransitionResultDone(final: final) }
        let outcome = await run()
        XCTAssertTrue(outcome.entered)
    }

    /// Review r1 #4: a tap on A's profile as a transition to B starts never selects in B.
    func testTapUnderAnotherAccountGoesBackToThePicker() async {
        ports.current = IdentityFixture.state(account: IdentityFixture.guest, phase: IdentityPhaseClosed(from: IdentityEpoch(value: 1)),
                                              kind: .accountpublished)
        let ports = self.ports!
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 150_000_000)
            ports.current = IdentityFixture.state(account: IdentityFixture.other, slot: 1, epoch: 2)
        }
        var selected = false
        ports.result = { selected = true; return TransitionResultRequested.shared }
        let entered = await ProfilesViewModel.selectAndEnter(request: IdentityFixture.request(2, IdentityFixture.token), identity: model, ports: ports) { _, _ in }
        XCTAssertFalse(entered)
        XCTAssertFalse(selected, "the barrier must not be asked to select in B")
        XCTAssertEqual(root.recoveries, 1)
        XCTAssertFalse(cover.visible)
    }

    /** Rule G: a barrier rejection (the account changed or the slot left the list) is not entered. */
    func testAdmissionRejectionGoesBackToThePicker() async {
        ports.result = { TransitionResultPreempted(final: IdentityFixture.state(slot: 1, epoch: 1), rejection: .slotgone) }
        let outcome = await run()
        XCTAssertFalse(outcome.entered)
        XCTAssertEqual(root.recoveries, 1)
        XCTAssertEqual(ports.requests.first?.slot, 2)
        XCTAssertEqual(ports.requests.first?.origin, .pickertap)
    }

    func testUnboundTapNeverSelects() async {
        var selected = false
        ports.result = { selected = true; return TransitionResultRequested.shared }
        let entered = await ProfilesViewModel.selectAndEnter(request: IdentityFixture.request(2, nil), identity: model, ports: ports) { _, _ in }
        XCTAssertFalse(entered)
        XCTAssertFalse(selected)
    }

    /// Review r2 #1: after a failed apply the picker's retry reaches the barrier and enters (B20a).
    func testTapAfterAFailedApplyReachesTheBarrierAndEnters() async {
        ports.current = IdentityFixture.state(slot: 2, epoch: 1, phase: IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), recovery: .failedapply)
        let bound: AccountToken? = IdentityFixture.token // the list (stamped before the failed apply) is still current
        let final = IdentityFixture.state(slot: 3, epoch: 2)
        ports.currentAfterSelect = final
        var selected = false
        ports.result = { selected = true; return TransitionResultDone(final: final) }
        let outcome = await run(slot: 3, bound: bound)
        XCTAssertTrue(selected)
        XCTAssertTrue(outcome.entered)
    }

    func testFailBeforeBeginKnob() async {
        ports.failBeforeBegin = true
        ports.result = { XCTFail("the barrier must not be called"); return TransitionResultRequested.shared }
        ports.duringSelect = {}
        let entered = await ProfilesViewModel.selectAndEnter(request: IdentityFixture.request(2, IdentityFixture.token), identity: model, ports: ports) { _, _ in }
        XCTAssertFalse(entered)
        XCTAssertEqual(root.recoveries, 1)
        XCTAssertFalse(cover.visible)
    }
}

/// Scope identity W2 review r1 #4: every case of the tap binding.
final class TapBindingRuleTests: XCTestCase {
    private static func recovery(_ reason: RecoveryReason) -> (IdentityPhase, RecoveryReason?) {
        (IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), reason)
    }

    /// Every phase (Open, Recovery × reason, the three holding phases) × account × binding.
    func testEveryCase() {
        let phases: [(IdentityPhase, RecoveryReason?, TapPhase)] = [
            (IdentityPhaseOpen.shared, nil, .open),
            (IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), .failedapply, .failedApply),
            (IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), .failedpublish, .recoveryNotSelectable),
            (IdentityPhaseRecovery(from: IdentityEpoch(value: 1)), .failedwipe, .recoveryNotSelectable),
            (IdentityPhaseClosed(from: IdentityEpoch(value: 1)), nil, .holding),
            (IdentityPhaseDraining(from: IdentityEpoch(value: 1)), nil, .holding),
            (IdentityPhaseApplying(from: IdentityEpoch(value: 1)), nil, .holding),
        ]
        for bound in [nil, "guest:g", "account:b"] as [String?] {
            for account in [IdentityFixture.guest, IdentityFixture.other, AccountKeyNone.shared] as [AccountKey] {
                for (phase, reason, tapPhase) in phases {
                    let state = IdentityFixture.state(account: account, phase: phase, recovery: reason)
                    XCTAssertEqual(TapPhase.of(state), tapPhase)
                    let key = account.storageKey() ?? "none"
                    let expected: TapBinding
                    if bound == nil { expected = .backToPicker }
                    else {
                        switch tapPhase {
                        case .holding: expected = .wait
                        case .recoveryNotSelectable: expected = .backToPicker
                        case .open, .failedApply: expected = key == bound ? .proceed : .backToPicker
                        }
                    }
                    XCTAssertEqual(TapBindingRule.decide(bound: bound, current: state), expected, "\(String(describing: bound)) \(key) \(tapPhase)")
                    let picker: String? = (tapPhase == .open || tapPhase == .failedApply) ? key : nil
                    XCTAssertEqual(TapBindingRule.pickerBinding(state), picker)
                }
            }
            XCTAssertEqual(TapBindingRule.decide(bound: bound, current: nil), bound == nil ? .backToPicker : .wait)
        }
        XCTAssertNil(TapBindingRule.pickerBinding(nil))
    }
}

/// Review r2 #3: the cover exit's dismissal.
final class CoverExitRuleTests: XCTestCase {
    func testEveryCase() {
        let kinds: [TransitionKind?] = [nil, .profileselect, .activeprofiledelete, .slotremoved, .signout, .deleteaccount, .serverswitch, .accountwipe]
        for kind in kinds {
            for failed in [false, true] {
                for entered in [false, true] {
                    let expected = !entered && !(kind == .serverswitch && failed)
                    XCTAssertEqual(CoverExitRule.dismissPresented(endedKind: kind, serverSwitchFailed: failed, entered: entered), expected,
                                   "\(String(describing: kind)) failed=\(failed) entered=\(entered)")
                }
            }
        }
    }
}

/// Scope identity W2 (spec 4.6): the revoker runs its body on main before returning.
final class IdentityRevokerTests: XCTestCase {
    func testOffMainCallBlocksUntilTheMainThreadBodyRan() {
        var order: [String] = []
        let lock = NSLock()
        let revoker = IdentityRevokerImpl { _ in
            lock.lock(); order.append(Thread.isMainThread ? "body on main" : "body off main"); lock.unlock()
            return true
        }
        let done = expectation(description: "revoked")
        DispatchQueue.global().async {
            let result = revoker.revoke(state: IdentityFixture.draining(.profileselect))
            lock.lock(); order.append("returned \(result)"); lock.unlock()
            done.fulfill()
        }
        wait(for: [done], timeout: 2)
        XCTAssertEqual(order, ["body on main", "returned true"])
    }

    @MainActor
    func testOnMainCallRunsInline() {
        var ran = false
        let revoker = IdentityRevokerImpl { _ in ran = true; return true }
        XCTAssertTrue(revoker.revoke(state: IdentityFixture.draining(.signout)))
        XCTAssertTrue(ran)
    }

    @MainActor
    func testNoSceneReturnsFalse() {
        let cover = FakeCover()
        cover.canShow = false
        let model = IdentityModel(cover: cover, root: FakeRoot())
        let revoker = IdentityRevokerImpl { model.revoke($0) }
        XCTAssertFalse(revoker.revoke(state: IdentityFixture.draining(.profileselect)))
    }
}

/// Review r8 #2: the editor's authorisation (the row as opened) against the live rows and its own PIN result.
final class EditorAuthorisationRuleTests: XCTestCase {
    private let tokenA = AccountToken(account: AccountKeyAccount(userId: "a"), authSerial: 1)
    private let tokenB = AccountToken(account: AccountKeyAccount(userId: "b"), authSerial: 2)

    private func profile(_ slot: Int32, id: String, pin: Bool = false, name: String = "P") -> NuvioProfile {
        NuvioProfile(id: id, userId: "u", profileIndex: slot, name: name, avatarColorHex: "#E53935",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: pin, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    private func rows(_ profiles: [NuvioProfile], _ token: AccountToken) -> [DisplayedProfile] {
        ProfileState(profiles: profiles, activeProfile: nil, isLoaded: true, hasEverSelectedProfile: false,
                     rememberLastProfileEnabled: false, listToken: token, activeRowRevision: 0).displayed
    }

    private typealias Rule = EditorAuthorisationRule

    func testEveryCase() {
        let opened = rows([profile(1, id: "a1"), profile(2, id: "a2")], tokenA)[1]
        let same = rows([profile(1, id: "a1"), profile(2, id: "a2", name: "Renamed")], tokenA)
        let locked = rows([profile(1, id: "a1"), profile(2, id: "a2", pin: true)], tokenA)
        let replaced = rows([profile(1, id: "a1"), profile(2, id: "a9")], tokenA)
        let gone = rows([profile(1, id: "a1")], tokenA)
        let otherAccount = rows([profile(1, id: "b1"), profile(2, id: "b2")], tokenB)
        let restamped = rows([profile(1, id: "a1"), profile(2, id: "a2")],
                             AccountToken(account: AccountKeyAccount(userId: "a"), authSerial: 3))
        for own in [Rule.OwnPinOperation.none, .failed] {
            XCTAssertEqual(Rule.decide(authorised: opened, live: same, own: own), .keep, "renamed elsewhere: same row, same lock")
            XCTAssertEqual(Rule.decide(authorised: opened, live: locked, own: own), .dismiss, "locked elsewhere: never adopted")
            XCTAssertEqual(Rule.decide(authorised: opened, live: replaced, own: own), .dismiss)
            XCTAssertEqual(Rule.decide(authorised: opened, live: gone, own: own), .dismiss)
            XCTAssertEqual(Rule.decide(authorised: opened, live: otherAccount, own: own), .dismiss)
            XCTAssertEqual(Rule.decide(authorised: opened, live: restamped, own: own), .dismiss)
        }
        // The editor's own PIN set: its refresh lands while the operation is in flight (kept), then
        // the operation's returned row becomes the authorisation.
        XCTAssertEqual(Rule.decide(authorised: opened, live: locked, own: .inFlight), .keep)
        XCTAssertEqual(Rule.decide(authorised: opened, live: locked, own: .succeeded(locked[1])), .update(locked[1]))
        XCTAssertEqual(Rule.decide(authorised: locked[1], live: locked, own: .none), .keep, "after the update, the locked row is the editor's")
        // Succeeded but not adoptable (replaced meanwhile, or the refresh failed): the editor closes.
        XCTAssertEqual(Rule.decide(authorised: opened, live: replaced, own: .succeeded(nil)), .dismiss)
        // Succeeded with the row unchanged (a PIN change keeps the lock on).
        XCTAssertEqual(Rule.decide(authorised: locked[1], live: locked, own: .succeeded(locked[1])), .keep)
    }
}
