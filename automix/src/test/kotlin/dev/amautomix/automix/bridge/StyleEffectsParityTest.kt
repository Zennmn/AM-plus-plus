package dev.amautomix.automix.bridge
import dev.amautomix.automix.dsp.*

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.render.PureDataRenderer
import dev.amautomix.automix.render.RenderRequest
import dev.amautomix.automix.render.TimeRegion
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.LaneTrack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Style-effects parity for the remaining reachable BeatMatched styles (15-20) against the
 * 26B131 target (And-Mix 0.6.0-beta33 / beta34, TahoeDsp27):
 *  - 15/16 AUX_DELAY chain: delay time (dynamic_beat_length / beat_length), feedback, LP, send,
 *    dry/wet, player_gain, target clamp ranges, smoothed fractional read and clamped feedback;
 *  - 17/18/19/20 REMIX_FX: repeater (rate table, capture carry-over, 2 ms loop-wrap splice),
 *    gater/flanger LFO always-advance on REMIX lanes, reverb parameters, incoming inert lanes;
 *  - target BPM clamp 30..260 and truncating rate-index cast.
 *
 * The tests read the shipped catalog and hard-code the target constants/line evidence; they do
 * not derive expected values from the production mapping themselves.
 */
class StyleEffectsParityTest {
    private val catalog: StyleCatalog by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("automix/TransitionStyles.json")
            ?: error("test resource automix/TransitionStyles.json is missing")
        stream.bufferedReader(Charsets.UTF_8).use { StyleCatalog.parse(it.readText()) }
    }

    private fun style(id: Int) = catalog.byId(id) ?: error("catalog is missing style " + id)

    private fun renderEffects(styleId: Int, bars: Int, bpm: Double = 120.0): AutoMixStyleEffects {
        val def = style(styleId)
        val duration = bars * 4.0 * 60.0 / bpm
        val dynamic = CupertinoAutoMixBridge.dynamicBeatLengthSec(bpm)
        val program = PureDataRenderer().render(
            RenderRequest(
                style = def,
                outgoingRegion = TimeRegion(0.0, duration),
                incomingRegion = TimeRegion(0.0, duration),
                outgoingBpm = bpm,
                incomingBpm = bpm,
                transitionSeconds = duration,
                outgoingDynamicBeatLengthSec = dynamic,
                incomingDynamicBeatLengthSec = dynamic,
            ),
        )
        val outgoing = CupertinoAutoMixBridge.laneEffect(program.outgoing)
        val incoming = CupertinoAutoMixBridge.laneEffect(program.incoming)
        return AutoMixStyleEffects(durationSeconds = duration, outgoing = outgoing, incoming = incoming)
    }

    private fun outgoingEffect(effects: AutoMixStyleEffects, progress: Float): AutoMixEffectSettings =
        autoMixEffectAt(progress, effects, effects.outgoing) ?: error("no outgoing effect at " + progress)

    private fun incomingEffect(effects: AutoMixStyleEffects, progress: Float): AutoMixEffectSettings =
        autoMixEffectAt(progress, effects, effects.incoming) ?: error("no incoming effect at " + progress)

    @Test
    fun styles15And16AuxDelayChainsMatchTargetMapping() {
        // TahoeDsp27 L346-356 + transition_styles_27.json: 15 = Hiphop Delay out (dynamic beat
        // length, feedback 35 %, LP 3000, send 1->0 over .1 s, dry 1->0, wet 0->1);
        // 16 = Pop Delay out (beat length, feedback 60 %, LP 3500, send 0->.5 over .25 s,
        // wet 0->1, player_gain step 1->0 at .25).
        val e15 = renderEffects(15, 4, 120.0)
        val start15 = outgoingEffect(e15, 0f)
        assertEquals(0f, start15.delayDryWet, 1e-6f)
        assertEquals(0.5f, start15.delaySeconds, 1e-5f) // dynamic beat length at 120 BPM
        assertEquals(0.35f, start15.delayFeedback, 1e-6f)
        assertEquals(3000f, start15.delayLowPassHz, 1e-3f)
        assertEquals(1f, start15.sendGain, 1e-6f)
        assertEquals(1f, start15.dryGain, 1e-6f)
        assertEquals(0f, start15.wetGain, 1e-6f)
        val late15 = outgoingEffect(e15, 0.7f)
        assertEquals(0f, late15.sendGain, 1e-6f) // send 1 -> 0 over 0.1 s
        assertEquals(1f, late15.delayDryWet, 1e-3f)
        // fx_mixer_wet/dry sit in a zero-length RECEIVE_MIXER placement at relative 0.5 (t = 4 s):
        // at progress .4 they are 0/1; from the midpoint on they are 1/0.
        assertEquals(0f, outgoingEffect(e15, 0.4f).wetGain, 1e-6f)
        assertEquals(1f, outgoingEffect(e15, 0.4f).dryGain, 1e-6f)
        assertEquals(1f, late15.wetGain, 1e-6f)
        assertEquals(0f, late15.dryGain, 1e-6f)
        assertTrue(e15.incoming.isEmpty, "style 15 incoming lane has no effects")

        val e16 = renderEffects(16, 4, 120.0)
        val start16 = outgoingEffect(e16, 0f)
        assertEquals(1f, start16.delayDryWet, 1e-6f) // step at region start (end value 100)
        assertEquals(0.5f, start16.delaySeconds, 1e-5f) // beat length at 120 BPM
        assertEquals(0.6f, start16.delayFeedback, 1e-6f)
        assertEquals(3500f, start16.delayLowPassHz, 1e-3f)
        assertEquals(0f, start16.sendGain, 1e-6f)
        assertEquals(1f, start16.inputGain, 1e-6f)
        assertEquals(1f, start16.wetGain, 1e-6f) // zero-length placement at relative 0 -> step to 1
        val mid16 = outgoingEffect(e16, 0.5f)
        assertEquals(0.5f, mid16.sendGain, 1e-3f) // send 0 -> 0.5 over the first quarter
        assertEquals(1f, mid16.wetGain, 1e-6f)
        assertEquals(1f, outgoingEffect(e16, 1f).wetGain, 1e-6f)
        assertEquals(1f, outgoingEffect(e16, 0.2f).inputGain, 1e-6f) // player_gain holds 1 until .25
        assertEquals(0f, outgoingEffect(e16, 0.3f).inputGain, 1e-6f)
        assertTrue(e16.incoming.isEmpty, "style 16 incoming lane has no effects")

        // 130 BPM: target resolveLane dynamic_beat_length = 60 / (130 * .5); beat_length = 60 / 130.
        assertEquals(60.0 / 65.0, outgoingEffect(renderEffects(15, 4, 130.0), 0f).delaySeconds.toDouble(), 1e-5)
        assertEquals(60.0 / 130.0, outgoingEffect(renderEffects(16, 4, 130.0), 0f).delaySeconds.toDouble(), 1e-6)
    }

    @Test
    fun styles17To20RemixEffectMappingMatchesTargetSteps() {
        // Style 17: repeater at .5 with rate steps 1..5; flanger on .75; reverb on .7188 with
        // time 6/send .56/wet .7; lfo_phase_sync = 1.
        val e17 = renderEffects(17, 16, 120.0)
        assertFalse(outgoingEffect(e17, 0.49f).repeaterOn)
        assertTrue(outgoingEffect(e17, 0.51f).repeaterOn)
        assertEquals(1f, outgoingEffect(e17, 0.51f).repeaterRate, 1e-6f)
        assertEquals(2f, outgoingEffect(e17, 0.8f).repeaterRate, 1e-6f)
        assertEquals(3f, outgoingEffect(e17, 0.9f).repeaterRate, 1e-6f)
        assertEquals(4f, outgoingEffect(e17, 0.95f).repeaterRate, 1e-6f)
        assertEquals(5f, outgoingEffect(e17, 0.98f).repeaterRate, 1e-6f)
        assertEquals(1f, outgoingEffect(e17, 0.8f).repeaterMix, 1e-6f)
        assertFalse(outgoingEffect(e17, 0.74f).flangerOn)
        assertTrue(outgoingEffect(e17, 0.76f).flangerOn)
        assertEquals(2f, outgoingEffect(e17, 0.8f).flangerRate, 1e-6f)
        assertEquals(0.52f, outgoingEffect(e17, 0.8f).flangerFeedback, 1e-5f)
        assertEquals(0.32f, outgoingEffect(e17, 0.8f).flangerDepth, 1e-5f)
        assertEquals(0.51f, outgoingEffect(e17, 0.8f).flangerCenter, 1e-5f)
        // reverb_on is a zero-length step at relative .7188 (23.0016 s of the 32 s region):
        // 0.71 (22.72 s) is before the step, 0.73 (23.36 s) is after it.
        assertFalse(outgoingEffect(e17, 0.71f).reverbOn)
        assertTrue(outgoingEffect(e17, 0.73f).reverbOn)
        val late17 = outgoingEffect(e17, 0.98f)
        assertEquals(6f, late17.reverbSeconds, 1e-3f)
        assertEquals(0.56f, late17.reverbSend, 1e-3f)
        assertEquals(0.7f, late17.reverbWet, 1e-3f)
        assertEquals(1f, late17.reverbDry, 1e-3f)
        assertTrue(outgoingEffect(e17, 0f).lfoPhaseSync)
        assertIncomingInert(e17, "style 17")

        // Style 18: repeater on at .5, rate 2, mix 1, incoming REMIX lane carries bpm + lfo sync.
        val e18 = renderEffects(18, 4, 120.0)
        assertFalse(outgoingEffect(e18, 0.49f).repeaterOn)
        val at18 = outgoingEffect(e18, 0.5f)
        assertTrue(at18.repeaterOn)
        assertEquals(2f, at18.repeaterRate, 1e-6f)
        assertEquals(1f, at18.repeaterMix, 1e-6f)
        assertTrue(at18.lfoPhaseSync)
        assertFalse(at18.reverbOn)
        assertIncomingInert(e18, "style 18")
        assertTrue(incomingEffect(e18, 0.5f).lfoPhaseSync)

        // Style 19: repeater .25 rate 2; gater .375 rate 7; flanger .46875; reverb .5 (time 18,
        // wet .815, send 0 -> 1 over .5..1); lfo sync 0->1 at start.
        val e19 = renderEffects(19, 8, 120.0)
        assertFalse(outgoingEffect(e19, 0.24f).repeaterOn)
        assertTrue(outgoingEffect(e19, 0.25f).repeaterOn)
        assertEquals(2f, outgoingEffect(e19, 0.5f).repeaterRate, 1e-6f)
        assertFalse(outgoingEffect(e19, 0.374f).gaterOn)
        assertTrue(outgoingEffect(e19, 0.376f).gaterOn)
        assertEquals(7f, outgoingEffect(e19, 0.4f).gaterRateHz, 1e-6f)
        assertEquals(0.36f, outgoingEffect(e19, 0.4f).gaterDepth, 1e-2f)
        assertFalse(outgoingEffect(e19, 0.468f).flangerOn)
        assertTrue(outgoingEffect(e19, 0.47f).flangerOn)
        assertEquals(2f, outgoingEffect(e19, 0.6f).flangerRate, 1e-6f)
        assertEquals(0.5f, outgoingEffect(e19, 0.6f).flangerFeedback, 1e-5f)
        assertEquals(0.3f, outgoingEffect(e19, 0.6f).flangerDepth, 1e-5f)
        assertEquals(0.5f, outgoingEffect(e19, 0.6f).flangerCenter, 1e-5f)
        assertEquals(0.4725f, outgoingEffect(e19, 0.75f).flangerMix, 1e-3f)
        assertFalse(outgoingEffect(e19, 0.49f).reverbOn)
        assertTrue(outgoingEffect(e19, 0.51f).reverbOn)
        assertEquals(18f, outgoingEffect(e19, 0.75f).reverbSeconds, 1e-3f)
        assertEquals(0.815f, outgoingEffect(e19, 0.75f).reverbWet, 1e-3f)
        assertEquals(0f, outgoingEffect(e19, 0.4f).reverbSend, 1e-4f)
        assertEquals(1f, outgoingEffect(e19, 0.75f).reverbSend, 1e-3f)
        assertTrue(outgoingEffect(e19, 0f).lfoPhaseSync)
        assertIncomingInert(e19, "style 19")

        // Style 20: reverb on .3125, time 6, send 0 -> 1 over .3125..0.525, wet .8, dry 1; no
        // flanger/gater/repeater.
        val e20 = renderEffects(20, 4, 120.0)
        val before20 = outgoingEffect(e20, 0.30f)
        assertFalse(before20.reverbOn)
        assertEquals(0f, before20.reverbSend, 1e-6f)
        assertEquals(6f, before20.reverbSeconds, 1e-6f)
        assertEquals(0.8f, before20.reverbWet, 1e-6f)
        val on20 = outgoingEffect(e20, 0.3125f)
        assertTrue(on20.reverbOn)
        assertEquals(0f, on20.reverbSend, 1e-6f)
        assertEquals(0.8823529f, outgoingEffect(e20, 0.5f).reverbSend, 1e-4f)
        assertEquals(1f, outgoingEffect(e20, 0.525f).reverbSend, 1e-4f)
        val late20 = outgoingEffect(e20, 1f)
        assertEquals(1f, late20.reverbDry, 1e-6f)
        assertEquals(0.8f, late20.reverbWet, 1e-6f)
        assertFalse(late20.flangerOn)
        assertFalse(late20.gaterOn)
        assertFalse(late20.repeaterOn)
        assertTrue(outgoingEffect(e20, 0f).lfoPhaseSync)
        assertIncomingInert(e20, "style 20")
    }

    @Test
    fun auxDelayDspUsesFractionalSmoothedReadAndTargetClamps() {
        val sampleRate = 48_000
        val alpha = 1.0 - kotlin.math.exp(-2.0 * kotlin.math.PI * 20_000.0 / sampleRate)
        // Target readFrac at 480.5 samples half-lands on frames 480 and 481.
        val fractional = AutoMixEffectDsp()
        fractional.configure(sampleRate, 1)
        fractional.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 1f,
                delaySeconds = 480.5f / sampleRate,
                delayFeedback = 0f,
                delayLowPassHz = 20_000f,
            ),
        )
        val out = FloatArray(700) { index -> fractional.process(if (index == 0) 1f else 0f, 0) }
        assertEquals(0.0, out[0].toDouble(), 1e-6)
        assertEquals(0.5 * alpha, out[480].toDouble(), 0.08, "fractional echo at 480")
        assertEquals(0.5 * alpha + (0.5 - 0.5 * alpha) * alpha, out[481].toDouble(), 0.08, "fractional echo at 481")

        // Target per-sample smoothing: auxDelayTimeSmoothed += (target - smoothed) * 0.002, snapped
        // on the first frame; a 480 -> 960 sample step must move the echo earlier than frame 3360.
        val smooth = AutoMixEffectDsp()
        smooth.configure(sampleRate, 1)
        val base = AutoMixEffectSettings(
            dryGain = 0f, wetGain = 1f, sendGain = 1f, delayDryWet = 1f,
            delaySeconds = 0.01f, delayFeedback = 0f, delayLowPassHz = 20_000f,
        )
        smooth.apply(base)
        val smoothed = FloatArray(3_401)
        for (index in 0..3_400) {
            if (index == 2_400) smooth.apply(base.copy(delaySeconds = 0.02f))
            smoothed[index] = smooth.process(if (index == 0 || index == 2_400) 1f else 0f, 0)
        }
        assertTrue(smoothed[480] > 0.3f, "initial echo at 480 should exist")
        val earlyEcho = (3_200..3_330).maxOf { smoothed[it].toDouble() }
        assertTrue(earlyEcho > 0.2, "smoothed echo should arrive well before the 3360 instant position")
        assertTrue(kotlin.math.abs(smoothed[3_360]) < 0.05f, "instant-delay echo must not sit at 3360: " + smoothed[3_360])

        // Mapping target clamps (TahoeDsp27 L351-356/L282): 0.01..2.2 s, feedback 0..0.92,
        // LP 100..22050, remix BPM 30..260.
        fun track(start: Float, end: Float = start) =
            LaneTrack("AUX_DELAY", "p", listOf(AutomationPoint(0.0, start.toDouble()), AutomationPoint(10.0, end.toDouble())))
        val lane = AutoMixLaneEffect(
            delayTime = track(0.001f, 5f),
            delayFeedback = track(150f),
            delayLowPassHz = track(10f),
            beatsPerMinute = track(10f, 400f),
        )
        val effects = AutoMixStyleEffects(10.0, lane, AutoMixLaneEffect())
        val start = autoMixEffectAt(0f, effects, lane)!!
        assertEquals(0.01f, start.delaySeconds, 1e-6f)
        assertEquals(0.92f, start.delayFeedback, 1e-6f)
        assertEquals(100f, start.delayLowPassHz, 1e-6f)
        assertEquals(30f, start.beatsPerMinute, 1e-6f)
        val end = autoMixEffectAt(1f, effects, lane)!!
        assertEquals(2.2f, end.delaySeconds, 1e-5f)
        assertEquals(260f, end.beatsPerMinute, 1e-6f)

        // Target helper semantics: non-finite BPM clamps to 30 (TahoeDsp27.clamp); rate indices
        // truncate after clamping ((int) clamp(rate, 0, count-1)).
        assertEquals(30.0, remixBeatsPerMinute(Float.NaN), 0.0)
        assertEquals(30.0, remixBeatsPerMinute(10f), 0.0)
        assertEquals(260.0, remixBeatsPerMinute(400f), 0.0)
        assertEquals(2, remixRateIndex(2.9f, 16))
        assertEquals(0, remixRateIndex(-1f, 16))
        assertEquals(15, remixRateIndex(20f, 16))
        assertEquals(0, remixRateIndex(Float.NaN, 16))
    }

    @Test
    fun repeaterCarriesLoopStateAndAppliesTwoMillisecondSplice() {
        val sampleRate = 48_000
        val base = AutoMixEffectSettings(
            repeaterOn = true, repeaterRate = 3f, repeaterMix = 1f, beatsPerMinute = 120f,
        )
        // Rate 3 -> REPEATER_BEATS[3] = 1 beat = 24 000 frames. Capture an impulse at loop position
        // 0; the 2 ms raised-cosine splice uses xfade = min(loopLen/4, sr*.002) = 96.
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(base)
        val out = FloatArray(48_010) { index ->
            dsp.process(if (index == 0) 1f else 0f, 0)
        }
        assertEquals(1.0, out[24_000].toDouble(), 1e-3, "captured impulse replays at loop start")
        assertEquals(0.0, out[47_904].toDouble(), 1e-5, "no splice before the last 96 samples")
        assertEquals(0.5, out[47_952].toDouble(), 0.03, "remain=48 -> splice weight .5")
        assertEquals(1.0, out[47_999].toDouble(), 0.02, "remain=1 -> ~1.0 of loop start")

        // Rate change while active carries capture/loop position: capture an impulse at position
        // 1000 of a 24 000-frame loop, play it once, shrink the loop to rate 4 (12 000 frames) at
        // frame 25 000. Target keeps loopPos %= newLoop = 1000, so the impulse plays immediately.
        val carry = AutoMixEffectDsp()
        carry.configure(sampleRate, 1)
        carry.apply(base)
        val carryOut = FloatArray(25_001)
        for (index in 0..25_000) {
            if (index == 25_000) carry.apply(base.copy(repeaterRate = 4f))
            carryOut[index] = carry.process(if (index == 1_000) 1f else 0f, 0)
        }
        assertTrue(carryOut[25_000] > 0.9f, "rate change must carry the captured buffer and loop position: " + carryOut[25_000])
    }

    @Test
    fun gaterAndFlangerLfoPhasesAdvanceOnRemixLanesWhileSwitchedOff() {
        val sampleRate = 48_000
        // rate index 7 -> LFO_BEATS[7] = 1 beat = 24 000 frames at 120 BPM; after 6 000 idle
        // frames the phase is pi/2 (sin = 1). lfo_phase_sync=1 restarts both phases at frame 0.
        val idle = AutoMixEffectSettings(
            gaterOn = false, gaterRateHz = 7f, gaterDepth = 1f, gaterPulseWidth = 0.5f,
            flangerOn = false, flangerRate = 7f, flangerDepth = 1f, flangerCenter = 0f,
            flangerFeedback = 0f, flangerMix = 1f, beatsPerMinute = 120f, lfoPhaseSync = true,
        )
        val gaterDsp = AutoMixEffectDsp()
        gaterDsp.configure(sampleRate, 1)
        gaterDsp.apply(idle)
        repeat(6_000) { gaterDsp.process(0f, 0) }
        gaterDsp.apply(idle.copy(gaterOn = true))
        assertEquals(1.0, gaterDsp.process(1f, 0).toDouble(), 1e-4, "gater phase at switch-on")

        // At phase pi/2 and depth=1/center=0 the flanger tap is ~2.35 ms (113 samples) away, so
        // the first 50 samples after switching on are silent and by 200 the step passes.
        val flangerDsp = AutoMixEffectDsp()
        flangerDsp.configure(sampleRate, 1)
        flangerDsp.apply(idle)
        repeat(6_000) { flangerDsp.process(0f, 0) }
        flangerDsp.apply(idle.copy(flangerOn = true))
        val flanged = FloatArray(220) { flangerDsp.process(1f, 0) }
        assertTrue(kotlin.math.abs(flanged[50]) < 0.01f, "flanger tap must still be empty at +50: " + flanged[50])
        assertTrue(flanged[200] > 0.9f, "flanger tap after phase advance passes the step by +200: " + flanged[200])
    }

    private fun renderFilters(styleId: Int, bars: Int, bpm: Double = 120.0): AutoMixStyleFilters {
        val def = style(styleId)
        val duration = bars * 4.0 * 60.0 / bpm
        val dynamic = CupertinoAutoMixBridge.dynamicBeatLengthSec(bpm)
        val program = PureDataRenderer().render(
            RenderRequest(
                style = def,
                outgoingRegion = TimeRegion(0.0, duration),
                incomingRegion = TimeRegion(0.0, duration),
                outgoingBpm = bpm,
                incomingBpm = bpm,
                transitionSeconds = duration,
                outgoingDynamicBeatLengthSec = dynamic,
                incomingDynamicBeatLengthSec = dynamic,
            ),
        )
        return AutoMixStyleFilters(
            durationSeconds = duration,
            outgoing = CupertinoAutoMixBridge.laneFilter(program.outgoing),
            incoming = CupertinoAutoMixBridge.laneFilter(program.incoming),
            outgoingRamps = LaneExpander.resolveRamps(def, true, 0.0, duration, bpm, dynamic),
            incomingRamps = LaneExpander.resolveRamps(def, false, 0.0, duration, bpm, dynamic),
        )
    }

    @Test
    fun mainFilterActivationFollowsTargetInstructionFlagsAndSampleRateThreshold() {
        // Target TahoeDsp27 L243-265: hasHp/hasLp are instruction flags; the main filter is active
        // when fc is in (10, sr*0.4995) for HP or (0, sr*0.4995) for LP. The DSPGraph defaults
        // 22 kHz / 10 Hz are bypassed only when the lane has no matching instruction.
        val f15 = renderFilters(15, 4)
        val out15 = autoMixFilterAt(0f, f15, f15.outgoing)!!
        assertTrue(out15.highPassEnabled == true, "style 15 outgoing is HI_PASS only")
        assertFalse(out15.lowPassEnabled == true, "style 15 outgoing has no LOW_PASS")
        val in15 = autoMixFilterAt(0f, f15, f15.incoming)!!
        assertTrue(in15.lowPassEnabled == true, "style 15 incoming has LOW_PASS")
        assertTrue(in15.highPassEnabled == true, "style 15 incoming has HI_PASS")

        val f16 = renderFilters(16, 4)
        val out16 = autoMixFilterAt(0f, f16, f16.outgoing)!!
        assertTrue(out16.lowPassEnabled == true, "style 16 outgoing has LOW_PASS")
        assertFalse(out16.highPassEnabled == true, "style 16 outgoing has no HI_PASS")
        assertEquals(20_000f, out16.lowPassHz, 1e-3f)

        // 17-20 only have REMIX_FX filters, so the main lane HP/LP flags are false (target
        // hasHp/hasLp false) even though the settings carry the DSPGraph default cutoffs.
        for (id in listOf(17, 19, 20)) {
            val f = renderFilters(id, 8)
            val sampled = autoMixFilterAt(0.5f, f, f.outgoing)!!
            assertFalse(sampled.lowPassEnabled == true, "style $id outgoing main low-pass flag")
            assertFalse(sampled.highPassEnabled == true, "style $id outgoing main high-pass flag")
        }

        // 20 kHz is the LP start cutoff of styles 8/9/12/15/16: with the instruction flag it is
        // active at 48 kHz (20000 < 48000*0.4995 = 23976), not bypassed by the old 19.5 kHz rule.
        val dsp = AutoMixFilterDsp()
        dsp.configure(48_000, 2)
        dsp.apply(AutoMixFilterSettings(lowPassHz = 20_000f, lowPassEnabled = true))
        assertFalse(dsp.isBypassed, "20 kHz LP must be active at 48 kHz")
        val off = AutoMixFilterDsp()
        off.configure(48_000, 2)
        off.apply(AutoMixFilterSettings(lowPassHz = 22_000f, lowPassEnabled = false))
        assertTrue(off.isBypassed, "no LOW_PASS instruction -> bypass")
        val high = AutoMixFilterDsp()
        high.configure(48_000, 2)
        high.apply(AutoMixFilterSettings(highPassHz = 20_000f, highPassEnabled = true))
        assertFalse(high.isBypassed, "20 kHz HP must be active at 48 kHz")
    }

    @Test
    fun bmStylesCarryExactSongTimeFilterRampsAndEvaluateLikeTahoeDsp27() {
        // BM 8/9/12 filter values at the target's song-time evaluation points (TahoeDsp27 evaluates
        // the exact curves every 64 frames). These hard-coded values follow the catalog curves:
        // ease-out-2 = 1-(1-u)^2, ease-in-4 = u^4, ease-out-0.5 = sqrt(u).
        val f8 = renderFilters(8, 4) // 8 s
        assertTrue(f8.outgoingRamps.isNotEmpty())
        assertTrue(f8.incomingRamps.isNotEmpty())
        val in8 = autoMixFilterSettingsAtSongTime(f8.incomingRamps, 1.6)
        // HP 20 kHz -> 10 Hz ease-out-2 at u=0.2; LP 1.2 kHz -> 20 kHz ease-in-4 at u=0.2.
        assertEquals(12_803.6f, in8.highPassHz, 0.2f)
        assertEquals(1_230.08f, in8.lowPassHz, 0.2f)
        assertTrue(in8.highPassEnabled == true)
        assertTrue(in8.lowPassEnabled == true)
        val out8 = autoMixFilterSettingsAtSongTime(f8.outgoingRamps, 1.6)
        assertEquals(12_872.0f, out8.lowPassHz, 0.2f)
        assertFalse(out8.highPassEnabled == true)

        val f9 = renderFilters(9, 4) // 8 s; incoming LP 0..6 s, outgoing HP 4..6 s
        val in9 = autoMixFilterSettingsAtSongTime(f9.incomingRamps, 1.6)
        assertEquals(10_811.56f, in9.lowPassHz, 1.0f)
        val out9a = autoMixFilterSettingsAtSongTime(f9.outgoingRamps, 4.5)
        assertEquals(110.0f, out9a.highPassHz, 0.1f)
        val out9b = autoMixFilterSettingsAtSongTime(f9.outgoingRamps, 5.0)
        assertEquals(147.28f, out9b.highPassHz, 0.2f)

        val f12 = renderFilters(12, 8) // 16 s; filters 4..12 s
        val out12 = autoMixFilterSettingsAtSongTime(f12.outgoingRamps, 8.0)
        assertEquals(5_150.0f, out12.lowPassHz, 0.5f)
        val in12 = autoMixFilterSettingsAtSongTime(f12.incomingRamps, 8.0)
        // 20000 + (10 - 20000) * 0.75 = 5007.5 (ease-out-2 at u = 0.5).
        assertEquals(5_007.5f, in12.highPassHz, 0.5f)
        assertEquals(2_375.0f, in12.lowPassHz, 0.5f)
    }

    private fun assertIncomingInert(effects: AutoMixStyleEffects, label: String) {
        val lane = effects.incoming
        assertNotNull(lane, "$label incoming effect lane should exist (REMIX_FX bpm/lfo)")
        assertFalse(lane.isEmpty, "$label incoming effect lane should not be empty")
        val sampled = autoMixEffectAt(0.5f, effects, lane) ?: error("$label incoming should sample")
        assertFalse(sampled.repeaterOn, "$label incoming repeater")
        assertFalse(sampled.gaterOn, "$label incoming gater")
        assertFalse(sampled.flangerOn, "$label incoming flanger")
        assertFalse(sampled.reverbOn, "$label incoming reverb")
        assertTrue(sampled.remixFxEnabled == true, "$label hasRemixFx flag")
        assertEquals(1f, sampled.dryGain, 1e-6f)
        assertEquals(0f, sampled.wetGain, 1e-6f)
        assertEquals(0f, sampled.delayDryWet, 1e-6f)
        assertFalse(sampled.wetBranchEnabled, "$label incoming wet branch")
    }
}
