import XCTest
import SharedCore
@testable import NuvioTV

/// O1s entry admission (D5, D6, M6): rows E1 to E8 (with E7b) at both stages, exhaustively, against an oracle of the
/// E table written over the abstract inputs.
final class EntryAdmissionTests: XCTestCase {
    enum Stage: CaseIterable { case beforeSync, afterSync }
    enum Identity: CaseIterable { case openAndCurrent, notOpen, otherSlot, otherTapAccount, notCurrent }
    enum Token: CaseIterable { case none, sameAccount, otherAccount }
    enum Listed: CaseIterable { case none, sameId, otherId, blankId }
    enum Active: CaseIterable { case none, slotSameId, slotOtherId, otherSlot }
    enum Tapped: CaseIterable { case sameId, otherId, noRow }
    enum Kind: CaseIterable { case signedIn, guest }

    private static let slot: Int32 = 1
    private static let epoch: Int64 = 3
    private static let stranger: AccountKey = AccountKeyAccount(userId: "x")

    private func account(_ kind: Kind) -> AccountKey {
        kind == .signedIn ? AccountKeyAccount(userId: "u") : AccountKeyGuest(guestId: "g")
    }

    private func row(_ slot: Int32, _ id: String) -> NuvioProfile { ProfileSessionRuleTests.profile(slot: slot, id: id) }

    private func input(_ stage: Stage, _ identity: Identity, _ token: Token, _ listed: Listed, _ active: Active,
                       _ tapped: Tapped, _ kind: Kind) -> EntryAdmission.Input {
        let acct = account(kind)
        let phase: IdentityPhase = identity == .notOpen ? IdentityPhaseClosed(from: IdentityEpoch(value: Self.epoch)) : IdentityPhaseOpen.shared
        let final = IdentityFixture.state(account: acct, slot: identity == .otherSlot ? 2 : Self.slot, epoch: Self.epoch, phase: phase)
        let current = identity == .notCurrent ? IdentityFixture.state(account: acct, slot: Self.slot, epoch: Self.epoch + 1) : final
        var rows = [row(2, "b")]
        switch listed {
        case .none: break
        case .sameId: rows.insert(row(Self.slot, "p"), at: 0)
        case .otherId: rows.insert(row(Self.slot, "q"), at: 0)
        case .blankId: rows.insert(row(Self.slot, ""), at: 0)
        }
        let activeRow: NuvioProfile? = switch active {
        case .none: nil
        case .slotSameId: row(Self.slot, "p")
        case .slotOtherId: row(Self.slot, "q")
        case .otherSlot: row(2, "b")
        }
        let listToken: AccountToken? = switch token {
        case .none: nil
        case .sameAccount: AccountToken(account: acct, authSerial: 1)
        case .otherAccount: AccountToken(account: Self.stranger, authSerial: 1)
        }
        let profiles = ProfileState(profiles: rows, activeProfile: activeRow, isLoaded: true, hasEverSelectedProfile: true,
                                    rememberLastProfileEnabled: false, listToken: listToken, activeRowRevision: 0)
        return EntryAdmission.Input(stage: stage == .beforeSync ? .beforeSync : .afterSync, final: final, current: current,
                                    tapSlot: Self.slot, tapAccount: identity == .otherTapAccount ? Self.stranger : acct,
                                    tappedProfileId: tapped == .noRow ? nil : (tapped == .sameId ? "p" : "q"), profiles: profiles)
    }

    /// The E table over the abstract inputs.
    private func oracle(_ stage: Stage, _ identity: Identity, _ token: Token, _ listed: Listed, _ active: Active,
                        _ tapped: Tapped, _ kind: Kind) -> EntryAdmission.Verdict {
        let cleanup: EntryAdmission.Cleanup = stage == .afterSync ? .stopSync : .none
        func refuse(_ reason: EntryAdmission.Reason) -> EntryAdmission.Verdict { .refuse(reason, cleanup) }
        guard identity == .openAndCurrent else { return refuse(.identityMoved) } // E1
        guard token != .none else { return refuse(.unstamped) } // E2
        guard token == .sameAccount else { return refuse(.otherAccount) } // E3
        guard listed != .none else { return refuse(.noRow) } // E4
        guard active == .slotSameId || active == .slotOtherId else { return refuse(.notActive) } // E5
        let listedId: String = switch listed { case .sameId: "p"; case .otherId: "q"; default: "" }
        let activeId = active == .slotSameId ? "p" : "q"
        if kind == .signedIn, listedId.isEmpty || listedId != activeId { return refuse(.replaced) } // E6
        guard tapped != .noRow else { return refuse(.noTappedRow) } // E7, guests included
        let tappedId = tapped == .sameId ? "p" : "q"
        if kind == .signedIn, tappedId != listedId { return refuse(.replaced) } // E7b
        let accountKey = kind == .signedIn ? "account:u" : "guest:g"
        return .admit(SessionKey(account: accountKey, slot: Self.slot, epoch: Self.epoch,
                                 profileId: kind == .signedIn ? listedId : nil)) // E8
    }

