import Foundation

// Phase 4 of the hybrid player (plan decision D2/D3): the complete, up-front VOD segment map.
//
// tvOS 27 rejects EVENT / growing HLS playlists (-12927 right after the first segment) and only plays
// a VOD playlist that carries EXT-X-ENDLIST from the very first fetch. So the native path must publish
// a COMPLETE media playlist — every segment, exact EXTINF, ENDLIST — before a single segment file
// exists, then produce/serve those segments just-in-time.
//
// This type derives that map from the source video stream's KEYFRAME index (MP4 `stss` / MKV Cues,
// read at avformat open). Crucially, the D3 segmenter (`RemuxSession`) cuts its fMP4 fragments at
// exactly THESE keyframe boundaries, so the published playlist matches the produced files by
// construction: a sparse Cue list just yields longer-but-valid segments, never a desync. When the
// index is missing or too sparse to yield reasonable segments, `build` returns nil and the coordinator
// falls back to mpv (conservative routing — there is no EVENT path to fall back to on tvOS 27).
//
// Pure Swift, no libav* types — unit-testable with canned keyframe arrays (the highest-value test
// surface: an off-by-one here is an unrecoverable mid-movie stall on device).
/// One audio rendition of the master's `aud` group (info-panel W3): a playable source audio track,
/// served as its own audio-only fMP4 representation (`aud-<streamIndex>.m3u8`), produced by the remux
/// worker only while it is the active track.
nonisolated struct AudioRendition: Sendable {
    let streamIndex: Int
    let name: String
    let language: String?
    let channels: Int
    let codecToken: String?      // RFC 6381, for the variant's CODECS union
    let isDefault: Bool          // the track production starts with (DEFAULT=YES)

    var playlistName: String { "aud-\(streamIndex).m3u8" }
    var initName: String { "aud-\(streamIndex)-init.mp4" }
    var segmentPrefix: String { "aud-\(streamIndex)-" }
}

