import Foundation
import SharedCore

/// O1s entry admission (D5, D6, M6): whether `selectAndEnter` may mount the shell for `final`, decided
/// from one synchronous read of the profile state. Called twice, before and after the sync start;
/// a refusal after it carries `stopSync`.
enum EntryAdmission {
    enum Stage { case beforeSync, afterSync }
    enum Reason: String { case identityMoved, unstamped, otherAccount, noRow, notActive, replaced, noTappedRow }
    enum Cleanup { case none, stopSync }
    enum Verdict: Equatable {
        case admit(SessionKey)
        case refuse(Reason, Cleanup)
    }

    struct Input {
        let stage: Stage
        let final: IdentityState
        let current: IdentityState?
        let tapSlot: Int32
        let tapAccount: AccountKey?
        /// The tapped row's profile id (the remembered row's at auto-enter); nil: the request carried no row.
        let tappedProfileId: String?
        /// One read of `ProfileRepository.state`, in the same main-thread turn as `current`.
        let profiles: ProfileState
    }

    /// Rows E1 to E8 (with E7b), first match wins.
    static func decide(_ input: Input) -> Verdict {
        let final = input.final
        let slot = final.scope.slot
        let refuse = { (reason: Reason) in Verdict.refuse(reason, input.stage == .afterSync ? .stopSync : .none) }
        if !(final.phase is IdentityPhaseOpen) || slot != input.tapSlot
            || !IdentityValues.same(final.scope.account, input.tapAccount) || !IdentityValues.same(final, input.current) {
            return refuse(.identityMoved) // E1
        }
        guard let token = input.profiles.listToken else { return refuse(.unstamped) } // E2
        guard IdentityValues.same(token.account, final.scope.account) else { return refuse(.otherAccount) } // E3
        guard let listed = input.profiles.profiles.first(where: { $0.profileIndex == slot }) else { return refuse(.noRow) } // E4
        guard let active = input.profiles.activeProfile, active.profileIndex == slot else { return refuse(.notActive) } // E5
        let signedIn = final.scope.account is AccountKeyAccount
        if signedIn && (listed.id.isEmpty || listed.id != active.id) { return refuse(.replaced) } // E6
        guard let tapped = input.tappedProfileId else { return refuse(.noTappedRow) } // E7, every account
        if signedIn && tapped != listed.id { return refuse(.replaced) } // E7b
        return .admit(SessionKey(account: SessionKey.account(final.scope.account), slot: slot, // E8
                                 epoch: final.epoch.value, profileId: signedIn ? listed.id : nil))
    }
}
