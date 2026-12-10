import XCTest

/// Stage review r1 P2-2: the pure decisions of the one size teardown (`FixtureSizeRestore`), keyed by
/// the captured slot. No app launch: these run in the UI-test bundle because the helper lives there.
final class FixtureSizeRestoreDecisionTests: XCTestCase {
    func testPlanAcceptsAnUnlockedSlotWithASize() {
        XCTAssertEqual(FixtureSizeRestore.plan(probe: ["slot": "2", "sp": "18", "pin": "0"]), .accept(slot: 2, sp: 18))
        XCTAssertEqual(FixtureSizeRestore.plan(probe: ["slot": "1", "sp": "40", "pin": "0"]), .accept(slot: 1, sp: 40))
        XCTAssertEqual(FixtureSizeRestore.plan(probe: ["slot": "5", "sp": "12", "pin": "0"]), .accept(slot: 5, sp: 12))
    }

    func testPlanRefusesWhatCannotBeRestored() {
        for probe in [["sp": "18", "pin": "0"], ["slot": "1", "pin": "0"], ["slot": "0", "sp": "18", "pin": "0"],
                      ["slot": "x", "sp": "18", "pin": "0"], ["slot": "1", "sp": "11", "pin": "0"],
                      ["slot": "1", "sp": "41", "pin": "0"], [:]] {
            guard case .refuse = FixtureSizeRestore.plan(probe: probe) else { return XCTFail("accepted \(probe)") }
        }
    }

    /// Stage review r2 P2: a PIN-protected slot is refused before any write, naming the slot and the PIN.
    func testPlanRefusesAPinProtectedSlotBeforeAnyWrite() {
        let plan = FixtureSizeRestore.plan(probe: ["slot": "2", "sp": "18", "pin": "1"])
        guard case let .refuse(reason) = plan else { return XCTFail("a PIN-protected slot was accepted: \(plan)") }
        XCTAssertTrue(reason.contains("slot 2") && reason.contains("PIN"), reason)
    }

    /// Unknown PIN state (no field, `?` for a slot the profile list lacks, anything else) is refused:
    /// nothing proves teardown can enter the tile, and a refusal writes nothing.
    func testPlanRefusesAnUnknownPinStateAndAMissingSlot() {
        for pin in [nil, "?", "", "yes"] as [String?] {
            var probe = ["slot": "1", "sp": "18"]
            probe["pin"] = pin
            guard case let .refuse(reason) = FixtureSizeRestore.plan(probe: probe) else {
                return XCTFail("accepted pin=\(pin ?? "absent")")
            }
            XCTAssertTrue(reason.contains("slot 1") && reason.contains("unknown"), reason)
        }
        XCTAssertTrue(FixtureSizeRestore.waitsForPinState(["slot": "1", "sp": "18", "pin": "?"]), "the list may still load")
        XCTAssertTrue(FixtureSizeRestore.waitsForPinState(["slot": "1", "sp": "18"]))
        XCTAssertFalse(FixtureSizeRestore.waitsForPinState(["slot": "1", "sp": "18", "pin": "1"]), "a PIN is final")
        XCTAssertFalse(FixtureSizeRestore.waitsForPinState(["slot": "1", "sp": "18", "pin": "0"]))
        XCTAssertFalse(FixtureSizeRestore.waitsForPinState([:]), "no probe yet is the plan's own refusal")
    }

