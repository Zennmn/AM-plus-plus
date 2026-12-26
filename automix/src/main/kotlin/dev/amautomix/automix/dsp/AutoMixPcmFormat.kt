package dev.amautomix.automix.dsp

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pure-JVM PCM encoding constants matching Android AudioFormat / ExoPlayer values. */
object AutoMixPcmEncoding {
    const val INVALID: Int = 0
    const val PCM_16BIT: Int = 2
    const val PCM_FLOAT: Int = 4

    /** Sentinel for an unknown or unset stream content timestamp (microseconds). */
    const val TIME_UNSET: Long = Long.MIN_VALUE

    /** Shared empty direct buffer returned by engines when no output is available. */
    val EMPTY_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    fun sampleBytes(encoding: Int): Int = when (encoding) {
        PCM_16BIT -> 2
        PCM_FLOAT -> 4
        else -> 0
    }
}

/** Pure-JVM PCM audio stream format descriptor shared across AutoMix DSP engines. */
data class AutoMixPcmFormat(
    val sampleRate: Int,
    val channelCount: Int,
    val encoding: Int,
) {
    val sampleBytes: Int get() = AutoMixPcmEncoding.sampleBytes(encoding)
    val bytesPerFrame: Int get() = if (sampleBytes > 0 && channelCount > 0) channelCount * sampleBytes else 0
}
