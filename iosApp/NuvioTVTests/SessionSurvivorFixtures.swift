import XCTest
import SharedCore
@testable import NuvioTV

/// O1s W5: a session key and the sessions the survivor tests start and end by hand (`owned: []`;
/// each test drives the object's own `sessionStarted` / `sessionEnded` where it needs them).
@MainActor
enum SessionFixtures {
    static func session(_ slot: Int32 = 1, profile: String = "p") -> ProfileSession {
        ProfileSession(key: SessionKey(account: "a", slot: slot, epoch: 1, profileId: profile), owned: [])
    }
}
