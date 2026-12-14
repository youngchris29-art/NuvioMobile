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
    static let requestTimeoutSec: TimeInterval = 15
    static let resourceTimeoutSec: TimeInterval = 30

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
    static func body(received: Int64, othersOnDisk: Int64 = 0) -> Failure? {
        if received > maxBytes { return .tooLarge }
        if othersOnDisk + received > budgetBytes { return .budget }
        return nil
    }

    /// An authentication challenge: answered only with the subtitle URL's own user and password, only
    /// from that URL's origin, and only once. Never for the stream's credentials, never after a hop
    /// to another origin.
    static func answersChallenge(from challenger: URL, remote: URL, previousFailures: Int) -> Bool {
        guard previousFailures == 0, let user = remote.user, !user.isEmpty else { return false }
        return SidecarHeaderScope.sameOrigin(challenger, stream: remote)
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
