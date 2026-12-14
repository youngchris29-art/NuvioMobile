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
/// from that URL's own origin only (`MPVSidecarFetchCheck.answersChallenge`); every other challenge
/// except server trust is cancelled.
///
/// Files (code r3 P2 #1): each fetch ATTEMPT streams every file it needs (a VobSub `.idx` and its
/// `.sub`) into part files only it owns. When all of them arrived, ONE commit, under the playback
/// marker and only if the attempt was not cancelled, moves them to the job's final paths. A failed,
/// cancelled or stale attempt removes its own part files and never touches a final path, so it can
/// never delete the copy of a newer attempt of the same job.
///
/// Downloads are keyed by their local path (unique per job); several may run at once (the caller's
/// `MPVSidecarFetchCheck.fetchPlan`).
nonisolated final class MPVSidecarDownloader: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct Request: Sendable {
        let generation: Int
        let remote: URL
        let stream: URL
        /// The stream's headers when the route sends them, else empty.
        let headers: [String: String]
        let localPath: String
        /// The caller's id for this attempt; `cancel(fetchId:)`.
        var fetchId: UInt64 = 0
        /// Budget kept free for the head of the queue (`MPVSidecarFetchCheck.reserve(speculative:)`).
        var reserveBytes: Int64 = 0
    }

    enum Result: Equatable, Sendable {
        case saved(String)
        case failed(MPVSidecarFetchCheck.Failure)
    }

    /// Runs once per fetch on `ioQueue` with the request's local path, never after `invalidate`.
    typealias Completion = @Sendable (String, Result) -> Void

    /// One file of an attempt: where it comes from and where its committed copy goes.
    private struct Step {
        let remote: URL
        let finalPath: String
    }

    private enum StepResult {
        case arrived(part: URL, bytes: Int64)
        case failed(MPVSidecarFetchCheck.Failure)
    }

    let directory: URL
    private let marker: MPVPlaybackMarker
    private let firstByteTimeout: TimeInterval
    private let stallTimeout: TimeInterval
    private let resourceTimeout: TimeInterval
    private var requestTimeout: TimeInterval { firstByteTimeout + 5 }
    private let ioQueue = DispatchQueue(label: "nuvio.mpv.sidecars")

    private final class Entry {
        let request: Request
        let remote: URL
        let completion: (StepResult) -> Void
        let task: URLSessionDataTask
        let part: URL
        var carrying: Bool
        /// This download's own cookies, across its redirect chain only (code r6 P2 #1).
        var jar = MPVSidecarFetchCheck.CookieJar()
        var handle: FileHandle?
        var received: Int64 = 0
        let startedAt = ProcessInfo.processInfo.systemUptime
        var lastByteAt: TimeInterval?
        var status: Int?
        var failure: MPVSidecarFetchCheck.Failure?
        init(request: Request, remote: URL, completion: @escaping (StepResult) -> Void, task: URLSessionDataTask, part: URL) {
            self.request = request
            self.remote = remote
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
    /// Committed copies.
    private var onDisk: [String: (generation: Int, bytes: Int64)] = [:]
    /// Part files of attempts that wait for their other file, by attempt.
    private var staged: [UInt64: [(part: URL, bytes: Int64)]] = [:]
    private var cancelledFetches = Set<UInt64>()
    /// Ticks while downloads run: `MPVSidecarFetchCheck.timedOut` per entry.
    private var watchdog: DispatchSourceTimer?

    init(marker: MPVPlaybackMarker,
         directory: URL = FileManager.default.temporaryDirectory
            .appendingPathComponent("mpv-sidecars-\(UUID().uuidString)", isDirectory: true),
         firstByteTimeout: TimeInterval = MPVSidecarFetchCheck.firstByteTimeoutSec,
         stallTimeout: TimeInterval = MPVSidecarFetchCheck.stallTimeoutSec,
         resourceTimeout: TimeInterval = MPVSidecarFetchCheck.resourceTimeoutSec) {
        self.marker = marker
        self.directory = directory
        self.firstByteTimeout = firstByteTimeout
        self.stallTimeout = stallTimeout
        self.resourceTimeout = resourceTimeout
        super.init()
    }

    /// The path a job's copy will have (`MPVSidecarFetchCheck.localName`).
    func localPath(generation: Int, serial: Int, remote: URL) -> String {
        directory.appendingPathComponent(MPVSidecarFetchCheck.localName(generation: generation, serial: serial,
                                                                        remote: remote)).path
    }

    /// Downloads the job's file; for a VobSub `.idx` the `.sub` beside it first, under the same header
    /// and redirect policy (same origin as the `.idx`). Saved only when every file arrived and the
    /// commit was allowed.
    func fetch(_ request: Request, completion: @escaping Completion) {
        var steps: [Step] = []
        if let companion = MPVSidecarFetchCheck.companion(for: request.remote),
           let companionPath = MPVSidecarFetchCheck.companionLocalPath(for: request.localPath) {
            steps.append(Step(remote: companion, finalPath: companionPath))
        }
        steps.append(Step(remote: request.remote, finalPath: request.localPath))
        ioQueue.async { [self] in run(request, steps: steps, done: [], completion: completion) }
    }

    /// `ioQueue` only: the next step of an attempt, or its commit.
    private func run(_ request: Request, steps: [Step], done: [(step: Step, part: URL, bytes: Int64)],
                     completion: @escaping Completion) {
        guard !invalidated else { return discard(done.map(\.part), of: request) }
        guard !cancelledFetches.contains(request.fetchId) else {
            discard(done.map(\.part), of: request)
            return completion(request.localPath, .failed(.cancelled))
        }
        guard let step = steps.first else { return commit(request, done, completion: completion) }
        staged[request.fetchId] = done.map { ($0.part, $0.bytes) }
        download(request, remote: step.remote) { [self] result in
            switch result {
            case .arrived(let part, let bytes):
                run(request, steps: Array(steps.dropFirst()), done: done + [(step, part, bytes)], completion: completion)
            case .failed(let failure):
                discard(done.map(\.part), of: request)
                if !invalidated { completion(request.localPath, .failed(failure)) }
            }
        }
    }

    /// `ioQueue` only: every file arrived. One move of all of them, under the marker and only for an
    /// attempt that was not cancelled; else its parts go and no final path is touched.
    private func commit(_ request: Request, _ done: [(step: Step, part: URL, bytes: Int64)],
                        completion: @escaping Completion) {
        staged[request.fetchId] = nil
        let total = done.reduce(Int64(0)) { $0 + $1.bytes }
        if let failure = MPVSidecarFetchCheck.commit(total: total, othersOnDisk: committedBytes() + inProgressBytes(),
                                                     reserve: request.reserveBytes) {
            discard(done.map(\.part), of: request)
            return completion(request.localPath, .failed(failure))
        }
        var placed = true
        let allowed = marker.perform(ifCurrent: request.generation) {
            for item in done {
                try? FileManager.default.removeItem(atPath: item.step.finalPath)
                if (try? FileManager.default.moveItem(atPath: item.part.path, toPath: item.step.finalPath)) == nil {
                    placed = false
                }
            }
        }
        guard allowed, placed else {
            discard(done.map(\.part), of: request)
            if allowed { for item in done { removeCopy(item.step.finalPath) } }
            return completion(request.localPath, .failed(allowed ? .write : .cancelled))
        }
        for item in done { onDisk[item.step.finalPath] = (request.generation, item.bytes) }
        completion(request.localPath, .saved(request.localPath))
    }

    /// `ioQueue` only: an attempt's own part files.
    private func discard(_ parts: [URL], of request: Request) {
        staged[request.fetchId] = nil
        for part in parts { try? FileManager.default.removeItem(at: part) }
    }

    /// `ioQueue` only: one HTTP download into a fresh part file.
    private func download(_ request: Request, remote: URL, completion: @escaping (StepResult) -> Void) {
        let session = self.session ?? makeSession()
        var urlRequest = URLRequest(url: Self.withoutUserInfo(remote), cachePolicy: .reloadIgnoringLocalCacheData,
                                    timeoutInterval: requestTimeout)
        urlRequest.httpShouldHandleCookies = false
        for (name, value) in request.headers { urlRequest.setValue(value, forHTTPHeaderField: name) }
        let task = session.dataTask(with: urlRequest)
        let part = directory.appendingPathComponent(".part-\(request.fetchId)-\(UUID().uuidString)")
        entries[task.taskIdentifier] = Entry(request: request, remote: remote, completion: completion, task: task, part: part)
        task.resume()
        startWatchdog()
    }

    /// `ioQueue` only: first-byte and stall limits (code r5 P2 #2); URLSession's own per-request
    /// timeout is only a backstop above the first-byte limit.
    private func startWatchdog() {
        guard watchdog == nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: ioQueue)
        timer.schedule(deadline: .now() + 0.25, repeating: 0.25)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            let now = ProcessInfo.processInfo.systemUptime
            for entry in self.entries.values where entry.failure == nil
                && MPVSidecarFetchCheck.timedOut(startedAt: entry.startedAt, lastByteAt: entry.lastByteAt, now: now,
                                                 firstByte: self.firstByteTimeout, stall: self.stallTimeout) {
                self.fail(entry, .transport)
            }
            if self.entries.isEmpty {
                self.watchdog?.cancel()
                self.watchdog = nil
            }
        }
        watchdog = timer
        timer.resume()
    }

    /// Stops attempt `fetchId` (its job ended or was displaced), at whatever step it is; its
    /// completion reports `cancelled` and it commits nothing.
    func cancel(fetchId: UInt64) {
        ioQueue.async { [self] in
            cancelledFetches.insert(fetchId)
            for entry in entries.values where entry.request.fetchId == fetchId {
                entry.failure = .cancelled
                entry.task.cancel()
            }
        }
    }

    /// A committed copy mpv could not load, or one that arrived for nobody (with its VobSub `.sub`).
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
            watchdog?.cancel()
            watchdog = nil
            session?.invalidateAndCancel()
            session = nil
            for entry in entries.values { try? entry.handle?.close() }
            entries.removeAll()
            onDisk.removeAll()
            staged.removeAll()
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
        // Inactivity (no bytes for this long) and the whole transfer (code r3 P2 #2).
        config.timeoutIntervalForRequest = requestTimeout
        config.timeoutIntervalForResource = resourceTimeout
        config.httpAdditionalHeaders = nil
        let delegateQueue = OperationQueue()
        delegateQueue.maxConcurrentOperationCount = 1
        delegateQueue.underlyingQueue = ioQueue
        let made = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)
        session = made
        return made
    }

    private func committedBytes() -> Int64 { onDisk.values.reduce(Int64(0)) { $0 + $1.bytes } }

    /// Running downloads' bytes plus staged parts, except `entry`'s.
    private func inProgressBytes(besides entry: Entry? = nil) -> Int64 {
        entries.values.reduce(Int64(0)) { $0 + ($1 === entry ? 0 : $1.received) }
            + staged.values.reduce(Int64(0)) { sum, parts in sum + parts.reduce(Int64(0)) { $0 + $1.bytes } }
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
        entry.lastByteAt = ProcessInfo.processInfo.systemUptime
        if let failure = MPVSidecarFetchCheck.body(received: entry.received,
                                                   othersOnDisk: committedBytes() + inProgressBytes(besides: entry),
                                                   reserve: entry.request.reserveBytes) {
            return fail(entry, failure)
        }
        do { try handle.write(contentsOf: data) } catch { fail(entry, .write) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        guard let entry = entries[task.taskIdentifier], let target = request.url else { return completionHandler(nil) }
        // The hop's own cookies go into this download's jar, keyed to the hop's origin.
        if let from = response.url ?? task.currentRequest?.url {
            let fields = response.allHeaderFields.reduce(into: [String: String]()) { out, pair in
                if let key = pair.key as? String, let value = pair.value as? String { out[key] = value }
            }
            let now = Date()
            entry.jar.store(HTTPCookie.cookies(withResponseHeaderFields: fields, for: from).map {
                (name: $0.name, value: $0.value, expired: ($0.expiresDate.map { $0 <= now }) ?? false)
            }, from: from)
        }
        switch MPVSidecarFetchCheck.redirect(to: target, stream: entry.request.stream, carrying: entry.carrying) {
        case .refuse:
            completionHandler(nil)
        case .follow(let keepHeaders):
            var next: URLRequest
            if keepHeaders {
                next = request
                next.url = Self.withoutUserInfo(target)
            } else {
                // Rebuilt from the target alone: no field of the original request is copied.
                entry.carrying = false
                next = URLRequest(url: Self.withoutUserInfo(target), cachePolicy: .reloadIgnoringLocalCacheData,
                                  timeoutInterval: requestTimeout)
            }
            next.httpShouldHandleCookies = false
            next.setValue(entry.jar.header(for: target), forHTTPHeaderField: "Cookie")
            completionHandler(next)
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
              MPVSidecarFetchCheck.answersChallenge(described, challenger: challenger, remote: entry.remote,
                                                    previousFailures: challenge.previousFailureCount),
              let user = entry.remote.user else {
            return completionHandler(.cancelAuthenticationChallenge, nil)
        }
        let password = entry.remote.password ?? ""
        completionHandler(.useCredential, URLCredential(user: user.removingPercentEncoding ?? user,
                                                        password: password.removingPercentEncoding ?? password,
                                                        persistence: .none))
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let entry = entries.removeValue(forKey: task.taskIdentifier), !invalidated else { return }
        try? entry.handle?.close()
        if let failure = entry.failure ?? MPVSidecarFetchCheck.completion(
            status: entry.status, received: entry.received, transportError: error != nil,
            onDisk: committedBytes() + inProgressBytes()) {
            try? FileManager.default.removeItem(at: entry.part)
            return entry.completion(.failed(failure))
        }
        entry.completion(.arrived(part: entry.part, bytes: entry.received))
    }
}
