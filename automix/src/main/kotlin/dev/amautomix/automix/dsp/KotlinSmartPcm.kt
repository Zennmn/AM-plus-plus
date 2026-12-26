package dev.amautomix.automix.dsp

import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Common surface used by [AutoMixSmartPcmEngine] for the
 * pure-Kotlin SmartPcm engine. */
interface SmartPcmEffect {
    fun process(pcm: ByteBuffer, frames: Int, sampleBytes: Int, songFrame: Long): Boolean
    fun processedThroughFrame(): Long
    fun startFrame(): Long
    fun tailEndFrame(): Long
    fun tailFinished(): Boolean
    fun reset()
}

/**
 * Pure-Kotlin Smart 33/44 outgoing engine, always used by `AutoMixSmartPcmEngine`.
 *
 * The beta34 table extraction (agent-notes/andmix-tables.*, scripts/extract-andmix-tables.py) shows
 * that styles 33 and 44 use the same outgoing reverb parameters: high decay 6 s, low decay 5 s,
 * minimum delay 0.9 s, maximum delay 0.05 s, dry/wet 100 %, gain 1 dB, seed 1, and the return/wet
 * gain 1. Their only outgoing animation is the send gain 0 -> 0.75 over the first 2 s of the
 * outgoing region. The engine renders 128-frame blocks on the song clock and, after effectEnd,
 * emits the natural reverb tail for 6.5 s (max decay 6 s + 0.5 s safety margin).
 *
 * Target smoke.c confirms these are zero-length steps at the outgoing region start, not ramps:
 * at 17.499 the sample still has minimumDelay .008 / wet 0 / return 0; at 17.5 it is high 6 /
 * low 5 / min .9 / wet 100 / send 0 / return 1 (the automation table stores first=.001 etc., but
 * the audible block at start+1e-6 uses the step's end values). Only send_gain ramps: .375 at
 * start+1 s and .75 at start+2 s. The reverb therefore keeps the fixed post-step parameter set
 * below; the send ramp is evaluated in the block render.
 *
 * The reverb/return math is shared with [AutoMixSmartReverbReturn], the port of
 * `smart_reverb_return.c`; this class adds the target's dynamic send ramp, effect boundaries and
 * post-EOF tail drain. The Smart C path has no ring-write clamp (clampRingWrite = false) and no
 * randomize knob (fixed seed-1 jitter). All PCM stays on the audio thread and uses preallocated
 * 128-frame buffers.
 */
