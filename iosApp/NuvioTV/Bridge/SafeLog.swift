import Foundation

/// O3a-log: what a log line may say about a URL: its scheme as a closed word, never a host, path or query.
enum SafeLog {
    static func scheme(_ string: String?) -> String {
        guard let string, let scheme = URL(string: string)?.scheme?.lowercased() else { return "none" }
        return scheme == "http" || scheme == "https" ? scheme : "other"
    }
}
