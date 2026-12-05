import Foundation

/// S5: what the loopback server answers for a known add-on subtitle body (`sub-N.vtt` /
/// `sub-N-gG.vtt`). A known body never answers 404: AVPlayer fails the whole item on a 404 for a
/// DEFAULT rendition. A transport failure, a non-2xx source or a body the existing converter
/// rejects (ASS/SSA, no `-->` line, empty) is answered with an empty WebVTT track instead, served
/// under the same response rules as a real body. A body that converts is the converter's output,
/// unchanged. Pure; `LocalHLSServer.serveSubtitle` applies it.
nonisolated enum SubtitleBodyPlan {
    enum Reason: Equatable {
        case transport
        case http(Int)
        case unconvertible

        /// The `[HLS] subtitle N empty (<reason>)` log token.
        var logToken: String {
            switch self {
            case .transport: return "transport"
            case .http(let status): return "http \(status)"
            case .unconvertible: return "unconvertible"
            }
        }
    }

    enum Outcome: Equatable {
        case vtt(String)
        case empty(Reason)
    }

    /// An empty WebVTT track: a header and no cues.
    static let emptyVTT = "WEBVTT\n\n"

    /// `status` 0 = no HTTP response (transport error or timeout).
    static func outcome(status: Int, data: Data?, stripSdh: Bool) -> Outcome {
        if status == 0 { return .empty(.transport) }
        guard (200..<300).contains(status) else { return .empty(.http(status)) }
        guard let vtt = data.flatMap({ SubtitleVTT.webVTT(from: $0, stripSdh: stripSdh) }) else {
            return .empty(.unconvertible)
        }
        return .vtt(vtt)
    }
}
