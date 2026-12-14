import Foundation

/// mpv subtitle files and the stream's request headers (spec
/// `docs/research/mpv-sidecar-headers-2026-12-14/spec.md`, §1). mpv's `http-header-fields` is global
/// on the handle: an in-core `sub-add <url>` sends every stream header to the file's host, and FFmpeg
/// replays them on a redirect. So with stream headers, mpv never fetches a subtitle over the network
/// itself: every http(s) file is fetched by the app (`MPVSidecarDownloader`), with the stream's headers
/// only on the stream's own origin (`SidecarHeaderScope`, the rule Aether's add-on files use), and mpv
/// gets the local copy. Header-free streams keep the in-core fetch, byte for byte. Pure.
nonisolated enum MPVSidecarRoute: Equatable {
    /// mpv fetches `source` itself (no stream headers set, or a local file).
    case core
    /// The app fetches `url`; `sendStreamHeaders` = the stream's headers go on the first request
    /// (same origin, stream not credentialed; decisions M1, M2). They never survive an off-origin hop.
    case download(URL, sendStreamHeaders: Bool)
    /// Never loaded (decision M3): with stream headers, a source that is neither http(s) with a host
    /// nor a local file. mpv's other protocols could carry the headers.
    case refuse

    static func route(source: String, stream: URL, headers: [String: String]) -> MPVSidecarRoute {
        if headers.isEmpty { return .core }
        if isLocal(source) { return .core }
        guard let url = URL(string: source),
              let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = url.host, !host.isEmpty
        else { return .refuse }
        let credentialed = SidecarHeaderScope.isCredentialed(headers)
        let send = SidecarHeaderScope.aetherHeaders(file: url, stream: stream, credentialed: credentialed) == nil
        return .download(url, sendStreamHeaders: send)
    }

    /// An absolute POSIX path, or a `file:` URL with no host (or `localhost`) and an absolute path.
    static func isLocal(_ source: String) -> Bool {
        if source.hasPrefix("/") { return true }
        guard source.lowercased().hasPrefix("file:"), let url = URL(string: source),
              url.scheme?.lowercased() == "file" else { return false }
        let host = (url.host ?? "").lowercased()
        guard host.isEmpty || host == "localhost" else { return false }
        return url.path.hasPrefix("/")
    }
}

