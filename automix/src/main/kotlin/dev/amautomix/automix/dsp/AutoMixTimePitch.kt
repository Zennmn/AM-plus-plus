package dev.amautomix.automix.dsp

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * AUNewTimePitch (Apple's time-stretch/pitch-shift audio unit) ported from And-Mix's reference
 * reconstruction in And-Mix/stage2/apple-schedule/new_time_pitch_*.c (the FFT, phase-lock and
 * rendering loops were lifted from the CoreAudio 25A354 arm64e image; the stream/output/timing
 * glue is a native re-implementation of the same unit).
 *
 * Geometry (all from the C):
 *  - window = 2048 default (power of two 256..8192, MAX_WINDOW), 50% Hann,
 *    window[i] = 0.5 - 0.5*cos(6.2831854820251465 * i / windowLength);
 *  - overlap = 8.0 -> output hop = floor(window/8 + 0.5) = window/8,
 *    nominal input hop = floor(outputHop * rate + 0.5), rate in (0, 4];
 *  - timing debt cap = 25% of the nominal input hop (Timing.repayHopDebt);
 *  - ring capacity = 2 * window (power of two), mid/side rings with 1/sqrt(2) M/S matrices:
 *    float input gain 0x1.6a09e6p-1 (stereo) / 1.0 (mono), short input 0x1.6a09e6p-16 / 0x1p-15;
 *  - rate == 1 (nominalInput == output) takes the transparent path: the hop stages
 *    window * (x * window / 3) = window^2 * x / 3; 8 overlapping Hann^2 windows sum to 3 -> unity;
 *  - the spectral path is a phase vocoder with Apple's phase-lock band splitter, synthesis gain
 *    outputHop * 1.3333 / window^2 (inverse FFT is unnormalized, forward is 2x the unscaled DFT),
 *    band threshold 0.004 * strongest magnitude, destination shift
 *    round(pitch * peak) - peak (bins >= bins count -> 0), default peak bin 1;
 *  - measure_phase polynomial: -0x1.643244p-5 * r^2 + r * 0x1.590c92p-3;
 *  - approximate_sine: 8p - 16p|p|, one correction step fma(|base|, base, -base) times
 *    0x1.ccccccp-3;
 *  - stream block size 256; the C's short output rounds half away from zero (roundf).
 *
 * The C splits this over seven translation units; here they are nested helpers of this one file.
 * Not ported: nothing in the seven C files is intentionally skipped (the only behaviour left out is
 * the C's raw pointer/storage plumbing). sampleRate is carried only for the default geometry /
 * callers - the reference unit is window based and its hop math does not read a sample rate.
 */
class AutoMixTimePitch(
    val sampleRate: Int,
    val channelCount: Int,
    val windowLength: Int = DEFAULT_WINDOW_LENGTH,
) {
    init {
        require(sampleRate > 0) { "Invalid sample rate: " + sampleRate }
        require(channelCount == 1 || channelCount == 2) { "AUNewTimePitch handles mono or stereo: " + channelCount }
        require(windowLength in 256..AutoMixTimePitchRender.MAX_WINDOW) {
            "Window length must be 256.." + AutoMixTimePitchRender.MAX_WINDOW + ": " + windowLength
        }
        require(windowLength and (windowLength - 1) == 0) { "Window length must be a power of two: " + windowLength }
    }

    private val render = AutoMixTimePitchRender(windowLength, stereo = channelCount == 2)
    private val inputCapacity = windowLength * 2
    private val input = Array(channelCount) { FloatArray(inputCapacity) }
    private val windowInput = Array(channelCount) { FloatArray(windowLength) }
    private val drainLeft = FloatArray(STREAM_BLOCK)
    private val drainRight = FloatArray(STREAM_BLOCK)
    private var queued = 0L
    private var consumed = 0L
    private var ending = false

    /** Queues 16-bit PCM (interleaved when stereo); returns the accepted frame count. */
    fun queue(pcm: ShortArray, frames: Int): Int {
        if (ending) return 0
        val occupied = (queued - consumed).toInt()
        val free = inputCapacity - occupied
        val accepted = if (frames < free) frames else free
        val mask = inputCapacity - 1
        for (frame in 0 until accepted) {
            val index = ((queued + frame).toInt()) and mask
            if (channelCount == 2) {
                val left = pcm[2 * frame].toInt()
                val right = pcm[2 * frame + 1].toInt()
                input[0][index] = (left + right).toFloat() * SHORT_STEREO_GAIN
                input[1][index] = (left - right).toFloat() * SHORT_STEREO_GAIN
            } else {
                input[0][index] = pcm[frame].toFloat() * SHORT_MONO_GAIN
            }
        }
        queued += accepted
        return accepted
    }

    /** Float32 input, unit scale [-1, 1] (C: am_new_time_pitch_stream_queue_float). */
    fun queueFloat(pcm: FloatArray, frames: Int): Int {
        if (ending) return 0
        val occupied = (queued - consumed).toInt()
        val free = inputCapacity - occupied
        val accepted = if (frames < free) frames else free
        val mask = inputCapacity - 1
        for (frame in 0 until accepted) {
            val index = ((queued + frame).toInt()) and mask
            if (channelCount == 2) {
                val left = pcm[2 * frame]
                val right = pcm[2 * frame + 1]
                input[0][index] = (left + right) * FLOAT_STEREO_GAIN
                input[1][index] = (left - right) * FLOAT_STEREO_GAIN
            } else {
                input[0][index] = pcm[frame]
            }
        }
        queued += accepted
        return accepted
    }

    /**
     * Runs one hop at [rate] (output frames per input frame). Needs a full window of queued input
     * (or finished input) and a free ring window. Returns the consumed input frames (0 when
     * nothing can run).
     */
    fun process(rate: Double): Int {
        val length = windowLength
        val available = (queued - consumed).toInt()
        if (available == 0 || (available < length && !ending) || !render.canStageOutput(length)) return 0
        val mask = inputCapacity - 1
        for (channel in 0 until channelCount) {
            val buffer = windowInput[channel]
            val source = input[channel]
            for (frame in 0 until length) {
                buffer[frame] = if (frame < available) {
                    source[((consumed + frame).toInt()) and mask]
                } else {
                    0.0f
                }
            }
        }
        val advance = render.hop(windowInput[0], if (channelCount == 2) windowInput[1] else null, rate)
        val consumedNow = if (advance < available) advance else available
        if (consumedNow < advance) {
            // Short tail: publish only the output that the consumed input accounts for.
            val hop = render.currentOutputHop
            val frames = (consumedNow * hop + advance - 1) / advance
            render.trimPublished(hop - frames)
        }
        consumed += consumedNow
        return consumedNow
    }

    /** Seals the input: later hops zero-extend short windows (C: stream_finish). */
    fun finish() {
        ending = true
    }

    /** Drains interleaved float output; returns the number of frames written. */
    fun drain(pcm: FloatArray, frames: Int): Int {
        var offset = 0
        while (offset < frames) {
            var count = frames - offset
            if (count > STREAM_BLOCK) count = STREAM_BLOCK
            val drained = render.drain(drainLeft, drainRight, count)
            for (frame in 0 until drained) {
                val index = (offset + frame) * channelCount
                pcm[index] = drainLeft[frame]
                if (channelCount == 2) pcm[index + 1] = drainRight[frame]
            }
            offset += drained
            if (drained < count) break
        }
        return offset
    }

    /** Drains interleaved signed 16-bit output; returns the number of frames written. */
    fun drain16(pcm: ShortArray, frames: Int): Int {
        var offset = 0
        while (offset < frames) {
            var count = frames - offset
            if (count > STREAM_BLOCK) count = STREAM_BLOCK
            val drained = render.drain(drainLeft, drainRight, count)
            for (frame in 0 until drained) {
                val index = (offset + frame) * channelCount
                pcm[index] = pcm16(drainLeft[frame])
                if (channelCount == 2) pcm[index + 1] = pcm16(drainRight[frame])
            }
            offset += drained
            if (drained < count) break
        }
        return offset
    }

    val consumedFrames: Long get() = consumed
    val outputPublishedFrames: Long get() = render.publishedFrames
    val outputReadFrames: Long get() = render.readFrames

    companion object {
        const val DEFAULT_WINDOW_LENGTH: Int = 2048
        const val STREAM_BLOCK: Int = 256

        /** 0.7071067690849304f = 1/sqrt(2), the normalized M/S matrix. */
        private const val FLOAT_STEREO_GAIN: Float = 0.7071067690849304f

        /** 2.15791860682657e-05f = 1/(sqrt(2) * 32768) for 16-bit stereo input. */
        private const val SHORT_STEREO_GAIN: Float = 2.15791860682657e-05f

        /** 3.0517578125e-05f = 1/32768 for 16-bit mono input. */
        private const val SHORT_MONO_GAIN: Float = 3.0517578125e-05f

        private fun pcm16(sample: Float): Short {
            val scaled = sample * 32768.0f
            if (scaled < -32768.0f) return -32768
            if (scaled > 32767.0f) return 32767
            // C: (short)roundf(scaled) - ties away from zero.
            val rounded = if (scaled >= 0.0f) {
                (scaled + 0.5f).toInt()
            } else {
                -((-scaled + 0.5f).toInt())
            }
            return rounded.toShort()
        }
    }
}

/** The timing state of the render loop (new_time_pitch_timing.c). */
internal class AutoMixTimePitchTiming {
    var nominalInput: Double = 0.0
    var workingInput: Double = 0.0
    var output: Double = 0.0
    var debt: Int = 0

    fun copyFrom(other: AutoMixTimePitchTiming) {
        nominalInput = other.nominalInput
        workingInput = other.workingInput
        output = other.output
        debt = other.debt
    }

    /** update_hops: output = floor(window/overlap + 0.5), input = floor(output*rate + 0.5). */
    fun updateHops(window: Int, overlap: Float, rate: Double) {
        val outputHop = floor(window.toDouble() / overlap.toDouble() + 0.5)
        val nominal = floor(Math.fma(outputHop, rate, 0.5))
        workingInput += nominal - nominalInput
        nominalInput = nominal
        output = outputHop
    }

    /** use_output_hop: after a frame skipped the input hop and used the output hop instead. */
    fun useOutputHop() {
        workingInput = output
        debt = (output + debt.toDouble() - nominalInput).toInt()
    }

    /** repay_hop_debt: catches the input hop up, at most 25% of the nominal hop per frame. */
    fun repayHopDebt() {
        val cap = (nominalInput * 0.25).toInt()
        var repayment = debt
        if (repayment < -cap) repayment = -cap
        if (repayment > cap) repayment = cap
        workingInput = nominalInput - repayment.toDouble()
        debt -= repayment
    }
}

/** The output ring pair with the M/S to L/R drain (new_time_pitch_output.c). */
internal class AutoMixTimePitchOutput(
    val mid: FloatArray,
    val side: FloatArray?,
    val capacity: Int,
) {
    var published: Long = 0
    var read: Long = 0

    fun canStage(length: Int): Boolean {
        val pending = published - read
        return length <= capacity && pending <= capacity - length
    }

    fun stage(ring: FloatArray, cursor: Long, window: FloatArray, pcm: FloatArray, length: Int) {
        val mask = capacity - 1
        for (frame in 0 until length) {
            val index = ((cursor + frame) and mask.toLong()).toInt()
            ring[index] = Math.fma(
                window[frame].toDouble(), pcm[frame].toDouble(), ring[index].toDouble(),
            ).toFloat()
        }
    }

    fun publish(frames: Int) {
        published += frames
    }

    /** Drains up to [requested] frames into [left] / [right]; returns the frame count. */
    fun drain(left: FloatArray, right: FloatArray?, requested: Int): Int {
        val pending = published - read
        val count = if (pending < requested) pending.toInt() else requested
        val mask = capacity - 1
        for (frame in 0 until count) {
            val index = ((read + frame) and mask.toLong()).toInt()
            val midValue = mid[index]
            mid[index] = 0.0f
            val sideRing = side
            if (sideRing != null && right != null) {
                val sideValue = sideRing[index]
                sideRing[index] = 0.0f
                left[frame] = (midValue + sideValue) * STEREO_GAIN
                right[frame] = (midValue - sideValue) * STEREO_GAIN
            } else {
                left[frame] = midValue
            }
        }
        read += count
        return count
    }

    companion object {
        /** 0.7071067690849304f = 1/sqrt(2). */
        const val STEREO_GAIN: Float = 0.7071067690849304f
    }
}

/** Split real FFT (new_time_pitch_fft.c). Forward is 2x the unscaled DFT; inverse is unnormalized. */
internal class AutoMixTimePitchFft(val length: Int) {
    private val half = length / 2
    private val rootsReal = DoubleArray(half)
    private val rootsImag = DoubleArray(half)
    private val workReal = DoubleArray(length)
    private val workImag = DoubleArray(length)

    init {
        require(length in 2..8192 && length and (length - 1) == 0) {
            "FFT length must be a power of two in 2..8192: " + length
        }
        val step = -6.28318530717958647693 / length
        for (bin in 0 until half) {
            val angle = step * bin
            rootsReal[bin] = cos(angle)
            rootsImag[bin] = sin(angle)
        }
    }

    /** DC is real[0], Nyquist is packed into imag[0]. */
    fun forward(pcm: FloatArray, real: FloatArray, imag: FloatArray) {
        for (frame in 0 until length) {
            workReal[frame] = pcm[frame].toDouble()
            workImag[frame] = 0.0
        }
        transform(inverse = false)
        for (bin in 0 until half) {
            real[bin] = (2.0 * workReal[bin]).toFloat()
            imag[bin] = (2.0 * workImag[bin]).toFloat()
        }
        imag[0] = (2.0 * workReal[half]).toFloat()
    }

    fun inverse(real: FloatArray, imag: FloatArray, pcm: FloatArray) {
        workReal[0] = real[0].toDouble()
        workImag[0] = 0.0
        workReal[half] = imag[0].toDouble()
        workImag[half] = 0.0
        for (bin in 1 until half) {
            workReal[bin] = real[bin].toDouble()
            workImag[bin] = imag[bin].toDouble()
            workReal[length - bin] = real[bin].toDouble()
            workImag[length - bin] = -imag[bin].toDouble()
        }
        transform(inverse = true)
        for (frame in 0 until length) pcm[frame] = workReal[frame].toFloat()
    }

    private fun transform(inverse: Boolean) {
        var reversed = 0
        for (index in 1 until length) {
            var bit = length shr 1
            while (reversed and bit != 0) {
                reversed = reversed xor bit
                bit = bit shr 1
            }
            reversed = reversed xor bit
            if (index < reversed) {
                val swapReal = workReal[index]
                workReal[index] = workReal[reversed]
                workReal[reversed] = swapReal
                val swapImag = workImag[index]
                workImag[index] = workImag[reversed]
                workImag[reversed] = swapImag
            }
        }
        var width = 2
        while (width <= length) {
            val halfWidth = width / 2
            val stride = length / width
            var start = 0
            while (start < length) {
                for (bin in 0 until halfWidth) {
                    val even = start + bin
                    val odd = even + halfWidth
                    val rootIndex = bin * stride
                    val rootReal = rootsReal[rootIndex]
                    val rootImag = if (inverse) -rootsImag[rootIndex] else rootsImag[rootIndex]
                    val oddReal = workReal[odd]
                    val oddImag = workImag[odd]
                    val productReal = rootReal * oddReal - rootImag * oddImag
                    val productImag = rootReal * oddImag + rootImag * oddReal
                    val evenReal = workReal[even]
                    val evenImag = workImag[even]
                    workReal[odd] = evenReal - productReal
                    workImag[odd] = evenImag - productImag
                    workReal[even] = evenReal + productReal
                    workImag[even] = evenImag + productImag
                }
                start += width
            }
            width = width shl 1
        }
    }
}

/**
 * The hop renderer of AUNewTimePitch (new_time_pitch_render.c + _spectrum.c + _phase_lock.c):
 * analysis window -> FFT -> phase-vocoder analysis -> Apple's band phase lock -> synthesis ->
 * inverse FFT -> output ring.
 */
internal class AutoMixTimePitchRender(
    val windowLength: Int,
    val stereo: Boolean,
    ringCapacity: Int = windowLength * 2,
) {
    init {
        require(windowLength in 256..MAX_WINDOW) { "Window length must be 256.." + MAX_WINDOW + ": " + windowLength }
        require(ringCapacity >= windowLength && ringCapacity and (ringCapacity - 1) == 0) {
            "Ring capacity must be a power of two and at least one window: " + ringCapacity
        }
    }

    val bins: Int = windowLength / 2
    private val fft = AutoMixTimePitchFft(windowLength)
    val timing = AutoMixTimePitchTiming()
    private val output = AutoMixTimePitchOutput(
        mid = FloatArray(ringCapacity),
        side = if (stereo) FloatArray(ringCapacity) else null,
        capacity = ringCapacity,
    )
    private var spectralLast = false
    private val window = FloatArray(windowLength)
    private val pcm = FloatArray(windowLength)
    private val previousPcm = FloatArray(windowLength)
    private val measured = FloatArray(bins)
    private val predicted = FloatArray(bins)
    private val magnitude = FloatArray(bins)
    private val residual = FloatArray(bins)
    private val destination = IntArray(bins)
    private val peaks = IntArray(bins)
    private val starts = IntArray(bins)
    private val ends = IntArray(bins)
    private val real = FloatArray(bins)
    private val imag = FloatArray(bins)
    private val rotationReal = FloatArray(bins)
    private val rotationImag = FloatArray(bins)
    private val inverseReal = FloatArray(bins)
    private val inverseImag = FloatArray(bins)

    /** Strongest magnitude bin of the last phase-lock pass (diagnostics). */
    var strongestBin: Int = 0
        private set

    val publishedFrames: Long get() = output.published
    val readFrames: Long get() = output.read
    val currentOutputHop: Int get() = timing.output.toInt()

    init {
        for (frame in 0 until windowLength) {
            window[frame] = (0.5 - 0.5 * cos(6.2831854820251465 * frame / windowLength)).toFloat()
        }
        // Rings and previousPcm are zero-initialized by FloatArray.
    }

    fun canStageOutput(length: Int): Boolean = output.canStage(length)

    fun trimPublished(frames: Int) {
        output.published -= frames
    }

    /**
     * One hop (am_new_time_pitch_render_hop): [mid] (and [side] when stereo) is one full planar
     * window at the current input cursor. Returns the input advance in frames, or 0 when the rate
     * is outside (0, 4], the window is too short or the output ring cannot stage a window.
     */
    fun hop(mid: FloatArray, side: FloatArray?, rate: Double): Int {
        if (!(rate > 0.0 && rate <= 4.0)) return 0
        if (mid.size < windowLength) return 0
        if (stereo && (side == null || side.size < windowLength)) return 0
        if (!output.canStage(windowLength)) return 0
        // The C updates a copy of the timing and commits it only when a hop can run.
        val next = AutoMixTimePitchTiming()
        next.copyFrom(timing)
        next.updateHops(windowLength, 8.0f, rate)
        if (next.workingInput < 1.0) return 0
        timing.copyFrom(next)
        if (timing.nominalInput == timing.output) {
            // Transparent path: stages window * (windowed * x / 3) over 8 hops of Hann^2 -> unity.
            for (frame in 0 until windowLength) {
                val prepared = (mid[frame] * window[frame]) * (1.0f / 3.0f)
                previousPcm[frame] = prepared
                pcm[frame] = prepared
            }
            stageChannel(output.mid)
            if (stereo) {
                val sideInput = side!!
                for (frame in 0 until windowLength) {
                    pcm[frame] = (sideInput[frame] * window[frame]) * (1.0f / 3.0f)
                }
                stageChannel(output.side!!)
            }
            spectralLast = false
        } else {
            renderSpectral(mid, side)
            spectralLast = true
        }
        output.publish(timing.output.toInt())
        return timing.workingInput.toInt()
    }

    fun drain(left: FloatArray, right: FloatArray?, frames: Int): Int =
        output.drain(left, right, frames)

    private fun stageChannel(ring: FloatArray) {
        output.stage(ring, output.published, window, pcm, windowLength)
    }

    private fun transformInput(source: FloatArray) {
        for (frame in 0 until windowLength) pcm[frame] = source[frame] * window[frame]
        fft.forward(pcm, real, imag)
    }

    private fun renderSpectral(mid: FloatArray, side: FloatArray?) {
        val reciprocal = 1.0f / windowLength
        if (!spectralLast) {
            transformInput(previousPcm)
            for (bin in 0 until bins) {
                val phase = atan2(imag[bin].toDouble(), real[bin].toDouble()).toFloat() * TWO_PI_RECIPROCAL
                measured[bin] = phase
                predicted[bin] = phase
            }
        }
        transformInput(mid)
        analyze(bins, reciprocal, timing.workingInput, timing.output, 1.0f)
        lockPhase(bins, 1.0f)
        synthesize(bins, reciprocal, timing.output, fast = true, updateRotation = true)
        fft.inverse(inverseReal, inverseImag, pcm)
        stageChannel(output.mid)
        if (stereo && side != null) {
            transformInput(side)
            // Secondary channel reuses the primary channel's rotation arrays and destination map.
            synthesize(bins, reciprocal, timing.output, fast = true, updateRotation = false)
            fft.inverse(inverseReal, inverseImag, pcm)
            stageChannel(output.side!!)
        }
    }

    /** am_new_time_pitch_analyze: magnitudes, measured phases and per-bin phase residuals. */
    private fun analyze(binCount: Int, reciprocalWindow: Float, inputHop: Double, outputHop: Double, pitch: Float) {
        val inputIncrement = reciprocalWindow * inputHop.toFloat()
        val outputIncrement = reciprocalWindow * (pitch * outputHop.toFloat())
        val inverseInputIncrement = 1.0f / inputIncrement
        for (bin in 0 until binCount) {
            val re = real[bin]
            val im = imag[bin]
            magnitude[bin] = sqrt((re.toDouble() * re + im.toDouble() * im).toDouble()).toFloat()
            val phase = measurePhase(re, im)
            var delta = phase - measured[bin] - bin.toFloat() * inputIncrement
            delta -= floor(delta + 0.5f)
            val increment = Math.fma(
                (delta * inverseInputIncrement).toDouble(),
                outputIncrement.toDouble(),
                (bin.toFloat() * outputIncrement).toDouble(),
            ).toFloat()
            residual[bin] = (predicted[bin] + increment) - phase
            measured[bin] = phase
        }
    }

    /**
     * am_new_time_pitch_lock_phase: splits the spectrum into bands around magnitude peaks, shifts
     * each band by round(pitch * peak) - peak and locks its bins to the peak's residual phase.
     */
    private fun lockPhase(binCount: Int, pitch: Float) {
        var strongest = 0
        for (bin in 1 until binCount) {
            if (magnitude[bin] > magnitude[strongest]) strongest = bin
        }
        strongestBin = strongest
        val threshold = (magnitude[strongest].toDouble() * 0.004).toFloat()
        var minimum = 1e10f
        var boundary = 0
        var count = 0
        var bin = 2
        while (bin < binCount - 2) {
            val value = magnitude[bin]
            if (value < minimum) {
                minimum = value
                boundary = bin
            } else if (value > threshold &&
                value >= magnitude[bin - 1] && value >= magnitude[bin + 1] &&
                value > magnitude[bin - 2] && value > magnitude[bin + 2]
            ) {
                peaks[count] = bin
                starts[count] = boundary
                if (count != 0) ends[count - 1] = boundary - 1
                boundary = bin + 2
                minimum = magnitude[boundary]
                count += 1
                bin += 3
                continue
            }
            bin += 1
        }
        if (count == 0) {
            peaks[0] = 1
            count = 1
        }
        starts[0] = 0
        ends[count - 1] = binCount - 1
        for (band in 0 until count) {
            val peak = peaks[band]
            val offset = Math.fma(pitch.toDouble(), peak.toDouble(), 0.5).toInt() - peak
            val lockedPhase = residual[peak]
            for (index in starts[band]..ends[band]) {
                val shifted = index + offset
                destination[index] = if (shifted >= 0 && shifted < binCount) shifted else 0
                residual[index] = lockedPhase
            }
        }
    }

    /** am_new_time_pitch_synthesize: rotation, inverse-spectrum scatter (4-bins fast path). */
    private fun synthesize(
        binCount: Int,
        reciprocalWindow: Float,
        outputHop: Double,
        fast: Boolean,
        updateRotation: Boolean,
    ) {
        val reciprocal = reciprocalWindow.toDouble()
        val gain = (outputHop * 1.3333 * reciprocal * reciprocal).toFloat()
        if (updateRotation) {
            for (bin in 0 until binCount) {
                val residualValue = residual[bin]
                val phase = wrapTurns(residualValue)
                predicted[bin] = wrapTurns(measured[bin] + residualValue)
                rotationReal[bin] = gain * approximateSine(wrapTurns(phase + 0.25f))
                rotationImag[bin] = gain * approximateSine(phase)
            }
        }
        for (bin in 0 until binCount) {
            inverseReal[bin] = 0.0f
            inverseImag[bin] = 0.0f
        }
        val block = if (fast) 4 else 1
        val laneReal = FloatArray(4)
        val laneImag = FloatArray(4)
        var start = if (fast) 0 else 1
        while (start < binCount) {
            for (lane in 0 until block) {
                val bin = start + lane
                val index = destination[bin]
                val xr = real[bin].toDouble()
                val xi = imag[bin].toDouble()
                val yr = rotationReal[bin].toDouble()
                val yi = rotationImag[bin].toDouble()
                val rotatedReal = if (bin == 0) real[0] * gain else (xr * yr - xi * yi).toFloat()
                val rotatedImag = if (bin == 0) imag[0] * gain else (xr * yi + xi * yr).toFloat()
                laneReal[lane] = inverseReal[index] + rotatedReal
                laneImag[lane] = inverseImag[index] + rotatedImag
            }
            for (lane in 0 until block) {
                val index = destination[start + lane]
                inverseReal[index] = laneReal[lane]
                inverseImag[index] = laneImag[lane]
            }
            start += block
        }
        inverseReal[0] = real[0] * gain
        inverseImag[0] = imag[0] * gain
    }

    companion object {
        const val MAX_WINDOW: Int = 8192
        const val MAX_BINS: Int = MAX_WINDOW / 2

        /** 0.15915493667125702 = 1 / (2*pi), the float constant the C multiplies atan2 by. */
        private const val TWO_PI_RECIPROCAL: Float = 0.15915493667125702f

        private fun wrapTurns(turns: Float): Float = turns - floor(turns + 0.5f)

        /** Apple's rational approximation of sin(2*pi*phase) with one correction step. */
        private fun approximateSine(phase: Float): Float {
            val base = Math.fma(
                8.0,
                phase.toDouble(),
                ((-16.0f * phase) * abs(phase)).toDouble(),
            ).toFloat()
            val correction = Math.fma(abs(base).toDouble(), base.toDouble(), (-base).toDouble()).toFloat()
            return Math.fma(0.22499999403953552f.toDouble(), correction.toDouble(), base.toDouble()).toFloat()
        }

        /** The atan2 approximation the C uses: -0x1.643244p-5 * r^2 + r * 0x1.590c92p-3. */
        private fun measurePhase(real: Float, imag: Float): Float {
            val absReal = abs(real)
            val absImag = abs(imag)
            val realDominates = absReal > absImag
            val larger = if (realDominates) absReal else absImag
            if (larger == 0.0f) return 0.0f
            val ratio = (if (realDominates) absImag else absReal) / larger
            var phase = Math.fma(
                (-0.043480999767780304f).toDouble(),
                (ratio * ratio).toDouble(),
                (ratio * 0.1684810072183609f).toDouble(),
            ).toFloat()
            if (!realDominates) phase = 0.25f - phase
            phase += if (real > 0.0f) 0.0f else -0.5f
            return if (real * imag > 0.0f) phase else -phase
        }
    }
}
