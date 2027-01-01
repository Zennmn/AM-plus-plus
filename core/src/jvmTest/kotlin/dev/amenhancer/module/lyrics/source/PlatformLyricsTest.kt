package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.config.ModuleSettingsSchema
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.hook.TtmlDocumentMetadata
import dev.amenhancer.module.hook.TtmlTimingMode
import dev.amenhancer.module.hook.TtmlTimingPolicy
import dev.amenhancer.module.hook.automaticLyricsLookupSources
import dev.amenhancer.module.lyrics.CustomLyricsOnlineImportResult
import dev.amenhancer.module.lyrics.CustomLyricsOnlineImporter
import dev.amenhancer.module.lyrics.PlatformSong
import dev.amenhancer.module.lyrics.PlatformSongLyricsInfo
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsTextMatch
import dev.amenhancer.module.model.ModuleSettings
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class PlatformLyricsTest {
    private val qq = CustomLyricsSources.QQ_MUSIC
    private val ncm = CustomLyricsSources.NETEASE
    private val original = CurrentSongDetails(42, "Title", "Artist", 180_000)
    private val alias = LyricsTextMatch("Local", "Singer")
    private val corrected = original.copy(corrected = alias)
    private val word = """<tt itunes:timing="Word"><body><p>OK</p></body></tt>"""
    private val yrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)春(1000,400,0)風"}}"""
    private val rows = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"dt":180400}"""

    private class Fake(val reply: (String) -> String?) : LyricHttpTransport {
        val urls = mutableListOf<String>()
        override fun get(url: String): String? {
            urls += url
            return reply(url)
        }
    }

    @Test fun fallbackPairIsOptInAlwaysLastAndStillRespectsNative() {
        val main = ModuleSettings.DEFAULT_AUTOMATIC_LYRICS_SOURCE_ORDER
        val settings = ModuleSettings(customLyricsEnabled = true, automaticLyricsSourceOrder = listOf(ncm, qq, ncm) + main)
        val encoded = ModuleSettingsSchema.encodeOrdinarySettings(settings)
        val off = ModuleSettingsSchema.decodeOrdinarySettings(encoded)
        assertEquals(main, off.activeLyricsSourceOrder)
        val on = ModuleSettingsSchema.decodeOrdinarySettings(encoded + ModuleSettingsSchema.encodeFallbackLyricsEnabled(true))
        assertEquals(main + listOf(ncm, qq), on.activeLyricsSourceOrder)
        assertEquals(main + listOf(qq, ncm), on.copy(automaticLyricsSourceOrder = main).activeLyricsSourceOrder)
        assertEquals(listOf(CustomLyricsSources.AM_LYRICS), automaticLyricsLookupSources(on, true,
            TtmlDocumentMetadata(TtmlTimingMode.WORD, "zh", false)))
        assertEquals(listOf(ncm, qq), automaticLyricsLookupSources(on, false, null).takeLast(2))
        assertFalse(automaticLyricsLookupSources(off, false, null).contains(ncm))
    }

    @Test fun primaryIdThenCorrectedThenOriginalBeforePlatformCacheOrNetwork() {
        val queries = mutableListOf<String>()
        val http = Fake { error("must not reach a fallback service") }
        val primary = AutoLyricsSource("library", { q ->
            queries += q.title
            word.takeIf { q.artist == "Artist" }
        }) { queries += "id"; null }
        val resolver = AutoLyricsSourceResolver(listOf(primary), PlatformLyricsClient(http, { true }))
        val match = AutoLyricsCandidate(qq, word, textMatch = alias, platformId = "001234567890ab")
        val result = resolver.fetch(42, listOf(qq, primary.name), corrected, mapOf(qq to match))
        assertEquals("library", result?.source)
        assertEquals(listOf("id", "Local", "Title"), queries)
        assertTrue(http.urls.isEmpty())
        queries.clear()
        resolver.fetchSelected(42, primary.name, original)
        assertEquals(listOf("id", "Title"), queries)
        assertEquals(listOf(alias), corrected.copy(title = alias.title, artist = alias.artist).lyricsQueries())
    }

    @Test fun editorUsesCorrectedNamesAfterIdAndKeepsTheAmllConversionNotice() {
        val requests = mutableListOf<String>()
        val source = AutoLyricsSource(CustomLyricsSources.AMLL, { query ->
            requests += query.title
            """<tt><body><div><p begin="1" end="2" itunes:key="L1"><span begin="1" end="2">sample</span></p></div></body></tt>"""
        }) { id ->
            requests += id.toString()
            null
        }
        val importer = CustomLyricsOnlineImporter(listOf(source), corrected.lyricsQueries())
        val result = importer.importAmll(42) as CustomLyricsOnlineImportResult.Imported
        assertTrue(result.reformatted)
        assertEquals(alias, result.textMatch)
        assertEquals(listOf("42", alias.title), requests)
    }

    @Test fun searchRequiresOneCompatibleRecordingAndHonoursCancellation() {
        var songs = rows
        var active = true
        val http = Fake { url ->
            if (url.contains("cloudsearch")) """{"code":200,"result":{"songs":[$songs]}}""" else yrc
        }
        val platform = PlatformLyricsClient(http, { active })
        val resolver = AutoLyricsSourceResolver(emptyList(), platform)
        val result = resolver.fetch(42, listOf(ncm), corrected)
        assertEquals("7", result?.platformId)
        assertEquals(alias, result?.textMatch)
        assertTrue(http.urls.first().contains("Local%20Singer"))
        assertTrue(http.urls.last().contains("id=7&"))
        assertFalse(http.urls.any { it.contains("id=42") })
        for (invalid in listOf(rows.replace("180400", "184000"), rows.replace("Local", "Local (Live)"),
                rows + "," + rows.replace("7,", "8,").replace("180400", "182400"))) {
            songs = invalid
            http.urls.clear()
            assertNull(resolver.fetch(42, listOf(ncm), corrected))
            assertTrue(http.urls.all { it.contains("cloudsearch") })
        }
        http.urls.clear()
        active = false
        assertNull(resolver.fetchSelected(42, ncm, corrected))
        assertTrue(http.urls.isEmpty())
        active = true
        songs = rows
        assertNull(resolver.fetch(42, listOf(ncm), corrected, current = { http.urls.isEmpty() }))
        assertEquals(1, http.urls.size)
    }

    @Test fun explicitRecordingSkipsSearchAndLineTimingIsManualOnly() {
        val http = Fake { """{"code":200,"lrc":{"lyric":"[00:01.00]sample"}}""" }
        val platform = PlatformLyricsClient(http, { true }) { _, _ -> "9" }
        val resolver = AutoLyricsSourceResolver(emptyList(), platform)
        assertNull(resolver.fetch(42, listOf(ncm), corrected))
        val manual = resolver.fetchSelected(42, ncm, corrected)!!
        assertEquals("9", manual.platformId)
        assertTrue(http.urls.all { it.contains("/lyric/v1?id=9&") })
        assertFalse(TtmlTimingPolicy.isWord(manual.ttml))
        assertNull(platform.fetch(ncm, "9&extra=x"))
    }

    @Test fun qqSearchUsesTheRecordingMidAndChecksTheDetailedDuration() {
        val mid = "001234567890ab"
        var seconds = 179
        val http = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url ->
                    """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[{"mid":"$mid","title":"Local","name":"Local","singer":[{"name":"Singer"}],"album":{"name":"Day"},"interval":$seconds}]}}}}}"""
                "GetPlayLyricInfo" in url && mid in url ->
                    """{"code":0,"req":{"code":0,"data":{"lyric":"[1100,900]a(1100,400)b(1500,500)"}}}"""
                else -> null
            }
        }
        val platform = PlatformLyricsClient(http, { true })
        val resolver = AutoLyricsSourceResolver(emptyList(), platform)
        assertEquals(mid, resolver.fetch(42, listOf(qq), corrected)?.platformId)
        assertEquals(2, http.urls.size)
        assertTrue("Local%20Singer" in http.urls.first())
        seconds = 185
        http.urls.clear()
        assertNull(resolver.fetch(42, listOf(qq), corrected))
        assertFalse(http.urls.any { "GetPlayLyricInfo" in it })
    }

    @Test fun missingAnnotationsKeepTheirSlotsAndUntimedPunctuationSurvives() {
        val main = "[0,600]a(0,300) (300,0)b(300,300)[600,400]c(600,400)[1600,600]d(1600,600)"
        val xml = TimedLyricsTtml.convert(main, "[00:00]first\n[00:00.60]//\n[00:01.60]last",
            "[00:01.60]reading", qq = true)!!
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        val entries = doc.getElementsByTagName("text")
        assertEquals(6, entries.length)
        assertEquals(listOf("first", " ", "last", " ", " ", "reading"), (0 until entries.length).map { entries.item(it).textContent })
        assertEquals("a b", doc.getElementsByTagName("p").item(0).textContent)
        assertFalse(xml.contains("""begin="0.300" end="0.300""""))
    }

    @Test fun qqDropsCreditsAndTheirAnnotationsWithoutRebasingTheClock() {
        val main = """<QrcInfos><Lyric_1 LyricContent="[0,1500]credit(0,1500)[1500,600]山(1500,300)&amp;(1800,300)[2600,500]川(2600,500)"/></QrcInfos>"""
        val xml = TimedLyricsTtml.convert(main,
            "[00:01.40]discard\n[00:01.50]first\n[00:01.70]//\n[00:02.60]second",
            "[0,1500]omit(0,1500)[1500,600]ya(1500,150)ma(1650,150)[2600,500]kawa(2600,500)",
            qq = true, startTs = 1500)!!
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        assertEquals("Word", doc.documentElement.getAttribute("itunes:timing"))
        assertEquals(2, doc.getElementsByTagName("p").length)
        assertTrue(xml.contains("""<p itunes:key="L1" ttm:agent="v1" begin="1.500""""))
        assertTrue(xml.contains("""<span begin="1.650" end="1.800">ma</span>"""))
        assertTrue(xml.contains("&amp;</span>"))
        assertTrue(xml.contains("second</text>"))
        assertFalse(xml.contains("discard") || xml.contains("credit") || xml.contains("omit"))
        assertTrue(TimedLyricsTtml.convert(main, qq = true, startTs = 90_000)!!.contains("credit"))
    }

    @Test fun qrcAndLineFallbackUseSameStartAndNeverTreatAnOpaqueBodyAsLyrics() {
        val http = Fake { url ->
            when {
                "musicu.fcg" in url -> """{"code":0,"req":{"code":0,"data":{"startTs":17638,"lyric":"aabbccdd"}}}"""
                "fcg_query_lyric_new" in url -> """{"code":0,"lyric":"[00:01.000]credit\n[00:17.638]first"}"""
                else -> null
            }
        }
        val client = PlatformLyricsClient(http, { true })
        val mid = "001234567890ab"
        assertNull(client.fetch(qq, mid, requireWord = true))
        val xml = client.fetch(qq, mid)!!.ttml
        assertFalse(xml.contains("credit"))
        assertTrue(xml.contains("""begin="17.638""""))
        assertFalse(xml.contains("aabbccdd"))
    }

    @Test fun qqMidLookupRemovesOnlyEarlyLinesAndTheirParallelEntries() {
        val http = Fake { url -> when {
            "musicu.fcg" in url -> """{"code":0,"req":{"code":0,"data":{"startTs":17638}}}"""
            "/qq-lyrics/" in url -> """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
                <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations><translation type="subtitle" xml:lang="zh-Hans"><text for="L1">discard</text><text for="L2">keep</text></translation></translations>
                </iTunesMetadata></metadata></head><body dur="50"><div begin="0" end="18">
                <p begin="0" end="17.636" itunes:key="L1">credit</p>
                <p begin="0:17.638" end="18" itunes:key="L2"><span begin="17.638" end="18">A</span></p>
                </div></body></tt>"""
            else -> null
        } }
        val value = PlatformLyricsClient(http, { true }).fetch(qq, "001234567890ab", requireWord = true)!!.ttml
        assertTrue(value.contains("""for="L2">keep"""))
        assertTrue(value.contains("""begin="0:17.638""""))
        assertFalse(value.contains("credit") || value.contains("discard"))
    }

    @Test fun qqDecryptsQrcMainTranslationAndRomanizationAndSendsCryptFlag() {
        val mainHex = "EE7BEFB746F93831D42DCDF2E21F0D5D924943E250C9B32F6D731CE7C8A4CD010B680C0C8C7C7CA1E1BE163059FFEAA23CCBE27B1A43394A66183A614511301E602834188DFD3CB741DBE19AF4875E7813CC208A5B9BCD83C3668A18894456F13658EFA5B7EFD87CEB8EA1EFCDE98B0F"
        val transHex = "32DABB4C5E9846FA3C2306F6B2E01B72935D12E7527D568F9812EDE0657DE956D18113AB7352D76F4A04C9C2B421637E3774FC3AAA735F23"
        val romaHex = "EE7BEFB746F93831D42DCDF2E21F0D5D924943E250C9B32F6D731CE7C8A4CD010B680C0C8C7C7CA1905DACE532F9E630407BAC6F677974E45F17BE4F0D1351D9E339FD0E205182DA636543F2D4C428BB1920B0A8C682E467C7CB8679224A04D9095ED1E48C83C6D8"
        val http = Fake { url ->
            if ("musicu.fcg" in url) {
                """{"code":0,"req":{"code":0,"data":{"startTs":1500,"lyric":"$mainHex","trans":"$transHex","roma":"$romaHex"}}}"""
            } else {
                null
            }
        }
        val xml = PlatformLyricsClient(http, { true }).fetch(qq, "001234567890ab", requireWord = true)!!.ttml
        assertEquals(1, http.urls.size)
        assertTrue(http.urls.single().contains("%22crypt%22%3A1"))
        assertTrue(TtmlTimingPolicy.isWord(xml))
        assertTrue(xml.contains("""<p itunes:key="L1" ttm:agent="v1" begin="1.500""""))
        assertTrue(xml.contains("&amp;</span>"))
        assertTrue(xml.contains("first</text>"))
        assertTrue(xml.contains("""<span begin="1.650" end="1.800">ma</span>"""))
        assertFalse(xml.contains("credit") || xml.contains("discard") || xml.contains("omit"))
        assertNull(QrcCodec.decrypt("not-hex"))
        assertNull(QrcCodec.decrypt("00112233445566778899AABBCCDDEEFF"))
    }

    @Test fun yrcPrefersParallelAnnotationsAndRetainsSpacesAndGaps() {
        val raw = """{"code":200,"yrc":{"lyric":"[5000,1000](5000,450,0)そ (5450,550,0)ら\n[9500,700](9500,700,0)空"},"tlyric":{"lyric":"[00:05]wrong"},"ytlrc":{"lyric":"[00:05]A & B"},"yromalrc":{"lyric":"[00:05]sora"}}"""
        val value = PlatformLyricsClient(Fake { raw }, { true }).fetch(ncm, "12")!!.ttml
        assertTrue(value.contains("""xml:lang="ja-Latn""""))
        assertTrue(value.contains("A &amp; B"))
        assertFalse(value.contains("wrong"))
        assertTrue(value.contains("そ </span>"))
        assertTrue(value.contains("""end="6.000">sora</text>"""))
        assertTrue(value.contains("""begin="9.500""""))
    }

    @Test fun sameMasterDuplicatesPreferWordLyricsWithTranslation() {
        val singleAndEp = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":"Local"},"dt":180400},""" +
            """{"id":8,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":"Album"},"dt":180400}"""
        val translatedYrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)春(1000,400,0)風"},"tlyric":{"lyric":"[00:00.50]译文"}}"""
        val http = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[$singleAndEp]}}"""
                "id=7&" in url -> yrc
                "id=8&" in url -> translatedYrc
                else -> null
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        val hit = resolver.fetch(42, listOf(ncm), corrected)
        assertEquals("8", hit?.platformId)
        assertTrue(TtmlTimingPolicy.metadataOf(hit!!.ttml).hasTranslation)
    }

    @Test fun multiArtistFallbackMatchesSharedCreditOnlyWithDurationAndAfterExactMiss() {
        val searchResult = """{"code":200,"result":{"songs":[""" +
            """{"id":10,"name":"火狱骑行","ar":[{"name":"三Z-STUDIO"},{"name":"HOYO-MiX"}],"al":{"name":"OST"},"dt":262666},""" +
            """{"id":11,"name":"火狱骑行","ar":[{"name":"法厄同"}],"al":{"name":"Cover"},"dt":264000}""" +
            """]}}"""
        val http = Fake { url ->
            when {
                "cloudsearch" in url -> searchResult
                "id=10&" in url -> yrc
                else -> null
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        val withDuration = CurrentSongDetails(99, "火狱骑行", "Sān-Z, HOYO-MiX & Philip Strand", 262_000)
        assertEquals("10", resolver.fetch(99, listOf(ncm), withDuration)?.platformId)
        assertNull(resolver.fetch(99, listOf(ncm), withDuration.copy(durationMs = null)))
    }

    @Test fun qqAndNeteaseUsePlatformArtistAliasesForMatchingWhileKeepingPrimaryDisplayName() {
        val qqHttp = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"003yn7sc4VAxKj","title":"Thinking of you","name":"Thinking of you",
                     "singer":[{"name":"西野加奈","title":"西野加奈 (西野カナ)"}],"album":{"name":""},"interval":279}
                ]}}}}}"""
                "GetPlayLyricInfo" in url -> """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)"}}}"""
                else -> null
            }
        }
        val qqClient = PlatformLyricsClient(qqHttp, { true })
        assertEquals("西野加奈", qqClient.search(qq, "Thinking of you 西野カナ")?.single()?.artist)
        val qqHit = AutoLyricsSourceResolver(emptyList(), qqClient)
            .fetch(100, listOf(qq), CurrentSongDetails(100, "Thinking of you", "西野カナ", 280_000))
        assertEquals("003yn7sc4VAxKj", qqHit?.platformId)

        val ncmHttp = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[
                    {"id":625573,"name":"Thinking of you",
                     "ar":[{"name":"西野カナ","tns":["西野加奈"],"alias":["Kana Nishino"]}],
                     "al":{"name":""},"dt":280334}
                ]}}"""
                "id=625573&" in url -> yrc
                else -> null
            }
        }
        val ncmClient = PlatformLyricsClient(ncmHttp, { true })
        assertEquals("西野カナ", ncmClient.search(ncm, "Thinking of you Kana Nishino")?.single()?.artist)
        val ncmHit = AutoLyricsSourceResolver(emptyList(), ncmClient)
            .fetch(101, listOf(ncm), CurrentSongDetails(101, "Thinking of you", "Kana Nishino", 280_000))
        assertEquals("625573", ncmHit?.platformId)
    }

    @Test fun qqStandardVersionMatchesOriginalNameWhenTitleAddsTranslationButKeepsOtherVersionsIsolated() {
        val qqHttp = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"003zRgxX1LTmDA","version":0,"title":"紅い呪い (鲜红诅咒)","name":"紅い呪い",
                     "singer":[{"name":"吐息","title":"吐息"},{"name":"aruma","title":"aruma"}],"album":{"name":""},"interval":173},
                    {"mid":"002JiWL31Hbo8F","version":6,"title":"Starboy (混音|Sunday Mix)","name":"Starboy",
                     "singer":[{"name":"The Weeknd","title":"The Weeknd"}],"album":{"name":""},"interval":230}
                ]}}}}}"""
                "GetPlayLyricInfo" in url -> """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)"}}}"""
                else -> null
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(qqHttp, { true }))
        val hit = resolver.fetch(102, listOf(qq), CurrentSongDetails(102, "紅い呪い (feat. aruma)", "吐息.", 173_000))
        assertEquals("003zRgxX1LTmDA", hit?.platformId)
        assertNull(resolver.fetch(103, listOf(qq), CurrentSongDetails(103, "Starboy", "The Weeknd", 230_000)))
    }

    @Test fun probeTimingsClassifiesWordLineTranslationAndEmptyWithoutBlockingSearch() {
        val qqSongs = listOf(
            PlatformSong("001234567890ab", "Word", "A", "", 180_000),
            PlatformSong("001234567890cd", "Line", "B", "", 180_000),
            PlatformSong("001234567890ef", "Empty", "C", "", 180_000),
        )
        val qqHttp = Fake {
            """{"code":0,"req0":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)","trans":"[00:01.00]译"}},"req1":{"code":0,"data":{"lyric":"[00:01.00]plain line"}},"req2":{"code":0,"data":{"lyric":""}}}"""
        }
        val qqResolved = linkedMapOf<String, PlatformSongLyricsInfo>()
        PlatformLyricsClient(qqHttp, { true }).probeTimings(qq, qqSongs) { id, info -> qqResolved[id] = info }
        assertEquals(1, qqHttp.urls.size)
        assertEquals(
            mapOf(
                "001234567890ab" to PlatformSongLyricsInfo(TtmlTimingMode.WORD, hasTranslation = true),
                "001234567890cd" to PlatformSongLyricsInfo(TtmlTimingMode.NON_WORD, hasTranslation = false),
            ),
            qqResolved,
        )

        val ncmSongs = listOf(
            PlatformSong("1", "Word", "A", "", 180_000),
            PlatformSong("2", "Line", "B", "", 180_000),
            PlatformSong("3", "Empty", "C", "", 180_000),
        )
        val ncmHttp = Fake { url ->
            when {
                "id=1&" in url -> yrc
                "id=2&" in url -> """{"code":200,"lrc":{"lyric":"[00:01.00]line"},"tlyric":{"lyric":"[00:01.00]译文"}}"""
                else -> """{"code":200,"uncollected":true}"""
            }
        }
        val ncmResolved = linkedMapOf<String, PlatformSongLyricsInfo>()
        PlatformLyricsClient(ncmHttp, { true }).probeTimings(ncm, ncmSongs) { id, info -> ncmResolved[id] = info }
        assertEquals(
            mapOf(
                "1" to PlatformSongLyricsInfo(TtmlTimingMode.WORD, hasTranslation = false),
                "2" to PlatformSongLyricsInfo(TtmlTimingMode.NON_WORD, hasTranslation = true),
            ),
            ncmResolved,
        )
    }
}
