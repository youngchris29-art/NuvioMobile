import Foundation

/// S5-fix F3: where one Up or Down press moves focus inside the Subtitle Style view. Pure, and a
/// spec of the behaviour rather than a driver of it: the view's header and rows are full-width focus
/// sections and the tvOS focus engine does the moving (driving focus from here through
/// `onMoveCommand` would not follow touch-surface swipes on hardware). The UI legs
/// (`SubtitleStyleUITests`, `NativePlayerParityUITests`) compare the live engine with this table, so
/// they are the proof; `PlayerSubtitleStyleFocusMapTests` only checks that the table is consistent
/// with itself (one row per move, Back reachable, no move onto a disabled control).
///
/// The table (measured on the simulator, mpv text track, every control enabled):
///
///     From          Up              Down
///     Back          Back            Size -
///     Size -        Back            Background -
///     Size +        Back            Background +
///     Background -  Size -          White (0)
///     Background +  Size +          Green (3)
///     White (0)     Background -    Bold
///     Yellow (1)    Background -    Bold
///     Cyan (2)      Background -    Bold
///     Green (3)     Background +    Outline
///     Bold          Yellow (1)      Reset
///     Outline       Green (3)       Reset
///     Reset         Bold            Reset
///
/// A move whose target is disabled goes on to where that target would go in the same direction, so
/// with the Background row dimmed (the Apple player when the system caption style decides the
/// background) Size - Down lands on White, Size + Down on Green, and White, Yellow and Cyan Up on
/// Size -, Green Up on Size +. That column follows the same nearest-control rule and was measured on
/// the Apple sheet (F2 walk, 20 of 20). With every row disabled (a picture track, styled ASS on mpv) nothing but Back
/// takes focus and every move from Back stays.
enum PlayerSubtitleStyleFocusMap {
    typealias Focus = PlayerSubtitleStyleRules.Focus

    enum Direction: Equatable { case up, down }

    /// The control focus lands on after one press of `direction` from `from`, or `from` itself when
    /// it stays. `enabled` says which controls can take focus (Back always can).
    static func next(from: Focus, _ direction: Direction, enabled: (Focus) -> Bool) -> Focus {
        var target = measured(from: from, direction)
        // A disabled target hands the move on in the same direction. Eleven controls bound the chain.
        for _ in 0..<12 {
            if target == from { return from }
            if enabled(target) { return target }
            let onward = measured(from: target, direction)
            if onward == target { return from }
            target = onward
        }
        return from
    }

    /// The measured table, every control enabled.
    static func measured(from: Focus, _ direction: Direction) -> Focus {
        switch (from, direction) {
        case (.back, .up): return .back
        case (.back, .down): return .sizeMinus
        case (.sizeMinus, .up), (.sizePlus, .up): return .back
        case (.sizeMinus, .down): return .backgroundMinus
        case (.sizePlus, .down): return .backgroundPlus
        case (.backgroundMinus, .up): return .sizeMinus
        case (.backgroundPlus, .up): return .sizePlus
        case (.backgroundMinus, .down): return .color(0)
        case (.backgroundPlus, .down): return .color(3)
        case (.color(let i), .up): return i == 3 ? .backgroundPlus : .backgroundMinus
        case (.color(let i), .down): return i == 3 ? .outline : .bold
        case (.bold, .up): return .color(1)
        case (.outline, .up): return .color(3)
        case (.bold, .down), (.outline, .down): return .reset
        case (.reset, .up): return .bold
        case (.reset, .down): return .reset
        }
    }

    /// The controls in row order with their row number (Back is row 0), for the tests.
    static let rows: [[Focus]] = [
        [.back],
        [.sizeMinus, .sizePlus],
        [.backgroundMinus, .backgroundPlus],
        [.color(0), .color(1), .color(2), .color(3)],
        [.bold, .outline],
        [.reset],
    ]

    static var allControls: [Focus] { rows.flatMap { $0 } }

    static func rowNumber(_ focus: Focus) -> Int { rows.firstIndex { $0.contains(focus) } ?? 0 }
}
