package dev.amenhancer.plugin.runtime

import dev.amenhancer.module.i18n.ModuleText

import dev.amenhancer.module.hook.HookRegistrationScope
import dev.amenhancer.plugin.api.PluginUnsupportedException

/** Tested lifecycle used by the Android manager. Dispatch of stop belongs to its caller. */
internal open class PluginLifecycle(private val dispatchStop: (() -> Unit) -> Unit) {
    val scope = HookRegistrationScope()
    @Volatile var state = PluginRunState.LOADING
        private set
    @Volatile var message = ModuleText.PLUGIN_LOADING_MESSAGE.text()
        private set
    var stopAction: () -> Unit = {}
    fun start(action: () -> Unit) {
        synchronized(this) {
            if (state != PluginRunState.LOADING || scope.isClosed) return
            scope.activate()
        }
        action()
        // onStart or a concurrent callback may already have terminated the session.
        synchronized(this) {
            if (state == PluginRunState.LOADING && !scope.isClosed) {
                message = ModuleText.PLUGIN_RUNNING_MESSAGE.text()
                state = PluginRunState.ACTIVE
            }
        }
    }
    fun fail(failure: Throwable) = close(
        if (failure is PluginUnsupportedException) PluginRunState.UNSUPPORTED else PluginRunState.FAILED,
        failure.message ?: failure.javaClass.simpleName)
    fun close(next: PluginRunState, reason: String) {
        synchronized(this) {
            if (state != PluginRunState.LOADING && state != PluginRunState.ACTIVE) return
            message = reason
            state = next
        }
        // Cleanup can re-enter conflict analysis. Never hold the lifecycle lock here.
        scope.close()
        dispatchStop(stopAction)
    }
}