/// The downloader's decisions (spec §2, §6). Pure.
nonisolated enum MPVSidecarFetchCheck {
    /// Per file. Text subtitles are KB and ASS with embedded fonts a few MB, but a bitmap track
    /// (`.sup`, `.sub`) runs to tens of MB; the body streams to disk, so this bounds disk, not memory.
    static let maxBytes: Int64 = 96 * 1024 * 1024
    /// Everything this controller has on disk at once, finished copies and downloads in progress.
    static let budgetBytes: Int64 = 256 * 1024 * 1024
    /// Downloads running at once; the `sub-add` stage stays one at a time, in queue order.
    static let maxConcurrentDownloads = 3
    /// Before the first body byte: a media server may extract the subtitle on demand first (Jellyfin
    /// can take 25 s and more; code r5 P2 #2).
    static let firstByteTimeoutSec: TimeInterval = 90
    /// After the first body byte: no bytes for this long fails the download (a stalled host).
    static let stallTimeoutSec: TimeInterval = 15
    /// The URLSession per-request (inactivity) backstop; the watchdog below decides first.
    static var requestTimeoutSec: TimeInterval { firstByteTimeoutSec + 5 }
    /// The whole transfer (code r3 P2 #2): long enough for a `maxBytes` file at
    /// `slowestSupportedBytesPerSec` while bytes keep arriving; a stall still ends at
    /// `requestTimeoutSec`.
    static let resourceTimeoutSec: TimeInterval = 900
    /// 2 Mbit/s, a slow but ordinary connection.
    static let slowestSupportedBytesPerSec: Int64 = 250_000

    /// The downloader's watchdog, one decision for both waits: before the first body byte the
    /// first-byte limit runs from the start; after it, the stall limit runs from the latest byte.
    static func timedOut(startedAt: TimeInterval, lastByteAt: TimeInterval?, now: TimeInterval,
                         firstByte: TimeInterval = firstByteTimeoutSec, stall: TimeInterval = stallTimeoutSec) -> Bool {
        guard let lastByteAt else { return now - startedAt > firstByte }
        return now - lastByteAt > stall
    }

    enum Failure: String, Equatable, Sendable {
        case status, tooLarge, budget, empty, transport, cancelled, write, refused, capped, loadFailed
    }

    /// On the response: go on, or stop now.
    static func response(status: Int, expectedLength: Int64) -> Failure? {
        guard (200...299).contains(status) else { return .status }
        if expectedLength > maxBytes { return .tooLarge }
        return nil
    }

    /// While the body arrives: `received` for this file, `othersOnDisk` for everything else (finished
    /// copies plus the other downloads' bytes so far).
    static func body(received: Int64, othersOnDisk: Int64 = 0, reserve: Int64 = 0) -> Failure? {
        if received > maxBytes { return .tooLarge }
        if othersOnDisk + received > budgetBytes - reserve { return .budget }
        return nil
    }

    /// The parts of an authentication challenge the decision reads (from `URLProtectionSpace`).
    struct ChallengeSpace: Equatable, Sendable {
        var host: String
        var port: Int
        /// `URLProtectionSpace.protocol`: "http" / "https".
        var scheme: String?
        var isProxy: Bool
        /// `URLProtectionSpace.authenticationMethod`.
        var method: String
    }

    /// An authentication challenge (code r1 P2 #1, r2 P2 #1): answered only with the subtitle URL's own
    /// user and password, only for a Basic or Digest challenge of that URL's own origin (the protection
    /// space AND the request it arrived on), never from a proxy, and only once. Never the stream's
    /// credentials, never after a hop to another origin.
    static func answersChallenge(_ space: ChallengeSpace, challenger: URL, remote: URL,
                                 previousFailures: Int) -> Bool {
        guard previousFailures == 0, !space.isProxy,
              space.method == NSURLAuthenticationMethodHTTPBasic || space.method == NSURLAuthenticationMethodHTTPDigest,
              let user = remote.user, !user.isEmpty,
              let scheme = space.scheme?.lowercased(), scheme == "http" || scheme == "https",
              SidecarHeaderScope.sameOrigin(challenger, stream: remote) else { return false }
        var parts = URLComponents()
        parts.scheme = scheme
        parts.host = space.host.contains(":") && !space.host.hasPrefix("[") ? "[\(space.host)]" : space.host
        parts.port = space.port
        guard let spaceURL = parts.url else { return false }
        return SidecarHeaderScope.sameOrigin(spaceURL, stream: remote)
    }

    /// A VobSub `.idx` names its picture data by basename: the `.sub` beside it must come along (code
    /// r2 P2 #2). The same URL with the path's extension swapped, query kept; nil for anything else.
    static func companion(for remote: URL) -> URL? {
        guard remote.pathExtension.lowercased() == "idx",
              var parts = URLComponents(url: remote, resolvingAgainstBaseURL: false) else { return nil }
        let path = parts.percentEncodedPath
        guard let dot = path.lastIndex(of: ".") else { return nil }
        parts.percentEncodedPath = String(path[..<dot]) + (path.hasSuffix("IDX") ? ".SUB" : ".sub")
        return parts.url
    }

    /// The local name of a companion: the job's copy with `.sub` for `.idx`.
    static func companionLocalPath(for localPath: String) -> String? {
        guard localPath.lowercased().hasSuffix(".idx") else { return nil }
        return String(localPath.dropLast(4)) + ".sub"
    }

    /// Which downloads to start and which to stop (code r1 P2 #3, r2 P2 #3), one decision:
    /// `wanted` in queue order (`MPVSubtitleSideLoadQueue.downloadsWanted`), `running` oldest first,
    /// `done` waiting for their job. At most `limit` run at once, counting every running download;
    /// when a wanted file has no room, running downloads that are no longer wanted are stopped,
    /// newest first (they start again when wanted).
    struct FetchPlan: Equatable, Sendable {
        var start: [String]
        var cancel: [String]
        /// Finished copies no longer wanted (displaced by higher-ranked files): deleted, so they stop
        /// counting against the budget (code r6 P2 #2); fetched again if wanted again.
        var evict: [String] = []
    }

    /// Room the head of the queue (the job holding the slot) always keeps: a full VobSub pair at
    /// the per-file cap. Speculative downloads (every other wanted one) must fit in the budget minus
    /// this (code r6 P2 #2), so they can never starve the file the viewer is waiting for.
    static let headReserveBytes: Int64 = 2 * maxBytes

    /// A speculative download that ran into the head's reserve is not a failure of its job: it waits
    /// (deferred) and runs again, with the full budget, once its job holds the slot.
    static func defers(_ result: MPVSidecarDownloader.Result, speculative: Bool) -> Bool {
        speculative && result == .failed(.budget)
    }

    /// The reserve a download runs with: none for the head, `headReserveBytes` for speculative work.
    static func reserve(speculative: Bool) -> Int64 { speculative ? headReserveBytes : 0 }

    /// `deferred`: speculative downloads that hit the budget; they start again only as `head`.
    static func fetchPlan(wanted: [String], running: [String], done: Set<String>, limit: Int,
                          deferred: Set<String> = [], head: String? = nil) -> FetchPlan {
        let wantedSet = Set(wanted)
        let missing = wanted.filter {
            !running.contains($0) && !done.contains($0) && (!deferred.contains($0) || $0 == head)
        }
        let evict = done.filter { !wantedSet.contains($0) }.sorted()
        var room = limit - running.count
        var cancel: [String] = []
        for path in running.reversed() where !wantedSet.contains(path) && room < missing.count {
            cancel.append(path)
            room += 1
        }
        return FetchPlan(start: Array(missing.prefix(max(0, room))), cancel: cancel, evict: evict)
    }

    /// When the task ends: accept the body (nil) or fail.
    static func completion(status: Int?, received: Int64, transportError: Bool,
                           onDisk: Int64) -> Failure? {
        if transportError { return .transport }
        guard let status, (200...299).contains(status) else { return .status }
        if received > maxBytes { return .tooLarge }
        if received == 0 { return .empty }
        if onDisk + received > budgetBytes { return .budget }
        return nil
    }

    /// An attempt's commit (code r4 P2 #2): every file already passed its own per-file checks while
    /// it arrived; together they answer only to the disk budget.
    static func commit(total: Int64, othersOnDisk: Int64, reserve: Int64 = 0) -> Failure? {
        othersOnDisk + total > budgetBytes - reserve ? .budget : nil
    }

    /// Cookies a subtitle host sets while one download follows its redirects (code r6 P2 #1). One
    /// jar per download, never stored, never shared: a cookie goes back only to the exact origin
    /// (scheme, host, effective port) that set it, on a hop the redirect rule follows. A stream
    /// header never enters it, and a cookie never reaches any other origin. Pure.
    struct CookieJar: Equatable, Sendable {
        private(set) var byOrigin: [String: [String: String]] = [:]

        static func originKey(_ url: URL) -> String? {
            guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
                  let host = url.host?.lowercased(), !host.isEmpty else { return nil }
            let port = url.port ?? (scheme == "https" ? 443 : 80)
            return "\(scheme)://\(host):\(port)"
        }

        /// A response from `url` set these cookies (`expired`: Max-Age 0 or a past date removes one).
        mutating func store(_ cookies: [(name: String, value: String, expired: Bool)], from url: URL) {
            guard let key = Self.originKey(url) else { return }
            var jar = byOrigin[key] ?? [:]
            for cookie in cookies where !cookie.name.isEmpty {
                jar[cookie.name] = cookie.expired ? nil : cookie.value
            }
            byOrigin[key] = jar.isEmpty ? nil : jar
        }

        /// The `Cookie` header for a request to `url`: only what `url`'s own origin set.
        func header(for url: URL) -> String? {
            guard let key = Self.originKey(url), let jar = byOrigin[key], !jar.isEmpty else { return nil }
            return jar.keys.sorted().map { "\($0)=\(jar[$0]!)" }.joined(separator: "; ")
        }
    }

    enum Redirect: Equatable, Sendable {
        case follow(keepHeaders: Bool)
        case refuse
    }

    /// One redirect hop. The stream's headers survive only while the request still carries them and
    /// the target is on the stream's origin; once dropped they never come back.
    static func redirect(to target: URL, stream: URL, carrying: Bool) -> Redirect {
        guard let scheme = target.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = target.host, !host.isEmpty else { return .refuse }
        return .follow(keepHeaders: carrying && SidecarHeaderScope.sameOrigin(target, stream: stream))
    }

    /// `<generation>-<serial>.<ext>`: the remote path's extension when it is 1-5 ASCII letters or
    /// digits, else `srt` (mpv picks the parser from the content, the extension is a hint).
    static func localName(generation: Int, serial: Int, remote: URL) -> String {
        let ext = remote.pathExtension.lowercased()
        let ok = (1...5).contains(ext.count) && ext.unicodeScalars.allSatisfy {
            ($0.value >= 48 && $0.value <= 57) || ($0.value >= 97 && $0.value <= 122)
        }
        return "\(generation)-\(serial).\(ok ? ext : "srt")"
    }
}
