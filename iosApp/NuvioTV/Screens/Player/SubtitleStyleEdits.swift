import Combine
import SharedCore
import SwiftUI

/// Spec S5 6.1: the one call shape for every subtitle style press, from the Settings page today and
/// from the in-player Style view later. Each press reads the repository's CURRENT published style at
/// the moment it runs (never a copy a view model cached earlier, which is updated asynchronously and
/// can lag a pull's reload), reduces it through the shared pure `SubtitleStyleReducer`, and writes with
/// today's `setSubtitleStyle` only when the result differs. Main thread only, like every caller.
///
/// `setSubtitleStyle`, `PlayerSettingsRepository` and `PlayerSettingsStorage` are unchanged by this
/// stage (spec 6.3).
@MainActor
enum SubtitleStyleEdits {
    /// Applies one press to the active profile's subtitle style.
    static func apply(_ edit: SubtitleStyleEdit) {
        let repo = PlayerSettingsRepository.shared
        apply(
            edit,
            read: {
                repo.ensureLoaded()
                return (repo.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle
            },
            write: { repo.setSubtitleStyle(style: $0) }
        )
    }

    /// The seam behind `apply(_:)`: `read` is called once, when the press runs; `write` is called
    /// at most once, and only with a style that differs from what `read` returned. Returns the
    /// written style, or nil when nothing was written (no style loaded, or the press changed nothing,
    /// such as "+" at the largest size).
    @discardableResult
    static func apply(
        _ edit: SubtitleStyleEdit,
        read: () -> SubtitleStyleState?,
        write: (SubtitleStyleState) -> Void
    ) -> SubtitleStyleState? {
        guard let current = read() else { return nil }
        let next = SubtitleStyleReducer.shared.reduce(style: current, edit: edit)
        guard next != current else { return nil }
        write(next)
        return next
    }
}

#if DEBUG
/// UI-leg teardown only (S5 W4 r1 P2-1, replacing the player-launched restore of B2 r2): puts the
/// stored subtitle size of ONE named profile slot back, with no player and no media fixture.
///
/// The size legs capture `slot=` and `sp=` from their probe before their first write; teardown
/// relaunches with `-debug.subtitleSizeRestoreSp <sp> -debug.subtitleSizeRestoreSlot <slot>`
/// (argument domain, that launch only) and enters that slot's own picker tile (`profile.tile.<slot>`,
/// stage review r1 P2-2; never a profile by name). When the
/// entered shell first appears (`ContentView` → `SubtitleSizeRestoreHook`), the identity barrier has
/// already opened on that profile and its repository fan-out (player settings included) has run, so
/// `ActiveProfileProvider.activeProfileId` is the slot every profile-scoped key resolves to. The size
/// is written through `SubtitleStyleEdits.apply` (the active profile's own path, no new storage) only
/// when that slot is the requested one and no profile transition is in flight; otherwise nothing is
/// written. The requested style snapshot goes through the same decision (`plan`): a refusal writes
/// neither. The result is on `debug_subtitleSizeRestoreProbe`. Never switches profile.
@MainActor
final class SubtitleSizeRestore: ObservableObject {
    static let shared = SubtitleSizeRestore()

    enum Outcome: Equatable {
        case restored(slot: Int, sp: Int)
        case refused(active: Int, wanted: Int)
        case busy(active: Int)
        case failed(slot: Int, wanted: Int, read: Int?)

        var probeText: String {
            switch self {
            case let .restored(slot, sp): return "restore=restored slot=\(slot) sp=\(sp)"
            case let .refused(active, wanted): return "restore=refused active=\(active) wanted=\(wanted)"
            case let .busy(active): return "restore=refused active=\(active) transition=1"
            case let .failed(slot, wanted, read): return "restore=failed slot=\(slot) wanted=\(wanted) read=\(read.map(String.init) ?? "-")"
            }
        }
    }

