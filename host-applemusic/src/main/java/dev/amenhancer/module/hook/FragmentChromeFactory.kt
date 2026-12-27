package dev.amenhancer.module.hook

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.Trace
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.host.FragmentViewSessions
import java.util.IdentityHashMap

internal fun playerOrientation(mainActivity: String, receiver: String?, requested: Int): Int =
    if (requested == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT && receiver == mainActivity)
        ActivityInfo.SCREEN_ORIENTATION_USER else requested

/** Standalone install seam for the parent composition factory. Legacy chrome is independent. */
object FragmentChromeFactory {
    private const val SHEET_SETTLING = 2
    private const val SHEET_EXPANDED = 3
    private const val PLAYER_EXPAND_TRACE = "playerSheet.expandTrace"
    private const val SKIP_PLAYER_VISUAL = "playerSheet.skipVisual"

    @Volatile internal var playback: StandalonePlayback? = null
    fun playerInstalled(): Boolean = playback != null

    fun supportsPlayer(build: TargetBuild): Boolean =
        AppleMusicHostProfiles.find(build.packageName, build.versionName, build.versionCode)?.supportsPlayer == true

    fun supports(build: TargetBuild): Boolean = AppleMusicHostProfiles.find(
        build.packageName, build.versionName, build.versionCode,
    )?.let { it.productionEnabled && it.capability("glass") && it.family == "fragment-content" && it.document.has("fragmentChrome") } == true

    fun registerResources(observer: (View) -> Unit) {
        // mini inflation happens during nested Fragment creation, before first onViewCreated.
        listOf("fragment_music_content", "mini_player").forEach { LayoutInflationRegistry.register(it, observer) }
    }

