package dev.amenhancer.module.hook

import dev.amautomix.automix.bridge.CupertinoAutoMixDecision
import dev.amautomix.automix.bridge.CupertinoAutoMixSource
import dev.amautomix.automix.dsp.AutoMixEffectEngine
import dev.amautomix.automix.dsp.AutoMixEffectState
import dev.amautomix.automix.dsp.AutoMixFilterState
import dev.amautomix.automix.dsp.AutoMixPcmEncoding
import dev.amautomix.automix.dsp.AutoMixSmartPcmEngine
import dev.amautomix.automix.dsp.AutoMixSmartState
import dev.amautomix.automix.dsp.AutoMixTimePitchEngine
import dev.amautomix.automix.dsp.Core27StereoDsp
import dev.amautomix.automix.planner.PlannerCore
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Composite ExoPlayer 2 AudioProcessor for one SVAudioRendererV2 deck (16-bit PCM & Float/ALAC).
 *
 * Core 27 Beat applies its graph after TimePitch. Other plans retain the pre-pitch Effect/Filter,
 * pre-roll gate and Smart reverb. Idle decks pass through without copying.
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
    val hasClockCorrection: Boolean
        get() = timePitchEngine.isEngaged || appliedAlignFrames != 0L || pendingAlignFrames.get() != 0L
    val isAnchoredAndEntered: Boolean get() = dspEntered && anchorValid

    @Volatile var entranceOutFrame: Long = ENTRANCE_UNSET
        private set
    @Volatile var emittedOutputFramesSinceFlush: Long = 0L
        private set
    @Volatile var appliedAlignFrames: Long = 0L
        private set

    private val empty = members.field("processorEmpty").get(null) as ByteBuffer
    private val pcmEncodingField = members.field("pcmEncoding")
    private val pcmChannelsField = members.field("pcmChannels")
    private val pcmRateField = members.field("pcmRate")

    private val effectEngine = AutoMixEffectEngine(effectState, filterState)
    private val timePitchEngine = AutoMixTimePitchEngine(effectState)
    private val smartEngine = AutoMixSmartPcmEngine(smartState)

    private var postDecision: CupertinoAutoMixDecision? = null
    private var outgoing = false
    private var armedDecision: CupertinoAutoMixDecision? = null
    private var armedOutgoing = false
    @Volatile private var entranceTargetSongSec = Double.NaN
    private var stereoDsp: Core27StereoDsp? = null
    @Volatile private var appliedStereoDsp: Core27StereoDsp? = null
    @Volatile private var pitchTailEndSec = Double.NaN
    private val stereo = FloatArray(64 * 2)
    private var bypassedFrames = 0L
    private var pitchCopy = empty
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
    private var emittedFramesAtAnchor = 0L
    private val pendingAlignFrames = AtomicLong(0L)
    @Volatile private var alignAtEmittedSinceAnchor = -1L
    private var alignFadePos = ALIGN_FADE_FRAMES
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

    fun schedulePlayoutAlignFrames(frames: Long) {
        if (frames == 0L) return
        pendingAlignFrames.addAndGet(frames)
    }

    private fun commitAnchor() {
        anchorRendererUs = pendingRendererUs
        anchorContentUs = pendingContentUs
        pendingRendererUs = AutoMixPcmEncoding.TIME_UNSET
        emittedFramesAtAnchor = emittedOutputFramesSinceFlush
        effectEngine.setStreamContentOffsetUs(anchorContentUs)
        timePitchEngine.setStreamContentOffsetUs(anchorContentUs)
        smartEngine.setStreamContentOffsetUs(anchorContentUs)
        anchorValid = true
    }

    fun correctRendererPositionUs(rawRendererPosUs: Long): Long {
        if (!hasClockCorrection || !anchorValid || sampleRate <= 0) return rawRendererPosUs
        if (isUnset(rawRendererPosUs) || rawRendererPosUs < anchorRendererUs) return rawRendererPosUs
        val sr = sampleRate.toDouble()
        val playedOutputFrames = (rawRendererPosUs - anchorRendererUs).toDouble() * sr / 1_000_000.0
        val align = appliedAlignFrames
        val cut = alignAtEmittedSinceAnchor.toDouble()
        val effectiveOutputFrames = when {
            align == 0L || cut < 0.0 || playedOutputFrames < cut -> playedOutputFrames
            align > 0L -> playedOutputFrames + align.toDouble()
            else -> {
                val pad = -align.toDouble()
                if (playedOutputFrames < cut + pad) cut else playedOutputFrames - pad
            }
        }
        val playedInputFrames = timePitchEngine.inputFramesForOutput(effectiveOutputFrames)
        return anchorRendererUs + (playedInputFrames * 1_000_000.0 / sr).roundToLong()
    }

    val postPitch: Boolean get() = postDecision != null
    val multichannel: Boolean get() = channels > 2
    val controlsOutGain: Boolean
        get() {
            if (!armed || !dspEntered || multichannel) return false
            if (!postPitch) return effectEngine.appliesScheduledOutGain
            val applied = appliedStereoDsp
            return anchorValid && applied?.hasOutGain == true && applied === stereoDsp
        }
    val hasIncomingPitchTail: Boolean get() = pitchTailEndSec.isFinite()

    fun arm(decision: CupertinoAutoMixDecision, outgoing: Boolean) {
        pitchTailEndSec = Double.NaN
        armed = true
        val plan = decision.plan
        val lane = if (outgoing) plan.outgoingRateLane else plan.incomingRateLane
        effectState.publishPitchPlan(lane, if (outgoing) 1f else plan.incomingStartRate)
        if (decision !== armedDecision || armedOutgoing != outgoing) {
            armedDecision = decision
            armedOutgoing = outgoing
            entranceTargetSongSec = if (decision.source == CupertinoAutoMixSource.BeatMatched) {
                if (outgoing) plan.incomingTriggerSongSec else plan.incomingStartMs / 1_000.0
            } else {
                Double.NaN
            }
            entranceOutFrame = ENTRANCE_UNSET
        }
        if (decision === postDecision && this.outgoing == outgoing) return
        clearStereoDsp()
        if (decision.core == PlannerCore.CORE27 && decision.source == CupertinoAutoMixSource.BeatMatched) {
            this.outgoing = outgoing
            postDecision = decision
            prepareStereoDsp()
        }
    }

    private fun prepareStereoDsp() {
        // B can be armed before its renderer has negotiated the sink format.
        if (channels in 1..2 && supports(encoding)) {
            stereoDsp = postDecision?.createStereoDsp(sampleRate, outgoing)
        }
    }

    private fun clearStereoDsp() {
        appliedStereoDsp = null
        stereoDsp?.reset()
        stereoDsp = null
        postDecision = null
        // B can stay engaged at unity until the next mix. Keep the legacy filter's input
        // clock aligned if that next mix uses the pre-pitch chain.
        if (bypassedFrames > 0 && anchorValid) {
            effectEngine.setStreamContentOffsetUs(anchorContentUs + bypassedFrames * 1_000_000L / sampleRate)
        }
    }

    fun disarm(recoverOutGain: Boolean = false) {
        clearPitchPlan()
        disarmEffects(recoverOutGain)
    }

    fun finishIncomingTransition() {
        val end = effectState.pitchRateLane?.steps?.lastOrNull { abs(it.rate - 1f) >= 1e-4f }?.songEndSec
        effectState.updatePitchFallback(1f)
        if (end != null && end.isFinite() && timePitchEngine.hasPendingRateTail(end)) {
            pitchTailEndSec = end
        } else {
            clearPitchPlan()
        }
        disarmEffects(recoverOutGain = false)
    }

    private fun clearPitchPlan() {
        pitchTailEndSec = Double.NaN
        effectState.clearPitchPlan()
    }

    private fun disarmEffects(recoverOutGain: Boolean) {
        clearStereoDsp()
        armed = false
        armedDecision = null
        armedOutgoing = false
        entranceTargetSongSec = Double.NaN
        entranceOutFrame = ENTRANCE_UNSET
        pendingAlignFrames.set(0L)
        muteUntilSongUs = AutoMixPcmEncoding.TIME_UNSET
        filterState.reset(recoverOutGain = recoverOutGain)
        effectState.reset()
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
        if (hasIncomingPitchTail) clearPitchPlan()
        output = empty
        inputEnded = false
        dspEntered = false
        anchorValid = false
        anchorRendererUs = AutoMixPcmEncoding.TIME_UNSET
        anchorContentUs = AutoMixPcmEncoding.TIME_UNSET
        entranceOutFrame = ENTRANCE_UNSET
        emittedOutputFramesSinceFlush = 0L
        emittedFramesAtAnchor = 0L
        pendingAlignFrames.set(0L)
        appliedAlignFrames = 0L
        alignAtEmittedSinceAnchor = -1L
        alignFadePos = ALIGN_FADE_FRAMES
        timePitchOutputFrames = 0L
        bypassedFrames = 0L
        smartWasActive = false
        preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
        val formatChanged = sampleRate != pendingRate || channels != pendingChannels || encoding != pendingEncoding
        // Drop the old graph at a stream boundary, but keep an armed recipe across sink setup.
        appliedStereoDsp = null
        stereoDsp?.reset()
        stereoDsp = null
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
                pitchCopy = ByteBuffer.allocateDirect(8192 * frameBytes).order(ByteOrder.nativeOrder())
            } else {
                effectEngine.reset()
                timePitchEngine.reset()
                smartEngine.reset()
                pitchCopy = empty
            }
        } else {
            effectEngine.flush()
            timePitchEngine.flush()
            smartEngine.flush()
        }
        prepareStereoDsp()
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
        if (!shouldProcess() || (postPitch && multichannel)) {
            pendingRendererUs = AutoMixPcmEncoding.TIME_UNSET
            if (dspEntered) {
                dspEntered = false
                anchorValid = false
                anchorRendererUs = AutoMixPcmEncoding.TIME_UNSET
                anchorContentUs = AutoMixPcmEncoding.TIME_UNSET
                emittedFramesAtAnchor = 0L
                alignAtEmittedSinceAnchor = -1L
                alignFadePos = ALIGN_FADE_FRAMES
                timePitchOutputFrames = 0L
                smartWasActive = false
                preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
                effectEngine.flush()
                timePitchEngine.flush()
                smartEngine.flush()
            }
            emittedOutputFramesSinceFlush += remaining / frameBytes
            output = input
            return
        }
        if (!dspEntered) {
            dspEntered = true
            timePitchOutputFrames = 0L
            bypassedFrames = 0L
            smartWasActive = false
            preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
        }
        if (!isUnset(pendingRendererUs)) commitAnchor()
        if (postPitch) {
            bypassedFrames += remaining / frameBytes
            timePitchEngine.queueInput(input)
        } else {
            effectEngine.queueInput(input)
            timePitchEngine.queueInput(effectEngine.getOutput())
        }
        drainPitch()
        val tailEnd = pitchTailEndSec
        if (tailEnd.isFinite() && !timePitchEngine.hasPendingRateTail(tailEnd)) clearPitchPlan()
    }

    private fun queueEndOfStream() {
        inputEnded = true
        if (!dspEntered) return
        if (!postPitch) {
            effectEngine.queueEndOfStream()
            timePitchEngine.queueInput(effectEngine.getOutput())
        }
        timePitchEngine.queueEndOfStream()
        drainPitch()
        if (hasIncomingPitchTail) clearPitchPlan()
        if (smartState.active) smartEngine.queueEndOfStream()
    }

    private fun drainPitch() {
        val buffer = timePitchEngine.getOutput()
        val blockStart = timePitchOutputFrames
        var padFrames = 0L
        if (buffer.hasRemaining()) {
            val frames = buffer.remaining() / frameBytes
            val dsp = stereoDsp
            if (dsp != null && anchorValid) {
                applyStereoDsp(dsp, buffer, blockStart, frames)
            }
            applyPreRollMuteGate(buffer, blockStart, frames)
            captureEntranceOutFrame(blockStart, frames)
            timePitchOutputFrames += frames
            padFrames = applyPlayoutAlignment(buffer, frames)
        }
        if (smartState.active) {
            ensureSmartSynced(blockStart)
            if (buffer.hasRemaining()) smartEngine.queueInput(buffer)
            val afterSmart = smartEngine.getOutput()
            if (afterSmart.hasRemaining()) {
                emittedOutputFramesSinceFlush += afterSmart.remaining() / frameBytes
                output = appendOutput(output, afterSmart)
            }
            return
        }
        if (smartWasActive) {
            smartWasActive = false
            smartEngine.flush()
        }
        if (padFrames > 0L) {
            emitPaddedOutput(padFrames, buffer)
            return
        }
        if (!buffer.hasRemaining()) return
        val outFrames = buffer.remaining() / frameBytes
        // TimePitch reuses its view on the next input or EOS. The sink owns a separate buffer.
        if (output.hasRemaining()) {
            output = appendOutput(output, buffer)
        } else {
            if (pitchCopy.capacity() < buffer.remaining()) {
                pitchCopy = ByteBuffer.allocateDirect(buffer.remaining()).order(ByteOrder.nativeOrder())
            }
            pitchCopy.clear()
            pitchCopy.put(buffer)
            pitchCopy.flip()
            output = pitchCopy
        }
        emittedOutputFramesSinceFlush += outFrames
    }

    private fun captureEntranceOutFrame(blockStart: Long, frames: Int) {
        if (entranceOutFrame != ENTRANCE_UNSET) return
        val targetSec = entranceTargetSongSec
        if (!targetSec.isFinite() || !anchorValid || sampleRate <= 0 || frames <= 0) return
        val sr = sampleRate.toDouble()
        val startInput = timePitchEngine.inputFramesForOutput(blockStart.toDouble())
        val endInput = timePitchEngine.inputFramesForOutput((blockStart + frames).toDouble())
        val startSongSec = anchorContentUs / 1_000_000.0 + startInput / sr
        val endSongSec = anchorContentUs / 1_000_000.0 + endInput / sr
        if (endSongSec < targetSec) return
        val blockOutStart = emittedOutputFramesSinceFlush
        if (startSongSec > targetSec) {
            val slope = (endInput - startInput) / frames.toDouble()
            val blockRate = if (slope > 0.1 && slope < 4.0) slope else 1.0
            entranceOutFrame = blockOutStart - ((startSongSec - targetSec) * sr / blockRate).roundToLong()
        } else {
            val span = endSongSec - startSongSec
            val frac = if (span > 1e-9) ((targetSec - startSongSec) / span).coerceIn(0.0, 1.0) else 0.0
            entranceOutFrame = blockOutStart + (frac * frames).roundToLong()
        }
    }

    private fun applyPlayoutAlignment(buffer: ByteBuffer, frames: Int): Long {
        val rem = pendingAlignFrames.get()
        if (rem > 0L) {
            if (alignAtEmittedSinceAnchor < 0L) {
                alignAtEmittedSinceAnchor = emittedOutputFramesSinceFlush - emittedFramesAtAnchor
            }
            val drop = minOf(rem, frames.toLong()).toInt()
            buffer.position(buffer.position() + drop * frameBytes)
            pendingAlignFrames.addAndGet(-drop.toLong())
            appliedAlignFrames += drop
            alignFadePos = 0
            if (buffer.hasRemaining()) applyAlignFadeIn(buffer)
            return 0L
        }
        if (rem < 0L) {
            if (alignAtEmittedSinceAnchor < 0L) {
                alignAtEmittedSinceAnchor = emittedOutputFramesSinceFlush - emittedFramesAtAnchor
            }
            val pad = -rem
            pendingAlignFrames.addAndGet(pad)
            appliedAlignFrames -= pad
            return pad
        }
        if (alignFadePos < ALIGN_FADE_FRAMES) applyAlignFadeIn(buffer)
        return 0L
    }

    private fun applyAlignFadeIn(buffer: ByteBuffer) {
        val pos = buffer.position()
        val availableFrames = buffer.remaining() / frameBytes
        val count = minOf(availableFrames, ALIGN_FADE_FRAMES - alignFadePos)
        if (count <= 0) return
        buffer.order(ByteOrder.nativeOrder())
        for (frame in 0 until count) {
            val gain = alignFadePos.toFloat() / ALIGN_FADE_FRAMES.toFloat()
            scaleFrame(buffer, pos + frame * frameBytes, gain)
            alignFadePos++
        }
    }

    private fun emitPaddedOutput(padFrames: Long, buffer: ByteBuffer) {
        val bufferFrames = buffer.remaining() / frameBytes
        val padBytes = (padFrames * frameBytes).toInt()
        val combined = ByteBuffer.allocateDirect(output.remaining() + padBytes + buffer.remaining())
            .order(ByteOrder.nativeOrder())
        if (output.hasRemaining()) combined.put(output)
        combined.position(combined.position() + padBytes)
        combined.put(buffer)
        combined.flip()
        output = combined
        emittedOutputFramesSinceFlush += padFrames + bufferFrames
    }

    private fun applyStereoDsp(dsp: Core27StereoDsp, buffer: ByteBuffer, blockStart: Long, frames: Int) {
        val plan = postDecision!!.plan
        val start = (if (outgoing) plan.outgoingStartMs else plan.incomingStartMs) / 1_000.0
        val span = if (outgoing) plan.outgoingSpanMs else plan.incomingSpanMs
        val end = start + (if (span > 0) span else plan.durationMs) / 1_000.0
        val inputFrame = timePitchEngine.inputFramesForOutput(blockStart.toDouble())
        val slope = timePitchEngine.inputFramesForOutput(blockStart + 1.0) - inputFrame
        val blockRate = if (slope > 0.1 && slope < 4.0) slope else 1.0
        val renderedSong = (anchorContentUs / 1_000_000.0 + inputFrame / sampleRate).coerceAtLeast(0.0)
        val step = blockRate / sampleRate
        if (renderedSong + frames * step < start) return
        if (renderedSong > end) {
            if (outgoing && plan.outGainInDsp) {
                // Keep outgoing deck silent past region end while AudioTrack drains ahead of tick().
                val limit = buffer.position() + frames * frameBytes
                for (i in buffer.position() until limit) buffer.put(i, 0)
                if (appliedStereoDsp !== dsp) appliedStereoDsp = dsp
            }
            return
        }

        val sampleBytes = frameBytes / channels
        var first = 0
        while (first < frames) {
            val count = minOf(64, frames - first)
            var offset = buffer.position() + first * frameBytes
            for (i in 0 until count) {
                val left = sample(buffer, offset)
                stereo[2 * i] = left
                stereo[2 * i + 1] = if (channels == 2) sample(buffer, offset + sampleBytes) else left
                offset += frameBytes
            }
            dsp.processStereo(stereo, 0, count, renderedSong + first * step, blockRate)
            offset = buffer.position() + first * frameBytes
            for (i in 0 until count) {
                val left = stereo[2 * i]
                val right = stereo[2 * i + 1]
                if (channels == 2) {
                    writeSample(buffer, offset, left)
                    writeSample(buffer, offset + sampleBytes, right)
                } else {
                    writeSample(buffer, offset, (left + right) * 0.5f)
                }
                offset += frameBytes
            }
            first += count
        }
        if (appliedStereoDsp !== dsp) appliedStereoDsp = dsp
    }

    private fun sample(buffer: ByteBuffer, offset: Int) =
        if (encoding == PCM_FLOAT) buffer.getFloat(offset) else buffer.getShort(offset) / 32768f

    private fun writeSample(buffer: ByteBuffer, offset: Int, sample: Float) {
        if (encoding == PCM_FLOAT) buffer.putFloat(offset, sample)
        else buffer.putShort(offset, Math.round(sample * 32768f).coerceIn(-32768, 32767).toShort())
    }

    private fun getOutput(): ByteBuffer {
        if (output.hasRemaining()) {
            val result = output
            output = empty
            return result
        }
        if (dspEntered && inputEnded && smartState.active && !smartState.tailFinished) {
            val tail = smartEngine.getOutput()
            if (tail.hasRemaining()) {
                if (frameBytes > 0) emittedOutputFramesSinceFlush += tail.remaining() / frameBytes
                return tail
            }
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
        val entry = muteUntilSongUs
        if (isUnset(entry)) {
            preRollFadePos = PRE_ROLL_UNMUTE_FADE_FRAMES
            return
        }
        if (!anchorValid || sampleRate <= 0 || outFrames <= 0) return
        val startInputFrames = timePitchEngine.inputFramesForOutput(blockStartOutFrame.toDouble())
        val startSongUs = anchorContentUs + (startInputFrames * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
        if (startSongUs >= entry && preRollFadePos >= PRE_ROLL_UNMUTE_FADE_FRAMES) return

        val endInputFrames = timePitchEngine.inputFramesForOutput((blockStartOutFrame + outFrames - 1).toDouble())
        val endSongUs = anchorContentUs + (endInputFrames * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
        val pos = buffer.position()
        val limit = buffer.limit()
        if (endSongUs < entry) {
            preRollFadePos = 0
            for (index in pos until limit) buffer.put(index, 0)
            return
        }
        buffer.order(ByteOrder.nativeOrder())
        for (frame in 0 until outFrames) {
            val mapped = timePitchEngine.inputFramesForOutput((blockStartOutFrame + frame).toDouble())
            val frameSongUs = anchorContentUs + (mapped * 1_000_000.0 / sampleRate.toDouble()).roundToLong()
            if (frameSongUs < entry) {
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
            appliedAlignFrames != 0L ||
            pendingAlignFrames.get() != 0L ||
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

        /** Sentinel indicating entrance frame has not yet been captured (allows valid negative offsets). */
        const val ENTRANCE_UNSET: Long = Long.MIN_VALUE

        private const val PRE_ROLL_UNMUTE_FADE_FRAMES = 64
        private const val ALIGN_FADE_FRAMES = 64

        fun supports(encoding: Int?): Boolean = encoding == PCM_16BIT || encoding == PCM_FLOAT

        fun isUnset(timeUs: Long): Boolean =
            timeUs == EXO_TIME_UNSET || timeUs == AutoMixPcmEncoding.TIME_UNSET
    }
}
