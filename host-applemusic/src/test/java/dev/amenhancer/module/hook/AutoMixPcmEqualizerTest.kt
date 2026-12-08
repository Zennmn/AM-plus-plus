package dev.amenhancer.module.hook

import dev.amenhancer.module.automix.AutoMixEq
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMixPcmEqualizerTest {
    @Test fun `neutral and incomplete buffers are passed through without a copy`() {
        val (eq, processor) = processor()
        val format = Format(192_000, 2, 4)
        assertSame(format, processor.configure(format))
        assertTrue(processor.isActive())
        processor.flush()
        eq.target = AutoMixEq(low = -0f)
        val input = ByteBuffer.allocateDirect(32).apply { position(8); limit(24) }
        processor.queueInput(input)
        assertSame(input, processor.getOutput())
        assertEquals(8, input.position())
        input.position(input.limit())
        assertFalse(processor.getOutput().hasRemaining())

        eq.target = AutoMixEq(low = -12f)
        input.limit(29) // partial stereo frame
        processor.queueInput(input)
        assertSame(input, processor.getOutput())
    }

    @Test fun `float EQ preserves sub PCM16 amplitudes and independent channels`() {
        val (eq, processor) = processor()
        val rate = 48_000
        processor.configure(Format(rate, 2, 4))
        processor.flush()
        eq.target = AutoMixEq(low = -12f)
        val frames = 4_800
        val input = ByteBuffer.allocateDirect(3 + frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        input.position(3)
        repeat(frames) { frame ->
            input.putFloat((1e-6 * sin(2 * PI * 120 * frame / rate)).toFloat()).putFloat(0f)
        }
        input.position(3)
        input.order(ByteOrder.BIG_ENDIAN)
        processor.queueInput(input)
        val output = processor.getOutput()
        assertEquals(ByteOrder.BIG_ENDIAN, input.order())
        assertFalse(input.hasRemaining())
        assertEquals(ByteOrder.LITTLE_ENDIAN, output.order())
        assertEquals(frames * 8, output.remaining())
        var peak = 0f
        repeat(frames) { frame ->
            val left = output.float
            if (frame > frames / 2) peak = maxOf(peak, kotlin.math.abs(left))
            assertEquals(0f, output.float, 0f)
        }
        assertTrue("low band peak $peak", peak in 2.4e-7f..2.7e-7f)
    }

    @Test fun `same processor switches from float to pcm16 and bypasses unknown encodings`() {
        val (eq, processor) = processor()
        processor.configure(Format(96_000, 2, 4))
        processor.flush()
        processor.configure(Format(44_100, 1, 2))
        processor.flush()
        assertEquals(2, eq.encoding)
        eq.target = AutoMixEq(low = -12f)
        val input = ByteBuffer.allocateDirect(8820).order(ByteOrder.LITTLE_ENDIAN)
        repeat(4410) { frame -> input.putShort((16_000 * sin(2 * PI * 120 * frame / 44_100)).toInt().toShort()) }
        input.flip()
        processor.queueInput(input)
        val output = processor.getOutput()
        assertEquals(8820, output.remaining())
        output.position(4410)
        var peak = 0
        while (output.hasRemaining()) peak = maxOf(peak, kotlin.math.abs(output.short.toInt()))
        assertTrue("PCM16 low band peak $peak", peak in 3900..4200)
        eq.resetGain()
        input.rewind()
        processor.queueInput(input)
        assertSame(input, processor.getOutput())
        val unknown = Format(44_100, 1, 3)
        assertSame(unknown, processor.configure(unknown))
        assertFalse(processor.isActive())
    }

    private fun processor(): Pair<AutoMixPcmEqualizer, Processor> {
        val format = Format::class.java.name
        val processor = Processor::class.java
        val methods = mapOf("processorConfigure" to mapOf(
            "owner" to processor.name, "name" to "configure", "parameters" to listOf(format),
            "returns" to format, "static" to false, "invocationOnly" to true,
        ))
        val fields = mapOf(
            "processorEmpty" to mapOf("owner" to processor.name, "name" to "EMPTY_BUFFER",
                "type" to ByteBuffer::class.java.name, "static" to true),
            "pcmChannels" to mapOf("owner" to format, "name" to "channels", "type" to "int"),
            "pcmEncoding" to mapOf("owner" to format, "name" to "encoding", "type" to "int"),
            "pcmRate" to mapOf("owner" to format, "name" to "rate", "type" to "int"),
        )
        val members = FragmentProfileMembers(processor.classLoader!!,
            JSONObject(mapOf("methods" to methods, "fields" to fields)), "testEQ", FragmentMemberRequirements())
        val eq = AutoMixPcmEqualizer(members)
        return eq to eq.proxy as Processor
    }

    interface Processor {
        fun configure(format: Format): Format
        fun isActive(): Boolean
        fun flush()
        fun queueInput(input: ByteBuffer)
        fun getOutput(): ByteBuffer

        companion object {
            @JvmField val EMPTY_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0)
        }
    }

    class Format(@JvmField val rate: Int, @JvmField val channels: Int, @JvmField val encoding: Int)
}
