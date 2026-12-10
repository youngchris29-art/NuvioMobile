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
/// written. The result is on `debug_subtitleSizeRestoreProbe`. Never switches profile.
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
    static var request: (sp: Int32, slot: Int)? {
        let d = UserDefaults.standard
        guard let sp = d.string(forKey: "debug.subtitleSizeRestoreSp").flatMap({ Int32($0) }),
              let slot = d.string(forKey: "debug.subtitleSizeRestoreSlot").flatMap({ Int($0) }) else { return nil }
        return (sp, slot)
    }

    /// S5-fix F1: `-debug.subtitleBackgroundRestoreAlpha <alpha byte>` (a background mark's alpha, 0 = Off)
    /// puts the stored background back with the size, for the legs that step the background.
    static var backgroundAlphaRequest: Int? {
        UserDefaults.standard.string(forKey: "debug.subtitleBackgroundRestoreAlpha").flatMap { Int($0) }
    }

    /// Pure: may the size be written now? Only on the requested slot, outside a profile transition.
    nonisolated static func decide(activeSlot: Int, transitioning: Bool, wantedSlot: Int) -> Outcome? {
        if activeSlot != wantedSlot { return .refused(active: activeSlot, wanted: wantedSlot) }
        if transitioning { return .busy(active: activeSlot) }
        return nil
    }

    @Published private(set) var outcome: Outcome?
    /// The stored background alpha after a requested background restore; nil when none was requested.
    @Published private(set) var backgroundRead: Int?
    private var ran = false

    func runIfRequested() {
        guard !ran, let request = Self.request else { return }
        ran = true
        let active = Int(ActiveProfileProvider.shared.activeProfileId)
        let transitioning = (ActiveProfileProvider.shared.transition.value_ as? ProfileTransition)?.changing ?? false
        if let refusal = Self.decide(activeSlot: active, transitioning: transitioning, wantedSlot: request.slot) {
            outcome = refusal
        } else {
            let repo = PlayerSettingsRepository.shared
            SubtitleStyleEdits.apply(SubtitleStyleEdit.SetSize(sp: request.sp))
            let read = (repo.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle.fontSizeSp
            outcome = read == request.sp ? .restored(slot: active, sp: Int(request.sp))
                                          : .failed(slot: active, wanted: Int(request.sp), read: read.map(Int.init))
            if let alpha = Self.backgroundAlphaRequest {
                let k = SubtitleBackgroundOpacity.shared.markIndex(argb: Int64(alpha) << 24)
                if k >= 0 { SubtitleStyleEdits.apply(SubtitleStyleEdit.SetOpacityMark(k: k)) }
                let style = (repo.uiState.value_ as? PlayerSettingsUiState)?.subtitleStyle
                backgroundRead = style.map { Int(SubtitleBackgroundOpacity.shared.alpha(argb: $0.backgroundColor)) }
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
                         + (restore.backgroundRead.map { " bga=\($0)" } ?? ""))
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
