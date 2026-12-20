package com.nuvio.app.features.mdblist

import com.nuvio.app.features.watchstate.rules.VersionedRows

enum class MdbListSyncError { UNAVAILABLE, INVALID_RESPONSE, RATE_LIMIT, AUTHORIZATION_REVOKED }

internal data class MdbListProgressState(
    val scope: MdbListAuthScope? = null,
    val projection: MdbListProgressProjection = MdbListProgressProjection.Empty,
    /** O3a-mdb-min: the published snapshot's own [MdbListSyncSnapshot.isInitialized], read with the scope in one value. */
    val initialized: Boolean = false,
)

data class MdbListSyncState(
    val scope: MdbListAuthScope? = null,
    val snapshot: MdbListSyncSnapshot? = null,
    val isLoading: Boolean = false,
    val error: MdbListSyncError? = null,
    val retryAtEpochMs: Long? = null,
    val attemptedAtEpochMs: Long? = null,
    /** O1s K2: advanced by every write ([versionedRows]), never reset. */
    override val version: Long = 0L,
) : VersionedRows<MdbListSyncState> {
    val hasLoaded: Boolean
        get() = snapshot?.isInitialized == true

    override fun withVersion(version: Long) = copy(version = version)
}

fun Throwable.toMdbListSyncError(): MdbListSyncError = when {
    this is MdbListAuthException -> MdbListSyncError.AUTHORIZATION_REVOKED
    this is MdbListDecodingException -> MdbListSyncError.INVALID_RESPONSE
    this is MdbListApiException && status == 429 -> MdbListSyncError.RATE_LIMIT
    else -> MdbListSyncError.UNAVAILABLE
}