    /// The finding: slot 1 was captured while "Chris" is slot 2. The teardown enters slot 1's tile,
    /// whatever the other tiles are named, and never another slot's.
    func testTheTeardownEntersTheCapturedSlotsOwnTile() {
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [1, 2], slot: 1, entered: false), .enter)
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [1, 2], slot: 2, entered: false), .enter)
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [2, 3], slot: 1, entered: false), .slotNotOnPicker)
    }

    func testTheTeardownWaitsForThePickerAndForTheOutcome() {
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [], slot: 1, entered: false), .wait, "no picker yet")
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [1, 2], slot: 1, entered: true), .wait, "already selected")
        XCTAssertEqual(FixtureSizeRestore.step(restore: nil, tiles: [2], slot: 1, entered: true), .wait,
                       "after the Select the picker is leaving, not missing the slot")
        XCTAssertEqual(FixtureSizeRestore.step(restore: "pending", tiles: [], slot: 1, entered: true), .wait)
        for outcome in ["restored", "refused", "failed"] {
            XCTAssertEqual(FixtureSizeRestore.step(restore: outcome, tiles: [], slot: 1, entered: true), .done, outcome)
        }
        XCTAssertEqual(FixtureSizeRestore.step(restore: "restored", tiles: [], slot: 1, entered: false), .done,
                       "a launch that skipped the picker is judged on the app's own slot check")
    }

    func testOnlyARestoreOfTheWantedSlotAndSizePasses() {
        XCTAssertNil(FixtureSizeRestore.failure(["restore": "restored", "slot": "1", "sp": "18"], sp: 18, slot: 1))
        let bad: [[String: String]] = [
            ["restore": "restored", "slot": "2", "sp": "18"],
            ["restore": "restored", "slot": "1", "sp": "19"],
            ["restore": "refused", "active": "2", "wanted": "1"],
            ["restore": "refused", "active": "1", "transition": "1"],
            ["restore": "failed", "slot": "1", "wanted": "18", "read": "-"],
            ["restore": "noslot", "wanted": "1"],
            [:],
        ]
        for f in bad { XCTAssertNotNil(FixtureSizeRestore.failure(f, sp: 18, slot: 1), "\(f)") }
    }

    /// S5-fix review r1 P2: the snapshot of every field Reset writes besides the size, read from the
    /// probe whole or not at all.
    func testTheStyleSnapshotIsReadWholeOrNotAtAll() {
        let probe = ["bg": "80112233", "tc": "ffffff00", "bold": "1", "ol": "0", "oc": "ff0000ff", "ow": "4", "off": "150"]
        let snap = FixtureSizeRestore.StyleSnapshot(background: "80112233", textColor: "FFFFFF00", bold: true, outline: false,
                                                    outlineColor: "FF0000FF", outlineWidth: 4, bottomOffset: 150)
        XCTAssertEqual(FixtureSizeRestore.styleSnapshot(probe: probe), snap)
        for key in ["bg", "tc", "bold", "ol", "oc", "ow", "off"] {
            var missing = probe
            missing[key] = nil
            XCTAssertNil(FixtureSizeRestore.styleSnapshot(probe: missing), "without \(key)")
        }
        for (key, bad) in [("bg", "-"), ("bg", "8011223"), ("tc", "GG000000"), ("bold", "2"), ("ol", "-"),
                           ("oc", "-"), ("ow", "-1"), ("ow", "x"), ("off", "1001")] {
            var wrong = probe
            wrong[key] = bad
            XCTAssertNil(FixtureSizeRestore.styleSnapshot(probe: wrong), "\(key)=\(bad)")
        }
        XCTAssertEqual(snap.launchArguments, ["-debug.subtitleBackgroundRestoreARGB", "80112233",
                                              "-debug.subtitleTextColorRestoreARGB", "FFFFFF00",
                                              "-debug.subtitleBoldRestore", "1", "-debug.subtitleOutlineRestore", "0",
                                              "-debug.subtitleOutlineColorRestoreARGB", "FF0000FF",
                                              "-debug.subtitleOutlineWidthRestore", "4", "-debug.subtitleBottomOffsetRestore", "150"])
    }

    /// The restore passes only when every snapshot field reads back as captured, with the size.
    func testTheStyleRestoreIsJudgedOnEveryField() {
        let snap = FixtureSizeRestore.StyleSnapshot(background: "00000000", textColor: "FFFFFF00", bold: true, outline: false)
        let ok = ["restore": "restored", "slot": "1", "sp": "18", "bg": "00000000", "tc": "FFFFFF00", "bold": "1", "ol": "0",
                  "oc": "FF000000", "ow": "2", "off": "20"]
        XCTAssertNil(FixtureSizeRestore.failure(ok, sp: 18, slot: 1, style: snap))
        XCTAssertNil(FixtureSizeRestore.failure(["restore": "restored", "slot": "1", "sp": "18"], sp: 18, slot: 1),
                     "scope .size: the style fields are not judged")
        for (key, other) in [("bg", "80000000"), ("tc", "FFFFFFFF"), ("bold", "0"), ("ol", "1"),
                             ("oc", "FF0000FF"), ("ow", "4"), ("off", "150")] {
            var f = ok
            f[key] = other
            let why = FixtureSizeRestore.failure(f, sp: 18, slot: 1, style: snap)
            XCTAssertNotNil(why, key)
            XCTAssertTrue(why?.contains(key + "=") == true, why ?? "")
            f[key] = nil
            XCTAssertNotNil(FixtureSizeRestore.failure(f, sp: 18, slot: 1, style: snap), "\(key) absent")
        }
        var wrongSize = ok
        wrongSize["sp"] = "19"
        XCTAssertNotNil(FixtureSizeRestore.failure(wrongSize, sp: 18, slot: 1, style: snap))
    }

    /// A `.style` leg waits for the style to reach the probe; a `.size` leg does not.
    func testAStyleLegWaitsForTheStyleFields() {
        let noStyle = ["slot": "1", "sp": "18", "pin": "0", "bg": "-", "tc": "-", "bold": "-", "ol": "-"]
        XCTAssertTrue(FixtureSizeRestore.waits(noStyle, scope: .style))
        XCTAssertFalse(FixtureSizeRestore.waits(noStyle, scope: .size))
        var full = noStyle
        full.merge(["bg": "00000000", "tc": "FFFFFFFF", "bold": "0", "ol": "1", "oc": "FF000000", "ow": "2", "off": "20"]) { $1 }
        XCTAssertFalse(FixtureSizeRestore.waits(full, scope: .style))
        full["pin"] = "?"
        XCTAssertTrue(FixtureSizeRestore.waits(full, scope: .style), "the PIN state still decides")
    }

    /// S5-fix review r2: what `register` does with its probe. A `.style` leg without the whole
    /// snapshot writes nothing; a `.size` leg carries no snapshot; the plan's refusal comes first.
    func testRegistrationRefusesAStyleLegWithoutTheWholeSnapshot() {
        let base = ["slot": "1", "sp": "18", "pin": "0"]
        var full = base
        full.merge(["bg": "00000000", "tc": "FFFFFFFF", "bold": "0", "ol": "1", "oc": "FF000000", "ow": "2", "off": "20"]) { $1 }
        XCTAssertEqual(FixtureSizeRestore.registration(probe: full, scope: .style),
                       .accept(slot: 1, sp: 18, style: .init(background: "00000000", textColor: "FFFFFFFF", bold: false, outline: true)))
        XCTAssertEqual(FixtureSizeRestore.registration(probe: full, scope: .size), .accept(slot: 1, sp: 18, style: nil))
        for missing in ["bg", "tc", "bold", "ol", "oc", "ow", "off"] {
            var p = full
            p[missing] = "-"
            guard case let .refuse(reason) = FixtureSizeRestore.registration(probe: p, scope: .style) else {
                return XCTFail("a style leg without \(missing) was accepted")
            }
            XCTAssertTrue(reason.hasPrefix("no style write"), reason)
            XCTAssertEqual(FixtureSizeRestore.registration(probe: p, scope: .size), .accept(slot: 1, sp: 18, style: nil))
        }
        var locked = full
        locked["pin"] = "1"
        guard case let .refuse(reason) = FixtureSizeRestore.registration(probe: locked, scope: .style) else {
            return XCTFail("a PIN-protected slot was accepted")
        }
        XCTAssertTrue(reason.hasPrefix("no size write"), reason)
    }

    /// S5-fix review r3: a leg measures only once its probe shows the seeded style whole, on the slot
    /// the seed went to; every field that differs (or is absent) is named.
    func testTheSeedIsReadBackWhole() {
        let known = FixtureSizeRestore.KnownStyle.measuring
        var probe = ["slot": "1", "sp": "18", "pin": "0"]
        probe.merge(known.snapshot.fields) { $1 }
        XCTAssertNil(FixtureSizeRestore.seedFailure(probe, known: known, slot: 1))
        XCTAssertNotNil(FixtureSizeRestore.seedFailure(probe, known: known, slot: 2), "read on another slot")
        var size = probe
        size["sp"] = "24"
        XCTAssertNotNil(FixtureSizeRestore.seedFailure(size, known: known, slot: 1), "another size")
        for (key, other) in [("bg", "80000000"), ("tc", "FF00FF00"), ("bold", "1"), ("ol", "0"),
                             ("oc", "FF0000FF"), ("ow", "4"), ("off", "150")] {
            var p = probe
            p[key] = other
            let why = FixtureSizeRestore.seedFailure(p, known: known, slot: 1)
            XCTAssertTrue(why?.hasPrefix(key + "=") == true, "\(key): \(why ?? "accepted")")
            p[key] = nil
            XCTAssertNotNil(FixtureSizeRestore.seedFailure(p, known: known, slot: 1), "\(key) absent")
        }
        XCTAssertEqual(known.snapshot.fields, ["bg": "00000000", "tc": "FFFFFFFF", "bold": "0", "ol": "1",
                                               "oc": "FF000000", "ow": "2", "off": "20"], "the measuring style is the app's default")
    }
}
