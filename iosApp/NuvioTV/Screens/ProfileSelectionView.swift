import SwiftUI
import SharedCore

/// Profile avatar: renders the cloud avatar image (custom `avatarUrl` or catalog `avatarId`,
/// resolved via the shared `profileAvatarImageUrl`) when available, otherwise the colored circle
/// with the profile's initial (guest-mode / pre-cloud behavior).
struct ProfileAvatar: View {
    let profile: NuvioProfile
    var size: CGFloat = 170
    /// The avatar catalog (for `avatarId` lookups). Empty is fine — falls back to color+initial.
    var avatars: [AvatarCatalogItem] = []

    var body: some View {
        ZStack {
            if let url = imageUrl {
                CachedAsyncImage(string: url, decodeSize: .points(width: size * 1.2, height: size * 1.2))
                    .clipShape(Circle())
            } else {
                Circle().fill(Color(hexString: profile.avatarColorHex) ?? Theme.Palette.accent)
                Text(initial)
                    .font(.system(size: size * 0.42, weight: .semibold))
                    .foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
    }

    private var imageUrl: String? {
        let catalogItem = avatars.first { $0.id == profile.avatarId }
        return ProfileModelsKt.profileAvatarImageUrl(profile: profile, avatar: catalogItem)
    }

    private var initial: String {
        let trimmed = profile.name.trimmingCharacters(in: .whitespaces)
        return trimmed.isEmpty ? "?" : String(trimmed.prefix(1)).uppercased()
    }
}

/// The "Who's watching?" launch gate. Shows the profiles as a focusable row; selecting one enters
/// the app — PIN-locked profiles prompt for their 4-digit PIN first (as do edit/delete on them).
/// Long-press a profile to edit/delete; the trailing tile adds a new profile.
struct ProfileSelectionView: View {
    @ObservedObject var model: ProfilesViewModel
    /// Scope identity W2 (8.0.3): called by `selectAndEnter` with the identity entered, only after the
    /// barrier opened on this profile.
    /// 9f: the remembered PIN-locked profile whose pad opens at cold launch (owned by `ContentView`).
    @Binding var startupUnlock: StartupUnlock
    var onSelected: (IdentityState, SessionKey) -> Void

    /// 9f: `coverVisible` and `revision`, inputs of the PIN prompt's evaluation.
    @ObservedObject private var identity = IdentityModel.shared

    @State private var editing: ProfileEditTarget?
    /// The PIN pad on screen. Written only by a user action or a `PinPromptRule` step, through `session`.
    @State private var pinPrompt: PinPrompt?

    /// Anchors `.prefersDefaultFocus` so initial D-pad focus lands on the user's own (first)
    /// profile tile instead of the Add-profile tile, regardless of layout order.
    @Namespace private var defaultFocusNamespace
    /// Profiles arrive asynchronously (`model.start()`), so at first render the row may contain
    /// only the Add tile and `.prefersDefaultFocus` settles on it. This nudges focus onto the
    /// first real profile once profiles land, one time only.
    @FocusState private var focusedProfile: Int32?
    @State private var didSeedDefaultFocus = false

    var body: some View {
        ZStack {
            Theme.Palette.background.ignoresSafeArea()
            // Accent-derived wash (mobile reference: color-graded backdrop behind the picker).
            LinearGradient(
                colors: [Theme.Palette.accent.opacity(0.22), .clear],
                startPoint: .top, endPoint: .bottom
            )
            .ignoresSafeArea()

            VStack(spacing: Theme.Spacing.sectionGap) {
                VStack(spacing: Theme.Spacing.md) {
                    Text("Who\u{2019}s watching?")
                        .font(Theme.Font.hero)
                        .foregroundStyle(Theme.Palette.textPrimary)
                    Text("Select a profile to continue")
                        .font(Theme.Font.body)
                        .foregroundStyle(Theme.Palette.textSecondary)
                }

                // Max 6 profiles + Add tile fit on screen, so no ScrollView — a plain HStack
                // centers the row in the middle of the screen (a ScrollView would pin it left).
                HStack(alignment: .top, spacing: Theme.Spacing.xl) {
                        ForEach(model.rows, id: \.profile.profileIndex) { row in
                            let profile = row.profile
                            Button {
                                requirePin(for: row, action: .select)
                            } label: {
                                profileTile(name: profile.name, isPrimary: profile.profileIndex == 1) {
                                    ZStack(alignment: .bottomTrailing) {
                                        ProfileAvatar(profile: profile, avatars: model.avatars)
                                        if profile.pinEnabled {
                                            Image(systemName: "lock.fill")
                                                .font(Theme.Font.body)
                                                .foregroundStyle(Theme.Palette.textPrimary)
                                                .padding(10)
                                                .glassEffect(.regular, in: Circle())
                                        } else if profile.profileIndex == 1 {
                                            // Primary-profile star badge (mobile reference).
                                            Image(systemName: "star.fill")
                                                .font(Theme.Font.caption)
                                                .foregroundStyle(.black)
                                                .padding(8)
                                                .background(Theme.Palette.star, in: Circle())
                                        }
                                    }
                                }
                            }
                            .buttonStyle(.borderless)
                            // Stage review r1 P2-2: the slot (`ActiveProfileProvider.activeProfileId`),
                            // so a UI teardown enters the profile it captured by slot, never by name.
                            .accessibilityIdentifier("profile.tile.\(profile.profileIndex)")
                            .focused($focusedProfile, equals: profile.profileIndex)
                            .prefersDefaultFocus(
                                profile.profileIndex == model.profiles.first?.profileIndex,
                                in: defaultFocusNamespace
                            )
                            .contextMenu {
                                Button {
                                    requirePin(for: row, action: .edit)
                                } label: { Label("Edit Profile", systemImage: "pencil") }
                                if model.profiles.count > 1 {
                                    Button(role: .destructive) {
                                        requirePin(for: row, action: .delete)
                                    } label: { Label("Delete Profile", systemImage: "trash") }
                                }
                            }
                        }

                        if model.profiles.count < model.maxProfiles {
                            Button {
                                session { $0.addTapped() }
                                editing = ProfileEditTarget(row: nil)
                            } label: {
                                profileTile(name: String(localized: "Add Profile")) {
                                    ZStack {
                                        Circle().strokeBorder(Theme.Palette.textSecondary, lineWidth: 3)
                                        Image(systemName: "plus")
                                            .font(Theme.Font.hero)
                                            .foregroundStyle(Theme.Palette.textSecondary)
                                    }
                                    .frame(width: 170, height: 170)
                                }
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.horizontal, Theme.Spacing.screen)
                    .padding(.vertical, Theme.Spacing.lg)
                    .focusSection()
                    .focusScope(defaultFocusNamespace)

                Text("Hold to manage profile")
                    .font(Theme.Font.caption)
                    .foregroundStyle(Theme.Palette.textSecondary)
                    .padding(.horizontal, Theme.Spacing.lg)
                    .padding(.vertical, Theme.Spacing.xs + 2)
                    .glassEffect(.regular, in: .capsule)
            }
        }
        .onAppear {
            model.start()
            evaluatePinPrompt()
        }
        // 9f: the one evaluation key (target and its revision, list, account, identity, blocking, pad).
        .onChange(of: pinPromptInputs) { _, _ in evaluatePinPrompt() }
        .onChange(of: model.profiles.count) { oldCount, newCount in
            // One-shot: profiles land after initial focus may have already settled on Add, so
            // nudge focus onto the first real profile the moment they arrive (empty → non-empty).
            guard !didSeedDefaultFocus, oldCount == 0, newCount > 0 else { return }
            didSeedDefaultFocus = true
            let firstProfileIndex = model.profiles.first?.profileIndex
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) {
                focusedProfile = firstProfileIndex
            }
        }
        .fullScreenCover(item: $editing) { target in
            ProfileEditView(model: model, target: target)
        }
        .fullScreenCover(item: $pinPrompt) { prompt in
            PinEntryView(
                title: String(localized: "Enter PIN for \(prompt.row.profile.name)"),
                subtitle: prompt.action == .select ? nil : String(localized: "This profile is locked."),
                onCancel: { session { $0.cancel() } },
                onSubmit: { pin, done in
                    let asked = prompt
                    model.verifyPin(asked.row, pin: pin) { check in
                        // Round 3 #2: admitted against the prompt, account and list as they are now.
                        let answer: PinPromptRule.Answer
                        if check?.unlocked == true {
                            answer = .unlocked(refreshed: check?.row)
                        } else if check == nil || check?.refused == true {
                            // Audit #2: the identity moved under the prompt; not a wrong PIN.
                            answer = .refused
                        } else {
                            answer = .wrong
                        }
                        let accountCurrent = IdentityGate.shared.isCurrentAccountToken(token: asked.row.listToken)
                        let list = currentListState()
                        let effect = session {
                            $0.answer(answer, asked: asked, accountCurrent: accountCurrent, list: list)
                        }
                        switch effect {
                        case .drop:
                            print("[ProfileSelect] PIN answer dropped: its prompt, account or row is no longer current")
                        case .perform(let action, let row):
                            perform(action, on: row)
                        case .showError:
                            done(pinErrorMessage(check?.result))
                        case .close:
                            // The prompt closes onto the picker, which shows the current list.
                            break
                        }
                    }
                }
            )
        }
    }

    // MARK: - PIN gating

    /// 9f: the pad on screen (`PinPromptRule.ShownPrompt`: row with its list token, action, nonce,
    /// and whether it is the startup pad). Its id carries the nonce, so a re-presented prompt is a new cover.
    private typealias PinPrompt = PinPromptRule.ShownPrompt

    /// Runs one handler on the picker's PIN state and writes back what changed.
    @discardableResult
    private func session<R>(_ body: (inout PinPromptSession) -> R) -> R {
        var state = PinPromptSession(shown: pinPrompt, unlock: startupUnlock)
        let result = body(&state)
        if state.shown != pinPrompt { pinPrompt = state.shown }
        if state.unlock != startupUnlock { startupUnlock = state.unlock }
        return result
    }

    /// The published list: not loaded until `ProfileState.isLoaded`; an empty loaded list stays loaded.
    private func currentListState() -> PinPromptRule.ListState {
        PinPromptRule.listState(model.snapshot)
    }

    private var pinPromptInputs: PinPromptRule.Inputs {
        PinPromptSession(shown: pinPrompt, unlock: startupUnlock).inputs(
            list: currentListState(),
            // Review r8: the repository's state as of now, which the published snapshot may lag.
            authoritative: PinPromptRule.listState(ProfileRepository.shared.state.value_ as? ProfileState),
            isCurrentAccount: { IdentityGate.shared.isCurrentAccountToken(token: $0) },
            identityRevision: identity.revision,
            interactionBlocked: model.isSwitching || identity.coverVisible
        )
    }

    private func evaluatePinPrompt() {
        let inputs = pinPromptInputs
        let step = session { $0.evaluate(inputs) }
        if step == .dismissShown {
            print("[ProfileSelect] PIN pad closed: its account or row is no longer current")
        }
    }

    private func requirePin(for row: DisplayedProfile, action: PinPromptRule.Action) {
        let prompted = session { $0.pick(row, action: action) }
        if !prompted { perform(action, on: row) }
    }

    private func perform(_ action: PinPromptRule.Action, on row: DisplayedProfile) {
        switch action {
        case .select:
            guard !model.isSwitching else { return }
            let enter = onSelected
            Task {
                let entered = await model.selectAndEnter(row, origin: .pickertap, enter: enter)
                // Audit #1: a rejection is never silent. Locked since the tap: ask for the PIN;
                // every other rejection leaves the picker showing the current list.
                if !entered, let locked = model.newlyLockedRow(after: row) {
                    session { $0.promptForNewlyLocked(locked) }
                }
            }
        case .edit:
            editing = ProfileEditTarget(row: row)
        case .delete:
            model.deleteProfile(row)
        }
    }

    private func profileTile<Content: View>(
        name: String,
        isPrimary: Bool = false,
        @ViewBuilder avatar: () -> Content
    ) -> some View {
        ProfileTileLabel(name: name, isPrimary: isPrimary, avatar: avatar)
    }
}

/// Focus-aware profile tile label used with the platter-free `.poster` button style: no grey
/// border — the focused avatar zooms slightly and gets a soft white + accent glow, and the name
/// brightens. `@Environment(\.isFocused)` reflects the enclosing Button's focus.
private struct ProfileTileLabel<Content: View>: View {
    let name: String
    var isPrimary: Bool = false
    let avatar: Content

    @Environment(\.isFocused) private var isFocused

    init(name: String, isPrimary: Bool = false, @ViewBuilder avatar: () -> Content) {
        self.name = name
        self.isPrimary = isPrimary
        self.avatar = avatar()
    }

    var body: some View {
        VStack(spacing: Theme.Spacing.md) {
            // Focus motion comes from the system `.borderless` lift (HIG revamp) — no custom
            // scale or glow on top of it.
            avatar
            Text(name)
                .font(Theme.Font.sectionTitle)
                .foregroundStyle(isFocused ? Theme.Palette.textPrimary : Theme.Palette.textSecondary)
                .lineLimit(1)
            if isPrimary {
                Text("PRIMARY")
                    .font(Theme.Font.caption)
                    .tracking(2)
                    .foregroundStyle(Theme.Palette.star)
                    .padding(.horizontal, Theme.Spacing.md)
                    .padding(.vertical, 4)
                    .glassEffect(.regular, in: .capsule)
            }
        }
        .animation(.easeOut(duration: 0.18), value: isFocused)
    }
}

/// Formats a failed `PinVerifyResult` for display (server message, lockout countdown, or default).
func pinErrorMessage(_ result: PinVerifyResult?) -> String {
    if let message = result?.message, !message.isEmpty { return message }
    if let retry = result?.retryAfterSeconds, retry > 0 {
        return String(localized: "Too many attempts. Try again in \(retry)s.")
    }
    return String(localized: "Incorrect PIN. Try again.")
}

/// Identifiable wrapper so add (nil) / edit (existing) can drive `.fullScreenCover(item:)`.
struct ProfileEditTarget: Identifiable {
    /// Review r6: the displayed row being edited (nil: a new profile).
    let row: DisplayedProfile?
    var profile: NuvioProfile? { row?.profile }
    var id: Int { profile.map { Int($0.profileIndex) } ?? -1 }

}

/// Review r8 #2: the editor's authorisation is the row AS OPENED (list token, slot, id, lock state).
/// Every editor action is admitted against that row, never a re-fetched one. Pure.
enum EditorAuthorisationRule {
    /// The editor's own PIN set/remove, if one ran.
    enum OwnPinOperation: Equatable {
        case none
        case inFlight
        /// Succeeded; the row after it as the repository admitted it (nil: not adoptable).
        case succeeded(DisplayedProfile?)
        case failed
    }

    enum Decision: Equatable {
        case keep
        case update(DisplayedProfile)
        case dismiss
    }

    static func decide(authorised: DisplayedProfile, live rows: [DisplayedProfile], own: OwnPinOperation) -> Decision {
        switch own {
        case .inFlight:
            return .keep // the operation's own refresh lands first; its result decides
        case .succeeded(let after):
            guard let after else { return .dismiss }
            return after == authorised ? .keep : .update(after)
        case .none, .failed:
            let live = rows.first {
                $0.profile.profileIndex == authorised.profile.profileIndex &&
                    $0.profile.id == authorised.profile.id &&
                    $0.listToken == authorised.listToken
            }
            // Gone, replaced, of another list, or locked/unlocked elsewhere: the editor closes.
            guard let live, live.profile.pinEnabled == authorised.profile.pinEnabled else { return .dismiss }
            return .keep
        }
    }
}

/// Add / edit form: name, avatar (cloud catalog picker when available, else color palette), and —
/// for cloud accounts editing an existing profile — the PIN lock (set / change / remove).
struct ProfileEditView: View {
    @ObservedObject var model: ProfilesViewModel
    let target: ProfileEditTarget

    @Environment(\.dismiss) private var dismiss
    @State private var name: String
    @State private var colorHex: String
    @State private var avatarId: String?
    @State private var pinFlow: PinFlow?
    /// Review r8 #2: the row as opened (nil: a new profile), updated only by the editor's own PIN result.
    @State private var authorised: DisplayedProfile?
    @State private var ownPin: EditorAuthorisationRule.OwnPinOperation = .none

    /// A custom avatar URL set elsewhere (e.g. on mobile); preserved unless a catalog avatar or
    /// the color tile is picked here.
    private let originalCustomAvatarUrl: String?

    private let palette = [
        "#E53935", "#1E88E5", "#8E24AA", "#43A047",
        "#FB8C00", "#D81B60", "#00ACC1", "#5E35B1",
    ]

    init(model: ProfilesViewModel, target: ProfileEditTarget) {
        self.model = model
        self.target = target
        _name = State(initialValue: target.profile?.name ?? "")
        _colorHex = State(initialValue: target.profile?.avatarColorHex ?? "#E53935")
        _avatarId = State(initialValue: target.profile?.avatarId)
        _authorised = State(initialValue: target.row)
        originalCustomAvatarUrl = target.profile?.avatarId == nil ? target.profile?.avatarUrl : nil
    }

    /// Live row of the profile being edited (PIN state refreshes after set/clear → pullProfiles);
    /// a row of the current snapshot, so it carries that snapshot's token.
    /// Review r8 #2: what the editor shows and acts on is its authorisation, never a re-fetched row.
    private var liveProfile: NuvioProfile? { authorised?.profile }

    private func applyAuthorisation() {
        guard let opened = authorised else { return }
        switch EditorAuthorisationRule.decide(authorised: opened, live: model.rows, own: ownPin) {
        case .keep:
            break
        case .update(let row):
            authorised = row
        case .dismiss:
            pinFlow = nil
            dismiss()
        }
        if case .succeeded = ownPin { ownPin = .none }
        if ownPin == .failed { ownPin = .none }
    }

    private var selectedCatalogItem: AvatarCatalogItem? {
        model.avatars.first { $0.id == avatarId }
    }

    var body: some View {
        ZStack {
            Theme.Palette.background.ignoresSafeArea()

            ScrollView(.vertical, showsIndicators: false) {
                VStack(spacing: Theme.Spacing.xl) {
                    Text(target.profile == nil ? String(localized: "Add Profile") : String(localized: "Edit Profile"))
                        .font(Theme.Font.screenTitle)
                        .foregroundStyle(Theme.Palette.textPrimary)

                    // Preview
                    ZStack {
                        if let item = selectedCatalogItem {
                            CachedAsyncImage(string: ProfileModelsKt.avatarStorageUrl(storagePath: item.storagePath),
                                             decodeSize: .points(width: 180, height: 180))
                                .clipShape(Circle())
                        } else if let url = originalCustomAvatarUrl, avatarId == nil {
                            CachedAsyncImage(string: url, decodeSize: .points(width: 180, height: 180))
                                .clipShape(Circle())
                        } else {
                            Circle().fill(Color(hexString: colorHex) ?? Theme.Palette.accent)
                            Text(name.trimmingCharacters(in: .whitespaces).prefix(1).uppercased())
                                .font(Theme.Font.hero)
                                .foregroundStyle(.white)
                        }
                    }
                    .frame(width: 150, height: 150)

                    TextField("Name", text: $name)
                        .textFieldStyle(.plain)
                        .font(Theme.Font.body)
                        .foregroundStyle(Theme.Palette.textPrimary)
                        .padding(Theme.Spacing.lg)
                        .frame(maxWidth: 700)
                        .glassEffect(.regular, in: RoundedRectangle(cornerRadius: Theme.Radius.card))
                        .focusRow()

                    // Cloud avatar catalog (hidden when empty — guest mode / offline).
                    if !model.avatars.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: Theme.Spacing.lg) {
                                // "Color" tile — clears the catalog avatar.
                                Button { avatarId = nil } label: {
                                    ZStack {
                                        Circle().fill(Color(hexString: colorHex) ?? Theme.Palette.accent)
                                        Image(systemName: "paintpalette")
                                            .font(Theme.Font.body)
                                            .foregroundStyle(.white)
                                    }
                                    .frame(width: 100, height: 100)
                                    .overlay(
                                        Circle().strokeBorder(
                                            Theme.Palette.textPrimary,
                                            lineWidth: avatarId == nil ? 5 : 0
                                        )
                                    )
                                    .modifier(SwatchFocusLift())
                                }
                                .buttonStyle(.borderless)
                                .accessibilityLabel(String(localized: "Use color avatar"))

                                ForEach(model.avatars, id: \.id) { item in
                                    Button { avatarId = item.id } label: {
                                        CachedAsyncImage(string: ProfileModelsKt.avatarStorageUrl(storagePath: item.storagePath),
                                                         decodeSize: .points(width: 120, height: 120))
                                            .frame(width: 100, height: 100)
                                            .clipShape(Circle())
                                            .overlay(
                                                Circle().strokeBorder(
                                                    Theme.Palette.textPrimary,
                                                    lineWidth: avatarId == item.id ? 5 : 0
                                                )
                                            )
                                            .modifier(FocusRingCircle())
                                    }
                                    .buttonStyle(.borderless)
                                    .accessibilityLabel(
                                        item.displayName.isEmpty
                                            ? String(localized: "Avatar")
                                            : item.displayName
                                    )
                                }
                            }
                            .padding(.horizontal, Theme.Spacing.lg)
                            .padding(.vertical, Theme.Spacing.md)
                        }
                        .focusRow()
                    }

                    // Color palette (used when no catalog avatar is selected).
                    HStack(spacing: Theme.Spacing.lg) {
                        ForEach(palette, id: \.self) { hex in
                            Button {
                                colorHex = hex
                                avatarId = nil
                            } label: {
                                Circle()
                                    .fill(Color(hexString: hex) ?? .gray)
                                    .frame(width: 70, height: 70)
                                    .overlay(
                                        Circle().strokeBorder(
                                            Theme.Palette.textPrimary,
                                            lineWidth: (hex == colorHex && avatarId == nil) ? 5 : 0
                                        )
                                    )
                                    .modifier(SwatchFocusLift())
                            }
                            .buttonStyle(.borderless)
                            .accessibilityIdentifier("profileEdit.swatch.\(hex)")
                        }
                    }
                    .focusRow()

                    // PIN lock — existing profiles on cloud accounts only (RPCs need a session).
                    if let profile = liveProfile, model.isCloudAccount {
                        HStack(spacing: Theme.Spacing.lg) {
                            if profile.pinEnabled {
                                Button {
                                    pinFlow = .enterCurrent(remove: false)
                                } label: {
                                    Label("Change PIN", systemImage: "lock.rotation")
                                        .font(Theme.Font.body)
                                }
                                .buttonStyle(.chip)

                                Button(role: .destructive) {
                                    pinFlow = .enterCurrent(remove: true)
                                } label: {
                                    Label("Remove PIN", systemImage: "lock.slash")
                                        .font(Theme.Font.body)
                                        .foregroundStyle(.red)
                                }
                                .buttonStyle(.chip)
                            } else {
                                Button {
                                    pinFlow = .enterNew(current: nil)
                                } label: {
                                    Label("Set PIN Lock", systemImage: "lock")
                                        .font(Theme.Font.body)
                                }
                                .buttonStyle(.chip)
                            }
                        }
                        .focusRow()
                    }

                    Button { save() } label: {
                        Text("Save")
                            .font(Theme.Font.meta)
                            .prominentAccentLabel()
                            .padding(.horizontal, Theme.Spacing.xl)
                            .padding(.vertical, Theme.Spacing.xs)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(Theme.Palette.accent)
                    // Not `.disabled(isBusy)`: Save is the only control in its row, so disabling it on
                    // press left the row nothing to focus and focus jumped. `save()` guards instead.
                    .accessibilityIdentifier("profileEdit.save")
                    .focusRow()

                    if let row = authorised, model.profiles.count > 1 {
                        Button(role: .destructive) {
                            model.deleteProfile(row) { dismiss() }
                        } label: {
                            Label("Delete Profile", systemImage: "trash")
                                .font(Theme.Font.body)
                                .foregroundStyle(.red)
                        }
                        .buttonStyle(.chip)
                        .focusRow()
                    }
                }
                .padding(Theme.Spacing.screen)
            }
        }
        .fullScreenCover(item: $pinFlow) { flow in
            pinFlowView(flow)
        }
        // Review r7 #3: an account-published transition shows no cover (4.6), so nothing else closes
        // an editor whose row went away or now belongs to another account's list.
        .onChange(of: model.rows) { _, _ in applyAuthorisation() }
        .onChange(of: ownPin) { _, _ in applyAuthorisation() }
    }

    // MARK: - PIN flows

    private enum PinFlow: Identifiable {
        /// Verify the current PIN, then either remove the lock or continue to a new PIN.
        case enterCurrent(remove: Bool)
        /// Set a new PIN (with the verified current PIN when changing).
        case enterNew(current: String?)

        var id: String {
            switch self {
            case .enterCurrent(let remove): return "current-\(remove)"
            case .enterNew(let current): return "new-\(current ?? "none")"
            }
        }
    }

    @ViewBuilder
    private func pinFlowView(_ flow: PinFlow) -> some View {
        switch flow {
        case .enterCurrent(let remove):
            PinEntryView(
                title: String(localized: "Enter current PIN"),
                subtitle: remove ? String(localized: "Confirm the PIN to remove the lock.") : String(localized: "Confirm the PIN before choosing a new one."),
                onCancel: { pinFlow = nil },
                onSubmit: { pin, done in
                    guard let row = authorised else { pinFlow = nil; return }
                    if remove {
                        ownPin = .inFlight
                        model.clearPin(row, currentPin: pin) { check in
                            if check?.unlocked == true {
                                pinFlow = nil
                                ownPin = .succeeded(check?.row)
                            } else {
                                ownPin = .failed
                                done(pinErrorMessage(check?.result))
                            }
                        }
                    } else {
                        model.verifyPin(row, pin: pin) { check in
                            if check?.unlocked == true {
                                pinFlow = .enterNew(current: pin)
                            } else if check == nil || check?.refused == true {
                                pinFlow = nil
                            } else {
                                done(pinErrorMessage(check?.result))
                            }
                        }
                    }
                }
            )
        case .enterNew(let current):
            PinEntryView(
                title: String(localized: "Choose a 4-digit PIN"),
                subtitle: String(localized: "This profile will require the PIN to open."),
                onCancel: { pinFlow = nil },
                onSubmit: { pin, done in
                    guard let row = authorised else { pinFlow = nil; return }
                    ownPin = .inFlight
                    model.setPin(row, pin: pin, currentPin: current) { check in
                        if check?.unlocked == true {
                            pinFlow = nil
                            ownPin = .succeeded(check?.row)
                        } else {
                            ownPin = .failed
                            done(pinErrorMessage(check?.result))
                        }
                    }
                }
            )
        }
    }

    // MARK: - Save

    private func save() {
        guard !model.isBusy else { return }
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        let finalName = trimmed.isEmpty ? String(localized: "Profile") : trimmed

        // Catalog avatar → store BOTH id and resolved URL (cross-device renderable without a
        // catalog lookup). Color tile → clear both. Untouched custom URL → preserve it.
        let finalAvatarUrl: String?
        if let item = selectedCatalogItem {
            finalAvatarUrl = ProfileModelsKt.avatarStorageUrl(storagePath: item.storagePath)
        } else {
            finalAvatarUrl = originalCustomAvatarUrl
        }

        // Review r8 #2: Save is admitted against the authorisation (the row as opened, or as the
        // editor's own PIN operation returned it); the repository refuses it if the list moved on.
        if let row = authorised {
            model.updateProfile(
                row,
                name: finalName,
                colorHex: colorHex,
                avatarId: avatarId,
                avatarUrl: finalAvatarUrl
            ) { dismiss() }
        } else {
            model.createProfile(
                name: finalName,
                colorHex: colorHex,
                avatarId: avatarId,
                avatarUrl: finalAvatarUrl
            ) { dismiss() }
        }
    }
}

/// Focus lift for the colour swatches and the "Color" tile. `.borderless` lifts only the IMAGES in a
/// label, so a plain coloured circle got no focus indication at all on the Apple TV (device pass
/// 2026-10-17: focus sat on a swatch with nothing visibly focused). Scales and shadows the label
/// itself; the white selection ring stays separate.
private struct SwatchFocusLift: ViewModifier {
    @Environment(\.isFocused) private var isFocused
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .scaleEffect(isFocused ? 1.2 : 1)
            .shadow(color: .black.opacity(isFocused ? 0.55 : 0), radius: isFocused ? 14 : 0, y: isFocused ? 8 : 0)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: isFocused)
    }
}

/// Focus visuals for the circular avatar tiles in the profile editor: the system
/// `.borderless` lift carries the focus read (HIG revamp — no accent ring, no custom scale).
/// Selection keeps its separate white ring.
private struct FocusRingCircle: ViewModifier {
    func body(content: Content) -> some View {
        content
    }
}
