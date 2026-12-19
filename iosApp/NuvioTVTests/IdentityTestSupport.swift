import Foundation
import SharedCore
@testable import NuvioTV

/// Builders and fakes shared by the scope-identity W2 tests.
enum IdentityFixture {
    static let guest: AccountKey = AccountKeyGuest(guestId: "g")
    static let other: AccountKey = AccountKeyAccount(userId: "b")
    static let token = AccountToken(account: guest, authSerial: 1)

    /// A request as a displayed row would build it (nil token: an unbound row, no request).
    static func request(_ slot: Int32, _ token: AccountToken?) -> SelectRequest? {
        token.map { SelectRequest(slot: slot, displayedUnder: $0, origin: .pickertap, row: profile(slot)) }
    }

    /// A guest row (blank id, as guest rows are rebuilt).
    static func profile(_ slot: Int32, id: String = "") -> NuvioProfile {
        NuvioProfile(id: id, userId: "", profileIndex: slot, name: "P\(slot)", avatarColorHex: "#1E88E5",
                     avatarId: nil, avatarUrl: nil, usesPrimaryAddons: false, usesPrimaryPlugins: false,
                     pinEnabled: false, pinLockedUntil: nil, createdAt: "", updatedAt: "")
    }

    /// O1s: a stamped guest list of slots 1 to 3 with `active` selected (what admission reads).
    static func profiles(active: Int32?, token: AccountToken? = token) -> ProfileState {
        ProfileState(profiles: [profile(1), profile(2), profile(3)], activeProfile: active.map { profile($0) }, isLoaded: true,
                     hasEverSelectedProfile: true, rememberLastProfileEnabled: false, listToken: token, activeRowRevision: 0)
    }

    static func state(account: AccountKey = guest,
                      slot: Int32 = 1,
                      epoch: Int64 = 1,
                      phase: IdentityPhase = IdentityPhaseOpen.shared,
                      kind: TransitionKind? = nil,
                      transitionId: Int64 = 0,
                      recovery: RecoveryReason? = nil,
                      releases: Int64 = 0) -> IdentityState {
        IdentityState(scope: IdentityScope(account: account, slot: slot),
                      epoch: IdentityEpoch(value: epoch),
                      phase: phase,
                      kind: kind,
                      transitionId: transitionId,
                      recovery: recovery,
                      releases: releases)
    }

    static func draining(_ kind: TransitionKind, epoch: Int64 = 1, slot: Int32 = 1, transitionId: Int64 = 7,
                         account: AccountKey = guest) -> IdentityState {
        state(account: account, slot: slot, epoch: epoch, phase: IdentityPhaseDraining(from: IdentityEpoch(value: epoch)),
              kind: kind, transitionId: transitionId)
    }
}

@MainActor
final class FakeCover: IdentityCoverPresenting {
    var canShow = true
    private(set) var shown: [IdentityCoverKind] = []
    private(set) var hides = 0
    private(set) var visible = false

    func show(_ kind: IdentityCoverKind) -> Bool {
        guard canShow else { return false }
        shown.append(kind)
        visible = true
        return true
    }

    func hide() {
        hides += 1
        visible = false
    }
}

@MainActor
final class FakeRoot: IdentityRootRecovering {
    private(set) var recoveries = 0
    func recoverToRoot() { recoveries += 1 }
}

@MainActor
final class FakeSelectPorts: ProfileSelectPorts {
    var result: () throws -> TransitionResult = { throw NSError(domain: "test", code: 1) }
    var current: IdentityState?
    /// What `currentState()` returns once the select returned (a later transition, say).
    var currentAfterSelect: IdentityState?
    var duringSelect: () -> Void = {}
    private(set) var syncs: [Int32] = []
    private(set) var impossible: [String] = []
    var failBeforeBegin = false

    private(set) var requests: [SelectRequest] = []

    func select(request: SelectRequest) async throws -> TransitionResult {
        requests.append(request)
        duringSelect()
        if let after = currentAfterSelect { current = after }
        return try result()
    }

    func currentState() -> IdentityState? { current }
    var duringStartSync: () -> Void = {}
    func startSync(slot: Int32) { syncs.append(slot); duringStartSync() }

    /// O1s: by default a stamped list whose active row is the current identity's slot.
    var profiles: (() -> ProfileState)?
    private(set) var stopSyncs = 0
    private(set) var resyncs = 0
    func profileState() -> ProfileState { profiles?() ?? IdentityFixture.profiles(active: current?.scope.slot) }
    func stopSync() { stopSyncs += 1 }
    func resyncFrame() { resyncs += 1 }
    func reportImpossible(_ message: String) { impossible.append(message) }
}
