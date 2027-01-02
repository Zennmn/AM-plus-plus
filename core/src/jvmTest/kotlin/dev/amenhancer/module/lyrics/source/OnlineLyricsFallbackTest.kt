package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.lyrics.AmllTtmlFormatConverter
import dev.amenhancer.module.lyrics.CustomLyricsFilePolicy
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsTextMatch
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class OnlineLyricsFallbackTest {
    private val word = """<tt xmlns:itunes="urn" itunes:timing="Word"><body><p><span begin="0s" end="1s">Hi</span></p></body></tt>"""
    private val line = "<tt><body><p>Hi</p></body></tt>"
    private val details = CurrentSongDetails(42, "Ｓong (feat. B)", "A")
    private val query = LyricsTextMatch("Song", "B & A")
    private val hash = CustomLyricsFilePolicy.sha256(word.toByteArray())
    private val size = word.length
    private val index = """{"version":2,"entries":[
        {"appleMusicIds":[],"titles":["曲","Song"],"artists":["甲","A & B"],
        "path":"am-lyrics/song.ttml","sizeBytes":$size,"sha256":"$hash"}]}"""

    private class Transport(val reply: (String) -> String?) : LyricHttpTransport {
        val calls = mutableListOf<String>()
        val tags = mutableListOf<String?>()
        override fun get(url: String): String? {
            calls += url
            return reply(url)
        }
        override fun getResponse(url: String, ifNoneMatch: String?): LyricHttpResponse? {
            tags += ifNoneMatch
            if (ifNoneMatch == "v1") return LyricHttpResponse(304, null)
            return get(url)?.let { LyricHttpResponse(200, it.toByteArray(), "v1") }
        }
    }

    private fun resolver(http: Transport) = AutoLyricsSourceResolver.fixed(
        AmllTtmlClient(http), AmLyricsClient(http), LunabeatClient(http, cache = LunabeatCatalogCache { null }),
    )

    @Test fun allIdsPrecedeTextIncludingCacheAndManualAcceptsLines() {
        val calls = mutableListOf<String>()
        val first = AutoLyricsSource("first", { calls += "text1"; line }) { calls += "id1"; null }
        val second = AutoLyricsSource("second", { calls += "text2"; word }) { calls += "id2"; null }
        val order = listOf("first", "second")
        val exact = AutoLyricsSourceResolver(listOf(first, second.copy(fetch = { calls += "id2"; word })))
        val cache = mapOf("first" to AutoLyricsCandidate("first", word, textMatch = details.textMatch()))
        assertEquals("second", exact.fetch(42, order, details, cache)?.source)
        assertEquals(listOf("id1", "id2"), calls)
        calls.clear()
        val lookup = AutoLyricsSourceResolver(listOf(first, second))
        assertEquals("second", lookup.fetch(42, order, details)?.source)
        assertEquals(listOf("id1", "id2", "text1", "text2"), calls)
        calls.clear()
        assertSame(cache["first"], lookup.fetch(42, order, details, cache))
        assertEquals(listOf("id1", "id2"), calls)
        calls.clear()
        assertEquals(line, lookup.fetchSelected(42, "first", details)?.ttml)
        assertEquals(listOf("id1", "text1"), calls)
        calls.clear()
        assertNull(lookup.fetch(42, order, details.copy(artist = " ")))
        assertEquals(listOf("id1", "id2"), calls)
    }

    @Test fun aliasesAndVersionIsolation() {
        val catalog = AmLyricsClient.parseIndex(index)!!
        val parsed = catalog.entries.single()
        assertTrue(parsed.appleMusicIds.isEmpty())
        assertNull(catalog.entryFor(42))
        assertSame(parsed, catalog.entryFor(query))
        assertEquals("曲 - 甲", parsed.displayName)
        assertEquals(listOf("曲", "Song"), parsed.titles)
        assertEquals(listOf("甲", "A & B"), parsed.artists)
        assertNull(AmLyricsClient.parseIndex(index.replace("""["曲","Song"]""", "[1]")))
        val matcher = LyricsTextMatcher(query)
        for (version in listOf("Live", "Remix", "Acoustic", "Instrumental", "Off Vocal", "伴奏", "翻唱", "Cover", "Demo")) {
            assertFalse(matcher.matches(listOf("Song", "Song ($version)"), listOf("A ft. B")))
        }
        assertTrue(matcher.matches(listOf("“ＳＯＮＧ”【featuring B】"), listOf("A")))
        assertFalse(matcher.matches(listOf("Song"), listOf("A / C")))
        val other = parsed.copy(path = "am-lyrics/other.ttml", appleMusicIds = listOf(2L))
        assertSame(other, AmLyricsIndex(listOf(other)).entryFor(query))
        assertNull(AmLyricsIndex(listOf(parsed, other)).entryFor(query))
    }

    @Test fun idlessMatchKeepsQueryAndChecksDownloadSizeAndHash() {
        for (body in listOf(word, "$word ", word.replace("Hi", "Ho"))) {
            val http = Transport { if (it == AmLyricsClient.AM_LYRICS_INDEX_URL) index else body }
            val candidate = resolver(http).fetch(42, listOf(CustomLyricsSources.AM_LYRICS), details)
            assertEquals(listOf(AmLyricsClient.AM_LYRICS_INDEX_URL,
                "${AmLyricsClient.AM_LYRICS_BASE}/am-lyrics/song.ttml"), http.calls)
            if (body == word) {
                assertEquals(word, candidate?.ttml)
                assertEquals(details.textMatch(), candidate?.textMatch)
            } else {
                assertNull(candidate)
            }
        }
    }

    @Test fun bracketedFeatureKeepsTheFollowingTitleAndVersion() {
        val artists = listOf("Lil Nas X", "Billy Ray Cyrus")
        for (credit in listOf("(feat. Billy Ray Cyrus)", "[ft. Billy Ray Cyrus]", "（featuring Billy Ray Cyrus）", "【feat. Billy Ray Cyrus】")) {
            val matcher = LyricsTextMatcher(LyricsTextMatch("Old Town Road $credit [Remix]", "Lil Nas X"))
            assertTrue(matcher.matches(listOf("Old Town Road [Remix]"), artists))
            assertTrue(matcher.matches(listOf("Old Town Road [Remix]"), listOf("Lil Nas X & Billy Ray Cyrus")))
            assertFalse(matcher.matches(listOf("Old Town Road"), artists))
        }
        val subtitle = LyricsTextMatcher(LyricsTextMatch("Song (feat. B) - Part Two", "A"))
        assertTrue(subtitle.matches(listOf("Song - Part Two feat. B"), listOf("A")))
    }

    @Test fun bilingualArtistCreditsMatchWithoutRelaxingSingleScriptNames() {
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Sick Of You", "JUDE")).matches(listOf("Sick Of You"), listOf("JUDE曾若华")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Sick Of You", "曾若华")).matches(listOf("Sick Of You"), listOf("JUDE曾若华")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "G.E.M.")).matches(listOf("Song"), listOf("G.E.M.邓紫棋")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "Eason Chan")).matches(listOf("Song"), listOf("陈奕迅 (Eason Chan)")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "JUDE 曾若华")).matches(listOf("Song"), listOf("JUDE曾若华")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "JUDE & B")).matches(listOf("Song"), listOf("JUDE曾若华 / B")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song", "JUDE张学友")).matches(listOf("Song"), listOf("JUDE曾若华")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song", "A")).matches(listOf("Song"), listOf("A B")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song", "中島")).matches(listOf("Song"), listOf("中島 美嘉")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("空", "加藤 ミリヤ")).matches(listOf("空"), listOf("加藤ミリヤ")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "宇多田 ヒカル")).matches(listOf("Song"), listOf("宇多田ヒカル")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "浜崎 あゆみ")).matches(listOf("Song"), listOf("浜崎あゆみ")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("空", "加藤 / ミリヤ")).matches(listOf("空"), listOf("加藤ミリヤ")))
    }

    @Test fun bracketedExplicitMarkerDoesNotBlockMatchOrAffectOtherVersions() {
        val matcher = LyricsTextMatcher(LyricsTextMatch("Complicated", "CREAM"))
        for (tag in listOf("(Explicit)", "[Explicit]", "（Explicit）", "【Explicit】", "(Explicit Version)", "[Explicit Edit]")) {
            assertTrue(tag, matcher.matches(listOf("Complicated $tag"), listOf("CREAM")))
        }
        assertFalse(matcher.matches(listOf("Complicated (mixed|Explicit)"), listOf("CREAM")))
        assertFalse(matcher.matches(listOf("Complicated (Clean)"), listOf("CREAM")))
        assertFalse(matcher.matches(listOf("Complicated (Remix) (Explicit)"), listOf("CREAM")))

        val featured = LyricsTextMatcher(LyricsTextMatch("WAP (feat. Megan Thee Stallion)", "Cardi B"))
        assertTrue(featured.matches(listOf("WAP (feat. Megan Thee Stallion) (Explicit)"), listOf("Cardi B")))
        assertTrue(featured.matches(listOf("WAP (Explicit) (feat. Megan Thee Stallion)"), listOf("Cardi B")))

        val literal = LyricsTextMatcher(LyricsTextMatch("Explicit", "Artist"))
        assertTrue(literal.matches(listOf("Explicit"), listOf("Artist")))
        assertFalse(literal.matches(listOf("Other"), listOf("Artist")))

        val collab = LyricsTextMatcher(LyricsTextMatch("火狱骑行", "Sān-Z, HOYO-MiX & Philip Strand"))
        assertFalse(collab.matches(listOf("火狱骑行"), listOf("三Z-STUDIO / HOYO-MiX")))
        assertTrue(collab.matches(listOf("火狱骑行"), listOf("三Z-STUDIO / HOYO-MiX"), allowSharedArtist = true))
        assertFalse(collab.matches(listOf("火狱骑行"), listOf("法厄同"), allowSharedArtist = true))
        assertFalse(collab.matches(listOf("火狱骑行 (Remix)"), listOf("三Z-STUDIO / HOYO-MiX"), allowSharedArtist = true))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song", "A")).matches(listOf("Song"), listOf("B"), allowSharedArtist = true))
    }

    @Test fun equivalentVersionsMatchAcrossLanguagesAndAliases() {
        val groups = listOf(
            listOf("Live", "现场版", "現場"),
            listOf("Instrumental", "Off Vocal", "Karaoke", "伴奏"),
            listOf("Cover", "翻唱"),
            listOf("Remaster", "Remastered"),
        )
        for (group in groups) {
            val aliases = group.map { "Song ($it)" }
            val matcher = LyricsTextMatcher(LyricsTextMatch(aliases.first(), "A"))
            for (alias in aliases) assertTrue(alias, matcher.matches(listOf(alias), listOf("A")))
            assertTrue(matcher.matches(aliases, listOf("A")))
            assertFalse(matcher.matches(aliases + "Song", listOf("A")))
            assertFalse(matcher.matches(aliases + "Song (Remix)", listOf("A")))
        }
    }

    @Test fun amLyricsRequiresNonemptyOrderedStringAliases() {
        for (aliases in listOf("""["曲","Song"]""", """["甲","A & B"]""")) {
            for (invalid in listOf("null", "[]", """[" "]""", """["ok",42]""")) {
                assertNull(AmLyricsClient.parseIndex(index.replace(aliases, invalid)))
            }
        }
        val repeated = index.replace("""["曲","Song"]""", """[" 曲 ","","Song","曲"]""")
            .replace("""["甲","A & B"]""", """["甲","A & B"," 甲 "]""")
            .replace("\"path\"", "\"displayName\":\"  \",\"path\"")
        assertEquals(AmLyricsClient.parseIndex(index), AmLyricsClient.parseIndex(repeated))
    }

    @Test fun lunabeatAllowsNullTitle() {
        val manifest = """{"schemaVersion":2,"revision":"r","index":"songs.json"}"""
        val songs = """{"schemaVersion":2,"revision":"r","songs":[
            {"title":null,"artists":["A"],"sourceIds":{"appleMusicId":["42"]},"path":"lyrics/song.ttml","sha256":"$hash"}]}"""
        assertEquals("", LunabeatClient.parseCatalog(manifest, songs)?.entryFor(42)?.title)
    }

    @Test fun lunabeatUsesOneCatalogEvenWithoutPlatformIds() {
        val http = Transport {
            when {
                it.endsWith("manifest.json") -> """{"schemaVersion":2,"revision":"r","index":"songs.json"}"""
                it.endsWith("songs.json") -> """{"schemaVersion":2,"revision":"r","songs":[
                    {"title":"Song","artists":["B","A"],"path":"lyrics/song.ttml","sha256":"$hash"}]}"""
                else -> word
            }
        }
        assertEquals(word, resolver(http).fetch(42, listOf(CustomLyricsSources.LUNABEAT), details)?.ttml)
        assertEquals(3, http.calls.size)
    }

    @Test fun amllUsesLatestRecordingAndRejectsAmbiguityAndTraversal() {
        fun row(id: Int, file: String) = """{"metadata":[["musicName",["Song"]],["artists",["A","B"]],["ncmMusicId",["$id"]]],"rawLyricFile":"$file.ttml"}"""
        val rows = row(1, "old") + "\n" + row(1, "new,2")
        fun transport(raw: String) = Transport {
            when {
                it.endsWith("jsonl") -> raw
                it.contains("raw-lyrics/") -> word
                else -> null
            }
        }
        val http = transport(rows)
        val result = resolver(http).fetchSelected(42, CustomLyricsSources.AMLL, details)
        assertEquals(AmllTtmlFormatConverter.toAppleFormat(word).ttml, result?.ttml)
        assertTrue(http.calls.last().endsWith("/raw-lyrics/new,2.ttml"))
        for (invalid in listOf(rows + "\n" + row(2, "other"), row(1, "../secret"))) {
            val failed = transport(invalid)
            assertNull(AmllTtmlClient(failed).textFetcher()(query))
            assertEquals(1, failed.calls.size)
        }
    }

    @Test fun amLyricsReplacesLegacyCacheOnlyAfterSuccessfulV2Response() {
        val dir = Files.createTempDirectory("am-lyrics-index").toFile()
        try {
            val cache = FileLunabeatCatalogCache(dir)
            val legacy = """{"version":1,"layout":"artist-title-id","entries":[]}"""
            val manifest = org.json.JSONObject().put("url", "${AmLyricsClient.AM_LYRICS_BASE}/index.json")
            assertTrue(cache.write(manifest.toString(), legacy, "v1"))
            assertNull(AmLyricsClient(Transport { null }, cache = cache).fetchIndex())
            assertEquals(legacy, cache.read()?.indexJson)

            val http = Transport { index }
            val client = AmLyricsClient(http, cache = cache)
            assertNotNull(client.fetchIndex()?.entryFor(query))
            assertEquals(listOf(AmLyricsClient.AM_LYRICS_INDEX_URL), http.calls)
            assertNull(http.tags.single())
            assertEquals(index, cache.read()?.indexJson)
            assertNotNull(AmLyricsClient(Transport { null }, cache = cache).fetchIndex()?.entryFor(query))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun boundedIndexesRoundTripThroughConditionalCache() {
        val dir = Files.createTempDirectory("lyrics-index").toFile()
        try {
            val limit = 4 * 1024 * 1024
            assertEquals(limit, LunabeatClient.INDEX_MAX_BYTES)
            assertEquals(512 * 1024, TtmlInputPolicy.MAX_TTML_BYTES)
            val cache = FileLunabeatCatalogCache(dir)
            val full = index.padEnd(limit - (index.toByteArray().size - index.length))
            val http = Transport { full }
            repeat(2) { assertNotNull(AmLyricsClient(http, http, cache).fetchIndex()) }
            assertEquals(listOf(null, "v1"), http.tags)
            assertEquals(full, cache.read()?.indexJson)
            assertFalse(cache.write("{}", "$full ", null))
            assertNull(AmLyricsClient(Transport { "$full " }).fetchIndex())
            val amll = Transport {
                if (it.endsWith(".jsonl")) {
                    """{"metadata":[["musicName",["Song"]],["artists",["A","B"]]],"rawLyricFile":"file.ttml"}"""
                } else word
            }
            repeat(2) { assertEquals(word, AmllTtmlClient(amll, amll, cache).textFetcher()(query)) }
            assertEquals(listOf(null, "v1"), amll.tags)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun textMatchRejectsLyricsRunningPastSongDuration() {
        val longRearranged = """<tt xmlns:itunes="urn" itunes:timing="Word"><body dur="4:33.348"><p begin="0:53.300" end="4:33.348"><span begin="0:53.300" end="0:56.800">Line</span></p></body></tt>"""
        val nearEnd = """<tt xmlns:itunes="urn" itunes:timing="Word"><body dur="3:39.000"><p begin="0:10.000" end="3:39.000"><span begin="0:10.000" end="0:12.000">Ok</span></p></body></tt>"""
        val shortOutro = """<tt xmlns:itunes="urn" itunes:timing="Word"><body dur="2:27.648"><p begin="0:10.000" end="2:27.648"><span begin="0:10.000" end="0:12.000">Outro</span></p></body></tt>"""
        val song = CurrentSongDetails(1413543197L, "历历万乡", "Chen Li", durationMs = 214_000L)
        val first = AutoLyricsSource(CustomLyricsSources.AM_LYRICS, { longRearranged }) { null }
        val second = AutoLyricsSource(CustomLyricsSources.AMLL, { nearEnd }) { null }
        val order = listOf(CustomLyricsSources.AM_LYRICS, CustomLyricsSources.AMLL)

        val staleCache = mapOf(
            CustomLyricsSources.AM_LYRICS to AutoLyricsCandidate(
                CustomLyricsSources.AM_LYRICS,
                longRearranged,
                textMatch = song.textMatch(),
            ),
        )
        val resolved = AutoLyricsSourceResolver(listOf(first, second)).fetch(song.appleMusicId, order, song, staleCache)
        assertEquals(CustomLyricsSources.AMLL, resolved?.source)
        assertEquals(nearEnd, resolved?.ttml)

        // Shorter lyrics (e.g. instrumental outro) and unknown song duration stay allowed.
        val outroOnly = AutoLyricsSource(CustomLyricsSources.AM_LYRICS, { shortOutro }) { null }
        assertEquals(shortOutro, AutoLyricsSourceResolver(listOf(outroOnly)).fetch(song.appleMusicId, listOf(CustomLyricsSources.AM_LYRICS), song)?.ttml)
        assertEquals(longRearranged, AutoLyricsSourceResolver(listOf(first)).fetch(song.appleMusicId, listOf(CustomLyricsSources.AM_LYRICS), song.copy(durationMs = null))?.ttml)

        // Exact Apple Music ID matches are trusted even if timestamps exceed reported duration.
        val exactId = AutoLyricsSource(CustomLyricsSources.AM_LYRICS, { null }) { longRearranged }
        assertEquals(longRearranged, AutoLyricsSourceResolver(listOf(exactId)).fetch(song.appleMusicId, listOf(CustomLyricsSources.AM_LYRICS), song)?.ttml)
    }

    @Test fun deterministicNormalizationAndVersionIsolationStayStrictForCatalogs() {
        // Diacritics stripped without mangling Japanese kana dakuten.
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Déjà Vu", "Beyoncé")).matches(listOf("Deja Vu"), listOf("Beyonce")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("が", "A")).matches(listOf("か"), listOf("A")))

        // CJK title punctuation gap and Latin abbreviation / tight-hyphen equivalence.
        assertTrue(LyricsTextMatcher(LyricsTextMatch("愛、おぼえていますか", "飯島真理")).matches(listOf("愛おぼえていますか"), listOf("飯島真理")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "G.E.M.")).matches(listOf("Song"), listOf("GEM")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "S.H.E")).matches(listOf("Song"), listOf("SHE")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "T-ARA")).matches(listOf("Song"), listOf("TARA")))

        // Guest credit extensions and (Remix feat. B) preservation.
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song (with B)", "A")).matches(listOf("Song"), listOf("A & B")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song (w/ B)", "A")).matches(listOf("Song"), listOf("A & B")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song (prod. B)", "A")).matches(listOf("Song"), listOf("A")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song (prod. by B)", "A")).matches(listOf("Song"), listOf("A / B")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Stay With Me", "A")).matches(listOf("Stay"), listOf("A & Me")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song (Remix feat. B)", "A")).matches(listOf("Song"), listOf("A & B")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song (Remix feat. B)", "A")).matches(listOf("Song (Remix)"), listOf("A & B")))

        // Harmless tags, soundtrack annotations, and 《Love Live!》 protection.
        val base = LyricsTextMatcher(LyricsTextMatch("Snow halation", "μ's"))
        for (tag in listOf(
            "(Album Version)", "(Single Version)", "(Original Mix)", "(Studio Version)",
            "(Digital Master)", "(Bonus Track)", "(Radio Edit)", "(Full Ver.)", "(Official Audio)",
            "(《Love Live!》插曲)", "(TV动画《Love Live!》第9话插曲)",
            """(From "La La Land")""", "(Theme from Titanic)", "(Original Motion Picture Soundtrack)",
        )) {
            assertTrue(tag, base.matches(listOf("Snow halation $tag"), listOf("μ's")))
        }
        assertFalse(base.matches(listOf("Snow halation (《Love Live!》插曲 Live)"), listOf("μ's")))
        assertFalse(base.matches(listOf("Snow halation (《Love Live!》插曲 TV Size)"), listOf("μ's")))
        for (strong in listOf("Mix", "DJ版", "纯音乐", "Unplugged", "Sped Up", "Slowed", "TV Size", "Short Ver.", "8D", "铃声版")) {
            assertFalse(strong, base.matches(listOf("Snow halation ($strong)"), listOf("μ's")))
        }

        // Static catalog matcher must keep Remaster strict, canonicalize year/word order, and not split bilingual titles.
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Bohemian Rhapsody (Remastered 2011)", "Queen"))
            .matches(listOf("Bohemian Rhapsody (2011 Remaster)"), listOf("Queen")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Bohemian Rhapsody (Remastered 2011)", "Queen"))
            .matches(listOf("Bohemian Rhapsody - 2011 Remastered Version"), listOf("Queen")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Bohemian Rhapsody (2011 Remaster)", "Queen"))
            .matches(listOf("Bohemian Rhapsody (2023 Remaster)"), listOf("Queen")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song (2011 Remaster)", "A")).matches(listOf("Song"), listOf("A")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("告白气球 (Love Confession)", "周杰伦")).matches(listOf("告白气球"), listOf("周杰伦")))

        // Extended bilingual artist credits, merged multi-artist overlap, and asymmetric punctuated artist names.
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "IU")).matches(listOf("Song"), listOf("아이유 (IU)")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "YOASOBI")).matches(listOf("Song"), listOf("YOASOBI ヨアソビ")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "西野カナ")).matches(listOf("Song"), listOf("西野加奈 (西野カナ)")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song", "宇多田")).matches(listOf("Song"), listOf("宇多田ヒカル")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Song", "A")).matches(listOf("Song"), listOf("A / B"), allowSharedArtist = true))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song", "A")).matches(listOf("Song"), listOf("A B"), allowSharedArtist = true))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("See You Again", "Tyler, The Creator")).matches(listOf("See You Again"), listOf("Tyler The Creator")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("September", "Earth, Wind & Fire")).matches(listOf("September"), listOf("Earth Wind & Fire")))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Back In Black", "AC/DC")).matches(listOf("Back In Black"), listOf("ACDC")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Song", "A / B")).matches(listOf("Song"), listOf("AB")))
        assertFalse(LyricsTextMatcher(LyricsTextMatch("Back In Black", "AC/DC")).matches(listOf("Back In Black"), listOf("AC"), allowSharedArtist = true))
        assertTrue(LyricsTextMatcher(LyricsTextMatch("Save Your Tears", "Ariana Grande, The Weeknd")).matches(listOf("Save Your Tears"), listOf("Ariana Grande", "The Weeknd")))
    }
}
