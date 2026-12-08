package dev.amenhancer.module.hook

import dev.amenhancer.module.automix.AutoMixEq
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh

/** One processor per renderer. Format, buffer and filter history belong to the playback thread. */
internal class AutoMixPcmEqualizer(private val members: FragmentProfileMembers) : InvocationHandler {
    val proxy: Any = members.method("processorConfigure").declaringClass.let { type ->
        Proxy.newProxyInstance(type.classLoader, arrayOf(type), this)
    }
    var target = flat
    var encoding = 0
        private set
    private val empty = members.field("processorEmpty").get(null) as ByteBuffer
    private var output = empty
    private var buffer = empty
    private var ended = false
    private var pendingRate = 0
    private var pendingChannels = 0
    private var pendingEncoding = 0
    private var sampleRate = 0
    private var channels = 0
    private var gains = AutoMixEq()
    private var filters = emptyArray<Band>()

    fun resetGain() {
        target = flat
        gains = flat
        filters.forEach(Band::clear)
        coefficients(flat)
    }

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
        "configure" -> args!!.single().also { format ->
            val encoding = members.field("pcmEncoding").getInt(format)
            pendingChannels = members.field("pcmChannels").getInt(format)
            pendingRate = members.field("pcmRate").getInt(format)
            pendingEncoding = encoding.takeIf { supports(it) && pendingRate > 0 && pendingChannels > 0 } ?: 0
        }
        "isActive" -> pendingEncoding != 0
        "queueInput" -> { process(args!!.single() as ByteBuffer); null }
        "getOutput" -> output.also { output = empty }
        "queueEndOfStream" -> { ended = true; null }
        "isEnded" -> ended && !output.hasRemaining()
        "flush" -> { flush(); null }
        "reset" -> {
            pendingRate = 0
            pendingChannels = 0
            pendingEncoding = 0
            resetGain()
            flush()
            buffer = empty
            null
        }
        "equals" -> proxy === args?.firstOrNull()
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "AM++ AutoMix EQ"
        else -> error("Unexpected AudioProcessor method ${method.name}")
    }

    private fun flush() {
        output = empty
        ended = false
        if (sampleRate == pendingRate && channels == pendingChannels && encoding == pendingEncoding) return
        channels = pendingChannels
        sampleRate = pendingRate
        encoding = pendingEncoding
        filters = if (encoding != 0) frequencies.map { Band(it, sampleRate, channels) }.toTypedArray() else emptyArray()
        gains = flat
        coefficients(gains)
    }

    private fun process(input: ByteBuffer) {
        val start = input.position()
        val bytes = input.remaining()
        if (bytes == 0) return
        val next = target
        val sampleBytes = if (encoding == PCM_FLOAT) Float.SIZE_BYTES else Short.SIZE_BYTES
        val frameBytes = sampleBytes * channels
        if (encoding == 0 || bytes % frameBytes != 0 || (next.isFlat() && gains.isFlat())) {
            // The sink drains the final processor's output before reusing its upstream buffer.
            output = input
            return
        }
        if (buffer.capacity() < bytes) buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.clear()
        val originalOrder = input.order()
        input.order(ByteOrder.LITTLE_ENDIAN)
        try {
            val frames = bytes / frameBytes
            val ramp = minOf(frames, maxOf(1, sampleRate / 200))
            val from = gains
            for (frame in 0 until frames) {
                if (from != next && frame < ramp && (frame % 16 == 0 || frame == ramp - 1)) {
                    val mix = minOf((frame + 16).toFloat() / ramp, 1f)
                    coefficients(AutoMixEq(from.low + (next.low - from.low) * mix,
                        from.mid + (next.mid - from.mid) * mix, from.high + (next.high - from.high) * mix))
                }
                for (channel in 0 until channels) {
                    val offset = start + frame * frameBytes + channel * sampleBytes
                    var value = if (encoding == PCM_FLOAT) input.getFloat(offset).toDouble() else input.getShort(offset).toDouble()
                    if (!value.isFinite()) value = 0.0
                    for (filter in filters) value = filter.apply(value, channel)
                    if (encoding == PCM_FLOAT) buffer.putFloat(value.toFloat())
                    else buffer.putShort(value.roundToInt().coerceIn(-32768, 32767).toShort())
                }
            }
        } finally {
            input.order(originalOrder)
        }
        input.position(input.limit())
        gains = next
        if (gains.isFlat()) filters.forEach(Band::clear)
        buffer.flip()
        output = buffer
    }

    private fun AutoMixEq.isFlat() = low == 0f && mid == 0f && high == 0f

    private fun coefficients(gain: AutoMixEq) {
        if (filters.isEmpty()) return
        filters[0].setGain(gain.low)
        filters[1].setGain(gain.mid)
        filters[2].setGain(gain.high)
    }

    private class Band(frequency: Double, rate: Int, channels: Int) {
        private val omega = 2 * PI * minOf(frequency / rate, .49)
        private val cosine = cos(omega)
        private val sine = sin(omega)
        private val alpha = sine * sinh(ln(2.0) / 2 * 1.4 * omega / sine)
        private val z1 = DoubleArray(channels)
        private val z2 = DoubleArray(channels)
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a2 = 0.0

        fun setGain(db: Float) {
            val amplitude = 10.0.pow(db / 40.0)
            val a0 = 1 + alpha / amplitude
            b0 = (1 + alpha * amplitude) / a0
            b1 = -2 * cosine / a0
            b2 = (1 - alpha * amplitude) / a0
            a2 = (1 - alpha / amplitude) / a0
        }

        fun apply(input: Double, channel: Int): Double {
            val result = b0 * input + z1[channel]
            z1[channel] = b1 * (input - result) + z2[channel]
            z2[channel] = b2 * input - a2 * result
            return result
        }

        fun clear() { z1.fill(0.0); z2.fill(0.0) }
    }

    companion object {
        const val PCM_FLOAT = 4
        fun supports(encoding: Int?) = encoding == 2 || encoding == PCM_FLOAT
        private val flat = AutoMixEq()
        private val frequencies = doubleArrayOf(120.0, 1500.0, 7000.0)
    }
}
