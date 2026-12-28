package com.nuvio.app.features.plugins.runtime

import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO

// Upstream 2e244028 + 2d03b258 (composeApp/src/iosFull/.../PluginRuntime.ios.kt): scrapers run on
// a bounded background pool instead of the unbounded Default dispatcher, so a wide scraper fan-out
// cannot starve the rest of the app's Default work.
internal const val MAX_CONCURRENT_PLUGINS = 10
internal const val PLUGIN_TIMEOUT_MS = 60_000L

@OptIn(ExperimentalCoroutinesApi::class)
internal val pluginDispatcher: CoroutineDispatcher =
    Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_PLUGINS)

// quickjs-kt reports a 256 KB stack limit but only hands it to QuickJS from the property setter.
// Until the setter runs, QuickJS keeps its own 1 MB default, which is larger than a worker thread's
// stack, so deep recursion in a plugin can crash the process instead of raising a JavaScript error.
// Fork: upstream sets 256 KB. The tvOS library is an unoptimised build whose interpreter takes about
// 10 KB of stack per JS call, so 256 KB stops a plugin at 22 nested calls. Workers have 524 KB
// (measured in the simulator); 416 KB allows 38 and leaves room for native calls from the deepest one.
// Fork: quickjs-kt 1.0.5-tvos has no `evaluationTimeoutMillis`, so a synchronous JS busy loop is
// still bounded only by the outer withTimeout.
internal const val PLUGIN_MAX_STACK_BYTES = 416L * 1024L

internal fun QuickJs.configurePluginRuntime() {
    maxStackSize = PLUGIN_MAX_STACK_BYTES
}
