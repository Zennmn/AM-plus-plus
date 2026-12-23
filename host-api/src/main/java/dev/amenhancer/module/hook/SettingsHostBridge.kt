package dev.amenhancer.module.hook
import android.app.Activity
import android.content.Intent
import android.view.View

interface SettingsActivityMatcher {
    fun isMainContentActivity(activity: Activity): Boolean
}

interface SettingsViewBridge {
    /** Host eligibility for the collapse setting; unregistered host forms stay unavailable. */
    fun supportsGlassScrollCollapse(activity: Activity): Boolean = false
    fun supportsStartupPagePrewarm(activity: Activity): Boolean = false
    fun supportsLyricsEffects(activity: Activity): Boolean = false
    fun injectNativeSettingsPreference(fragment: Any, activity: Activity): Boolean
}
interface SettingsEntryObserver {
    fun onSettingsFragmentViewCreated(fragment: Any, activity: Activity, view: View?)
    fun onSettingsFragmentResumed(fragment: Any, activity: Activity)
    fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean
}
