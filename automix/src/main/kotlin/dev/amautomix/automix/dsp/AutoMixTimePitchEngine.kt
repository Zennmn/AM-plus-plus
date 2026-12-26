package dev.amautomix.automix.dsp

import dev.amautomix.automix.bridge.autoMixTempoRate
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM time-stretching engine around [AutoMixTimePitch] (ported AUNewTimePitch).
 *
 * Deliberately transparent while no tempo change has occurred: the first non-unity rate creates
 * the pitch engine after a 7/8-window warmup history, and the engine stays engaged afterwards
 * (at rate 1 the AUNewTimePitch route is transparent while preserving its window latency). The
 * next [flush] releases it.
 *
 * Maintains a fixed-capacity allocation-free ring ledger of `(cumulativeOutputFrames,
 * cumulativeInputFrames)` pairs (after deducting `primingDropFrames`) so host audio clocks can
 * map played output frames back to exact source song frames via [inputFramesForOutput].
 */
class AutoMixTimePitchEngine(
    /** Same per-deck state the effect engine uses; supplies the song-time rate plan. */
    private val state: AutoMixEffectState? = null,
) {
    private var sampleRate = 0
    private var channelCount = 0
    private var encoding = AutoMixPcmEncoding.INVALID
    private var frameBytes = 0
    private var windowLength = AutoMixTimePitch.DEFAULT_WINDOW_LENGTH
    @Volatile private var speed = 1f
    @Volatile private var pitch = 1f
    @Volatile private var engine: AutoMixTimePitch? = null
    private var inputEnded = false
    private val output = ByteArrayOutputStream()
    // Last 7/8 window of pass-through input, used to prime the stretcher like
    // TahoePcmProcessor.prime. Its own overlap output is dropped so the first live block starts
    // at the current song position.
    private var history = ByteArray(0)
    private var historyFrames = 0
    private var primingDropFrames = 0L
    private var passthroughOnly = false
    private var streamContentOffsetUs = AutoMixPcmEncoding.TIME_UNSET
    private var inputFramesSinceFlush = 0L
    private var emittedOutputFrames = 0L
    private var engageInputFrames = 0L
    private var primedInputFrames = 0L
    private var lastMappedInputFrames = 0.0
    @Volatile private var lastRate = 1.0

    // Fixed-size allocation-free ring ledger mapping cumulative emitted output frames to
    // cumulative source input frames since the last flush.
    private val ledgerLock = Any()
    private val ledgerOutputFrames = DoubleArray(LEDGER_CAPACITY)
    private val ledgerInputFrames = DoubleArray(LEDGER_CAPACITY)
    private var ledgerHead = 0
    private var ledgerSize = 0

    /** Last speed applied by the caller; exposed for duration mapping and diagnostics. */
    val currentSpeed: Float get() = speed
    val isEngaged: Boolean get() = engine != null

    fun setSpeed(speed: Float) {
        this.speed = speed.coerceIn(0.25f, 4f)
    }

    fun setPitch(pitch: Float) {
        this.pitch = pitch.coerceIn(0.1f, 8f)
    }

    /**
     * Media duration corresponding to a given playout duration while the pitch engine is
     * stretching. At rate 1 or before the first stretch this is the identity.
     */
    fun mediaDurationForPlayoutUs(playoutDurationUs: Long): Long {
        if (passthroughOnly || !isEngaged) return playoutDurationUs
        return Math.round(playoutDurationUs.toDouble() * speed.toDouble())
    }

    fun getDurationAfterProcessorApplied(durationUs: Long): Long {
        if (passthroughOnly || !isEngaged) return durationUs
        return Math.round(durationUs.toDouble() / speed.toDouble())
    }

    /**
     * Maps cumulative played output frames since the last [flush] back to the corresponding
     * cumulative source input frames via linear interpolation over the hop ledger.
     *
     * Returns [playedOutputFrames] unchanged when the pitch engine is not engaged.
     */
    fun inputFramesForOutput(playedOutputFrames: Double): Double {
        synchronized(ledgerLock) {
            if (engine == null || ledgerSize == 0) return playedOutputFrames
            val firstOut = ledgerOutputFrames[ledgerHead]
            val firstIn = ledgerInputFrames[ledgerHead]
            if (ledgerSize == 1) {
                return firstIn + (playedOutputFrames - firstOut) * lastRate
            }
            val lastSlot = (ledgerHead + ledgerSize - 1) % LEDGER_CAPACITY
            val lastOut = ledgerOutputFrames[lastSlot]
            val lastIn = ledgerInputFrames[lastSlot]
            if (playedOutputFrames <= firstOut) {
                val secondSlot = (ledgerHead + 1) % LEDGER_CAPACITY
                val spanOut = ledgerOutputFrames[secondSlot] - firstOut
                val slope = if (spanOut > 0.0) {
                    (ledgerInputFrames[secondSlot] - firstIn) / spanOut
                } else {
                    1.0
                }
                return firstIn + (playedOutputFrames - firstOut) * slope
            }
            if (playedOutputFrames >= lastOut) {
                return lastIn + (playedOutputFrames - lastOut) * lastRate
            }
            var lo = 0
            var hi = ledgerSize - 1
            while (lo + 1 < hi) {
                val mid = (lo + hi) ushr 1
                val midOut = ledgerOutputFrames[(ledgerHead + mid) % LEDGER_CAPACITY]
                if (midOut <= playedOutputFrames) lo = mid else hi = mid
            }
            val slotA = (ledgerHead + lo) % LEDGER_CAPACITY
            val slotB = (ledgerHead + lo + 1) % LEDGER_CAPACITY
            val outA = ledgerOutputFrames[slotA]
            val outB = ledgerOutputFrames[slotB]
            val inA = ledgerInputFrames[slotA]
            val inB = ledgerInputFrames[slotB]
            val span = outB - outA
            if (!(span > 0.0)) return inB
            val t = (playedOutputFrames - outA) / span
            return inA + (inB - inA) * t
        }
    }

    fun configure(format: AutoMixPcmFormat): Boolean =
        configure(format.sampleRate, format.channelCount, format.encoding)

    fun configure(sampleRate: Int, channelCount: Int, encoding: Int): Boolean {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        this.encoding = encoding
        val sampleBytes = AutoMixPcmEncoding.sampleBytes(encoding)
        this.frameBytes = if (sampleBytes > 0 && channelCount > 0) channelCount * sampleBytes else 0
        this.windowLength = targetWindowLength(sampleRate)
        this.passthroughOnly = sampleRate <= 0 || channelCount !in 1..2 ||
            (encoding != AutoMixPcmEncoding.PCM_16BIT && encoding != AutoMixPcmEncoding.PCM_FLOAT)
        flush()
        return !passthroughOnly
    }

    fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        inputBuffer.order(ByteOrder.nativeOrder())
        val inputFrames = if (frameBytes > 0) inputBuffer.remaining() / frameBytes else 0
        if (passthroughOnly) {
            appendRaw(inputBuffer)
            emittedOutputFrames += inputFrames
            inputFramesSinceFlush += inputFrames
            return
        }
        // Before the first non-unity rate the engine is a strict pass-through. Once engaged, keep
        // running at rate 1 too so the windowed audio inside AUNewTimePitch is never skipped.
        if (engine == null) {
            val initialRate = rateAt(inputFramesSinceFlush)
            val preWarm = shouldPreWarmEngine(inputFramesSinceFlush)
            if (abs(initialRate - 1.0) < 1e-4 && !preWarm) {
                rememberHistory(inputBuffer)
                appendRaw(inputBuffer)
                emittedOutputFrames += inputFrames
                inputFramesSinceFlush += inputFrames
                return
            }
            val prefixFrames = windowLength * 7 / 8
            if (historyFrames < prefixFrames) {
                // TahoePitchWarmup: wait for 7/8 window of past audio before starting stretcher.
                rememberHistory(inputBuffer)
                appendRaw(inputBuffer)
                emittedOutputFrames += inputFrames
                inputFramesSinceFlush += inputFrames
                return
            }
        }
        val target = engine ?: run {
            val created = AutoMixTimePitch(
                sampleRate = sampleRate,
                channelCount = channelCount,
                windowLength = windowLength,
            )
            engageInputFrames = inputFramesSinceFlush
            lastMappedInputFrames = engageInputFrames.toDouble()
            lastRate = 1.0
            prime(created)
            synchronized(ledgerLock) {
                ledgerHead = 0
                ledgerSize = 0
                if (emittedOutputFrames > 0L) {
                    appendLedgerLocked(0.0, 0.0)
                }
                appendLedgerLocked(emittedOutputFrames.toDouble(), engageInputFrames.toDouble())
                engine = created
            }
            created
        }
        val frames = inputBuffer.remaining() / frameBytes
        if (frames <= 0) {
            appendRaw(inputBuffer)
            return
        }
        when (encoding) {
            AutoMixPcmEncoding.PCM_16BIT -> {
                val samples = ShortArray(frames * channelCount)
                inputBuffer.asShortBuffer().get(samples)
                inputBuffer.position(inputBuffer.position() + frames * frameBytes)
                feed(target, samples, frames, inputFramesSinceFlush)
            }
            AutoMixPcmEncoding.PCM_FLOAT -> {
                val samples = FloatArray(frames * channelCount)
                inputBuffer.asFloatBuffer().get(samples)
                inputBuffer.position(inputBuffer.position() + frames * frameBytes)
                feed(target, samples, frames, inputFramesSinceFlush)
            }
        }
        if (inputBuffer.hasRemaining()) appendRaw(inputBuffer)
        inputFramesSinceFlush += inputFrames
    }

    fun queueEndOfStream() {
        inputEnded = true
        val target = engine
        if (target != null) {
            target.finish()
            pump(target, rateAt(inputFramesSinceFlush))
        }
    }

    fun getOutput(): ByteBuffer {
        if (output.size() == 0) return AutoMixPcmEncoding.EMPTY_BUFFER
        val bytes = output.toByteArray()
        output.reset()
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes)
        buffer.flip()
        return buffer
    }

    fun isEnded(): Boolean = inputEnded && output.size() == 0

    fun setStreamContentOffsetUs(offsetUs: Long) {
        this.streamContentOffsetUs = offsetUs
    }

    fun flush(streamContentOffsetUs: Long = AutoMixPcmEncoding.TIME_UNSET) {
        synchronized(ledgerLock) {
            engine = null
            ledgerHead = 0
            ledgerSize = 0
        }
        inputEnded = false
        output.reset()
        history = ByteArray(0)
        historyFrames = 0
        primingDropFrames = 0L
        this.streamContentOffsetUs = streamContentOffsetUs
        inputFramesSinceFlush = 0L
        emittedOutputFrames = 0L
        engageInputFrames = 0L
        primedInputFrames = 0L
        lastMappedInputFrames = 0.0
        lastRate = 1.0
    }

    fun reset() {
        flush()
        sampleRate = 0
        channelCount = 0
        encoding = AutoMixPcmEncoding.INVALID
        frameBytes = 0
        passthroughOnly = false
    }

    private fun recordFrameMapping(outputFrames: Double, inputFrames: Double) {
        synchronized(ledgerLock) {
            appendLedgerLocked(outputFrames, inputFrames)
        }
    }

    private fun appendLedgerLocked(outputFrames: Double, inputFrames: Double) {
        if (ledgerSize > 0) {
            val lastSlot = (ledgerHead + ledgerSize - 1) % LEDGER_CAPACITY
            if (outputFrames <= ledgerOutputFrames[lastSlot]) {
                ledgerOutputFrames[lastSlot] = outputFrames
                ledgerInputFrames[lastSlot] = inputFrames
                return
            }
        }
        if (ledgerSize < LEDGER_CAPACITY) {
            val slot = (ledgerHead + ledgerSize) % LEDGER_CAPACITY
            ledgerOutputFrames[slot] = outputFrames
            ledgerInputFrames[slot] = inputFrames
            ledgerSize++
        } else {
            ledgerOutputFrames[ledgerHead] = outputFrames
            ledgerInputFrames[ledgerHead] = inputFrames
            ledgerHead = (ledgerHead + 1) % LEDGER_CAPACITY
        }
    }

    /** Appends PCM bytes for a raw pass-through range. */
    private fun appendRaw(buffer: ByteBuffer) {
        val remaining = buffer.remaining()
        if (remaining <= 0) return
        val bytes = ByteArray(remaining)
        buffer.get(bytes)
        output.write(bytes)
    }

    /** Keeps the last 7/8 window of pass-through PCM for the next stretch start. */
    private fun rememberHistory(buffer: ByteBuffer) {
        if (frameBytes <= 0) return
        val capacity = (windowLength * 7 / 8) * frameBytes
        if (capacity <= 0) return
        val remaining = buffer.remaining()
        if (remaining <= 0) return
        val take = min(remaining, capacity)
        val incoming = ByteArray(take)
        val source = buffer.duplicate()
        source.position(source.limit() - take)
        source.get(incoming)
        if (history.size + take <= capacity) {
            val joined = ByteArray(history.size + take)
            System.arraycopy(history, 0, joined, 0, history.size)
            System.arraycopy(incoming, 0, joined, history.size, take)
            history = joined
        } else {
            val keepFromOld = (capacity - take).coerceAtLeast(0)
            val joined = ByteArray(keepFromOld + take)
            System.arraycopy(history, history.size - keepFromOld, joined, 0, keepFromOld)
            System.arraycopy(incoming, 0, joined, keepFromOld, take)
            history = joined
        }
        historyFrames = history.size / frameBytes
    }

    /** Primes a newly created engine with the pass-through history and marks its replay for drop. */
    private fun prime(target: AutoMixTimePitch) {
        val bytes = history
        history = ByteArray(0)
        historyFrames = 0
        if (bytes.isEmpty()) {
            primedInputFrames = 0L
            return
        }
        val frames = bytes.size / frameBytes
        if (frames <= 0) {
            primedInputFrames = 0L
            return
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
        val accepted = if (encoding == AutoMixPcmEncoding.PCM_FLOAT) {
            val samples = FloatArray(frames * channelCount)
            buffer.asFloatBuffer().get(samples)
            target.queueFloat(samples, frames)
        } else {
            val samples = ShortArray(frames * channelCount)
            buffer.asShortBuffer().get(samples)
            target.queue(samples, frames)
        }
        primedInputFrames = accepted.toLong()
        primingDropFrames = accepted.toLong()
    }

    private fun feed(
        target: AutoMixTimePitch,
        samples: ShortArray,
        frames: Int,
        startFrame: Long,
    ) {
        // Target updates the rate on 512-frame hops; sample our per-deck rate plan with the same
        // granularity so a ts_rate ramp is smooth instead of stepping once per buffer.
        val chunkFrames = min(frames, 512)
        var offset = 0
        while (offset < frames) {
            val want = min(frames - offset, chunkFrames)
            val chunkRate = rateAt(startFrame + offset)
            val chunk = samples.copyOfRange(
                offset * channelCount, (offset + want) * channelCount
            )
            val accepted = target.queue(chunk, want)
            if (accepted == 0) {
                pump(target, chunkRate)
                pump(target, chunkRate)
                if (target.outputPublishedFrames > target.outputReadFrames) continue
                break
            }
            offset += accepted
            pump(target, chunkRate)
        }
        pump(target, rateAt(startFrame + frames))
    }

    private fun feed(
        target: AutoMixTimePitch,
        samples: FloatArray,
        frames: Int,
        startFrame: Long,
    ) {
        val chunkFrames = min(frames, 512)
        var offset = 0
        while (offset < frames) {
            val want = min(frames - offset, chunkFrames)
            val chunkRate = rateAt(startFrame + offset)
            val chunk = samples.copyOfRange(
                offset * channelCount, (offset + want) * channelCount
            )
            val accepted = target.queueFloat(chunk, want)
            if (accepted == 0) {
                pump(target, chunkRate)
                pump(target, chunkRate)
                if (target.outputPublishedFrames > target.outputReadFrames) continue
                break
            }
            offset += accepted
            pump(target, chunkRate)
        }
        pump(target, rateAt(startFrame + frames))
    }

    /** Runs hops and drains every available output frame into [output], recording ledger steps. */
    private fun pump(target: AutoMixTimePitch, rate: Double = speed.toDouble()) {
        var guard = 0
        while (guard++ < 100_000) {
            val hopRate = if (target.consumedFrames < primedInputFrames) 1.0 else rate
            val consumed = target.process(hopRate)
            val drained = drain(target)
            if (consumed > 0) {
                lastRate = hopRate
            }
            if (drained > 0) {
                emittedOutputFrames += drained
                val mappedInput = max(
                    lastMappedInputFrames,
                    (engageInputFrames + target.consumedFrames - primedInputFrames).toDouble(),
                )
                lastMappedInputFrames = mappedInput
                recordFrameMapping(emittedOutputFrames.toDouble(), mappedInput)
            }
            if (consumed == 0 && drained == 0) break
        }
    }

    private fun drain(target: AutoMixTimePitch): Int {
        var total = 0
        while (target.outputPublishedFrames > target.outputReadFrames) {
            val pending = target.outputPublishedFrames - target.outputReadFrames
            val want = min(pending, 4096L).toInt()
            if (encoding == AutoMixPcmEncoding.PCM_FLOAT) {
                val buffer = FloatArray(want * channelCount)
                val got = target.drain(buffer, want)
                if (got <= 0) break
                val skip = min(primingDropFrames, got.toLong()).toInt()
                primingDropFrames -= skip
                for (index in skip * channelCount until got * channelCount) {
                    putFloat(buffer[index])
                }
                total += got - skip
            } else {
                val buffer = ShortArray(want * channelCount)
                val got = target.drain16(buffer, want)
                if (got <= 0) break
                val skip = min(primingDropFrames, got.toLong()).toInt()
                primingDropFrames -= skip
                for (index in skip * channelCount until got * channelCount) {
                    putShort(buffer[index])
                }
                total += got - skip
            }
        }
        return total
    }

    /** Song position (seconds) of a source frame since the last flush. */
    private fun songSeconds(frame: Long): Double {
        val offset = if (streamContentOffsetUs == AutoMixPcmEncoding.TIME_UNSET) 0.0 else {
            streamContentOffsetUs / 1_000_000.0
        }
        return offset + frame.toDouble() / sampleRate.toDouble()
    }

    /** True when a non-unity rate step is within one window ahead, allowing transparent pre-warm. */
    private fun shouldPreWarmEngine(frame: Long): Boolean {
        if (sampleRate <= 0) return false
        val lane = state?.pitchRateLane ?: return false
        val firstNonUnity = lane.steps.firstOrNull { abs(it.rate - 1f) >= 1e-4f } ?: return false
        val song = songSeconds(frame)
        val lookAheadSec = windowLength.toDouble() / sampleRate.toDouble()
        return song >= firstNonUnity.songStartSec - lookAheadSec && song < firstNonUnity.songEndSec
    }

    /** Rate at an input frame: the deck's RateSchedule when published, else speed. */
    private fun rateAt(frame: Long): Double {
        if (sampleRate <= 0) return speed.toDouble()
        val song = songSeconds(frame)
        val currentState = state
        val lane = currentState?.pitchRateLane
        val hasLane = lane != null && lane.steps.isNotEmpty()
        val fallback = if (hasLane) currentState.pitchFallbackRate else speed
        val rate = if (hasLane) {
            autoMixTempoRate(lane, song, fallback)
        } else {
            fallback
        }
        return if (rate.isFinite() && rate > 0.2f && rate < 5f) rate.toDouble() else speed.toDouble()
    }

    /** TahoePcmStream.windowFrames: 512/1024/2048/4096/8192 by sample-rate band. */
    private fun targetWindowLength(sampleRate: Int): Int = when {
        sampleRate < 8_192 -> 512
        sampleRate < 16_384 -> 1_024
        sampleRate < 32_768 -> 2_048
        sampleRate < 65_536 -> 4_096
        else -> 8_192
    }

    private fun putFloat(value: Float) {
        val bits = java.lang.Float.floatToRawIntBits(value)
        output.write(bits and 0xFF)
        output.write(bits ushr 8 and 0xFF)
        output.write(bits ushr 16 and 0xFF)
        output.write(bits ushr 24 and 0xFF)
    }

    private fun putShort(value: Short) {
        val bits = value.toInt()
        output.write(bits and 0xFF)
        output.write(bits ushr 8 and 0xFF)
    }

    private companion object {
        const val LEDGER_CAPACITY = 2048
    }
}
