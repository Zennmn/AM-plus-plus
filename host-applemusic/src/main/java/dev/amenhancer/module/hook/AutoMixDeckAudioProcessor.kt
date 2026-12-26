package dev.amenhancer.module.hook

import dev.amautomix.automix.dsp.AutoMixEffectEngine
import dev.amautomix.automix.dsp.AutoMixEffectState
import dev.amautomix.automix.dsp.AutoMixFilterState
import dev.amautomix.automix.dsp.AutoMixPcmEncoding
import dev.amautomix.automix.dsp.AutoMixSmartPcmEngine
import dev.amautomix.automix.dsp.AutoMixSmartState
import dev.amautomix.automix.dsp.AutoMixTimePitchEngine
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Composite ExoPlayer 2 AudioProcessor for one SVAudioRendererV2 deck (16-bit PCM & Float/ALAC).
 *
 * Chains Effect/Filter -> TimePitch -> Pre-roll mute gate -> Smart 33/44 reverb while engaged,
 * and falls back to zero-copy passthrough whenever the deck is idle.
 */
internal class AutoMixDeckAudioProcessor(members: FragmentProfileMembers) : InvocationHandler {
    val proxy: Any = members.method("processorConfigure").declaringClass.let { type ->
        Proxy.newProxyInstance(type.classLoader, arrayOf(type), this)
    }
    val filterState = AutoMixFilterState()
    val effectState = AutoMixEffectState()
    val smartState = AutoMixSmartState()

    @Volatile var armed: Boolean = false
    @Volatile var muteUntilSongUs: Long = AutoMixPcmEncoding.TIME_UNSET
    @Volatile var encoding: Int = AutoMixPcmEncoding.INVALID
        private set

    val isTimePitchEngaged: Boolean get() = timePitchEngine.isEngaged
    val isAnchoredAndEntered: Boolean get() = dspEntered && anchorValid

    private val empty = members.field("processorEmpty").get(null) as ByteBuffer
    private val pcmEncodingField = members.field("pcmEncoding")
    private val pcmChannelsField = members.field("pcmChannels")
    private val pcmRateField = members.field("pcmRate")

    private val effectEngine = AutoMixEffectEngine(effectState, filterState)
    private val timePitchEngine = AutoMixTimePitchEngine(effectState)
    private val smartEngine = AutoMixSmartPcmEngine(smartState)

    private var output = empty
    private var inputEnded = false
    private var pendingRate = 0
    private var pendingChannels = 0
    private var pendingEncoding = AutoMixPcmEncoding.INVALID
    private var sampleRate = 0
    private var channels = 0
    private var frameBytes = 0

    @Volatile private var dspEntered = false
    @Volatile private var anchorValid = false
    @Volatile private var anchorRendererUs = AutoMixPcmEncoding.TIME_UNSET
    @Volatile private var anchorContentUs = AutoMixPcmEncoding.TIME_UNSET
    private var pendingRendererUs = AutoMixPcmEncoding.TIME_UNSET
    private var pendingContentUs = AutoMixPcmEncoding.TIME_UNSET
    private var timePitchOutputFrames = 0L
    private var smartWasActive = false
    private var preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES

    fun anchorIfNeeded(presentationTimeUs: Long, contentTimeUs: Long) {
        if (isUnset(presentationTimeUs) || isUnset(contentTimeUs)) return
        if (dspEntered && anchorValid) return
        // handleBuffer can initialize and flush the chain before delivering this very buffer.
        pendingRendererUs = presentationTimeUs
        pendingContentUs = contentTimeUs
    }

    private fun commitAnchor() {
        anchorRendererUs = pendingRendererUs
        anchorContentUs = pendingContentUs
        pendingRendererUs = AutoMixPcmEncoding.TIME_UNSET
        effectEngine.setStreamContentOffsetUs(anchorContentUs)
        timePitchEngine.setStreamContentOffsetUs(anchorContentUs)
        smartEngine.setStreamContentOffsetUs(anchorContentUs)
        anchorValid = true
    }

