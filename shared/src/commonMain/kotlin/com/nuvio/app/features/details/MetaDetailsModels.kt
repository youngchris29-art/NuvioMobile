package com.nuvio.app.features.details

import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.streams.StreamItem

data class MetaDetails(
    val id: String,
    val type: String,
    val name: String,
    val imdbId: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val releaseInfo: String? = null,
    /** TV: ISO last air date from TMDB (or addon) for year-range display. */
    val lastAirDate: String? = null,
    val status: String? = null,
    val imdbRating: String? = null,
    val ageRating: String? = null,
    val runtime: String? = null,
    val externalRatings: List<MetaExternalRating> = emptyList(),
    val genres: List<String> = emptyList(),
    val director: List<String> = emptyList(),
    val writer: List<String> = emptyList(),
    val cast: List<MetaPerson> = emptyList(),
    val productionCompanies: List<MetaCompany> = emptyList(),
    val networks: List<MetaCompany> = emptyList(),
    val country: String? = null,
    val awards: String? = null,
    val language: String? = null,
    val website: String? = null,
    val hasScheduledVideos: Boolean = false,
    val defaultVideoId: String? = null,
    val moreLikeThis: List<MetaPreview> = emptyList(),
    val moreLikeThisSource: MoreLikeThisSource? = null,
    val collectionName: String? = null,
    val collectionItems: List<MetaPreview> = emptyList(),
    val trailers: List<MetaTrailer> = emptyList(),
    val links: List<MetaLink> = emptyList(),
    /// Upstream f5726012/22096a1e: addon-supplied season art (`app_extras.seasonPosters`), keyed by
    /// season NUMBER (specials = 0), not by array position. A fallback for seasons whose episodes
    /// carry no `MetaVideo.seasonPoster` (TMDB enrichment or per-video addon field) — not an override.
    val seasonPosters: Map<Int, String> = emptyMap(),
    val videos: List<MetaVideo> = emptyList(),
    /** C12: series creators (TMDB `created_by`), job "Creator". Empty for films and add-on-only data. */
    val creators: List<MetaCrewMember> = emptyList(),
    /**
     * C10: key crew for the Cast & Crew row, ordered creators, directors, writers, producers and
     * capped at [META_CREW_LIMIT] (see [buildMetaCrew]). From TMDB credits, else the add-on's
     * `director` / `writer` names (no ids).
     */
    val crew: List<MetaCrewMember> = emptyList(),
)

enum class MoreLikeThisSource {
    TMDB,
    TRAKT,
    SIMKL,
}

data class MetaExternalRating(
    val source: String,
    val value: Double,
    // Upstream 177f4b5c: Rotten Tomatoes certified-fresh / verified-hot (from MDBList keywords).
    val isCertified: Boolean = false,
)

data class MetaTrailer(
    val id: String,
    val key: String,
    val name: String,
    val site: String,
    val size: Int? = null,
    val type: String = "Trailer",
    val official: Boolean = false,
    val publishedAt: String? = null,
    val seasonNumber: Int? = null,
    val displayName: String? = null,
    /** BUG-63: ISO 639-1 tag of the video itself (TMDB `iso_639_1`), lowercase; null when the
     *  source (addon meta) doesn't say. Used only to *prefer* the Metadata Language at selection. */
    val language: String? = null,
    /** False when the source sent no `type` and [type] holds the localized "Trailer" default
     *  (`StringKey.generic_trailer`). The tvOS Trailers/Bonus split then classifies by name. */
    val typeProvided: Boolean = true,
    /** The add-on's `trailers[].description`, trimmed; null when blank or a repeat of the name.
     *  Not `description`, which collides with NSObject's on the Swift side. */
    val descriptionText: String? = null,
)

data class MetaPerson(
    val name: String,
    val role: String? = null,
    val photo: String? = null,
    val tmdbId: Int? = null,
    /**
     * Set only on the crew entries TMDB enrichment prepends to `cast` (creators for series,
     * directors for films, else writers; [role] then holds the localized job word). Null for
     * actors and for every other producer (add-on meta), so the detail row never has to infer
     * a pseudo-cast entry from its role text.
     */
    val creditCategory: MetaCrewCategory? = null,
)

data class MetaCompany(
    val name: String,
    val logo: String? = null,
    val tmdbId: Int? = null,
)

data class MetaLink(
    val name: String,
    val category: String,
    val url: String,
)

data class MetaVideo(
    val id: String,
    val title: String,
    val released: String? = null,
    val available: Boolean = true,
    val thumbnail: String? = null,
    val seasonPoster: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val overview: String? = null,
    val runtime: Int? = null,
    val rating: Double? = null,
    val streams: List<StreamItem> = emptyList(),
)

data class MetaDetailsUiState(
    val isLoading: Boolean = false,
    val meta: MetaDetails? = null,
    val errorMessage: String? = null,
    // Original "$type:$id" request key the emission belongs to (the catalog-preview id we were
    // asked to load, NOT the remapped/canonical meta id). Lets the UI match emissions to the
    // title it requested. Null for the initial/cleared empty state.
    val requestKey: String? = null,
)
