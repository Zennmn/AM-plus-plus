package dev.amautomix.automix.dsp

/**
 * Catalogue defaults for the smart reverb (And-Mix apple-schedule
 * smart_reverb.generated.h, verified in smoke.c): styles 33/44 feed
 * AUReverb -> HP2 -> LP2 -> Gain4 -> Mixer with these starting values.
 */
data class AutoMixSmartReverbDefaults(
    val wetPercent: Float = 0.0f,
    val gainDb: Float = 1.0f,
    val minimumDelay: Float = 0.008f,
    val maximumDelay: Float = 0.05f,
    val lowDecay: Float = 1.0f,
    val highDecay: Float = 0.5f,
    val seed: Float = 1.0f,
    val sendGain: Float = 1.0f,
    val returnGain: Float = 0.0f,
    /**
     * Target AppleReverb2.randomize boolean (fx_reverb_randomize_reflections >= 0.5 for
     * AUX_REVERB). true uses the fixed seed-1 Darwin jitter; false uses zero jitter.
     * [seed] is the smart catalogue seed (1) and is not used as a randomize seed.
     */
    val randomize: Boolean = true,
)

/** One sampled parameter set for the smart reverb return (AmAppleSmartReverbSample). */
data class AutoMixSmartReverbSample(
    val reverb: AutoMixSmartReverbDefaults = AutoMixSmartReverbDefaults(),
    val sendGain: Float = 1.0f,
    val returnGain: Float = 0.0f,
)

/**
 * The AUReverb -> HP2 -> LP2 -> Gain4 -> Mixer portion of the Tahoe DSP graph
 * (styles 33/44). Ported from And-Mix's apple-schedule/smart_reverb_return.c.
 *
 * Signal flow per block (tahoe_smart_reverb_return_process):
 *  1. AUReverb2 mixes send (dry) against its wet signal with the sample's
 *     wet_percent / gain_db;
 *  2. the wet-only return is recovered from that mix:
 *       return = (out - send * (1 - wetFraction)) / wetFraction   (0 when wet ~ 0)
 *  3. HP2 (high-pass 10 Hz, Q 0) -> LP2 (low-pass 22 kHz, Q 0) run on the return;
 *  4. output = dry + return * return_gain.
 *
 * The full C entry point (tahoe_smart_reverb_process) additionally runs the
 * same HP2/LP2 pair over the *input* to form the dry path and multiplies the
 * send by an automation ramp; both are supported here: [process] filters the
 * input into dry, and the send gain is either the sample's constant or a
 * callback of song time.
 *
 * Smart 33/44 dynamic sampling (update_dynamic_sample): min/max delay or
 * randomize changes rebuild and reset the rings; decay changes re-derive the
 * feedback gains while keeping the ring history; wet/gain updates every block.
 * AppleReverb2 is also the target REMIX_FX/AUX_REVERB reverb (not
 * CPlatinumVerb); [processAuxFrame]/[processAuxBlock] cover the AUX wet-only
 * branch (AUReverb2 output at its wetPercent -> HP2 10 Hz -> LP2 22 kHz, with
 * no wet recovery and no extra dry addition).
 */
