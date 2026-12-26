package dev.amautomix.automix.dsp

import kotlin.math.pow

/**
 * AUReverb2 (CoreAudio) ported from And-Mix's reverse-engineering reference
 * (And-Mix/stage2/apple-schedule/reverb_stereo.c, lifted from the 25A354
 * arm64e CoreAudio binary).
 *
 * Model:
 *  - 16 prime-length delay lines ("rings"), lengths derived from
 *    minimum/maximum delay seconds with Darwin random() jitter (seed),
 *    each ring sized to the next power of two;
 *  - each ring is a damped feedback delay: read -> gain (ring,gain history) ->
 *    writing "excitation + lanes" back; a 16-point Walsh-Hadamard transform
 *    mixes the lanes; lanes[1]/lanes[2] form the stereo wet signal with a
 *    one-sample projection (current_gain / previous_gain);
 *  - the output mixes dry and wet by wet_fraction (percent / 100).
 *
 * Only the ring lengths depend on the sample rate (frames = rate * seconds);
 * the decay/mix math matches the C exactly. Some constants are taken from the
 * reference verbatim (3.0, 0.575646273248512, 0.25).
 *
 * Target parity (And-Mix beta34):
 *  - Both REMIX_FX and AUX_REVERB use AppleReverb2
 *    (stage2/android/src/TahoeDsp27.java), NOT CPlatinumVerb. Its
 *    configureDelayLines(minimum, maximum, randomize) jitters the 16 delay
 *    lengths with fixed seed-1 Darwin draws when randomize is true and uses
 *    zero jitter when false; a seed knob is never read.
 *  - AppleReverb2 clamps each ring write with clampAudio (finite, [-4, 4])
 *    while the Smart 33/44 native path (stage2/apple-schedule/reverb_stereo.c)
 *    does not. [clampRingWrite] selects that branch (false for Smart,
 *    true for REMIX_FX/AUX_REVERB).
 *  - Dynamic parameter changes follow update_dynamic_sample: a decay change
 *    bumps the generation and re-derives the feedback gains while keeping the
 *    ring history; a minimum/maximum delay (or randomize) change rebuilds the
 *    ring capacities, clears the state and marks the block uninitialized so
 *    the next render prepares it again (target configureDelayLines + prepare).
 */
