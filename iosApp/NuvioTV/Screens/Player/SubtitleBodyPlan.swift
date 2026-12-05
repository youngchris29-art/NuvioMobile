import Foundation

/// S5: what the loopback server answers for a known add-on subtitle body (`sub-N.vtt` /
/// `sub-N-gG.vtt`). A known body never answers 404: AVPlayer fails the whole item on a 404 for a
/// DEFAULT rendition. A transport failure, a non-2xx source or a body the existing converter
/// rejects (ASS/SSA, no `-->` line, empty) is answered with an empty WebVTT track instead, served
/// under the same response rules as a real body. A body that converts is the converter's output,
/// unchanged. Pure; `LocalHLSServer.serveSubtitle` applies it.
nonisolated enum SubtitleBodyPlan {
    nonisolated enum Reason: Equatable {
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

        /// The wire record's reason token: `transport`, `http<code>`, `unconvertible`.
        var wireToken: String {
            switch self {
            case .transport: return "transport"
            case .http(let status): return "http\(status)"
            case .unconvertible: return "unconvertible"
            }
        }
    }

    nonisolated enum Outcome: Equatable {
        case vtt(String)
        case empty(Reason)
    }

    /// What one subtitle body request is answered with, decided ONCE under the server's lock (a
    /// fresh fetch's completion, the cached body, or the latched failure) and carried to the send,
    /// so the DEBUG wire record is built from this value alone, never from shared state read later.
    nonisolated enum Answer: Equatable {
        /// A real body (already delay-shifted), reason `ok`.
        case body(Data)
        /// The empty WebVTT track, with the reason this request chose it.
        case empty(Reason)

        /// The bytes served (before any range is applied).
        var data: Data {
            switch self {
            case .body(let data): return data
            case .empty: return Data(SubtitleBodyPlan.emptyVTT.utf8)
            }
        }
    }

    /// An empty WebVTT track: a header and no cues.
    static let emptyVTT = "WEBVTT\n\n"

    /// The DEBUG wire record of one completed send of `answer`:
    /// `<GET|HEAD>:<status>:<bytes>:<empty|vtt>:<reason>`, reason `ok` for a real body. `bytes` is the
    /// length of the body sent (the Content-Length for a HEAD; the range for a 206). Pure.
    static func wireRecord(answer: Answer, isHead: Bool, status: Int, bytes: Int) -> String {
        let kind: String, reason: String
        switch answer {
        case .body: kind = "vtt"; reason = "ok"
        case .empty(let r): kind = "empty"; reason = r.wireToken
        }
        return "\(isHead ? "HEAD" : "GET"):\(status):\(bytes):\(kind):\(reason)"
    }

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
