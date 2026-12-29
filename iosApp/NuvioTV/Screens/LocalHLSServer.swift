import Foundation
import Network

// Phase 2/4 of the hybrid player: a loopback HTTP/1.1 server that feeds AVPlayer the owned segmenter's
// output. It SYNTHESIZES a complete VOD playlist up front from the `SegmentMap` (every segment, exact
// EXTINF, EXT-X-ENDLIST) — required because tvOS 27 rejects EVENT/growing playlists — and serves the
// `seg-NNNNN.m4s` files JUST-IN-TIME: a request for a segment the remux hasn't produced yet blocks
// (async, no thread held) until the file appears, up to a bounded timeout. Binds 127.0.0.1 only, on a
// random-token path prefix, so nothing off-device can read the stream. GET + HEAD, byte ranges (206).
// The NWListener pattern mirrors RemoteSetupServer.swift. See docs/tvos-hybrid-player-plan.md.

/// One-shot flag; `fire()` returns true exactly once. Lets a @Sendable closure resolve without
/// mutating a captured `var` (a Swift 6 concurrency error).
private nonisolated final class OnceFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var fired = false
    func fire() -> Bool { lock.lock(); defer { lock.unlock() }; if fired { return false }; fired = true; return true }
}

/// Per-connection liveness flag, flipped when the connection reaches a terminal state, so a JIT block
/// stops polling as soon as the client abandons the request. Read/written from the concurrent conn
/// queue, hence the lock.
private nonisolated final class ConnLive: @unchecked Sendable {
    private let lock = NSLock()
    private var _alive = true
    var alive: Bool { lock.lock(); defer { lock.unlock() }; return _alive }
    func kill() { lock.lock(); _alive = false; lock.unlock() }
}