    func testEveryCombinationMatchesTheETable() {
        var admitted = 0, total = 0
        for stage in Stage.allCases { for identity in Identity.allCases { for token in Token.allCases {
            for listed in Listed.allCases { for active in Active.allCases { for tapped in Tapped.allCases {
                for kind in Kind.allCases {
                    let verdict = EntryAdmission.decide(input(stage, identity, token, listed, active, tapped, kind))
                    XCTAssertEqual(verdict, oracle(stage, identity, token, listed, active, tapped, kind),
                                   "\(stage) \(identity) token=\(token) listed=\(listed) active=\(active) tapped=\(tapped) \(kind)")
                    total += 1
                    if case .admit = verdict { admitted += 1 }
                }
            } } }
        } } }
        XCTAssertEqual(total, 2 * 5 * 3 * 4 * 4 * 3 * 2)
        XCTAssertGreaterThan(admitted, 0, "the table admits something")
    }

    func testEveryRefusalAfterSyncStopsSyncAndNoneBeforeDoes() {
        for identity in Identity.allCases { for token in Token.allCases { for listed in Listed.allCases {
            for active in Active.allCases { for kind in Kind.allCases {
                if case .refuse(_, let cleanup) = EntryAdmission.decide(input(.beforeSync, identity, token, listed, active, .otherId, kind)) {
                    XCTAssertEqual(cleanup, .none)
                }
                if case .refuse(_, let cleanup) = EntryAdmission.decide(input(.afterSync, identity, token, listed, active, .otherId, kind)) {
                    XCTAssertEqual(cleanup, .stopSync)
                }
            } }
        } } }
    }

    /// D6: the list moved ahead of the reload (the slot's listed row is a new profile, the active row
    /// still the old one) is refused, whatever was tapped.
    func testAListReplacedBeforeTheReloadIsRefused() {
        for tapped in Tapped.allCases {
            XCTAssertEqual(EntryAdmission.decide(input(.beforeSync, .openAndCurrent, .sameAccount, .otherId, .slotSameId, tapped, .signedIn)),
                           .refuse(.replaced, .none))
        }
    }

    /// Identity spec revision 55 (the release rule): a B3a return between the select's final state and the tap
    /// keeps the epoch and scope but is a new public value (`releases`), so E1 refuses it as identityMoved;
    /// it only ever refuses more, never admits more, and the user taps again.
    func testAB3aReturnBetweenTheSelectAndTheTapRefusesAsIdentityMoved() {
        let admitted = input(.beforeSync, .openAndCurrent, .sameAccount, .sameId, .slotSameId, .sameId, .signedIn)
        guard case .admit = EntryAdmission.decide(admitted) else { return XCTFail("the unmoved input was not admitted") }
        let returned = IdentityFixture.state(account: account(.signedIn), slot: Self.slot, epoch: Self.epoch,
                                             releases: admitted.final.releases + 1)
        let moved = EntryAdmission.Input(stage: admitted.stage, final: admitted.final, current: returned, tapSlot: admitted.tapSlot,
                                         tapAccount: admitted.tapAccount, tappedProfileId: admitted.tappedProfileId,
                                         profiles: admitted.profiles)
        XCTAssertEqual(EntryAdmission.decide(moved), .refuse(.identityMoved, .none), "an Open value equal but for releases was admitted")
    }

    /// M6 (E7): a request without its tapped row is refused on every account, with its own reason.
    func testANilTappedRowIsRefusedOnEveryAccount() {
        for kind in Kind.allCases {
            XCTAssertEqual(EntryAdmission.decide(input(.beforeSync, .openAndCurrent, .sameAccount, .sameId, .slotSameId, .noRow, kind)),
                           .refuse(.noTappedRow, .none), "\(kind)")
            XCTAssertEqual(EntryAdmission.decide(input(.afterSync, .openAndCurrent, .sameAccount, .sameId, .slotSameId, .noRow, kind)),
                           .refuse(.noTappedRow, .stopSync), "\(kind)")
        }
    }
}
