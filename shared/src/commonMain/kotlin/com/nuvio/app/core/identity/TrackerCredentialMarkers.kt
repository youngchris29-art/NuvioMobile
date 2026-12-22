package com.nuvio.app.core.identity

/*
 * O2 Stage B, B1a (docs/batch-open-reports-spec-o2.md 2.5.2, R9; narrowed in 2.6.2, I9): the two
 * opt-in markers that keep a tracker request from being built with the current profile's
 * credential by mistake. Both are errors, so a use without an opt-in does not compile. Fork-only.
 */

/**
 * On the constructor of an owner-bound credential value (`TraktCredential`). Only its issuer's file
 * (`TraktAuthRepository.kt`) opts in, so no other code can make one.
 */
@RequiresOptIn(
    message = "TrackerCredentialIssuer: only the issuer makes a tracker credential; ask TraktAuthRepository.credentialFor(owner).",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CONSTRUCTOR)
annotation class TrackerCredentialIssuer

/**
 * On the one current-profile accessor a provider keeps, for calls the person starts (Settings, a
 * detail page, a library screen) or the current profile's own sync, and on composeApp's base-mode
 * player entries (row IT), and on the class of `credentialForCurrent()`'s answer (r9b), so code that
 * names or receives it opts in too. Every opt-in is listed in `CurrentCredentialOptInTest`; a playback
 * or queue file may not opt in.
 */
@RequiresOptIn(
    message = "CurrentProfileCredentials: reads the current profile's tracker credential; a playback path takes its owner's instead.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
annotation class CurrentProfileCredentials
