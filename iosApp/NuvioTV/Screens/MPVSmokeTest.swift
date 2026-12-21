import SharedCore
import AVKit
import SwiftUI

#if DEBUG
/// UI-level player smoke: when `debug.mpvSmokeURL` holds a source URL, the root view presents the
/// real `PlayerScreen` (engine routing included) shortly after launch. The native engine is ON by
/// default (beta.13+), so compatible files land on the native AVPlayer screen — handy for headed
/// info-panel checks; write `player.nativeDolbyVision -bool NO` first to force the full libmpv
/// path: event-driven property cache, track-list walks on the event queue, progress saves, and
/// the `[MPVStats]` first-90s diagnostics.
///
/// Sim workflow (mirrors `debug.remuxSmokeURL` — see RemuxSmokeTest.swift):
///   xcrun simctl spawn <dev> defaults write com.nuvio.media.NuvioTV debug.mpvSmokeURL -string '<url>'
///   xcrun simctl launch --console-pty <dev> com.nuvio.media.NuvioTV     # grep [MPVSmoke]/[MPVStats]
///   xcrun simctl spawn <dev> defaults delete com.nuvio.media.NuvioTV debug.mpvSmokeURL
///
/// `debug.mpvSmokeDelaySec` (default 2) holds presentation until app bootstrap settles.
struct MPVSmokeModifier: ViewModifier {
    @State private var context: PlaybackContext?
    @State private var armed = false
    /// `debug.avplayerUIURL`: present a bare AVPlayerViewController on an arbitrary URL (e.g. Apple's
    /// reference HLS stream) — a control for what the SIMULATOR's system panel shows (Subtitles /
    /// Audio tabs) independent of our synthesized master.
    @State private var bareURL: URL?
    /// `debug.mpvSmokePostPlay` YES (P5 B22 legs): the id of the post-play More Like This title
    /// the player handed back, shown by the 1 pt `debug_postPlayOpened` label.
    @State private var smokeOpened = ""

