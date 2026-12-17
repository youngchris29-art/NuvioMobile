import XCTest
import SharedCore
@testable import NuvioTV

/// O1s S-T1: the displayed-profile rule (S4) over every session x frame combination.
final class ProfileSessionRuleTests: XCTestCase {
    private static let signedIn: AccountKey = AccountKeyAccount(userId: "u")
    private static let guest: AccountKey = AccountKeyGuest(guestId: "g")
    private static let stranger: AccountKey = AccountKeyAccount(userId: "x")

    static func profile(slot: Int32, id: String, name: String = "P") -> NuvioProfile {
        NuvioProfile(id: id, userId: "u", profileIndex: slot, name: name, avatarColorHex: "#E53935",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: false, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    private static let emptyView = WatchView(ref: nil, seq: 0, progress: WatchProgressUiState(
        source: .nuvioSync, entries: [], hiddenContentIds: [], hasLoadedRemoteProgress: true), baseMode: false)

    enum Session: CaseIterable { case none, signedIn, guest }
    enum Frame: CaseIterable { case none, sameId, otherIdInSlot, otherSlot, noActiveProfile, otherAccount, noListToken, editedRow }

    private func key(_ session: Session) -> SessionKey? {
        switch session {
        case .none: return nil
        case .signedIn: return SessionKey(account: "account:u", slot: 1, epoch: 1, profileId: "a")
        case .guest: return SessionKey(account: "guest:g", slot: 1, epoch: 1, profileId: nil)
        }
    }

    private func frame(_ kind: Frame, account: AccountKey) -> CurrentProfileFrame? {
        let a = Self.profile(slot: 1, id: "a"), b = Self.profile(slot: 2, id: "b")
        var rows = [a, b], active: NuvioProfile? = a, tokenAccount: AccountKey? = account
        switch kind {
        case .none: return nil
        case .sameId: break
        case .otherIdInSlot: let a2 = Self.profile(slot: 1, id: "a2"); rows = [a2, b]; active = a2
        case .otherSlot: active = b
        case .noActiveProfile: active = nil
        case .otherAccount: tokenAccount = Self.stranger
        case .noListToken: tokenAccount = nil
        case .editedRow: let edited = Self.profile(slot: 1, id: "a", name: "Renamed"); rows = [edited, b]; active = edited
        }
        let state = ProfileState(profiles: rows, activeProfile: active, isLoaded: true, hasEverSelectedProfile: true,
                                 rememberLastProfileEnabled: false,
                                 listToken: tokenAccount.map { AccountToken(account: $0, authSerial: 1) }, activeRowRevision: 0)
        return CurrentProfileFrame(state: state, view: Self.emptyView,
                                   displayedOf: { s in s.activeProfile.flatMap { s.displayedRow(slot: $0.profileIndex) } })
    }

    private func expected(_ session: Session, _ frame: Frame) -> ProfileSessionRule.Verdict {
        if session == .none || frame == .none { return .keep }
        switch frame {
        case .noListToken: return .unverified
        case .otherAccount: return .end(.otherAccount)
        case .noActiveProfile: return .end(.noDisplayed)
        case .otherSlot: return .end(.replaced)
        // A guest is matched by slot only (the S4 limit: guest rows have no stable id).
        case .otherIdInSlot: return session == .guest ? .keep : .end(.replaced)
        case .sameId, .editedRow, .none: return .keep
        }
    }

    func testEverySessionTimesEveryFrame() {
        for session in Session.allCases {
            let account = session == .guest ? Self.guest : Self.signedIn
            for kind in Frame.allCases {
                XCTAssertEqual(ProfileSessionRule.decide(session: key(session), frame: frame(kind, account: account)),
                               expected(session, kind), "session=\(session) frame=\(kind)")
            }
        }
    }

    func testAGuestFrameOfASignedInAccountEndsTheGuestSession() {
        XCTAssertEqual(ProfileSessionRule.decide(session: key(.guest), frame: frame(.sameId, account: Self.signedIn)),
                       .end(.otherAccount))
    }

    @MainActor
    func testTheGenerationIsCurrentOnlyBetweenStartAndEnd() {
        let first = ProfileSession(key: key(.signedIn)!, owned: [])
        XCTAssertFalse(ProfileSession.isCurrent(first.generation))
        first.start()
        XCTAssertTrue(ProfileSession.isCurrent(first.generation))
        first.end()
        XCTAssertFalse(ProfileSession.isCurrent(first.generation))
        XCTAssertFalse(ProfileSession.isCurrent(0), "0 means no session")
        let second = ProfileSession(key: key(.signedIn)!, owned: [])
        XCTAssertGreaterThan(second.generation, first.generation)
        second.start()
        XCTAssertFalse(ProfileSession.isCurrent(first.generation), "an earlier session's generation never comes back")
        second.end()
    }
}
