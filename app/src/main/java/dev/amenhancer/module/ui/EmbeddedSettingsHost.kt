package dev.amenhancer.module.ui

import dev.amenhancer.module.i18n.ModuleText

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.compose.runtime.mutableStateListOf
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

internal class EmbeddedSettingsHost private constructor(
    internal val application: Application,
    internal val controller: EmbeddedSettingsController,
    internal val safRouter: EmbeddedSafResultRouter,
    internal val selectionHandler: EmbeddedSafSelectionHandler,
    internal val activityMatcher: dev.amenhancer.module.hook.SettingsActivityMatcher,
    nativeBridgeFactory: ((Activity)->Unit)->dev.amenhancer.module.hook.SettingsViewBridge,
) : Application.ActivityLifecycleCallbacks, dev.amenhancer.module.hook.SettingsEntryObserver {
    internal val nativeBridge = nativeBridgeFactory(::showSettingsDialog)
    internal var activityReference: WeakReference<Activity>? = null
    internal var dialogReference: WeakReference<Dialog>? = null
    internal var pageRefresh: (() -> Unit)? = null
    internal var plugins: dev.amenhancer.plugin.runtime.PluginManager? = null
    internal val auxiliaryDialogs = mutableStateListOf<EmbeddedMiuixDialogEntry>()
    internal var auxiliaryDialogSequence = 0L
    internal val customLyricsListState = CustomLyricsListState()
    internal var customLyricsSearchQuery = ""
    internal var pendingTtmlImport: ((String?) -> Unit)? = null
    internal var pendingSafDialog: WeakReference<Dialog>? = null
    internal val mainHandler = Handler(Looper.getMainLooper())
    internal val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ampp-embedded-settings").apply { isDaemon = true }
    }

    @Volatile
    internal var registered = true

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) {
        if (!registered || !activityMatcher.isMainContentActivity(activity)) return
        if (activityReference?.get() !== activity) dismissDialog()
        activityReference = WeakReference(activity)
    }

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        if (activityReference?.get() !== activity) return
        dismissDialog()
        activityReference = null
    }

    /**
     * Call from the embedding Activity result seam. Returning false means the
     * result belongs to the host and must continue through its normal path.
     */
    override fun onActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ): Boolean {
        if (activityReference?.get() !== activity) return false
        val route = safRouter.route(requestCode, resultCode, data?.dataString)
        if (route == EmbeddedSafRoute.Ignored) return false
        val owner = pendingSafDialog?.get()
        pendingSafDialog = null
        val activeOwner = activeSettingsDialog(activity)
        if (owner == null || owner !== activeOwner) return true
        return when (route) {
            EmbeddedSafRoute.Ignored -> false
            is EmbeddedSafRoute.Canceled -> {
                if (route.operation == EmbeddedSafOperation.EditorTtml) pendingTtmlImport = null
                currentActivity()?.let { activity ->
                    Toast.makeText(activity, localizedText(ModuleText.NO_FILE_SELECTED), Toast.LENGTH_SHORT).show()
                }
                true
            }
            is EmbeddedSafRoute.Selected -> {
                selectionHandler.onSelected(route.operation, Uri.parse(route.uri))
                handleSafSelection(route.operation, Uri.parse(route.uri))
                true
            }
        }
    }

    override fun onSettingsFragmentResumed(fragment: Any, activity: Activity) =
        bindNativeSettings(fragment, activity)

    override fun onSettingsFragmentViewCreated(fragment: Any, activity: Activity, view: View?) =
        bindNativeSettings(fragment, activity)

    private fun bindNativeSettings(fragment: Any, activity: Activity) {
        if (!registered || activity.packageName != application.packageName) return
        activityReference = WeakReference(activity)
        runCatching { nativeBridge.injectNativeSettingsPreference(fragment, activity) }
    }

    fun uninstall() {
        if (!registered) return
        registered = false
        application.unregisterActivityLifecycleCallbacks(this)
        dismissDialog()
        activityReference = null
        worker.shutdownNow()
    }

    internal fun dismissDialog() {
        val dialog = dialogReference?.get()
        dialogReference = null
        pageRefresh = null
        dismissAuxiliarySettingsDialogs()
        dialog?.dismiss()
    }

    internal fun dismissAuxiliarySettingsDialogs() {
        pendingTtmlImport = null
        pendingSafDialog = null
        auxiliaryDialogs.toList().asReversed().forEach { entry ->
            requestEmbeddedMiuixDialogDismiss(entry)
            releaseEmbeddedMiuixDialog(entry)
        }
    }

    internal fun activeSettingsDialog(activity: Activity): Dialog? {
        if (!registered || activity.isFinishing || activity.isDestroyed) return null
        if (activityReference?.get() !== activity) return null
        return dialogReference?.get()?.takeIf {
            it.isShowing && it.ownerActivity === activity
        }
    }

    internal fun requestEmbeddedMiuixDialogDismiss(entry: EmbeddedMiuixDialogEntry) {
        if (entry.released || entry.closeRequested) return
        entry.closeRequested = true
        entry.visible.value = false
        if (!entry.contentShown) releaseEmbeddedMiuixDialog(entry)
    }

    internal fun markEmbeddedMiuixDialogContentShown(entry: EmbeddedMiuixDialogEntry) {
        if (!entry.released) entry.contentShown = true
    }

    internal fun releaseEmbeddedMiuixDialog(entry: EmbeddedMiuixDialogEntry) {
        if (entry.released) return
        entry.released = true
        entry.closeRequested = true
        entry.visible.value = false
        auxiliaryDialogs.removeAll { it === entry }
        entry.onDismiss?.invoke()
    }

    internal fun currentActivity(): Activity? = activityReference?.get()

    companion object {
        fun install(
            application: Application,
            controller: EmbeddedSettingsController,
            safRouter: EmbeddedSafResultRouter = EmbeddedSafResultRouter(),
            selectionHandler: EmbeddedSafSelectionHandler = EmbeddedSafSelectionHandler { _, _ -> },
            activityMatcher: dev.amenhancer.module.hook.SettingsActivityMatcher,
            nativeBridgeFactory: ((Activity)->Unit)->dev.amenhancer.module.hook.SettingsViewBridge,
        ): EmbeddedSettingsHost = EmbeddedSettingsHost(
            application = application,
            controller = controller,
            safRouter = safRouter,
            selectionHandler = selectionHandler,
            activityMatcher = activityMatcher,
            nativeBridgeFactory = nativeBridgeFactory,
        ).also(application::registerActivityLifecycleCallbacks)
    }
}
