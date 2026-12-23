package dev.amenhancer.module.hook

import com.apple.android.music.ttml.javanative.model.SongInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtmlNativeParserTest {

    @Test fun `opaque payload keeps native identity and checks liveness after release`() {
        val native = requireNotNull(parserWith(SongInfo.SongInfoNative::class.java))
        val adapter = OpaqueTtmlParser(native)
        val pointer = SongInfo.SongInfoPtr()
        val payload = requireNotNull(adapter.wrap(pointer, 42))
        assertEquals(42L, adapter.adamIdOf(payload))
        assertTrue(adapter.isAlive(payload))
        assertTrue(adapter.wrap(pointer) === payload)
        assertFalse(adapter.bindAdamId(payload, 99))
        pointer.address = 0L
        assertFalse(adapter.isAlive(payload))
        assertFalse(adapter.isValid(payload))
        assertNull(adapter.adamIdOf(payload))
        assertFalse(adapter.bindAdamId(payload, 42))
    }

    private fun parserWith(nativeFixture: Class<*>): TtmlNativeParser? =
        TtmlNativeParser.create(
            ptrClass = SongInfo.SongInfoPtr::class.java,
            nativeClass = nativeFixture,
        )

    @Test
    fun `create builds the wrapper from the resolved surface`() {
        val parser = parserWith(SongInfo.SongInfoNative::class.java)

        assertNotNull(parser)
    }

    @Test
    fun `create returns null when the native surface is incomplete`() {
        val parser = TtmlNativeParser.create(
            ptrClass = SongInfo.SongInfoPtr::class.java,
            nativeClass = IncompleteNativeFixture::class.java,
        )

        assertNull(parser)
    }

    @Test
    fun `create fails closed without a JavaCPP liveness surface`() {
        val parser = TtmlNativeParser.create(
            ptrClass = PointerlessFixture::class.java,
            nativeClass = SongInfo.SongInfoNative::class.java,
        )

        assertNull(parser)
    }

    @Test
    fun `pointer validity requires sections`() {
        val parser = requireNotNull(parserWith(SongInfo.SongInfoNative::class.java))

        val ptr = SongInfo.SongInfoPtr()
        assertNotNull(ptr)
        // Fixture sections are empty (size 0) so the pointer is invalid.
        assertFalse(parser.isValid(ptr))
        // The fixture SongInfoNative reports adam id 0.
        assertEquals(0L, parser.adamIdOf(ptr))
    }

    @Test
    fun `null and foreign pointers are never valid or alive`() {
        val parser = requireNotNull(parserWith(SongInfo.SongInfoNative::class.java))

        assertFalse(parser.isValid(null))
        assertFalse(parser.isValid("not a pointer"))
        assertFalse(parser.isAlive(null))
        assertFalse(parser.isAlive("not a pointer"))
    }

    private class IncompleteNativeFixture {
        // No getSections / getAdamId surface.
        fun unrelated() = Unit
    }

    private class PointerlessFixture {
        fun get(): SongInfo.SongInfoNative = SongInfo.SongInfoNative()
    }
}
