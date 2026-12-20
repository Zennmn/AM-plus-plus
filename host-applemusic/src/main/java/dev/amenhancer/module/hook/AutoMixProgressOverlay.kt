package dev.amenhancer.module.hook

import android.annotation.TargetApi
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import dev.amenhancer.module.ModuleConstants
import dev.amenhancer.module.automix.AutoMixProgressMorph
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import dev.amenhancer.module.hook.tabletmedia.TabletProgressContent
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.roundToInt

/** Only the latest playback sample crosses threads. All view ownership stays on main. */
internal class AutoMixProgressOverlay(members: FragmentProfileMembers, profile: JSONObject) {
    private val main = Handler(Looper.getMainLooper())
    private val serial = AtomicLong()
    private val samples = AtomicReference(AutoMixVisualSample(Stamp(0, Phase.Idle, 0)))
    private val latest get() = samples.get()
    private val seekBarType = members.type(profile.getString("seekBarClass"))
    private val qualityType = members.type(profile.getString("qualityTextClass"))
    private val coverType = members.type(profile.getString("coverImageClass"))
    private val resources = profile.getJSONObject("resources")
    private val roots = IdentityHashMap<Any, PlayerRoot>()
    private val morph = AutoMixProgressMorph()
    private var binding: Binding? = null
    private var suppressedSerial = -1L
    private val refreshTask = Runnable(::refresh)
    private val frame = Choreographer.FrameCallback { drawFrame() }
    private val visibleRect = Rect()
    private val track = RectF()

    // Subscription and view ownership have the same lifetime. Never consult a hidden bar for samples.
    private val listeners = IdentityHashMap<View, (AutoMixVisualSample) -> Unit>()
    @Volatile private var observed = false
    private val queued = AtomicBoolean()
    private val deliver = Runnable {
        queued.set(false)
        val sample = latest
        listeners.values.toList().forEach { it(sample) }
    }

    fun observe(coordinator: View, listener: ((AutoMixVisualSample) -> Unit)?) {
        if (listener == null) listeners.remove(coordinator) else listeners[coordinator] = listener
        observed = listeners.isNotEmpty()
        refresh()
        listener?.invoke(latest)
    }

    fun nextSerial(): Long = serial.incrementAndGet()

    fun publish(sample: AutoMixVisualSample) {
        while (true) {
            val previous = latest
            if (!sample.stamp.follows(previous.stamp)) return
            if (!samples.compareAndSet(previous, sample)) continue
            if (observed && queued.compareAndSet(false, true)) main.post(deliver)
            if (sample.stamp.serial != previous.stamp.serial || sample.stamp.phase != previous.stamp.phase) {
                if (Looper.myLooper() == main.looper) refresh() else main.post(refreshTask)
            }
            return
        }
    }

    fun clear() = publish(AutoMixVisualSample(Stamp(nextSerial(), Phase.Idle, SystemClock.uptimeMillis())))

    fun created(owner: Any, view: ViewGroup) {
        destroyed(owner)
        roots[owner] = PlayerRoot(view)
        if (latest.stamp.phase.visible) refresh()
    }

    fun paneCreated(owner: Any?) {
        if (roots.containsKey(owner) && latest.stamp.phase.visible) refresh()
    }

    fun destroyed(owner: Any) {
        val root = roots.remove(owner) ?: return
        root.close()
        if (binding?.root === root) stop()
    }

    fun close() {
        clear()
        main.post {
            main.removeCallbacks(refreshTask)
            observed = false
            listeners.clear()
            stop()
            roots.values.forEach(PlayerRoot::close)
            roots.clear()
        }
    }

