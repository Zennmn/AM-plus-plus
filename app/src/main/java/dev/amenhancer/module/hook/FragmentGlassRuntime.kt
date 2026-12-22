package dev.amenhancer.module.hook

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.annotation.RequiresApi
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.model.FeatureHealth
import dev.amenhancer.module.model.FeatureState
import dev.amenhancer.module.model.ModuleSettings
import java.util.IdentityHashMap

internal class PhoneGlassStartupTimeout(message: String) : IllegalStateException(message)

internal fun retryPhoneGlass(error: Throwable, attached: Boolean, standalonePlayer: Boolean, retried: Boolean) =
    error is PhoneGlassStartupTimeout && attached && standalonePlayer && !retried

@RequiresApi(33)
internal object FragmentGlassRuntime {
    private val translationSurfaces = HashSet<TabletTranslationGlassSession>()

    fun updateGlassMaterial(settings: ModuleSettings) {
        FragmentContentRuntime.updateGlassMaterial(settings)
        translationSurfaces.toList().forEach { it.updateMaterial(settings) }
    }

    fun tabletTranslation(player: ViewGroup, config: TargetConfigClient): TabletTranslationGlass? {
        if (Build.VERSION.SDK_INT < 33 || !config.settings().phoneLiquidGlassEnabled) return null
        return TabletTranslationGlassSession(player, config, translationSurfaces::remove).also { translationSurfaces += it }
    }

}

/** One registration per process, with independent lifetimes for each Fragment view. */
internal object FragmentContentRuntime {
    private val sessions = IdentityHashMap<Any, FragmentGlassSessionLifecycle>()
    private val firstDraws = IdentityHashMap<Any, FragmentGlassFirstDraw>()
    private val players = IdentityHashMap<Any, StandalonePlayerSession>()

    private fun releaseGlass(identity: Any) {
        players[identity]?.dropGlass()
        firstDraws.remove(identity)?.close()
        sessions.remove(identity)?.close()
    }

    fun updateGlassMaterial(settings: ModuleSettings) {
        players.values.forEach { it.updateMaterial(settings) }
        sessions.keys.toList().forEach { identity ->
            try {
                sessions[identity]?.updateGlassMaterial(settings)
            } catch (error: Throwable) {
                releaseGlass(identity)
                ModernXposedRuntime.log("Fragment glass material update failed", error)
            }
        }
    }
    private var installation: HostSubscription? = null
    private var playerOnly: HostSubscription? = null
    private var failedInstall = false

    fun refreshPlayers() {
        players.values.toList().forEach { it.refreshSettings() }
    }

    fun disablePlayer() {
        players.values.toList().forEach { it.disable() }
        FragmentChromeFactory.disablePlayer()
        playerOnly?.close()
        playerOnly = null
    }