    fun install(loader: ClassLoader, build: TargetBuild, observer: FragmentPlayerSurfaceObserver, glass: Boolean = true): HostSubscription {
        val profile = checkNotNull(AppleMusicHostProfiles.find(build.packageName, build.versionName, build.versionCode))
        check(profile.family == "fragment-content") { "Fragment chrome cannot own ${profile.family}" }
        val names = profile.document.getJSONObject("fragmentChrome")
        val chrome = if (glass) FragmentChromeContract(loader, names) else null
        val contract = chrome ?: FragmentContentContract.resolve(loader, names)
        val scope = HookRegistrationScope()
        val standalone = profile.supportsPlayer && playback != null
        val statusBarInsets = if (standalone && Build.VERSION.SDK_INT >= 30) {
            PlayerStatusBarInsets()
        } else null
        val bindings = FragmentViewSessions<Any, ViewGroup, FragmentSurfaceBinding> { binding ->
            observer.onDestroyed(binding.viewSessionIdentity)
        }
        val watched = IdentityHashMap<ViewGroup, View.OnAttachStateChangeListener>()
        val pendingLayout = IdentityHashMap<ViewGroup, ViewTreeObserver.OnGlobalLayoutListener>()
        fun stopWaiting(root: ViewGroup) {
            pendingLayout.remove(root)?.let { root.viewTreeObserver.removeOnGlobalLayoutListener(it) }
        }
        val callbacks = IdentityHashMap<Any, IdentityHashMap<Any, Any>>()
        // Native slide events can precede the Fragment view's deferred glass mount.
        val playerProgress = java.util.WeakHashMap<Any, Float>()
        val activityOf = contract.activityOf
        fun destroy(owner: Any, discardView: Boolean = false) {
            val root = bindings.root(owner)
            val mounted = bindings.hasBinding(owner)
            if (discardView && mounted) {
                bindings.values.first { it.viewSessionIdentity === root }.discardPlayerView()
            }
            root?.let {
                stopWaiting(it)
                watched.remove(it)?.let(it::removeOnAttachStateChangeListener)
            }
            callbacks.remove(owner)?.clear()
            try { bindings.destroy(owner) } finally {
                // A prepared view may disappear before its queued binding is ever constructed.
                if (!mounted && root != null) observer.onDestroyed(root)
            }
        }
        fun fail(owner: Any?, error: Throwable, expectedRoot: ViewGroup? = null) {
            if (expectedRoot != null && (owner == null || !bindings.current(owner, expectedRoot))) return
            val identity = owner?.let(bindings::root)
            // The observer returns any claimed intent while this view still has its host binding.
            try { observer.onFailure(identity, error) } finally { if (owner != null) destroy(owner) }
        }
        fun bind(owner: Any, root: ViewGroup) {
            if (!scope.isActive || !root.isAttachedToWindow || !bindings.current(owner, root) || bindings.hasBinding(owner)) return
            // A Fragment can attach before the host finishes inflating its structural children.
            // The existing first-frame deadline still releases drawing if a child never arrives.
            fun anchor(key: String) = root.findViewById<View>(root.resources.getIdentifier(
                contract.resources.getString(key), "id", ModuleConstants.TARGET_PACKAGE))
            if (anchor("playerSheet") == null || anchor("backdropSource") == null ||
                anchor("topNavigation") == null && anchor("bottomNavigation") == null) {
                if (root !in pendingLayout) {
                    val listener = ViewTreeObserver.OnGlobalLayoutListener {
                        stopWaiting(root)
                        root.post { runCatching { bind(owner, root) }.onFailure { fail(owner, it, root) } }
                    }
                    pendingLayout[root] = listener
                    root.viewTreeObserver.addOnGlobalLayoutListener(listener)
                }
                return
            }
            stopWaiting(root)
            val binding = bindings.bind(owner, root) {
                FragmentSurfaceBinding(owner, activityOf.invoke(owner) as Activity, root, contract,
                    callbacks.getOrPut(owner) { IdentityHashMap() },
                    statusBarInsets = statusBarInsets,
                    rebind = {
                        runCatching {
                            bindings.detach(owner, root)
                            observer.onPreparing(root)
                            bind(owner, root)
                        }.onFailure { fail(owner, it, root) }
                    })
            } ?: return
            contract.playerOf.invoke(owner)?.let { player -> playerProgress[player]?.let(binding::slide) }
            observer.onCreated(binding)
        }
        fun prepare(owner: Any, root: ViewGroup) {
            if (bindings.current(owner, root)) return
            if (bindings.root(owner) != null) destroy(owner, discardView = true)
            bindings.prepare(owner, root)
            observer.onPreparing(root)
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (!bindings.current(owner, root)) return
                    runCatching { observer.onPreparing(root) }.onFailure {
                        ModernXposedRuntime.log("Fragment glass preparation failed", it)
                    }
                    root.post { runCatching { bind(owner, root) }.onFailure { fail(owner, it, root) } }
                }
                override fun onViewDetachedFromWindow(v: View) {
                    // Revoke the renderer and native leases together; retain root/actions for reattachment.
                    if (!bindings.current(owner, root)) return
                    runCatching {
                        stopWaiting(root)
                        val mounted = bindings.hasBinding(owner)
                        bindings.detach(owner, root)
                        if (!mounted) observer.onDestroyed(root)
                    }.onFailure { fail(owner, it, root) }
                }
            }
            watched[root] = listener
            root.addOnAttachStateChangeListener(listener)
            if (root.isAttachedToWindow) root.post { runCatching { bind(owner, root) }.onFailure { fail(owner, it, root) } }
        }
        fun hook(method: java.lang.reflect.Method, callback: ModernMethodHook) {
            check(ModernXposedRuntime.hookMethod(method, callback, scope)) { "Fragment chrome hook failed: $method" }
        }
        try {
            if (standalone) runCatching {
                // MainActivity.onCreate requests SENSOR_PORTRAIT on phones. Replace it before
                // Android schedules a rotation, leaving temporary locks and video activities alone.
                val mainActivity = names.getString("activityClass")
                hook(Activity::class.java.getDeclaredMethod("setRequestedOrientation", Integer.TYPE),
                    object : ModernMethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.args[0] = playerOrientation(mainActivity, param.thisObject?.javaClass?.name, param.args[0] as Int)
                        }
                    })
            }.onFailure { ModernXposedRuntime.log("Main activity rotation unavailable", it) }
            hook(contract.createView, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val owner = param.thisObject ?: return
                    val root = param.result as? ViewGroup ?: return
                    runCatching { prepare(owner, root) }.onFailure { fail(owner, it, root) }
                }
            })
            hook(contract.viewCreated,
                object : ModernMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        val owner = param.thisObject ?: return
                        if (!contract.content.isInstance(owner)) return
                        val root = param.args[0] as? ViewGroup ?: return
                        runCatching { prepare(owner, root) }.onFailure { fail(owner, it, root) }
                    }
                })
            hook(contract.destroyView, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.thisObject?.takeIf(contract.content::isInstance)?.let { destroy(it, discardView = true) }
                }
            })
            if (chrome != null) hook(chrome.renderTab, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val owner = param.thisObject ?: return
                    val model = param.args[0] ?: return
                    val action = param.args[2] ?: return
                    val actions = callbacks.getOrPut(owner) { IdentityHashMap() }
                    val kind = chrome.modelKind.get(model)
                    actions.keys.removeAll { it !== model && chrome.modelKind.get(it) == kind }
                    actions[model] = action
                }
            })
            hook(contract.slide, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    runCatching {
                        val sheet = param.args[0] as View
                        val progress = param.args[1] as Float
                        if (!progress.isFinite()) return
                        contract.slidePlayer.get(param.thisObject)?.let { playerProgress[it] = progress.coerceIn(0f, 1f) }
                        bindings.values.forEach { if (it.ownsSheet(sheet)) it.slide(progress) }
                    }.onFailure { observer.onFailure(null, it) }
                }
            })
            hook(contract.progress, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val running = playback ?: return
                    val callback = param.thisObject ?: return
                    val player = contract.slidePlayer.get(callback) ?: return
                    if (!running.ownsPlayerMotion(player) || contract.playerSlide.get(player) !== callback) return
                    param.extras[SKIP_PLAYER_VISUAL] = true
                    param.result = null
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null || param.extras[SKIP_PLAYER_VISUAL] == true) return
                    runCatching {
                        val player = contract.slidePlayer.get(param.thisObject)
                        val progress = param.args[0] as Float
                        if (!progress.isFinite()) return
                        if (player != null) playerProgress[player] = progress.coerceIn(0f, 1f)
                        bindings.values.forEach { if (it.isPlayer(player)) it.slide(progress) }
                    }.onFailure { observer.onFailure(null, it) }
                }
            })
            hook(ViewGroup::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java),
                object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        val event = param.args[0] as MotionEvent
                        // Root dispatch observes one event before native child controls consume it.
                        bindings.values.forEach { binding ->
                            if (binding.blocksNavigationTouch(view) || binding.blocksPlayerTouch(view)) {
                                // Skip only the hidden native subtree. Returning false
                                // leaves the parent free to route empty glass space to native input.
                                param.result = false
                                return
                            }
                            if (binding.tabletChrome == null && binding.isMiniTouchPanel(view)) {
                                // The current phone session observes presses and returns null,
                                // preserving native mini controls and player drag. Only an
                                // explicit true result claims the event at this dispatch entry.
                                val claimed = runCatching {
                                    observer.onMiniTouch(binding.viewSessionIdentity, event)
                                }.onFailure {
                                    ModernXposedRuntime.log("Fragment mini touch observer failed", it)
                                }.getOrNull()
                                if (claimed == true) param.result = true
                            }
                            // Observe each page event once at the content root, including gestures
                            // handled internally by Compose. Current sessions return null so page
                            // scrolling and native child controls retain their own dispatch.
                            // Only an explicit true result claims the event at this seam.
                            if (binding.isContentRoot(view)) {
                                val claimed = runCatching {
                                    observer.onContentTouch(binding.viewSessionIdentity, event)
                                }.onFailure {
                                    ModernXposedRuntime.log("Fragment content touch observer failed", it)
                                }.getOrNull()
                                if (claimed == true) param.result = true
                            }
                        }
                    }
                })
            hook(View::class.java.getDeclaredMethod("setAlpha", java.lang.Float.TYPE), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val original = param.args[0] as Float
                    bindings.values.firstNotNullOfOrNull { it.nativeAlphaWrite(view, original) }
                        ?.let { param.args[0] = it }
                }
            })
            if (chrome != null) hook(chrome.activityTouch, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val event = param.args[0] as MotionEvent
                    bindings.values.toList().forEach { binding ->
                        if (binding.tabletChrome != null && binding.activity === param.thisObject)
                            runCatching { observer.onMiniTouch(binding.viewSessionIdentity, event) }.onFailure {
                                ModernXposedRuntime.log("Fragment activity mini touch observer failed", it)
                            }
                    }
                }
            })
            if (chrome != null) hook(chrome.blurDraw, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (bindings.values.any { it.replacesBlur(view) }) param.result = null
                }
            })
            if (chrome != null) hook(View::class.java.getDeclaredMethod("setPadding", java.lang.Integer.TYPE, java.lang.Integer.TYPE,
                java.lang.Integer.TYPE, java.lang.Integer.TYPE), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    bindings.values.firstNotNullOfOrNull { it.phoneChrome?.padding(view) }?.let { param.args[3] = it }
                }
            })
            if (chrome != null) hook(chrome.tabletMiniMargins, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.args[0] as View
                    val bottom = Math.round(param.args[2] as Float)
                    bindings.values.firstNotNullOfOrNull { it.tabletChrome?.miniBottomMargin(view, bottom) }
                        ?.let { param.args[2] = it.toFloat() }
                }
            })
            if (chrome != null) hook(chrome.settleSheet, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val owner = param.thisObject ?: return
                    val sheet = param.args[0] as View
                    val target = param.args[1] as Int
                    if (playback?.ownsMotion(owner) == true) return
                    val tracing = target == SHEET_EXPANDED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && Trace.isEnabled()
                    val opening = target == SHEET_EXPANDED && (tracing || LyricsJankProbe.enabled) &&
                        bindings.values.any { it.ownsSheet(sheet) } && runCatching {
                            contract.behaviorState.getInt(owner).let { it != SHEET_EXPANDED && it != SHEET_SETTLING }
                        }.getOrDefault(false)
                    if (opening) runCatching { LyricsJankProbe.start(sheet, "player-open") }
                    runCatching {
                        bindings.values.forEach { it.phoneChrome?.prepareSheetSettle(owner, sheet, target) }
                    }.onFailure { ModernXposedRuntime.log("Fragment phone settle preparation failed", it) }
                    if (opening && tracing) {
                        param.extras[PLAYER_EXPAND_TRACE] = true
                        Trace.beginSection("AM++/player/native-expand")
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.extras[PLAYER_EXPAND_TRACE] == true) Trace.endSection()
                }
            })
            if (chrome != null) hook(chrome.writePeek, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val owner = param.thisObject ?: return
                    if (playback?.ownsMotion(owner) == true) return
                    bindings.values.firstNotNullOfOrNull {
                        it.phoneChrome?.peek(owner, param.args[0] as Int)
                            ?: it.tabletChrome?.peek(owner, param.args[0] as Int)
                    }?.let { param.args[0] = it }
                }
            })
            scope.onClose {
                bindings.owners.toList().forEach { destroy(it) }
                watched.clear(); callbacks.clear(); playerProgress.clear()
            }
            scope.activate()
            return HostSubscription { scope.close() }
        } catch (error: Throwable) { scope.close(); throw error }
    }
}
