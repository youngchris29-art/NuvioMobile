package com.nuvio.app.features.watchstate

/** The owner's private reload dedup key as a test can see it: read (the JVM, reflectively) or not readable (Apple). */
internal sealed interface ReloadKeyRead {
    data class Read(val key: Any?) : ReloadKeyRead

    data object Unreadable : ReloadKeyRead
}

/**
 * `WatchStateOwner.heldRequest.asked` (BUG-304; it was `reloadRequestedFor`), which has no production seam. The JVM reads it reflectively; Kotlin/Native
 * has no reflection over private fields, so the Apple targets answer [ReloadKeyRead.Unreadable] and a test skips
 * that one assertion there (Codex round 5 finding 3: the scenarios themselves run on both).
 */
internal expect fun readReloadKey(): ReloadKeyRead
