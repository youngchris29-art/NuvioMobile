import XCTest
import SharedCore
@testable import NuvioTV

/// O1s S-T2 (W4 half): the session object's order and generations. The survivors' halves (a
/// callback captured under generation n writes nothing under n+1) land with them in W5.
@MainActor
final class ProfileSessionLifecycleTests: XCTestCase {
    private final class Recorder: SessionOwned {
        let name: String
        private let sink: (String) -> Void
        init(_ name: String, sink: @escaping (String) -> Void) { self.name = name; self.sink = sink }
        func sessionStarted(generation: Int) { sink("start \(name) current=\(ProfileSession.isCurrent(generation))") }
        func sessionEnded() { sink("end \(name)") }
    }

    private let key = SessionKey(account: "account:u", slot: 1, epoch: 1, profileId: "A")

    func testStartRunsInOrderUnderTheNewGenerationAndEndRunsInReverse() {
        var calls: [String] = []
        let owned = ["theme", "badges", "topShelf", "home"].map { Recorder($0) { calls.append($0) } }
        let session = ProfileSession(key: key, owned: owned)
        session.start()
        XCTAssertEqual(calls, ["start theme current=true", "start badges current=true", "start topShelf current=true", "start home current=true"])
        calls = []
        session.end()
        XCTAssertEqual(calls, ["end home", "end topShelf", "end badges", "end theme"])
        XCTAssertFalse(ProfileSession.isCurrent(session.generation))
    }

    /// Spec 4.2: with the real `HomeViewModel` among the owned objects, the session's end leaves the
    /// three end-only resets done (custom-poster failure verdicts, the pending hub request, the trailer cache).
    func testEndingASessionWithTheRealHomeDoesTheEndOnlyResets() throws {
        let home = HomeViewModel()
        let session = ProfileSession(key: key, owned: [home])
        session.start()
        let poster = try XCTUnwrap(URL(string: "https://example.invalid/o1s-poster.jpg"))
        ArtworkStore.noteFailure(poster)
        AddonsHubRequests.pending = .debrid
        let cache = TrailerResolutionCache.shared
        let trailerKey = "o1s-st2-\(UUID().uuidString)"
        cache.store(.unavailable(Date()), for: trailerKey, epoch: cache.epoch)
        XCTAssertTrue(ArtworkStore.hasFailed(poster))
        XCTAssertNotNil(cache.entry(for: trailerKey))

        session.end()

        XCTAssertFalse(ArtworkStore.hasFailed(poster), "artwork failure verdicts cleared")
        XCTAssertNil(AddonsHubRequests.pending, "the pending hub request dropped")
        XCTAssertNil(cache.entry(for: trailerKey), "the trailer cache emptied")
    }

    func testAnEarlierSessionsEndDoesNotEndALaterOne() {
        let first = ProfileSession(key: key, owned: [])
        first.start()
        let second = ProfileSession(key: key, owned: [])
        second.start()
        first.end() // a late end of an already replaced session
        XCTAssertTrue(ProfileSession.isCurrent(second.generation))
        second.end()
    }
}

/// O1s S-T3 (r1 #3): the S4 preflight in the real `ProfileFrameModel` (`watchesKotlin: false`).
@MainActor
final class ProfileFramePreflightTests: XCTestCase {
    private static let account: AccountKey = AccountKeyAccount(userId: "u")
    private static let token = AccountToken(account: account, authSerial: 1)
    private static let a = ProfileSessionRuleTests.profile(slot: 1, id: "A")
    private static let aNew = ProfileSessionRuleTests.profile(slot: 1, id: "A2")
    private static let aRenamed = ProfileSessionRuleTests.profile(slot: 1, id: "A", name: "Renamed")
    private static let view = WatchView(ref: nil, seq: 1, progress: WatchProgressUiState(
        source: .nuvioSync, entries: [], hiddenContentIds: [], hasLoadedRemoteProgress: true), baseMode: false)

    private var model: ProfileFrameModel!
    private var session: ProfileSession?
    private var ended: [SessionEndReason] = []
    private var seenInPreflight: [(frame: String?, header: String?)] = []

    private static func state(_ active: NuvioProfile) -> ProfileState {
        ProfileState(profiles: [active], activeProfile: active, isLoaded: true, hasEverSelectedProfile: true,
                     rememberLastProfileEnabled: false, listToken: token, activeRowRevision: 0)
    }