    fun discover(view: View, config: TargetConfigClient) {
        if (installation != null || failedInstall) return
        val settings = config.settings()
        val glass = Build.VERSION.SDK_INT >= 33 && settings.phoneLiquidGlassEnabled
        if (!glass && !settings.standalonePlayerEnabled) return
        val activity = activity(view.context) ?: return
        val build = targetBuild(activity)
        val player = settings.standalonePlayerEnabled && FragmentChromeFactory.supportsPlayer(build)
        if (!player && (!glass || !FragmentChromeFactory.supports(build))) return
        val application = activity.application
        fun report(state: FeatureState, error: Throwable? = null) {
            if (error != null) ModernXposedRuntime.log("Standalone player restored native UI", error)
            val key = if (state == FeatureState.ACTIVE) ModuleText.STANDALONE_ACTIVE else ModuleText.STANDALONE_FAILED
            config.reportHealth(FeatureHealth(ModuleConstants.FEATURE_STANDALONE_PLAYER, state,
                key.text(locale = application.resources.configuration.locales[0]), build.displayName))
        }
        try {
            installation = FragmentChromeFactory.install(activity.classLoader, build, object : FragmentPlayerSurfaceObserver {
                override fun onPreparing(root: ViewGroup) {
                    if (glass && config.settings().phoneLiquidGlassEnabled) firstDraws.getOrPut(root) {
                        FragmentGlassFirstDraw(root) { config.settings().phoneLiquidGlassEnabled }
                    }
                }
                override fun onCreated(surface: FragmentPlayerSurfacePort) {
                    val identity = surface.viewSessionIdentity
                    players.remove(identity)?.close()
                    sessions.remove(identity)?.close()
                    if (player && config.settings().standalonePlayerEnabled) {
                        try {
                            val session = StandalonePlayerSession(surface, config, { sessions[identity] },
                                { report(FeatureState.ACTIVE) }) { error ->
                                players.remove(identity)?.close()
                                report(if (error == null) FeatureState.DISABLED else FeatureState.FAILED, error)
                                if (glass && surface.snapshot().contentRoot.isAttachedToWindow) mountGlass(surface)
                            }
                            players[identity] = session
                            session.start()
                        } catch (error: Throwable) {
                            players.remove(identity)?.close()
                            report(FeatureState.FAILED, error)
                        }
                    }
                    if (glass) mountGlass(surface)
                }
                @RequiresApi(33)
                private fun mountGlass(surface: FragmentPlayerSurfacePort, retried: Boolean = false) {
                    val identity = surface.viewSessionIdentity
                    sessions.remove(identity)?.let { it.close(); surface.resetPhoneChrome() }
                    if (!config.settings().phoneLiquidGlassEnabled) return
                    try {
                        val pendingDraw = firstDraws[identity]
                        val ready = {
                            if (firstDraws[identity] === pendingDraw) firstDraws.remove(identity)?.close()
                            config.reportHealth(FeatureHealth(ModuleConstants.FEATURE_PHONE_LIQUID_GLASS,
                                FeatureState.ACTIVE, "Fragment 玻璃已渲染：原生布局、导航透镜及完整迷你播放器", build.displayName))
                        }
                        val standalonePlayer = players.containsKey(identity)
                        val failure: (Throwable) -> Unit = { error ->
                            val attached = identity is View && identity.isAttachedToWindow
                            if (retryPhoneGlass(error, attached, standalonePlayer, retried)) {
                                ModernXposedRuntime.log("Retrying Fragment glass startup", error)
                                players[identity]?.dropGlass()
                                mountGlass(surface, retried = true)
                            } else glassFailed(identity, error)
                        }
                        sessions[identity] = if (surface.tabletChrome != null)
                            FragmentTabletGlassSession(surface, config, ready, failure)
                        else FragmentPhoneGlassSession(surface, config, standalonePlayer, ready, failure)
                    } catch (error: Throwable) { glassFailed(identity, error) }
                }
                override fun onDestroyed(identity: Any) {
                    players.remove(identity)?.close()
                    releaseGlass(identity)
                }
                override fun onMiniTouch(identity: Any, event: MotionEvent): Boolean? =
                    sessions[identity]?.observeMiniTouch(event)
                override fun onContentTouch(identity: Any, event: MotionEvent): Boolean? =
                    players[identity]?.observeContentTouch(event) ?: sessions[identity]?.observeContentTouch(event)
                override fun onFailure(identity: Any?, error: Throwable) {
                    if (identity == null) {
                        players.values.toList().forEach { it.close() }
                        players.clear()
                    } else players.remove(identity)?.close()
                    if (player) report(FeatureState.FAILED, error)
                    if (glass) glassFailed(identity, error)
                }
                private fun glassFailed(identity: Any?, error: Throwable) {
                    if (identity != null) {
                        releaseGlass(identity)
                    } else {
                        firstDraws.values.forEach { it.close() }; firstDraws.clear()
                        sessions.values.forEach { it.close() }; sessions.clear()
                    }
                    ModernXposedRuntime.log("Fragment glass restored native chrome", error)
                    config.reportHealth(FeatureHealth(ModuleConstants.FEATURE_PHONE_LIQUID_GLASS,
                        FeatureState.FAILED, "Fragment 玻璃失败，已恢复原生界面：${error.javaClass.simpleName}", build.displayName))
                }
            }, glass = glass)
            val lifecycle = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) {
                    players.values.filter { it.activity === activity }.forEach { it.visible(true) }
                }
                override fun onActivityResumed(activity: Activity) {
                    players.values.filter { it.activity === activity }.forEach { it.foreground(true) }
                    sessions.values.filter { it.activity === activity }.forEach { it.foreground(true) }
                }
                override fun onActivityPaused(activity: Activity) {
                    players.values.filter { it.activity === activity }.forEach { it.foreground(false) }
                    sessions.values.filter { it.activity === activity }.forEach { it.foreground(false) }
                }
                override fun onActivityStopped(activity: Activity) {
                    players.values.filter { it.activity === activity }.forEach { it.visible(false) }
                }
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) {
                    players.entries.filter { it.value.activity === activity }.map { it.key }
                        .forEach { players.remove(it)?.close() }
                    firstDraws.keys.toList().filter { identity ->
                        (identity as? View)?.let { this@FragmentContentRuntime.activity(it.context) } === activity
                    }.forEach { firstDraws.remove(it)?.close() }
                    sessions.entries.filter { (_, session) -> session.activity === activity }
                        .map { it.key }.forEach { sessions.remove(it)?.close() }
                }
            }
            application.registerActivityLifecycleCallbacks(lifecycle)
            if (!glass) playerOnly = HostSubscription {
                application.unregisterActivityLifecycleCallbacks(lifecycle)
                installation?.close()
                installation = null
            }
        } catch (error: Throwable) {
            installation?.close()
            installation = null
            failedInstall = true
            if (player) report(FeatureState.FAILED, error)
            if (!glass) return
            ModernXposedRuntime.log("Fragment glass installation failed", error)
            config.reportHealth(FeatureHealth(ModuleConstants.FEATURE_PHONE_LIQUID_GLASS, FeatureState.FAILED,
                "Fragment 玻璃安装失败：${error.javaClass.simpleName}: ${error.message}", build.displayName))
        }
    }

    private fun activity(context: Context): Activity? {
        var current = context
        val seen = java.util.Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
        while (seen.add(current)) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }
}
