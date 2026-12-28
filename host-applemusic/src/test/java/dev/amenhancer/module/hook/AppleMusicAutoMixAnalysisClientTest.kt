package dev.amenhancer.module.hook

import dev.amautomix.automix.bridge.AppleAudioAnalysis
import dev.amautomix.automix.bridge.AppleFlexEvent
import dev.amautomix.automix.bridge.AppleVocalRegion
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleMusicAutoMixAnalysisClientTest {
    @Test
    fun `catalog retries only unsupported includes and never pins transient misses`() {
        var now = 1_700_000_000_000L
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM", now / 1000 + 86_400)
        val urls = mutableListOf<String>()
        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = AppleMusicDeveloperTokenProvider(
                httpGet = { _, _ -> """var t="$token";""" }, clockMs = { now }, logger = {},
            ),
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "CN" }, logger = {}),
            httpClient = { url, headers ->
                urls += url
                assertEquals("Bearer $token", headers["Authorization"])
                when (urls.size) {
                    1 -> AmpApiHttpResponse(503, null)
                    2 -> AmpApiHttpResponse(400, null)
                    3 -> AmpApiHttpResponse(200, SONG.replace("raw-genres", "genres"))
                    4 -> AmpApiHttpResponse(404, null)
                    else -> AmpApiHttpResponse(200, SONG.replace("123", "456"))
                }
            },
            clockMs = { now }, missBackoffMs = 100, logger = {},
        )
        assertTrue(client.fetchCatalog("local-id") is AutoMixLookup.Missing)
        assertTrue(client.fetchCatalog("123") is AutoMixLookup.Pending)
        assertTrue(client.fetchCatalog("123") is AutoMixLookup.Pending)
        assertEquals(1, urls.size)
        now += 101
        val result = client.fetchCatalog("123")
        assertTrue(result is AutoMixLookup.Resolved)
        val song = result.value!!
        assertEquals(180000L, song.durationMs)
        assertEquals(false, song.supportsSmartTransitions)
        assertEquals(17, song.genreTree!!.mainId)
        assertEquals(setOf(34), song.genreTree.ancestorIds)
        assertSame(song, client.fetchCatalog("123").value)
        assertNotNull(client.fetchCatalog("456").value?.genreTree)
        val raw = "https://amp-api.music.apple.com/v1/catalog/cn/songs?ids=123&include=raw-genres&extend=supportsSmartTransitions"
        val normal = raw.replace("raw-genres", "genres")
        assertEquals(listOf(raw, raw, normal, raw.replace("123", "456"), normal.replace("123", "456")), urls)
    }

    @Test
    fun `catalog token and network failures stay pending and do not poison audio analysis`() {
        var now = 1_700_000_000_000L
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM", now / 1000 + 86_400)
        var tokenAvailable = false
        var catalogCalls = 0
        var analysisCalls = 0
        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = AppleMusicDeveloperTokenProvider(
                httpGet = { _, _ -> if (tokenAvailable) """var t="$token";""" else null }, clockMs = { now }, logger = {},
            ),
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "us" }, logger = {}),
            httpClient = { url, _ ->
                when {
                    "?ids=" in url -> if (++catalogCalls == 1) null else AmpApiHttpResponse(200, SONG)
                    "/audio-analysis?" in url -> {
                        analysisCalls++
                        AmpApiHttpResponse(200, FULL_AUDIO_ANALYSIS_JSON)
                    }
                    else -> AmpApiHttpResponse(404, null)
                }
            },
            clockMs = { now }, missBackoffMs = 100, logger = {},
        )
        assertTrue(client.fetchCatalog("123") is AutoMixLookup.Pending)
        tokenAvailable = true
        assertTrue(client.fetch("123") is AutoMixLookup.Resolved)
        assertTrue(client.fetchCatalog("123") is AutoMixLookup.Pending)
        assertEquals(0, catalogCalls)
        now += 100
        assertTrue(client.fetchCatalog("123") is AutoMixLookup.Pending)
        assertTrue(client.fetchCatalog("123") is AutoMixLookup.Pending)
        assertEquals(1, catalogCalls)
        now += 100
        assertEquals(17, client.fetchCatalog("123").value?.genreTree?.mainId)
        assertEquals(2, catalogCalls)
        assertEquals(1, analysisCalls)
    }

    @Test
    fun `catalog caches confirmed missing genres and not found and retains an explicit veto`() {
        var now = 1_700_000_000_000L
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM", now / 1000 + 86_400)
        val emptyGenres = """{"data":[{"id":"123","type":"songs","attributes":{"durationInMillis":180000},
            "relationships":{"raw-genres":{"data":[]}}}]}"""
        val optOut = emptyGenres.replace("123", "456")
            .replace("\"durationInMillis\":180000", "\"durationInMillis\":180000,\"supportsSmartTransitions\":false")
        val urls = mutableListOf<String>()
        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = AppleMusicDeveloperTokenProvider(
                httpGet = { _, _ -> """var t="$token";""" }, clockMs = { now }, logger = {},
            ),
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "us" }, logger = {}),
            httpClient = { url, _ ->
                urls += url
                when {
                    "ids=123&" in url -> AmpApiHttpResponse(200, emptyGenres)
                    "ids=456&" in url -> AmpApiHttpResponse(200, optOut)
                    else -> AmpApiHttpResponse(404, null)
                }
            },
            clockMs = { now }, missBackoffMs = 100, logger = {},
        )
        val empty = client.fetchCatalog("123")
        val missing = client.fetchCatalog("789")
        val denied = client.fetchCatalog("456")
        assertTrue(empty is AutoMixLookup.Missing)
        assertEquals(180_000L, empty.value?.durationMs)
        assertNull(empty.value?.genreTree)
        assertTrue(missing is AutoMixLookup.Missing)
        assertNull(missing.value)
        assertTrue(denied is AutoMixLookup.Resolved)
        assertEquals(false, denied.value?.supportsSmartTransitions)
        now += 1_000
        assertSame(empty, client.fetchCatalog("123"))
        assertSame(missing, client.fetchCatalog("789"))
        assertSame(denied, client.fetchCatalog("456"))
        assertEquals(4, urls.size)
    }

    @Test
    fun `only complete ordered genre relationships qualify and invalid trees retain the opt out`() {
        fun parse(body: String) = AppleMusicAutoMixAnalysisClient.parseCatalogSong(JSONObject(body), "123").value
        assertEquals(17, parse(SONG)!!.genreTree!!.mainId)
        assertNull(parse(SONG.replace("123", "789")))
        for (invalid in listOf(
            SONG.replace("\"raw-genres\":{", "\"raw-genres\":{\"next\":\"page2\","),
            SONG.replace("\"17\"", "\"+17\""),
            SONG.replace("\"parentId\":\"34\"", "\"parentId\":\"not-an-id\""),
            SONG.replace("\"parentId\":\"34\"", "\"parentId\":\"12\""),
        )) {
            val song = parse(invalid)!!
            assertNull(song.genreTree)
            assertEquals(false, song.supportsSmartTransitions)
        }
    }

    @Test
    fun `incomplete genre relationship remains pending while keeping the observed duration`() {
        val partial = SONG.replace("\"raw-genres\":{", "\"raw-genres\":{\"next\":\"page2\",").replace("false", "true")
        val result = AppleMusicAutoMixAnalysisClient.parseCatalogSong(JSONObject(partial), "123")
        assertTrue(result is AutoMixLookup.Pending)
        assertEquals(180_000L, result.value?.durationMs)
        assertNull(result.value?.genreTree)
    }

    @Test
    fun `empty vocal array is known but missing or malformed activity is unknown`() {
        fun known(value: String): Boolean {
            val json = JSONObject(FULL_AUDIO_ANALYSIS_JSON)
            val attrs = json.getJSONArray("data").getJSONObject(0).getJSONObject("attributes")
            attrs.remove("vocalActivities")
            attrs.remove("vocalActivity")
            if (value.isNotEmpty()) attrs.put("vocalActivity", org.json.JSONArray(value))
            return AppleMusicAutoMixAnalysisClient.parseAudioAnalysis(json)!!.vocalMapKnown
        }
        assertEquals(true, known("[]"))
        assertEquals(false, known(""))
        assertEquals(false, known("[{}]"))
        assertEquals(false, known("""[{"startInMilliseconds":1,"endInMilliseconds":5,"strength":"bad"}]"""))
    }

    @Test
    fun `parses full audio-analysis and flexml-analysis responses and caches hit`() {
        val now = 1_700_000_000_000L
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM1", (now / 1000L) + 86_400L)
        val tokenProvider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ -> """var t="$token";""" },
            clockMs = { now },
            logger = {},
        )
        val storefrontProvider = AppleMusicStorefrontProvider(
            observedStorefront = { "CN" },
            logger = {},
        )
        val requests = mutableListOf<Pair<String, Map<String, String>>>()

        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = tokenProvider,
            storefrontProvider = storefrontProvider,
            httpClient = { url, headers ->
                requests += url to headers
                when {
                    url.endsWith("/audio-analysis?extend=loudnessCurve") ->
                        AmpApiHttpResponse(200, FULL_AUDIO_ANALYSIS_JSON)
                    url.endsWith("/flexml-analysis") ->
                        AmpApiHttpResponse(200, FULL_FLEXML_JSON)
                    else -> AmpApiHttpResponse(404, null)
                }
            },
            clockMs = { now },
            logger = {},
        )

        val analysis = client.fetch("123456789").value
        assertNotNull(analysis)
        analysis!!

        assertEquals(2, requests.size)
        assertEquals(
            "https://amp-api.music.apple.com/v1/catalog/cn/songs/123456789/audio-analysis?extend=loudnessCurve",
            requests[0].first,
        )
        assertEquals(
            "https://amp-api.music.apple.com/v1/catalog/cn/songs/123456789/flexml-analysis",
            requests[1].first,
        )
        assertEquals("Bearer $token", requests[0].second["Authorization"])
        assertEquals("https://music.apple.com", requests[0].second["Origin"])
        assertEquals("https://music.apple.com/", requests[0].second["Referer"])
        assertEquals("application/json", requests[0].second["Accept"])

        assertEquals(124.5, analysis.bpm, 1e-9)
        assertEquals(124.0, analysis.bpmBeginning!!, 1e-9)
        assertEquals(125.0, analysis.bpmEnding!!, 1e-9)
        assertEquals(0.42, analysis.percentDeviation!!, 1e-9)
        assertArrayEquals(longArrayOf(500L, 1000L, 1500L, 2000L), analysis.beatsMs)
        assertArrayEquals(longArrayOf(500L, 2500L), analysis.barsMs)
        assertEquals("C minor", analysis.key)
        assertEquals("C minor", analysis.keyBeginning)
        assertEquals("G major", analysis.keyEnding)
        assertEquals(-7.8, analysis.loudness!!, 1e-9)
        assertEquals(-9.1, analysis.loudnessBeginning!!, 1e-9)
        assertEquals(-11.4, analysis.loudnessEnding!!, 1e-9)
        assertEquals(0.81, analysis.energy!!, 1e-9)
        assertEquals(0.73, analysis.danceability!!, 1e-9)
        assertEquals(0.12, analysis.acousticness!!, 1e-9)
        assertEquals(0.64, analysis.melodicness!!, 1e-9)
        assertEquals(0.55, analysis.valence!!, 1e-9)
        assertEquals(listOf(-18.5, -12.0, -7.25), analysis.loudnessCurve)
        assertEquals(
            listOf(
                AppleVocalRegion(1_000L, 5_000L, "low"),
                AppleVocalRegion(12_000L, 20_000L, "high"),
            ),
            analysis.vocalActivity,
        )
        assertEquals(
            listOf(
                AppleFlexEvent(0.5, scale = 0, amplitude = 0.25),
                AppleFlexEvent(2.5, scale = 1, amplitude = 0.80),
                AppleFlexEvent(10.0, scale = 2, amplitude = 0.50),
                AppleFlexEvent(32.0, scale = 3, amplitude = 0.99),
            ),
            analysis.flexEvents,
        )

        // Second fetch hits LRU cache without any network call.
        assertSame(analysis, client.fetch("123456789").value)
        assertEquals(2, requests.size)
    }

    @Test
    fun `retries audio-analysis once after HTTP 401 and refreshes developer token`() {
        val now = 1_700_000_000_000L
        val token1 = AppleMusicDeveloperTokenProviderTest.fakeJwt("OLD", (now / 1000L) + 86_400L)
        val token2 = AppleMusicDeveloperTokenProviderTest.fakeJwt("NEW", (now / 1000L) + 86_400L)
        val tokenDownloads = AtomicInteger(0)
        val tokenProvider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ ->
                val value = if (tokenDownloads.incrementAndGet() == 1) token1 else token2
                """var t="$value";"""
            },
            clockMs = { now },
            logger = {},
        )
        val seenAuth = mutableListOf<String?>()

        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = tokenProvider,
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "us" }, logger = {}),
            httpClient = { url, headers ->
                val auth = headers["Authorization"]
                seenAuth += auth
                when {
                    url.endsWith("/audio-analysis?extend=loudnessCurve") && auth == "Bearer $token1" ->
                        AmpApiHttpResponse(401, null)
                    url.endsWith("/audio-analysis?extend=loudnessCurve") && auth == "Bearer $token2" ->
                        AmpApiHttpResponse(200, FULL_AUDIO_ANALYSIS_JSON)
                    url.endsWith("/flexml-analysis") && auth == "Bearer $token2" ->
                        AmpApiHttpResponse(200, FULL_FLEXML_JSON)
                    else -> AmpApiHttpResponse(500, null)
                }
            },
            clockMs = { now },
            logger = {},
        )

        val result = client.fetch("99887766").value
        assertNotNull(result)
        assertEquals(2, tokenDownloads.get())
        assertEquals(listOf("Bearer $token1", "Bearer $token2", "Bearer $token2"), seenAuth)
        assertEquals(4, result!!.flexEvents.size)
    }

    @Test
    fun `stops after one 401 retry and falls back to host analysis`() {
        val now = 1_700_000_000_000L
        val token1 = AppleMusicDeveloperTokenProviderTest.fakeJwt("OLD", (now / 1000L) + 86_400L)
        val token2 = AppleMusicDeveloperTokenProviderTest.fakeJwt("NEW", (now / 1000L) + 86_400L)
        val tokenDownloads = AtomicInteger(0)
        val httpCalls = AtomicInteger(0)
        val fallback = AppleAudioAnalysis(bpm = 118.0, beatsMs = longArrayOf(500L, 1000L))
        val tokenProvider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ ->
                val value = if (tokenDownloads.incrementAndGet() == 1) token1 else token2
                """var t="$value";"""
            },
            clockMs = { now },
            logger = {},
        )

        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = tokenProvider,
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "us" }, logger = {}),
            httpClient = { _, _ ->
                httpCalls.incrementAndGet()
                AmpApiHttpResponse(401, null)
            },
            clockMs = { now },
            logger = {},
        )

        val result = client.fetch("44556677", hostFallback = { fallback })
        assertTrue(result is AutoMixLookup.Pending)
        assertSame(fallback, result.value)
        assertEquals(2, httpCalls.get())
        assertEquals(2, tokenDownloads.get())
        assertNull(client.cached("44556677"))
    }

    @Test
    fun `degrades to empty flexEvents when flexml returns 404`() {
        val now = 1_700_000_000_000L
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM1", (now / 1000L) + 86_400L)
        val tokenProvider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ -> """var t="$token";""" },
            clockMs = { now },
            logger = {},
        )

        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = tokenProvider,
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "jp" }, logger = {}),
            httpClient = { url, _ ->
                when {
                    url.endsWith("/audio-analysis?extend=loudnessCurve") ->
                        AmpApiHttpResponse(200, FULL_AUDIO_ANALYSIS_JSON)
                    url.endsWith("/flexml-analysis") ->
                        AmpApiHttpResponse(404, null)
                    else -> null
                }
            },
            clockMs = { now },
            logger = {},
        )

        val result = client.fetch("55443322").value
        assertNotNull(result)
        assertEquals(124.5, result!!.bpm, 1e-9)
        assertEquals(emptyList<AppleFlexEvent>(), result.flexEvents)
        assertSame(result, client.cached("55443322"))
    }

    @Test
    fun `offline hostFallback does not pollute online cache and retries after miss backoff`() {
        val clock = AtomicLong(1_700_000_000_000L)
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM1", (clock.get() / 1000L) + 86_400L)
        val tokenProvider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ -> """var t="$token";""" },
            clockMs = clock::get,
            logger = {},
        )
        var online = false
        val httpCalls = AtomicInteger(0)
        val fallbackAnalysis = AppleAudioAnalysis(bpm = 120.0, beatsMs = longArrayOf(500L, 1000L))

        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = tokenProvider,
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "us" }, logger = {}),
            httpClient = { url, _ ->
                httpCalls.incrementAndGet()
                if (!online) return@AppleMusicAutoMixAnalysisClient null
                when {
                    url.endsWith("/audio-analysis?extend=loudnessCurve") ->
                        AmpApiHttpResponse(200, FULL_AUDIO_ANALYSIS_JSON)
                    url.endsWith("/flexml-analysis") ->
                        AmpApiHttpResponse(200, FULL_FLEXML_JSON)
                    else -> null
                }
            },
            clockMs = clock::get,
            missBackoffMs = 15_000L,
            logger = {},
        )

        // First call offline -> hits network once, returns fallback without polluting online cache.
        val offline1 = client.fetch("777777", hostFallback = { fallbackAnalysis })
        assertTrue(offline1 is AutoMixLookup.Pending)
        assertSame(fallbackAnalysis, offline1.value)
        assertNull(client.cached("777777"))
        assertEquals(1, httpCalls.get())

        // Within 15s backoff -> skips network and still serves hostFallback.
        clock.addAndGet(5_000L)
        val offline2 = client.fetch("777777", hostFallback = { fallbackAnalysis })
        assertTrue(offline2 is AutoMixLookup.Pending)
        assertSame(fallbackAnalysis, offline2.value)
        assertEquals(1, httpCalls.get())

        // Backoff expires and network recovers -> upgrades to full online analysis with flexEvents.
        online = true
        clock.addAndGet(11_000L)
        val recovered = client.fetch("777777", hostFallback = { fallbackAnalysis }).value
        assertNotNull(recovered)
        assertEquals(4, recovered!!.flexEvents.size)
        assertSame(recovered, client.cached("777777"))
        assertEquals(3, httpCalls.get())
    }

    @Test
    fun `rejects non-catalog ids and evicts least-recently-used entries`() {
        val now = 1_700_000_000_000L
        val token = AppleMusicDeveloperTokenProviderTest.fakeJwt("TEAM1", (now / 1000L) + 86_400L)
        val tokenProvider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ -> """var t="$token";""" },
            clockMs = { now },
            logger = {},
        )
        val httpCalls = AtomicInteger(0)
        val client = AppleMusicAutoMixAnalysisClient(
            tokenProvider = tokenProvider,
            storefrontProvider = AppleMusicStorefrontProvider(observedStorefront = { "us" }, logger = {}),
            httpClient = { url, _ ->
                httpCalls.incrementAndGet()
                if (url.endsWith("/audio-analysis?extend=loudnessCurve")) {
                    AmpApiHttpResponse(200, FULL_AUDIO_ANALYSIS_JSON)
                } else {
                    AmpApiHttpResponse(404, null)
                }
            },
            clockMs = { now },
            maxCacheEntries = 2,
            logger = {},
        )

        assertTrue(client.fetch("i.libraryId") is AutoMixLookup.Missing)
        assertTrue(client.fetch("") is AutoMixLookup.Missing)
        assertEquals(0, httpCalls.get())

        assertNotNull(client.fetch("1001").value)
        assertNotNull(client.fetch("1002").value)
        // Touch 1001 so 1002 becomes LRU.
        assertNotNull(client.fetch("1001").value)
        assertNotNull(client.fetch("1003").value)

        assertNotNull(client.cached("1001"))
        assertNull(client.cached("1002"))
        assertNotNull(client.cached("1003"))
    }

    @Test
    fun `parses catalog genre tree when root parentId and relationship next are explicit JSON null`() {
        val json = org.json.JSONObject(
            """
            {"data":[{"id":"123","type":"songs",
              "attributes":{"durationInMillis":180000,"supportsSmartTransitions":true},
              "relationships":{"raw-genres":{"next":null,"data":[
                {"id":"34","type":"genres","attributes":{"parentId":null}},
                {"id":"14","type":"genres","attributes":{"parentId":"34"}}
              ]}}}]}
            """.trimIndent(),
        )
        val parsed = AppleMusicAutoMixAnalysisClient.parseCatalogSong(json, "123").value
        assertNotNull(parsed?.genreTree)
        assertEquals(34, parsed?.genreTree?.rootId)
        assertEquals(14, parsed?.genreTree?.mainId)
        assertEquals(true, parsed?.supportsSmartTransitions)
    }

    private companion object {
        val SONG = """
            {"data":[{"id":"999","type":"songs"},{"id":"123","type":"songs",
              "attributes":{"durationInMillis":180000,"supportsSmartTransitions":false},
              "relationships":{"raw-genres":{"data":[
                {"id":"34","type":"genres"},
                {"id":"17","type":"genres","attributes":{"parentId":"34"}},
                {"id":"14","type":"genres","attributes":{"parentId":"34"}}
              ]}}}]}
        """.trimIndent()

        val FULL_AUDIO_ANALYSIS_JSON = """
            {
              "data": [
                {
                  "id": "123456789",
                  "type": "audio-analysis",
                  "attributes": {
                    "beats": {
                      "beatsInMilliseconds": [500, 1000, "bad", 1500, 2000],
                      "barsInMilliseconds": [500, 2500]
                    },
                    "bpm": {
                      "main": 124.5,
                      "beginning": 124.0,
                      "ending": 125.0,
                      "percentDeviation": 0.42
                    },
                    "key": {
                      "main": { "tonic": "C", "mode": "minor" },
                      "beginning": { "tonic": "C", "mode": "minor" },
                      "ending": { "tonic": "G", "mode": "major" }
                    },
                    "loudness": {
                      "main": { "value": -7.8 },
                      "beginning": { "value": -9.1 },
                      "ending": { "value": -11.4 }
                    },
                    "energy": { "main": 0.81 },
                    "danceability": { "main": 0.73 },
                    "acousticness": { "main": 0.12 },
                    "melodicness": { "main": 0.64 },
                    "valence": { "main": 0.55 },
                    "vocalActivity": [
                      { "startInMilliseconds": 12000, "endInMilliseconds": 20000, "strength": "high" }
                    ],
                    "vocalActivities": [
                      { "startInMilliseconds": 1000, "endInMilliseconds": 5000, "strength": "low" }
                    ],
                    "loudnessCurve": {
                      "value": [-18.5, -12.0, null, -7.25]
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val FULL_FLEXML_JSON = """
            {
              "data": [
                {
                  "id": "123456789",
                  "type": "flexml-analysis",
                  "attributes": {
                    "videoEvents": {
                      "timeInSeconds": [0.5, 1.0, 2.5, 5.0, 10.0, 20.0, 32.0, 40.0],
                      "score": [225, 150, 480, 350, 650, 750, 899, 900]
                    }
                  }
                }
              ]
            }
        """.trimIndent()
    }
}