    func body(content: Content) -> some View {
        content
            .onAppear {
                if !armed, let raw = UserDefaults.standard.string(forKey: "debug.avplayerUIURL"), let url = URL(string: raw) {
                    armed = true
                    DispatchQueue.main.asyncAfter(deadline: .now() + 3) { bareURL = url }
                    return
                }
                guard !armed,
                      let raw = UserDefaults.standard.string(forKey: "debug.mpvSmokeURL"),
                      let url = URL(string: raw) else { return }
                armed = true
                let delay = max(UserDefaults.standard.double(forKey: "debug.mpvSmokeDelaySec"), 2)
                DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                    print("[MPVSmoke] presenting PlayerScreen for \(url)")
                    let poster = UserDefaults.standard.string(forKey: "debug.mpvSmokePosterURL")
                    // `debug.mpvSmokeSeries` YES (P5 B23 legs): a series context, so the
                    // Remember Speed row shows. Movies (the default) never show it.
                    let smokeSeries = UserDefaults.standard.bool(forKey: "debug.mpvSmokeSeries")
                    // `debug.mpvSmokeSubtitleURL` <url> (P5 B19 legs): one external "Smoke EN" subtitle.
                    let smokeSubtitles: [SubtitleFile] = UserDefaults.standard
                        .string(forKey: "debug.mpvSmokeSubtitleURL")
                        .map { [SubtitleFile(url: $0, language: "en",
                                             // `debug.mpvSmokeSubtitleName` (S5 W4 G5 leg): a long title.
                                             name: UserDefaults.standard.string(forKey: "debug.mpvSmokeSubtitleName") ?? "Smoke EN")] } ?? []
                    var ctx = PlaybackContext(
                        url: url, title: "MPV Smoke", contentType: smokeSeries ? "series" : "movie",
                        parentMetaId: smokeSeries ? "smoke-series" : "smoke-mpv",
                        videoId: smokeSeries ? "smoke-series:1:1" : "smoke-mpv",
                        season: smokeSeries ? 1 : nil, episode: smokeSeries ? 1 : nil, poster: poster, background: nil,
                        providerName: nil, providerAddonId: nil,
                        streamTitle: "Smoke.Release.2160p.WEB-DL", streamSubtitle: nil, externalSubtitles: smokeSubtitles,
                        owner: PlaybackOwner.capture(),
                        // Info-tab header content for headed sim checks (poster optional).
                        synopsis: "Headless smoke run. This synopsis exists so the native player's Info tab header can be checked in the simulator without a signed-in catalog."
                    )
                    // `debug.mpvSmokeStartOver`: ignore the saved progress of earlier runs. The UI
                    // legs set it so a hold-step leg never starts a few seconds before the
                    // fixture's end (the P1 legs hit EOF once the saved position passed ~560 s).
                    ctx.startFromBeginning = UserDefaults.standard.bool(forKey: "debug.mpvSmokeStartOver")
                    // `debug.mpvSmokeRequestHeaders` "Name: value" (sidecar-headers leg): stream
                    // headers on the smoke context, so its subtitle file takes the download route.
                    if let raw = UserDefaults.standard.string(forKey: "debug.mpvSmokeRequestHeaders"),
                       let colon = raw.firstIndex(of: ":") {
                        let name = raw[..<colon].trimmingCharacters(in: .whitespaces)
                        let value = raw[raw.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                        if !name.isEmpty { ctx.requestHeaders = [name: value] }
                    }
                    // `debug.mpvSmokeAudioDelayMs` <int> (P5 N1 legs): a stream audio-delay hint.
                    if UserDefaults.standard.object(forKey: "debug.mpvSmokeAudioDelayMs") != nil {
                        ctx.streamAudioDelayMs = UserDefaults.standard.integer(forKey: "debug.mpvSmokeAudioDelayMs")
                    }
                    // `debug.mpvSmokeEngine` native|mpv|aether (P4 legs, Aether W3-A): force the
                    // engine. A forced native engine skips the probe and the silent mpv fallback
                    // (`PlayerScreen.shown`), so a native leg can never quietly pass on mpv. A forced
                    // Aether engine opens the Aether controller behind the shared chrome; its
                    // fallback still hands off to mpv (`SmokeAetherScreen`, until `PlayerScreen`
                    // dispatches `.aether` itself, W3-C).
                    switch UserDefaults.standard.string(forKey: "debug.mpvSmokeEngine")?.lowercased() {
                    case "native": ctx.forcedEngine = .native
                    case "mpv": ctx.forcedEngine = .mpv
                    case "aether": ctx.forcedEngine = .aether
                    default: break
                    }
                    // `debug.mpvSmokeResumeSec` <sec> (P5 B22 legs): start near the end of a short fixture.
                    if UserDefaults.standard.object(forKey: "debug.mpvSmokeResumeSec") != nil {
                        ctx.resumeAtSec = UserDefaults.standard.double(forKey: "debug.mpvSmokeResumeSec")
                    }
                    // spec-mpv-return §5.3 (legs M5, M6): `debug.mpvSmokeLaunchSource autoPlay|nextEpisode`.
                    switch UserDefaults.standard.string(forKey: "debug.mpvSmokeLaunchSource") {
                    case "autoPlay": ctx.launchSource = .autoPlay
                    case "nextEpisode": ctx.launchSource = .nextEpisode
                    default: break
                    }
                    if let forced = ctx.forcedEngine { print("[MPVSmoke] forced engine: \(forced)") }
                    context = ctx
                }
            }
            .fullScreenCover(item: $context) { ctx in
                // `debug.mpvSmokePostPlay` YES: enable the More Like This row; a pick is recorded
                // in `smokeOpened` instead of pushing a page.
                let onOpenTitle: ((MetaPreview) -> Void)? = UserDefaults.standard.bool(forKey: "debug.mpvSmokePostPlay")
                    ? { smokeOpened = $0.id } : nil
                #if DEBUG
                // spec-mpv-return §5.3: `debug.mpvSmokeReturnAlert YES` routes a return failure through the
                // picker's own pure decision and takes its "Try with mpv" retry a second later;
                // `debug.mpvSmokeStartupLimitSec <n>` arms the host start-up limit (its firing is recorded).
                let returnAlert = UserDefaults.standard.bool(forKey: "debug.mpvSmokeReturnAlert")
                let limit: Double? = UserDefaults.standard.object(forKey: "debug.mpvSmokeStartupLimitSec") != nil
                    ? UserDefaults.standard.double(forKey: "debug.mpvSmokeStartupLimitSec") : nil
                PlayerScreen(context: ctx, onPlayNext: { _ in },
                             onPlaybackFailed: returnAlert ? { failure in smokeFailure(failure, ctx) } : nil,
                             onOpenTitle: onOpenTitle, startupLimitSec: limit,
                             onStartupLimitReached: limit == nil ? nil : {
                                 MPVReturnDebugLedger.shared.failure = "startupLimit"
                             })
                    .ignoresSafeArea()
                #else
                PlayerScreen(context: ctx, onPlayNext: { _ in }, onOpenTitle: onOpenTitle)
                    .ignoresSafeArea()
                #endif
            }
            .overlay(alignment: .topLeading) {
                if UserDefaults.standard.bool(forKey: "debug.mpvSmokePostPlay") {
                    Text(smokeOpened.isEmpty ? "none" : smokeOpened)
                        .font(.system(size: 1))
                        .opacity(0.01)
                        .accessibilityIdentifier("debug_postPlayOpened")
                }
            }
            .fullScreenCover(item: $bareURL) { url in
                BareAVPlayerView(url: url).ignoresSafeArea()
            }
            #if DEBUG
            .overlay(alignment: .bottomTrailing) {
                if UserDefaults.standard.string(forKey: "debug.mpvSmokeURL") != nil { MPVReturnDebugLedgerLabel() }
            }
            #endif
    }