nonisolated struct SegmentMap: Sendable {
    struct Segment: Sendable, Equatable {
        let number: Int          // 1-based; the media file is `seg-{number:05d}.m4s`
        let startTicks: Int64    // segment start INDEX timestamp (dts for mov, pts for mkv), video time_base
        let durationSec: Double  // EXTINF
    }

    let segments: [Segment]
    let totalDurationSec: Double

    var count: Int { segments.count }

    /// The per-segment start PTS (source video time_base) that DRIVE fragment cutting. `boundaryTicks[i]`
    /// is where segment `i+1` begins; the segmenter flushes a fragment when a video keyframe reaches it.
    var boundaryTicks: [Int64] { segments.map(\.startTicks) }

    /// EXT-X-TARGETDURATION must be >= every EXTINF (HLS spec; tvOS rejects a stream that violates it).
    /// Computed from the real max segment duration, rounded up.
    var targetDurationSec: Int {
        max(1, Int((segments.map(\.durationSec).max() ?? 0).rounded(.up)))
    }

    /// Replay the segmenter's greedy cut rule over the source keyframe PTS list (sorted ascending, in
    /// the video stream's time_base): segment 1 starts at the first keyframe; a new segment begins at
    /// the first keyframe whose `pts - segmentStart >= segDur`. All comparison is integer/rational in
    /// the source time_base (never float) so a keyframe landing exactly on a boundary can't flip.
    ///
    /// Returns nil when the index is unusable: empty, non-positive time_base, unknown duration, or so
    /// sparse that the average segment would exceed `maxAvgSegSec` (route to mpv rather than serve a
    /// stream of enormous segments).
    static func build(keyframeTicks: [Int64],
                      timeBaseNum: Int32,
                      timeBaseDen: Int32,
                      totalDurationSec: Double,
                      segDurSec: Int,
                      maxAvgSegSec: Double = 30) -> SegmentMap? {
        guard timeBaseNum > 0, timeBaseDen > 0,
              segDurSec > 0, totalDurationSec > 0,
              !keyframeTicks.isEmpty else { return nil }

        // De-dupe + sort defensively; index entries are usually sorted but a stray duplicate boundary
        // would emit a zero-length segment.
        let ticks = Array(Set(keyframeTicks)).sorted()
        let tbSec = Double(timeBaseNum) / Double(timeBaseDen)

        // seg duration expressed in source ticks: segDurSec / tbSec = segDurSec * den / num.
        let segDurTicks = Int64(segDurSec) * Int64(timeBaseDen) / Int64(timeBaseNum)
        guard segDurTicks > 0 else { return nil }

        var starts: [Int64] = [ticks[0]]
        var segStart = ticks[0]
        for k in ticks.dropFirst() where k - segStart >= segDurTicks {
            starts.append(k)
            segStart = k
        }

        // The final segment runs to the true media end (from the probe duration), so the summed EXTINF
        // equals the real duration exactly — no early EOS, no phantom tail. If a keyframe lands at (or
        // just before, within rounding of) the media end, folding it into the previous segment keeps a
        // valid map instead of dropping the whole native path — the segmenter, driven by these same
        // boundaries, simply doesn't cut there either.
        let endTicks = ticks[0] + Int64((totalDurationSec / tbSec).rounded())
        while starts.count > 1, endTicks <= starts.last! { starts.removeLast() }
        guard endTicks > starts.last! else { return nil }

        var segments: [Segment] = []
        segments.reserveCapacity(starts.count)
        for (i, start) in starts.enumerated() {
            let end = (i + 1 < starts.count) ? starts[i + 1] : endTicks
            let durationSec = Double(end - start) * tbSec
            guard durationSec > 0 else { return nil }   // non-monotonic boundary → unusable
            segments.append(Segment(number: i + 1, startTicks: start, durationSec: durationSec))
        }

        let avgSegSec = totalDurationSec / Double(segments.count)
        guard avgSegSec <= maxAvgSegSec else { return nil }   // index too sparse to segment usefully

        return SegmentMap(segments: segments, totalDurationSec: totalDurationSec)
    }

    // MARK: - Playlist synthesis

    /// The complete VOD media playlist (single muxed-A/V representation), published up front with
    /// EXT-X-ENDLIST so tvOS 27 treats it as VOD from the first fetch.
    func mediaPlaylist(initName: String = "init.mp4", segmentPrefix: String = "seg-") -> String {
        var lines = [
            "#EXTM3U",
            "#EXT-X-VERSION:7",
            "#EXT-X-TARGETDURATION:\(targetDurationSec)",
            "#EXT-X-PLAYLIST-TYPE:VOD",
            "#EXT-X-MEDIA-SEQUENCE:1",
            "#EXT-X-MAP:URI=\"\(initName)\"",
        ]
        for seg in segments {
            lines.append(String(format: "#EXTINF:%.6f,", seg.durationSec))
            lines.append("\(segmentPrefix)\(String(format: "%05d", seg.number)).m4s")
        }
        lines.append("#EXT-X-ENDLIST")
        return lines.joined(separator: "\n") + "\n"
    }

    /// Media playlist for an embedded subtitle rendition (info-panel W2): the same segment grid and
    /// EXTINFs as the video playlist, one WebVTT file per segment, no init map.
    func embeddedSubtitlePlaylist(fileName: (Int) -> String) -> String {
        var lines = [
            "#EXTM3U",
            "#EXT-X-VERSION:7",
            "#EXT-X-TARGETDURATION:\(targetDurationSec)",
            "#EXT-X-PLAYLIST-TYPE:VOD",
            "#EXT-X-MEDIA-SEQUENCE:1",
        ]
        for seg in segments {
            lines.append(String(format: "#EXTINF:%.6f,", seg.durationSec))
            lines.append(fileName(seg.number))
        }
        lines.append("#EXT-X-ENDLIST")
        return lines.joined(separator: "\n") + "\n"
    }

    /// The `EXT-X-I-FRAMES-ONLY` rendition (player P3): one entry per segment, named
    /// `iframe-NNNNN.m4s`, which `LocalHLSServer` serves as the segment's first sample (the boundary
    /// keyframe) trimmed into a one-sample fragment. Each EXTINF spans the time to the next I-frame,
    /// which on this grid is the segment duration. No BYTERANGE: every entry is a whole resource.
    /// `EXT-X-INDEPENDENT-SEGMENTS` is true here (each fragment is one intra sample) and only here:
    /// the media playlist's segments are cut on any key packet, HEVC CRA included, so an open-GOP
    /// segment's leading pictures reference the previous one (P3 critique C19).
    static let iFramePlaylistName = "iframe.m3u8"
    static let iFramePrefix = "iframe-"

    func iFramePlaylist(initName: String = "init.mp4") -> String {
        var lines = [
            "#EXTM3U",
            "#EXT-X-VERSION:7",
            "#EXT-X-INDEPENDENT-SEGMENTS",
            "#EXT-X-TARGETDURATION:\(targetDurationSec)",
            "#EXT-X-PLAYLIST-TYPE:VOD",
            "#EXT-X-MEDIA-SEQUENCE:1",
            "#EXT-X-I-FRAMES-ONLY",
            "#EXT-X-MAP:URI=\"\(initName)\"",
        ]
        for seg in segments {
            lines.append(String(format: "#EXTINF:%.6f,", seg.durationSec))
            lines.append("\(Self.iFramePrefix)\(String(format: "%05d", seg.number)).m4s")
        }
        lines.append("#EXT-X-ENDLIST")
        return lines.joined(separator: "\n") + "\n"
    }

    /// `iframe-NNNNN.m4s` → segment number, or nil.
    static func iFrameSegmentIndex(_ name: String) -> Int? {
        guard name.hasPrefix(iFramePrefix), name.hasSuffix(".m4s") else { return nil }
        return Int(name.dropFirst(iFramePrefix.count).dropLast(4))
    }

    /// The master playlist: one variant pointing at `mediaName`, carrying the full RFC 6381 CODECS and
    /// (for DV) SUPPLEMENTAL-CODECS so Dolby Vision engages. Muxed A/V, so CODECS lists video + audio;
    /// the only audio EXT-X-MEDIA entry is a URI-less label for the muxed track (name/language).
    func masterPlaylist(signaling: VideoSignaling,
                        audioRenditions: [AudioRendition] = [],
                        bandwidth: Int,
                        mediaName: String = "media.m3u8",
                        subtitles: [SubtitleRendition] = [],
                        subtitleFlags: [SubtitleRenditionFlags] = [],
                        iFrames: Bool = false,
                        independentSegments: Bool = false) -> String {
        // `iFrames` (P3, `SeekPreviewMode.allowsIFrames`) adds the I-frame rendition line;
        // `independentSegments` (DEBUG `-debug.iframeIndependentMaster`, device item 7 only, C19)
        // adds the master-level tag. Both false = byte for byte the pre-P3 master.
        // CODECS lists every codec the variant can carry — video plus the union of the audio
        // renditions' tokens (mixed groups, e.g. "hvc1…,ec-3,mp4a.40.2", are the standard form).
        var codecTokens: [String] = []
        if !signaling.codecs.isEmpty { codecTokens.append(signaling.codecs) }
        for token in audioRenditions.compactMap(\.codecToken) where !token.isEmpty && !codecTokens.contains(token) {
            codecTokens.append(token)
        }
        var streamInf = "#EXT-X-STREAM-INF:BANDWIDTH=\(max(bandwidth, 1))"
        if signaling.width > 0, signaling.height > 0 {
            streamInf += ",RESOLUTION=\(signaling.width)x\(signaling.height)"
        }
        if signaling.frameRate > 0 {
            streamInf += String(format: ",FRAME-RATE=%.3f", signaling.frameRate)
        }
        streamInf += ",CODECS=\"\(codecTokens.joined(separator: ","))\""
        if let supp = signaling.supplementalCodecs {
            streamInf += ",SUPPLEMENTAL-CODECS=\"\(supp)\""
        }
        // VIDEO-RANGE is REQUIRED for HDR on tvOS 27: PQ media behind a master that doesn't declare it
        // is rejected at media admission (-12927); declared (with full CODECS + SUPPLEMENTAL-CODECS,
        // the exact shape device-validated via the probe rig), the same media plays.
        if let range = signaling.videoRange {
            streamInf += ",VIDEO-RANGE=\(range)"
        }

        var lines = ["#EXTM3U", "#EXT-X-VERSION:7"]
        if independentSegments { lines.append("#EXT-X-INDEPENDENT-SEGMENTS") }
        // Demuxed audio (info-panel W3): the variant is video-only; every playable source track is
        // its own AUDIO rendition with a URI, so the system Audio tab lists them all and switching is
        // AVPlayer's own seamless rendition change. Only the active track's segments exist at any
        // time — a request for another track's files makes the remux switch (LocalHLSServer).
        for r in audioRenditions {
            var media = "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"\(r.name.replacingOccurrences(of: "\"", with: ""))\""
            media += ",DEFAULT=\(r.isDefault ? "YES" : "NO"),AUTOSELECT=YES"
            if let language = r.language, !language.isEmpty { media += ",LANGUAGE=\"\(language)\"" }
            if r.channels > 0 { media += ",CHANNELS=\"\(r.channels)\"" }
            media += ",URI=\"\(r.playlistName)\""
            lines.append(media)
        }
        if !audioRenditions.isEmpty { streamInf += ",AUDIO=\"aud\"" }
        // External-subtitle renditions (D5): WebVTT sidecars served by LocalHLSServer. AUTOSELECT /
        // DEFAULT follow the coordinator's language plan (Preferred Subtitle Language: "none" ⇒ no
        // rendition is auto-selectable, so captions never switch on by themselves; a preferred
        // language ⇒ matches are AUTOSELECT and the first match is DEFAULT). Legacy: AUTOSELECT only.
        if !subtitles.isEmpty {
            // Never FORCED=YES: tvOS draws such a track under Off (issue 46, `NativeSubtitleAnnouncement`).
            for i in NativeSubtitleAnnouncement.lineOrder(forced: subtitles.map(\.forced)) {
                let sub = subtitles[i]
                let flags = i < subtitleFlags.count ? subtitleFlags[i] : .legacy
                var media = "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"\(sub.name.replacingOccurrences(of: "\"", with: ""))\""
                // AUTOSELECT/DEFAULT come from the coordinator's language plan; SDH tracks carry the
                // accessibility characteristics tvOS lists them under.
                let autoselect = flags.autoselect || flags.isDefault
                media += ",DEFAULT=\(flags.isDefault ? "YES" : "NO"),AUTOSELECT=\(autoselect ? "YES" : "NO"),FORCED=NO"
                if sub.hearingImpaired {
                    media += ",CHARACTERISTICS=\"public.accessibility.transcribes-spoken-dialog,public.accessibility.describes-music-and-sound\""
                }
                if let language = sub.language { media += ",LANGUAGE=\"\(language)\"" }
                media += ",URI=\"\(sub.playlistName)\""
                lines.append(media)
            }
            streamInf += ",SUBTITLES=\"subs\""
        }
        lines.append(streamInf)
        lines.append(mediaName)
        // The I-frame rendition (P3): video codec only, same resolution and range; AVKit uses it for
        // FF/RW scan (the spike found tvOS 27's paused scrub never requests it). A bandwidth of its own
        // is required by the spec; one keyframe per ~4 s segment is a small fraction of the variant.
        if iFrames {
            var iframeInf = "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=\(max(bandwidth / 8, 1))"
            if signaling.width > 0, signaling.height > 0 {
                iframeInf += ",RESOLUTION=\(signaling.width)x\(signaling.height)"
            }
            if !signaling.codecs.isEmpty { iframeInf += ",CODECS=\"\(signaling.codecs)\"" }
            if let supp = signaling.supplementalCodecs { iframeInf += ",SUPPLEMENTAL-CODECS=\"\(supp)\"" }
            if let range = signaling.videoRange { iframeInf += ",VIDEO-RANGE=\(range)" }
            iframeInf += ",URI=\"\(Self.iFramePlaylistName)\""
            lines.append(iframeInf)
        }
        return lines.joined(separator: "\n") + "\n"
    }
}

