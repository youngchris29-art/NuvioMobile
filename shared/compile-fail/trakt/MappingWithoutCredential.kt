// O2 B1a harness, form 3: an episode mapping with no credential passed (the parameter has no default).
// expect: credential
package compilefail

import com.nuvio.app.features.trakt.TraktEpisodeMappingService

suspend fun mapping() = TraktEpisodeMappingService.resolveEpisodeMapping("tt-sample", "series", "tt-sample:1:2", 1, 2)
