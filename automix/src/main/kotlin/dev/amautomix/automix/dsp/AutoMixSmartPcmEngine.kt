package dev.amautomix.automix.dsp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToLong

/** Shared per-deck Smart 33/44 request; the controller arms it, the audio thread consumes it. */
class AutoMixSmartState {
    @Volatile var generation: Long = 0L
    @Volatile var style: Int = 0
    @Volatile var outgoingStartSec: Double = 0.0
    @Volatile var outgoingEndSec: Double = 0.0
    @Volatile var incomingStartSec: Double = 0.0
    @Volatile var incomingEndSec: Double = 0.0
    @Volatile var tailFinished: Boolean = true

    val active: Boolean get() = style == 33 || style == 44

    fun activate(
        style: Int,
        outgoingStartSec: Double,
        outgoingEndSec: Double,
        incomingStartSec: Double,
        incomingEndSec: Double,
    ) {
        this.style = style
        this.outgoingStartSec = outgoingStartSec
        this.outgoingEndSec = outgoingEndSec
        this.incomingStartSec = incomingStartSec
        this.incomingEndSec = incomingEndSec
        tailFinished = false
        generation++
    }

    fun clear() {
        style = 0
        tailFinished = true
        generation++
    }
}

/**
 * Pure-JVM Smart 33/44 outgoing reverb engine wrapping [KotlinSmartPcm] and synthesizing its
 * 6.5 s reverb tail after end-of-stream.
 *
 * Audio-chain order: sits after [AutoMixTimePitchEngine] so it can drain the tail after every
 * upstream stage has ended, matching the target's `drainSmartTailBlock`.
 */