    override func setUp() async throws {
        model = ProfileFrameModel(watchesKotlin: false, displayedOf: { s in s.activeProfile.flatMap { s.displayedRow(slot: $0.profileIndex) } })
        model.receive(view: Self.view)
        model.receive(state: Self.state(Self.a))
        let started = ProfileSession(key: SessionKey(account: "account:u", slot: 1, epoch: 1, profileId: "A"), owned: [])
        started.start()
        session = started
        model.preflight = { [unowned self] frame in
            self.seenInPreflight.append((self.model.frame?.state.activeProfile?.id, self.model.header?.id))
            if case .end(let reason) = ProfileSessionRule.decide(session: self.session?.key, frame: frame) {
                self.session?.end()
                self.session = nil
                self.ended.append(reason)
            }
        }
    }

    override func tearDown() async throws {
        session?.end()
        session = nil
    }

    func testAFrameThatEndsTheSessionReachesNoSubscriberOfThatSessionInEitherOrder() {
        for reversed in [false, true] {
            try? tearDownAndRestart()
            var received: [String: [String]] = ["first": [], "second": []]
            let names = reversed ? ["second", "first"] : ["first", "second"]
            let ids = names.map { name in model.subscribe { received[name, default: []].append($0.state.activeProfile?.id ?? "-") } }
            received = ["first": [], "second": []] // drop the immediate delivery of the current frame
            model.receive(state: Self.state(Self.aNew))
            XCTAssertEqual(ended, [.replaced], "reversed=\(reversed)")
            XCTAssertEqual(received["first"], [], "reversed=\(reversed)")
            XCTAssertEqual(received["second"], [], "reversed=\(reversed)")
            XCTAssertEqual(model.frame?.state.activeProfile?.id, "A2", "the frame is assigned after the session ended")
            ids.forEach(model.unsubscribe)
        }
    }

    func testASubscriptionOutsideAnySessionStillReceivesTheEndingFrame() {
        session?.end()
        session = nil
        var outside: [String] = []
        let id = model.subscribe { outside.append($0.state.activeProfile?.id ?? "-") }
        model.receive(state: Self.state(Self.aNew))
        XCTAssertEqual(outside, ["A", "A2"])
        model.unsubscribe(id)
    }

    func testThePreflightRunsBeforeFrameAndHeaderChange() {
        seenInPreflight = []
        model.receive(state: Self.state(Self.aNew))
        XCTAssertEqual(seenInPreflight.count, 1)
        XCTAssertEqual(seenInPreflight.first?.frame, "A")
        XCTAssertEqual(seenInPreflight.first?.header, "A")
        XCTAssertEqual(model.header?.id, "A2")
    }

    func testAnEditOfTheSameProfileKeepsTheSessionAndIsDelivered() {
        var names: [String] = []
        let id = model.subscribe { names.append($0.state.activeProfile?.name ?? "-") }
        model.receive(state: Self.state(Self.aRenamed))
        XCTAssertEqual(ended, [])
        XCTAssertEqual(names.last, "Renamed")
        model.unsubscribe(id)
    }

    func testASubscriberThatUnsubscribesAnotherInsideItsClosureIsHonoured() {
        var deliveries = 0
        var first: UUID?
        var second: UUID?
        var armed = false
        first = model.subscribe { [unowned self] _ in
            guard armed else { return }
            deliveries += 1
            if let second { self.model.unsubscribe(second) }
        }
        second = model.subscribe { [unowned self] _ in
            guard armed else { return }
            deliveries += 1
            if let first { self.model.unsubscribe(first) }
        }
        armed = true
        model.receive(state: Self.state(Self.aRenamed))
        XCTAssertEqual(deliveries, 1, "whichever runs first removes the other before its turn")
    }

    private func tearDownAndRestart() throws {
        session?.end()
        ended = []
        model.receive(state: Self.state(Self.a))
        let started = ProfileSession(key: SessionKey(account: "account:u", slot: 1, epoch: 1, profileId: "A"), owned: [])
        started.start()
        session = started
    }
}

/// O1s S-T4 (r1 #5, D5, D6): admission inside `selectAndEnter`, with the fake ports.
@MainActor
final class SelectAndEnterAdmissionTests: XCTestCase {
    private var cover: FakeCover!
    private var root: FakeRoot!
    private var model: IdentityModel!
    private var ports: FakeSelectPorts!
    private static let signedIn: AccountKey = AccountKeyAccount(userId: "u")
    private static let signedInToken = AccountToken(account: signedIn, authSerial: 1)

