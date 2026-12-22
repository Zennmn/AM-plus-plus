package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import org.json.JSONObject

/** Main-thread ownership. The setter hook can also observe a call from another looper. */
internal class MusicVideoSurface(
    private val setOutput: (Any, Surface?) -> Unit,
    private val clearOutput: (Any, Surface, (() -> Unit)?) -> Unit,
    private val logFailure: (String, Throwable) -> Unit,
) {
    enum class Owner { NativeMini, StandaloneCard, FullScreen }

    @Volatile var owner = Owner.NativeMini
        private set
    @Volatile var controller: Any? = null
        private set
    private val writeback = ThreadLocal<Boolean>()
    private var texture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var fullScreenLaunch: (() -> Unit)? = null
    val launchPending get() = fullScreenLaunch != null

    fun blocksWrite(receiver: Any?) =
        owner == Owner.StandaloneCard && controller === receiver && writeback.get() != true

    fun writesOutput(receiver: Any) = controller === receiver && writeback.get() == true

    fun controllerChanged(next: Any?) {
        if (controller === next) return
        changeOutput("detach from previous controller") { detach() }
        controller = next
        if (owner == Owner.StandaloneCard) changeOutput("attach to new controller", ::attach)
    }

    fun textureChanged(next: SurfaceTexture, available: Boolean) {
        if (available == (texture === next)) return
        changeOutput("detach previous card texture") { detach() }
        texture = next.takeIf { available }
        if (owner == Owner.StandaloneCard) changeOutput("attach new card texture", ::attach)
    }

    fun showCard() {
        if (owner == Owner.StandaloneCard) return
        fullScreenLaunch = null
        owner = Owner.StandaloneCard
        changeOutput("attach card", ::attach)
    }

    fun showMini() {
        fullScreenLaunch = null
        try {
            changeOutput("detach card") { detach() }
        } finally {
            owner = Owner.NativeMini
        }
    }

    fun showFullScreen(launch: () -> Unit) {
        if (owner != Owner.StandaloneCard) return
        owner = Owner.FullScreen
        fullScreenLaunch = launch
        changeOutput("detach card for full screen") {
            detach {
                if (fullScreenLaunch !== launch) return@detach
                fullScreenLaunch = null
                try {
                    launch()
                } catch (error: Exception) {
                    logFailure("launch full screen", error)
                    showCard()
                }
            }
        }
    }

    private fun attach() {
        if (controller == null) return
        val current = texture?.takeUnless { it.isReleased } ?: return
        val next = Surface(current)
        surface = next
        write { setOutput(it, next) }
    }

    private fun detach(then: (() -> Unit)? = null) {
        val current = surface
        if (current == null) {
            then?.invoke()
            return
        }
        surface = null
        try {
            write { clearOutput(it, current, then) }
        } catch (error: Exception) {
            current.release()
            throw error
        }
    }

    private inline fun write(action: (Any) -> Unit) {
        val previous = writeback.get()
        writeback.set(true)
        try { action(checkNotNull(controller)) } finally {
            if (previous == null) writeback.remove() else writeback.set(previous)
        }
    }

    private inline fun changeOutput(operation: String, change: () -> Unit) {
        try {
            change()
        } catch (error: Exception) {
            owner = Owner.NativeMini
            fullScreenLaunch = null
            surface?.release()
            surface = null
            logFailure(operation, error)
        }
    }
}

/** Optional contract. All in-process MV writers share the local controller's setter. */
internal class StandaloneMusicVideo(loader: ClassLoader, profile: JSONObject) {
    private val members = FragmentProfileMembers(loader, profile, "standalonePlayer.musicVideo", inventory)
    private val setter = members.method("setVideoOutputSurface")
    private val controllerHandler = members.field("controllerHandler")
    private val main = Handler(Looper.getMainLooper())
    val miniVideoDisplay = members.method("getVideoDisplay")
    private val fullScreen = members.type(profile.getString("fullScreenActivity")).asSubclass(Activity::class.java)
    private val enterAnimation = profile.getInt("enterAnimation")
    private val exitAnimation = profile.getInt("exitAnimation")
    private val requestCode = profile.getInt("requestCode")
    @Volatile private var card: MusicVideoSurface? = null
    private val nativeOutputs = Collections.synchronizedMap(WeakHashMap<Any, WeakReference<Surface>>())

