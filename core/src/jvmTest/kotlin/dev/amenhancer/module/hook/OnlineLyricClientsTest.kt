package dev.amenhancer.module.hook

import dev.amenhancer.module.lyrics.CustomLyricsFilePolicy
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import dev.amenhancer.module.lyrics.source.LyricHttpTransport
import dev.amenhancer.module.lyrics.source.AmllTtmlClient
import dev.amenhancer.module.lyrics.source.AmLyricsClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnlineLyricClientsTest {

    private class FakeTransport(
        var getResult: String? = null,
        val getResults: MutableList<String?> = mutableListOf(),
    ) : LyricHttpTransport {
        val getUrls = mutableListOf<String>()

        override fun get(url: String): String? {
            getUrls += url
            return if (getResults.isNotEmpty()) getResults.removeAt(0) else getResult
        }

    }

    @Test
    fun `amll client fetches the exact adam id ttml url`() {
        val ttml = "<tt><body><div><p>lyrics</p></div></body></tt>"
        val transport = FakeTransport(getResult = ttml)
        val client = AmllTtmlClient(transport)

        assertEquals(ttml, client.fetch(42L))
        assertEquals(
            "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/refs/heads/main/am-lyrics/42.ttml",
            transport.getUrls.single(),
        )
    }

    @Test
    fun `amll client returns null when the transport fails`() {
        val transport = FakeTransport(getResult = null)
        assertNull(AmllTtmlClient(transport).fetch(42L))
    }

    @Test
    fun `am lyrics client resolves an id and encodes the indexed path`() {
        val index = """
            {"version":2,"entries":[
              {"appleMusicIds":[1609445854],"titles":["みずいろの雨"],"artists":["八神纯子"],
               "path":"am-lyrics/八神纯子 - みずいろの雨 - 1609445854.ttml",
               "sizeBytes":${ttml.toByteArray().size},"sha256":"$hash"}
            ]}
        """.trimIndent()
        val transport = FakeTransport(
            getResults = mutableListOf(index, ttml),
        )

        assertEquals(ttml, AmLyricsClient(transport).fetch(1609445854L))
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/Zennmn/am-lyrics/main/index-v2.json",
                "https://raw.githubusercontent.com/Zennmn/am-lyrics/main/" +
                    "am-lyrics/%E5%85%AB%E7%A5%9E%E7%BA%AF%E5%AD%90%20-%20" +
                    "%E3%81%BF%E3%81%9A%E3%81%84%E3%82%8D%E3%81%AE%E9%9B%A8%20-%20" +
                    "1609445854.ttml",
            ),
            transport.getUrls,
        )
    }

    private val ttml = "<tt><body><p><span>lyrics</span></p></body></tt>"
    private val hash = CustomLyricsFilePolicy.sha256(ttml.toByteArray())
    private val entry = """{"appleMusicIds":[42,7335408332109193189],"titles":["Song"],"artists":["Artist"],
        "displayName":"Song","enabled":true,"path":"am-lyrics/42.ttml",
        "sizeBytes":${ttml.toByteArray().size},"sha256":"$hash"}"""

    private fun index(entries: String) = """{"version":2,"entries":[$entries]}"""

    @Test
    fun `am lyrics resolves every id including a 19 digit integer`() {
        val parsed = AmLyricsClient.parseIndex(index(entry))!!
        val ids = listOf(42L, 7_335_408_332_109_193_189L)
        assertEquals(ids, parsed.entries.single().appleMusicIds)
        for (id in ids) assertEquals(parsed.entries.single(), parsed.entryFor(id))
        val transport = FakeTransport(getResults = mutableListOf(index(entry), ttml))
        assertEquals(ttml, AmLyricsClient(transport).fetch(ids.last()))
        assertEquals("${AmLyricsClient.AM_LYRICS_BASE}/am-lyrics/42.ttml", transport.getUrls.last())
    }

    @Test
    fun `am lyrics requires a v2 index with integer id arrays and unique ids and paths`() {
        val ids = "[42,7335408332109193189]"
        assertNull(AmLyricsClient.parseIndex("""{"version":1,"layout":"artist-title-id","entries":[]}"""))
        assertNull(AmLyricsClient.parseIndex("""{"version":2,"entries":{}}"""))
        assertNull(AmLyricsClient.parseIndex(index(entry.replace("\"appleMusicIds\":$ids,", ""))))
        for (invalid in listOf("null", "42", "{}", "[null]", "[0]", "[-1]", "[true]", "[1.5]", "[1.0]", "[\"42\"]")) {
            assertNull(invalid, AmLyricsClient.parseIndex(index(entry.replace(ids, invalid))))
        }
        val other = entry.replace("42.ttml", "other.ttml").replace(ids, "[7335408332109193189]")
        assertNull(AmLyricsClient.parseIndex(index("$entry,$other")))
        val noIds = entry.replace(ids, "[]")
        assertNull(AmLyricsClient.parseIndex(index("$entry,$noIds")))
        assertNull(AmLyricsClient.parseIndex(index("$other,${noIds.replace("42.ttml", "OTHER.ttml")}")))
    }

    @Test
    fun `am lyrics rejects invalid file metadata and field types`() {
        val size = ttml.toByteArray().size.toString()
        for (invalid in listOf("0", (TtmlInputPolicy.MAX_TTML_BYTES + 1).toString(), "1.5", "\"$size\"")) {
            assertNull(AmLyricsClient.parseIndex(index(entry.replace("\"sizeBytes\":$size", "\"sizeBytes\":$invalid"))))
        }
        assertNull(AmLyricsClient.parseIndex(index(entry.replace(hash, "g".repeat(64)))))
        assertNull(AmLyricsClient.parseIndex(index(entry.replace("true", "\"true\""))))
        assertNull(AmLyricsClient.parseIndex(index(entry.replace("\"displayName\":\"Song\"", "\"displayName\":1"))))
        assertNull(AmLyricsClient.parseIndex(index(entry.replace(".ttml", ".txt"))))
    }

    @Test
    fun `am lyrics client fails open for missing ids and malformed paths`() {
        val missing = FakeTransport(getResult = index(entry))
        assertNull(AmLyricsClient(missing).fetch(43L))
        assertEquals(listOf(AmLyricsClient.AM_LYRICS_INDEX_URL), missing.getUrls)

        val malformed = FakeTransport(getResult = index(entry.replace("42.ttml", "../outside.ttml")))
        assertNull(AmLyricsClient(malformed).fetch(42L))
        assertEquals(listOf(AmLyricsClient.AM_LYRICS_INDEX_URL), malformed.getUrls)
    }

    @Test
    fun `am lyrics client fails open for malformed index and disabled entries`() {
        val malformed = FakeTransport(getResult = "not json")
        assertNull(AmLyricsClient(malformed).fetch(42L))
        assertEquals(listOf(AmLyricsClient.AM_LYRICS_INDEX_URL), malformed.getUrls)

        val disabled = FakeTransport(getResult = index(entry.replace("true", "false")))
        assertNull(AmLyricsClient(disabled).fetch(42L))
        assertEquals(listOf(AmLyricsClient.AM_LYRICS_INDEX_URL), disabled.getUrls)
    }

}