class AutoMixSmartReverbReturn(
    val sampleRate: Double,
    /** Target branch: true clamps ring writes [-4, 4] (AppleReverb2 AUX/REMIX); false is Smart C. */
    val clampRingWrite: Boolean = false,
) {
    private val reverb = AutoMixReverb2(sampleRate, clampRingWrite = clampRingWrite)
    private val coefficients: Array<DoubleArray> = arrayOf(
        AutoMixStyle8Filter.coefficients(AutoMixFilterKind.HIGHPASS, 10.0f, 0.0f, sampleRate),
        AutoMixStyle8Filter.coefficients(AutoMixFilterKind.LOWPASS, 22000.0f, 0.0f, sampleRate),
    )
    private val frameReverb = FloatArray(2)
    private val frameScratch = FloatArray(16)
    private val frameInput = FloatArray(1)
    private val frameOutput = FloatArray(1)
    private val inputHistory = Array(2) { Array(2) { DoubleArray(2) } }
    private val inputOutputHistory = Array(2) { Array(2) { DoubleArray(2) } }
    private val returnHistory = Array(2) { Array(2) { DoubleArray(2) } }
    private val returnOutputHistory = Array(2) { Array(2) { DoubleArray(2) } }
    // AUX_REVERB wet-only path (TahoeDsp27 L528-537) keeps its own HP2/LP2 memory.
    private val auxFilterHistory = Array(2) { Array(2) { DoubleArray(2) } }
    private val auxFilterOutputHistory = Array(2) { Array(2) { DoubleArray(2) } }

    /** The underlying AUReverb2 (ring lengths etc. are visible for diagnostics). */
    val reverbDelayFrames: IntArray get() = reverb.ringFrames

    /** Advances only the dry input HP2/LP2 filter memory without allocating or running reverb. */
    fun warmInputFilters(
        inputLeft: FloatArray,
        inputRight: FloatArray,
        scratchLeft: FloatArray,
        scratchRight: FloatArray,
        frames: Int,
    ) {
        filterChannel(frames, inputLeft, scratchLeft, inputHistory, inputOutputHistory, channel = 0)
        filterChannel(frames, inputRight, scratchRight, inputHistory, inputOutputHistory, channel = 1)
    }

    /** Filters the dry input path (HP2 then LP2) into [dryLeft]/[dryRight]. */
    fun filterInput(
        inputLeft: FloatArray,
        inputRight: FloatArray,
        frames: Int,
    ): Pair<FloatArray, FloatArray> {
        val dryLeft = FloatArray(frames)
        val dryRight = FloatArray(frames)
        filterChannel(frames, inputLeft, dryLeft, inputHistory, inputOutputHistory, channel = 0)
        filterChannel(frames, inputRight, dryRight, inputHistory, inputOutputHistory, channel = 1)
        return dryLeft to dryRight
    }

    /**
     * Renders the return stage for one block: AUReverb2 over [sendLeft]/[sendRight]
     * with the sample's parameters, wet recovery, HP2/LP2 and dry mix.
     *
     * [sendLeft]/[sendRight] and [dryLeft]/[dryRight] must be distinct arrays;
     * outputs may alias dry (as in the C caller).
     */
    fun processReturn(
        sample: AutoMixSmartReverbSample,
        sendLeft: FloatArray,
        sendRight: FloatArray,
        dryLeft: FloatArray,
        dryRight: FloatArray,
        outputLeft: FloatArray,
        outputRight: FloatArray,
        frames: Int,
    ): Boolean {
        val defaults = sample.reverb
        val ok = reverb.processDynamicBlock(
            left = sendLeft,
            right = sendRight,
            leftOut = outputLeft,
            rightOut = outputRight,
            frames = frames,
            minimumDelay = defaults.minimumDelay,
            maximumDelay = defaults.maximumDelay,
            randomize = defaults.randomize,
            lowDecay = defaults.lowDecay,
            highDecay = defaults.highDecay,
            wetPercent = defaults.wetPercent,
            gainDb = defaults.gainDb,
        )
        if (!ok) return false
        returnProcessSample(
            sample, sendLeft, sendRight, dryLeft, dryRight, outputLeft, outputRight, frames,
        )
        return true
    }

    /**
     * The full smart reverb block (tahoe_smart_reverb_process with the input
     * filter and send stage): input -> HP2/LP2 -> dry, send = dry * send gain,
     * then [processReturn] into [outputLeft]/[outputRight].
     *
     * [sendGainAt] receives the song time in seconds for each frame (the C
     * automation ramp callback); when null the sample's send_gain is used.
     */
    fun process(
        sample: AutoMixSmartReverbSample,
        inputLeft: FloatArray,
        inputRight: FloatArray,
        outputLeft: FloatArray,
        outputRight: FloatArray,
        frames: Int,
        songTime: Double = 0.0,
        sendGainAt: ((Double) -> Float)? = null,
        dryLeftOut: FloatArray = FloatArray(frames),
        dryRightOut: FloatArray = FloatArray(frames),
    ): Boolean {
        filterChannel(frames, inputLeft, dryLeftOut, inputHistory, inputOutputHistory, channel = 0)
        filterChannel(frames, inputRight, dryRightOut, inputHistory, inputOutputHistory, channel = 1)
        val sendLeft = FloatArray(frames)
        val sendRight = FloatArray(frames)
        for (index in 0 until frames) {
            val gain = if (sendGainAt != null) {
                sendGainAt(songTime + index / sampleRate)
            } else {
                sample.sendGain
            }
            sendLeft[index] = dryLeftOut[index] * gain
            sendRight[index] = dryRightOut[index] * gain
        }
        return processReturn(
            sample, sendLeft, sendRight, dryLeftOut, dryRightOut, outputLeft, outputRight, frames,
        )
    }

    /**
     * One stereo frame of the return stage, for the per-frame AutoMix effect chain:
     * AUReverb2 at [sample] (wet_percent / gain_db / decay, initialised on first use and updated
     * on change), the wet recovery, HP2 -> LP2 and the dry mix. [out] receives the left result at
     * index 0 and the right one at index 1. Same state and coefficients as [processReturn] with
     * frames = 1, without per-frame allocation.
     */
    fun processReturnFrame(
        sample: AutoMixSmartReverbSample,
        sendLeft: Float,
        sendRight: Float,
        dryLeft: Float,
        dryRight: Float,
        out: FloatArray,
    ) {
        require(out.size >= 2) { "processReturnFrame needs two output slots" }
        val defaults = sample.reverb
        reverb.prepareDynamic(
            minimumDelay = defaults.minimumDelay,
            maximumDelay = defaults.maximumDelay,
            randomize = defaults.randomize,
            lowDecay = defaults.lowDecay,
            highDecay = defaults.highDecay,
            wetPercent = defaults.wetPercent,
            gainDb = defaults.gainDb,
        )
        reverb.renderFrame(sendLeft, sendRight, frameReverb, frameScratch)
        val wetFraction = defaults.wetPercent * 0.01f
        for (channel in 0 until 2) {
            val send = if (channel == 0) sendLeft else sendRight
            val dry = if (channel == 0) dryLeft else dryRight
            val recovered = if (wetFraction > 1e-6f) {
                (frameReverb[channel] - send * (1.0f - wetFraction)) / wetFraction
            } else {
                0.0f
            }
            frameInput[0] = recovered
            AutoMixStyle8Filter.process(
                1, frameInput, 1, frameOutput, 1,
                coefficients[0], returnHistory[0][channel], returnOutputHistory[0][channel],
            )
            AutoMixStyle8Filter.process(
                1, frameOutput, 1, frameInput, 1,
                coefficients[1], returnHistory[1][channel], returnOutputHistory[1][channel],
            )
            out[channel] = dry + frameInput[0] * sample.returnGain
        }
    }

    /**
     * AUX_REVERB wet-only frame (TahoeDsp27 L528-537): AppleReverb2.processSample(input) ->
     * HP2 10 Hz -> LP2 22 kHz -> out. The target AUX path has NO wet recovery and NO extra dry
     * addition (the main mixer applies dryGain/wetGain outside); unlike the Smart return stage,
     * wetPercent 0 emits the HP2/LP2-filtered AUReverb2 dry output rather than zero.
     * Ring writes are clamped when this instance was built with clampRingWrite = true.
     */
    fun processAuxFrame(
        sample: AutoMixSmartReverbSample,
        inputLeft: Float,
        inputRight: Float,
        out: FloatArray,
    ) {
        require(out.size >= 2) { "processAuxFrame needs two output slots" }
        val defaults = sample.reverb
        reverb.prepareDynamic(
            minimumDelay = defaults.minimumDelay,
            maximumDelay = defaults.maximumDelay,
            randomize = defaults.randomize,
            lowDecay = defaults.lowDecay,
            highDecay = defaults.highDecay,
            wetPercent = defaults.wetPercent,
            gainDb = defaults.gainDb,
        )
        reverb.renderFrame(inputLeft, inputRight, frameReverb, frameScratch)
        out[0] = filterAuxChannel(0, frameReverb[0])
        out[1] = filterAuxChannel(1, frameReverb[1])
    }

    /** Block form of [processAuxFrame] (same state/coefficients, frames = 1 equivalent). */
    fun processAuxBlock(
        sample: AutoMixSmartReverbSample,
        inputLeft: FloatArray,
        inputRight: FloatArray,
        outputLeft: FloatArray,
        outputRight: FloatArray,
        frames: Int,
    ): Boolean {
        if (frames < 0) return false
        val defaults = sample.reverb
        if (!reverb.processDynamicBlock(
                left = inputLeft,
                right = inputRight,
                leftOut = outputLeft,
                rightOut = outputRight,
                frames = frames,
                minimumDelay = defaults.minimumDelay,
                maximumDelay = defaults.maximumDelay,
                randomize = defaults.randomize,
                lowDecay = defaults.lowDecay,
                highDecay = defaults.highDecay,
                wetPercent = defaults.wetPercent,
                gainDb = defaults.gainDb,
            )
        ) return false
        filterChannel(frames, outputLeft, outputLeft, auxFilterHistory, auxFilterOutputHistory, channel = 0)
        filterChannel(frames, outputRight, outputRight, auxFilterHistory, auxFilterOutputHistory, channel = 1)
        return true
    }

    private fun filterAuxChannel(channel: Int, input: Float): Float {
        frameInput[0] = input
        AutoMixStyle8Filter.process(
            1, frameInput, 1, frameOutput, 1,
            coefficients[0], auxFilterHistory[0][channel], auxFilterOutputHistory[0][channel],
        )
        AutoMixStyle8Filter.process(
            1, frameOutput, 1, frameInput, 1,
            coefficients[1], auxFilterHistory[1][channel], auxFilterOutputHistory[1][channel],
        )
        return frameInput[0]
    }

    /** Clears the Smart and AUX filter histories (the reverb itself is reset by [reset]). */
    fun resetFilters() {
        inputHistory.forEach { section -> section.forEach { it.fill(0.0) } }
        inputOutputHistory.forEach { section -> section.forEach { it.fill(0.0) } }
        returnHistory.forEach { section -> section.forEach { it.fill(0.0) } }
        returnOutputHistory.forEach { section -> section.forEach { it.fill(0.0) } }
        auxFilterHistory.forEach { section -> section.forEach { it.fill(0.0) } }
        auxFilterOutputHistory.forEach { section -> section.forEach { it.fill(0.0) } }
    }

    /** Resets the AUReverb2 rings and cursors as well. */
    fun reset() {
        resetFilters()
        reverb.reset()
    }

    private fun returnProcessSample(
        sample: AutoMixSmartReverbSample,
        sendLeft: FloatArray,
        sendRight: FloatArray,
        dryLeft: FloatArray,
        dryRight: FloatArray,
        outputLeft: FloatArray,
        outputRight: FloatArray,
        frames: Int,
    ) {
        val wetFraction = sample.reverb.wetPercent * 0.01f
        for (channel in 0 until 2) {
            val send = if (channel == 0) sendLeft else sendRight
            val dry = if (channel == 0) dryLeft else dryRight
            val out = if (channel == 0) outputLeft else outputRight
            if (wetFraction > 1e-6f) {
                val dryPart = 1.0f - wetFraction
                for (index in 0 until frames) {
                    out[index] = (out[index] - send[index] * dryPart) / wetFraction
                }
            } else {
                for (index in 0 until frames) out[index] = 0.0f
            }
            filterChannel(frames, out, out, returnHistory, returnOutputHistory, channel)
            for (index in 0 until frames) {
                out[index] = dry[index] + out[index] * sample.returnGain
            }
        }
    }

    /** Two cascaded biquad sections (HP2 then LP2) for one channel, in place. */
    private fun filterChannel(
        frames: Int,
        input: FloatArray,
        output: FloatArray,
        inputHistory: Array<Array<DoubleArray>>,
        outputHistory: Array<Array<DoubleArray>>,
        channel: Int,
    ) {
        var source = input
        for (section in 0 until 2) {
            AutoMixStyle8Filter.process(
                frames = frames,
                input = source,
                inputStride = 1,
                output = output,
                outputStride = 1,
                coefficients = coefficients[section],
                inputHistory = inputHistory[section][channel],
                outputHistory = outputHistory[section][channel],
            )
            source = output
        }
    }
}
