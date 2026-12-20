package com.nuvio.app.features.watchstate

internal actual fun readReloadKey(): ReloadKeyRead = ReloadKeyRead.Read(
    WatchStateOwner::class.java.getDeclaredField("reloadRequestedFor").apply { isAccessible = true }.get(WatchStateOwner),
)
