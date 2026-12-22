// O2 B1a harness, form 1: a credential made outside its issuer.
// expect: TrackerCredentialIssuer:
package compilefail

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.trakt.TraktCredential

fun forged(): TraktCredential = TraktCredential(1, 0L, AccountKey.None, emptyMap(), null)
