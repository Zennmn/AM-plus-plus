package dev.amenhancer.module.hook

import android.os.SystemClock
import android.view.View
import dev.amenhancer.module.automix.AutoMixProgressMorph.Phase
import dev.amenhancer.module.automix.AutoMixProgressMorph.Stamp
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Ordered playback samples are published across loopers. Subscriptions live on main. */
internal class AutoMixVisualSamples(private val post: (Runnable) -> Unit) {
    private val serial = AtomicLong()
    private val samples = AtomicReference(AutoMixVisualSample(Stamp(0, Phase.Idle, 0)))
    val latest: AutoMixVisualSample get() = samples.get()
    private val listeners = IdentityHashMap<View, (AutoMixVisualSample) -> Unit>()
    @Volatile private var observed = false
    @Volatile var onPresentationChanged: (() -> Unit)? = null
    private val queued = AtomicBoolean()
    private val deliver = Runnable {
        queued.set(false)
        val sample = latest
        listeners.values.toList().forEach { it(sample) }
    }

    fun observe(owner: View, listener: ((AutoMixVisualSample) -> Unit)?) {
        if (listener == null) listeners.remove(owner) else listeners[owner] = listener
        observed = listeners.isNotEmpty()
        onPresentationChanged?.invoke()
        listener?.invoke(latest)
    }

    fun observedBy(matches: (View) -> Boolean): Boolean = listeners.keys.any(matches)

    fun nextSerial(): Long = serial.incrementAndGet()

    fun publish(sample: AutoMixVisualSample) {
        while (true) {
            val previous = latest
            if (!sample.stamp.follows(previous.stamp)) return
            if (!samples.compareAndSet(previous, sample)) continue
            if (observed && queued.compareAndSet(false, true)) post(deliver)
            if (sample.stamp.serial != previous.stamp.serial || sample.stamp.phase != previous.stamp.phase) {
                onPresentationChanged?.invoke()
            }
            return
        }
    }

    fun clear() = publish(AutoMixVisualSample(Stamp(nextSerial(), Phase.Idle, SystemClock.uptimeMillis())))
}