    fun install(scope: HookRegistrationScope) {
        check(ModernXposedRuntime.hookMethod(setter, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val controller = param.thisObject ?: return
                val active = card
                if (active?.writesOutput(controller) == true) return
                val output = param.args[0] as? Surface
                if (output == null) nativeOutputs.remove(controller)
                else nativeOutputs[controller] = WeakReference(output)
                if (active?.blocksWrite(controller) == true) param.result = null
            }
        }, scope)) { "Could not guard the local MV Surface setter" }
        check(ModernXposedRuntime.hookMethod(members.method("fullScreenStop"), object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                card?.takeIf { it.owner == MusicVideoSurface.Owner.FullScreen && !it.launchPending }?.let(::release)
            }
        }, scope)) { "Could not observe the native full-screen MV stop" }
    }

    fun newSurface() = MusicVideoSurface(::setOutput, ::clearOutput, ::logFailure)

    fun localController(controller: Any) = controller.takeIf(setter.declaringClass::isInstance)

    fun videoAspectRatio(controller: Any): Float? = runCatching {
        val width = members.method("getVideoWidth").invoke(controller) as Int
        val height = members.method("getVideoHeight").invoke(controller) as Int
        val pixels = members.method("getVideoPixelAspectRatio").invoke(controller) as Float
        videoDisplayAspectRatio(width, height, pixels)
    }.onFailure { logFailure("read video dimensions", it) }.getOrNull()

    fun showCard(surface: MusicVideoSurface, resuming: Boolean) {
        if (surface.owner == MusicVideoSurface.Owner.FullScreen && !resuming) return
        if (card !== surface) {
            card?.showMini()
            card = surface
        }
        surface.showCard()
    }

    fun release(surface: MusicVideoSurface, restoreNative: Boolean = false) {
        val controller = surface.controller
        surface.showMini()
        if (card === surface) card = null
        if (restoreNative && controller != null) {
            nativeOutputs[controller]?.get()?.takeIf(Surface::isValid)?.let { output ->
                runCatching { setOutput(controller, output) }.onFailure { logFailure("restore native MV output", it) }
            }
        }
    }

    fun restoreMini(surface: MusicVideoSurface, findDisplay: () -> View?) {
        val controller = surface.controller ?: return
        runCatching {
            val display = findDisplay() as? TextureView ?: return
            val texture = display.surfaceTexture?.takeIf { display.isAvailable && !it.isReleased } ?: return
            val output = Surface(texture)
            // The local controller queues the Surface to its handler, as it does for the native Mini.
            try { setOutput(controller, output) } catch (error: Exception) {
                output.release()
                throw error
            }
        }.onFailure { logFailure("restore native Mini", it) }
    }

    fun launch(surface: MusicVideoSurface, activity: Activity) = surface.showFullScreen {
        val intent = Intent(activity, fullScreen)
            .putExtra("startEnterTransition", enterAnimation)
            .putExtra("startExitTransition", exitAnimation)
        // Keep the PlayerActivity override that manages Fuse eviction and the return to the sheet.
        @Suppress("DEPRECATION")
        activity.startActivityForResult(intent, requestCode)
    }

    private fun setOutput(controller: Any, surface: Surface?) {
        setter.invoke(controller, surface)
    }

    private fun clearOutput(controller: Any, surface: Surface, then: (() -> Unit)?) {
        val handler = controllerHandler.get(controller) as Handler
        setOutput(controller, null)
        // The setter enqueues the change. The host waits for the renderer to leave the old Surface.
        check(handler.post {
            surface.release()
            if (then != null) main.post { then() }
        }) { "Local video controller looper has stopped" }
    }

    private fun logFailure(operation: String, error: Throwable) {
        ModernXposedRuntime.log("Standalone music video could not $operation", error)
    }

    companion object {
        val inventory = FragmentMemberRequirements(
            methods = setOf("setVideoOutputSurface", "getVideoWidth", "getVideoHeight", "getVideoPixelAspectRatio",
                "getVideoDisplay", "fullScreenStop"),
            fields = setOf("controllerHandler"),
        )
    }
}

internal fun videoDisplayAspectRatio(width: Int, height: Int, pixelAspectRatio: Float): Float? {
    if (width <= 0 || height <= 0) return null
    val pixels = pixelAspectRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
    return (width.toFloat() / height * pixels).takeIf { it.isFinite() && it > 0f }
}