    override func setUp() async throws {
        cover = FakeCover()
        root = FakeRoot()
        model = IdentityModel(cover: cover, root: root)
        ports = FakeSelectPorts()
        ports.current = IdentityFixture.state(slot: 1, epoch: 1)
    }

    private func done(account: AccountKey = IdentityFixture.guest) -> IdentityState {
        let final = IdentityFixture.state(account: account, slot: 2, epoch: 2)
        ports.currentAfterSelect = final
        ports.result = { TransitionResultDone(final: final) }
        return final
    }

    private func run(_ request: SelectRequest?) async -> (entered: Bool, key: SessionKey?) {
        var key: SessionKey?
        let entered = await ProfilesViewModel.selectAndEnter(request: request, identity: model, ports: ports) { _, k in key = k }
        XCTAssertFalse(cover.visible, "the cover always hides")
        return (entered, key)
    }

    func testAnAdmittedSelectEntersWithTheSessionKey() async {
        _ = done()
        let outcome = await run(IdentityFixture.request(2, IdentityFixture.token))
        XCTAssertTrue(outcome.entered)
        XCTAssertEqual(outcome.key, SessionKey(account: "guest:g", slot: 2, epoch: 2, profileId: nil))
        XCTAssertEqual(ports.resyncs, 1, "the frame is resynced before admission")
        XCTAssertEqual(ports.stopSyncs, 0)
    }

    func testARefusalBeforeSyncFromThePickerAndFromAutoEnterStartsNothing() async {
        for origin in [SelectOrigin.pickertap, .autoenter] {
            try? await setUp()
            _ = done()
            ports.profiles = { IdentityFixture.profiles(active: nil) } // E5
            let request = SelectRequest(slot: 2, displayedUnder: IdentityFixture.token, origin: origin, row: IdentityFixture.profile(2))
            let outcome = await run(request)
            XCTAssertFalse(outcome.entered, "\(origin)")
            XCTAssertEqual(ports.syncs, [], "\(origin)")
            XCTAssertEqual(ports.stopSyncs, 0, "\(origin)")
            XCTAssertFalse(model.isEntered, "\(origin)")
            XCTAssertEqual(root.recoveries, 1, "the cover's exit recovers to the picker (\(origin))")
        }
    }

    func testAListReplacedBetweenTheBarrierAndAdmissionIsRefused() async {
        ports.current = IdentityFixture.state(account: Self.signedIn, slot: 1, epoch: 1)
        _ = done(account: Self.signedIn)
        // E6: the slot's listed row is a new profile while the active row is still the old one.
        let listed = IdentityFixture.profile(2, id: "B2"), active = IdentityFixture.profile(2, id: "B")
        ports.profiles = {
            ProfileState(profiles: [listed], activeProfile: active, isLoaded: true, hasEverSelectedProfile: true,
                         rememberLastProfileEnabled: false, listToken: Self.signedInToken, activeRowRevision: 0)
        }
        let request = SelectRequest(slot: 2, displayedUnder: Self.signedInToken, origin: .pickertap, row: active)
        let outcome = await run(request)
        XCTAssertFalse(outcome.entered)
        XCTAssertEqual(ports.syncs, [])
    }

    func testTheListChangingDuringTheSyncStartIsRefusedAfterSyncAndStopsSyncOnce() async {
        _ = done()
        var replaced = false
        ports.duringStartSync = { replaced = true }
        ports.profiles = { IdentityFixture.profiles(active: replaced ? nil : 2) }
        let outcome = await run(IdentityFixture.request(2, IdentityFixture.token))
        XCTAssertFalse(outcome.entered)
        XCTAssertEqual(ports.syncs, [2])
        XCTAssertEqual(ports.stopSyncs, 1)
        XCTAssertFalse(model.isEntered)
        XCTAssertEqual(root.recoveries, 1)
    }

    func testTheIdentityMovingDuringTheSyncStartIsRefusedAfterSyncAndStopsSyncOnce() async {
        _ = done()
        ports.duringStartSync = { self.ports.current = IdentityFixture.state(slot: 1, epoch: 3) }
        let outcome = await run(IdentityFixture.request(2, IdentityFixture.token))
        XCTAssertFalse(outcome.entered)
        XCTAssertEqual(ports.syncs, [2])
        XCTAssertEqual(ports.stopSyncs, 1)
    }
}
