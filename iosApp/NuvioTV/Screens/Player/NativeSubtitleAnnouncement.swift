import Foundation

/// GitHub issue 46: how the app's own playlist offers subtitle tracks to the Apple player.
///
/// A track marked FORCED=YES is drawn by tvOS even when subtitles are Off: that is what Apple means
/// by forced. Off here means no subtitles, as on mpv, so no track is announced as forced. A forced
/// track becomes an ordinary one: last in the list, there to be picked, and never free for the
/// system to start unless the app itself starts it ("Use forced subtitles"). This holds for every
/// setting, because the playlist is written before the viewer can press Off.
nonisolated enum NativeSubtitleAnnouncement {
    /// The part of the coordinator's language plan that decides the flags.
    struct Plan: Equatable {
        var targets: [String] = []
        /// Nothing may start by itself.
        var subtitlesOff = false
        /// "Use forced subtitles" with no audio track known: full tracks are left to the system.
        var leaveToPlayer = false
        /// "Use forced subtitles" and the audio fits: only a forced track may start.
        var forcedOnly = false
    }

    /// AUTOSELECT and DEFAULT per track, parallel to `tracks`.
    /// - Parameter defaultTaken: a track served earlier already has DEFAULT (late add-on files).
    /// - Parameter matches: `(track language, target)`, the shared `languageMatchesPreference`.
    static func flags(for tracks: [(language: String?, forced: Bool)], plan: Plan, defaultTaken: Bool = false,
                      matches: (String, String) -> Bool) -> [SubtitleRenditionFlags] {
        var taken = defaultTaken
        return tracks.map { track in
            let none = SubtitleRenditionFlags(autoselect: false, isDefault: false)
            guard !plan.subtitlesOff else { return none }
            guard !plan.leaveToPlayer else { return track.forced ? none : .legacy }
            let fits = plan.targets.contains { matches(track.language ?? "", $0) }
            // The first fitting track of the kind the plan asks for starts.
            let starts = fits && track.forced == plan.forcedOnly && !taken
            if starts { taken = true }
            return SubtitleRenditionFlags(autoselect: starts || (fits && !track.forced && !plan.forcedOnly), isDefault: starts)
        }
    }

    /// The order of the playlist's lines: full tracks, then forced ones, each as in the file, so the
    /// system's On row meets a full track first.
    static func lineOrder(forced: [Bool]) -> [Int] {
        forced.indices.filter { !forced[$0] } + forced.indices.filter { forced[$0] }
    }
}
