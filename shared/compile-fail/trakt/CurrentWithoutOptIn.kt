// O2 B1a harness, form 2: the current profile's credential read without the opt-in.
// expect: CurrentProfileCredentials:
package compilefail

import com.nuvio.app.features.trakt.TraktAuthRepository

suspend fun current() = TraktAuthRepository.credentialForCurrent()
