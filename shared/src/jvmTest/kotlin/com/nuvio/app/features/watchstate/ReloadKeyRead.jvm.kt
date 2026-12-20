package com.nuvio.app.features.watchstate

internal actual fun readReloadKey(): ReloadKeyRead = ReloadKeyRead.Read(
    (WatchStateOwner::class.java.getDeclaredField("heldRequest").apply { isAccessible = true }.get(WatchStateOwner)
        as com.nuvio.app.features.watchstate.rules.HeldRequest).asked,
)