/// BUG-199b: which packet timestamp a segment boundary is compared against.
///
/// `SegmentMap` boundaries are the demuxer's keyframe INDEX timestamps (`AVIndexEntry.timestamp`), and
/// their domain depends on the demuxer — avformat.h only says "preferably" PTS:
/// - mov/mp4 (`mov.c`): `mov_build_index` stores `e->timestamp = current_dts` and `mov_read_packet`
///   sets `pkt->dts = sample->timestamp`, `pkt->pts = dts + dts_shift + ctts`. So the index is the
///   keyframe's DTS, exactly; on B-frame content its pts sits the reorder offset later (device: a
///   Netflix WEB-DL, 1/16000, pts 3072000 vs dts/boundary 3070672 = two frames).
/// - matroska (`matroskadec.c`): Cues/`av_add_index_entry` and `pkt->pts` are both the block
///   timecode; the demuxer never sets `pkt->dts` and libavformat SYNTHESIZES one for B-frame streams
///   (pts − reorder delay), so the dts must NOT be used there.
/// One convention, used by both the reposition scan and the copy loop's boundary cut: compare the
/// packet timestamp in the INDEX's domain — dts for mov-family demuxers, pts otherwise.
nonisolated enum RemuxSeekLanding {
    static let noTS = Int64.min                      // AV_NOPTS_VALUE

    enum Verdict: Equatable { case keepScanning, accept, reject }

    /// mov-family demuxers (`mov,mp4,m4a,3gp,3g2,mj2`) index DTS; everything else is treated as PTS.
    static func indexIsDTS(formatName: String?) -> Bool {
        guard let name = formatName else { return false }
        return name.split(separator: ",").contains { $0 == "mov" || $0 == "mp4" }
    }

    /// The packet's timestamp in the index's domain; dts falls back to pts when absent. nil = neither.
    static func indexTimestamp(pts: Int64, dts: Int64, indexIsDTS: Bool) -> Int64? {
        if indexIsDTS, dts != noTS { return dts }
        return pts != noTS ? pts : nil
    }

    /// The reposition scan's decision for one video KEYFRAME read after seeking to `target`.
    /// Keyframes more than a tolerance before the target are skipped; the first one at/after it is
    /// accepted only when it lands within `tolerance` (one frame) of the target — anything later is a
    /// different keyframe and would poison the published timeline.
    static func classify(pts: Int64, dts: Int64, target: Int64, tolerance: Int64, indexIsDTS: Bool) -> Verdict {
        guard let ts = indexTimestamp(pts: pts, dts: dts, indexIsDTS: indexIsDTS) else { return .keepScanning }
        if ts + tolerance <= target { return .keepScanning }
        return abs(ts - target) < tolerance ? .accept : .reject
    }

    /// Accept rule for the keyframe the scan stops on (mov-family index, the default the device hit).
    static func accepts(landedPTS: Int64, landedDTS: Int64, target: Int64, tolerance: Int64,
                        indexIsDTS: Bool = true) -> Bool {
        classify(pts: landedPTS, dts: landedDTS, target: target, tolerance: tolerance,
                 indexIsDTS: indexIsDTS) == .accept
    }

    /// The copy loop's cut: does this video KEYFRAME open the segment starting at `boundary`?
    static func opensSegment(pts: Int64, dts: Int64, boundary: Int64, indexIsDTS: Bool) -> Bool {
        guard let ts = indexTimestamp(pts: pts, dts: dts, indexIsDTS: indexIsDTS) else { return false }
        return ts >= boundary
    }
}
