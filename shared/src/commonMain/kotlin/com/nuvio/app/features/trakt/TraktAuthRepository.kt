@file:OptIn(TrackerCredentialIssuer::class, ExperimentalObjCRefinement::class)

package com.nuvio.app.features.trakt

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.TrackerCredentialIssuer
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watchstate.CredentialLoadGate
import com.nuvio.app.features.watchstate.OwnerGate
import com.nuvio.app.features.watchstate.PlaybackOwner
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import com.nuvio.app.features.watchstate.rules.FlowOwnerDecision
import com.nuvio.app.features.watchstate.rules.FlowOwnerKey
import com.nuvio.app.features.watchstate.rules.FlowOwnerVerdict
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.i18n.StringKey
import com.nuvio.app.core.i18n.resourceString

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.addons.httpPostJsonWithHeaders
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.random.Random

object TraktAuthRepository : TrackingAuthProvider {
    private const val BASE_URL = "https://api.trakt.tv"
    private const val AUTHORIZE_URL = "https://trakt.tv/oauth/authorize"
    private const val API_VERSION = "2"

    private val log = Logger.withTag("TraktAuth")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("TraktAuthRepository"))
    private val refreshMutex = Mutex()

    private val _uiState = MutableStateFlow(TraktAuthUiState())
    val uiState: StateFlow<TraktAuthUiState> = _uiState.asStateFlow()

    private val _isAuthenticated = MutableStateFlow(false)
    override val isAuthenticated: StateFlow<Boolean> = _isAuthenticated.asStateFlow()

    override val descriptor = TrackingProviderDescriptor(
        id = TrackingProviderId.TRAKT,
        displayName = "Trakt",
        capabilities = setOf(
            TrackingCapability.AUTHENTICATION,
            TrackingCapability.LIBRARY_READ,
            TrackingCapability.LIBRARY_WRITE,
            TrackingCapability.WATCHED_READ,
            TrackingCapability.WATCHED_WRITE,
            TrackingCapability.PROGRESS_READ,
            TrackingCapability.PROGRESS_WRITE,
            TrackingCapability.SCROBBLE,
            TrackingCapability.COMMENTS,
            TrackingCapability.RECOMMENDATIONS,
        ),
    )

    init {
        TrackingProviderRegistry.register(this)
    }

    private var hasLoaded = false
    private var currentProfileId: Int = 1
    private var profileGeneration: Long = 0L

    /** A refresh's [FlowOwner]: identified by its refresh token instead (see [holds]). */
    private val ANY_GENERATION = -1L
    private var authState = TraktAuthState()

    private var deviceFlowJob: Job? = null
    /** O1a r6 (R7): whose device flow [deviceFlowJob] is; a cancel stops only its own owner's flow. */
    private var deviceFlowOwner: FlowOwner? = null
    private var deviceUserCode: String? = null
    private var deviceVerificationUrl: String? = null
    private var deviceExpiresAtMillis: Long? = null

    // TrackingAuthProvider speaks the provider-neutral (no-argument) lifecycle; the fork's
    // per-profile auth isolation lives in the `profileId` overloads below, which stay the
    // authoritative entry points (Swift's TraktViewModel and the tvOS profile fan-out call them
    // with an explicit id). The no-argument overrides resolve the active profile and delegate, so
    // registry-driven calls cannot silently load another profile's credentials.
    override fun ensureLoaded() {
        ensureLoaded(ProfileRepository.activeProfileId)
    }

    override fun onProfileChanged() {
        onProfileChanged(ProfileRepository.activeProfileId)
    }

    override fun ensureLoaded(profileId: Int) {
        admit(profileId)
    }

    /**
     * Spec 2.6.2 (O1a r5): only the active profile's credentials, or the fan-out's step, load. False
     * when refused: an action that writes the store or a slot's storage then does nothing.
     */
    private fun admit(profileId: Int): Boolean {
        if (IdentityGate.barrierMode) {
            return CredentialLoadGate.load("trakt", profileId, null, loaded = { hasLoaded && currentProfileId == profileId }) { loadFromDisk(profileId) }
        }
        if (!(hasLoaded && currentProfileId == profileId)) loadFromDisk(profileId)
        return true
    }

    fun onProfileChanged(profileId: Int, credentials: CredentialContext? = null) {
        if (IdentityGate.barrierMode) {
            CredentialLoadGate.load("trakt", profileId, credentials, loaded = { false }) { loadFromDisk(profileId) }
            return
        }
        loadFromDisk(profileId)
    }

    override fun clearLocalState() {
        TraktWatchedShowSnapshotRepository.clear()
        cancelDeviceFlowInternal()
        // Spec 2.6.2 (O1a r5): under the commit lock, so a flow's write (checked there) sees either
        // the old generation and lands before the wipe erases storage, or the new one and drops.
        IdentityLocks.withCommit {
            hasLoaded = false
            currentProfileId = 1
            profileGeneration += 1L
            authState = TraktAuthState()
        }
        publish()
    }

    /**
     * Drops a profile's stored credentials without touching the in-memory state of the active
     * profile. The fork's [TraktAuthStorage] has no delete primitive, so an empty payload is
     * written — [loadFromDisk] treats blank as "no credentials", which is what removal means here.
     */
    override fun removeStoredProfile(profileId: Int) {
        TraktAuthStorage.savePayload(profileId, "")
        TraktScrobbleRepository.clearPendingStopsAsync(profileId)
    }

    /**
     * Slug of the Trakt user connected for the loaded profile, or null before the user settings
     * were fetched. BUG-220 stamps each pending scrobble stop with it, so a replay never lands in
     * a different account; a token invalidation followed by a reconnect to the same user still
     * replays.
     */
    private fun currentUserSlug(): String? = authState.userSlug?.takeIf(String::isNotBlank)

    /** Base mode, B26: the loaded profile's slug for the Slot path's entries and its replay. */
    @CurrentProfileCredentials
    @HiddenFromObjC
    internal fun currentAccountSlug(): String? = currentUserSlug()

    fun snapshot(profileId: Int = ProfileRepository.activeProfileId): TraktAuthUiState {
        ensureLoaded(profileId)
        return _uiState.value
    }

    fun hasRequiredCredentials(): Boolean =
        TraktConfig.CLIENT_ID.isNotBlank() && TraktConfig.CLIENT_SECRET.isNotBlank()

    fun onConnectRequested(profileId: Int = ProfileRepository.activeProfileId): String? {
        val owner = admitOwner(profileId) ?: return null
        if (!hasRequiredCredentials()) {
            publish(errorMessage = resourceString("Missing Trakt credentials", StringKey.trakt_missing_credentials))
            return null
        }

        val oauthState = generateOauthState()
        if (!writeFor(owner, "connect") {
        authState = authState.copy(
            pendingAuthorizationState = oauthState,
            pendingAuthorizationStartedAtMillis = TraktPlatformClock.nowEpochMs(),
        ) }) return null
        publish(
            statusMessage = resourceString("Complete Trakt sign in in your browser", StringKey.trakt_complete_sign_in_browser),
            errorMessage = null,
        )

        return buildAuthorizationUrl(oauthState)
    }

    fun pendingAuthorizationUrl(profileId: Int = ProfileRepository.activeProfileId): String? {
        ensureLoaded(profileId)
        val oauthState = authState.pendingAuthorizationState ?: return null
        return buildAuthorizationUrl(oauthState)
    }

    fun onCancelAuthorization(profileId: Int = ProfileRepository.activeProfileId) {
        cancelAuthorization(admitOwner(profileId) ?: return)
    }

    private fun cancelAuthorization(owner: FlowOwner) {
        clearPendingAuthorization(owner)
        publish(statusMessage = null, errorMessage = null)
    }

    fun onCancelDeviceFlow(profileId: Int = ProfileRepository.activeProfileId) {
        val owner = admitOwner(profileId) ?: return
        // O1a r6 (R7): only this owner's flow, checked in the section that cancels it.
        IdentityLocks.withCommit { if (deviceFlowOwner == owner && holds(owner, "cancelDeviceFlow")) cancelDeviceFlowInternal() }
        cancelAuthorization(owner)
    }

    /**
     * Starts the Trakt OAuth device-code flow (for TV / limited-input devices):
     * requests a user code, publishes it via [TraktAuthUiState.deviceUserCode] /
     * [TraktAuthUiState.deviceVerificationUrl], then polls `/oauth/device/token`
     * until approved, denied, or expired.
     */
    fun onStartDeviceFlow(profileId: Int = ProfileRepository.activeProfileId) {
        val owner = admitOwner(profileId) ?: return
        if (!hasRequiredCredentials()) {
            publish(errorMessage = resourceString("Missing Trakt credentials", StringKey.trakt_missing_credentials))
            return
        }
        if (deviceFlowJob?.isActive == true) return
        deviceFlowOwner = owner
        deviceFlowJob = scope.launch {
            runDeviceFlow(owner)
        }
    }

    /** Test seam: runs between an approved poll and its write (a completion past its last suspension). */
    internal var beforeDeviceTokenApply: suspend () -> Unit = {}

    private suspend fun runDeviceFlow(owner: FlowOwner) {
        publish(isLoading = true, errorMessage = null)

        val jsonHeaders = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
        )

        val codeResponse = runCatching {
            httpRequestRaw(
                method = "POST",
                url = "$BASE_URL/oauth/device/code",
                headers = jsonHeaders,
                body = json.encodeToString(TraktDeviceCodeRequest(clientId = TraktConfig.CLIENT_ID)),
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Trakt device code request failed: ${error.message}" }
        }.getOrNull()

        val parsed = codeResponse
            ?.takeIf { it.status in 200..299 }
            ?.let { response ->
                runCatching { json.decodeFromString<TraktDeviceCodeResponse>(response.body) }
                    .onFailure { log.w { "Invalid Trakt device code response: ${it.message}" } }
                    .getOrNull()
            }

        if (parsed == null) {
            clearDeviceFlowState()
            publish(
                isLoading = false,
                errorMessage = resourceString("Failed to complete Trakt sign in", StringKey.trakt_sign_in_complete_failed),
            )
            return
        }

        val expiresAtMillis = TraktPlatformClock.nowEpochMs() + parsed.expiresIn.toLong() * 1_000L
        deviceUserCode = parsed.userCode
        deviceVerificationUrl = parsed.verificationUrl
        deviceExpiresAtMillis = expiresAtMillis
        publish(isLoading = false, statusMessage = null, errorMessage = null)

        var intervalSeconds = parsed.interval.coerceAtLeast(1)
        val tokenBody = json.encodeToString(
            TraktDeviceTokenRequest(
                code = parsed.deviceCode,
                clientId = TraktConfig.CLIENT_ID,
                clientSecret = TraktConfig.CLIENT_SECRET,
            ),
        )

        while (TraktPlatformClock.nowEpochMs() < expiresAtMillis) {
            delay(intervalSeconds * 1_000L)

            val poll = runCatching {
                httpRequestRaw(
                    method = "POST",
                    url = "$BASE_URL/oauth/device/token",
                    headers = jsonHeaders,
                    body = tokenBody,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                log.w { "Trakt device token poll failed: ${error.message}" }
            }.getOrNull() ?: continue

            when (poll.status) {
                200 -> {
                    val token = runCatching { json.decodeFromString<TraktTokenResponse>(poll.body) }.getOrNull()
                    clearDeviceFlowState()
                    if (token == null) {
                        publish(
                            isLoading = false,
                            errorMessage = resourceString("Invalid Trakt token response", StringKey.trakt_invalid_token_response),
                        )
                        return
                    }
                    beforeDeviceTokenApply()
                    applyTokenResponse(token, owner)
                    return
                }
                400 -> Unit // Pending — user hasn't approved yet; keep polling.
                429 -> intervalSeconds += 1 // Slow down.
                404, 409, 410, 418 -> {
                    clearDeviceFlowState()
                    val message = when (poll.status) {
                        418 -> resourceString("Authorization denied", StringKey.trakt_authorization_denied)
                        else -> resourceString("Failed to complete Trakt sign in", StringKey.trakt_sign_in_complete_failed)
                    }
                    publish(isLoading = false, statusMessage = null, errorMessage = message)
                    return
                }
                else -> Unit // Transient server error; keep polling until expiry.
            }
        }

        clearDeviceFlowState()
        publish(
            isLoading = false,
            statusMessage = null,
            errorMessage = resourceString("Failed to complete Trakt sign in", StringKey.trakt_sign_in_complete_failed),
        )
    }

    private fun cancelDeviceFlowInternal() {
        deviceFlowJob?.cancel()
        deviceFlowJob = null
        deviceFlowOwner = null
        clearDeviceFlowState()
    }

    private fun clearDeviceFlowState() {
        deviceUserCode = null
        deviceVerificationUrl = null
        deviceExpiresAtMillis = null
    }

    private suspend fun applyTokenResponse(parsed: TraktTokenResponse, owner: FlowOwner) {
        val signedIn = establish(owner, "deviceToken") {
        authState = authState.copy(
            accessToken = parsed.accessToken,
            refreshToken = parsed.refreshToken,
            tokenType = parsed.tokenType,
            createdAt = parsed.createdAt,
            expiresIn = parsed.expiresIn,
            pendingAuthorizationState = null,
            pendingAuthorizationStartedAtMillis = null,
        ) } ?: return
        refreshUserSettings(signedIn)
        publish(
            isLoading = false,
            statusMessage = resourceString("Connected to Trakt", StringKey.trakt_connected_status),
            errorMessage = null,
        )
    }

    fun onAuthLaunchFailed(reason: String) {
        publish(errorMessage = reason)
    }

    fun onAuthCallbackReceived(callbackUrl: String) {
        val owner = admitOwner(ProfileRepository.activeProfileId) ?: return
        if (!callbackUrl.startsWith("${TraktConfig.REDIRECT_URI}?", ignoreCase = true) &&
            !callbackUrl.equals(TraktConfig.REDIRECT_URI, ignoreCase = true)
        ) {
            return
        }

        scope.launch {
            completeAuthorizationFromCallback(callbackUrl, owner)
        }
    }

    override fun handleAuthCallback(url: String): Boolean {
        if (!isTraktAuthCallback(url)) return false
        onAuthCallbackReceived(url)
        return true
    }

    private fun isTraktAuthCallback(url: String): Boolean =
        url == TraktConfig.REDIRECT_URI || url.startsWith("${TraktConfig.REDIRECT_URI}?")

    /**
     * O2 B1a (spec 2.5.2, R9; 2.6.2, I9): the issuer of a viewing's Trakt credential. The token, the
     * slug and the sign-in's generation are read in the commit section that admits [owner]'s slot and
     * checks `OwnerGate.holds(owner)`; null when it does not hold, is signed out or has no token.
     */
    @HiddenFromObjC
    suspend fun credentialFor(owner: PlaybackOwner): TraktCredential? = accessTokenFor(TokenAsk.Owned(owner)).credential

    /**
     * O2 B1a (r9b): the current profile's credential, for the listed callers only (the opt-in), in the
     * three shapes they had: null on a refusal, a throw ([TraktCurrentCredential.orThrow]), the class.
     * Replaces the four current-profile accessors, which are gone (I9).
     */
    @CurrentProfileCredentials
    @HiddenFromObjC
    suspend fun credentialForCurrent(): TraktCurrentCredential = credentialForSlot(currentProfileId)

    /** [credentialForCurrent] for a named slot (beta.30's `Slot` ask, the tests' slot reads). */
    @CurrentProfileCredentials
    @HiddenFromObjC
    internal suspend fun credentialForSlot(profileId: Int): TraktCurrentCredential = try {
        val found = accessTokenFor(TokenAsk.Slot(profileId))
        TraktCurrentCredential(found.tokenClass, found.credential, refused = false)
    } catch (_: TraktHeadersRefused) {
        TraktCurrentCredential(TraktTokenClass.Unavailable(TraktTokenUnavailableCause.NotOwned), null, refused = true)
    }

    /**
     * O2 B1a (2.4.4 item 6): [owner]'s Trakt connection, read in one commit section while it holds;
     * null when it does not hold or no account is connected. The slug stamps a queued stop (R8).
     */
    @HiddenFromObjC
    fun connectionFor(owner: PlaybackOwner): TraktOwnerConnection? = IdentityLocks.withCommit {
        val connected = hasRequiredCredentials() && admit(owner.ref.slot) && OwnerGate.holds(owner) && authState.isAuthenticated
        if (connected) TraktOwnerConnection(currentUserSlug(), profileGeneration) else null
    }

    /** The credential of the token just read for [slot], in the section that read it. */
    private fun credentialOf(slot: Int, token: String): TraktCredential =
        TraktCredential(slot, profileGeneration, liveAccount(), bearerHeaders(token), currentUserSlug())

    /** O1a r6 (R8): a flow's own send: the token of the sign-in [owner] holds, or null. */
    private suspend fun authorizedHeadersFor(owner: FlowOwner): Map<String, String>? =
        accessTokenFor(TokenAsk.Owner(owner)).token?.let(::bearerHeaders)

    private fun bearerHeaders(accessToken: String): Map<String, String> =
        mapOf(
            "trakt-api-version" to API_VERSION,
            "trakt-api-key" to TraktConfig.CLIENT_ID,
            "Authorization" to "Bearer $accessToken",
        )

    suspend fun refreshUserSettings(profileId: Int = currentProfileId): String? =
        refreshUserSettings(admitOwner(profileId) ?: return null)

    /**
     * O2 B2 (item 6, B11 gone): the owned replay's settings refresh. Admitted in one commit section only
     * while [owner] holds on the sign-in [signIn] (T-B34); the GET carries that sign-in's token and its
     * answer is stored only if the sign-in has not moved (`writeFor`).
     */
    @HiddenFromObjC
    suspend fun refreshUserSettings(owner: PlaybackOwner, signIn: Long): String? = refreshUserSettings(
        IdentityLocks.withCommit {
            if (admit(owner.ref.slot) && OwnerGate.holds(owner) && profileGeneration == signIn) {
                FlowOwner(owner.ref.slot, profileGeneration, liveAccount())
            } else {
                null
            }
        } ?: return null,
    )

    private suspend fun refreshUserSettings(owner: FlowOwner): String? {
        val headers = authorizedHeadersFor(owner) ?: return null
        val response = runCatching {
            httpGetTextWithHeaders(
                url = "$BASE_URL/users/settings",
                headers = headers,
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Failed to fetch Trakt user settings: ${error.message}" }
        }.getOrNull() ?: return null

        val parsed = runCatching {
            json.decodeFromString<TraktUserSettingsResponse>(response)
        }.getOrNull() ?: return null

        if (!writeFor(owner, "userSettings") {
        authState = authState.copy(
            username = parsed.user?.username,
            userSlug = parsed.user?.ids?.slug,
        ) }) return null
        publish()
        return authState.username
    }

    fun onDisconnectRequested(profileId: Int = currentProfileId) {
        val owner = admitOwner(profileId) ?: return
        scope.launch {
            disconnect(owner)
        }
    }

    private suspend fun completeAuthorizationFromCallback(callbackUrl: String, owner: FlowOwner) {
        // The launch suspended: the pending state read below must still be this sign-in's.
        if (!owns(owner, "callback")) return
        publish(isLoading = true, errorMessage = null)

        val parsedUrl = runCatching { Url(callbackUrl) }
            .onFailure {
                log.w { "Invalid Trakt callback URL: ${it.message}" }
            }
            .getOrNull()

        if (parsedUrl == null) {
            clearPendingAuthorization(owner)
            publish(
                isLoading = false,
                errorMessage = resourceString("Invalid Trakt callback", StringKey.trakt_invalid_callback),
            )
            return
        }

        val errorCode = parsedUrl.parameters["error"]
        if (!errorCode.isNullOrBlank()) {
            val errorDescription = parsedUrl.parameters["error_description"]
                ?: resourceString("Authorization denied", StringKey.trakt_authorization_denied)
            clearPendingAuthorization(owner)
            publish(
                isLoading = false,
                errorMessage = errorDescription,
            )
            return
        }

        val code = parsedUrl.parameters["code"].orEmpty().trim()
        if (code.isBlank()) {
            clearPendingAuthorization(owner)
            publish(
                isLoading = false,
                errorMessage = resourceString("Trakt did not return an authorization code", StringKey.trakt_missing_auth_code),
            )
            return
        }

        val expectedState = authState.pendingAuthorizationState
        val callbackState = parsedUrl.parameters["state"].orEmpty().trim()
        if (!expectedState.isNullOrBlank() && callbackState != expectedState) {
            clearPendingAuthorization(owner)
            publish(
                isLoading = false,
                errorMessage = resourceString("Invalid Trakt callback state", StringKey.trakt_invalid_callback_state),
            )
            return
        }

        exchangeAuthorizationCode(code, owner)
    }

    private suspend fun exchangeAuthorizationCode(code: String, owner: FlowOwner) {
        val body = json.encodeToString(
            TraktAuthorizationCodeRequest(
                code = code,
                clientId = TraktConfig.CLIENT_ID,
                clientSecret = TraktConfig.CLIENT_SECRET,
                redirectUri = TraktConfig.REDIRECT_URI,
            ),
        )

        if (!owns(owner, "codeExchangeSend")) return
        val response = runCatching {
            httpPostJsonWithHeaders(
                url = "$BASE_URL/oauth/token",
                body = body,
                headers = emptyMap(),
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Failed to exchange Trakt auth code: ${error.message}" }
        }.getOrNull()

        if (response == null) {
            clearPendingAuthorization(owner)
            publish(isLoading = false, errorMessage = resourceString("Failed to complete Trakt sign in", StringKey.trakt_sign_in_complete_failed))
            return
        }

        val parsed = runCatching {
            json.decodeFromString<TraktTokenResponse>(response)
        }.getOrNull()

        if (parsed == null) {
            clearPendingAuthorization(owner)
            publish(isLoading = false, errorMessage = resourceString("Invalid Trakt token response", StringKey.trakt_invalid_token_response))
            return
        }

        val signedIn = establish(owner, "codeExchange") {
        authState = authState.copy(
            accessToken = parsed.accessToken,
            refreshToken = parsed.refreshToken,
            tokenType = parsed.tokenType,
            createdAt = parsed.createdAt,
            expiresIn = parsed.expiresIn,
            pendingAuthorizationState = null,
            pendingAuthorizationStartedAtMillis = null,
        ) } ?: return
        refreshUserSettings(signedIn)
        publish(
            isLoading = false,
            statusMessage = resourceString("Connected to Trakt", StringKey.trakt_connected_status),
            errorMessage = null,
        )
    }

    private suspend fun disconnect(owner: FlowOwner) {
        // Spec 2.6.2 (O1a r5): the revoke sends the store's token, which must be this sign-in's.
        val token = IdentityLocks.withCommit { if (holds(owner, "disconnect")) authState.accessToken.orEmpty() else null } ?: return
        publish(isLoading = true, errorMessage = null)

        if (token.isNotBlank() && hasRequiredCredentials()) {
            val body = json.encodeToString(
                TraktRevokeRequest(
                    token = token,
                    clientId = TraktConfig.CLIENT_ID,
                    clientSecret = TraktConfig.CLIENT_SECRET,
                ),
            )
            runCatching {
                httpPostJsonWithHeaders(
                    url = "$BASE_URL/oauth/revoke",
                    body = body,
                    headers = emptyMap(),
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                log.w { "Failed to revoke Trakt token: ${error.message}" }
            }
        }

        // The revoke suspended: the remote delete and the stop clear go out for this sign-in only.
        if (!owns(owner, "disconnectRemote")) { publish(isLoading = false); return }
        // O1a r6 (finding 2): checked again under the sync mutex right before each remote call.
        TraktCredentialSync.deleteRemote(owner.slot) { owns(owner, "deleteRemote") && sessionIs(owner.account) }
        // BUG-220: a stop queued for this account must never replay into the next one connected
        // (cleared under the queue lock, so an in-flight drain cannot write it back). O1a r6: only
        // while this sign-in is held, decided in the clear's own commit section.
        TraktScrobbleRepository.clearPendingStops(owner.slot) { holds(owner, "clearStops") }
        if (!writeFor(owner, "disconnect") { authState = TraktAuthState() }) return
        publish(
            isLoading = false,
            statusMessage = resourceString("Disconnected from Trakt", StringKey.trakt_disconnected_status),
            errorMessage = null,
        )
    }

    /** Who asks for a token: a slot's lookup (admitted in the section) or a flow's owner (held). */
    private sealed interface TokenAsk {
        data class Slot(val id: Int) : TokenAsk
        data class Owner(val owner: FlowOwner) : TokenAsk

        /** O2 B1a: a viewing's owner, admitted only while `OwnerGate.holds(owner)` (refused, not thrown). */
        data class Owned(val owner: PlaybackOwner) : TokenAsk
    }

    /**
     * The access token to send for [ask], refreshed first when it expires; null when there is none.
     * Spec 2.6.2 (d), O1a r6 (findings 3, R6, R8): one commit section admits the ask, reads the
     * tokens from the state that admission leaves, and returns the fresh token or the one to spend,
     * so a switch cannot land between the check and the read. A refused slot lookup throws
     * [TraktHeadersRefused] unless the slot is the held one and its token is fresh.
     *
     * O1b D7 (H18): every exit is classified by [TraktTokenClass]; the token goes out only with `Token`.
     */
    private suspend fun accessTokenFor(ask: TokenAsk): TokenFor = refreshMutex.withLock {
        if (!hasRequiredCredentials()) return@withLock TokenFor(TraktTokenClass.SignedOut)
        val profileId = when (ask) { is TokenAsk.Slot -> ask.id; is TokenAsk.Owner -> ask.owner.slot; is TokenAsk.Owned -> ask.owner.ref.slot }
        var spender: FlowOwner? = null
        var issued: TraktCredential? = null
        val (step, spend) = IdentityLocks.withCommit {
            val admitted = when (ask) {
                is TokenAsk.Slot -> admit(profileId)
                is TokenAsk.Owner -> holds(ask.owner, "tokenFor")
                is TokenAsk.Owned -> admit(profileId) && OwnerGate.holds(ask.owner)
            }
            val fresh = currentProfileId == profileId && !isTokenExpiredOrExpiring(authState)
            if (!admitted && ask is TokenAsk.Slot && !fresh) throw TraktHeadersRefused()
            val step = TraktTokenClass.beforeRefresh(
                clientCredentials = true,
                ownerAskRefused = !admitted && ask !is TokenAsk.Slot,
                authenticated = authState.isAuthenticated,
                fresh = fresh,
                accessTokenBlank = authState.accessToken.isNullOrBlank(),
                refreshTokenBlank = authState.refreshToken.isNullOrBlank(),
            )
            if (step == TraktTokenStep.Refresh) spender = FlowOwner(profileId, ANY_GENERATION, liveAccount())
            val token = if (fresh) authState.accessToken?.trim() else authState.refreshToken
            if (step == TraktTokenStep.Done(TraktTokenClass.Token) && token != null) issued = credentialOf(profileId, token)
            step to token
        }
        if (step is TraktTokenStep.Done) return@withLock TokenFor(step.tokenClass, spend?.takeIf { step.tokenClass == TraktTokenClass.Token }, issued)
        val refreshToken = checkNotNull(spend)
        fun exit(exit: TraktRefreshExit, token: String? = null) = TokenFor(TraktTokenClass.afterRefresh(exit), token)
        val refreshOwner = spender ?: return@withLock exit(TraktRefreshExit.NoRefreshOwner)

        val body = json.encodeToString(
            TraktRefreshTokenRequest(
                refreshToken = refreshToken,
                clientId = TraktConfig.CLIENT_ID,
                clientSecret = TraktConfig.CLIENT_SECRET,
                redirectUri = TraktConfig.REDIRECT_URI,
            ),
        )

        val response = runCatching {
            httpRequestRaw(
                method = "POST",
                url = "$BASE_URL/oauth/token",
                body = body,
                headers = mapOf(
                    "Accept" to "application/json",
                    "Content-Type" to "application/json",
                ),
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Trakt token refresh transport failure: ${error.message}" }
        }.getOrNull() ?: return@withLock exit(TraktRefreshExit.TransportFailure)

        if (!IdentityGate.barrierMode && (ProfileRepository.activeProfileId != profileId || authState.refreshToken != refreshToken)) {
            return@withLock TokenFor(TraktTokenClass.SignedOut) // D7: base mode only, the tip's null
        }

        when (traktTokenRefreshResponseAction(response.status)) {
            TraktTokenRefreshResponseAction.INVALIDATE -> {
                log.w { "Trakt rejected the refresh token with HTTP 400; clearing local credentials" }
                val cleared = invalidateCredentials(refreshOwner, refreshToken)
                return@withLock exit(if (cleared) TraktRefreshExit.RejectedCleared else TraktRefreshExit.RejectedClearRefused)
            }

            TraktTokenRefreshResponseAction.TRANSIENT_FAILURE -> {
                log.w { "Trakt token refresh failed with HTTP ${response.status}" }
                return@withLock exit(TraktRefreshExit.HttpFailure)
            }

            TraktTokenRefreshResponseAction.ACCEPT -> Unit
        }

        val parsed = runCatching {
            json.decodeFromString<TraktTokenResponse>(response.body)
        }.getOrNull() ?: return@withLock exit(TraktRefreshExit.ParseFailure)

        var refreshed: TraktCredential? = null
        if (!writeFor(refreshOwner, "tokenRefresh", refreshToken) {
        authState = authState.copy(
            accessToken = parsed.accessToken,
            refreshToken = parsed.refreshToken,
            tokenType = parsed.tokenType,
            createdAt = parsed.createdAt,
            expiresIn = parsed.expiresIn,
        )
        // O2 B1a: the refreshed token's credential, read in the write's own section. An Owned ask is
        // issued only if its owner still holds here; a refresh is otherwise kept for the next ask.
        val token = parsed.accessToken.trim()
        if (token.isNotBlank() && (ask !is TokenAsk.Owned || OwnerGate.holds(ask.owner))) refreshed = credentialOf(refreshOwner.slot, token)
        }) return@withLock exit(TraktRefreshExit.WriteRefused)
        publish()
        parsed.accessToken.trim().takeIf { it.isNotBlank() }
            ?.let { TokenFor(TraktTokenClass.afterRefresh(TraktRefreshExit.Accepted), it, refreshed) } ?: exit(TraktRefreshExit.AcceptedBlankToken)
    }

    /** O1b D7: [accessTokenFor]'s class, with the token (and, O2 B1a, its credential) only for [TraktTokenClass.Token]. */
    private class TokenFor(val tokenClass: TraktTokenClass, val token: String? = null, val credential: TraktCredential? = null)

    /** D7: true only when `establish` admitted the clear of [refreshToken]'s sign-in. */
    private suspend fun invalidateCredentials(refreshOwner: FlowOwner, refreshToken: String): Boolean {
        // O1a r6 (R3): the clear is a new sign-in state (generation bumped in its section), so the
        // remote delete below goes out only while the slot is still this cleared one.
        val cleared = establish(refreshOwner, "invalidate", refreshToken) { authState = TraktAuthState() } ?: return false
        publish(
            isLoading = false,
            statusMessage = null,
            errorMessage = resourceString(
                "Your Trakt authorization is no longer valid. Reconnect your Trakt account.",
                StringKey.trakt_authorization_expired_reconnect,
            ),
        )
        TraktCredentialSync.deleteRemote(cleared.slot) { owns(cleared, "invalidateRemote") && sessionIs(cleared.account) }
        return true
    }

    private fun loadFromDisk(profileId: Int) {
        cancelDeviceFlowInternal()
        currentProfileId = profileId
        profileGeneration += 1L
        hasLoaded = true
        val payload = TraktAuthStorage.loadPayload(profileId).orEmpty().trim()
        authState = if (payload.isBlank()) {
            TraktAuthState()
        } else {
            runCatching { json.decodeFromString<TraktAuthState>(payload) }
                .getOrElse {
                    log.w { "Failed to parse Trakt auth payload: ${it.message}" }
                    TraktAuthState()
                }
        }
        publish(statusMessage = null, errorMessage = null)
    }

    private fun clearPendingAuthorization(owner: FlowOwner) {
        writeFor(owner, "clearPending") {
            authState = authState.copy(
                pendingAuthorizationState = null,
                pendingAuthorizationStartedAtMillis = null,
            )
        }
    }

    /**
     * Spec 2.6.2 (O1a r5): who started a flow, taken right after [admit]: the slot and the store's
     * generation, which every load and every clear bumps. Every write, every send after a suspension
     * and every side effect of the flow carries it, and none re-reads the slot or the generation.
     */
    private data class FlowOwner(val slot: Int, val generation: Long, val account: AccountKey = AccountKey.None)

    /** O1a r6 (finding 4): admission and capture in one commit section; null when refused. */
    private fun admitOwner(profileId: Int): FlowOwner? = IdentityLocks.withCommit {
        if (admit(profileId)) FlowOwner(profileId, profileGeneration, liveAccount()) else null
    }

    /** The barrier's account (read under the commit lock); base mode never compares it. */
    private fun liveAccount(): AccountKey = if (IdentityGate.barrierMode) IdentityRuntime.snapshot().latestAccount else AccountKey.None

    /** O1a r6 (finding 2): the remote call would carry [account]'s session (the live auth state's). */
    private fun sessionIs(account: AccountKey): Boolean = !IdentityGate.barrierMode || AccountKey.of(AuthRepository.state.value) == account

    /**
     * O1a r6 (R3): [writeFor] for a write that establishes a new sign-in state (a token install, an
     * invalidation): the generation is bumped in the same section, so anything captured before it,
     * a later reconnect included, is another owner. Returns the new owner, null when dropped.
     * Bumping here instead of comparing tokens: a reconnect by the same account then differs by
     * generation alone, and no check ever compares or holds a token.
     */
    private fun establish(owner: FlowOwner, site: String, refreshToken: String? = null, change: () -> Unit): FlowOwner? {
        var next: FlowOwner? = null
        val wrote = writeFor(owner, site, refreshToken) {
            change()
            profileGeneration += 1L
            next = FlowOwner(owner.slot, profileGeneration, owner.account)
        }
        return if (wrote) next else null
    }

    /**
     * Spec 2.6.2 (O1a r5): false (logged) when the store no longer holds [owner]'s sign-in: another
     * slot, or the same slot after a wipe or a reload (a new generation). Called under the commit lock.
     *
     * The one exception: a token refresh passes the refresh token it spent and is identified by that
     * token instead of the generation. Trakt rotates refresh tokens, so a same-slot reload while the
     * call is out (a switch away and back) must keep the rotated token, or the slot is left with a
     * consumed token and signed out at its next refresh; no other sign-in can hold that token.
     */
    private fun holds(owner: FlowOwner, site: String, refreshToken: String? = null): Boolean {
        if (!IdentityGate.barrierMode) return true
        val verdict = FlowOwnerDecision.decide(
            FlowOwnerKey(owner.slot, owner.generation, owner.account),
            FlowOwnerKey(currentProfileId, profileGeneration, liveAccount()),
            spentTokenHeld = refreshToken?.let { authState.refreshToken == it },
        )
        if (verdict is FlowOwnerVerdict.Drop) {
            log.i { "[WatchState] credential write dropped provider=trakt slot=${owner.slot} held=$currentProfileId site=$site why=${verdict.why}" }
        }
        return verdict == FlowOwnerVerdict.Act
    }

    /** [holds] under the commit lock: the check before a send or side effect that follows a suspension. */
    private fun owns(owner: FlowOwner, site: String): Boolean = IdentityLocks.withCommit { holds(owner, site) }

    /**
     * Spec 2.6.2 (O1a r5): the one way the sign-in (memory and storage) is written for a slot captured
     * when its flow started. The check and the write share the guarded loads' commit section, so a
     * completion that lands after a switch changes nothing.
     */
    private fun writeFor(owner: FlowOwner, site: String, refreshToken: String? = null, change: () -> Unit): Boolean {
        if (!IdentityGate.barrierMode) {
            change()
            persist(owner.slot)
            return true
        }
        return IdentityLocks.withCommit {
            holds(owner, site, refreshToken).also { if (it) { change(); persist(owner.slot) } }
        }
    }

    private fun publish(
        isLoading: Boolean = _uiState.value.isLoading,
        statusMessage: String? = _uiState.value.statusMessage,
        errorMessage: String? = _uiState.value.errorMessage,
    ) {
        val tokenExpiresAtMillis = authState.createdAt
            ?.let { createdAtSeconds ->
                authState.expiresIn?.let { expiresInSeconds ->
                    (createdAtSeconds + expiresInSeconds) * 1_000L
                }
            }

        val mode = when {
            authState.isAuthenticated -> TraktConnectionMode.CONNECTED
            !authState.pendingAuthorizationState.isNullOrBlank() -> TraktConnectionMode.AWAITING_APPROVAL
            !deviceUserCode.isNullOrBlank() -> TraktConnectionMode.AWAITING_APPROVAL
            else -> TraktConnectionMode.DISCONNECTED
        }

        _isAuthenticated.value = authState.isAuthenticated
        _uiState.value = TraktAuthUiState(
            mode = mode,
            credentialsConfigured = hasRequiredCredentials(),
            isLoading = isLoading,
            username = authState.username,
            tokenExpiresAtMillis = tokenExpiresAtMillis,
            pendingAuthorizationStartedAtMillis = authState.pendingAuthorizationStartedAtMillis,
            statusMessage = statusMessage,
            errorMessage = errorMessage,
            deviceUserCode = deviceUserCode,
            deviceVerificationUrl = deviceVerificationUrl,
            deviceExpiresAtMillis = deviceExpiresAtMillis,
        )
    }

    private fun persist(profileId: Int = currentProfileId) {
        // Spec 2.6.2 (O1a r5): a write that lands after the store moved to another slot is dropped.
        if (IdentityGate.barrierMode && currentProfileId != profileId) return
        TraktAuthStorage.savePayload(profileId, json.encodeToString(authState))
    }

    private fun buildAuthorizationUrl(state: String): String {
        val responseType = "code"
        val encodedClientId = TraktConfig.CLIENT_ID.encodeURLParameter()
        val encodedRedirectUri = TraktConfig.REDIRECT_URI.encodeURLParameter()
        val encodedState = state.encodeURLParameter()
        return "$AUTHORIZE_URL?response_type=$responseType&client_id=$encodedClientId&redirect_uri=$encodedRedirectUri&state=$encodedState"
    }

    private fun generateOauthState(): String {
        val nowPart = TraktPlatformClock.nowEpochMs().toString(16)
        val randomPart = Random.nextLong().toULong().toString(16)
        return "$nowPart$randomPart"
    }

    private fun isTokenExpiredOrExpiring(state: TraktAuthState): Boolean {
        val createdAt = state.createdAt ?: return true
        val expiresIn = state.expiresIn ?: return true
        val expiresAtSeconds = createdAt + expiresIn
        val nowSeconds = TraktPlatformClock.nowEpochMs() / 1_000L
        return nowSeconds >= (expiresAtSeconds - 60)
    }

}

// Fork: public (upstream: internal) — composeApp tests consume cross-module.
enum class TraktTokenRefreshResponseAction {
    ACCEPT,
    INVALIDATE,
    TRANSIENT_FAILURE,
}

// Fork: public (upstream: internal) — composeApp tests consume cross-module.
fun traktTokenRefreshResponseAction(status: Int): TraktTokenRefreshResponseAction = when {
    status == 400 -> TraktTokenRefreshResponseAction.INVALIDATE
    status in 200..299 -> TraktTokenRefreshResponseAction.ACCEPT
    else -> TraktTokenRefreshResponseAction.TRANSIENT_FAILURE
}

@Serializable
private data class TraktAuthorizationCodeRequest(
    @SerialName("code") val code: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String,
    @SerialName("redirect_uri") val redirectUri: String,
    @SerialName("grant_type") val grantType: String = "authorization_code",
)

@Serializable
private data class TraktRefreshTokenRequest(
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String,
    @SerialName("redirect_uri") val redirectUri: String,
    @SerialName("grant_type") val grantType: String = "refresh_token",
)

@Serializable
private data class TraktRevokeRequest(
    @SerialName("token") val token: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String,
)

@Serializable
private data class TraktDeviceCodeRequest(
    @SerialName("client_id") val clientId: String,
)

@Serializable
private data class TraktDeviceCodeResponse(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_url") val verificationUrl: String,
    @SerialName("expires_in") val expiresIn: Int,
    @SerialName("interval") val interval: Int,
)

@Serializable
private data class TraktDeviceTokenRequest(
    @SerialName("code") val code: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String,
)

@Serializable
private data class TraktTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("token_type") val tokenType: String,
    @SerialName("expires_in") val expiresIn: Int,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
private data class TraktUserSettingsResponse(
    val user: TraktUserDto? = null,
)

@Serializable
private data class TraktUserDto(
    val username: String? = null,
    val ids: TraktUserIdsDto? = null,
)

@Serializable
private data class TraktUserIdsDto(
    val slug: String? = null,
)

/** Spec 2.6.2 (O1a r5): "the guard said not now", never a failed refresh or a sign-out. Not a cancellation. */
internal class TraktHeadersRefused : IllegalStateException("Trakt headers refused by the identity gate")
