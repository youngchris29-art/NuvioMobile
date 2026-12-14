import Foundation

/// One rule for whether a subtitle file listed with a stream (a declared sidecar or an add-on file) may
/// receive the stream's request headers: only on the stream's exact origin, the same scheme (http or
/// https, no upgrade), host and effective port, as AetherEngine's own `resolvedSubtitleHeaders` gate.
/// Hosts are compared as Foundation's `URL.host` spells them (lowercased), never DNS-normalized, so two
/// spellings of one host (IPv6 forms, IDN vs punycode, a trailing dot) count as different origins.
/// Path, query, fragment and userinfo never matter. Evidence and spec:
/// `docs/research/aether-sidecar-headers-2026-12-14/` (engine-check, spec).
enum SidecarHeaderScope {
    /// Header names that carry a login (lowercased). A stream carrying any of them never forwards its
    /// headers to an add-on file, even on its own origin (the pre-existing add-on rule, kept).
    static let credentialHeaderNames: Set<String> = ["authorization", "cookie", "proxy-authorization"]

    static func isCredentialed(_ headers: [String: String]) -> Bool {
        headers.keys.contains { credentialHeaderNames.contains($0.lowercased()) }
    }

    static func sameOrigin(_ file: URL, stream: URL) -> Bool {
        guard let scheme = stream.scheme?.lowercased(), scheme == "http" || scheme == "https",
              file.scheme?.lowercased() == scheme,
              let streamHost = stream.host?.lowercased(), !streamHost.isEmpty,
              let fileHost = file.host?.lowercased(), fileHost == streamHost
        else { return false }
        return effectivePort(file, scheme) == effectivePort(stream, scheme)
    }

    /// The engine's `ExternalSubtitleTrack.httpHeaders` for one file: nil lets the engine forward the
    /// stream's headers (it gates them to the same origin itself), `[:]` sends none. Cross-origin files
    /// are always `[:]`, so the fork never relies on the engine's gate; same-origin files keep what they
    /// had (declared sidecars nil, add-on files `[:]` when the stream is credentialed).
    static func aetherHeaders(file: URL, stream: URL, credentialed: Bool) -> [String: String]? {
        sameOrigin(file, stream: stream) && !credentialed ? nil : [:]
    }

    private static func effectivePort(_ url: URL, _ scheme: String) -> Int {
        url.port ?? (scheme == "https" ? 443 : 80)
    }
}
