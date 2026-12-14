import Foundation

/// The app's subtitle download for mpv when the stream carries request headers (spec
/// `docs/research/mpv-sidecar-headers-2026-12-14/spec.md`, §2, §6). One per player controller.
///
/// Everything inside runs on one serial queue (`ioQueue`, also the session's delegate queue): the
/// session, the task table, the directory, every write and delete, the byte budget, `invalidated`.
/// The session is ephemeral with no cookie store, no credential store and no cache, so nothing of
/// another stream, profile or account rides along; authentication challenges other than server
/// trust are cancelled. The stream's headers go only on a request that `MPVSidecarRoute` allows and
/// survive a redirect only while it stays on the stream's origin (`MPVSidecarFetchCheck.redirect`).
/// A finished body is written to a part file, then renamed into place under the playback marker, so
/// no file appears after a reconnect or a leave was decided.
nonisolated final class MPVSidecarDownloader: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct Request: Sendable {
        let token: UInt64
        let generation: Int
        let remote: URL
        let stream: URL
        /// The stream's headers when the route sends them, else empty.
        let headers: [String: String]
        let localPath: String
    }

    enum Result: Equatable, Sendable {
        case saved(String)
        case failed(MPVSidecarFetchCheck.Failure)
    }

    typealias Completion = @Sendable (UInt64, Result) -> Void

    let directory: URL
    private let marker: MPVPlaybackMarker
    private let ioQueue = DispatchQueue(label: "nuvio.mpv.sidecars")

    private final class Entry {
        let request: Request
        let completion: Completion
        let task: URLSessionDataTask
        var carrying: Bool
        var data = Data()
        var status: Int?
        var failure: MPVSidecarFetchCheck.Failure?
        init(request: Request, completion: @escaping Completion, task: URLSessionDataTask) {
            self.request = request
            self.completion = completion
            self.task = task
            carrying = !request.headers.isEmpty
        }
    }

    // `ioQueue` only.
    private var session: URLSession?
    private var invalidated = false
    private var entries: [Int: Entry] = [:]
    private var onDisk: [String: (generation: Int, bytes: Int64)] = [:]

    init(marker: MPVPlaybackMarker,
         directory: URL = FileManager.default.temporaryDirectory
            .appendingPathComponent("mpv-sidecars-\(UUID().uuidString)", isDirectory: true)) {
        self.marker = marker
        self.directory = directory
        super.init()
    }

    /// The path a job's copy will have (`MPVSidecarFetchCheck.localName`).
    func localPath(generation: Int, serial: Int, remote: URL) -> String {
        directory.appendingPathComponent(MPVSidecarFetchCheck.localName(generation: generation, serial: serial,
                                                                        remote: remote)).path
    }

    /// Starts the download; `completion` runs once on `ioQueue` (never after `invalidate`).
    func fetch(_ request: Request, completion: @escaping Completion) {
        ioQueue.async { [self] in
            guard !invalidated else { return }
            let session = self.session ?? makeSession()
            var urlRequest = URLRequest(url: Self.withoutUserInfo(request.remote), cachePolicy: .reloadIgnoringLocalCacheData,
                                        timeoutInterval: MPVSidecarFetchCheck.requestTimeoutSec)
            urlRequest.httpShouldHandleCookies = false
            for (name, value) in request.headers { urlRequest.setValue(value, forHTTPHeaderField: name) }
            let task = session.dataTask(with: urlRequest)
            entries[task.taskIdentifier] = Entry(request: request, completion: completion, task: task)
            task.resume()
        }
    }

    /// Stops the download for `token` (a reconnect ended its job); its completion reports `cancelled`.
    func cancel(token: UInt64) {
        ioQueue.async { [self] in
            for entry in entries.values where entry.request.token == token {
                entry.failure = .cancelled
                entry.task.cancel()
            }
        }
    }

    /// A copy mpv could not load, or one that arrived for nobody.
    func delete(path: String) {
        ioQueue.async { [self] in
            guard path.hasPrefix(directory.path) else { return }
            try? FileManager.default.removeItem(atPath: path)
            onDisk[path] = nil
        }
    }

    /// A reconnect: the copies of older generations belonged to the replaced file.
    func dropGenerations(below generation: Int) {
        ioQueue.async { [self] in
            for (path, info) in onDisk where info.generation < generation {
                try? FileManager.default.removeItem(atPath: path)
                onDisk[path] = nil
            }
        }
    }

    /// Leaving the player (idempotent): cancel everything, end the session, remove the directory. No
    /// completion runs afterwards.
    func invalidate() {
        ioQueue.async { [self] in
            guard !invalidated else { return }
            invalidated = true
            session?.invalidateAndCancel()
            session = nil
            entries.removeAll()
            onDisk.removeAll()
            try? FileManager.default.removeItem(at: directory)
        }
    }

    /// Test seam: runs after every block queued so far on `ioQueue`.
    func sync(_ body: @escaping @Sendable () -> Void) { ioQueue.async(execute: body) }

    private func makeSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = MPVSidecarFetchCheck.requestTimeoutSec
        config.timeoutIntervalForResource = MPVSidecarFetchCheck.resourceTimeoutSec
        config.httpAdditionalHeaders = nil
        let delegateQueue = OperationQueue()
        delegateQueue.maxConcurrentOperationCount = 1
        delegateQueue.underlyingQueue = ioQueue
        let made = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)
        session = made
        return made
    }

    /// No credential of any kind leaves the downloader: userinfo in a URL is dropped (Foundation would
    /// answer a challenge with it, or send it up front).
    static func withoutUserInfo(_ url: URL) -> URL {
        guard url.user != nil || url.password != nil,
              var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return url }
        parts.user = nil
        parts.password = nil
        return parts.url ?? url
    }

    // MARK: URLSessionDataDelegate (on `ioQueue`)

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let entry = entries[dataTask.taskIdentifier] else { return completionHandler(.cancel) }
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        entry.status = status
        if let failure = MPVSidecarFetchCheck.response(status: status, expectedLength: response.expectedContentLength) {
            entry.failure = failure
            return completionHandler(.cancel)
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let entry = entries[dataTask.taskIdentifier], entry.failure == nil else { return }
        entry.data.append(data)
        if let failure = MPVSidecarFetchCheck.body(received: Int64(entry.data.count)) {
            entry.failure = failure
            dataTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        guard let entry = entries[task.taskIdentifier], let target = request.url else { return completionHandler(nil) }
        switch MPVSidecarFetchCheck.redirect(to: target, stream: entry.request.stream, carrying: entry.carrying) {
        case .refuse:
            completionHandler(nil)
        case .follow(let keepHeaders):
            if keepHeaders {
                var kept = request
                kept.url = Self.withoutUserInfo(target)
                return completionHandler(kept)
            }
            // Rebuilt from the target alone: no field of the original request is copied.
            entry.carrying = false
            var bare = URLRequest(url: Self.withoutUserInfo(target), cachePolicy: .reloadIgnoringLocalCacheData,
                                  timeoutInterval: MPVSidecarFetchCheck.requestTimeoutSec)
            bare.httpShouldHandleCookies = false
            completionHandler(bare)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        if challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust {
            completionHandler(.performDefaultHandling, nil)
        } else {
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let entry = entries.removeValue(forKey: task.taskIdentifier), !invalidated else { return }
        let request = entry.request
        let onDiskBytes = onDisk.values.reduce(Int64(0)) { $0 + $1.bytes }
        if let failure = entry.failure ?? MPVSidecarFetchCheck.completion(
            status: entry.status, received: Int64(entry.data.count), transportError: error != nil, onDisk: onDiskBytes) {
            return entry.completion(request.token, .failed(failure))
        }
        let part = directory.appendingPathComponent(".part-\(request.token)")
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try entry.data.write(to: part)
        } catch {
            try? FileManager.default.removeItem(at: part)
            return entry.completion(request.token, .failed(.write))
        }
        var placed = false
        let allowed = marker.perform(ifCurrent: request.generation) {
            try? FileManager.default.removeItem(atPath: request.localPath)
            placed = (try? FileManager.default.moveItem(atPath: part.path, toPath: request.localPath)) != nil
        }
        guard allowed, placed else {
            try? FileManager.default.removeItem(at: part)
            return entry.completion(request.token, .failed(allowed ? .write : .cancelled))
        }
        onDisk[request.localPath] = (request.generation, Int64(entry.data.count))
        entry.completion(request.token, .saved(request.localPath))
    }
}
