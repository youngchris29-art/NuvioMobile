// O2 B1a harness, form 4: an old current-profile accessor called from outside its repository.
// expect: authorizedHeaders
package compilefail

import com.nuvio.app.features.trakt.TraktAuthRepository

suspend fun headers() = TraktAuthRepository.authorizedHeaders()