    #if DEBUG
    /// The smoke host's stand-in for the picker's failure handling (legs M6, M6b).
    private func smokeFailure(_ failure: PlaybackFailure, _ ctx: PlaybackContext) {
        guard let plan = PlaybackFailoverPolicy.returnAlert(for: ctx, failure: failure, pickerVideoId: ctx.videoId) else {
            MPVReturnDebugLedger.shared.failure = "other"
            print("[MPVSmoke] failure (not a return failure): \(failure.reason)")
            return
        }
        MPVReturnDebugLedger.shared.failure = "returnAlert(\(plan.retry.returnStart?.logToken ?? "-"))"
        print("[MPVSmoke] return alert: retry \(plan.retry.returnStart?.logToken ?? "-")")
        context = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { context = plan.retry }
    }
    #endif
}

extension URL: @retroactive Identifiable { public var id: String { absoluteString } }

/// `debug.mpvSmokeAetherBreak` YES (Aether W3-C): Aether opens a path that does not exist while mpv
/// keeps the real URL (`PlayerScreen` applies this to the Aether screen's context only), so the
/// forced-bad run proves the failure policy's answer, the handoff and mpv's takeover at the handoff
/// position (`[Failover] aether → mpv handoff`, `[Failover] mpv resumes at the engine handoff position`).
enum AetherSmokeBreak {
    static func apply(to context: PlaybackContext) -> PlaybackContext {
        guard UserDefaults.standard.bool(forKey: "debug.mpvSmokeAetherBreak") else { return context }
        print("[MPVSmoke] aether break: opening a missing file on Aether")
        var broken = PlaybackContext(
            url: URL(fileURLWithPath: "/nonexistent/aether-break.mkv"), title: context.title,
            contentType: context.contentType, parentMetaId: context.parentMetaId, videoId: context.videoId,
            season: context.season, episode: context.episode, poster: context.poster, background: context.background,
            providerName: context.providerName, providerAddonId: context.providerAddonId,
            streamTitle: context.streamTitle, streamSubtitle: context.streamSubtitle,
            externalSubtitles: context.externalSubtitles, owner: PlaybackOwner.capture(), synopsis: context.synopsis)
        broken.startFromBeginning = context.startFromBeginning
        broken.resumeAtSec = context.resumeAtSec
        return broken
    }
}

private struct BareAVPlayerView: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let vc = AVPlayerViewController()
        vc.player = AVPlayer(url: url)
        vc.player?.play()
        return vc
    }
    func updateUIViewController(_ uiViewController: AVPlayerViewController, context: Context) {}
}
#endif