    private inner class PlayerRoot(val view: ViewGroup) : View.OnAttachStateChangeListener,
        ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnWindowFocusChangeListener {
        private fun resource(role: String, type: String) =
            view.resources.getIdentifier(resources.getString(role), type, ModuleConstants.TARGET_PACKAGE)
        private val controls = resource("controls", "id")
        private val seekControls = resource("seek_bar_controls", "id")
        private val progress = resource("progress", "id")
        private val qualityPill = resource("qualityPill", "id")
        private val qualityText = resource("qualityText", "id")
        private val qualityIconOnly = resource("qualityIconOnly", "id")
        private val coverContainer = resource("coverContainer", "id")
        private val coverCard = resource("coverCard", "id")
        private val coverImage = resource("coverImage", "id")
        private val coverVideo = resource("coverVideo", "id")
        val player = view.findViewById<ViewGroup>(resource("player", "id"))
        val density = view.resources.displayMetrics.density
        val trackHeight = view.resources.getDimension(resource("trackHeight", "dimen"))
        private val content = TabletProgressContent { parent, role ->
            parent.findViewById(if (role == "progress") progress else seekControls)
        }
        private var tracking = false
        private var watched: ViewTreeObserver? = null

        fun watch(active: Boolean) {
            if (tracking != active) {
                tracking = active
                if (active) view.addOnAttachStateChangeListener(this) else view.removeOnAttachStateChangeListener(this)
            }
            watchTree(if (active && view.isAttachedToWindow) view.viewTreeObserver else null)
        }

        private fun watchTree(tree: ViewTreeObserver?) {
            if (tree === watched) return
            watched?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(this)
                it.removeOnWindowFocusChangeListener(this)
            }
            watched = tree
            tree?.addOnPreDrawListener(this)
            tree?.addOnWindowFocusChangeListener(this)
        }

        fun findBar(): SeekBar? {
            val subtree = player ?: return null
            if (!subtree.hasWindowFocus()) return null
            return content.resolveSeekBar(subtree) { bar ->
                seekBarType.isInstance(bar) && bar is SeekBar && !bar.isIndeterminate &&
                    (bar.parent?.parent as? View)?.id == controls && visible(bar, this, bar.alpha) > .05f
            }?.view as? SeekBar
        }

        fun quality(bar: SeekBar): AutoMixQualityOverlay? {
            val seek = bar.parent as ViewGroup
            val pill = seek.findViewById<ViewGroup>(qualityPill) ?: return null
            val text = pill.findViewById<TextView>(qualityText) ?: return null
            val row = pill.parent as? ViewGroup ?: return null
            val icon = row.findViewById<View>(qualityIconOnly) ?: return null
            if (row.parent !== seek || text.parent !== pill || icon.parent !== row || !qualityType.isInstance(text)) return null
            return AutoMixQualityOverlay(row, pill, text, icon)
        }

        fun cover(bar: SeekBar): AutoMixCoverOverlay? {
            fun cardIn(pane: View): ViewGroup? {
                val container = pane.findViewById<ViewGroup>(coverContainer) ?: return null
                return container.findViewById<ViewGroup>(coverCard)?.takeIf {
                    it.parent === container && visible(it, this, it.alpha) > .05f
                }
            }
            val pane = (bar.parent.parent as View).parent as View
            val card = cardIn(pane) ?: player?.let(::cardIn) ?: return null
            val image = card.findViewById<ImageView>(coverImage) ?: return null
            val video = card.findViewById<TextureView>(coverVideo) ?: return null
            if (image.parent !== card || video.parent !== card || !coverType.isInstance(image)) return null
            return AutoMixCoverOverlay(card, image, video)
        }

