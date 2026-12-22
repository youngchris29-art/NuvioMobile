// O2 B1a harness control (no expect line): the owner-bound read compiles.
package compilefail

import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktCredential
import com.nuvio.app.features.trakt.TraktEpisodeMappingService
import com.nuvio.app.features.watchstate.PlaybackOwner

suspend fun control(owner: PlaybackOwner) {
    val credential: TraktCredential? = TraktAuthRepository.credentialFor(owner)
    TraktEpisodeMappingService.resolveEpisodeMapping("tt-sample", "series", "tt-sample:1:2", 1, 2, credential = credential)
}