    /// The request from this launch's arguments, or nil when there is none.
    static var request: (sp: Int32, slot: Int)? { parseRequest(defaults: UserDefaults.standard) }

    /// Pure over `d`: both `debug.subtitleSizeRestoreSp` and `debug.subtitleSizeRestoreSlot`, as numbers.
    nonisolated static func parseRequest(defaults d: UserDefaults) -> (sp: Int32, slot: Int)? {
        guard let sp = d.string(forKey: "debug.subtitleSizeRestoreSp").flatMap({ Int32($0) }),
              let slot = d.string(forKey: "debug.subtitleSizeRestoreSlot").flatMap({ Int($0) }) else { return nil }
        return (sp, slot)
    }

    /// S5-fix review r1 P2 / r3: the other fields Reset to Default writes, and the rest the players draw
    /// a caption from, put back (or seeded) with the size as one snapshot:
    /// `-debug.subtitleBackgroundRestoreARGB <AARRGGBB>`, `-debug.subtitleTextColorRestoreARGB
    /// <AARRGGBB>`, `-debug.subtitleBoldRestore 0|1`, `-debug.subtitleOutlineRestore 0|1`,
    /// `-debug.subtitleOutlineColorRestoreARGB <AARRGGBB>`, `-debug.subtitleOutlineWidthRestore <n>`,
    /// `-debug.subtitleBottomOffsetRestore <n>`. Each is optional; a leg's snapshot sends all seven.
    static var styleRequest: SubtitleStyleRestoreRequest {
        SubtitleStyleRestoreRequest(defaults: UserDefaults.standard)
    }

    /// What one restore launch does. S5-fix review r2 P3: one decision for the size AND the style
    /// snapshot, so a refusal writes neither.
    enum Plan: Equatable {
        /// Nothing is written; the outcome names why.
        case refuse(Outcome)
        /// Write the size, then the style snapshot when one was requested (nil: none).
        case write(sp: Int32, style: SubtitleStyleRestoreRequest?)
    }

    /// Pure: the whole restore for this launch, decided before any write.
    nonisolated static func plan(activeSlot: Int, transitioning: Bool, wantedSlot: Int, sp: Int32,
                                 style: SubtitleStyleRestoreRequest) -> Plan {
        if let refusal = decide(activeSlot: activeSlot, transitioning: transitioning, wantedSlot: wantedSlot) {
            return .refuse(refusal)
        }
        return .write(sp: sp, style: style.isEmpty ? nil : style)
    }

    /// Pure: may the size be written now? Only on the requested slot, outside a profile transition.
    nonisolated static func decide(activeSlot: Int, transitioning: Bool, wantedSlot: Int) -> Outcome? {
        if activeSlot != wantedSlot { return .refused(active: activeSlot, wanted: wantedSlot) }
        if transitioning { return .busy(active: activeSlot) }
        return nil
    }

    @Published private(set) var outcome: Outcome?
    /// The stored style fields after a requested style restore (`SubtitleStyleSnapshotText.fields`); nil
    /// when none was requested.
    @Published private(set) var styleRead: String?
    private var ran = false