class KotlinSmartPcm(
    style: Int,
    sampleRate: Int,
    private val outgoingStart: Double,
    private val outgoingEnd: Double,
    incomingStart: Double,
    incomingEnd: Double,
) : SmartPcmEffect {
    private val rate = sampleRate.toDouble()
    private val regionStart = max(0.0, outgoingStart)
    private val regionEnd = max(outgoingEnd, regionStart)
    private val startFrameValue = ceil(regionStart * rate).toLong()
    private val endFrameValue = ceil(regionEnd * rate).toLong()
    // max decay endpoint (6 s) + 0.5 s safety margin; capped at 8 s.
    private val tailEndFrameValue = endFrameValue + ceil(6.5 * rate).toLong()
    private val dryOutgoing = style != 33 && style != 44

    private val reverb = AutoMixSmartReverbReturn(rate)
    private val sample = AutoMixSmartReverbSample(
        reverb = AutoMixSmartReverbDefaults(
            wetPercent = 100.0f,
            gainDb = 1.0f,
            minimumDelay = 0.9f,
            maximumDelay = 0.05f,
            lowDecay = 5.0f,
            highDecay = 6.0f,
            seed = 1.0f,
            sendGain = 0.75f,
            returnGain = 1.0f,
        ),
        sendGain = 0.75f,
        returnGain = 1.0f,
    )

    private var nextEffectFrame = -1L
    private var nextWarmFrame = -1L
    private var preRegionSeen = false
    private var tailEntered = false
    private var tailFinished = false

    /** Diagnostic: the fixed Smart 33/44 post-step reverb parameters. */
    val currentReverbSample: AutoMixSmartReverbSample get() = sample

    /** Diagnostic: current ring lengths in frames (target min .9 / max .05 at the sample rate). */
    val reverbDelayFrames: IntArray get() = reverb.reverbDelayFrames

    // 128-frame block scratch: input/dry/send/output are planar stereo.
    private val inputLeft = FloatArray(BLOCK_FRAMES)
    private val inputRight = FloatArray(BLOCK_FRAMES)
    private val dryLeft = FloatArray(BLOCK_FRAMES)
    private val dryRight = FloatArray(BLOCK_FRAMES)
    private val outLeft = FloatArray(BLOCK_FRAMES)
    private val outRight = FloatArray(BLOCK_FRAMES)
    private val zeros = FloatArray(BLOCK_FRAMES)

    init {
        require(sampleRate in 8000..192000) { "Invalid Smart PCM sample rate" }
        require(regionStart.isFinite() && regionEnd.isFinite() && regionEnd > regionStart) {
            "Invalid Smart PCM outgoing region"
        }
        require(incomingStart.isFinite() && incomingEnd.isFinite()) { "Invalid Smart PCM incoming region" }
    }

    override fun startFrame(): Long = startFrameValue
    override fun tailEndFrame(): Long = tailEndFrameValue
    override fun processedThroughFrame(): Long = nextEffectFrame
    override fun tailFinished(): Boolean = tailFinished

    /**
     * Target Smart 33/44 send automation: linear 0 -> 0.75 from the outgoing region start
     * over min(2 s, region length) (smart_automations send row ramp_end at offset 2.0 s,
     * clamped to the effect window). 0 at the start, 0.375 at +1 s, 0.75 at +2 s.
     */
    internal fun sendGainAt(songTime: Double): Float {
        val sendEnd = min(regionStart + SEND_RAMP_SECONDS, regionEnd)
        return AppleAutomationRamp.value(
            0.0, SEND_GAIN_END,
            regionStart, sendEnd, AppleAutomationRamp.LINEAR, songTime,
        ).toFloat()
    }

    override fun reset() {
        reverb.reset()
        nextEffectFrame = -1L
        nextWarmFrame = -1L
        preRegionSeen = false
        tailEntered = false
        tailFinished = false
        zeros.fill(0f)
    }

    override fun process(pcm: ByteBuffer, frames: Int, sampleBytes: Int, songFrame: Long): Boolean {
        if (pcm.isReadOnly || (sampleBytes != 2 && sampleBytes != 4) || frames < 0 || songFrame < 0 ||
            songFrame > Long.MAX_VALUE - frames || frames * 2 * sampleBytes > pcm.remaining()
        ) return false
        if (dryOutgoing) return true

        val bufferEnd = songFrame + frames
        if (bufferEnd > tailEndFrameValue) {
            val frameBytes = 2 * sampleBytes
            val firstSilent = (tailEndFrameValue - songFrame).coerceAtLeast(0L).toInt()
            for (i in firstSilent * frameBytes until frames * frameBytes) pcm.put(pcm.position() + i, 0)
            if (songFrame >= tailEndFrameValue) {
                tailFinished = true
                return true
            }
        }
        if (songFrame < startFrameValue && nextEffectFrame < 0) {
            preRegionSeen = true
            val warmEnd = min(bufferEnd, startFrameValue)
            val warmStart = max(max(songFrame, startFrameValue - WARMUP_FRAMES), nextWarmFrame)
            if (warmStart < warmEnd) {
                warmInputFilters(pcm, warmStart, warmEnd, songFrame, sampleBytes)
                nextWarmFrame = warmEnd
            }
        }

        var first = max(songFrame, startFrameValue)
        val end = min(bufferEnd, tailEndFrameValue)
        if (first >= end) return true
        if (nextEffectFrame >= 0) {
            if (nextEffectFrame >= end) return true
            if (first < nextEffectFrame) first = nextEffectFrame
        }
        val skip = (first - songFrame).toInt()
        val offset = pcm.position() + skip * 2 * sampleBytes
        var position = first
        while (position < end) {
            var count = min(BLOCK_FRAMES.toLong(), end - position).toInt()
            val tail = position >= endFrameValue
            if (!tail && position + count > endFrameValue) count = (endFrameValue - position).toInt()
            val time = position / rate
            if (tail) {
                zeros.fill(0f, 0, count)
                if (!reverb.processReturn(
                        sample,
                        zeros, zeros, zeros, zeros, outLeft, outRight, count,
                    )
                ) return false
            } else {
                decode(pcm, offset + (position - first).toInt() * 2 * sampleBytes, count, sampleBytes)
                if (!reverb.process(
                        sample = sample,
                        inputLeft = inputLeft,
                        inputRight = inputRight,
                        outputLeft = outLeft,
                        outputRight = outRight,
                        frames = count,
                        songTime = time,
                        sendGainAt = { t -> sendGainAt(t) },
                        dryLeftOut = dryLeft,
                        dryRightOut = dryRight,
                    )
                ) return false
                if (preRegionSeen && position - startFrameValue < DRY_CROSSFADE_FRAMES) {
                    for (index in 0 until count) {
                        val fadeIndex = (position + index) - startFrameValue
                        if (fadeIndex >= DRY_CROSSFADE_FRAMES) break
                        if (fadeIndex >= 0) {
                            val rawWeight = 1.0f - fadeIndex.toFloat() / DRY_CROSSFADE_FRAMES.toFloat()
                            outLeft[index] += (inputLeft[index] - dryLeft[index]) * rawWeight
                            outRight[index] += (inputRight[index] - dryRight[index]) * rawWeight
                        }
                    }
                }
            }
            encode(pcm, offset + (position - first).toInt() * 2 * sampleBytes, count, sampleBytes)
            position += count
        }
        nextEffectFrame = end
        if (end > endFrameValue) tailEntered = true
        if (end >= tailEndFrameValue) tailFinished = true
        return true
    }

    private fun warmInputFilters(
        pcm: ByteBuffer,
        warmStart: Long,
        warmEnd: Long,
        songFrame: Long,
        sampleBytes: Int,
    ) {
        val baseOffset = pcm.position() + (warmStart - songFrame).toInt() * 2 * sampleBytes
        var position = warmStart
        while (position < warmEnd) {
            val count = min(BLOCK_FRAMES.toLong(), warmEnd - position).toInt()
            decode(pcm, baseOffset + (position - warmStart).toInt() * 2 * sampleBytes, count, sampleBytes)
            reverb.warmInputFilters(inputLeft, inputRight, dryLeft, dryRight, count)
            position += count
        }
    }

    private fun decode(pcm: ByteBuffer, start: Int, frames: Int, sampleBytes: Int) {
        if (sampleBytes == 2) {
            var index = start
            for (frame in 0 until frames) {
                inputLeft[frame] = pcm.getShort(index) / 32768.0f
                inputRight[frame] = pcm.getShort(index + 2) / 32768.0f
                index += 4
            }
        } else {
            var index = start
            for (frame in 0 until frames) {
                inputLeft[frame] = pcm.getFloat(index)
                inputRight[frame] = pcm.getFloat(index + 4)
                index += 8
            }
        }
    }

    private fun encode(pcm: ByteBuffer, start: Int, frames: Int, sampleBytes: Int) {
        if (sampleBytes == 2) {
            var index = start
            for (frame in 0 until frames) {
                pcm.putShort(index, (outLeft[frame].coerceIn(-1f, 1f) * 32767.0f).toInt().toShort())
                pcm.putShort(index + 2, (outRight[frame].coerceIn(-1f, 1f) * 32767.0f).toInt().toShort())
                index += 4
            }
        } else {
            var index = start
            for (frame in 0 until frames) {
                pcm.putFloat(index, outLeft[frame])
                pcm.putFloat(index + 4, outRight[frame])
                index += 8
            }
        }
    }

    private companion object {
        const val BLOCK_FRAMES = 128
        const val WARMUP_FRAMES = 4096L
        const val DRY_CROSSFADE_FRAMES = 64
        const val SEND_RAMP_SECONDS = 2.0
        const val SEND_GAIN_END = 0.75
    }
}
