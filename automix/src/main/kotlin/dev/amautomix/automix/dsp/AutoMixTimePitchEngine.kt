package dev.amautomix.automix.dsp

import dev.amautomix.automix.bridge.autoMixTempoRate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM time-stretching engine around [AutoMixTimePitch] (ported AUNewTimePitch).
 *
 * Deliberately transparent while no tempo change has occurred: the first non-unity rate engages
 * the pitch engine after a 7/8-window warmup history, and the engine stays engaged afterwards
 * (at rate 1 the AUNewTimePitch route is transparent while preserving its window latency). The
 * next [flush] prepares a fresh engine.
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
    private var output = AutoMixPcmEncoding.EMPTY_BUFFER
    private var outputBytes = 0
    private var floats = FloatArray(0)
    private var shorts = ShortArray(0)
    private var prepared: AutoMixTimePitch? = null
    // Last 7/8 window of pass-through input, used to prime the stretcher like
    // TahoePcmProcessor.prime. Its own overlap output is dropped so the first live block starts
    // at the current song position.
    private var history = ByteArray(0)
    private var historyBuffer = AutoMixPcmEncoding.EMPTY_BUFFER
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

    /** Includes the last non-unity hop that may still be draining inside the overlap window. */
    fun hasPendingRateTail(lastNonUnityEndSec: Double): Boolean =
        isEngaged && (songSeconds(inputFramesSinceFlush) < lastNonUnityEndSec || abs(lastRate - 1.0) >= 1e-4)

    /** Algorithmic overlap at the output rate. Convert to song seconds with the rendered block rate. */
    val latencyFrames: Int get() = if (isEngaged) windowLength - windowLength / 8 else 0

    fun latencySec(blockRate: Double): Double =
        if (sampleRate > 0) latencyFrames.toDouble() / sampleRate * blockRate else 0.0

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
        if (!passthroughOnly) {
            val samples = max(4096, windowLength) * channelCount
            if (encoding == AutoMixPcmEncoding.PCM_FLOAT) floats = FloatArray(samples) else shorts = ShortArray(samples)
            history = ByteArray(windowLength * 7 / 8 * frameBytes)
            historyBuffer = ByteBuffer.wrap(history).order(ByteOrder.nativeOrder())
        }
        output = ByteBuffer.allocateDirect(8 * windowLength * frameBytes).order(ByteOrder.nativeOrder())
        prepared = null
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
            val created = checkNotNull(prepared)
            prepared = null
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
        feed(target, inputBuffer, frames)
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

    /** The returned view is valid until the next input, flush, or end-of-stream. */
    fun getOutput(): ByteBuffer {
        if (outputBytes == 0) return AutoMixPcmEncoding.EMPTY_BUFFER
        output.limit(outputBytes).position(0)
        outputBytes = 0
        return output
    }

    fun isEnded(): Boolean = inputEnded && outputBytes == 0

    private fun writable(bytes: Int): ByteBuffer {
        if (outputBytes + bytes > output.capacity()) {
            val grown = ByteBuffer.allocateDirect(max(outputBytes + bytes, output.capacity() * 2)).order(ByteOrder.nativeOrder())
            output.position(0).limit(outputBytes)
            grown.put(output)
            output = grown
        }
        return output.clear().position(outputBytes)
    }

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
        outputBytes = 0
        if (!passthroughOnly && frameBytes > 0 && prepared == null) {
            prepared = AutoMixTimePitch(sampleRate = sampleRate, channelCount = channelCount, windowLength = windowLength)
        }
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
        prepared = null
        passthroughOnly = true
        output = AutoMixPcmEncoding.EMPTY_BUFFER
        history = ByteArray(0)
        historyBuffer = AutoMixPcmEncoding.EMPTY_BUFFER
        floats = FloatArray(0)
        shorts = ShortArray(0)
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
        val bytes = buffer.remaining()
        writable(bytes).put(buffer)
        outputBytes += bytes
    }

    private fun rememberHistory(buffer: ByteBuffer) {
        val take = min(buffer.remaining(), history.size)
        val keep = min(historyFrames * frameBytes, history.size - take)
        history.copyInto(history, 0, historyFrames * frameBytes - keep, historyFrames * frameBytes)
        val pos = buffer.position()
        buffer.position(buffer.limit() - take)
        buffer.get(history, keep, take)
        buffer.position(pos)
        historyFrames = (keep + take) / frameBytes
    }

    private fun queueFrames(target: AutoMixTimePitch, source: ByteBuffer, frames: Int): Int {
        val position = source.position()
        val accepted = if (encoding == AutoMixPcmEncoding.PCM_FLOAT) {
            for (i in 0 until frames * channelCount) floats[i] = source.float
            target.queueFloat(floats, frames)
        } else {
            for (i in 0 until frames * channelCount) shorts[i] = source.short
            target.queue(shorts, frames)
        }
        source.position(position + accepted * frameBytes)
        return accepted
    }

    private fun prime(target: AutoMixTimePitch) {
        val accepted = queueFrames(target, historyBuffer.clear(), historyFrames)
        historyFrames = 0
        primedInputFrames = accepted.toLong()
        primingDropFrames = accepted.toLong()
    }

    private fun feed(target: AutoMixTimePitch, input: ByteBuffer, frames: Int) {
        var offset = 0
        while (offset < frames) {
            val chunkRate = rateAt(inputFramesSinceFlush + offset)
            val accepted = queueFrames(target, input, min(frames - offset, 512))
            pump(target, chunkRate)
            if (accepted == 0) break
            offset += accepted
        }
        pump(target, rateAt(inputFramesSinceFlush + frames))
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
            val isFloat = encoding == AutoMixPcmEncoding.PCM_FLOAT
            val got = if (isFloat) target.drain(floats, want) else target.drain16(shorts, want)
            if (got <= 0) break
            val skip = min(primingDropFrames, got.toLong()).toInt()
            primingDropFrames -= skip
            val bytes = (got - skip) * frameBytes
            val destination = writable(bytes)
            for (i in skip * channelCount until got * channelCount) {
                if (isFloat) destination.putFloat(floats[i]) else destination.putShort(shorts[i])
            }
            outputBytes += bytes
            total += got - skip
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
        var index = 0
        while (index < lane.steps.size && abs(lane.steps[index].rate - 1f) < 1e-4f) index++
        val firstNonUnity = lane.steps.getOrNull(index) ?: return false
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

    private companion object {
        const val LEDGER_CAPACITY = 2048
    }
}