    fun correctRendererPositionUs(rawRendererPosUs: Long): Long {
        if (!timePitchEngine.isEngaged || !anchorValid || sampleRate <= 0) return rawRendererPosUs
        if (isUnset(rawRendererPosUs) || rawRendererPosUs <= anchorRendererUs) return rawRendererPosUs
        val playedOutputFrames =
            (rawRendererPosUs - anchorRendererUs).toDouble() * sampleRate.toDouble() / 1_000_000.0
        val playedInputFrames = timePitchEngine.inputFramesForOutput(playedOutputFrames)
        return anchorRendererUs + (playedInputFrames * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
    }

    fun disarm(recoverOutGain: Boolean = false) {
        armed = false
        muteUntilSongUs = AutoMixPcmEncoding.TIME_UNSET
        filterState.reset(recoverOutGain = recoverOutGain)
        effectState.reset()
        effectState.clearPitchPlan()
        smartState.clear()
    }

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
        "configure" -> args!!.single().also { format ->
            val enc = pcmEncodingField.getInt(format)
            pendingChannels = pcmChannelsField.getInt(format)
            pendingRate = pcmRateField.getInt(format)
            pendingEncoding = if (supports(enc) && pendingRate > 0 && pendingChannels > 0) {
                enc
            } else {
                AutoMixPcmEncoding.INVALID
            }
        }
        "isActive" -> pendingEncoding != AutoMixPcmEncoding.INVALID
        "queueInput" -> { queueInput(args!!.single() as ByteBuffer); null }
        "getOutput" -> getOutput()
        "queueEndOfStream" -> { queueEndOfStream(); null }
        "isEnded" -> isEnded()
        "flush" -> { flush(); null }
        "reset" -> { reset(); null }
        "equals" -> proxy === args?.firstOrNull()
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "AM++ AutoMix Deck Processor"
        else -> error("Unexpected AudioProcessor method ${method.name}")
    }

    private fun flush() {
        output = empty
        inputEnded = false
        dspEntered = false
        anchorValid = false
        anchorRendererUs = AutoMixPcmEncoding.TIME_UNSET
        anchorContentUs = AutoMixPcmEncoding.TIME_UNSET
        timePitchOutputFrames = 0L
        smartWasActive = false
        preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
        val formatChanged = sampleRate != pendingRate || channels != pendingChannels || encoding != pendingEncoding
        if (formatChanged) {
            sampleRate = pendingRate
            channels = pendingChannels
            encoding = pendingEncoding
            frameBytes = if (encoding != AutoMixPcmEncoding.INVALID) {
                channels * AutoMixPcmEncoding.sampleBytes(encoding)
            } else {
                0
            }
            if (encoding != AutoMixPcmEncoding.INVALID) {
                effectEngine.configure(sampleRate, channels, encoding)
                timePitchEngine.configure(sampleRate, channels, encoding)
                smartEngine.configure(sampleRate, channels, encoding)
            } else {
                effectEngine.reset()
                timePitchEngine.reset()
                smartEngine.reset()
            }
        } else {
            effectEngine.flush()
            timePitchEngine.flush()
            smartEngine.flush()
        }
    }

    private fun reset() {
        pendingRendererUs = AutoMixPcmEncoding.TIME_UNSET
        pendingRate = 0
        pendingChannels = 0
        pendingEncoding = AutoMixPcmEncoding.INVALID
        disarm(recoverOutGain = false)
        flush()
        sampleRate = 0
        channels = 0
        encoding = AutoMixPcmEncoding.INVALID
        frameBytes = 0
    }