        override fun onPreDraw(): Boolean {
            val current = binding
            if (current == null) refresh()
            else if (current.root === this) drawMetadata(current)
            return true
        }
        override fun onWindowFocusChanged(focused: Boolean) {
            if (!focused && binding?.root === this) stop()
            if (focused) refresh()
        }
        override fun onViewAttachedToWindow(v: View) {
            if (latest.stamp.phase.visible) refresh()
        }
        override fun onViewDetachedFromWindow(v: View) {
            watchTree(null)
            if (binding?.root === this) stop()
        }
        fun close() = watch(false)
    }

    private inner class Binding(val root: PlayerRoot, val bar: SeekBar, val host: ViewGroup?, sample: AutoMixVisualSample) :
        View.OnAttachStateChangeListener {
        val serial = sample.stamp.serial
        val alpha = FragmentNativeAlphaLease({ bar.alpha }, { bar.alpha = it })
        val dawn = DawnDrawable(root.density)
        val quality = root.quality(bar)
        var cover = if (sample.stamp.phase == Phase.Active) root.cover(bar) else null
        init {
            if (host != null) host.overlay.add(dawn)
            bar.addOnAttachStateChangeListener(this)
        }
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) { stop() }
        fun close() {
            bar.removeOnAttachStateChangeListener(this)
            alpha.scale(1f)
            if (host != null) host.overlay.remove(dawn)
            quality?.close()
            closeCover()
        }
        fun closeCover() { cover?.close(); cover = null }
    }

    private fun refresh() {
        val sample = latest
        val stamp = sample.stamp
        val active = stamp.phase.visible && stamp.serial != suppressedSerial
        fun covered(root: PlayerRoot) = listeners.keys.any { it.rootView === root.view.rootView }
        roots.values.forEach { it.watch(active && !covered(it)) }
        if (binding?.serial != stamp.serial || !active || binding?.root?.let(::covered) == true) stop()
        if (!active || binding != null) return
        for (root in roots.values) {
            if (covered(root)) continue
            val bar = root.findBar() ?: continue
            if (bar.isPressed) { suppress(stamp.serial); return }
            val current = Binding(root, bar, overlayHost(root, bar), sample)
            binding = current
            Choreographer.getInstance().postFrameCallback(frame)
            drawMetadata(current)
            return
        }
    }

    private fun suppress(serial: Long) {
        suppressedSerial = serial
        refresh()
    }

    private fun stop() {
        val current = binding ?: return
        binding = null
        Choreographer.getInstance().removeFrameCallback(frame)
        current.close()
        morph.reset()
    }

    private fun drawMetadata(current: Binding) {
        val sample = latest
        if (sample.stamp.serial != current.serial || !sample.stamp.phase.visible) { refresh(); return }
        if (current.bar.isPressed) { suppress(current.serial); return }
        if (visible(current.bar, current.root, current.alpha.native) <= .05f) { stop(); return }
        val now = SystemClock.uptimeMillis()
        current.quality?.update(now - sample.startMs)
        if (current.cover?.update(sample.handoffMs, now) == false) current.closeCover()
    }

    private fun drawFrame() {
        val current = binding ?: return
        val sample = latest
        if (current.serial != sample.stamp.serial || !sample.stamp.phase.visible) { refresh(); return }
        val bar = current.bar
        if (bar.isPressed) { suppress(current.serial); return }
        current.alpha.observe()
        if (visible(bar, current.root, current.alpha.native) <= .05f || overlayHost(current.root, bar) !== current.host) {
            stop()
            refresh()
            return
        }

        val host = current.host
        if (host != null) {
            val now = SystemClock.uptimeMillis()
            val progress = morph.frame(sample.stamp, sample.lead, sample.follow, sample.handoffMs, now)
            val fadeIn = ((now - sample.startMs) / 450f).coerceIn(0f, 1f)
            // Fade within the playback budget so Complete can release the native bar immediately.
            val strength = minOf(fadeIn, (sample.remainingMs / 550f).coerceIn(0f, 1f))
            val accent = blend(sample.leadColor, sample.followColor, progress.incoming)
            current.alpha.scale(1f - .55f * strength)
            val localAlpha = relativeAlpha(bar, host, current.alpha.native)
            current.dawn.update(track, progress.fraction, strength * localAlpha,
                strength * (.62f + .38f * progress.fusion), (now - sample.startMs) / 1000f, accent, host)
        } else if (current.quality != null || current.cover != null) {
            bar.invalidate() // The badge and cover use the same pre-draw pass even without halo space.
        }
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun visible(bar: View, root: PlayerRoot, nativeAlpha: Float): Float {
        if (!bar.isAttachedToWindow || !bar.isShown || !bar.hasWindowFocus() ||
            !bar.getGlobalVisibleRect(visibleRect) || visibleRect.height() < bar.height / 2) return 0f
        return relativeAlpha(bar, root.view, nativeAlpha) * root.view.alpha
    }

    private fun relativeAlpha(bar: View, host: View, nativeAlpha: Float): Float {
        var alpha = nativeAlpha
        var parent = bar.parent as? View
        while (parent != null && parent !== host) {
            alpha *= parent.alpha
            parent = parent.parent as? View
        }
        return if (parent === host) alpha else 0f
    }

    /** Map the native padded track through the pane's translations and find a local overlay with room for the halo. */
    private fun overlayHost(root: PlayerRoot, bar: SeekBar): ViewGroup? {
        val center = (bar.height + bar.paddingTop - bar.paddingBottom) / 2f
        track.set(bar.paddingLeft.toFloat(), center - root.trackHeight / 2,
            (bar.width - bar.paddingRight).toFloat(), center + root.trackHeight / 2)
        if (track.width() <= 1f) return null
        val spill = 18 * root.density
        var child: View = bar
        while (child !== root.player) {
            val parent = child.parent as? ViewGroup ?: return null
            child.matrix.mapRect(track)
            track.offset((child.left - parent.scrollX).toFloat(), (child.top - parent.scrollY).toFloat())
            if (track.top >= spill && parent.height - track.bottom >= spill) return parent
            child = parent
        }
        return null
    }

    companion object {
        fun artworkColor(color: Int): Int {
            if (Color.alpha(color) == 0 || color and 0x00ffffff == 0) return 0xffffe4c4.toInt()
            val hsv = FloatArray(3)
            Color.colorToHSV(color, hsv)
            hsv[1] = hsv[1].coerceIn(.32f, .72f)
            hsv[2] = hsv[2].coerceIn(.86f, 1f)
            return Color.HSVToColor(hsv)
        }
    }
}