class AutoMixSmartPcmEngine(
    private val state: AutoMixSmartState,
) {
    private var sampleRate = 0
    private var channelCount = 0
    private var encoding = AutoMixPcmEncoding.INVALID
    private var sampleBytes = 0
    private var frameBytes = 0
    private var supported = false
    private var smart: SmartPcmEffect? = null
    private var engineGeneration = -1L
    private var processedFrames = 0L
    private var streamContentOffsetUs = AutoMixPcmEncoding.TIME_UNSET
    private var inputEnded = false
    private val output = ByteArrayOutputStream()

    fun configure(format: AutoMixPcmFormat): Boolean =
        configure(format.sampleRate, format.channelCount, format.encoding)

    fun configure(sampleRate: Int, channelCount: Int, encoding: Int): Boolean {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        this.encoding = encoding
        this.sampleBytes = AutoMixPcmEncoding.sampleBytes(encoding)
        this.frameBytes = if (sampleBytes > 0 && channelCount > 0) channelCount * sampleBytes else 0
        this.supported = sampleRate in 8_000..192_000 && channelCount == 2 && sampleBytes != 0
        smart = null
        engineGeneration = -1L
        processedFrames = 0L
        inputEnded = false
        output.reset()
        streamContentOffsetUs = AutoMixPcmEncoding.TIME_UNSET
        return supported
    }

    fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        inputBuffer.order(ByteOrder.nativeOrder())
        val frames = if (frameBytes > 0) inputBuffer.remaining() / frameBytes else 0
        if (!state.active) {
            appendRaw(inputBuffer)
            processedFrames += frames
            return
        }
        val songFrame = frameAt(processedFrames)
        processedFrames += frames
        val effect = if (supported && frames > 0 && !state.tailFinished) ensureEffect() else null
        if (effect == null) {
            bypassUntilTail(inputBuffer, songFrame, frames)
            return
        }
        val byteCount = frames * frameBytes
        val original = ByteArray(byteCount)
        inputBuffer.duplicate().get(original)
        val work = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        work.put(original)
        work.flip()
        val ok = try {
            effect.process(work, frames, sampleBytes, songFrame)
        } catch (_: Throwable) {
            false
        }
        if (!ok) {
            bypassUntilTail(inputBuffer, songFrame, frames)
            return
        }
        work.rewind()
        val processed = ByteArray(byteCount)
        work.get(processed)
        output.write(processed)
        inputBuffer.position(inputBuffer.limit())
        if (effect.tailFinished()) state.tailFinished = true
    }

    fun queueEndOfStream() {
        inputEnded = true
        if (smart == null) state.tailFinished = true
    }

    fun getOutput(): ByteBuffer {
        if (output.size() > 0) return takeOutput()
        val effect = smart
        if (inputEnded && effect != null && !effect.tailFinished()) {
            val next = effect.processedThroughFrame()
            val remaining = effect.tailEndFrame() - next
            if (next <= effect.startFrame() || remaining <= 0) {
                state.tailFinished = true
                smart = null
                return AutoMixPcmEncoding.EMPTY_BUFFER
            }
            val chunk = min(2048L, remaining).toInt()
            val byteCount = chunk * frameBytes
            val work = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
            for (index in 0 until byteCount) work.put(0)
            work.flip()
            val ok = try {
                effect.process(work, chunk, sampleBytes, next)
            } catch (_: Throwable) {
                false
            }
            if (!ok) {
                state.tailFinished = true
                smart = null
                return AutoMixPcmEncoding.EMPTY_BUFFER
            }
            work.rewind()
            val processed = ByteArray(byteCount)
            work.get(processed)
            output.write(processed)
            if (effect.tailFinished()) state.tailFinished = true
            return takeOutput()
        }
        return AutoMixPcmEncoding.EMPTY_BUFFER
    }

    fun isEnded(): Boolean =
        inputEnded && output.size() == 0 && (smart == null || smart!!.tailFinished())

    fun setStreamContentOffsetUs(offsetUs: Long) {
        this.streamContentOffsetUs = offsetUs
    }

    fun flush(streamContentOffsetUs: Long = AutoMixPcmEncoding.TIME_UNSET) {
        smart = null
        engineGeneration = -1L
        processedFrames = 0L
        inputEnded = false
        output.reset()
        this.streamContentOffsetUs = streamContentOffsetUs
    }

    fun reset() {
        flush()
        sampleRate = 0
        channelCount = 0
        encoding = AutoMixPcmEncoding.INVALID
        sampleBytes = 0
        frameBytes = 0
        supported = false
    }

    private fun ensureEffect(): SmartPcmEffect? {
        val current = smart
        if (current != null && engineGeneration == state.generation) return current
        if (!state.active) return null
        val created = try {
            KotlinSmartPcm(
                state.style,
                sampleRate,
                state.outgoingStartSec,
                state.outgoingEndSec,
                state.incomingStartSec,
                state.incomingEndSec,
            )
        } catch (_: Throwable) {
            null
        }
        smart = created
        engineGeneration = if (created == null) -1L else state.generation
        return created
    }

    private fun frameAt(processed: Long): Long {
        val offset = if (streamContentOffsetUs == AutoMixPcmEncoding.TIME_UNSET) 0L else {
            (streamContentOffsetUs.toDouble() * sampleRate / 1_000_000.0).roundToLong()
        }
        return offset + processed
    }

    private fun appendRaw(buffer: ByteBuffer) {
        if (!buffer.hasRemaining()) return
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        output.write(bytes)
    }

    // Only the active region may fall back to dry audio, including in a block straddling its end.
    private fun bypassUntilTail(input: ByteBuffer, songFrame: Long, frames: Int) {
        val end = ceil(state.outgoingEndSec * sampleRate).toLong()
        val dryFrames = if (state.tailFinished) 0 else (end - songFrame).coerceIn(0L, frames.toLong()).toInt()
        val bytes = ByteArray(input.remaining())
        input.get(bytes, 0, dryFrames * frameBytes)
        if (input.hasRemaining()) {
            input.position(input.limit())
            state.tailFinished = true
            smart = null
        }
        output.write(bytes)
    }

    private fun takeOutput(): ByteBuffer {
        if (output.size() == 0) return AutoMixPcmEncoding.EMPTY_BUFFER
        val bytes = output.toByteArray()
        output.reset()
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
            put(bytes)
            flip()
        }
    }
}