class AutoMixReverb2(
    val sampleRate: Double,
    val channelCount: Int = 2,
    val clampRingWrite: Boolean = false,
) {
    private val lengths = IntArray(DELAY_COUNT)
    private val delaySeconds = DoubleArray(DELAY_COUNT)
    private val rings = Array(DELAY_COUNT) { FloatArray(1) }
    private val masks = IntArray(DELAY_COUNT)
    private val readFrames = IntArray(DELAY_COUNT)
    private val writeFrames = IntArray(DELAY_COUNT)
    private val historyGains = FloatArray(DELAY_COUNT)
    private val ringGains = FloatArray(DELAY_COUNT)
    private val histories = FloatArray(DELAY_COUNT)

    var wetFraction: Float = 0f
        private set
    var wetGain: Float = 0f
        private set
    var currentGain: Float = 0f
        private set
    var previousGain: Float = 0f
        private set
    private var normalizedWetGain: Float = 0f
    private var previousLeft: Float = 0f
    private var previousRight: Float = 0f
    private var initialized: Boolean = false
    private var generation: Int = 0

    // Target configureDelayLines bookkeeping. A seed is tracked only to tell whether a
    // legacy prepare(seed != 1) must be rebuilt into the fixed seed-1 randomize layout.
    private var hasDelayConfig: Boolean = false
    private var configuredMinimumDelay: Float = Float.NaN
    private var configuredMaximumDelay: Float = Float.NaN
    private var configuredRandomize: Boolean = true
    private var configuredSeed: Int = FIXED_SEED
    private var hasAppliedDecay: Boolean = false
    private var appliedLowDecay: Float = Float.NaN
    private var appliedHighDecay: Float = Float.NaN
    private var dynamicGeneration: Int = 0

    init {
        require(sampleRate > 0.0 && sampleRate.isFinite()) { "Invalid reverb sample rate: " + sampleRate }
        require(channelCount in 1..2) { "AUReverb2 supports 1 or 2 channels: " + channelCount }
        // TahoeDsp27 AppleReverb2's constructor runs configureDelayLines(.008, .05, true).
        configureDelayLines(DEFAULT_MINIMUM_DELAY, DEFAULT_MAXIMUM_DELAY, randomize = true)
    }

    /** Prime ring lengths in frames (for tests / diagnostics). */
    val ringFrames: IntArray get() = lengths.copyOf()

    /** Ring lengths in seconds at the configured sample rate. */
    val ringSeconds: DoubleArray get() = delaySeconds.copyOf()

    /** Feedback-path coefficients (diagnostics / parity tests; same values as the private arrays). */
    val historyGainValues: FloatArray get() = historyGains.copyOf()
    val ringGainValues: FloatArray get() = ringGains.copyOf()

    val isInitialized: Boolean get() = initialized

    /**
     * Allocates the 16 ring buffers for the given delay range/seed and resets
     * their cursors. Ring lengths follow [reverbLengths] (Darwin random draws).
     * [randomize] false disables the jitter (zero-jitter target mode).
     */
    fun prepare(
        minimumDelay: Float,
        maximumDelay: Float,
        seed: Int,
        randomize: Boolean = true,
    ) {
        val draws = if (randomize) draws(seed) else IntArray(DELAY_COUNT - 2)
        reverbLengths(lengths, sampleRate, minimumDelay, maximumDelay, draws, randomize)
        allocateRings()
        configuredMinimumDelay = minimumDelay
        configuredMaximumDelay = maximumDelay
        configuredRandomize = randomize
        configuredSeed = if (randomize) seed else 0
        hasDelayConfig = true
        hasAppliedDecay = false
        appliedLowDecay = Float.NaN
        appliedHighDecay = Float.NaN
        initialized = false
        reset()
    }

    /**
     * Target TahoeDsp27 AppleReverb2.configureDelayLines(minimum, maximum, randomize):
     * recomputes the 16 prime ring lengths, rebuilds the ring buffers and resets
     * cursors/history. randomize=true uses the fixed seed-1 Darwin draws (the
     * target ignores any seed parameter; fx_reverb_randomize_reflections is a
     * boolean, not a seed); randomize=false uses zero jitter. No-op (returns
     * false) when minimum/maximum/randomize are unchanged. Rebuilding marks the
     * block uninitialized so the next dynamic render re-prepares it, matching
     * update_dynamic_sample setting initialized=0 after lengths change.
     */
    fun configureDelayLines(
        minimumDelay: Float,
        maximumDelay: Float,
        randomize: Boolean,
    ): Boolean {
        if (hasDelayConfig &&
            minimumDelay == configuredMinimumDelay &&
            maximumDelay == configuredMaximumDelay &&
            randomize == configuredRandomize &&
            (!randomize || configuredSeed == FIXED_SEED)
        ) {
            return false
        }
        val draws = fixedDraws
        reverbLengths(lengths, sampleRate, minimumDelay, maximumDelay, draws, randomize)
        allocateRings()
        configuredMinimumDelay = minimumDelay
        configuredMaximumDelay = maximumDelay
        configuredRandomize = randomize
        configuredSeed = if (randomize) FIXED_SEED else 0
        hasDelayConfig = true
        // Apple Reverb2 sets lastLowDecay/lastHighDecay = NaN in configureDelayLines.
        hasAppliedDecay = false
        appliedLowDecay = Float.NaN
        appliedHighDecay = Float.NaN
        initialized = false
        reset()
        return true
    }

    /** True when the current ring layout was built with randomize=true (jittered). */
    val delayJitterEnabled: Boolean get() = hasDelayConfig && configuredRandomize

    /** Reserve the maximum automated delay during plan setup, outside the audio callback. */
    internal fun reserveDelay(seconds: Double) {
        val capacity = ringCapacity(nextPrime((sampleRate * seconds).toInt() + 2) + 128)
        for (i in rings.indices) if (rings[i].size < capacity) rings[i] = FloatArray(capacity)
        reset()
    }

    private fun allocateRings() {
        for (index in 0 until DELAY_COUNT) {
            val capacity = ringCapacity(lengths[index])
            if (rings[index].size < capacity) rings[index] = FloatArray(capacity)
            masks[index] = capacity - 1
            delaySeconds[index] = lengths[index] / sampleRate
        }
    }

    /** Clears every ring and cursor; keeps the allocated ring capacities. */
    fun reset() {
        for (index in 0 until DELAY_COUNT) {
            rings[index].fill(0f)
            readFrames[index] = (-lengths[index]) and masks[index]
            writeFrames[index] = 0
            histories[index] = 0f
        }
        previousLeft = 0f
        previousRight = 0f
    }

    /**
     * Derives the per-ring feedback gains from the decay times and normalises
     * the wet gain so the 16 rings sum to unity before [outputGain].
     * highDecay <= lowDecay adds damping (a low-pass in the feedback path).
     */
    fun decay(lowDecay: Float, highDecay: Float, outputGain: Float = 1f) {
        val shorter = if (highDecay > lowDecay) lowDecay else highDecay
        val low = lowDecay.toDouble()
        // Target reverb_stereo.c:99 / TahoeDsp27.AppleReverb2:827 divide the float parameters
        // before widening: (double)(low_decay / shorter), not low/shorter in double.
        val ratio = (lowDecay / shorter).toDouble()
        val damping = 1.0 - ratio * ratio
        var total = 0f
        for (index in 0 until DELAY_COUNT) {
            val exponent = (delaySeconds[index] * -3.0) / low
            val decayValue = maxOf(10.0.pow(exponent), 0.0001)
            var history = damping * (exponent * 0.575646273248512)
            if (history > 0.99) history = 0.99
            val ring = decayValue * (1.0 - history)
            historyGains[index] = history.toFloat()
            ringGains[index] = (ring * 0.25).toFloat()
            total += ringGains[index]
        }
        wetGain = (1.0f / total) * outputGain
        val shorterRatio = shorter / lowDecay
        val projection = ((1.0 - shorterRatio) / (shorterRatio + 1.0)).toFloat()
        currentGain = (1.0 / (1.0 - projection.toDouble())).toFloat()
        previousGain = -(projection * currentGain)
    }

    /**
     * wetPercent is 0..100, gainDb is a dB trim; [normalizedWetGain] is the
     * input-gain normalisation produced by [decay] (stored on the first call).
     */
    fun mix(wetPercent: Float, gainDb: Float, normalizedWetGain: Float = this.normalizedWetGain) {
        val gainExponent = gainDb * 0.05f
        wetGain = 10.0.pow(gainExponent.toDouble()).toFloat() * normalizedWetGain
        wetFraction = wetPercent * 0.01f
    }

    /**
     * One-shot setup for simple callers (mirrors tahoe_reverb_stereo_initialize):
     * prepare the rings, then derive decay and mix from the sample.
     */
    fun initialize(
        minimumDelay: Float,
        maximumDelay: Float,
        seed: Int,
        lowDecay: Float,
        highDecay: Float,
        wetPercent: Float,
        gainDb: Float,
        outputGain: Float = 1f,
        randomize: Boolean = true,
    ) {
        prepare(minimumDelay, maximumDelay, seed, randomize)
        decay(lowDecay, highDecay, outputGain)
        normalizedWetGain = wetGain
        mix(wetPercent, gainDb, normalizedWetGain)
        hasAppliedDecay = true
        appliedLowDecay = lowDecay
        appliedHighDecay = highDecay
        initialized = true
        generation = 0
        dynamicGeneration = 0
    }

    /**
     * Block entry point equivalent to tahoe_reverb_stereo_process:
     *  - bypass copies dry -> out without touching cursors or a pending generation;
     *  - the first call prepares the rings, decay and normalized gain;
     *  - a changed [generation] recomputes decay (keeps ring history);
     *  - then [mix] and [render].
     *
     * [frames] is the number of frames in each planar array; arrays must be at
     * least that long. Returns false when the state could not be prepared.
     */
    fun processBlock(
        left: FloatArray,
        right: FloatArray,
        leftOut: FloatArray,
        rightOut: FloatArray,
        frames: Int,
        bypass: Boolean,
        generation: Int,
        minimumDelay: Float,
        maximumDelay: Float,
        seed: Int,
        lowDecay: Float,
        highDecay: Float,
        wetPercent: Float,
        gainDb: Float,
        randomize: Boolean = true,
    ): Boolean {
        if (frames < 0) return false
        if (bypass) {
            for (index in 0 until frames) {
                leftOut[index] = left[index]
                rightOut[index] = right[index]
            }
            return true
        }
        if (!initialized) {
            prepare(minimumDelay, maximumDelay, seed, randomize)
            decay(lowDecay, highDecay, 1f)
            normalizedWetGain = wetGain
            hasAppliedDecay = true
            appliedLowDecay = lowDecay
            appliedHighDecay = highDecay
            this.generation = generation
            initialized = true
        } else if (this.generation != generation) {
            decay(lowDecay, highDecay, 1f)
            normalizedWetGain = wetGain
            hasAppliedDecay = true
            appliedLowDecay = lowDecay
            appliedHighDecay = highDecay
            this.generation = generation
        }
        mix(wetPercent, gainDb, normalizedWetGain)
        render(left, right, leftOut, rightOut, frames)
        return true
    }

    /**
     * Dynamic target block entry (update_dynamic_sample + reverb_stereo_process):
     *  - min/max/randomize change: configureDelayLines rebuilds the rings, clears
     *    the state and marks the block uninitialized, then the render re-prepares
     *    it with the new lengths and decay;
     *  - low/high decay change (lengths unchanged): bump the generation and
     *    re-derive feedback gains while keeping the ring history;
     *  - wet/gain change: [mix] only, every block;
     *  - bypass is not part of the Smart/AUX paths and is not offered here.
     */
    fun processDynamicBlock(
        left: FloatArray,
        right: FloatArray,
        leftOut: FloatArray,
        rightOut: FloatArray,
        frames: Int,
        minimumDelay: Float,
        maximumDelay: Float,
        randomize: Boolean,
        lowDecay: Float,
        highDecay: Float,
        wetPercent: Float,
        gainDb: Float,
    ): Boolean {
        if (frames < 0) return false
        prepareDynamic(
            minimumDelay, maximumDelay, randomize,
            lowDecay, highDecay, wetPercent, gainDb,
        )
        render(left, right, leftOut, rightOut, frames)
        return true
    }

    /**
     * Applies dynamic reverb parameters without rendering (for streaming,
     * one-frame-at-a-time callers): configureDelayLines on length/randomize
     * changes, decay regeneration on decay changes, and [mix] every call.
     * Call [renderFrame]/[render] afterwards.
     */
    fun prepareDynamic(
        minimumDelay: Float,
        maximumDelay: Float,
        randomize: Boolean,
        lowDecay: Float,
        highDecay: Float,
        wetPercent: Float,
        gainDb: Float,
    ) {
        val delaysChanged = configureDelayLines(minimumDelay, maximumDelay, randomize)
        val decayChanged = !hasAppliedDecay ||
            lowDecay != appliedLowDecay || highDecay != appliedHighDecay
        if (delaysChanged || decayChanged) dynamicGeneration++
        appliedLowDecay = lowDecay
        appliedHighDecay = highDecay
        hasAppliedDecay = true
        if (!initialized) {
            reset()
            decay(lowDecay, highDecay, 1f)
            normalizedWetGain = wetGain
            generation = dynamicGeneration
            initialized = true
        } else if (generation != dynamicGeneration) {
            decay(lowDecay, highDecay, 1f)
            normalizedWetGain = wetGain
            generation = dynamicGeneration
        }
        mix(wetPercent, gainDb, normalizedWetGain)
    }

    /**
     * tahoe_reverb_stereo_render: processes [frames] stereo frames. Output
     * arrays may alias the inputs (each frame reads its dry values before it
     * writes its outputs).
     */
    fun render(
        left: FloatArray,
        right: FloatArray,
        leftOut: FloatArray,
        rightOut: FloatArray,
        frames: Int,
    ) {
        require(frames >= 0) { "frames must not be negative" }
        if (frames == 0) return
        val outputs = FloatArray(2)
        val lanes = FloatArray(DELAY_COUNT)
        for (frame in 0 until frames) {
            renderFrameInternal(left[frame], if (channelCount >= 2) right[frame] else left[frame], outputs, lanes)
            leftOut[frame] = outputs[0]
            rightOut[frame] = if (channelCount >= 2) outputs[1] else outputs[0]
        }
    }

    /**
     * One stereo frame for a streaming effect chain: [out] receives the left result at index 0
     * and the right result at index 1 (a mono instance mirrors the left result). [scratch] is a
     * 16-float work array the caller may reuse to avoid a per-frame allocation.
     */
    fun renderFrame(
        left: Float,
        right: Float,
        out: FloatArray,
        scratch: FloatArray = FloatArray(DELAY_COUNT),
    ) {
        require(out.size >= 2) { "renderFrame needs two output slots" }
        require(scratch.size >= DELAY_COUNT) { "renderFrame needs a 16-float scratch buffer" }
        renderFrameInternal(left, if (channelCount >= 2) right else left, out, scratch)
    }

    private fun renderFrameInternal(left: Float, right: Float, out: FloatArray, lanes: FloatArray) {
        for (index in 0 until DELAY_COUNT) {
            val readIndex = readFrames[index] and masks[index]
            readFrames[index]++
            val read = rings[index][readIndex]
            val lane = read * ringGains[index] + historyGains[index] * histories[index]
            lanes[index] = lane
            histories[index] = lane
        }
        // 16-point Walsh-Hadamard transform (in place).
        var span = 1
        while (span < DELAY_COUNT) {
            var group = 0
            while (group < DELAY_COUNT) {
                for (index in group until group + span) {
                    val a = lanes[index]
                    val b = lanes[index + span]
                    lanes[index] = a + b
                    lanes[index + span] = a - b
                }
                group += span * 2
            }
            span *= 2
        }
        val wetLeft = (lanes[1] * currentGain + previousGain * previousLeft) * wetGain
        val wetRight = (lanes[2] * currentGain + previousGain * previousRight) * wetGain
        previousLeft = lanes[1]
        previousRight = lanes[2]
        val dryLeft = left
        val dryRight = right
        val outLeft = dryLeft + (wetLeft - dryLeft) * wetFraction
        val outRight = dryRight + (wetRight - dryRight) * wetFraction
        out[0] = outLeft
        out[1] = if (channelCount >= 2) outRight else outLeft
        val excitation = (dryLeft + dryRight) * 0.5f
        for (index in 0 until DELAY_COUNT) {
            val writeIndex = writeFrames[index] and masks[index]
            writeFrames[index]++
            val writeValue = excitation + lanes[index]
            rings[index][writeIndex] = if (clampRingWrite) clampAudio(writeValue) else writeValue
        }
    }

    /** TahoeDsp27.clampAudio: non-finite -> 0, otherwise clamp to [-4, 4]. */
    private fun clampAudio(value: Float): Float =
        if (!value.isFinite()) 0f else maxOf(-4f, minOf(4f, value))

    /**
     * Re-derives decay and mix in place without dropping the ring history (the C
     * generation-change path in tahoe_reverb_stereo_process). Call after [prepare].
     */
    fun update(lowDecay: Float, highDecay: Float, wetPercent: Float, gainDb: Float) {
        decay(lowDecay, highDecay, 1f)
        normalizedWetGain = wetGain
        mix(wetPercent, gainDb, normalizedWetGain)
        hasAppliedDecay = true
        appliedLowDecay = lowDecay
        appliedHighDecay = highDecay
    }

    companion object {
        const val DELAY_COUNT: Int = 16

        private const val RANDOM_MAX = 2147483647.0
        private const val DARWIN_SEED = 123459876

        /** Target AppleReverb2 configureDelayLines fixed seed (state[0] = 1). */
        const val FIXED_SEED: Int = 1

        /** Target AppleReverb2 default ring range (seconds). */
        const val DEFAULT_MINIMUM_DELAY: Float = 0.008f
        const val DEFAULT_MAXIMUM_DELAY: Float = 0.05f

        /** CoreAudio's next-prime ring length helper. */
        fun nextPrime(frames: Int): Int {
            if (frames <= 2) return 2
            var candidate = frames or 1
            while (true) {
                var divisor = 3
                while (divisor <= candidate / divisor && candidate % divisor != 0) divisor += 2
                if (divisor > candidate / divisor) return candidate
                candidate += 2
            }
        }

        /** Ring capacity: the next power of two >= frames. */
        fun ringCapacity(frames: Int): Int = 1 shl (32 - Integer.numberOfLeadingZeros(frames - 1))

        /**
         * Darwin libsystem_c srandom/random (31-word state, separation 3) from a
         * seed; returns the 14 draws CoreAudio uses for the delay jitter.
         */
        private val fixedDraws = draws(FIXED_SEED)

        fun draws(seed: Int): IntArray {
            val state = IntArray(31)
            state[0] = seed
            for (index in 1 until 31) {
                var previous = state[index - 1]
                if (previous == 0) previous = DARWIN_SEED
                var value = ((previous.toLong() * 16807L) % 2147483647L).toInt()
                if (value < 0) value += 2147483647
                state[index] = value
            }
            val draws = IntArray(14)
            for (index in 0 until 310 + 14) {
                val front = (index + 3) % 31
                state[front] = state[front] + state[index % 31]
                if (index >= 310) draws[index - 310] = state[front] ushr 1
            }
            return draws
        }

        /**
         * CoreAudio's ring-length table: min/max seconds spread geometrically
         * over 16 entries, jittered by the Darwin draws, each a prime number of
         * frames; strictly increasing.
         */
        fun reverbLengths(
            out: IntArray,
            rate: Double,
            minimum: Float,
            maximum: Float,
            draws: IntArray,
            randomize: Boolean = true,
        ) {
            val spacing = (maximum / minimum).toDouble().pow(1.0 / 15.0)
            out[0] = nextPrime(Math.fma(rate, minimum.toDouble(), 0.5).toInt())
            out[15] = nextPrime(Math.fma(rate, maximum.toDouble(), 0.5).toInt())
            var seconds = minimum.toDouble()
            for (index in 1 until 15) {
                seconds *= spacing
                val jitter = if (randomize) {
                    (draws[index - 1] / RANDOM_MAX - 0.5) * 0.8
                } else {
                    0.0
                }
                val adjusted = (seconds * spacing.pow(jitter)).toFloat().toDouble()
                out[index] = nextPrime(Math.fma(rate, adjusted, 0.5).toInt())
            }
            for (index in 1 until 16) {
                if (out[index] == out[index - 1]) out[index] = nextPrime(out[index] + 1)
            }
        }
    }
}
