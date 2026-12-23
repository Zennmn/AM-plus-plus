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
import dev.amenhancer.module.host.GlassFirstFrame
import dev.amenhancer.module.model.FeatureHealth
import dev.amenhancer.module.model.FeatureState
import dev.amenhancer.module.model.ModuleSettings
import java.util.IdentityHashMap
import java.util.WeakHashMap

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
    private val playerFirstDraws = IdentityHashMap<Any, FragmentGlassFirstDraw>()
    private val players = IdentityHashMap<Any, StandalonePlayerSession>()
    private val nativeFallbacks = WeakHashMap<Any, Unit>()
    private var expandedPlayer: ExpandedPlayerState? = null

    private fun expandedPlayerFor(taskId: Int) =
        players.values.firstNotNullOfOrNull { it.takeIf { it.taskId == taskId }?.expandedState() }
            ?: expandedPlayer?.takeIf { it.taskId == taskId }

    private fun closePlayer(identity: Any) {
        playerFirstDraws.remove(identity)?.close()
        val session = players.remove(identity) ?: return
        try {
            // A replacement can bind before the departing view finishes its exit.
            if (players.values.none { it.taskId == session.taskId }) {
                val saved = session.expandedState()
                if (saved != null || expandedPlayer?.taskId == session.taskId) expandedPlayer = saved
            }
        } finally { session.close() }
    }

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
    private var failedInstall = false

    fun refreshPlayers() {
        players.values.toList().forEach { it.refreshSettings() }
    }

    fun discover(view: View, config: TargetConfigClient) {
        if (installation != null || failedInstall) return
        val activity = activity(view.context) ?: return
        install(activity.application, activity.classLoader, targetBuild(activity), config)
    }

    fun install(application: Application, loader: ClassLoader, build: TargetBuild, config: TargetConfigClient) {
        if (installation != null || failedInstall) return
        var glass = Build.VERSION.SDK_INT >= 33 && config.settings().phoneLiquidGlassEnabled &&
            FragmentChromeFactory.supports(build)
        val player = FragmentChromeFactory.supportsPlayer(build) && FragmentChromeFactory.playerInstalled()
        if (!player && !glass) return
        fun report(state: FeatureState, error: Throwable? = null) {
            if (error != null) ModernXposedRuntime.log("Standalone player restored native UI", error)
            val key = if (state == FeatureState.ACTIVE) ModuleText.STANDALONE_ACTIVE else ModuleText.STANDALONE_FAILED
            config.reportHealth(FeatureHealth(ModuleConstants.FEATURE_STANDALONE_PLAYER, state,
                key.text(locale = application.resources.configuration.locales[0]), build.displayName))
        }
        fun reportGlassInstallFailure(error: Throwable) {
            ModernXposedRuntime.log("Fragment glass installation failed", error)
            config.reportHealth(FeatureHealth(ModuleConstants.FEATURE_PHONE_LIQUID_GLASS, FeatureState.FAILED,
                "Fragment 玻璃安装失败：${error.javaClass.simpleName}: ${error.message}", build.displayName))
        }
        val observer = object : FragmentPlayerSurfaceObserver {
            override fun onPreparing(root: ViewGroup) {
                if (player && root !in players && root !in nativeFallbacks && root !in playerFirstDraws &&
                    activity(root.context)?.let { expandedPlayerFor(it.taskId) } != null) {
                    playerFirstDraws[root] = FragmentGlassFirstDraw(root) { true }
                }
                if (glass && config.settings().phoneLiquidGlassEnabled) firstDraws.getOrPut(root) {
                    FragmentGlassFirstDraw(root) { config.settings().phoneLiquidGlassEnabled }
                }
            }
            override fun onCreated(surface: FragmentPlayerSurfacePort) {
                val identity = surface.viewSessionIdentity
                players.remove(identity)?.close()
                sessions.remove(identity)?.close()
                val playerDraw = playerFirstDraws.remove(identity)
                if (player && identity !in nativeFallbacks) {
                    var playback: StandalonePlaybackPort? = null
                    try {
                        val taskId = surface.activity.taskId
                        val restore = expandedPlayerFor(taskId)
                        if (expandedPlayer?.taskId == taskId) expandedPlayer = null
                        val frame = if (restore == null) {
                            playerDraw?.close()
                            null
                        } else (playerDraw?.takeFrame() ?: GlassFirstFrame()).takeIf { it.pending }
                        val port = surface.standalonePlayback().also { playback = it }
                        val session = StandalonePlayerSession(surface, port, config, { sessions[identity] },
                            restore.takeIf { frame != null }, frame, { report(FeatureState.ACTIVE) }) { error ->
                            nativeFallbacks[identity] = Unit
                            players.remove(identity)
                            if (Build.VERSION.SDK_INT >= 33 && glass && (identity as? View)?.isAttachedToWindow == true)
                                mountGlass(surface)
                            report(FeatureState.FAILED, error)
                        }
                        players[identity] = session
                        session.start()
                    } catch (error: Throwable) {
                        playerDraw?.close()
                        nativeFallbacks[identity] = Unit
                        val session = players.remove(identity)
                        runCatching {
                            if (session != null) session.close() else playback?.close()
                        }.onFailure(error::addSuppressed)
                        report(FeatureState.FAILED, error)
                    }
                } else playerDraw?.close()
                if (Build.VERSION.SDK_INT >= 33 && glass) mountGlass(surface)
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
                try { closePlayer(identity) } finally { releaseGlass(identity) }
            }
            override fun onMiniTouch(identity: Any, event: MotionEvent): Boolean? =
                sessions[identity]?.observeMiniTouch(event)
            override fun onContentTouch(identity: Any, event: MotionEvent): Boolean? =
                players[identity]?.observeContentTouch(event) ?: sessions[identity]?.observeContentTouch(event)
            override fun onFailure(identity: Any?, error: Throwable) {
                if (identity == null ||
                    expandedPlayer?.taskId == (identity as? View)?.let { activity(it.context)?.taskId }) {
                    expandedPlayer = null
                }
                val affected = if (identity == null) players.keys + playerFirstDraws.keys else listOf(identity)
                affected.forEach { key ->
                    playerFirstDraws.remove(key)?.close()
                    nativeFallbacks[key] = Unit
                    players.remove(key)?.restoreNativeAfterFailure(error)
                }
                if (glass) glassFailed(identity, error)
                if (player) report(FeatureState.FAILED, error)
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
        }
        try {
            installation = try {
                FragmentChromeFactory.install(loader, build, observer, glass)
            } catch (error: Throwable) {
                if (!glass || !player) throw error
                reportGlassInstallFailure(error)
                glass = false
                FragmentChromeFactory.install(loader, build, observer, glass = false)
            }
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
                        .forEach(::closePlayer)
                    fun belongsToActivity(identity: Any) =
                        (identity as? View)?.let { this@FragmentContentRuntime.activity(it.context) } === activity
                    playerFirstDraws.keys.filter(::belongsToActivity).forEach { playerFirstDraws.remove(it)?.close() }
                    firstDraws.keys.filter(::belongsToActivity).forEach { firstDraws.remove(it)?.close() }
                    sessions.entries.filter { (_, session) -> session.activity === activity }
                        .map { it.key }.forEach { sessions.remove(it)?.close() }
                }
            }
            application.registerActivityLifecycleCallbacks(lifecycle)
        } catch (error: Throwable) {
            installation?.close()
            installation = null
            failedInstall = true
            if (player) report(FeatureState.FAILED, error)
            if (glass) reportGlassInstallFailure(error)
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