    private fun queueInput(input: ByteBuffer) {
        val remaining = input.remaining()
        if (remaining == 0) return
        if (encoding == AutoMixPcmEncoding.INVALID || frameBytes <= 0 || remaining % frameBytes != 0) {
            output = input
            return
        }
        if (!shouldProcess()) {
            pendingRendererUs = AutoMixPcmEncoding.TIME_UNSET
            if (dspEntered) {
                dspEntered = false
                anchorValid = false
                anchorRendererUs = AutoMixPcmEncoding.TIME_UNSET
                anchorContentUs = AutoMixPcmEncoding.TIME_UNSET
                timePitchOutputFrames = 0L
                smartWasActive = false
                preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
                effectEngine.flush()
                timePitchEngine.flush()
                smartEngine.flush()
            }
            output = input
            return
        }
        if (!dspEntered) {
            dspEntered = true
            timePitchOutputFrames = 0L
            smartWasActive = false
            preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
        }
        if (!isUnset(pendingRendererUs)) commitAnchor()
        effectEngine.queueInput(input)
        val afterEffect = effectEngine.getOutput()
        if (afterEffect.hasRemaining()) {
            timePitchEngine.queueInput(afterEffect)
        }
        val afterPitch = timePitchEngine.getOutput()
        val blockStartOutFrame = timePitchOutputFrames
        if (afterPitch.hasRemaining()) {
            val outFrames = afterPitch.remaining() / frameBytes
            applyPreRollMuteGate(afterPitch, blockStartOutFrame, outFrames)
            timePitchOutputFrames += outFrames
        }
        if (smartState.active) {
            ensureSmartSynced(blockStartOutFrame)
            if (afterPitch.hasRemaining()) {
                smartEngine.queueInput(afterPitch)
            }
            val afterSmart = smartEngine.getOutput()
            if (afterSmart.hasRemaining()) {
                output = appendOutput(output, afterSmart)
            }
        } else {
            if (smartWasActive) {
                smartWasActive = false
                smartEngine.flush()
            }
            if (afterPitch.hasRemaining()) {
                output = appendOutput(output, afterPitch)
            }
        }
    }

    private fun queueEndOfStream() {
        inputEnded = true
        if (!dspEntered) return
        effectEngine.queueEndOfStream()
        val tailEffect = effectEngine.getOutput()
        if (tailEffect.hasRemaining()) {
            timePitchEngine.queueInput(tailEffect)
        }
        timePitchEngine.queueEndOfStream()
        val tailPitch = timePitchEngine.getOutput()
        val blockStartOutFrame = timePitchOutputFrames
        if (tailPitch.hasRemaining()) {
            val outFrames = tailPitch.remaining() / frameBytes
            applyPreRollMuteGate(tailPitch, blockStartOutFrame, outFrames)
            timePitchOutputFrames += outFrames
        }
        if (smartState.active) {
            ensureSmartSynced(blockStartOutFrame)
            if (tailPitch.hasRemaining()) {
                smartEngine.queueInput(tailPitch)
                val afterSmart = smartEngine.getOutput()
                if (afterSmart.hasRemaining()) {
                    output = appendOutput(output, afterSmart)
                }
            }
            smartEngine.queueEndOfStream()
        } else if (tailPitch.hasRemaining()) {
            output = appendOutput(output, tailPitch)
        }
    }

    private fun getOutput(): ByteBuffer {
        if (output.hasRemaining()) {
            val result = output
            output = empty
            return result
        }
        if (dspEntered && inputEnded && smartState.active && !smartState.tailFinished) {
            val tail = smartEngine.getOutput()
            if (tail.hasRemaining()) return tail
        }
        return empty
    }

    private fun isEnded(): Boolean {
        if (!inputEnded || output.hasRemaining()) return false
        if (dspEntered && smartState.active && !smartState.tailFinished) {
            return smartEngine.isEnded()
        }
        return true
    }

