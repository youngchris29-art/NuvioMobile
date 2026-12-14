import Foundation

/// The app's subtitle download for mpv when the stream carries request headers (spec
/// `docs/research/mpv-sidecar-headers-2026-12-14/spec.md`, §2, §6). One per player controller.
///
/// Everything inside runs on one serial queue (`ioQueue`, also the session's delegate queue): the
/// session, the task table, the directory, every write and delete, the byte budget, `invalidated`.
/// The session is ephemeral with no cookie store, no credential store and no cache, so nothing of
/// another stream, profile or account rides along. The stream's headers go only on a request that
/// `MPVSidecarRoute` allows and survive a redirect only while it stays on the stream's origin
/// (`MPVSidecarFetchCheck.redirect`). A user and password in the subtitle URL itself answer a challenge
/// from that URL's own origin, once (`MPVSidecarFetchCheck.answersChallenge`); every other challenge
/// except server trust is cancelled. The body streams to a part file, which is renamed into place
/// under the playback marker, so no file appears after a reconnect or a leave was decided.
///
/// Downloads are keyed by their local path (unique per job); several may run at once
/// (`MPVSidecarFetchCheck.maxConcurrentDownloads`, enforced by the caller).
nonisolated final class MPVSidecarDownloader: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct Request: Sendable {
        let generation: Int
        let remote: URL
        let stream: URL
        /// The stream's headers when the route sends them, else empty.
        let headers: [String: String]
        let localPath: String
        /// The job this request belongs to (its own `localPath`, or the `.idx` a companion serves).
        var jobPath: String? = nil
        /// The caller's id for this fetch (both steps of a VobSub pair share it); `cancel(fetchId:)`.
        var fetchId: UInt64 = 0
        var job: String { jobPath ?? localPath }
    }

    enum Result: Equatable, Sendable {
        case saved(String)
        case failed(MPVSidecarFetchCheck.Failure)
    }

    /// Runs once per fetch on `ioQueue` with the request's local path, never after `invalidate`.
    typealias Completion = @Sendable (String, Result) -> Void

    let directory: URL
    private let marker: MPVPlaybackMarker
    private let ioQueue = DispatchQueue(label: "nuvio.mpv.sidecars")

    private final class Entry {
        let request: Request
        let completion: Completion
        let task: URLSessionDataTask
        let part: URL
        var carrying: Bool
        var handle: FileHandle?
        var received: Int64 = 0
        var status: Int?
        var failure: MPVSidecarFetchCheck.Failure?
        init(request: Request, completion: @escaping Completion, task: URLSessionDataTask, part: URL) {
            self.request = request
            self.completion = completion
            self.task = task
            self.part = part
            carrying = !request.headers.isEmpty
        }
    }

    // `ioQueue` only.
    private var session: URLSession?
    private var invalidated = false
    private var entries: [Int: Entry] = [:]
    private var onDisk: [String: (generation: Int, bytes: Int64)] = [:]
    private var cancelledFetches = Set<UInt64>()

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

    /// Downloads the job's file; for a VobSub `.idx` the `.sub` beside it first, under the same
    /// header and redirect policy (same origin as the `.idx`), saved beside the copy. The result names
    /// the job's local path; it is saved only when every file is.
    func fetch(_ request: Request, completion: @escaping Completion) {
        guard let companionRemote = MPVSidecarFetchCheck.companion(for: request.remote),
              let companionPath = MPVSidecarFetchCheck.companionLocalPath(for: request.localPath) else {
            return start(request, completion: completion)
        }
        let companion = Request(generation: request.generation, remote: companionRemote, stream: request.stream,
                                headers: request.headers, localPath: companionPath, jobPath: request.localPath,
                                fetchId: request.fetchId)
        start(companion) { [self] _, result in
            // On `ioQueue`.
            guard case .saved = result else { return completion(request.localPath, result) }
            start(request) { [self] path, result in
                if case .failed = result { removeCopy(companionPath) }
                completion(path, result)
            }
        }
    }

    private func start(_ request: Request, completion: @escaping Completion) {
        ioQueue.async { [self] in
            guard !invalidated else { return }
            if cancelledFetches.contains(request.fetchId) {
                return completion(request.localPath, .failed(.cancelled))
            }
            let session = self.session ?? makeSession()
            var urlRequest = URLRequest(url: Self.withoutUserInfo(request.remote),
                                        cachePolicy: .reloadIgnoringLocalCacheData,
                                        timeoutInterval: MPVSidecarFetchCheck.requestTimeoutSec)
            urlRequest.httpShouldHandleCookies = false
            for (name, value) in request.headers { urlRequest.setValue(value, forHTTPHeaderField: name) }
            let task = session.dataTask(with: urlRequest)
            let part = directory.appendingPathComponent(".part-\(UUID().uuidString)")
            entries[task.taskIdentifier] = Entry(request: request, completion: completion, task: task, part: part)
            task.resume()
        }
    }

    /// Stops fetch `fetchId` (its job ended or was displaced), a later step of a VobSub pair
    /// included; its completion reports `cancelled`.
    func cancel(fetchId: UInt64) {
        ioQueue.async { [self] in
            cancelledFetches.insert(fetchId)
            for entry in entries.values where entry.request.fetchId == fetchId {
                entry.failure = .cancelled
                entry.task.cancel()
            }
        }
    }

    /// A copy mpv could not load, or one that arrived for nobody.
    func delete(path: String) {
        ioQueue.async { [self] in
            removeCopy(path)
            if let companion = MPVSidecarFetchCheck.companionLocalPath(for: path) { removeCopy(companion) }
        }
    }

    /// `ioQueue` only.
    private func removeCopy(_ path: String) {
        guard path.hasPrefix(directory.path) else { return }
        try? FileManager.default.removeItem(atPath: path)
        onDisk[path] = nil
    }

    /// A reconnect: the copies and downloads of older generations belonged to the replaced file.
    func dropGenerations(below generation: Int) {
        ioQueue.async { [self] in
            for entry in entries.values where entry.request.generation < generation {
                entry.failure = .cancelled
                entry.task.cancel()
            }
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
            for entry in entries.values { try? entry.handle?.close() }
            entries.removeAll()
            onDisk.removeAll()
            try? FileManager.default.removeItem(at: directory)
        }
    }

    /// Test seam: runs after every block queued so far on `ioQueue`.
    func sync(_ body: @escaping @Sendable () -> Void) { ioQueue.async(execute: body) }

    /// No credential leaves the downloader inside a URL: Foundation would send userinfo up front.
    /// The subtitle URL's own user and password answer its origin's challenge instead.
    static func withoutUserInfo(_ url: URL) -> URL {
        guard url.user != nil || url.password != nil,
              var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return url }
        parts.user = nil
        parts.password = nil
        return parts.url ?? url
    }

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

    /// Finished copies plus every download's bytes so far, except `entry`'s.
    private func bytesHeld(besides entry: Entry) -> Int64 {
        onDisk.values.reduce(Int64(0)) { $0 + $1.bytes }
            + entries.values.reduce(Int64(0)) { $0 + ($1 === entry ? 0 : $1.received) }
    }

    private func fail(_ entry: Entry, _ failure: MPVSidecarFetchCheck.Failure) {
        if entry.failure == nil { entry.failure = failure }
        entry.task.cancel()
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
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            guard FileManager.default.createFile(atPath: entry.part.path, contents: nil) else { throw CocoaError(.fileWriteUnknown) }
            entry.handle = try FileHandle(forWritingTo: entry.part)
        } catch {
            entry.failure = .write
            return completionHandler(.cancel)
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let entry = entries[dataTask.taskIdentifier], entry.failure == nil, let handle = entry.handle else { return }
        entry.received += Int64(data.count)
        if let failure = MPVSidecarFetchCheck.body(received: entry.received, othersOnDisk: bytesHeld(besides: entry)) {
            return fail(entry, failure)
        }
        do { try handle.write(contentsOf: data) } catch { fail(entry, .write) }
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
        let space = challenge.protectionSpace
        if space.authenticationMethod == NSURLAuthenticationMethodServerTrust {
            return completionHandler(.performDefaultHandling, nil)
        }
        let described = MPVSidecarFetchCheck.ChallengeSpace(
            host: space.host, port: space.port, scheme: space.protocol, isProxy: space.isProxy(),
            method: space.authenticationMethod)
        guard let entry = entries[task.taskIdentifier], let challenger = task.currentRequest?.url,
              MPVSidecarFetchCheck.answersChallenge(described, challenger: challenger, remote: entry.request.remote,
                                                    previousFailures: challenge.previousFailureCount),
              let user = entry.request.remote.user else {
            return completionHandler(.cancelAuthenticationChallenge, nil)
        }
        let password = entry.request.remote.password ?? ""
        completionHandler(.useCredential, URLCredential(user: user.removingPercentEncoding ?? user,
                                                        password: password.removingPercentEncoding ?? password,
                                                        persistence: .none))
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let entry = entries.removeValue(forKey: task.taskIdentifier), !invalidated else { return }
        try? entry.handle?.close()
        let request = entry.request
        let others = onDisk.values.reduce(Int64(0)) { $0 + $1.bytes }
            + entries.values.reduce(Int64(0)) { $0 + $1.received }
        if let failure = entry.failure ?? MPVSidecarFetchCheck.completion(
            status: entry.status, received: entry.received, transportError: error != nil, onDisk: others) {
            try? FileManager.default.removeItem(at: entry.part)
            return entry.completion(request.localPath, .failed(failure))
        }
        var placed = false
        let allowed = marker.perform(ifCurrent: request.generation) {
            try? FileManager.default.removeItem(atPath: request.localPath)
            placed = (try? FileManager.default.moveItem(atPath: entry.part.path, toPath: request.localPath)) != nil
        }
        guard allowed, placed else {
            try? FileManager.default.removeItem(at: entry.part)
            return entry.completion(request.localPath, .failed(allowed ? .write : .cancelled))
        }
        onDisk[request.localPath] = (request.generation, entry.received)
        entry.completion(request.localPath, .saved(request.localPath))
    }
}
