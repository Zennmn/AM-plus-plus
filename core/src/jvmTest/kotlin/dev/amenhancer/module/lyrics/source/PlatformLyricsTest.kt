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
        for (invalid in listOf(rows.replace("180400", "185000"), rows.replace("Local", "Local (Live)"),
                rows.replace("180400", "178500") + "," + rows.replace("7,", "8,").replace("180400", "181500"))) {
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
        val foreignYrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)そ(1000,400,0)ら"}}"""
        val translatedYrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)そ(1000,400,0)ら"},"tlyric":{"lyric":"[00:00.50]天空"}}"""
        val http = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[$singleAndEp]}}"""
                "id=7&" in url -> foreignYrc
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

    @Test fun qqExpandsGrpDeduplicatesByMidAndBatchFetchesBestWordTranslation() {
        val outerMid = "001234567890aa"
        val grpAlbumMid = "001234567890bb"
        val grpWordNoTrans = "001234567890cc"
        val http = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"$outerMid","title":"Song","name":"Song","singer":[{"name":"Artist"}],"album":{"name":"Single"},"interval":180,
                     "grp":[
                        {"mid":"$outerMid","title":"Song","name":"Song","singer":[{"name":"Artist"}],"album":{"name":"Single"},"interval":180},
                        {"mid":"$grpWordNoTrans","title":"Song","name":"Song","singer":[{"name":"Artist"}],"album":{"name":"Best"},"interval":180},
                        {"mid":"$grpAlbumMid","title":"Song","name":"Song","singer":[{"name":"Artist"}],"album":{"name":"Main Album"},"interval":180}
                     ]}
                ]}}}}}"""
                "GetPlayLyricInfo" in url -> """{"code":0,
                    "req0":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)","trans":"[00:01.00]翻译"}},
                    "req1":{"code":0,"data":{"lyric":"[00:01.00]plain line"}},
                    "req2":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)"}}
                }"""
                else -> null
            }
        }
        val client = PlatformLyricsClient(http, { true })
        val searched = client.search(qq, "Song Artist")!!
        assertEquals(listOf(outerMid, grpWordNoTrans, grpAlbumMid), searched.map { it.id })
        http.urls.clear()

        val details = CurrentSongDetails(50, "Song", "Artist", 180_000, album = "Main Album")
        val hit = AutoLyricsSourceResolver(emptyList(), client).fetch(50, listOf(qq), details)
        assertEquals(grpAlbumMid, hit?.platformId)
        assertTrue(TtmlTimingPolicy.metadataOf(hit!!.ttml).hasTranslation)
        // Single search + single batch GetPlayLyricInfo call (and num_per_page=15).
        assertEquals(2, http.urls.size)
        assertTrue("num_per_page%22%3A15" in http.urls.first())
        assertTrue("req0" in http.urls.last() && "req2" in http.urls.last())
    }

    @Test fun qqBatchFallsBackToAmllTopCandidateOnlyWhenNativeQrcLacksWordTiming() {
        val mid1 = "001234567890a1"
        val mid2 = "001234567890a2"
        val amllWord = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
            <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
            <translations><translation type="subtitle" xml:lang="zh-Hans"><text for="L1">译文</text></translation></translations>
            </iTunesMetadata></metadata></head><body dur="180"><div begin="0" end="2">
            <p begin="1.000" end="2.000" itunes:key="L1"><span begin="1.000" end="2.000">A</span></p>
            </div></body></tt>"""
        var amllMid = mid1
        val http = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"$mid1","title":"Song","name":"Song","singer":[{"name":"Artist"}],"album":{"name":""},"interval":180},
                    {"mid":"$mid2","title":"Song","name":"Song","singer":[{"name":"Artist"}],"album":{"name":""},"interval":180}
                ]}}}}}"""
                "GetPlayLyricInfo" in url -> """{"code":0,
                    "req0":{"code":0,"data":{"lyric":"[00:01.00]line"}},
                    "req1":{"code":0,"data":{"lyric":"[00:01.00]line"}}
                }"""
                "/qq-lyrics/$amllMid.ttml" in url -> amllWord
                else -> null
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        val hit = resolver.fetch(51, listOf(qq), CurrentSongDetails(51, "Song", "Artist", 180_000))
        assertEquals(mid1, hit?.platformId)
        assertEquals(1, http.urls.count { "/qq-lyrics/" in it })

        // Missing AMLL on the top recording stops immediately without probing secondary GitHub URLs.
        amllMid = mid2
        http.urls.clear()
        assertNull(resolver.fetch(51, listOf(qq), CurrentSongDetails(51, "Song", "Artist", 180_000)))
        assertEquals(1, http.urls.count { "/qq-lyrics/" in it })
        assertFalse(http.urls.any { mid2 in it && "/qq-lyrics/" in it })
    }

    @Test fun qqSubtitleContentRulesAndImprovedArtistBracketAliasesWorkTogether() {
        val qqHttp = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"001234567890c1","version":12,"title":"紅い呪い (鲜红诅咒)","name":"紅い呪い","subtitle":"鲜红诅咒",
                     "singer":[{"name":"Westlife","title":"西城男孩 (Westlife)"}],"album":{"name":""},"interval":180},
                    {"mid":"001234567890c2","version":0,"title":"Track","name":"Track","subtitle":"Live",
                     "singer":[{"name":"Westlife","title":"西城男孩 (Westlife)"}],"album":{"name":""},"interval":180},
                    {"mid":"001234567890c3","version":0,"title":"Snow halation","name":"Snow halation","subtitle":"TV动画《Love Live!》第9话插曲",
                     "singer":[{"name":"米津玄师","title":"米津玄师 (Kenshi Yonezu / ハチ)"}],"album":{"name":""},"interval":180},
                    {"mid":"001234567890c4","version":0,"title":"Complicated (mixed|Explicit)","name":"Complicated",
                     "singer":[{"name":"CREAM","title":"CREAM"}],"album":{"name":""},"interval":180}
                ]}}}}}"""
                "GetPlayLyricInfo" in url ->
                    """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)"}}}"""
                else -> null
            }
        }
        val client = PlatformLyricsClient(qqHttp, { true })
        val resolver = AutoLyricsSourceResolver(emptyList(), client)
        assertEquals("001234567890c1", resolver.fetch(60, listOf(qq), CurrentSongDetails(60, "紅い呪い", "西城男孩", 180_000))?.platformId)
        assertNull(resolver.fetch(61, listOf(qq), CurrentSongDetails(61, "Track", "Westlife", 180_000)))
        assertEquals("001234567890c3", resolver.fetch(62, listOf(qq), CurrentSongDetails(62, "Snow halation", "Kenshi Yonezu", 180_000))?.platformId)
        assertNull(resolver.fetch(63, listOf(qq), CurrentSongDetails(63, "Complicated", "CREAM", 180_000)))
        assertEquals("米津玄师", client.search(qq, "Snow halation")?.get(2)?.artist)
    }

    @Test fun neteaseParsesTnsAliaVersionIsolationAndRanksByOriginCoverAndPopularity() {
        val translatedYrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)春(1000,400,0)風"},"tlyric":{"lyric":"[00:00.50]译文"}}"""
        val http = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[
                    {"id":201,"name":"紅い呪い","tns":["鲜红诅咒"],"alia":["TV动画《Love Live!》插曲"],"ar":[{"name":"Singer"}],"al":{"name":"Other"},"dt":180100,"pop":40,"originCoverType":2},
                    {"id":202,"name":"紅い呪い","tns":["鲜红诅咒"],"alia":["TV动画《Love Live!》插曲"],"ar":[{"name":"Singer"}],"al":{"name":"Other"},"dt":180800,"pop":95,"originCoverType":1},
                    {"id":203,"name":"BlockedLive","alia":["Live"],"ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":100,"originCoverType":1},
                    {"id":204,"name":"BlockedCover","alia":["翻唱"],"ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":100,"originCoverType":2},
                    {"id":205,"name":"BlockedOrig","alia":["原唱：周杰伦"],"ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":100,"originCoverType":2},
                    {"id":206,"name":"BlockedDj","alia":["DJ版"],"ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":100,"originCoverType":2}
                ]}}"""
                "id=202&" in url -> translatedYrc
                "id=201&" in url -> yrc
                else -> yrc
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        // Matches translated title from `tns`, ignores soundtrack `alia` with 《Love Live!》,
        // and prefers originCoverType=1 + higher pop within the 1s tie zone even though 201 is closer in ms.
        val hit = resolver.fetch(70, listOf(ncm), CurrentSongDetails(70, "鲜红诅咒", "Singer", 180_000))
        assertEquals("202", hit?.platformId)
        assertTrue("limit=20" in http.urls.first())

        for (blocked in listOf("BlockedLive", "BlockedCover", "BlockedOrig", "BlockedDj")) {
            assertNull(blocked, resolver.fetch(71, listOf(ncm), CurrentSongDetails(71, blocked, "Singer", 180_000)))
        }
    }

    @Test fun anchorClusteringAcceptsNearMasterRejectsSymmetricAmbiguityAndEnforcesTwoTierDuration() {
        var searchRows = ""
        var lyricReply = yrc
        val http = Fake { url ->
            if ("cloudsearch" in url) """{"code":200,"result":{"songs":[$searchRows]}}""" else lyricReply
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))

        // Near master (180.4s) is no longer killed by far duplicate (182.4s).
        searchRows = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":180400},""" +
            """{"id":8,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":182400}"""
        assertEquals("7", resolver.fetch(80, listOf(ncm), CurrentSongDetails(80, "Local", "Singer", 180_000))?.platformId)

        // Symmetric competing masters (178.5s vs 181.5s) are still rejected as ambiguous.
        searchRows = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":178500},""" +
            """{"id":8,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":181500}"""
        assertNull(resolver.fetch(80, listOf(ncm), CurrentSongDetails(80, "Local", "Singer", 180_000)))

        // Duration 0 entry does not poison valid-duration candidate when song duration is unknown.
        searchRows = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000},""" +
            """{"id":8,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":0}"""
        assertEquals("7", resolver.fetch(80, listOf(ncm), CurrentSongDetails(80, "Local", "Singer", null))?.platformId)

        // 2.5s..4.5s band allows high-confidence (exact title + full artist), rejects > 4.5s and low-confidence.
        searchRows = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":184000}"""
        assertEquals("7", resolver.fetch(80, listOf(ncm), CurrentSongDetails(80, "Local", "Singer", 180_000))?.platformId)
        searchRows = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":185000}"""
        assertNull(resolver.fetch(80, listOf(ncm), CurrentSongDetails(80, "Local", "Singer", 180_000)))
        searchRows = """{"id":10,"name":"火狱骑行","ar":[{"name":"三Z-STUDIO"},{"name":"HOYO-MiX"}],"al":{"name":"Other"},"dt":265500}"""
        assertNull(resolver.fetch(81, listOf(ncm), CurrentSongDetails(81, "火狱骑行", "Sān-Z, HOYO-MiX & Philip Strand", 262_000)))

        // Returned TTML running far past song duration is rejected by fitsDuration.
        searchRows = """{"id":7,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":180400}"""
        lyricReply = """{"code":200,"yrc":{"lyric":"[240000,900](240000,500,0)春(240500,400,0)風"}}"""
        assertNull(resolver.fetch(80, listOf(ncm), CurrentSongDetails(80, "Local", "Singer", 180_000)))
    }

    @Test fun softRemasterPrefersExactAndBilingualSplitWorksOnlyWithDuration() {
        var searchRows = ""
        val http = Fake { url ->
            if ("cloudsearch" in url) """{"code":200,"result":{"songs":[$searchRows]}}""" else yrc
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))

        // Exact Remaster beats original when both exist.
        searchRows = """{"id":1,"name":"Bohemian Rhapsody","ar":[{"name":"Queen"}],"al":{"name":""},"dt":354000,"pop":100},""" +
            """{"id":2,"name":"Bohemian Rhapsody (2011 Remaster)","ar":[{"name":"Queen"}],"al":{"name":""},"dt":354000,"pop":50}"""
        assertEquals("2", resolver.fetch(90, listOf(ncm), CurrentSongDetails(90, "Bohemian Rhapsody (2011 Remaster)", "Queen", 354_000))?.platformId)

        // Without exact Remaster, soft-matches original within <= 2s, rejects > 2s or unknown duration.
        searchRows = """{"id":1,"name":"Bohemian Rhapsody","ar":[{"name":"Queen"}],"al":{"name":""},"dt":355500}"""
        assertEquals("1", resolver.fetch(90, listOf(ncm), CurrentSongDetails(90, "Bohemian Rhapsody (2011 Remaster)", "Queen", 354_000))?.platformId)
        assertNull(resolver.fetch(90, listOf(ncm), CurrentSongDetails(90, "Bohemian Rhapsody (2011 Remaster)", "Queen", 353_000)))
        assertNull(resolver.fetch(90, listOf(ncm), CurrentSongDetails(90, "Bohemian Rhapsody (2011 Remaster)", "Queen", null)))

        // Bilingual split title matches either half when duration is known.
        searchRows = """{"id":3,"name":"告白气球","ar":[{"name":"周杰伦"}],"al":{"name":""},"dt":215000}"""
        assertEquals("3", resolver.fetch(91, listOf(ncm), CurrentSongDetails(91, "告白气球 (Love Confession)", "周杰伦", 215_000))?.platformId)
        assertNull(resolver.fetch(91, listOf(ncm), CurrentSongDetails(91, "告白气球 (Love Confession)", "周杰伦", null)))
    }

    @Test fun multiArtistPerSlotMatchingExceeds32CombinationsAndPoolsCorrectedWithOriginal() {
        val http = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[
                    {"id":301,"name":"AllStar","ar":[
                        {"name":"A0","alias":["A1","A2","A3"]},
                        {"name":"B0","alias":["B1","B2","B3"]},
                        {"name":"C0","alias":["C1","C2","C3"]},
                        {"name":"D0","alias":["D1","D2","D3"]}
                    ],"al":{"name":""},"dt":200000},
                    {"id":302,"name":"晴天","ar":[{"name":"周杰伦"}],"al":{"name":"叶惠美"},"dt":269000}
                ]}}"""
                else -> yrc
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        // 4 artists x 4 aliases = 256 combinations (> old 32 cap).
        assertEquals("301", resolver.fetch(92, listOf(ncm), CurrentSongDetails(92, "AllStar", "A3, B3, C3 & D3", 200_000))?.platformId)
        // Cross-combining original title with corrected artist from the same CurrentSongDetails.
        val crossSong = CurrentSongDetails(93, "晴天", "Jay Chou", 269_000, corrected = LyricsTextMatch("Sunny Day", "周杰伦"))
        assertEquals("302", resolver.fetch(93, listOf(ncm), crossSong)?.platformId)
    }

    @Test fun nonSelfTitledAlbumEndorsesCrossScriptArtistButRejectsSingleSameScriptAndLongDelta() {
        var searchRows = """{"id":401,"name":"Lemon","ar":[{"name":"米津玄师"}],"al":{"name":"STRAY SHEEP"},"dt":255000}"""
        val http = Fake { url ->
            if ("cloudsearch" in url) """{"code":200,"result":{"songs":[$searchRows]}}""" else yrc
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))

        // Positive: exact distinctive title + non-self-titled album + cross-script artist + <= 2s.
        assertEquals("401", resolver.fetch(94, listOf(ncm), CurrentSongDetails(94, "Lemon", "Kenshi Yonezu", 255_000, album = "STRAY SHEEP"))?.platformId)

        // Counterexample 1: self-titled Single album must not endorse mismatched artist.
        searchRows = """{"id":402,"name":"Lemon","ar":[{"name":"米津玄师"}],"al":{"name":"Lemon"},"dt":255000}"""
        assertNull(resolver.fetch(94, listOf(ncm), CurrentSongDetails(94, "Lemon", "Kenshi Yonezu", 255_000, album = "Lemon - Single")))

        // Counterexample 2: same-script different artist must never match even with non-self-titled album.
        searchRows = """{"id":403,"name":"名も無き詩人のように","ar":[{"name":"中岛美嘉"}],"al":{"name":"YES"},"dt":275000}"""
        assertNull(resolver.fetch(95, listOf(ncm), CurrentSongDetails(95, "名も無き詩人のように", "中岛美香", 275_000, album = "YES")))

        // Counterexample 3: delta > 2s rejected for album endorsement.
        searchRows = """{"id":401,"name":"Lemon","ar":[{"name":"米津玄师"}],"al":{"name":"STRAY SHEEP"},"dt":257500}"""
        assertNull(resolver.fetch(94, listOf(ncm), CurrentSongDetails(94, "Lemon", "Kenshi Yonezu", 255_000, album = "STRAY SHEEP")))

        // Counterexample 4: overly short title rejected for album endorsement.
        searchRows = """{"id":404,"name":"空","ar":[{"name":"米津玄师"}],"al":{"name":"STRAY SHEEP"},"dt":255000}"""
        assertNull(resolver.fetch(96, listOf(ncm), CurrentSongDetails(96, "空", "Kenshi Yonezu", 255_000, album = "STRAY SHEEP")))
    }

    @Test fun cleanedSearchUsesCoreQueryFirstAndOnlyFallsBackToTitleWhenDistinctiveWithDuration() {
        val http = Fake { url ->
            when {
                "cloudsearch" in url && "s=Lemon&" in url ->
                    """{"code":200,"result":{"songs":[{"id":501,"name":"Lemon","ar":[{"name":"米津玄师","alias":["Kenshi Yonezu"]}],"al":{"name":"STRAY SHEEP"},"dt":255000}]}}"""
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[]}}"""
                "id=501&" in url -> yrc
                else -> null
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        val dirty = CurrentSongDetails(97, "Lemon (feat. Guest) (《某剧》主题曲) (Explicit)", "Kenshi Yonezu & Other", 255_000)
        // Primary query strips feat/soundtrack/explicit/extra artist, misses, then falls back to pure "Lemon".
        assertEquals("501", resolver.fetch(97, listOf(ncm), dirty)?.platformId)
        assertTrue("s=Lemon%20Kenshi%20Yonezu&" in http.urls[0])
        assertTrue("s=Lemon&" in http.urls[1])
        assertEquals(3, http.urls.size) // primary search + title-only fallback + lyric fetch

        // Short title ("空") or missing duration must NOT issue a pure-title fallback search.
        http.urls.clear()
        assertNull(resolver.fetch(98, listOf(ncm), CurrentSongDetails(98, "空", "Kenshi Yonezu", 255_000)))
        assertEquals(1, http.urls.size)
        http.urls.clear()
        assertNull(resolver.fetch(99, listOf(ncm), CurrentSongDetails(99, "Lemon", "Kenshi Yonezu", null)))
        assertEquals(1, http.urls.size)
    }

    @Test fun qualifierAliaAndSubtitleIsolateVariantsWhilePreservingStandaloneSubtitlesAndIgnoringGuestSubtitles() {
        val ncmHttp = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[
                    {"id":601,"name":"Unravel","alia":["Piano Ver."],"ar":[{"name":"TK"}],"al":{"name":""},"dt":240000},
                    {"id":602,"name":"一生所爱","alia":["粤语版"],"ar":[{"name":"卢冠廷"}],"al":{"name":""},"dt":270000},
                    {"id":603,"name":"Theme","alia":["Orchestral"],"ar":[{"name":"TK"}],"al":{"name":""},"dt":240000},
                    {"id":604,"name":"Track","alia":["feat. Guest"],"ar":[{"name":"TK"}],"al":{"name":""},"dt":240000}
                ]}}"""
                else -> yrc
            }
        }
        val ncmResolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(ncmHttp, { true }))
        assertNull(ncmResolver.fetch(110, listOf(ncm), CurrentSongDetails(110, "Unravel", "TK", 240_000)))
        assertEquals("601", ncmResolver.fetch(110, listOf(ncm), CurrentSongDetails(110, "Unravel (Piano Ver.)", "TK", 240_000))?.platformId)
        assertNull(ncmResolver.fetch(111, listOf(ncm), CurrentSongDetails(111, "一生所爱", "卢冠廷", 270_000)))
        assertEquals("602", ncmResolver.fetch(111, listOf(ncm), CurrentSongDetails(111, "一生所爱 (粤语版)", "卢冠廷", 270_000))?.platformId)
        assertNull(ncmResolver.fetch(112, listOf(ncm), CurrentSongDetails(112, "Theme", "TK", 240_000)))
        assertNull(ncmResolver.fetch(113, listOf(ncm), CurrentSongDetails(113, "feat. Guest", "TK", 240_000)))

        val qqHttp = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"001234567890d1","version":0,"title":"Unravel","name":"Unravel","subtitle":"English Ver.",
                     "singer":[{"name":"TK"}],"album":{"name":""},"interval":240},
                    {"mid":"001234567890d2","version":0,"title":"La Vie En Rose (Rose-Colored Life)","name":"La Vie En Rose","subtitle":"Rose-Colored Life",
                     "singer":[{"name":"Edith Piaf"}],"album":{"name":""},"interval":200},
                    {"mid":"001234567890d3","version":0,"title":"紅い呪い (鲜红诅咒)","name":"紅い呪い","subtitle":"鲜红诅咒",
                     "singer":[{"name":"吐息"}],"album":{"name":""},"interval":173},
                    {"mid":"001234567890d4","version":0,"title":"Track","name":"Track","subtitle":"feat. Guest",
                     "singer":[{"name":"TK"}],"album":{"name":""},"interval":200}
                ]}}}}}"""
                "GetPlayLyricInfo" in url ->
                    """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)"}}}"""
                else -> null
            }
        }
        val qqResolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(qqHttp, { true }))
        assertNull(qqResolver.fetch(114, listOf(qq), CurrentSongDetails(114, "Unravel", "TK", 240_000)))
        assertEquals("001234567890d1", qqResolver.fetch(114, listOf(qq), CurrentSongDetails(114, "Unravel (English Ver.)", "TK", 240_000))?.platformId)
        assertEquals("001234567890d2", qqResolver.fetch(115, listOf(qq), CurrentSongDetails(115, "Rose-Colored Life", "Edith Piaf", null))?.platformId)
        assertEquals("001234567890d3", qqResolver.fetch(116, listOf(qq), CurrentSongDetails(116, "鲜红诅咒", "吐息", null))?.platformId)
        assertNull(qqResolver.fetch(117, listOf(qq), CurrentSongDetails(117, "feat. Guest", "TK", 200_000)))
    }

    @Test fun singleSlotMergedArtistsOverlapAndRemasterWordOrderMatchesExactTier() {
        val qqHttp = Fake { url ->
            when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"001234567890e1","title":"使一颗心免于哀伤","name":"使一颗心免于哀伤",
                     "singer":[{"name":"HOYO-MiX / 知更鸟"}],"album":{"name":""},"interval":210},
                    {"mid":"001234567890e2","title":"Solo","name":"Solo",
                     "singer":[{"name":"Other"}],"album":{"name":""},"interval":210}
                ]}}}}}"""
                "GetPlayLyricInfo" in url ->
                    """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]a(1000,400)b(1400,500)"}}}"""
                else -> null
            }
        }
        val qqResolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(qqHttp, { true }))
        assertEquals("001234567890e1", qqResolver.fetch(120, listOf(qq), CurrentSongDetails(120, "使一颗心免于哀伤", "HOYO-MiX", 210_000))?.platformId)
        assertNull(qqResolver.fetch(121, listOf(qq), CurrentSongDetails(121, "Solo", "HOYO-MiX", 210_000)))

        // Remastered 2011 vs 2011 Remaster matches at EXACT tier (beats high-pop non-remaster and works at delta 3.5s / null duration).
        var ncmRows = """{"id":701,"name":"Bohemian Rhapsody","ar":[{"name":"Queen"}],"al":{"name":""},"dt":354000,"pop":100},""" +
            """{"id":702,"name":"Bohemian Rhapsody (2011 Remaster)","ar":[{"name":"Queen"}],"al":{"name":""},"dt":354000,"pop":40}"""
        val ncmHttp = Fake { url ->
            if ("cloudsearch" in url) """{"code":200,"result":{"songs":[$ncmRows]}}""" else yrc
        }
        val ncmResolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(ncmHttp, { true }))
        assertEquals("702", ncmResolver.fetch(122, listOf(ncm), CurrentSongDetails(122, "Bohemian Rhapsody (Remastered 2011)", "Queen", 354_000))?.platformId)
        ncmRows = """{"id":702,"name":"Bohemian Rhapsody (2011 Remaster)","ar":[{"name":"Queen"}],"al":{"name":""},"dt":357500}"""
        assertEquals("702", ncmResolver.fetch(122, listOf(ncm), CurrentSongDetails(122, "Bohemian Rhapsody (Remastered 2011)", "Queen", 354_000))?.platformId)
        assertEquals("702", ncmResolver.fetch(122, listOf(ncm), CurrentSongDetails(122, "Bohemian Rhapsody (Remastered 2011)", "Queen", null))?.platformId)
        // Different remaster years stay soft-compatible only within <= 2s.
        ncmRows = """{"id":703,"name":"Bohemian Rhapsody (2023 Remaster)","ar":[{"name":"Queen"}],"al":{"name":""},"dt":355500}"""
        assertEquals("703", ncmResolver.fetch(122, listOf(ncm), CurrentSongDetails(122, "Bohemian Rhapsody (2011 Remaster)", "Queen", 354_000))?.platformId)
        assertNull(ncmResolver.fetch(122, listOf(ncm), CurrentSongDetails(122, "Bohemian Rhapsody (2011 Remaster)", "Queen", 353_000)))
    }

    @Test fun sameMasterPoolRescuesAcrossFullArtistTiersWithoutLeakingSharedArtist() {
        val lineOnly = """{"code":200,"lrc":{"lyric":"[00:01.00]plain"}}"""
        val translatedYrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)春(1000,400,0)風"},"tlyric":{"lyric":"[00:00.50]译文"}}"""
        var exactReply = lineOnly
        val http = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[
                    {"id":801,"name":"Bohemian Rhapsody (2011 Remaster)","ar":[{"name":"Queen"}],"al":{"name":""},"dt":354000},
                    {"id":802,"name":"Bohemian Rhapsody","ar":[{"name":"Queen"}],"al":{"name":""},"dt":354200},
                    {"id":803,"name":"Duet","ar":[{"name":"A"},{"name":"B"}],"al":{"name":""},"dt":200000},
                    {"id":804,"name":"Duet","ar":[{"name":"A"},{"name":"C"}],"al":{"name":""},"dt":200100}
                ]}}"""
                "id=801&" in url -> exactReply
                "id=802&" in url -> translatedYrc
                "id=803&" in url -> lineOnly
                "id=804&" in url -> translatedYrc
                else -> null
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        // Exact Remaster lacks word lyrics -> same-master pool falls through to SOFT_REMASTER_FULL_ARTIST (802).
        assertEquals("802", resolver.fetch(130, listOf(ncm), CurrentSongDetails(130, "Bohemian Rhapsody (2011 Remaster)", "Queen", 354_000))?.platformId)

        // When exact tier HAS word lyrics (even without translation), anchor exact tier still wins over lower tier.
        exactReply = yrc
        assertEquals("801", resolver.fetch(130, listOf(ncm), CurrentSongDetails(130, "Bohemian Rhapsody (2011 Remaster)", "Queen", 354_000))?.platformId)

        // SHARED_ARTIST (804) must never leak into an EXACT_TITLE_FULL_ARTIST (803) pool.
        assertNull(resolver.fetch(131, listOf(ncm), CurrentSongDetails(131, "Duet", "A & B", 200_000)))
    }

    @Test fun fallbackSearchSimplifiesAlternateLyricsQueryViaTextKey() {
        val http = Fake { url ->
            when {
                "cloudsearch" in url && "s=%E8%AF%B4%E5%A5%BD%E4%B8%8D%E5%93%AD%20%E5%91%A8%E6%9D%B0%E4%BC%A6&" in url ->
                    """{"code":200,"result":{"songs":[{"id":901,"name":"说好不哭","ar":[{"name":"周杰伦"}],"al":{"name":""},"dt":222000}]}}"""
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[]}}"""
                "id=901&" in url -> yrc
                else -> null
            }
        }
        val simplify: (String) -> String = { it.replace('說', '说').replace('倫', '伦') }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }, textKey = simplify))
        val song = CurrentSongDetails(
            140,
            title = "說好不哭",
            artist = "周杰倫",
            durationMs = 222_000,
            corrected = LyricsTextMatch("Won't Cry", "Jay Chou"),
        )
        assertEquals("901", resolver.fetch(140, listOf(ncm), song)?.platformId)
        assertTrue("Won%27t%20Cry%20Jay%20Chou" in http.urls[0] || "Won't%20Cry%20Jay%20Chou" in http.urls[0])
        assertTrue("%E8%AF%B4%E5%A5%BD%E4%B8%8D%E5%93%AD%20%E5%91%A8%E6%9D%B0%E4%BC%A6" in http.urls[1])
    }

    @Test fun chineseWordLyricsReturnImmediatelyWhileForeignLimitsTranslationProbesToThree() {
        val foreignYrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)そ(1000,400,0)ら"}}"""
        val foreignTranslated = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)そ(1000,400,0)ら"},"tlyric":{"lyric":"[00:00.50]天空"}}"""
        var replies = mapOf<String, String>()
        val http = Fake { url ->
            when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[
                    {"id":1,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":100},
                    {"id":2,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":90},
                    {"id":3,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":80},
                    {"id":4,"name":"Local","ar":[{"name":"Singer"}],"al":{"name":""},"dt":180000,"pop":70}
                ]}}"""
                else -> replies.entries.firstOrNull { (k, _) -> "id=$k&" in url }?.value
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))

        // Non-foreign (Chinese) word lyrics return immediately on the 1st candidate without probing #2..#4.
        replies = mapOf("1" to yrc, "2" to foreignTranslated)
        assertEquals("1", resolver.fetch(150, listOf(ncm), CurrentSongDetails(150, "Local", "Singer", 180_000))?.platformId)
        assertEquals(1, http.urls.count { "/lyric/v1" in it })

        // Foreign without translation probes up to 3rd candidate to pick a translated recording.
        http.urls.clear()
        replies = mapOf("1" to foreignYrc, "2" to foreignYrc, "3" to foreignTranslated, "4" to foreignTranslated)
        val foreignHit = resolver.fetch(151, listOf(ncm), CurrentSongDetails(151, "Local", "Singer", 180_000))
        assertEquals("3", foreignHit?.platformId)
        assertEquals(3, http.urls.count { "/lyric/v1" in it })

        // Foreign translation probe stops after 3rd candidate even if #4 has translation.
        http.urls.clear()
        replies = mapOf("1" to foreignYrc, "2" to foreignYrc, "3" to foreignYrc, "4" to foreignTranslated)
        assertEquals("1", resolver.fetch(152, listOf(ncm), CurrentSongDetails(152, "Local", "Singer", 180_000))?.platformId)
        assertEquals(3, http.urls.count { "/lyric/v1" in it })
        assertFalse(http.urls.any { "id=4&" in it })
    }

    @Test fun exactFullArtistWordlessHitStopsFallbackSearchesImmediately() {
        val lineOnly = """{"code":200,"lrc":{"lyric":"[00:01.00]plain"}}"""
        val http = Fake { url ->
            when {
                "cloudsearch" in url && "s=Lemon%20Kenshi%20Yonezu&" in url ->
                    """{"code":200,"result":{"songs":[{"id":950,"name":"Lemon","ar":[{"name":"Kenshi Yonezu"}],"al":{"name":""},"dt":255000}]}}"""
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[]}}"""
                "id=950&" in url -> lineOnly
                else -> null
            }
        }
        val resolver = AutoLyricsSourceResolver(emptyList(), PlatformLyricsClient(http, { true }))
        val song = CurrentSongDetails(
            160,
            title = "Lemon",
            artist = "Kenshi Yonezu",
            durationMs = 255_000,
            corrected = LyricsTextMatch("Lemon", "Kenshi Yonezu"),
        )
        // Round 1 locates EXACT_TITLE_FULL_ARTIST (950) and confirms it has no word lyrics -> breaks without title-only search.
        assertNull(resolver.fetch(160, listOf(ncm), song))
        assertEquals(1, http.urls.count { "cloudsearch" in it })
        assertEquals(1, http.urls.count { "/lyric/v1" in it })
    }
}