private fun blend(a: Int, b: Int, fraction: Float): Int {
    fun channel(shift: Int): Int {
        val from = (a shr shift) and 255
        val to = (b shr shift) and 255
        return (from + (to - from) * fraction).roundToInt()
    }
    return Color.rgb(channel(16), channel(8), channel(0))
}

private class DawnDrawable(private val density: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val canvasGlow = RadialGradient(0f, 0f, 1f, 0xfffff6eb.toInt(), 0x00fff6eb,
        Shader.TileMode.CLAMP)
    private val area = RectF()
    private var gpu: DawnShader? = null
    private var mayUseShader = Build.VERSION.SDK_INT >= 33
    private var head = 0f
    private var intensity = 0f
    private var fusion = 0f
    private var time = 0f
    private var accent = 0

    fun update(track: RectF, fraction: Float, strength: Float, fusion: Float, time: Float, accent: Int, host: View) {
        area.set(track)
        head = track.left + track.width() * fraction
        intensity = strength
        this.fusion = fusion
        this.time = time
        this.accent = accent
        val spill = (18 * density).roundToInt()
        setBounds((track.left.toInt() - spill).coerceAtLeast(0), track.top.toInt() - spill,
            (track.right.roundToInt() + spill).coerceAtMost(host.width), track.bottom.roundToInt() + spill)
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (intensity <= 0f) return
        val left = area.left + area.height() / 2f
        val right = maxOf(left + 1f, area.right - area.height() / 2f)
        val played = head.coerceIn(left, right)
        if (Build.VERSION.SDK_INT >= 33 && mayUseShader && canvas.isHardwareAccelerated) {
            try {
                val shader = gpu ?: DawnShader().also { gpu = it }
                shader.draw(canvas, bounds, left, right, played, area.centerY(), area.height() / 2f,
                    density, intensity, time, fusion, accent)
                return
            } catch (_: RuntimeException) {
                mayUseShader = false
            }
        }
        drawCanvas(canvas, left, right, played)
    }

    private fun drawCanvas(canvas: Canvas, left: Float, right: Float, head: Float) {
        val y = area.centerY()
        val warm = 0xfffff6eb.toInt()
        val strength = intensity * (.94f + .06f * cos(time * 1.65f))
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = blend(accent, warm, .4f)
        for (band in 3 downTo 1) {
            paint.strokeWidth = area.height() + band * 2.8f * density
            paint.alpha = (strength * (48 - band * 10)).roundToInt()
            canvas.drawLine(left, y, right, y, paint)
        }
        paint.color = blend(accent, warm, .8f)
        paint.strokeWidth = area.height()
        paint.alpha = (strength * (170 - 65 * fusion)).roundToInt()
        canvas.drawLine(left, y, head, y, paint)
        val radius = 9 * density
        paint.alpha = (strength * 95).roundToInt()
        paint.shader = canvasGlow
        val save = canvas.save()
        canvas.translate(head, y)
        canvas.scale(radius, radius)
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.restoreToCount(save)
        paint.shader = null
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Drawable opacity is advisory")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

@TargetApi(33)
private class DawnShader {
    private val shader = RuntimeShader(
        """
        uniform float3 track;
        uniform float4 light;
        uniform float head;
        uniform float radius;
        uniform float3 album;

        float capsule(float2 p, float end, float density) {
            float2 nearest = float2(clamp(p.x, track.x, end), track.z);
            return max(0.0, length(p - nearest) - radius) / density;
        }
        half4 main(float2 p) {
            float intensity = light.x;
            float time = light.y;
            float fusion = light.z;
            float density = light.w;
            float d = capsule(p, track.y, density);
            float played = capsule(p, head, density);
            float x = (p.x - track.x) / (track.y - track.x);
            float wave = (x + 0.25 - fract(time * 0.22) * 1.5) / 0.24;
            float glint = exp(-wave * wave);
            float split = 1.0 - 0.72 * fusion;
            float mist = exp(-d * d / 116.0) * (0.10 + 0.06 * glint);
            float halo = exp(-d * d / 29.0) * (0.22 + 0.12 * glint);
            float body = (1.0 - smoothstep(0.0, 0.85, d)) * (0.22 + 0.14 * (glint + fusion));
            float playedLight = exp(-played * played / 18.0) * 0.21 * split;
            float focus = length(p - float2(head, track.z)) / density;
            float tip = exp(-focus * focus / 42.0) * (0.18 - 0.10 * fusion);
            float3 warm = float3(1.0, 0.985, 0.96);
            float3 rgb = mix(album, warm, 0.38) * mist * (1.0 + fusion * 0.32)
                       + mix(album, warm, 0.70) * (halo + playedLight) + warm * (body + tip);
            rgb = clamp(rgb * intensity * (0.90 + 0.10 * sin(time * 1.65)), 0.0, 1.0);
            return half4(rgb, max(rgb.r, max(rgb.g, rgb.b)));
        }
        """.trimIndent(),
    )
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = this@DawnShader.shader
        blendMode = BlendMode.SCREEN
    }

    fun draw(canvas: Canvas, bounds: Rect, left: Float, right: Float, head: Float, y: Float, radius: Float,
             density: Float, intensity: Float, time: Float, fusion: Float, accent: Int) {
        shader.setFloatUniform("track", left, right, y)
        shader.setFloatUniform("light", intensity, time, fusion, density)
        shader.setFloatUniform("head", head)
        shader.setFloatUniform("radius", radius)
        shader.setFloatUniform("album", Color.red(accent) / 255f, Color.green(accent) / 255f, Color.blue(accent) / 255f)
        canvas.drawRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), paint)
    }
}
