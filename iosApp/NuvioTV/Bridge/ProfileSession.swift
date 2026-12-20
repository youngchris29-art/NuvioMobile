import Foundation
import SharedCore

/// O1s S1: who an entered period belongs to: the entered identity's account, slot and epoch, plus the
/// displayed profile's id (a guest: the slot only, `profileId` nil; guest rows carry no stable id).
struct SessionKey: Equatable {
    let account: String
    let slot: Int32
    let epoch: Int64
    let profileId: String?

    static func account(_ key: AccountKey?) -> String { key?.storageKey() ?? "none" }
}

/// Why a session ended (the `[Identity] session end reason=` values).
enum SessionEndReason: String {
    case leave, signout, revoked, replaced, noDisplayed, otherAccount
}

/// O1s S2: a per-profile survivor the session starts, in order, and ends, in reverse order.
@MainActor
protocol SessionOwned: AnyObject {
    func sessionStarted(generation: Int)
    func sessionEnded()
}

/// O1s S1 to S3: one session per entered period, started in `enterProfile` and ended in
/// `leaveProfile`, nowhere else. Every late delivery checks `isCurrent` inside its hop, right before
/// its write, with the generation it captured when it was armed.
@MainActor
final class ProfileSession {
    private static var lastGeneration = 0
    /// The entered session's generation; 0 while none is entered.
    private(set) static var currentGeneration = 0

    static func isCurrent(_ generation: Int) -> Bool { generation != 0 && generation == currentGeneration }

    let key: SessionKey
    let generation: Int
    private let owned: [SessionOwned]

    init(key: SessionKey, owned: [SessionOwned]) {
        Self.lastGeneration += 1
        self.key = key
        self.generation = Self.lastGeneration
        self.owned = owned
    }

    func start() {
        Self.currentGeneration = generation
        for object in owned { object.sessionStarted(generation: generation) }
    }

    func end() {
        if Self.currentGeneration == generation { Self.currentGeneration = 0 }
        for object in owned.reversed() { object.sessionEnded() }
    }
}

/// O1s S4: the displayed-profile rule, asked by `ProfileFrameModel.publish` before a frame is assigned.
enum ProfileSessionRule {
    enum Verdict: Equatable {
        case keep
        /// The list carries no token: not a confirmed replacement (the session stays; logged).
        case unverified
        case end(SessionEndReason)
    }

    static func decide(session: SessionKey?, frame: CurrentProfileFrame?) -> Verdict {
        guard let session, let frame else { return .keep }
        guard let token = frame.state.listToken else { return .unverified }
        guard SessionKey.account(token.account) == session.account else { return .end(.otherAccount) }
        guard let shown = frame.displayed?.profile else { return .end(.noDisplayed) }
        let same = shown.profileIndex == session.slot && (session.profileId == nil || shown.id == session.profileId)
        return same ? .keep : .end(.replaced)
    }
}

/// O1s logging: the `[Identity] session …` lines (Swift stdout, visible on the box's console in
/// Debug). No title, URL, name or id; a slot and the profile's kind at most (O3a-log).
enum SessionLog {
    static func start(_ session: ProfileSession, via: String) {
        emit("start slot=\(session.key.slot) kind=\(session.key.profileId == nil ? "guest" : "server") gen=\(session.generation) via=\(via)")
    }
    static func end(_ session: ProfileSession, reason: SessionEndReason) { emit("end gen=\(session.generation) reason=\(reason.rawValue)") }
    static func mountRefused(_ reason: EntryAdmission.Reason) { emit("mount refused reason=\(reason.rawValue)") }
    static func unverified() { emit("unverified list (no token)") }
    static func dropLate(_ object: String) { emit("drop late \(object)") }
    private static func emit(_ line: String) { print("[Identity] session \(line)") }
}
