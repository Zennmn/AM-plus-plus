package dev.amenhancer.module.hook

import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.ModuleSettings
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLyricsReplacementSessionTest {
    @Test
    fun untranslatedNativeWordsSkipOnlySupplementalSources() {
        val native = CustomLyricsSources.AM_NATIVE
        val amll = CustomLyricsSources.AMLL
        val amLyrics = CustomLyricsSources.AM_LYRICS
        val luna = CustomLyricsSources.LUNABEAT
        val pair = listOf(CustomLyricsSources.NETEASE, CustomLyricsSources.QQ_MUSIC)
        val settings = ModuleSettings(customLyricsEnabled = true, automaticLyricsEnabled = true,
            fallbackLyricsEnabled = true, automaticLyricsSourceOrder = listOf(amll, native, luna, amLyrics) + pair)
        val primaries = listOf(amll, luna, amLyrics)
        val foreign = TtmlDocumentMetadata(TtmlTimingMode.WORD, "ja", false)
        fun plan(meta: TtmlDocumentMetadata?, available: Boolean = true) =
            automaticLyricsLookupSources(settings, available, meta)

        assertEquals(primaries, plan(foreign))
        assertEquals(primaries, plan(foreign, available = false))
        assertEquals(primaries, automaticLyricsLookupSources(settings.copy(fallbackLyricsEnabled = false), true, foreign))
        assertEquals(listOf(amll), plan(foreign.copy(hasTranslation = true)))
        assertEquals(listOf(amll), plan(foreign.copy(language = "zh-Hans")))
        assertEquals(listOf(amll), plan(null))
        assertEquals(primaries + pair, plan(foreign.copy(timingMode = TtmlTimingMode.NON_WORD)))
        assertEquals(primaries + pair, plan(null, available = false))
    }

    @Test
    fun lateUntranslatedWordResultRetiresThePlatformPlanAndItsCache() {
        val settings = ModuleSettings(customLyricsEnabled = true, automaticLyricsEnabled = true, fallbackLyricsEnabled = true)
        val words = TtmlDocumentMetadata(TtmlTimingMode.WORD, "en", false)
        val all = automaticLyricsLookupSources(settings, false, null)
        val eligible = automaticLyricsLookupSources(settings, true, words)
        val queued = QueuedExecutor()
        val reads = mutableListOf<String>()
        val requests = mutableListOf<String>()
        val cache = object : AutoLyricsCache by MemoryCache() {
            override fun readCandidate(appleMusicId: Long, source: String): AutoLyricsCandidate? {
                reads += source
                return if (source in CustomLyricsSources.FALLBACKS) AutoLyricsCandidate(source, WORD_TTML) else null
            }
        }
        val session = session(queued, cache, fetch = { _, source ->
            requests += source
            if (source in CustomLyricsSources.FALLBACKS) AutoLyricsCandidate(source, WORD_TTML) else null
        }, parse = { Pointer() }, sources = all)
        session.ensureRequested(42)
        queued.runNext()
        assertEquals(all.first { it in CustomLyricsSources.FALLBACKS }, session.candidateFor(42)?.source)
        assertTrue(session.hasPendingLookup(42))
        reads.clear()
        session.configureSources(42, eligible)
        session.ensureRequested(42)
        queued.runAll()
        assertEquals(eligible, requests)
        assertTrue(reads.none { it in CustomLyricsSources.FALLBACKS })
        assertNull(session.readyReplacementFor(42))
        assertTrue(session.hasLookupMiss(42))
    }

    @Test
    fun nativeWordsRetireAnAlreadyDisplayedPlatformButStillAllowLunabeat() {
        val settings = ModuleSettings(customLyricsEnabled = true, fallbackLyricsEnabled = true)
        val words = TtmlDocumentMetadata(TtmlTimingMode.WORD, "ja", false)
        val known = automaticLyricsLookupSources(settings, true, words)
        for (platform in CustomLyricsSources.FALLBACKS) {
            val queued = QueuedExecutor()
            var available = platform
            val session = session(queued, fetch = { _, source ->
                if (source == available) AutoLyricsCandidate(source, WORD_TTML) else null
            }, parse = { Pointer() }, sources = automaticLyricsLookupSources(settings, false, null))
            session.ensureRequested(42)
            queued.runAll()
            assertEquals(platform, session.candidateFor(42)?.source)

            available = CustomLyricsSources.LUNABEAT
            session.configureSources(42, known)
            assertNull(session.readyReplacementFor(42))
            session.refreshCached(42, platform)
            session.ensureRequested(42)
            queued.runAll()
            assertEquals(CustomLyricsSources.LUNABEAT, session.candidateFor(42)?.source)
        }
    }

    @Test
    fun `cold lookup keeps original path until a validated candidate publishes`() {
        val queued = QueuedExecutor()
        val cache = MemoryCache()
        val pointer = Pointer()
        var fetches = 0
        var published = 0
        var fresh = 0
        val session = session(
            queued = queued,
            cache = cache,
            fetch = { _, source ->
                assertEquals(CustomLyricsSources.AMLL, source)
                fetches += 1
                AutoLyricsCandidate(source, WORD_TTML)
            },
            parse = { pointer },
            onSettled = { published += 1 },
            onFresh = { fresh += 1 },
        )

        assertNull(session.replacementFor(42L))
        assertEquals(0, fetches)

        queued.runAll()

        assertSame(pointer, session.replacementFor(42L))
        assertEquals(1, fetches)
        assertEquals(1, published)
        assertEquals(1, fresh)
        assertEquals(42L, pointer.adamId)
        assertEquals(WORD_TTML, cache.values[42L to CustomLyricsSources.AMLL]?.ttml)
    }

    @Test
    fun `a persisted Word cache is prepared before any network source`() {
        val queued = QueuedExecutor()
        val cache = MemoryCache(
            mapOf(
                (42L to CustomLyricsSources.AMLL) to
                    AutoLyricsCandidate(CustomLyricsSources.AMLL, WORD_TTML),
            ),
        )
        val pointer = Pointer()
        var fetches = 0
        val session = session(
            queued = queued,
            cache = cache,
            fetch = { _, _ ->
                fetches += 1
                AutoLyricsCandidate(CustomLyricsSources.LUNABEAT, WORD_TTML)
            },
            parse = { pointer },
        )

        assertNull(session.replacementFor(42L))
        queued.runAll()

        assertSame(pointer, session.readyReplacementFor(42L))
        assertEquals(0, fetches)
    }

    @Test
    fun `new song prepares its cache while an old lookup is queued for network`() {
        val cacheWorker = QueuedExecutor()
        val networkWorker = QueuedExecutor()
        val source = CustomLyricsSources.AMLL
        val candidate = AutoLyricsCandidate(source, WORD_TTML)
        val cache = MemoryCache(mapOf((43L to source) to candidate))
        val pointer = Pointer()
        val settled = mutableListOf<Long>()
        val fetched = mutableListOf<Long>()
        val session = session(
            queued = cacheWorker,
            networkExecutor = networkWorker,
            cache = cache,
            fetch = { id, _ -> fetched += id; null },
            parse = { pointer },
            onSettled = { settled += it },
        )
        session.ensureRequested(42L)
        cacheWorker.runNext()
        assertTrue(session.hasPendingLookup(42L))
        assertTrue(settled.isEmpty())

        session.onSongChanged(43L)
        session.configureSources(43L, listOf(source))
        assertNull(session.replacementFor(43L))
        assertTrue(session.hasPendingLookup(43L))
        cacheWorker.runNext()

        assertSame(pointer, session.readyReplacementFor(43L))
        assertEquals(43L, pointer.adamId)
        assertFalse(session.hasPendingLookup(43L))
        assertEquals(listOf(43L), settled)

        networkWorker.runNext()
        assertTrue(fetched.isEmpty())
        assertEquals(listOf(43L), settled)
    }

    @Test
    fun `a first lookup holds native for at most 1500 ms including cache time`() {
        val cacheWorker = QueuedExecutor()
        val networkWorker = QueuedExecutor()
        val cache = MemoryCache()
        val pointer = Pointer()
        val settled = mutableListOf<Long>()
        var now = 1_000L
        lateinit var current: () -> Boolean
        val session = session(
            queued = cacheWorker,
            networkExecutor = networkWorker,
            cache = cache,
            fetch = { _, source -> AutoLyricsCandidate(source, WORD_TTML) },
            parse = { pointer },
            onSettled = { settled += it },
            lookupTimeMs = { now },
        )
        session.ensureRequested(42L)
        now += 400L
        assertTrue(session.shouldHoldNative(42L) { delay, isCurrent ->
            assertEquals(1_100L, delay)
            current = isCurrent
        })
        cacheWorker.runNext()
        assertTrue(settled.isEmpty())
        assertTrue(session.hasPendingLookup(42L))
        assertNull(session.readyReplacementFor(42L))
        now += 1_100L
        assertTrue(current())
        assertFalse(session.shouldHoldNative(42L) { _, _ -> error("budget exhausted") })
        networkWorker.runNext()

        assertSame(pointer, session.readyReplacementFor(42L))
        assertEquals(WORD_TTML, cache.values[42L to CustomLyricsSources.AMLL]?.ttml)
        assertEquals(listOf(42L), settled)
        assertFalse(session.hasPendingLookup(42L))
        assertFalse(current())
    }

    @Test fun cacheHitEndsNativeWaitBeforeHigherSourcesFinish() {
        val queued = QueuedExecutor()
        val high = CustomLyricsSources.AM_LYRICS
        val saved = AutoLyricsCandidate(CustomLyricsSources.QQ_MUSIC, WORD_TTML, platformId = "001234567890ab")
        val cache = MemoryCache(mapOf((42L to saved.source) to saved))
        val session = session(queued, cache, { _, source -> AutoLyricsCandidate(source, WORD_TTML) },
            { Pointer() }, sources = listOf(high, saved.source, CustomLyricsSources.NETEASE))
        session.ensureRequested(42)
        lateinit var timer: () -> Boolean
        assertTrue(session.shouldHoldNative(42) { _, check -> timer = check })
        queued.runNext()
        assertSame(saved, session.candidateFor(42))
        assertTrue(session.hasPendingLookup(42))
        assertFalse(timer())
        assertFalse(session.shouldHoldNative(42) { _, _ -> error("cache already available") })
        queued.runNext()
        assertEquals(high, session.candidateFor(42)?.source)
        assertSame(saved, cache.values[42L to saved.source])
    }

    @Test fun firstVisitBudgetSurvivesReplanningAndDoesNotDelayAReplay() {
        val queued = QueuedExecutor()
        var now = 100L
        val amll = CustomLyricsSources.AMLL
        val session = session(queued, fetch = { _, _ -> null }, parse = { Pointer() }, lookupTimeMs = { now })
        session.ensureRequested(42)
        now += 900
        session.configureSources(42, listOf(amll, CustomLyricsSources.LUNABEAT))
        session.ensureRequested(42)
        assertTrue(session.shouldHoldNative(42) { delay, _ -> assertEquals(600L, delay) })
        queued.runAll()
        session.onSongChanged(43)
        session.onSongChanged(42)
        session.configureSources(42, listOf(amll))
        session.ensureRequested(42)
        assertFalse(session.shouldHoldNative(42) { _, _ -> error("replay") })
        queued.runAll()
    }

    @Test fun lowerSourcesDoNotHoldNativeAfterTheLastHigherNameMiss() {
        val queued = QueuedExecutor()
        val high = CustomLyricsSources.AM_LYRICS
        val low = CustomLyricsSources.AMLL
        val events = mutableListOf<String>()
        lateinit var session: AutoLyricsReplacementSession
        val resolver = dev.amenhancer.module.lyrics.source.AutoLyricsSourceResolver(
            listOf(high, low).map { source ->
                dev.amenhancer.module.lyrics.source.AutoLyricsSource(source, {
                    events += "name $source"
                    null
                }) { events += "ID $source"; null }
            })
        session = AutoLyricsReplacementSession(
            fetchCandidate = { id, sources, releaseNative, current ->
                resolver.fetch(id, sources, dev.amenhancer.module.CurrentSongDetails(id, "Day", "A"),
                    onFinalPass = { if (it == low) releaseNative() }, current = current)
            },
            cache = MemoryCache(), parseTtml = { null }, isAlive = { false }, verifyPtr = { false },
            readAdamId = { null }, bindAdamId = { _, _ -> false }, executor = queued, logger = {},
            onLookupSettled = { if (session.hasPendingLookup(it)) events += "native" },
        )
        session.onSongChanged(42)
        session.configureSources(42, listOf(high, low))
        session.ensureRequested(42)
        lateinit var timer: () -> Boolean
        assertTrue(session.shouldHoldNative(42) { _, check -> timer = check })
        queued.runAll()
        assertEquals(listOf("ID $high", "ID $low", "name $high", "native", "name $low"), events)
        assertFalse(timer())
    }

    @Test fun nativeArrivalDoesNotEvictAHigherPriorityHit() {
        val queued = QueuedExecutor()
        val high = CustomLyricsSources.AM_LYRICS
        val session = session(queued, fetch = { _, source -> AutoLyricsCandidate(source, WORD_TTML) },
            parse = { Pointer() }, sources = listOf(high, CustomLyricsSources.AMLL, CustomLyricsSources.NETEASE))
        session.ensureRequested(42)
        queued.runAll()
        val first = checkNotNull(session.readyReplacementFor(42))
        session.configureSources(42, listOf(high))
        assertSame(first, session.replacementFor(42))
        assertFalse(session.hasPendingLookup(42))
    }

    @Test
    fun `stale generation cannot publish after the current song changes`() {
        val queued = QueuedExecutor()
        var fetches = 0
        var published = 0
        val session = session(
            queued = queued,
            fetch = { _, source ->
                fetches += 1
                AutoLyricsCandidate(source, WORD_TTML)
            },
            parse = { Pointer() },
            onSettled = { published += 1 },
        )

        session.onSongChanged(42L)
        assertNull(session.replacementFor(42L))
        session.onSongChanged(43L)
        queued.runAll()

        assertNull(session.readyReplacementFor(42L))
        assertEquals(0, fetches)
        assertEquals(0, published)
    }

    @Test
    fun `repeated metadata for the same song keeps the pending lookup and pointer`() {
        val queued = QueuedExecutor()
        val pointer = Pointer()
        var fetches = 0
        val session = session(
            queued = queued,
            fetch = { _, source ->
                fetches += 1
                AutoLyricsCandidate(source, WORD_TTML)
            },
            parse = { pointer },
        )

        session.onSongChanged(42L)
        session.ensureRequested(42L)
        session.onSongChanged(42L)
        queued.runAll()

        assertEquals(1, fetches)
        assertSame(pointer, session.readyReplacementFor(42L))
    }

    @Test
    fun `an ineligible lookup wakes the selector without throttling a later eligible lookup`() {
        val queued = QueuedExecutor()
        val settled = mutableListOf<Long>()
        var allowed = true
        var fetches = 0
        lateinit var session: AutoLyricsReplacementSession
        session = session(
            queued = queued,
            fetch = { _, source ->
                fetches += 1
                AutoLyricsCandidate(source, WORD_TTML)
            },
            parse = { Pointer() },
            isAllowed = { allowed },
            onSettled = { id ->
                settled += id
                if (!allowed) session.replacementFor(id)
            },
        )

        session.ensureRequested(42L)
        allowed = false
        queued.runAll()

        assertEquals(listOf(42L), settled)
        assertEquals(0, fetches)
        assertFalse(session.hasPendingLookup(42L))

        allowed = true
        assertFalse(session.hasLookupMiss(42L))
        session.ensureRequested(42L)
        queued.runAll()
        assertEquals(1, fetches)
        assertEquals(listOf(42L, 42L), settled)
    }

    @Test
    fun `a cache generation change wakes a fresh lookup without a miss or cooldown`() {
        val queued = QueuedExecutor()
        val network = QueuedExecutor()
        val cache = MemoryCache()
        val pointer = Pointer()
        val fetchGenerations = mutableListOf<Long>()
        val settled = mutableListOf<Long>()
        lateinit var session: AutoLyricsReplacementSession
        session = session(
            queued = queued,
            networkExecutor = network,
            cache = cache,
            fetch = { _, source ->
                fetchGenerations += cache.generation()
                if (fetchGenerations.size == 1) cache.currentGeneration++
                AutoLyricsCandidate(source, WORD_TTML)
            },
            parse = { pointer },
            onSettled = { id ->
                settled += id
                session.replacementFor(id)
            },
        )

        assertNull(session.replacementFor(42L))
        queued.runNext()
        network.runNext()

        assertEquals(listOf(42L), settled)
        assertFalse(session.hasLookupMiss(42L))
        assertNull(session.readyReplacementFor(42L))
        assertTrue(session.hasPendingLookup(42L))
        assertTrue(cache.values.isEmpty())

        queued.runNext()
        network.runNext()

        assertEquals(listOf(0L, 1L), fetchGenerations)
        assertEquals(listOf(42L, 42L), settled)
        assertFalse(session.hasPendingLookup(42L))
        assertSame(pointer, session.readyReplacementFor(42L))
    }

    @Test
    fun `a rejected lookup wakes the selector and backs off without recording a source miss`() {
        val queued = QueuedExecutor()
        var rejecting = true
        var submissions = 0
        var now = 1L
        val settled = mutableListOf<Long>()
        val pointer = Pointer()
        lateinit var session: AutoLyricsReplacementSession
        session = session(
            queued = Executor { task ->
                submissions++
                if (rejecting) throw RejectedExecutionException()
                queued.execute(task)
            },
            fetch = { _, source -> AutoLyricsCandidate(source, WORD_TTML) },
            parse = { pointer },
            onSettled = { id ->
                settled += id
                if (settled.size == 1) session.replacementFor(id)
            },
            nowMs = { now },
            networkExecutor = queued,
        )

        assertNull(session.replacementFor(42L))
        assertEquals(listOf(42L), settled)
        assertEquals(1, submissions)
        assertFalse(session.hasPendingLookup(42L))
        assertFalse(session.hasLookupMiss(42L))

        rejecting = false
        now += 30_000L
        session.ensureRequested(42L)
        queued.runAll()
        assertEquals(2, submissions)
        assertSame(pointer, session.readyReplacementFor(42L))
    }

    @Test
    fun `invalidated and rejected hot refreshes keep the displayed lyrics and allow the next refresh`() {
        val queued = QueuedExecutor()
        val cache = MemoryCache()
        val source = CustomLyricsSources.AMLL
        val original = Pointer()
        val refreshed = Pointer()
        val updatedTtml = WORD_TTML.replace("hello", "updated")
        var rejecting = false
        val settled = mutableListOf<Long>()
        val session = session(
            queued = Executor { task ->
                if (rejecting) throw RejectedExecutionException()
                queued.execute(task)
            },
            cache = cache,
            fetch = { _, provider -> AutoLyricsCandidate(provider, WORD_TTML) },
            parse = { if (it == updatedTtml) refreshed else original },
            onSettled = { settled += it },
        )
        session.ensureRequested(42L)
        queued.runAll()
        assertSame(original, session.readyReplacementFor(42L))

        cache.values[42L to source] = AutoLyricsCandidate(source, updatedTtml)
        session.refreshCached(42L, source)
        assertFalse(session.hasPendingLookup(42L))
        cache.currentGeneration++
        queued.runNext()
        rejecting = true
        session.refreshCached(42L, source)

        assertSame(original, session.readyReplacementFor(42L))
        assertEquals(listOf(42L), settled)
        assertFalse(session.hasLookupMiss(42L))

        rejecting = false
        session.refreshCached(42L, source)
        queued.runNext()
        assertSame(refreshed, session.readyReplacementFor(42L))
        assertEquals(listOf(42L, 42L), settled)
    }

    @Test
    fun `non Word candidates fail open and never reach the native parser`() {
        val queued = QueuedExecutor()
        var parses = 0
        val session = session(
            queued = queued,
            fetch = { _, source -> AutoLyricsCandidate(source, LINE_TTML) },
            parse = {
                parses += 1
                Pointer()
            },
        )

        assertNull(session.replacementFor(42L))
        queued.runAll()

        assertNull(session.readyReplacementFor(42L))
        assertEquals(0, parses)
        assertTrue(session.hasLookupMiss(42L))
    }

    private fun session(
        queued: Executor,
        cache: AutoLyricsCache = MemoryCache(),
        fetch: (Long, String) -> AutoLyricsCandidate?,
        parse: (String) -> Any?,
        onSettled: (Long) -> Unit = {},
        onFresh: (Long) -> Unit = {},
        isAllowed: (Long) -> Boolean = { true },
        nowMs: () -> Long = { System.currentTimeMillis() },
        sources: List<String> = listOf(CustomLyricsSources.AMLL),
        networkExecutor: Executor = queued,
        lookupTimeMs: () -> Long = { 0L },
    ): AutoLyricsReplacementSession {
        return AutoLyricsReplacementSession(
            fetchCandidate = { id, order, _, current ->
                order.firstNotNullOfOrNull { if (current()) fetch(id, it) else null }
            },
            cache = cache,
            parseTtml = parse,
            isAlive = { it is Pointer && it.live },
            verifyPtr = { it is Pointer && it.live },
            readAdamId = { (it as Pointer).adamId },
            bindAdamId = { value, id ->
                (value as Pointer).adamId = id
                true
            },
            onLookupSettled = onSettled,
            onFreshCandidate = onFresh,
            isAllowed = isAllowed,
            executor = queued,
            logger = {},
            nowMs = nowMs,
            lookupTimeMs = lookupTimeMs,
            networkExecutor = networkExecutor,
        ).also { session ->
            session.onSongChanged(42L)
            session.configureSources(42L, sources)
        }
    }

    @Test
    fun `legacy cache appears before the search and stays on a miss`() {
        val queued = QueuedExecutor()
        val pointer = Pointer()
        val requested = mutableListOf<String>()
        val candidate = AutoLyricsCandidate(CustomLyricsSources.AUTO_CACHE, WORD_TTML)
        val cache = MemoryCache(mapOf((42L to CustomLyricsSources.AUTO_CACHE) to candidate))
        var fresh = 0
        val session = session(
            queued = queued,
            cache = cache,
            fetch = { _, source ->
                requested += source
                null
            },
            parse = { pointer },
            onFresh = { fresh += 1 },
            sources = listOf(CustomLyricsSources.AMLL, CustomLyricsSources.LUNABEAT),
        )

        assertNull(session.replacementFor(42L))
        queued.runNext()
        assertSame(pointer, session.readyReplacementFor(42L))
        assertTrue(requested.isEmpty())
        queued.runAll()
        assertFalse(session.hasLookupMiss(42L))

        assertEquals(listOf(CustomLyricsSources.AMLL, CustomLyricsSources.LUNABEAT), requested)
        assertEquals(candidate, session.candidateFor(42L))
        assertSame(pointer, session.readyReplacementFor(42L))
        assertEquals(0, fresh)
    }

    @Test
    fun lateCorrectionRetriesOnlyAMissedSong() {
        val queued = QueuedExecutor()
        var calls = 0
        val session = session(queued, fetch = { _, source ->
            calls++
            if (calls > 1) AutoLyricsCandidate(source, WORD_TTML) else null
        }, parse = { Pointer() })
        session.ensureRequested(42)
        session.retryMiss(42)
        queued.runAll()
        assertEquals(1, calls)
        assertTrue(session.hasLookupMiss(42))
        session.retryMiss(42)
        session.retryMiss(42)
        queued.runAll()
        assertEquals(2, calls)
        assertTrue(session.readyReplacementFor(42) != null)
        session.retryMiss(42)
        queued.runAll()
        assertEquals(2, calls)
    }

    @Test
    fun pinnedVersionCacheStillFollowsPrimarySearch() {
        val queued = QueuedExecutor()
        val qq = CustomLyricsSources.QQ_MUSIC
        val cached = AutoLyricsCandidate(qq, WORD_TTML, platformId = "001234567890ab")
        val primary = AutoLyricsCandidate(CustomLyricsSources.AMLL, WORD_TTML,
            textMatch = dev.amenhancer.module.model.LyricsTextMatch("A", "B"))
        val session = session(queued, MemoryCache(mapOf((42L to qq) to cached)),
            fetch = { _, source -> primary.takeIf { it.source == source } },
            parse = { Pointer() }, sources = listOf(primary.source, qq))
        session.ensureRequested(42)
        queued.runNext()
        assertEquals(cached, session.candidateFor(42))
        assertTrue(session.hasPendingLookup(42))
        queued.runAll()
        assertEquals(primary, session.candidateFor(42))
    }

    @Test
    fun textCacheCannotShortCircuitAnExactLookup() {
        val queued = QueuedExecutor()
        val exact = AutoLyricsCandidate(CustomLyricsSources.AMLL, WORD_TTML)
        val fallback = AutoLyricsCandidate(CustomLyricsSources.LUNABEAT, WORD_TTML,
            textMatch = dev.amenhancer.module.model.LyricsTextMatch("Song", "Artist"))
        val session = session(
            queued = queued,
            cache = MemoryCache(mapOf((42L to fallback.source) to fallback)),
            fetch = { _, source -> exact.takeIf { it.source == source } },
            parse = { Pointer() },
            sources = listOf(exact.source, fallback.source),
        )
        session.ensureRequested(42)
        queued.runNext()
        assertEquals(fallback, session.candidateFor(42))
        queued.runAll()
        assertEquals(exact, session.candidateFor(42))
    }

    @Test
    fun `later provider cache appears first and only higher ranked sources are queried`() {
        val queued = QueuedExecutor()
        val pointer = Pointer()
        val candidate = AutoLyricsCandidate(CustomLyricsSources.LUNABEAT, WORD_TTML, "Cached song")
        val cache = MemoryCache(
            mapOf((42L to CustomLyricsSources.LUNABEAT) to candidate),
        )
        val requested = mutableListOf<String>()
        var published = 0
        var fresh = 0
        val session = AutoLyricsReplacementSession(
            fetchCandidate = { _, source, _, _ ->
                requested += source
                null
            }, cache = cache,
            parseTtml = { pointer }, isAlive = { true }, verifyPtr = { true },
            readAdamId = { (it as Pointer).adamId },
            bindAdamId = { pointer, id ->
                (pointer as Pointer).adamId = id
                true
            },
            onLookupSettled = { published += 1 },
            onFreshCandidate = { fresh += 1 },
            executor = queued, logger = {},
        )
        session.onSongChanged(42)
        session.configureSources(
            42,
            listOf(CustomLyricsSources.AMLL, CustomLyricsSources.LUNABEAT),
        )
        session.ensureRequested(42)
        queued.runNext()
        assertTrue(requested.isEmpty())
        assertSame(pointer, session.readyReplacementFor(42))
        assertEquals(1, published)
        queued.runAll()
        assertEquals(listOf(CustomLyricsSources.AMLL), requested)
        assertFalse(session.hasLookupMiss(42))
        assertEquals(candidate, session.candidateFor(42))
        assertSame(pointer, session.readyReplacementFor(42))
        assertEquals(2, published)
        assertEquals(0, fresh)
    }

    private class Pointer(
        var adamId: Long = 0L,
        var live: Boolean = true,
    )

    private class MemoryCache(
        initial: Map<Pair<Long, String>, AutoLyricsCandidate> = emptyMap(),
    ) : AutoLyricsCache {
        val values = initial.toMutableMap()
        var currentGeneration = 0L
        override fun readCandidate(appleMusicId: Long, source: String): AutoLyricsCandidate? =
            values[appleMusicId to source]
        override fun generation(): Long = currentGeneration
        override fun writeCandidateIfCurrent(
            appleMusicId: Long,
            candidate: AutoLyricsCandidate,
            generation: Long,
        ): Boolean {
            if (generation != currentGeneration) return false
            values[appleMusicId to candidate.source] = candidate
            return true
        }
    }

    private class QueuedExecutor : Executor {
        private val tasks = ArrayDeque<() -> Unit>()
        override fun execute(command: Runnable) {
            tasks.addLast { command.run() }
        }
        fun runNext() = tasks.removeFirst().invoke()
        fun runAll() {
            while (tasks.isNotEmpty()) runNext()
        }
    }

    private companion object {
        const val WORD_TTML =
            "<tt xmlns:itunes=\"urn\" itunes:timing=\"Word\"><body>" +
                "<p><span begin=\"0s\" end=\"1s\">hello</span></p>" +
                "</body></tt>"
        const val LINE_TTML =
            "<tt xmlns:itunes=\"urn\" itunes:timing=\"Line\"><body>" +
                "<p>hello</p></body></tt>"
    }
}
