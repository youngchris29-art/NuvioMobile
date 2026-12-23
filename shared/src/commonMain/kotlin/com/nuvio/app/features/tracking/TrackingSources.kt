package com.nuvio.app.features.tracking

import com.nuvio.app.features.library.LibrarySourceMode
import kotlinx.serialization.Serializable

/**
 * Which backend owns "continue watching" / watched history for the active profile.
 *
 * Entry names and order match upstream (`TRAKT, SIMKL, NUVIO_SYNC, MDBLIST`) so persisted preferences
 * round-trip identically — [fromStorage] and the `@Serializable` encoding are both name-based.
 */
@Serializable
enum class WatchProgressSource {
    TRAKT,
    SIMKL,
    NUVIO_SYNC,
    MDBLIST;

    val providerId: TrackingProviderId?
        get() = when (this) {
            TRAKT -> TrackingProviderId.TRAKT
            SIMKL -> TrackingProviderId.SIMKL
            MDBLIST -> TrackingProviderId.MDBLIST
            NUVIO_SYNC -> null
        }

    companion object {
        fun fromStorage(value: String?): WatchProgressSource =
            entries.firstOrNull { it.name == value } ?: DEFAULT_WATCH_PROGRESS_SOURCE
    }
}

val DEFAULT_WATCH_PROGRESS_SOURCE: WatchProgressSource = WatchProgressSource.TRAKT
val DEFAULT_LIBRARY_SOURCE_MODE: LibrarySourceMode = LibrarySourceMode.TRAKT

fun librarySourceModeFromStorage(value: String?): LibrarySourceMode =
    LibrarySourceMode.entries.firstOrNull { it.name == value } ?: DEFAULT_LIBRARY_SOURCE_MODE

val LibrarySourceMode.providerId: TrackingProviderId?
    get() = when (this) {
        LibrarySourceMode.LOCAL -> null
        LibrarySourceMode.TRAKT -> TrackingProviderId.TRAKT
        LibrarySourceMode.SIMKL -> TrackingProviderId.SIMKL
        LibrarySourceMode.MDBLIST -> TrackingProviderId.MDBLIST
    }

fun effectiveWatchProgressSource(
    requestedSource: WatchProgressSource,
    isProviderAuthenticated: (TrackingProviderId) -> Boolean,
): WatchProgressSource {
    val providerId = requestedSource.providerId ?: return WatchProgressSource.NUVIO_SYNC
    return requestedSource.takeIf { isProviderAuthenticated(providerId) }
        ?: WatchProgressSource.NUVIO_SYNC
}

fun effectiveLibrarySourceMode(
    requestedSource: LibrarySourceMode,
    isProviderAuthenticated: (TrackingProviderId) -> Boolean,
): LibrarySourceMode {
    val providerId = requestedSource.providerId ?: return LibrarySourceMode.LOCAL
    return requestedSource.takeIf { isProviderAuthenticated(providerId) }
        ?: LibrarySourceMode.LOCAL
}

/**
 * BUG-302: the source Settings › Sources shows as in use for a stored choice, given the trackers
 * connected right now ([TrackingProviderRegistry.connectedProviderIds]). The same fallback as
 * [effectiveLibrarySourceMode]: every tracker registers a library provider, so "connected" is the
 * whole test. Display only; the stored value is never rewritten.
 */
fun librarySourceModeInUse(
    stored: LibrarySourceMode,
    connected: Set<TrackingProviderId>,
): LibrarySourceMode = effectiveLibrarySourceMode(stored) { it in connected }

/** BUG-302: [librarySourceModeInUse] for Watch Progress Source ([effectiveWatchProgressSource]). */
fun watchProgressSourceInUse(
    stored: WatchProgressSource,
    connected: Set<TrackingProviderId>,
): WatchProgressSource = effectiveWatchProgressSource(stored) { it in connected }