    private fun ensureSmartSynced(blockStartOutFrame: Long) {
        if (smartWasActive) return
        smartWasActive = true
        if (anchorValid && sampleRate > 0) {
            val mapped = timePitchEngine.inputFramesForOutput(blockStartOutFrame.toDouble())
            val songUs = anchorContentUs + (mapped * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
            smartEngine.flush(songUs)
        }
    }

    private fun applyPreRollMuteGate(buffer: ByteBuffer, blockStartOutFrame: Long, outFrames: Int) {
        val muteUntil = muteUntilSongUs
        if (isUnset(muteUntil)) {
            preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
            return
        }
        if (!anchorValid || sampleRate <= 0 || outFrames <= 0) return
        val startInputFrames = timePitchEngine.inputFramesForOutput(blockStartOutFrame.toDouble())
        val startSongUs = anchorContentUs + (startInputFrames * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
        if (startSongUs >= muteUntil && preRollFadePos >= PRE_ROLL_UNMUTE_FADE_FRAMES) return

        val endInputFrames = timePitchEngine.inputFramesForOutput((blockStartOutFrame + outFrames - 1).toDouble())
        val endSongUs = anchorContentUs + (endInputFrames * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
        val pos = buffer.position()
        val limit = buffer.limit()
        if (endSongUs < muteUntil) {
            preRollFadePos = 0
            for (index in pos until limit) buffer.put(index, 0)
            return
        }
        buffer.order(ByteOrder.nativeOrder())
        for (frame in 0 until outFrames) {
            val mapped = timePitchEngine.inputFramesForOutput((blockStartOutFrame + frame).toDouble())
            val frameSongUs = anchorContentUs + (mapped * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
            if (frameSongUs < muteUntil) {
                preRollFadePos = 0
                scaleFrame(buffer, pos + frame * frameBytes, 0f)
            } else if (preRollFadePos < PRE_ROLL_UNMUTE_FADE_FRAMES) {
                val gain = preRollFadePos.toFloat() / PRE_ROLL_UNMUTE_FADE_FRAMES.toFloat()
                scaleFrame(buffer, pos + frame * frameBytes, gain)
                preRollFadePos++
            } else {
                break
            }
        }
    }

    private fun scaleFrame(buffer: ByteBuffer, base: Int, gain: Float) {
        if (encoding == PCM_FLOAT) {
            for (ch in 0 until channels) {
                val offset = base + ch * Float.SIZE_BYTES
                buffer.putFloat(offset, if (gain == 0f) 0f else buffer.getFloat(offset) * gain)
            }
        } else {
            for (ch in 0 until channels) {
                val offset = base + ch * Short.SIZE_BYTES
                val scaled = if (gain == 0f) 0 else Math.round(buffer.getShort(offset).toFloat() * gain)
                buffer.putShort(offset, scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        }
    }

    private fun shouldProcess(): Boolean =
        armed ||
            timePitchEngine.isEngaged ||
            smartState.active ||
            smartWasActive ||
            !isUnset(muteUntilSongUs) ||
            filterState.currentSchedule() != null ||
            effectEngine.isOutGainRecovering ||
            effectState.pitchRateLane != null ||
            abs(effectState.pitchFallbackRate - 1f) >= 1e-4f ||
            !isFilterStateBypassed() ||
            !isEffectStateBypassed()

    private fun isFilterStateBypassed(): Boolean =
        filterState.lowPassHz == AutoMixFilterState.DEFAULT_LOW_PASS_HZ &&
            filterState.lowPassResonance == 0f &&
            filterState.highPassHz == AutoMixFilterState.DEFAULT_HIGH_PASS_HZ &&
            filterState.highPassResonance == 0f &&
            filterState.remixFilterAHz == 0f &&
            filterState.remixFilterBHz == 0f &&
            filterState.lowPassEnabled == null &&
            filterState.highPassEnabled == null

    private fun isEffectStateBypassed(): Boolean =
        effectState.inputGain == 1f &&
            effectState.dryGain == 1f &&
            effectState.wetGain == 0f &&
            !effectState.wetBranchEnabled &&
            effectState.remixFxEnabled != true &&
            effectState.delayDryWet == 0f &&
            !effectState.reverbOn &&
            !effectState.flangerOn &&
            !effectState.gaterOn &&
            !effectState.repeaterOn &&
            !effectState.tapeDelayOn &&
            effectState.auxReverbDryWet == 0f &&
            effectState.peakEqGainDb == 0f

    private fun appendOutput(current: ByteBuffer, incoming: ByteBuffer): ByteBuffer {
        if (!current.hasRemaining()) return incoming
        val combined = ByteBuffer.allocateDirect(current.remaining() + incoming.remaining())
            .order(ByteOrder.nativeOrder())
        combined.put(current)
        combined.put(incoming)
        combined.flip()
        return combined
    }

    companion object {
        const val PCM_16BIT: Int = AutoMixPcmEncoding.PCM_16BIT
        const val PCM_FLOAT: Int = AutoMixPcmEncoding.PCM_FLOAT

        /** ExoPlayer 2 C.TIME_UNSET (Long.MIN_VALUE + 1). */
        const val EXO_TIME_UNSET: Long = Long.MIN_VALUE + 1L

        private const val PRE_ROLL_UNMUTE_FADE_FRAMES = 64

        fun supports(encoding: Int?): Boolean = encoding == PCM_16BIT || encoding == PCM_FLOAT

        fun isUnset(timeUs: Long): Boolean =
            timeUs == EXO_TIME_UNSET || timeUs == AutoMixPcmEncoding.TIME_UNSET
    }
}
