package com.nuvio.app.testing

import com.nuvio.app.core.storage.ProfileScopedKey
import platform.Foundation.NSUserDefaults

/**
 * O1a r6: removes the sign-in keys outright (an empty string written last may never reach the
 * simulator's plist) and forces the write-back, so the next run starts from no key at all.
 */
actual fun forgetPersistedSignInKeys(slots: List<Int>) {
    val defaults = NSUserDefaults.standardUserDefaults
    for (slot in slots) {
        defaults.removeObjectForKey(ProfileScopedKey.of("trakt_auth_payload", slot))
        defaults.removeObjectForKey(ProfileScopedKey.of("trakt_settings_payload", slot))
        defaults.removeObjectForKey(ProfileScopedKey.of("simkl_auth_payload", slot))
    }
    defaults.synchronize()
}
