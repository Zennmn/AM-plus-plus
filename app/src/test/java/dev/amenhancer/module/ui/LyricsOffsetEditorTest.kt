package dev.amenhancer.module.ui

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsOffsetEditorTest {
    @Test fun `manual input accepts exact milliseconds and rejects invalid or overflowing values`() {
        assertEquals(0, parseLyricsOffset("0"))
        assertEquals(7, parseLyricsOffset(" +7 "))
        assertEquals(-83, parseLyricsOffset("−83"))
        assertEquals(Int.MIN_VALUE, parseLyricsOffset("-2147483648"))
        assertEquals(Int.MAX_VALUE, parseLyricsOffset("2147483647"))
        for (invalid in listOf("", "-", "1.5", "1 ms", "2147483648", "-2147483649")) {
            assertNull(parseLyricsOffset(invalid))
        }
    }

    @Test fun `steps preserve arbitrary milliseconds and saturate at integer limits`() {
        assertEquals(-33, adjustedOffset(17, earlier = true))
        assertEquals(17, adjustedOffset(-33, earlier = false))
        assertEquals(0, adjustedOffset(50, earlier = true))
        assertEquals(Int.MIN_VALUE, adjustedOffset(Int.MIN_VALUE + 49, earlier = true))
        assertEquals(Int.MAX_VALUE, adjustedOffset(Int.MAX_VALUE - 49, earlier = false))
        assertEquals(Int.MIN_VALUE, adjustedOffset(Int.MIN_VALUE, earlier = true))
        assertEquals(Int.MAX_VALUE, adjustedOffset(Int.MAX_VALUE, earlier = false))
    }

    @Test fun `offset display signs nonzero values without narrowing the effective total`() {
        for (locale in listOf(Locale.ENGLISH, Locale.CHINESE)) {
            assertEquals("+150 ms", formatLyricsOffset(150, locale))
            assertEquals("0 ms", formatLyricsOffset(0, locale))
            assertEquals("−50 ms", formatLyricsOffset(-50, locale))
            assertEquals("+2147483648 ms", formatLyricsOffset(Int.MAX_VALUE + 1L, locale))
            assertEquals("−9223372036854775808 ms", formatLyricsOffset(Long.MIN_VALUE, locale))
        }
    }
}
