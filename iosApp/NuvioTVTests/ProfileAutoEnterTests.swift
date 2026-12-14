import XCTest
@testable import NuvioTV

/// FEAT-65 (Steven, beta.19-rc3 follow-up 2026-10-08): "Open Last Profile at Launch". The rule is
/// upstream's `rememberedStartupProfile` (composeApp `App.kt`) plus tvOS's once-per-process latch.
/// 9f (upstream 1749b49d52): three-way, so a PIN profile opens its PIN pad instead of the plain picker.
final class ProfileAutoEnterTests: XCTestCase {

    private func decide(enabled: Bool = true,
                        everSelected: Bool = true,
                        exists: Bool = true,
                        pin: Bool = false,
                        fired: Bool = false) -> ProfileAutoEnter.Outcome {
        ProfileAutoEnter.decision(enabled: enabled, everSelected: everSelected, activeProfileExists: exists,
                                  pinEnabled: pin, alreadyFiredThisLaunch: fired)
    }

    func testEntersTheRememberedProfileWhenEveryTermHolds() {
        XCTAssertEqual(decide(), .enter)
    }

    func testOffByDefaultMeansThePicker() {
        XCTAssertEqual(decide(enabled: false), .none)
        XCTAssertEqual(decide(enabled: false, pin: true), .none)
    }

    func testNeverSelectedBeforeMeansThePicker() {
        XCTAssertEqual(decide(everSelected: false), .none)
        XCTAssertEqual(decide(everSelected: false, pin: true), .none)
    }

    func testAMissingStoredProfileMeansThePicker() {
        XCTAssertEqual(decide(exists: false), .none)
        XCTAssertEqual(decide(exists: false, pin: true), .none)
    }

    /// 9f: a PIN profile opens its PIN pad; it is never entered without the PIN.
    func testAPinProfileNeverEnters() {
        XCTAssertEqual(decide(pin: true), .unlock, "the picker opens the remembered profile's PIN pad")
    }

    func testFiresAtMostOncePerProcess() {
        XCTAssertEqual(decide(fired: true), .none, "Switch Profile and sign-out → sign-in must show the picker")
        XCTAssertEqual(decide(pin: true, fired: true), .none)
    }

    /// The whole table (32 combinations): exactly one `.enter` (T,T,T,F,F), exactly one `.unlock`
    /// (T,T,T,T,F), and no combination with a PIN enters.
    func testExactlyOneEnterAndOneUnlock() {
        var enters: [[Bool]] = []
        var unlocks: [[Bool]] = []
        var total = 0
        for enabled in [false, true] {
            for ever in [false, true] {
                for exists in [false, true] {
                    for pin in [false, true] {
                        for fired in [false, true] {
                            total += 1
                            let outcome = decide(enabled: enabled, everSelected: ever, exists: exists, pin: pin, fired: fired)
                            switch outcome {
                            case .enter: enters.append([enabled, ever, exists, pin, fired])
                            case .unlock: unlocks.append([enabled, ever, exists, pin, fired])
                            case .none: break
                            }
                            if pin { XCTAssertNotEqual(outcome, .enter, "a PIN profile must never auto-enter") }
                        }
                    }
                }
            }
        }
        XCTAssertEqual(total, 32)
        XCTAssertEqual(enters, [[true, true, true, false, false]])
        XCTAssertEqual(unlocks, [[true, true, true, true, false]])
    }

    func testDebugKeyName() {
        XCTAssertEqual(ProfileAutoEnter.debugKey, "debug.rememberLastProfile")
    }

    func testDebugOverrideReadsOnlyWhenPresent() throws {
        let suite = "ProfileAutoEnterTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        XCTAssertNil(ProfileAutoEnter.debugEnabledOverride(defaults), "absent: the stored flag decides")
        defaults.set(true, forKey: ProfileAutoEnter.debugKey)
        #if DEBUG
        XCTAssertEqual(ProfileAutoEnter.debugEnabledOverride(defaults), true)
        defaults.set(false, forKey: ProfileAutoEnter.debugKey)
        XCTAssertEqual(ProfileAutoEnter.debugEnabledOverride(defaults), false)
        #else
        XCTAssertNil(ProfileAutoEnter.debugEnabledOverride(defaults))
        #endif
    }
}