    func runIfRequested() {
        guard !ran, let request = Self.request else { return }
        ran = true
        let active = Int(ActiveProfileProvider.shared.activeProfileId)
        let transitioning = (ActiveProfileProvider.shared.transition.value_ as? ProfileTransition)?.changing ?? false
        switch Self.plan(activeSlot: active, transitioning: transitioning, wantedSlot: request.slot,
                         sp: request.sp, style: Self.styleRequest) {
        case let .refuse(refusal):
            outcome = refusal
        case let .write(sp, styleRequest):
            let repo = PlayerSettingsRepository.shared
            SubtitleStyleEdits.apply(SubtitleStyleEdit.SetSize(sp: sp))
            let read = (repo.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle.fontSizeSp
            outcome = read == sp ? .restored(slot: active, sp: Int(sp))
                                 : .failed(slot: active, wanted: Int(sp), read: read.map(Int.init))
            if let styleRequest {
                // One write of the whole snapshot, on the same slot check as the size.
                if let current = (repo.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle {
                    let next = styleRequest.applied(to: current)
                    if next != current { repo.setSubtitleStyle(style: next) }
                }
                let style = (repo.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle
                styleRead = style.map(SubtitleStyleSnapshotText.fields)
            }
        }
        print("[SubtitleSizeRestore] \(outcome?.probeText ?? "-")")
    }
}

/// Attached to the entered shell in DEBUG builds: runs the restore once and, when one was requested,
/// draws `debug_subtitleSizeRestoreProbe` (readable without the player).
struct SubtitleSizeRestoreHook: ViewModifier {
    @ObservedObject private var restore = SubtitleSizeRestore.shared

    func body(content: Content) -> some View {
        content
            .onAppear { restore.runIfRequested() }
            .overlay(alignment: .topLeading) {
                if SubtitleSizeRestore.request != nil {
                    Text(verbatim: (restore.outcome?.probeText ?? "restore=pending")
                         + (restore.styleRead.map { " " + $0 } ?? ""))
                        .font(.system(size: 8))
                        .opacity(0.011)
                        .allowsHitTesting(false)
                        .accessibilityIdentifier("debug_subtitleSizeRestoreProbe")
                }
            }
    }
}

/// Stage review r2 P2: the `pin=` field of the two size probes (`debug_subtitlePreviewProbe`,
/// `debug_subtitleStyleProbe`), so a UI leg learns before its first size write whether its teardown
/// can enter the active slot through the picker. A PIN-protected tile opens the PIN prompt and never
/// reaches Home, so `FixtureSizeRestore.plan` refuses it (and an unknown state) up front. DEBUG
/// probe text only: nothing a viewer or VoiceOver user meets changes.
nonisolated enum SubtitleSizeRestorePin {
    /// Pure: "1" when the slot's profile has a PIN, "0" when it has none, "?" when the profile list
    /// has no profile with that slot (not loaded yet, or gone).
    static func field(slot: Int, pins: [Int: Bool]) -> String {
        guard let pin = pins[slot] else { return "?" }
        return pin ? "1" : "0"
    }

    /// The active slot's field, from `ProfileRepository`'s current list.
    @MainActor static var active: String {
        let profiles = (ProfileRepository.shared.state.value_ as? ProfileState)?.profiles ?? []
        var pins: [Int: Bool] = [:]
        for p in profiles { pins[Int(p.profileIndex)] = p.pinEnabled }
        return field(slot: Int(ActiveProfileProvider.shared.activeProfileId), pins: pins)
    }
}

/// S5-fix review r1 P2: the snapshot of the stored fields Reset to Default writes besides the size
/// (background, text colour, bold, outline), as a teardown restore asks for it. Pure.
nonisolated struct SubtitleStyleRestoreRequest: Equatable {
    var background: Int64?
    var textColor: Int64?
    var bold: Bool?
    var outline: Bool?
    /// S5-fix review r3: the rest of what the players draw a caption from (the outline's colour and
    /// width, and the bottom offset that places it: mpv `sub-pos`, Aether's bottom padding).
    var outlineColor: Int64?
    var outlineWidth: Int32?
    var bottomOffset: Int32?

    static let backgroundKey = "debug.subtitleBackgroundRestoreARGB"
    static let textColorKey = "debug.subtitleTextColorRestoreARGB"
    static let boldKey = "debug.subtitleBoldRestore"
    static let outlineKey = "debug.subtitleOutlineRestore"
    static let outlineColorKey = "debug.subtitleOutlineColorRestoreARGB"
    static let outlineWidthKey = "debug.subtitleOutlineWidthRestore"
    static let bottomOffsetKey = "debug.subtitleBottomOffsetRestore"

    init(background: Int64? = nil, textColor: Int64? = nil, bold: Bool? = nil, outline: Bool? = nil,
         outlineColor: Int64? = nil, outlineWidth: Int32? = nil, bottomOffset: Int32? = nil) {
        self.background = background
        self.textColor = textColor
        self.bold = bold
        self.outline = outline
        self.outlineColor = outlineColor
        self.outlineWidth = outlineWidth
        self.bottomOffset = bottomOffset
    }

    init(defaults: UserDefaults) {
        self.init(background: defaults.string(forKey: Self.backgroundKey).flatMap(Self.argb),
                  textColor: defaults.string(forKey: Self.textColorKey).flatMap(Self.argb),
                  bold: defaults.string(forKey: Self.boldKey).flatMap(Self.flag),
                  outline: defaults.string(forKey: Self.outlineKey).flatMap(Self.flag),
                  outlineColor: defaults.string(forKey: Self.outlineColorKey).flatMap(Self.argb),
                  outlineWidth: defaults.string(forKey: Self.outlineWidthKey).flatMap(Self.count),
                  bottomOffset: defaults.string(forKey: Self.bottomOffsetKey).flatMap(Self.count))
    }

    var isEmpty: Bool {
        background == nil && textColor == nil && bold == nil && outline == nil
            && outlineColor == nil && outlineWidth == nil && bottomOffset == nil
    }

    /// `AARRGGBB` (8 hex digits) → the unsigned 32-bit value; nil otherwise.
    static func argb(_ text: String) -> Int64? {
        guard text.count == 8, let v = UInt32(text, radix: 16) else { return nil }
        return Int64(v)
    }

    /// A whole number 0…1000 (outline width, bottom offset); nil otherwise.
    static func count(_ text: String) -> Int32? {
        guard let v = Int32(text), (0...1000).contains(v) else { return nil }
        return v
    }

    static func flag(_ text: String) -> Bool? {
        switch text { case "1": return true; case "0": return false; default: return nil }
    }

    /// `style` with the requested fields; a colour already stored (same low 32 bits, signed or not)
    /// keeps the stored number. Everything else is kept.
    func applied(to style: SubtitleStyleState) -> SubtitleStyleState {
        func keep(_ current: Int64, _ wanted: Int64?) -> Int64 {
            guard let wanted else { return current }
            return (current & 0xFFFF_FFFF) == (wanted & 0xFFFF_FFFF) ? current : wanted
        }
        return style.doCopy(textColor: keep(style.textColor, textColor),
                            backgroundColor: keep(style.backgroundColor, background),
                            outlineColor: keep(style.outlineColor, outlineColor), outlineEnabled: outline ?? style.outlineEnabled,
                            outlineWidth: outlineWidth ?? style.outlineWidth, bold: bold ?? style.bold, fontSizeSp: style.fontSizeSp,
                            bottomOffset: bottomOffset ?? style.bottomOffset, stripSdh: style.stripSdh,
                            useForcedSubtitles: style.useForcedSubtitles,
                            showOnlyPreferredLanguages: style.showOnlyPreferredLanguages)
    }
}

/// The probe text for those fields: `bg=AARRGGBB tc=AARRGGBB bold=0|1 ol=0|1 oc=AARRGGBB ow=<n> off=<n>`
/// (colours: low 32 bits, upper case).
nonisolated enum SubtitleStyleSnapshotText {
    static func hex(_ argb: Int64) -> String { String(format: "%08X", UInt32(truncatingIfNeeded: argb)) }

    static func fields(_ style: SubtitleStyleState) -> String {
        "bg=\(hex(style.backgroundColor)) tc=\(hex(style.textColor)) bold=\(style.bold ? 1 : 0) ol=\(style.outlineEnabled ? 1 : 0) "
            + "oc=\(hex(style.outlineColor)) ow=\(style.outlineWidth) off=\(style.bottomOffset)"
    }
}
#endif

/// The shown values of the Size and Background controls (spec 2.1, 2.2). The numbers come from the
/// shared rules (`SubtitleSizeScale`, `SubtitleBackgroundOpacity`); only the words are formatted here.
nonisolated enum SubtitleStyleLabels {
    /// "78%" (the percent sign and its spacing follow the app language).
    static func percent(_ value: Int) -> String {
        String(localized: "\(value)%")
    }

    /// The name of a named size (Small 14, Medium 18, Large 24, X-Large 30), else nil.
    static func sizeName(sp: Int) -> String? {
        switch sp {
        case 14: return String(localized: "Small")
        case 18: return String(localized: "Medium")
        case 24: return String(localized: "Large")
        case 30: return String(localized: "X-Large")
        default: return nil
        }
    }

    /// The Size value as shown: the percentage of Medium for the size the players draw (the stored
    /// value clamped to 12…40), with the name when it is one of the four named sizes:
    /// "100% · Medium", "106%".
    static func size(sp: Int32) -> String {
        let scale = SubtitleSizeScale.shared
        let shown = Int(scale.shownPercent(sp: sp))
        if let named = scale.shownNamedSize(sp: sp), let name = sizeName(sp: Int(named.sp)) {
            return String(localized: "\(shown)% · \(name)")
        }
        return percent(shown)
    }

    /// The Background value as shown: "Off" when the alpha is 0, else its opacity percentage
    /// (`max(1, round(alpha × 100 / 255))`), so a stored 55 % reads "55%".
    static func background(argb: Int64) -> String {
        let opacity = SubtitleBackgroundOpacity.shared
        if opacity.isOff(argb: argb) { return String(localized: "Off") }
        return percent(Int(opacity.percent(argb: argb)))
    }

    // MARK: - Settings list options

    /// The Size list's options, one per sp value 12…40 (29), as strings for `SettingsListPickerRow`.
    static var sizeOptions: [String] {
        let scale = SubtitleSizeScale.shared
        return (Int(scale.MIN_SP)...Int(scale.MAX_SP)).map(String.init)
    }

    /// The Size list's checked option: the size the players draw (the stored value clamped to 12…40).
    static func sizeSelection(sp: Int32) -> String {
        String(SubtitleSizeScale.shared.effective(sp: sp))
    }

    /// The label of a Size list option ("12" … "40").
    static func sizeOptionLabel(_ option: String) -> String {
        guard let sp = Int32(option) else { return option }
        return size(sp: sp)
    }

    /// The eleven alpha marks (Off, 10 % … 100 %): 0, 26, 51, …, 255.
    static var backgroundMarks: [Int] {
        (0..<Int(SubtitleBackgroundOpacity.shared.MARK_COUNT)).map {
            Int(SubtitleBackgroundOpacity.shared.markAlpha(k: Int32($0)))
        }
    }

    /// The Background list's options, as alpha strings, ascending: the eleven marks, plus the stored
    /// alpha when it sits between two marks (a value from another build or the legacy seed, such as
    /// 55 %), so the list has a checked row to open on. Picking that row again writes nothing.
    static func backgroundOptions(argb: Int64) -> [String] {
        var alphas = backgroundMarks
        let stored = Int(SubtitleBackgroundOpacity.shared.alpha(argb: argb))
        if !alphas.contains(stored) { alphas.append(stored) }
        return alphas.sorted().map(String.init)
    }

    /// The Background list's checked option: the stored alpha.
    static func backgroundSelection(argb: Int64) -> String {
        String(SubtitleBackgroundOpacity.shared.alpha(argb: argb))
    }

    /// The mark index (0…10) a Background option stands for, or nil for a kept between-marks value.
    static func backgroundMark(option: String) -> Int32? {
        guard let alpha = Int(option), let k = backgroundMarks.firstIndex(of: alpha) else { return nil }
        return Int32(k)
    }

    /// The label of a Background list option (an alpha string): "Off" or the percentage.
    static func backgroundOptionLabel(_ option: String) -> String {
        guard let alpha = Int64(option) else { return option }
        return background(argb: alpha << 24)
    }
}
