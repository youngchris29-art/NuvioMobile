import Foundation
import SharedCore

/// Spec S5 W4 (section 7, row D9): a SUBTITLE row's label and format badge, on mpv and Aether. Pure.
///
/// - The label is "lang · title" with no " (codec)" suffix; "Track n" when neither names the track.
///   Inputs are nil-coalesced and trimmed of spaces and tabs exactly as the audio label trims them
///   (`MPVTrackRows.row`, `AetherTrackRows.label`), which audio rows keep calling unchanged.
/// - The badge is the shared format badge (ASS, PGS, VobSub, DVB; shown verbatim, never translated):
///   from the engine's codec (`subtitleFormatBadgeForCodec`), else, for a side-loaded add-on file,
///   from its URL (`subtitleFormatBadgeForAddonUrl`, the rule behind `AddonSubtitle.formatBadge`).
enum SubtitleTrackLabel {
    static func label(lang: String?, title: String?, fallbackId: Int) -> String {
        let lang = (lang ?? "").trimmingCharacters(in: .whitespaces)
        let title = (title ?? "").trimmingCharacters(in: .whitespaces)
        let parts = [lang, title].filter { !$0.isEmpty }
        return parts.isEmpty ? String(localized: "Track \(fallbackId)") : parts.joined(separator: " \u{00B7} ")
    }

    /// The badge text, or nil. `addonSource` is the add-on file's URL (nil for a track of the file).
    static func badge(codec: String?, addonSource: String?) -> String? {
        if let badge = SubtitleAudioModelsKt.subtitleFormatBadgeForCodec(codec: codec) { return badge.label }
        return SubtitleAudioModelsKt.subtitleFormatBadgeForAddonUrl(url: addonSource)?.label
    }
}