nonisolated final class LocalHLSServer: @unchecked Sendable {
    private let rootDir: URL
    /// Per-session path token; every request must be `/{token}/{file}`.
    let token: String
    private let listenerQueue = DispatchQueue(label: "media.nuvio.hls-listener")
    /// Concurrent so a segment request that blocks waiting for the remux can't starve the parallel
    /// requests AVPlayer issues (playlist refetch, init, the next segment). Blocking is done by async
    /// re-scheduling (never a held thread), so no connection stalls another.
    private let connQueue = DispatchQueue(label: "media.nuvio.hls-conn", attributes: .concurrent)
    private let lock = NSLock()
    private var listener: NWListener?
    private var _port: UInt16?
    /// Return from background (spec 5.2.5): the listener reached `.failed`/`.cancelled`/`.waiting` after
    /// it was ready, and not through `stop()`. Nothing rebuilds here (the return restarts the pipeline);
    /// `health` reports it. Lock-guarded.
    private var _listenerFailedAfterReady = false

    // Synthesized-VOD configuration.
    private let map: SegmentMap
    /// Master-playlist signaling; mutable so the coordinator can retry with reduced signaling when a
    /// strict AVPlayer rejects the full DV form at the master stage.
    private var _signaling: VideoSignaling
    /// Audio renditions of the master's `aud` group (info-panel W3): every playable source track,
    /// each an audio-only representation produced only while it is the remux's active track.
    private let audioRenditions: [AudioRendition]
    /// The track whose files the remux is producing right now (its stream index).
    private let activeAudio: @Sendable () -> Int
    /// The track AVPlayer's audible media selection currently names (nil = unknown). Only requests
    /// for THIS track may switch the worker — a lingering request for the previous rendition, or
    /// alternate probing, must not flip production back and forth.
    private let selectedAudio: @Sendable () -> Int?
    /// Ask the remux to produce another track's rendition, restarting at the given segment (nil =
    /// where it is). Fired once by the first request for a non-active track's file.
    private let requestAudioTrack: @Sendable (Int, Int?) -> Void
    private let bandwidth: Int
    /// External-subtitle renditions (D5): each is an EXT-X-MEDIA SUBTITLES entry; the VTT payloads
    /// download + convert just-in-time on first request and are cached here for the session.
    /// Lock-guarded: late add-on renditions (P4, B17) are appended mid-session by `setSubtitles`;
    /// every read goes through `subtitleSnapshot()`.
    private var _subtitles: [SubtitleRendition]
    /// Per-rendition AUTOSELECT/DEFAULT (parallel to `_subtitles`; empty = legacy flags).
    private var _subtitleFlags: [SubtitleRenditionFlags]
    /// P4 [C-1]: while non-nil, the master carries `#EXT-X-START:TIME-OFFSET=<sec>,PRECISE=YES` so a
    /// rebuilt item loads at the playhead instead of t=0. Nil renders the master unchanged.
    private var _startOffsetSec: Double?
    /// Settings → Playback → Strip SDH Subtitles: addon/sidecar files run through the shared
    /// `SubtitleSdhFilter` as they are converted to VTT (SDH stripping, native path — the mpv path
    /// sets `sub-filter-sdh` instead). Sampled at session start; converted VTTs are cached, so a
    /// mid-playback toggle flip applies from the next playback session.
    private let stripSdh: Bool
    /// Converted addon VTT at offset zero, cached per rendition index. Delay variants are shifted
    /// from this base on demand (cheap — a few thousand timing lines).
    private var vttBase = [Int: String]()
    /// S5: renditions whose body could not be fetched or converted, latched for the server's life
    /// (as the old failure set was); they answer the empty WebVTT track, never 404.
    private var unavailable = [Int: SubtitleBodyPlan.Reason]()
    /// Downloads an add-on subtitle source: (HTTP status, 0 when there was no HTTP response; body).
    /// Injected by the tests; the app uses `urlSessionSubtitleFetch`.
    private let subtitleFetch: @Sendable (URL, @escaping @Sendable (Int, Data?) -> Void) -> Void
    #if DEBUG
    /// S5 probe: per subtitle body index, the last completed GET body send and, kept apart so it can
    /// never stand in for a GET, the last completed HEAD (`SubtitleBodyPlan.wireRecord` has the
    /// format); and every GET in completion order, for the tests.
    private var _subtitleWire = [Int: String]()
    private var _subtitleWireHead = [Int: String]()
    private var _subtitleWireHistory = [Int: [String]]()
    #endif
    /// Subtitle delay in milliseconds, applied to the addon VTT bodies this server renders.
    private var _subtitleDelayMs = 0
    /// Bumped on every delay change; the media playlist names `sub-N-g<gen>.vtt`, so a refetched
    /// playlist always points at a URL AVPlayer has never seen.
    private var _subtitleGeneration = 0
    /// How many interchangeable EXT-X-MEDIA slots each subtitle rendition is published under. >1
    /// lets the coordinator force AVPlayer to load a rendition URI it has never fetched (the
    /// re-timing mechanism); 1 = classic single-entry behaviour. Set before `start()`.
    private var _subtitleSlots = 1
    let masterName = "master.m3u8"
    let mediaName = "media.m3u8"
    /// Player P3: publish the `EXT-X-I-FRAMES-ONLY` rendition (`SeekPreviewMode.allowsIFrames`,
    /// sampled once by the coordinator, so a change applies to the next playback). False = the
    /// pre-P3 master byte for byte, and `iframe.m3u8` / `iframe-NNNNN.m4s` answer 404.
    let iFrames: Bool
    /// DEBUG `-debug.iframeIndependentMaster` (device item 7, the paused-scrub re-check): the master
    /// also carries `EXT-X-INDEPENDENT-SEGMENTS`. Off by default and in Release: the media playlist's
    /// segments can start on an HEVC CRA with leading pictures, so the claim is false there (C19).
    let independentMaster: Bool
    /// How `iframe-NNNNN.m4s` is cut (trim in every build; DEBUG `-debug.iframeMode cut` for A/B).
    private let iFrameServeMode: IFrameFragment.ServeMode

    // JIT serve tuning.
    /// Max time to block a not-yet-produced segment. CoreMedia KILLS a variant after ~6s of silence on
    /// a media request (-12889 "No response for media file in 6s" → -12880 "can not proceed after
    /// removing variants", fatal for our single variant) — so we must ALWAYS respond inside that
    /// window: hold up to ~5s (worst-case tick lands ≈5.1s, still safely inside on loopback), then 503
    /// (retryable). 5s rather than 4s so an exactly-realtime source whose next segment needs ~4s of
    /// production is served in-block instead of paying a deterministic 503 round-trip per segment.
    /// A reposition needing ~8-10s spans two hold/503/retry cycles; AVPlayer's retries re-enter the
    /// JIT wait with a fresh budget each time.
    private let blockTimeout: TimeInterval = 5
    /// How many segments past the current producing position a request is still worth polling for
    /// (production reaches it within the JIT budget; covers AVPlayer's capped forward buffer).
    /// Anything else — far forward seek OR a backward seek into an unproduced hole — repositions the
    /// remux. Mirrors RemuxSession.repositionMargin.
    private let blockMargin = 6

    /// (producing, pending, parkedAfterFailure) from the remux worker — the JIT poll-vs-reposition
    /// decision input.
    private let producingInfo: @Sendable () -> (producing: Int, pending: Int?, parkedAfterFailure: Bool)
    /// Ask the remux to jump production to a segment (seek-anywhere).
    private let requestReposition: @Sendable (Int) -> Void
    /// Tell the remux which segment AVPlayer asked for last (BUG-224 read-ahead bound): every
    /// `seg-` / `aud-` / `esub-` request, served from disk or not. Never an I-frame request (those
    /// must not move the frontier) and never a playlist or init segment.
    private let noteSegmentRequest: @Sendable (Int) -> Void

    var port: UInt16? { lock.lock(); defer { lock.unlock() }; return _port }

    init(rootDir: URL, map: SegmentMap, signaling: VideoSignaling,
         audioRenditions: [AudioRendition] = [],
         activeAudio: @escaping @Sendable () -> Int = { -1 },
         selectedAudio: @escaping @Sendable () -> Int? = { nil },
         requestAudioTrack: @escaping @Sendable (Int, Int?) -> Void = { _, _ in },
         bandwidth: Int,
         subtitles: [SubtitleRendition] = [],
         subtitleFlags: [SubtitleRenditionFlags] = [],
         stripSdh: Bool = false,
         iFrames: Bool = false,
         producingInfo: @escaping @Sendable () -> (producing: Int, pending: Int?, parkedAfterFailure: Bool),
         requestReposition: @escaping @Sendable (Int) -> Void,
         noteSegmentRequest: @escaping @Sendable (Int) -> Void = { _ in },
         subtitleFetch: @escaping @Sendable (URL, @escaping @Sendable (Int, Data?) -> Void) -> Void
             = LocalHLSServer.urlSessionSubtitleFetch) {
        self.rootDir = rootDir
        self.subtitleFetch = subtitleFetch
        self.map = map
        self._signaling = signaling
        self.audioRenditions = audioRenditions
        self.activeAudio = activeAudio
        self.selectedAudio = selectedAudio
        self.requestAudioTrack = requestAudioTrack
        self.bandwidth = bandwidth
        self._subtitles = subtitles
        self._subtitleFlags = subtitleFlags
        self.stripSdh = stripSdh
        self.iFrames = iFrames
        var independentMaster = false
        var serveMode = IFrameFragment.ServeMode.defaultMode
        #if DEBUG
        independentMaster = iFrames && UserDefaults.standard.bool(forKey: "debug.iframeIndependentMaster")
        let parsed = IFrameFragment.ServeMode.parse(UserDefaults.standard.string(forKey: "debug.iframeMode"))
        serveMode = parsed.mode
        if let ignored = parsed.ignored {
            print("[HLS] iframeMode \"\(ignored)\" ignored (trim|cut), using \(serveMode.rawValue)")
        }
        print("[HLS] master iframes=\(iFrames ? 1 : 0) independent=\(independentMaster ? 1 : 0)"
              + (iFrames ? " iframePlaylist independent=1 mode=\(serveMode.rawValue)" : ""))
        #endif
        self.independentMaster = independentMaster
        self.iFrameServeMode = serveMode
        self.producingInfo = producingInfo
        self.requestReposition = requestReposition
        self.noteSegmentRequest = noteSegmentRequest
        self.token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    }

    /// The app's subtitle download: one `URLSession.shared` data task with a 10 s timeout; the status
    /// is the HTTP status code, or 0 when there was no HTTP response.
    static let urlSessionSubtitleFetch: @Sendable (URL, @escaping @Sendable (Int, Data?) -> Void) -> Void = { url, done in
        var request = URLRequest(url: url)
        request.timeoutInterval = 10
        URLSession.shared.dataTask(with: request) { data, response, _ in
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            done(status, data)
        }.resume()
    }

    private func subtitleSnapshot() -> ([SubtitleRendition], [SubtitleRenditionFlags]) {
        lock.lock(); defer { lock.unlock() }
        return (_subtitles, _subtitleFlags)
    }

    /// P4 (B17): replace the subtitle renditions (existing entries first and unchanged, late ones
    /// appended) and their flags. The master is rendered per request, so the next master fetch
    /// carries the new EXT-X-MEDIA lines; existing indices/names never change, so cached VTTs stay
    /// valid.
    func setSubtitles(_ renditions: [SubtitleRendition], flags: [SubtitleRenditionFlags]) {
        lock.lock()
        let added = renditions.count - _subtitles.count
        _subtitles = renditions
        _subtitleFlags = flags
        lock.unlock()
        print("[HLS] subtitles now \(renditions.count) (+\(added))")
    }

    /// P4 [C-1]: render `EXT-X-START` into the master (nil = none, byte-identical master).
    func setStartOffset(_ sec: Double?) {
        lock.lock(); _startOffsetSec = sec; lock.unlock()
    }

    /// Swap the master-playlist signaling (used for the minimal-signaling retry).
    func setSignaling(_ signaling: VideoSignaling) {
        lock.lock(); _signaling = signaling; lock.unlock()
    }

    // MARK: - Subtitle delay (native-engine re-timing)

    /// Publish each subtitle rendition under `slots` interchangeable EXT-X-MEDIA entries. Must be
    /// called before `start()` — the master is rendered from this on every fetch, but AVPlayer only
    /// fetches it once.
    func setSubtitleSlots(_ slots: Int) {
        lock.lock(); _subtitleSlots = max(1, slots); lock.unlock()
    }

    /// Set the subtitle delay in milliseconds and return the generation token that now names the
    /// VTT bodies. Positive = subtitles appear LATER.
    @discardableResult
    func setSubtitleDelay(ms: Int) -> Int {
        lock.lock()
        defer { lock.unlock() }
        guard ms != _subtitleDelayMs else { return _subtitleGeneration }
        _subtitleDelayMs = ms
        _subtitleGeneration += 1
        return _subtitleGeneration
    }

    var subtitleDelayMs: Int { lock.lock(); defer { lock.unlock() }; return _subtitleDelayMs }
    var subtitleGeneration: Int { lock.lock(); defer { lock.unlock() }; return _subtitleGeneration }

    /// Sync Line (P5 B19): the converted offset-zero WebVTT for a rendition, nil until AVPlayer has
    /// fetched that rendition's body at least once.
    func cachedBaseVTT(index: Int) -> String? { lock.lock(); defer { lock.unlock() }; return vttBase[index] }

    /// `sub-<index>-g<generation>.vtt` — the delay-stamped body name a media playlist points at.
    static func delayedVTTName(index: Int, generation: Int) -> String { "sub-\(index)-g\(generation).vtt" }

    /// Parse `sub-<index>.vtt` or `sub-<index>-g<generation>.vtt`.
    static func parseSubtitleVTTName(_ name: String) -> (index: Int, generation: Int)? {
        guard name.hasPrefix("sub-"), name.hasSuffix(".vtt") else { return nil }
        let core = name.dropFirst(4).dropLast(4)
        let parts = core.split(separator: "-", omittingEmptySubsequences: false).map(String.init)
        if parts.count == 1, let index = Int(parts[0]) { return (index, 0) }
        guard parts.count == 2, let index = Int(parts[0]),
              parts[1].hasPrefix("g"), let generation = Int(parts[1].dropFirst()) else { return nil }
        return (index, generation)
    }

    /// `sub-<index>.m3u8` (slot 0) or `sub-<index>-s<slot>.m3u8`.
    static func parseSubtitlePlaylistName(_ name: String) -> (index: Int, slot: Int)? {
        guard name.hasPrefix("sub-"), name.hasSuffix(".m3u8") else { return nil }
        let core = name.dropFirst(4).dropLast(5)
        let parts = core.split(separator: "-", omittingEmptySubsequences: false).map(String.init)
        if parts.count == 1, let index = Int(parts[0]) { return (index, 0) }
        guard parts.count == 2, let index = Int(parts[0]),
              parts[1].hasPrefix("s"), let slot = Int(parts[1].dropFirst()) else { return nil }
        return (index, slot)
    }

    /// Slot `k`'s playlist name for a rendition whose slot-0 name is `sub-<index>.m3u8`.
    static func slotPlaylistName(index: Int, slot: Int) -> String {
        slot == 0 ? "sub-\(index).m3u8" : "sub-\(index)-s\(slot).m3u8"
    }

    /// Duplicate every SUBTITLES EXT-X-MEDIA line of a rendered master into `slots` entries. Slot 0
    /// keeps the original NAME and flags; the extra slots are never auto-selected and carry a
    /// slot-suffixed NAME (AVPlayer keys options by NAME, so they must stay unique). The panel and
    /// the coordinator strip the suffix again; the SYSTEM subtitle popover shows them, which is the
    /// known cosmetic cost of this mechanism.
    private static func expandSubtitleSlots(_ master: String, slots: Int) -> String {
        guard slots > 1 else { return master }
        var out: [String] = []
        for line in master.components(separatedBy: "\n") {
            guard line.hasPrefix("#EXT-X-MEDIA:TYPE=SUBTITLES"),
                  let uriRange = line.range(of: "URI=\""),
                  let uriEnd = line.range(of: "\"", range: uriRange.upperBound..<line.endIndex),
                  let parsed = parseSubtitlePlaylistName(String(line[uriRange.upperBound..<uriEnd.lowerBound])),
                  let nameRange = line.range(of: "NAME=\""),
                  let nameEnd = line.range(of: "\"", range: nameRange.upperBound..<line.endIndex) else {
                out.append(line)
                continue
            }
            out.append(line)
            let name = String(line[nameRange.upperBound..<nameEnd.lowerBound])
            for slot in 1..<slots {
                var twin = line
                twin.replaceSubrange(uriRange.upperBound..<uriEnd.lowerBound,
                                     with: slotPlaylistName(index: parsed.index, slot: slot))
                // Recompute the NAME range on the mutated string before substituting.
                if let r = twin.range(of: "NAME=\""), let e = twin.range(of: "\"", range: r.upperBound..<twin.endIndex) {
                    twin.replaceSubrange(r.upperBound..<e.lowerBound, with: "\(name)\(slotNameSuffix)\(slot)")
                }
                twin = twin.replacingOccurrences(of: "DEFAULT=YES", with: "DEFAULT=NO")
                    .replacingOccurrences(of: "AUTOSELECT=YES", with: "AUTOSELECT=NO")
                out.append(twin)
            }
        }
        return out.joined(separator: "\n")
    }

    /// Separator between a rendition NAME and its slot number in the master's twin entries.
    static let slotNameSuffix = " \u{2007}#"

    /// The master playlist exactly as a client would receive it right now (for failure diagnostics).
    func renderedMasterPlaylist() -> String? { renderedPlaylist(named: masterName) }

    /// A synthesized playlist exactly as a client would receive it right now (for failure diagnostics).
    func renderedPlaylist(named name: String) -> String? {
        switch name {
        case masterName:
            lock.lock()
            let signaling = _signaling; let slots = _subtitleSlots
            let subtitles = _subtitles; let subtitleFlags = _subtitleFlags; let startOffset = _startOffsetSec
            lock.unlock()
            let master = map.masterPlaylist(signaling: signaling, audioRenditions: currentAudioRenditions(),
                                            bandwidth: bandwidth, mediaName: mediaName, subtitles: subtitles,
                                            subtitleFlags: subtitleFlags, iFrames: iFrames,
                                            independentSegments: independentMaster)
            return Self.insertingStart(Self.expandSubtitleSlots(master, slots: slots), offsetSec: startOffset)
        case mediaName:
            return map.mediaPlaylist()
        case SegmentMap.iFramePlaylistName:
            return iFrames ? map.iFramePlaylist() : nil
        default:
            // aud-T.m3u8 — an audio rendition: same segment grid as the video playlist, its own
            // init map and segment names.
            if let audio = audioRenditions.first(where: { $0.playlistName == name }) {
                return map.mediaPlaylist(initName: audio.initName, segmentPrefix: audio.segmentPrefix)
            }
            // sub-N-sK.m3u8 — a delay slot's twin of sub-N.m3u8; same content, same rendition.
            let slotted = Self.parseSubtitlePlaylistName(name)
            let subtitles = subtitleSnapshot().0
            guard let rendition = subtitles.first(where: {
                $0.playlistName == name || (!$0.isEmbedded && $0.index == slotted?.index)
            }) else { return nil }
            // esub-K.m3u8 — embedded track: one WebVTT file per video segment (same boundaries and
            // EXTINFs as media.m3u8, no init map), produced by the remux worker as it goes.
            if case .embedded(let sink) = rendition.source {
                return map.embeddedSubtitlePlaylist { SubtitleRendition.embeddedSegmentName(sink: sink, segment: $0) }
            }
            // sub-N.m3u8 / sub-N-sK.m3u8 — addon file: a one-segment VOD playlist covering the whole
            // timeline (cue times are playlist times; no X-TIMESTAMP-MAP needed at origin zero).
            // The body name carries the current delay GENERATION, so a freshly fetched playlist
            // always names a URL AVPlayer has not cached.
            let total = map.totalDurationSec
            lock.lock(); let generation = _subtitleGeneration; lock.unlock()
            let body = generation == 0
                ? rendition.fileName
                : Self.delayedVTTName(index: rendition.index, generation: generation)
            return [
                "#EXTM3U",
                "#EXT-X-VERSION:7",
                "#EXT-X-TARGETDURATION:\(Int(total.rounded(.up)))",
                "#EXT-X-PLAYLIST-TYPE:VOD",
                String(format: "#EXTINF:%.3f,", total),
                body,
                "#EXT-X-ENDLIST",
            ].joined(separator: "\n") + "\n"
        }
    }

    /// P4 [C-2]: the audio renditions with DEFAULT following the track AVPlayer's selection names
    /// (`selectedAudio`), so a rebuilt item starts on the track the worker produces instead of the
    /// one that was default at session start. Unknown or unmatched selection → the stored flags.
    private func currentAudioRenditions() -> [AudioRendition] {
        guard let selected = selectedAudio(), audioRenditions.contains(where: { $0.streamIndex == selected }) else {
            return audioRenditions
        }
        return audioRenditions.map {
            AudioRendition(streamIndex: $0.streamIndex, name: $0.name, language: $0.language, channels: $0.channels,
                           codecToken: $0.codecToken, isDefault: $0.streamIndex == selected)
        }
    }

    /// `#EXT-X-START:TIME-OFFSET=…,PRECISE=YES` right after `#EXT-X-VERSION` (nil = unchanged).
    static func insertingStart(_ master: String, offsetSec: Double?) -> String {
        guard let offsetSec else { return master }
        var lines = master.components(separatedBy: "\n")
        let start = String(format: "#EXT-X-START:TIME-OFFSET=%.3f,PRECISE=YES", max(0, offsetSec))
        if let i = lines.firstIndex(where: { $0.hasPrefix("#EXT-X-VERSION") }) {
            lines.insert(start, at: i + 1)
        } else {
            lines.insert(start, at: min(1, lines.count))
        }
        return lines.joined(separator: "\n")
    }

    /// Start listening on loopback and return the URL of the master playlist, or nil if no port could
    /// be bound. `completion` runs on the main queue.
    func start(masterName: String, completion: @escaping (URL?) -> Void) {
        lock.lock()
        guard listener == nil else {
            let existing = _port.map { url(port: $0, path: self.masterName) }
            lock.unlock()
            DispatchQueue.main.async { completion(existing) }
            return
        }
        lock.unlock()
        attemptStart(portOffset: 0, completion: completion)
    }

    func stop() {
        lock.lock()
        let active = listener
        listener = nil
        _port = nil
        lock.unlock()
        active?.cancel()
    }

    // MARK: - Listener health (return from background, spec 5.2.5)

    /// True once the listener died after it was ready (not a deliberate `stop()`).
    var listenerFailedAfterReady: Bool { lock.lock(); defer { lock.unlock() }; return _listenerFailedAfterReady }

    /// The health read at didBecomeActive, checked on every return and not only at start: a loopback
    /// ping (any HTTP answer = alive; the trailer server's `pingLoopback`) and the listener flag.
    /// `pingAnswered` is nil when the server has no port. `done` runs on the main queue.
    func health(done: @escaping @Sendable (_ pingAnswered: Bool?, _ listenerFailedAfterReady: Bool) -> Void) {
        lock.lock()
        let port = _port
        let failed = _listenerFailedAfterReady
        lock.unlock()
        guard let port else {
            DispatchQueue.main.async { done(nil, failed) }
            return
        }
        TrailerLocalHLS.pingLoopback(port: port, queue: listenerQueue) { [weak self] alive in
            let failedNow = self?.listenerFailedAfterReady ?? failed
            DispatchQueue.main.async { done(alive, failedNow) }
        }
    }

    /// didEnterBackground: one line with the listener's state, for the device log of the native cause.
    func noteBackground() {
        lock.lock()
        let port = _port.map(String.init) ?? "-"
        let live = listener != nil
        let failed = _listenerFailedAfterReady
        lock.unlock()
        print("[NativePlayer] background: loopback port=\(port) listener=\(live ? 1 : 0) failedAfterReady=\(failed ? 1 : 0)")
    }

    #if DEBUG
    /// `-debug.nativeBackgroundFault killListener` (T-UI-N2): cancels the listener without `stop()`, so its
    /// state handler sees a listener that died after ready, as a suspension that killed it would.
    func debugKillListener() {
        lock.lock()
        let active = listener
        lock.unlock()
        print("[NativePlayer] DEBUG fault: killing the loopback listener")
        active?.cancel()
    }
    #endif

    /// `http://127.0.0.1:{port}/{token}/{path}`
    func url(port: UInt16, path: String) -> URL {
        URL(string: "http://127.0.0.1:\(port)/\(token)/\(path)")!
    }

    // MARK: - Listener

    private func attemptStart(portOffset: UInt16, completion: @escaping (URL?) -> Void) {
        guard portOffset < 20, let nwPort = NWEndpoint.Port(rawValue: 8190 + portOffset) else {
            DispatchQueue.main.async { completion(nil) }
            return
        }
        // Loopback-only bind: nothing outside the device can reach the remuxed stream.
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: nwPort)

        let candidate: NWListener
        do {
            candidate = try NWListener(using: params)
        } catch {
            attemptStart(portOffset: portOffset + 1, completion: completion)
            return
        }

        lock.lock(); listener = candidate; lock.unlock()

        // Fires exactly once (ready OR failed), guarded so the @Sendable listener callback can't
        // race a second resolution — Swift 6 forbids mutating a captured `var` here.
        let resolved = OnceFlag()
        candidate.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                guard resolved.fire() else { return }
                let boundPort = 8190 + portOffset
                self.lock.lock(); self._port = boundPort; self.lock.unlock()
                DispatchQueue.main.async { completion(self.url(port: boundPort, path: self.masterName)) }
            case .failed, .cancelled, .waiting:
                guard resolved.fire() else {
                    // Resolved earlier: a terminal state after `.ready` that `stop()` did not cause (it
                    // clears `listener` first) is a listener that died while serving (spec 5.2.5).
                    if case .waiting = state { return }
                    self.lock.lock()
                    let isCurrent = self.listener === candidate
                    if isCurrent { self._listenerFailedAfterReady = true }
                    self.lock.unlock()
                    if isCurrent { print("[NativePlayer] loopback listener failed after ready (\(state))") }
                    return
                }
                // Stale-safe rebind: a port still held by a retired listener can leave the new one in
                // `.waiting` instead of `.failed`; either way this port is given up and the next is tried.
                candidate.cancel()
                self.lock.lock()
                let isCurrent = self.listener === candidate
                if isCurrent { self.listener = nil }
                self.lock.unlock()
                // Only a genuine bind failure re-attempts the next port. A deliberate stop() sets
                // listener=nil and cancels us — rebinding then would resurrect a stopped server.
                guard isCurrent else { return }
                self.attemptStart(portOffset: portOffset + 1, completion: completion)
            default:
                break
            }
        }
        candidate.newConnectionHandler = { [weak self] connection in
            guard let self else { connection.cancel(); return }
            // Per-connection liveness: a JIT block that outlives an abandoned request (AVPlayer cancels
            // a prefetch, or the item is torn down) should stop polling immediately, not run its full
            // timeout. The connection's terminal states flip this.
            let live = ConnLive()
            connection.stateUpdateHandler = { state in
                switch state {
                case .cancelled, .failed: live.kill()
                default: break
                }
            }
            connection.start(queue: self.connQueue)
            self.receive(connection: connection, buffer: Data(), live: live)
        }
        candidate.start(queue: listenerQueue)
    }

    // MARK: - Request handling (GET / HEAD)

    private static let maxHeaderBytes = 32 * 1024

    private func receive(connection: NWConnection, buffer: Data, live: ConnLive) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 16 * 1024) { [weak self] data, _, isComplete, error in
            guard let self else { connection.cancel(); return }
            var buffer = buffer
            if let data { buffer.append(data) }
            if error != nil || buffer.count > Self.maxHeaderBytes { connection.cancel(); return }

            guard let headerEnd = buffer.range(of: Data("\r\n\r\n".utf8)) else {
                if isComplete { connection.cancel() } else { self.receive(connection: connection, buffer: buffer, live: live) }
                return
            }
            guard let head = String(data: buffer[..<headerEnd.lowerBound], encoding: .utf8) else {
                self.send(status: "400 Bad Request", contentType: "text/plain", body: Data("Bad request".utf8), on: connection)
                return
            }
            self.handle(head: head, on: connection, live: live)
        }
    }

    private func handle(head: String, on connection: NWConnection, live: ConnLive) {
        let lines = head.components(separatedBy: "\r\n")
        let requestLine = lines.first?.split(separator: " ").map(String.init) ?? []
        let method = requestLine.first?.uppercased() ?? ""
        guard requestLine.count >= 2, method == "GET" || method == "HEAD" else {
            send(status: "405 Method Not Allowed", contentType: "text/plain", body: Data("GET/HEAD only".utf8), on: connection)
            return
        }
        var rangeHeader: String?
        for line in lines.dropFirst() {
            let pair = line.split(separator: ":", maxSplits: 1)
            if pair.count == 2, pair[0].trimmingCharacters(in: .whitespaces).lowercased() == "range" {
                rangeHeader = pair[1].trimmingCharacters(in: .whitespaces)
            }
        }
        let path = requestLine[1].split(separator: "?", maxSplits: 1).first.map(String.init) ?? requestLine[1]
        serveFile(path: path, rangeHeader: rangeHeader, isHead: method == "HEAD", on: connection, live: live)
    }

    private func serveFile(path: String, rangeHeader: String?, isHead: Bool, on connection: NWConnection, live: ConnLive) {
        let comps = path.split(separator: "/", omittingEmptySubsequences: true).map(String.init)
        guard comps.count == 2, comps[0] == token else {
            send(status: "403 Forbidden", contentType: "text/plain", body: Data("Forbidden".utf8), on: connection)
            return
        }
        let name = comps[1]
        guard !name.isEmpty, !name.contains(".."), !name.contains("/") else {
            send(status: "400 Bad Request", contentType: "text/plain", body: Data("Bad path".utf8), on: connection)
            return
        }

        // Synthesized VOD playlists — generated from the SegmentMap, never files on disk. Complete and
        // ENDLIST-terminated from the first fetch so tvOS 27 treats the stream as VOD.
        if name.hasSuffix(".m3u8") {
            guard let text = renderedPlaylist(named: name) else {
                send(status: "404 Not Found", contentType: "text/plain", body: Data("Not found".utf8), on: connection, requestPath: name)
                return
            }
            send(status: "200 OK", contentType: Self.contentType(for: name), body: Data(text.utf8), on: connection,
                 extraHeaders: ["Accept-Ranges": "bytes"], requestPath: name, isHead: isHead)
            return
        }

        // sub-N.vtt — external subtitle, downloaded + converted on first request. (esub-K-NNNNN.vtt,
        // an embedded track's per-segment file, is produced by the remux like a video segment and
        // falls through to the JIT path below.)
        if name.hasSuffix(".vtt"), SubtitleRendition.parseEmbeddedSegmentName(name) == nil {
            serveSubtitle(name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection, live: live)
            return
        }

        // iframe-NNNNN.m4s (P3): the boundary keyframe of seg-NNNNN.m4s. AVKit asks for a spread
        // of these at item load and while the finger scrubs; a request must never move the remux
        // frontier. A segment inside the producing window is awaited with the JIT poll (the device
        // spike showed AVKit prefetching the next three at load, and a 404 there switched the whole
        // rendition off); one outside the window answers 404 and AVKit shows no preview there.
        if let idx = SegmentMap.iFrameSegmentIndex(name) {
            guard iFrames else {
                send(status: "404 Not Found", contentType: "text/plain", body: Data("Not found".utf8),
                     on: connection, requestPath: name)
                return
            }
            serveIFrame(name: name, idx: idx, rangeHeader: rangeHeader, isHead: isHead, on: connection,
                        deadline: Date().addingTimeInterval(blockTimeout), live: live)
            return
        }

        // Noted before the audio-switch / JIT decisions below, so a request that repositions the
        // remux has already moved the read-ahead reference to its own segment.
        if let idx = Self.segmentIndex(name) { noteSegmentRequest(idx) }

        // init.mp4 / seg-NNNNN.m4s / esub-K-NNNNN.vtt / aud-T-init.mp4 / aud-T-NNNNN.m4s — produced
        // just-in-time by the remux; block until present. A file of a NON-active audio track makes
        // the remux switch tracks (info-panel W3) — AVPlayer only requests a rendition's files once
        // the viewer picked it, so the request IS the switch signal (W0 spike).
        // Only the SELECTED track (AVPlayer's audible media selection, relayed by the coordinator)
        // may switch production; a stale request for another rendition just waits out the JIT
        // window (and 503s), so overlapping old/new requests can't ping-pong the worker.
        if let audio = RemuxAudioTrack.parseFileName(name), audio.track != activeAudio(),
           selectedAudio() == audio.track,
           !FileManager.default.fileExists(atPath: rootDir.appendingPathComponent(name).path) {
            requestAudioTrack(audio.track, audio.segment)
            serveSegmentJIT(name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection,
                            deadline: Date().addingTimeInterval(blockTimeout), mode: .repositioned, live: live)
            return
        }
        serveSegmentJIT(name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection,
                        deadline: Date().addingTimeInterval(blockTimeout), mode: nil, live: live)
    }

    /// Serve a subtitle rendition: cached VTT if present, else download the addon file, convert
    /// SRT→WebVTT and cache. S5: a body the server knows never answers 404 — AVPlayer fails the
    /// whole item on a 404 for a DEFAULT rendition. A transport failure, a non-2xx source or a body
    /// the converter rejects is answered with an empty WebVTT track (`SubtitleBodyPlan.emptyVTT`),
    /// served under the same response rules as a real body (`serveBytes`: length, range, HEAD).
    /// Only an unknown or unparseable name answers 404; AVPlayer was never offered it.
    private func serveSubtitle(name: String, rangeHeader: String?, isHead: Bool, on connection: NWConnection,
                               live: ConnLive) {
        guard let index = Self.parseSubtitleVTTName(name)?.index,
              let rendition = subtitleSnapshot().0.first(where: { !$0.isEmbedded && $0.index == index }),
              let sourceURL = rendition.sourceURL else {
            send(status: "404 Not Found", contentType: "text/plain", body: Data("Not found".utf8),
                 on: connection, requestPath: name)
            return
        }
        // The answer (cached body, latched failure, or a fetch) is decided once under the lock.
        lock.lock()
        let cached = vttBase[rendition.index]
        let latched = unavailable[rendition.index]
        // ALWAYS the current delay, whatever generation the requesting playlist named: AVPlayer
        // caches a rendition's media playlist for the life of the item but re-fetches the VTT body
        // on every (re)selection, so the body request is the one place the new timing can land.
        // (Measured on the simulator — see the B3 report.)
        let offsetMs = _subtitleDelayMs
        lock.unlock()
        if let cached {
            let shifted = offsetMs == 0 ? cached : SubtitleVTT.shift(cached, offsetMs: offsetMs)
            serveSubtitleAnswer(.body(Data(shifted.utf8)), name: name, rangeHeader: rangeHeader, isHead: isHead,
                                on: connection)
            return
        }
        if let latched {
            serveSubtitleAnswer(.empty(latched), name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection)
            return
        }

        subtitleFetch(sourceURL) { [weak self] status, data in
            guard let self else { connection.cancel(); return }
            guard live.alive else { connection.cancel(); return }   // client gave up during the download
            let outcome = SubtitleBodyPlan.outcome(status: status, data: data, stripSdh: self.stripSdh)
            // Re-read the delay AFTER the (up to 10 s) download: the user may have adjusted
            // it while the fetch was in flight, and the captured offsetMs would serve the
            // freshly selected subtitle with stale timing (Codex, final branch review).
            // A cached body wins over any failure, whichever completion lands first. This
            // request's answer is decided here, under the lock, with THIS fetch's own reason.
            self.lock.lock()
            switch outcome {
            case .vtt(let vtt):
                self.vttBase[rendition.index] = vtt
                self.unavailable[rendition.index] = nil
            case .empty(let reason):
                if self.vttBase[rendition.index] == nil { self.unavailable[rendition.index] = reason }
            }
            let base = self.vttBase[rendition.index]
            let currentOffsetMs = self._subtitleDelayMs
            self.lock.unlock()
            let answer: SubtitleBodyPlan.Answer
            if let base {
                let shifted = currentOffsetMs == 0 ? base : SubtitleVTT.shift(base, offsetMs: currentOffsetMs)
                answer = .body(Data(shifted.utf8))
                print("[HLS] subtitle \(rendition.index) ready (\(answer.data.count)b, \(rendition.name), delay \(currentOffsetMs)ms)")
            } else {
                // base == nil only when this outcome was a failure.
                let reason: SubtitleBodyPlan.Reason
                if case .empty(let r) = outcome { reason = r } else { reason = .unconvertible }
                answer = .empty(reason)
                print("[HLS] subtitle \(rendition.index) empty (\(reason.logToken), \(sourceURL.host ?? "?"))")
            }
            self.serveSubtitleAnswer(answer, name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection)
        }
    }

    /// Serve a decided subtitle answer under the same response rules as any body (`serveBytes`);
    /// the answer travels with it so the DEBUG wire record names this request's own reason.
    private func serveSubtitleAnswer(_ answer: SubtitleBodyPlan.Answer, name: String, rangeHeader: String?,
                                     isHead: Bool, on connection: NWConnection) {
        serveBytes(answer.data, name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection,
                   subtitleAnswer: answer)
    }

    /// How a JIT request decided to wait, fixed on FIRST evaluation. A `.poll` request (in-window when
    /// it arrived) must NEVER fire a reposition later — a stale pre-seek poll seeing the window move
    /// would otherwise yank production back and ping-pong against the new seek target (observed live:
    /// seg-2's poll repositioning 21→2→21). Only a request that was OUT of window on arrival
    /// repositions, exactly once.
    private enum JITMode { case poll, repositioned }

    /// `iframe-NNNNN.m4s`: the produced segment's first sample (see `IFrameFragment`). A segment not
    /// produced yet but inside the producing window is polled until `deadline`; outside it, 404. Never
    /// moves the remux frontier.
    private func serveIFrame(name: String, idx: Int, rangeHeader: String?, isHead: Bool,
                             on connection: NWConnection, deadline: Date, live: ConnLive) {
        guard live.alive else { connection.cancel(); return }
        guard idx >= 1, idx <= map.count else {
            send(status: "404 Not Found", contentType: "text/plain", body: Data("Out of range".utf8),
                 on: connection, requestPath: name)
            return
        }
        let segURL = rootDir.appendingPathComponent(String(format: "seg-%05d.m4s", idx))
        if let data = try? Data(contentsOf: segURL, options: .mappedIfSafe) {
            // Trim in every build (C20): a segment the trimmer cannot cut answers 404 and never goes
            // out whole, which is the shape the spike saw break a remux mid-play.
            let mode = iFrameServeMode
            guard let body = IFrameFragment.body(for: data, mode: mode) else {
                #if DEBUG
                print("[HLS] iframe \(name) not cut (mode=\(mode.rawValue), seg \(data.count)b) → 404")
                #endif
                send(status: "404 Not Found", contentType: "text/plain", body: Data("Not cut".utf8),
                     on: connection, requestPath: name)
                return
            }
            #if DEBUG
            NSLog("[HLS] iframe %@ from seg (%ld → %ld bytes, mode=%@)", name, data.count, body.count, mode.rawValue)
            #endif
            serveBytes(body, name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection)
            return
        }
        let (producing, pending, parked) = producingInfo()
        let inWindow = RemuxWindow.covers(idx, producing: producing, pending: pending,
                                          parkedAfterFailure: parked, margin: blockMargin)
        guard inWindow, Date() < deadline else {
            send(status: "404 Not Found", contentType: "text/plain", body: Data("Not produced".utf8),
                 on: connection, requestPath: name)
            return
        }
        connQueue.asyncAfter(deadline: .now() + 0.12) { [weak self] in
            self?.serveIFrame(name: name, idx: idx, rangeHeader: rangeHeader, isHead: isHead,
                              on: connection, deadline: deadline, live: live)
        }
    }

    /// Serve a media file if it exists; otherwise wait (async re-scheduling, no thread held) up to
    /// `deadline`, then 503 — ALWAYS answering inside CoreMedia's ~6s no-response window. A request
    /// outside the producing window on arrival — far forward seek OR backward seek into an unproduced
    /// hole — repositions the remux once and waits; a `.poll` request whose window moves away fast-503s
    /// (a newer seek won). Past the last segment → 404; abandoned connection → stop immediately.
    private func serveSegmentJIT(name: String, rangeHeader: String?, isHead: Bool,
                                 on connection: NWConnection, deadline: Date,
                                 mode: JITMode?, live: ConnLive) {
        guard live.alive else { connection.cancel(); return }   // client gave up mid-block
        let fileURL = rootDir.appendingPathComponent(name)
        if let data = try? Data(contentsOf: fileURL, options: .mappedIfSafe) {
            serveBytes(data, name: name, rangeHeader: rangeHeader, isHead: isHead, on: connection)
            return
        }

        var mode = mode
        if let idx = Self.segmentIndex(name) {
            if idx < 1 || idx > map.count {
                send(status: "404 Not Found", contentType: "text/plain", body: Data("Out of range".utf8),
                     on: connection, requestPath: name)
                return
            }
            let (producing, pending, parked) = producingInfo()
            let inWindow = RemuxWindow.covers(idx, producing: producing, pending: pending,
                                              parkedAfterFailure: parked, margin: blockMargin)
            switch (mode, inWindow) {
            case (nil, true):
                mode = .poll
            case (nil, false):
                requestReposition(idx)
                mode = .repositioned
            case (.poll, false), (.repositioned, false):
                // The window moved away from this request (a newer seek won, or the worker parked after
                // a failure) — pending == idx implies inWindow, so reaching this arm already means
                // production is not headed here. Fail fast: if AVPlayer still wants this segment its retry
                // arrives as a fresh request and re-decides (including a fresh reposition).
                send(status: "503 Service Unavailable", contentType: "text/plain",
                     body: Data("Superseded".utf8), on: connection,
                     extraHeaders: ["Retry-After": "1"], requestPath: name)
                return
            default:
                break
            }
        }

        if Date() >= deadline {
            send(status: "503 Service Unavailable", contentType: "text/plain", body: Data("Remux timeout".utf8),
                 on: connection, extraHeaders: ["Retry-After": "1"], requestPath: name)
            return
        }
        connQueue.asyncAfter(deadline: .now() + 0.12) { [weak self] in
            self?.serveSegmentJIT(name: name, rangeHeader: rangeHeader, isHead: isHead,
                                  on: connection, deadline: deadline, mode: mode, live: live)
        }
    }

    /// `subtitleAnswer`: set only for a known subtitle body (S5); it feeds the DEBUG wire record.
    private func serveBytes(_ data: Data, name: String, rangeHeader: String?, isHead: Bool, on connection: NWConnection,
                            subtitleAnswer: SubtitleBodyPlan.Answer? = nil) {
        let ctype = Self.contentType(for: name)
        if let rangeHeader, let (start, end) = Self.parseRange(rangeHeader, total: data.count) {
            send(status: "206 Partial Content", contentType: ctype, body: data.subdata(in: start..<(end + 1)),
                 on: connection, extraHeaders: [
                    "Content-Range": "bytes \(start)-\(end)/\(data.count)",
                    "Accept-Ranges": "bytes",
                 ], requestPath: name, isHead: isHead, subtitleAnswer: subtitleAnswer)
        } else {
            send(status: "200 OK", contentType: ctype, body: data, on: connection,
                 extraHeaders: ["Accept-Ranges": "bytes"], requestPath: name, isHead: isHead,
                 subtitleAnswer: subtitleAnswer)
        }
    }

    /// Parse the 1-based segment index from `seg-NNNNN.m4s`, `esub-K-NNNNN.vtt` or `aud-T-NNNNN.m4s`,
    /// or nil for init segments / anything else.
    static func segmentIndex(_ name: String) -> Int? {
        if let embedded = SubtitleRendition.parseEmbeddedSegmentName(name) { return embedded.segment }
        if let audio = RemuxAudioTrack.parseFileName(name) { return audio.segment }
        guard name.hasPrefix("seg-"), name.hasSuffix(".m4s") else { return nil }
        return Int(name.dropFirst(4).dropLast(4))
    }

    // MARK: - Response

    private func send(status: String, contentType: String, body: Data, on connection: NWConnection,
                      extraHeaders: [String: String] = [:], requestPath: String? = nil, isHead: Bool = false,
                      subtitleAnswer: SubtitleBodyPlan.Answer? = nil) {
        #if DEBUG
        // Request log: shows exactly what AVPlayer fetched (and where it stopped) during device runs.
        if let requestPath { print("[HLS] \(status.prefix(3)) \(isHead ? "HEAD " : "")\(requestPath) (\(body.count)b)") }
        #endif
        var head = "HTTP/1.1 \(status)\r\n"
        head += "Content-Type: \(contentType)\r\n"
        head += "Content-Length: \(body.count)\r\n"
        for (k, v) in extraHeaders { head += "\(k): \(v)\r\n" }
        head += "Cache-Control: no-store\r\n"
        head += "Connection: close\r\n\r\n"
        // Send the header and body as two ordered sends (NWConnection preserves order) rather than
        // concatenating — that keeps the (memory-mapped) segment body from being copied into a second
        // full-size buffer, which on concurrent large-segment serves is a real transient-memory spike.
        let headData = Data(head.utf8)
        #if DEBUG
        // Only a send that carries a subtitle answer is recorded (so never an unknown index). A GET is
        // recorded when its body send completed, a HEAD when its headers did; a GET with an empty body
        // has no body send and is not recorded.
        let wireNote = subtitleWireNote(requestPath: requestPath, status: status, body: body, isHead: isHead,
                                        answer: subtitleAnswer)
        #endif
        if isHead || body.isEmpty {
            connection.send(content: headData, completion: .contentProcessed { error in
                #if DEBUG
                if error == nil, isHead { wireNote?() }
                #endif
                connection.cancel()
            })
        } else {
            connection.send(content: headData, completion: .contentProcessed { _ in })
            connection.send(content: body, completion: .contentProcessed { error in
                #if DEBUG
                if error == nil { wireNote?() }
                #endif
                connection.cancel()
            })
        }
    }

    #if DEBUG
    /// S5 probe: for a send carrying a subtitle answer, the note that records it once the send
    /// completed (the caller fires it from the right completion); nil for any other send. The record
    /// is built from the request's own answer alone (`SubtitleBodyPlan.wireRecord`).
    private func subtitleWireNote(requestPath: String?, status: String, body: Data, isHead: Bool,
                                  answer: SubtitleBodyPlan.Answer?) -> (@Sendable () -> Void)? {
        guard let answer, let requestPath,
              let index = Self.parseSubtitleVTTName(requestPath)?.index else { return nil }
        let record = SubtitleBodyPlan.wireRecord(answer: answer, isHead: isHead,
                                                 status: Int(status.prefix(3)) ?? 0, bytes: body.count)
        return { [weak self] in
            guard let self else { return }
            self.lock.lock()
            if isHead {
                self._subtitleWireHead[index] = record
            } else {
                self._subtitleWire[index] = record
                self._subtitleWireHistory[index, default: []].append(record)
            }
            self.lock.unlock()
        }
    }

    /// S5 probe: the last completed GET body send per subtitle index (`SubtitleBodyPlan.wireRecord`).
    func subtitleWireLog() -> [Int: String] {
        lock.lock(); defer { lock.unlock() }
        return _subtitleWire
    }

    /// S5 probe: every completed GET body send per subtitle index, in completion order.
    func subtitleWireHistory(index: Int) -> [String] {
        lock.lock(); defer { lock.unlock() }
        return _subtitleWireHistory[index] ?? []
    }

    /// S5 probe: the last completed HEAD per subtitle index; never mixed into the GET log.
    func subtitleHeadWireLog() -> [Int: String] {
        lock.lock(); defer { lock.unlock() }
        return _subtitleWireHead
    }
    #endif

    private static func contentType(for name: String) -> String {
        if name.hasSuffix(".m3u8") { return "application/vnd.apple.mpegurl" }
        if name.hasSuffix(".mp4") { return "video/mp4" }
        if name.hasSuffix(".m4s") { return "video/iso.segment" }
        if name.hasSuffix(".vtt") { return "text/vtt" }
        return "application/octet-stream"
    }

    /// Parse a single `bytes=start-end` / `bytes=start-` / `bytes=-suffix` range against `total`.
    private static func parseRange(_ header: String, total: Int) -> (Int, Int)? {
        guard total > 0, let eq = header.firstIndex(of: "="),
              header[..<eq].trimmingCharacters(in: .whitespaces).lowercased() == "bytes" else { return nil }
        let spec = header[header.index(after: eq)...].split(separator: ",").first.map(String.init) ?? ""
        let parts = spec.split(separator: "-", maxSplits: 1, omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 2 else { return nil }
        let start: Int, end: Int
        if parts[0].isEmpty {
            guard let suffix = Int(parts[1]), suffix > 0 else { return nil }
            start = max(0, total - suffix); end = total - 1
        } else {
            guard let s = Int(parts[0]) else { return nil }
            start = s
            end = parts[1].isEmpty ? total - 1 : min(Int(parts[1]) ?? (total - 1), total - 1)
        }
        guard start >= 0, start <= end, start < total else { return nil }
        return (start, end)
    }
}
