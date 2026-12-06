import SharedCore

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

    #if DEBUG
    private static var restoredFixtureSize = false

    /// UI-leg teardown only: `-debug.subtitleSizeRestoreSp <sp>` (argument domain, one launch) writes
    /// the active profile's stored subtitle size once per process, when a player first watches the
    /// style (the profile is known by then). The size legs relaunch the mpv smoke rig with it from
    /// `addTeardownBlock`, so a failed leg never leaves the shared fixture's size changed.
    static func restoreFixtureSizeIfRequested() {
        guard !restoredFixtureSize,
              let raw = UserDefaults.standard.string(forKey: "debug.subtitleSizeRestoreSp"),
              let sp = Int32(raw) else { return }
        restoredFixtureSize = true
        apply(SubtitleStyleEdit.SetSize(sp: sp))
        print("[SubtitleStyle] fixture size restored to \(sp) sp (debug.subtitleSizeRestoreSp)")
    }
    #endif
}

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
