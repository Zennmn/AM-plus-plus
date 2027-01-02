package dev.amenhancer.module.lyrics.source

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.hook.TtmlTimingMode
import dev.amenhancer.module.hook.TtmlTimingPolicy
import dev.amenhancer.module.lyrics.AmllTtmlFormatConverter
import dev.amenhancer.module.lyrics.PlatformSong
import dev.amenhancer.module.lyrics.PlatformSongLyricsInfo
import dev.amenhancer.module.lyrics.TtmlInputPolicy
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsTextMatch
import java.net.URLEncoder
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/** Search-only sources. An Apple Music ID is never sent as a song ID to either service. */
class PlatformLyricsClient(
    private val http: LyricHttpTransport,
    private val enabled: () -> Boolean,
    private val textKey: (String) -> String = { it },
    private val binding: (Long, String) -> String? = { _, _ -> null },
) {
    private data class SearchEntry(
        val song: PlatformSong,
        val titles: List<String>,
        val versionHints: List<String>,
        val artistGroups: List<List<String>>,
        val popularity: Int = 0,
        val originCoverType: Int = 0,
        val searchOrder: Int = 0,
    )

    private enum class MatchTier(val isFullArtist: Boolean) {
        EXACT_TITLE_FULL_ARTIST(true),
        BILINGUAL_TITLE_FULL_ARTIST(true),
        SOFT_REMASTER_FULL_ARTIST(true),
        SHARED_ARTIST(false),
        ALBUM_ENDORSED_CROSS_SCRIPT(false),
    }

    private data class ScoredMatch(
        val entry: SearchEntry,
        val tier: MatchTier,
        val albumMatched: Boolean,
        val matchedQuery: LyricsTextMatch,
        val deltaMs: Long,
    )

    private data class QueryExpectation(
        val sourceQuery: LyricsTextMatch,
        val title: ParsedTitle,
        val artistWhole: Credit?,
        val requiredArtists: List<Credit>,
        val optionalProducers: List<Credit>,
        val artistScripts: Set<String>,
        val distinctiveTitle: Boolean,
    )

    private class PlatformSongMatcher(
        details: CurrentSongDetails,
        queries: List<LyricsTextMatch>,
        private val textKey: (String) -> String,
    ) {
        private val durationMs: Long? = details.durationMs?.takeIf { it > 0L }
        private val expectations: List<QueryExpectation> = queries.map { query ->
            val titleKeyed = textKey(query.title)
            val artistKeyed = textKey(query.artist)
            val parsedTitle = parseLyricTitle(titleKeyed)
            val parsedArtist = parseArtistText(artistKeyed)
            val required = (parsedArtist.parts + parsedTitle.guests).distinctBy { it.standard }
            QueryExpectation(
                sourceQuery = query,
                title = parsedTitle,
                artistWhole = parsedArtist.whole.takeIf { parsedTitle.guests.isEmpty() },
                requiredArtists = required,
                optionalProducers = parsedTitle.optionalProducers,
                artistScripts = scriptSetOf(artistKeyed),
                distinctiveTitle = isDistinctiveTitle(titleKeyed),
            )
        }
        private val queryAlbums: List<TitleKey> = details.albums()
            .map { albumKey(textKey(it)) }
            .filter { !it.isEmpty() }

        fun score(entry: SearchEntry): ScoredMatch? {
            val candDuration = entry.song.durationMs.takeIf { it > 0L }
            val deltaMs = when {
                durationMs == null -> 0L
                candDuration == null -> return null
                else -> abs(durationMs - candDuration)
            }
            if (durationMs != null && deltaMs > MAX_EXTENDED_DURATION_DELTA_MS) return null

            val parsedTitles = entry.titles.map { parseLyricTitle(textKey(it)) }
            if (parsedTitles.isEmpty()) return null
            val hintStrongModifiers = entry.versionHints
                .flatMap { extractStrongModifiers(textKey(it), includeCoverAnnotations = true) }
                .toSet()
            val entryStrongModifiers = parsedTitles.flatMap { it.strongModifiers }.toSet() + hintStrongModifiers
            val entryHasRemaster = parsedTitles.any { it.hasRemaster } ||
                entry.versionHints.any { hasRemasterMarker(textKey(it)) }

            val baseArtistSlots = entry.artistGroups.map { aliases ->
                aliases.map { parseArtistText(textKey(it)) }.filter { !it.isEmpty() }
            }.filter { it.isNotEmpty() }
            if (baseArtistSlots.isEmpty()) return null

            val candAlbumKey = albumKey(textKey(entry.song.album))
            val albumMatched = !candAlbumKey.isEmpty() && queryAlbums.any { it.matches(candAlbumKey) }
            val selfTitled = albumMatched && (
                parsedTitles.any { pt ->
                    pt.key.matches(candAlbumKey) || pt.baseKey.matches(candAlbumKey) ||
                        pt.bilingualKeys.any { it.matches(candAlbumKey) }
                } || expectations.any { exp ->
                    exp.title.key.matches(candAlbumKey) || exp.title.baseKey.matches(candAlbumKey) ||
                        exp.title.bilingualKeys.any { it.matches(candAlbumKey) }
                }
                )
            val nonSelfTitledAlbum = albumMatched && !selfTitled
            val candArtistScripts = entry.artistGroups.flatten().flatMap { scriptSetOf(textKey(it)) }.toSet()

            var bestTier: MatchTier? = null
            var bestQuery: LyricsTextMatch? = null

            fun consider(tier: MatchTier, query: LyricsTextMatch) {
                if (bestTier == null || tier < bestTier!!) {
                    bestTier = tier
                    bestQuery = query
                }
            }

            // Treat corrected and original names from the same song as an interchangeable alias pool.
            for (titleExp in expectations) {
                if (titleExp.title.key.isEmpty()) continue
                if (titleExp.title.strongModifiers != entryStrongModifiers) continue

                val matchedExact = parsedTitles.filter { pt ->
                    pt.key.matches(titleExp.title.key) &&
                        pt.hasRemaster == titleExp.title.hasRemaster &&
                        entryHasRemaster == titleExp.title.hasRemaster
                }
                val matchedBilingual = if (durationMs != null && matchedExact.isEmpty()) {
                    parsedTitles.filter { pt ->
                        pt.hasRemaster == titleExp.title.hasRemaster &&
                            entryHasRemaster == titleExp.title.hasRemaster &&
                            (pt.bilingualKeys.any { it.matches(titleExp.title.key) } ||
                                titleExp.title.bilingualKeys.any { it.matches(pt.key) } ||
                                pt.bilingualKeys.any { cb -> titleExp.title.bilingualKeys.any { qb -> cb.matches(qb) } })
                    }
                } else {
                    emptyList()
                }
                val matchedSoftRemaster = if (durationMs != null && deltaMs <= SOFT_REMASTER_DURATION_DELTA_MS &&
                    (titleExp.title.hasRemaster || entryHasRemaster)
                ) {
                    parsedTitles.filter { pt -> pt.baseKey.matches(titleExp.title.baseKey) }
                } else {
                    emptyList()
                }
                if (matchedExact.isEmpty() && matchedBilingual.isEmpty() && matchedSoftRemaster.isEmpty()) continue

                fun slotsFor(pt: ParsedTitle): Pair<List<List<ParsedArtistText>>, List<List<ParsedArtistText>>> {
                    val existing = baseArtistSlots.flatten().flatMap { it.parts }
                    val extraGuests = pt.guests
                        .filter { g -> existing.none { creditMatches(it, g) } }
                        .map { listOf(ParsedArtistText(it, listOf(it))) }
                    val optSlots = pt.optionalProducers
                        .filter { p -> existing.none { creditMatches(it, p) } }
                        .map { listOf(ParsedArtistText(it, listOf(it))) }
                    return (baseArtistSlots + extraGuests) to optSlots
                }

                for (artistExp in expectations) {
                    if (artistExp.requiredArtists.isEmpty()) continue
                    if (matchedExact.any { pt ->
                            val (slots, opt) = slotsFor(pt)
                            artistSlotsMatchExact(slots, opt, artistExp.artistWhole, artistExp.requiredArtists, artistExp.optionalProducers)
                        }
                    ) {
                        consider(MatchTier.EXACT_TITLE_FULL_ARTIST, titleExp.sourceQuery)
                    }
                    if (matchedBilingual.any { pt ->
                            val (slots, opt) = slotsFor(pt)
                            artistSlotsMatchExact(slots, opt, artistExp.artistWhole, artistExp.requiredArtists, artistExp.optionalProducers)
                        }
                    ) {
                        consider(MatchTier.BILINGUAL_TITLE_FULL_ARTIST, titleExp.sourceQuery)
                    }
                    if (matchedSoftRemaster.any { pt ->
                            val (slots, opt) = slotsFor(pt)
                            artistSlotsMatchExact(slots, opt, artistExp.artistWhole, artistExp.requiredArtists, artistExp.optionalProducers)
                        }
                    ) {
                        consider(MatchTier.SOFT_REMASTER_FULL_ARTIST, titleExp.sourceQuery)
                    }
                    if (durationMs != null && (matchedExact + matchedBilingual).any { pt ->
                            val (slots, _) = slotsFor(pt)
                            artistSlotsOverlap(slots, artistExp.artistWhole, artistExp.requiredArtists)
                        }
                    ) {
                        consider(MatchTier.SHARED_ARTIST, titleExp.sourceQuery)
                    }
                }

                // Non-self-titled album can endorse a cross-script artist mismatch when the exact title is distinctive.
                if (matchedExact.isNotEmpty() &&
                    nonSelfTitledAlbum &&
                    durationMs != null &&
                    deltaMs <= ALBUM_ENDORSEMENT_DURATION_DELTA_MS &&
                    titleExp.distinctiveTitle &&
                    candArtistScripts.isNotEmpty() &&
                    expectations.any { exp -> exp.artistScripts.isNotEmpty() && exp.artistScripts != candArtistScripts }
                ) {
                    consider(MatchTier.ALBUM_ENDORSED_CROSS_SCRIPT, titleExp.sourceQuery)
                }
            }

            val tier = bestTier ?: return null
            // Enforce two-tier duration gate: <= 2.5s standard; 2.5s..4.5s high-confidence only.
            if (durationMs != null && deltaMs > STANDARD_DURATION_DELTA_MS) {
                val highConfidence = tier == MatchTier.EXACT_TITLE_FULL_ARTIST || nonSelfTitledAlbum
                if (!highConfidence) return null
            }
            return ScoredMatch(entry, tier, albumMatched, bestQuery!!, deltaMs)
        }
    }

    fun search(source: String, keywords: String, current: () -> Boolean = { true }): List<PlatformSong>? =
        searchEntries(source, keywords, current)?.map(SearchEntry::song)

    private fun searchEntries(source: String, keywords: String, current: () -> Boolean = { true }): List<SearchEntry>? {
        val query = keywords.trim().take(256)
        if (query.isBlank() || !enabled() || !current()) return emptyList()
        return runCatching {
            when (source) {
                CustomLyricsSources.NETEASE -> searchNetease(query)
                CustomLyricsSources.QQ_MUSIC -> searchQQ(query)
                else -> null
            }?.distinctBy { it.song.id }
        }.getOrNull()
    }

    internal fun resolve(
        id: Long,
        source: String,
        details: CurrentSongDetails?,
        cached: AutoLyricsCandidate?,
        requireWord: Boolean,
        current: () -> Boolean,
    ): AutoLyricsCandidate? {
        if (!enabled() || !current()) return null
        val bound = binding(id, source)
        val saved = cached?.takeIf { it.source == source && it.platformId != null &&
            (!requireWord || TtmlTimingPolicy.isWord(it.ttml)) }
        if (bound != null) {
            if (cached?.source == source && cached.platformId == bound) return saved
            return fetch(source, bound, details?.durationMs, requireWord, current)
        }
        val queries = details?.lyricsQueries().orEmpty()
        if (queries.isEmpty()) return saved?.takeIf { it.textMatch != null }
        if (saved != null && saved.textMatch in queries && TtmlTimingPolicy.fitsDuration(saved.ttml, details?.durationMs)) {
            return saved
        }
        val matcher = PlatformSongMatcher(details!!, queries, textKey)
        val searchPlan = buildSearchPlan(queries, details.durationMs)
        val attemptedIds = HashSet<String>()
        for (keywords in searchPlan) {
            if (!current() || !enabled()) return null
            val entries = searchEntries(source, keywords, current) ?: continue
            if (entries.isEmpty()) continue
            val scored = entries.mapNotNull(matcher::score)
            if (scored.isEmpty()) continue
            val pool = selectSameMasterPool(scored, details.durationMs)
                .filter { it.entry.song.id !in attemptedIds }
            if (pool.isEmpty()) continue
            val candidate = when (source) {
                CustomLyricsSources.QQ_MUSIC -> fetchQqSameMaster(pool, details.durationMs, requireWord, attemptedIds, current)
                CustomLyricsSources.NETEASE -> fetchNeteaseSameMaster(pool, details.durationMs, requireWord, attemptedIds, current)
                else -> null
            }
            if (candidate != null) return candidate
            // Exact title + full artist already located this song's master on this platform;
            // skip further fallback searches instead of delaying transition to the next source.
            if (pool.first().tier == MatchTier.EXACT_TITLE_FULL_ARTIST) break
        }
        return null
    }

    private fun buildSearchPlan(queries: List<LyricsTextMatch>, durationMs: Long?): List<String> {
        val plan = mutableListOf<String>()
        val seen = HashSet<String>()
        fun addKeyword(raw: String) {
            val cleaned = raw.trim().replace(Regex("""\s+"""), " ")
            if (cleaned.isEmpty() || plan.size >= MAX_SEARCH_ATTEMPTS) return
            if (seen.add(cleaned.lowercase())) plan += cleaned
        }

        val first = queries.first()
        val cleanTitle0 = cleanSearchTitle(first.title)
        val primaryArtist0 = primarySearchArtist(first.artist)
        addKeyword("$cleanTitle0 $primaryArtist0")

        // Fallback 1: prefer bilingual core + simplified artist in one step; otherwise simplified full query.
        val simpTitle0 = textKey(cleanTitle0).trim()
        val simpArtist0 = textKey(primaryArtist0).trim()
        val bilingualCore0 = splitBilingualTitleParts(cleanTitle0).firstOrNull()
        if (bilingualCore0 != null) {
            val simpCore = textKey(bilingualCore0).trim().ifEmpty { bilingualCore0 }
            addKeyword("$simpCore $simpArtist0")
        } else {
            addKeyword("$simpTitle0 $simpArtist0")
        }

        // Fallback 2: alternate lyricsQueries() entry (prefer simplified when textKey transforms it).
        val altOriginals = mutableListOf<String>()
        for (alt in queries.drop(1)) {
            val altTitle = cleanSearchTitle(alt.title)
            val altArtist = primarySearchArtist(alt.artist)
            val simpAltTitle = textKey(altTitle).trim().ifEmpty { altTitle }
            val simpAltArtist = textKey(altArtist).trim().ifEmpty { altArtist }
            addKeyword("$simpAltTitle $simpAltArtist")
            if (simpAltTitle != altTitle || simpAltArtist != altArtist) {
                altOriginals += "$altTitle $altArtist"
            }
        }

        // Fallback 3: pure cleaned title only when duration is known and the title is distinctive.
        if (durationMs != null && durationMs > 0L) {
            val core = bilingualCore0 ?: cleanTitle0
            if (isDistinctiveTitle(textKey(core))) {
                val simpCore = textKey(core).trim().ifEmpty { core }
                addKeyword(simpCore)
            }
        }
        altOriginals.forEach(::addKeyword)
        return plan
    }

    private fun selectSameMasterPool(matches: List<ScoredMatch>, targetDurationMs: Long?): List<ScoredMatch> {
        val targetDur = targetDurationMs?.takeIf { it > 0L }
        val poolOrder = compareBy<ScoredMatch>(
            { it.tier },
            { if (it.albumMatched) 0 else 1 },
            { if (targetDur != null && it.deltaMs > QUANTIZATION_TIE_MS) 1 else 0 },
            { if (it.entry.originCoverType == 1) 0 else 1 },
            { -it.entry.popularity },
            { it.entry.searchOrder },
            { it.deltaMs },
        )
        if (targetDur == null) {
            // Entries with missing duration never poison valid-duration candidates.
            val withDuration = matches.filter { it.entry.song.durationMs > 0L }
            val active = withDuration.ifEmpty { matches }
            val bestTier = active.minOf { it.tier }
            var narrowed = active.filter { it.tier == bestTier }
            if (narrowed.any { it.albumMatched }) narrowed = narrowed.filter { it.albumMatched }
            if (narrowed.size == 1) return narrowed
            if (withDuration.isEmpty()) return emptyList()
            val span = narrowed.maxOf { it.entry.song.durationMs } - narrowed.minOf { it.entry.song.durationMs }
            return if (span > SAME_MASTER_TOLERANCE_MS) emptyList() else narrowed.sortedWith(poolOrder)
        }

        val anchor = matches.minWith(
            compareBy<ScoredMatch>(
                { it.tier },
                { if (it.albumMatched) 0 else 1 },
                { it.deltaMs },
                { it.entry.searchOrder },
            ),
        )
        val anchorDur = anchor.entry.song.durationMs
        // Reject when an equally strong competing master outside the 1.5s cluster is nearly as close to target.
        val ambiguous = matches.any { other ->
            abs(other.entry.song.durationMs - anchorDur) > SAME_MASTER_TOLERANCE_MS &&
                other.tier == anchor.tier &&
                (!anchor.albumMatched || other.albumMatched) &&
                other.deltaMs <= anchor.deltaMs + AMBIGUITY_DELTA_MARGIN_MS
        }
        if (ambiguous) return emptyList()
        return matches
            .filter { cand ->
                abs(cand.entry.song.durationMs - anchorDur) <= SAME_MASTER_TOLERANCE_MS &&
                    (cand.tier == anchor.tier || (anchor.tier.isFullArtist && cand.tier.isFullArtist))
            }
            .sortedWith(poolOrder)
    }

    private fun fetchNeteaseSameMaster(
        pool: List<ScoredMatch>,
        targetDurationMs: Long?,
        requireWord: Boolean,
        attemptedIds: MutableSet<String>,
        current: () -> Boolean,
    ): AutoLyricsCandidate? {
        val ordered = pool.take(MAX_NETEASE_SAME_MASTER_CANDIDATES)
        var fallback: AutoLyricsCandidate? = null
        var fallbackTier: MatchTier? = null
        for ((index, scored) in ordered.withIndex()) {
            if (fallback != null && (scored.tier > fallbackTier!! || index >= MAX_NETEASE_TRANSLATION_PROBES)) {
                return fallback
            }
            if (!current() || !enabled()) return null
            val song = scored.entry.song
            attemptedIds += song.id
            val candidate = fetch(
                CustomLyricsSources.NETEASE,
                song.id,
                song.durationMs.takeIf { it > 0L } ?: targetDurationMs,
                requireWord,
                current,
            ) ?: continue
            if (!TtmlTimingPolicy.fitsDuration(candidate.ttml, targetDurationMs)) continue
            val metadata = TtmlTimingPolicy.metadataOf(candidate.ttml)
            if (ordered.size == 1 || !metadata.isForeign || metadata.hasTranslation) {
                return candidate.copy(textMatch = scored.matchedQuery)
            }
            if (fallback == null) {
                fallback = candidate.copy(textMatch = scored.matchedQuery)
                fallbackTier = scored.tier
            }
        }
        return fallback
    }

    private fun fetchQqSameMaster(
        pool: List<ScoredMatch>,
        targetDurationMs: Long?,
        requireWord: Boolean,
        attemptedIds: MutableSet<String>,
        current: () -> Boolean,
    ): AutoLyricsCandidate? {
        fun active() = enabled() && current()
        val batch = pool.filter { validId(CustomLyricsSources.QQ_MUSIC, it.entry.song.id) }
            .take(MAX_QQ_SAME_MASTER_CANDIDATES)
        if (batch.isEmpty() || !active()) return null
        batch.forEach { attemptedIds += it.entry.song.id }

        val request = JSONObject()
        batch.forEachIndexed { index, scored ->
            val key = if (batch.size == 1) "req" else "req$index"
            val param = JSONObject()
                .put("songMID", scored.entry.song.id)
                .put("qrc", 1)
                .put("crypt", 1)
                .put("trans", 1)
                .put("roma", 1)
            request.put(key, method("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param))
        }
        val response = runCatching { musicu(request) }.getOrNull()
        if (!active()) return null

        val startTimestamps = arrayOfNulls<Long>(batch.size)
        var wordFallback: AutoLyricsCandidate? = null
        var wordFallbackTier: MatchTier? = null
        var lineFallback: AutoLyricsCandidate? = null

        for ((index, scored) in batch.withIndex()) {
            if (wordFallback != null && scored.tier > wordFallbackTier!!) return wordFallback
            val key = if (batch.size == 1) "req" else "req$index"
            val result = response?.data(key)
            val start = result?.optLong("startTs")
            startTimestamps[index] = start
            val song = scored.entry.song
            val timed = qqPlainLyric(result, "lyric")?.let { main ->
                TimedLyricsTtml.convert(
                    main,
                    qqPlainLyric(result, "trans"),
                    qqPlainLyric(result, "roma"),
                    true,
                    start,
                    song.durationMs.takeIf { it > 0L } ?: targetDurationMs,
                )
            } ?: continue
            if (!TtmlInputPolicy.isAcceptable(timed) || !TtmlTimingPolicy.fitsDuration(timed, targetDurationMs)) {
                continue
            }
            val candidate = AutoLyricsCandidate(
                CustomLyricsSources.QQ_MUSIC,
                timed,
                textMatch = scored.matchedQuery,
                platformId = song.id,
            )
            val metadata = TtmlTimingPolicy.metadataOf(timed)
            if (metadata.timingMode == TtmlTimingMode.WORD) {
                if (!metadata.isForeign || metadata.hasTranslation) return candidate
                if (wordFallback == null) {
                    wordFallback = candidate
                    wordFallbackTier = scored.tier
                }
            } else if (!requireWord && lineFallback == null) {
                lineFallback = candidate
            }
        }
        if (wordFallback != null) return wordFallback

        // Only try AMLL /qq-lyrics fallback for the top recording when native QRC lacks word lyrics.
        var amllFallback: AutoLyricsCandidate? = null
        var amllFallbackTier: MatchTier? = null
        val amllBatch = batch.take(MAX_QQ_AMLL_FALLBACK_CANDIDATES)
        for ((index, scored) in amllBatch.withIndex()) {
            if (amllFallback != null && scored.tier > amllFallbackTier!!) return amllFallback
            if (!active()) return null
            val mid = scored.entry.song.id
            val raw = http.get("${AmllTtmlClient.AMLL_TTML_DB_BASE}/qq-lyrics/$mid.ttml")
                ?.takeIf(TtmlInputPolicy::isAcceptable) ?: continue
            if (!active()) return null
            val converted = runCatching { AmllTtmlFormatConverter.toAppleFormat(raw, startTimestamps[index]).ttml }
                .getOrNull() ?: continue
            val metadata = TtmlTimingPolicy.metadataOf(converted)
            if (!TtmlInputPolicy.isAcceptable(converted) ||
                metadata.timingMode != TtmlTimingMode.WORD ||
                !TtmlTimingPolicy.fitsDuration(converted, targetDurationMs)
            ) continue
            val candidate = AutoLyricsCandidate(
                CustomLyricsSources.QQ_MUSIC,
                converted,
                textMatch = scored.matchedQuery,
                platformId = mid,
            )
            if (amllBatch.size == 1 || !metadata.isForeign || metadata.hasTranslation) return candidate
            if (amllFallback == null) {
                amllFallback = candidate
                amllFallbackTier = scored.tier
            }
        }
        if (amllFallback != null) return amllFallback
        if (requireWord || !active()) return null
        if (lineFallback != null) return lineFallback

        val top = batch.first()
        val line = fetchQqLegacyLine(top.entry.song.id, startTimestamps[0], top.entry.song.durationMs.takeIf { it > 0L } ?: targetDurationMs)
            ?.takeIf { TtmlInputPolicy.isAcceptable(it) && TtmlTimingPolicy.fitsDuration(it, targetDurationMs) }
            ?: return null
        if (!active()) return null
        return AutoLyricsCandidate(
            CustomLyricsSources.QQ_MUSIC,
            line,
            textMatch = top.matchedQuery,
            platformId = top.entry.song.id,
        )
    }

    fun fetch(
        source: String,
        platformId: String,
        durationMs: Long? = null,
        requireWord: Boolean = false,
        current: () -> Boolean = { true },
    ): AutoLyricsCandidate? {
        fun active() = enabled() && current()
        if (!active() || !validId(source, platformId)) return null
        val ttml = runCatching {
            when (source) {
                CustomLyricsSources.NETEASE -> neteaseLyrics(platformId, durationMs)
                CustomLyricsSources.QQ_MUSIC -> qqLyrics(platformId, durationMs, requireWord, ::active)
                else -> null
            }
        }.getOrNull() ?: return null
        if (!active() || !TtmlInputPolicy.isAcceptable(ttml) || requireWord && !TtmlTimingPolicy.isWord(ttml)) return null
        return AutoLyricsCandidate(source, ttml, platformId = platformId)
    }

    fun probeTimings(
        source: String,
        songs: List<PlatformSong>,
        current: () -> Boolean = { true },
        onResolved: (String, PlatformSongLyricsInfo) -> Unit,
    ) {
        if (!enabled() || !current() || songs.isEmpty()) return
        val valid = songs.distinctBy { it.id }.filter { validId(source, it.id) }
        if (valid.isEmpty()) return
        when (source) {
            CustomLyricsSources.QQ_MUSIC -> probeQqTimings(valid, current, onResolved)
            CustomLyricsSources.NETEASE -> {
                for (song in valid) {
                    if (!enabled() || !current()) return
                    val info = runCatching {
                        neteaseLyricsInfo(song.id, song.durationMs.takeIf { it > 0L })
                    }.getOrNull() ?: continue
                    if (!enabled() || !current()) return
                    onResolved(song.id, info)
                }
            }
        }
    }

    private fun searchNetease(query: String): List<SearchEntry>? {
        val raw = http.get("https://music.163.com/api/cloudsearch/pc?s=${encode(query)}&type=1&offset=0&limit=$NETEASE_SEARCH_PAGE_SIZE")
            ?: return null
        val root = JSONObject(raw).takeIf { it.optInt("code") == 200 } ?: return null
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        return (0 until songs.length()).mapNotNull { index ->
            val item = songs.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id").takeIf { it > 0 } ?: return@mapNotNull null
            val title = item.string("name") ?: return@mapNotNull null
            val titles = mutableListOf(title)
            val versionHints = mutableListOf<String>()
            val qualifiers = mutableListOf<String>()
            item.stringArray("tns").forEach { tns ->
                if (hasSubstantiveVersionHint(tns)) versionHints += tns
                titles += tns
            }
            item.stringArray("alia").forEach { alia ->
                when {
                    hasSubstantiveVersionHint(alia) -> {
                        versionHints += alia
                        if (!title.contains(alia, ignoreCase = true)) {
                            titles += "$title ($alia)"
                        }
                    }
                    hasLanguageOrCleanQualifier(alia) -> qualifiers += alia
                    isStandaloneAliasText(alia) -> titles += alia
                }
            }
            val qualifiedTitles = if (qualifiers.isEmpty()) {
                titles
            } else {
                titles.map { base ->
                    qualifiers.fold(base) { acc, qual ->
                        if (acc.contains(qual, ignoreCase = true)) acc else "$acc ($qual)"
                    }
                }
            }
            val groups = artistGroups(item.optJSONArray("ar"), ::neteaseArtistAliases)
            SearchEntry(
                song = PlatformSong(
                    id.toString(),
                    title,
                    groups.joinToString(" / ") { it.first() },
                    item.optJSONObject("al")?.string("name").orEmpty(),
                    item.optLong("dt"),
                ),
                titles = qualifiedTitles.distinct(),
                versionHints = versionHints.distinct(),
                artistGroups = groups,
                popularity = item.optInt("pop", 0),
                originCoverType = item.optInt("originCoverType", 0),
                searchOrder = index,
            )
        }
    }

    private fun neteaseLyrics(id: String, durationMs: Long?): String? {
        val raw = http.get("https://music.163.com/api/song/lyric/v1?id=$id&cp=false&lv=0&tv=0&rv=0&kv=0&yv=0&ytv=0&yrv=0")
            ?: return null
        val data = JSONObject(raw).takeIf { it.optInt("code") == 200 && !it.optBoolean("uncollected") } ?: return null
        fun track(key: String) = data.optJSONObject(key)?.string("lyric")
        val words = track("yrc")
        if (words != null) {
            TimedLyricsTtml.convert(words, track("ytlrc") ?: track("tlyric"), track("yromalrc") ?: track("romalrc"),
                qq = false, durationMs = durationMs)?.let { return it }
        }
        return TimedLyricsTtml.convert(track("lrc") ?: return null, track("tlyric"), track("romalrc"),
            qq = false, durationMs = durationMs)
    }

    private fun searchQQ(query: String): List<SearchEntry>? {
        val param = JSONObject()
            .put("grp", 1)
            .put("num_per_page", QQ_SEARCH_PAGE_SIZE)
            .put("page_num", 1)
            .put("query", query)
            .put("search_type", 0)
        val comm = JSONObject()
            .put("format", "json")
            .put("ct", 23)
            .put("cv", 0)
            .put("uin", "0")
            .put("platform", "h5")
        val response = musicu(
            JSONObject().put("req", method("music.search.SearchCgiService", "DoSearchForQQMusicDesktop", param)),
            comm = comm,
        ) ?: return null
        val data = response.data("req") ?: return null
        val songs = data.optJSONObject("body")?.optJSONObject("song")?.optJSONArray("list") ?: return emptyList()
        var order = 0
        return buildList {
            for (index in 0 until songs.length()) {
                val item = songs.optJSONObject(index) ?: continue
                parseQqSong(item, order)?.let { add(it); order++ }
                val grp = item.optJSONArray("grp") ?: continue
                for (g in 0 until grp.length()) {
                    val child = grp.optJSONObject(g) ?: continue
                    parseQqSong(child, order)?.let { add(it); order++ }
                }
            }
        }
    }

    private fun parseQqSong(item: JSONObject, searchOrder: Int): SearchEntry? {
        val mid = item.string("mid")?.takeIf(QQ_MID::matches) ?: return null
        val name = item.string("name")
        val title = item.string("title") ?: name ?: return null
        val subtitle = item.string("subtitle")
        val titles = mutableListOf(title)
        val versionHints = mutableListOf<String>()
        val titleParsed = parseLyricTitle(title)
        val subtitleHasVersion = subtitle != null && hasSubstantiveVersionHint(subtitle)
        val subtitleHasQualifier = subtitle != null && !subtitleHasVersion && hasLanguageOrCleanQualifier(subtitle)
        if (subtitle != null) {
            when {
                subtitleHasVersion -> {
                    versionHints += subtitle
                    if (!title.contains(subtitle, ignoreCase = true)) {
                        titles += "$title ($subtitle)"
                    }
                }
                subtitleHasQualifier -> {
                    if (!title.contains(subtitle, ignoreCase = true)) {
                        titles[0] = "$title ($subtitle)"
                    }
                }
                isStandaloneAliasText(subtitle) -> titles += subtitle
            }
        }
        // Append base `name` based on content rather than `version == 0` so non-zero translated or
        // soundtrack entries still match while remixes, remasters, guests, and variant tags stay isolated.
        if (name != null && name != title && !subtitleHasVersion && !subtitleHasQualifier) {
            val extra = title.removePrefix(name).trim()
            val extraInner = extra.removeSurrounding("(", ")").removeSurrounding("（", "）")
                .removeSurrounding("[", "]").removeSurrounding("【", "】").trim()
            val nameParsed = parseLyricTitle(name)
            val extraHasVersion = hasSubstantiveVersionHint(extra) ||
                '|' in extraInner ||
                hasLanguageOrCleanQualifier(extraInner)
            val extraHasGuest = titleParsed.guests.size > nameParsed.guests.size ||
                titleParsed.optionalProducers.size > nameParsed.optionalProducers.size
            if (titleParsed.strongModifiers == nameParsed.strongModifiers &&
                titleParsed.hasRemaster == nameParsed.hasRemaster &&
                !extraHasVersion &&
                !extraHasGuest
            ) {
                titles += name
            }
        }
        val groups = artistGroups(item.optJSONArray("singer"), ::qqArtistAliases)
        return SearchEntry(
            song = PlatformSong(
                mid,
                title,
                groups.joinToString(" / ") { it.first() },
                item.optJSONObject("album")?.string("name").orEmpty(),
                item.optLong("interval") * 1_000L,
            ),
            titles = titles.distinct(),
            versionHints = versionHints.distinct(),
            artistGroups = groups,
            searchOrder = searchOrder,
        )
    }

    private fun neteaseLyricsInfo(id: String, durationMs: Long?): PlatformSongLyricsInfo? {
        val raw = http.get("https://music.163.com/api/song/lyric/v1?id=$id&cp=false&lv=0&tv=0&yv=0&ytv=0") ?: return null
        val data = JSONObject(raw).takeIf { it.optInt("code") == 200 && !it.optBoolean("uncollected") } ?: return null
        fun track(key: String) = data.optJSONObject(key)?.string("lyric")
        val words = track("yrc")
        if (words != null) {
            TimedLyricsTtml.inspect(words, track("ytlrc") ?: track("tlyric"), qq = false, durationMs = durationMs)
                ?.let { return it }
        }
        val lines = track("lrc") ?: return null
        return TimedLyricsTtml.inspect(lines, track("tlyric"), qq = false, durationMs = durationMs)
    }

    private fun probeQqTimings(
        songs: List<PlatformSong>,
        current: () -> Boolean,
        onResolved: (String, PlatformSongLyricsInfo) -> Unit,
    ) {
        for (chunk in songs.chunked(10)) {
            if (!enabled() || !current()) return
            val request = JSONObject()
            chunk.forEachIndexed { i, song ->
                val param = JSONObject().put("songMID", song.id).put("qrc", 1).put("crypt", 1).put("trans", 1).put("roma", 0)
                request.put("req$i", method("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param))
            }
            val response = runCatching { musicu(request) }.getOrNull() ?: continue
            if (!enabled() || !current()) return
            chunk.forEachIndexed { i, song ->
                val result = response.data("req$i") ?: return@forEachIndexed
                val plain = qqPlainLyric(result, "lyric") ?: return@forEachIndexed
                val info = TimedLyricsTtml.inspect(
                    main = plain,
                    translation = qqPlainLyric(result, "trans"),
                    qq = true,
                    startTs = result.optLong("startTs"),
                    durationMs = song.durationMs.takeIf { it > 0L },
                ) ?: return@forEachIndexed
                onResolved(song.id, info)
            }
        }
    }

    private fun qqPlainLyric(result: JSONObject?, key: String): String? {
        val raw = result?.string(key) ?: return null
        val plain = if (raw.contains('[') || raw.contains("LyricContent")) raw else QrcCodec.decrypt(raw) ?: return null
        return plain.takeIf { it.contains('[') || it.contains("LyricContent") }
    }

    private fun qqLyrics(mid: String, durationMs: Long?, requireWord: Boolean, active: () -> Boolean): String? {
        val param = JSONObject().put("songMID", mid).put("qrc", 1).put("crypt", 1).put("trans", 1).put("roma", 1)
        val result = musicu(JSONObject().put("req", method("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param)))
            ?.data("req")
        val start = result?.optLong("startTs")
        val timed = qqPlainLyric(result, "lyric")?.let { main ->
            TimedLyricsTtml.convert(main, qqPlainLyric(result, "trans"), qqPlainLyric(result, "roma"), true, start, durationMs)
        }
        if (timed != null && TtmlTimingPolicy.isWord(timed)) return timed
        if (!active()) return null
        // A recording without an Apple ID in AMLL may still be indexed by QQ MID.
        http.get("${AmllTtmlClient.AMLL_TTML_DB_BASE}/qq-lyrics/$mid.ttml")?.takeIf(TtmlInputPolicy::isAcceptable)?.let {
            val converted = runCatching { AmllTtmlFormatConverter.toAppleFormat(it, start).ttml }.getOrNull()
            if (converted != null && TtmlTimingPolicy.isWord(converted)) return converted
        }
        if (requireWord || !active()) return null
        if (timed != null) return timed
        return fetchQqLegacyLine(mid, start, durationMs)
    }

    private fun fetchQqLegacyLine(mid: String, start: Long?, durationMs: Long?): String? {
        val raw = http.get(
            "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid&format=json&nobase64=1&inCharset=utf-8&outCharset=utf-8",
            "https://y.qq.com/",
        ) ?: return null
        val line = JSONObject(raw).takeIf { it.optInt("code", -1) == 0 } ?: return null
        return TimedLyricsTtml.convert(
            line.string("lyric") ?: return null,
            line.string("trans"),
            line.string("roma"),
            true,
            start,
            durationMs,
        )
    }

    private fun method(module: String, method: String, params: JSONObject) =
        JSONObject().put("module", module).put("method", method).put("param", params)

    private fun musicu(
        request: JSONObject,
        comm: JSONObject = JSONObject().put("format", "json").put("ct", 24).put("cv", 0),
    ): JSONObject? {
        request.put("comm", comm)
        val raw = http.get("https://u.y.qq.com/cgi-bin/musicu.fcg?format=json&data=${encode(request.toString())}") ?: return null
        return JSONObject(raw).takeIf { it.optInt("code", -1) == 0 }
    }

    private fun JSONObject.data(key: String) = optJSONObject(key)?.takeIf { it.optInt("code", -1) == 0 }?.optJSONObject("data")
    private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeUnless(String::isBlank)
    private fun JSONObject.stringArray(key: String): List<String> {
        val array = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            (array.opt(i) as? String)?.trim()?.takeIf(String::isNotEmpty)
        }
    }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    private fun artistGroups(items: JSONArray?, extract: (JSONObject) -> List<String>): List<List<String>> =
        (0 until (items?.length() ?: 0)).mapNotNull { index ->
            items?.optJSONObject(index)?.let(extract)?.takeIf(List<String>::isNotEmpty)
        }

    private fun qqArtistAliases(item: JSONObject): List<String> {
        val name = item.string("name") ?: return emptyList()
        val title = item.string("title") ?: return listOf(name)
        return buildList {
            add(name)
            if (title != name) {
                var cursor = 0
                val outer = StringBuilder()
                for (match in QQ_ALIAS_BRACKETS.findAll(title)) {
                    outer.append(title, cursor, match.range.first)
                    val inner = match.groupValues[1].trim()
                    if (inner.isNotEmpty()) {
                        add(inner)
                        if (" / " in inner || "、" in inner) {
                            inner.split(QQ_ALIAS_SPLIT).map(String::trim).filter(String::isNotEmpty).forEach(::add)
                        }
                    }
                    cursor = match.range.last + 1
                }
                outer.append(title, cursor, title.length)
                val base = outer.toString().trim()
                if (base.isNotEmpty()) add(base)
                if (cursor == 0) add(title)
            }
        }.distinct()
    }

    private fun neteaseArtistAliases(item: JSONObject): List<String> = buildList {
        item.string("name")?.let(::add)
        for (key in listOf("tns", "alias", "alia")) {
            val array = item.optJSONArray(key) ?: continue
            for (i in 0 until array.length()) {
                (array.opt(i) as? String)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
            }
        }
    }.distinct()

    companion object {
        private val QQ_MID = Regex("[a-zA-Z0-9]{14}")
        private val QQ_ALIAS_BRACKETS = Regex("""[（(]([^()（）]+)[）)]""")
        private val QQ_ALIAS_SPLIT = Regex("""\s*/\s*|、""")
        private const val QQ_SEARCH_PAGE_SIZE = 15
        private const val NETEASE_SEARCH_PAGE_SIZE = 20
        private const val MAX_SEARCH_ATTEMPTS = 3
        private const val SAME_MASTER_TOLERANCE_MS = 1_500L
        private const val QUANTIZATION_TIE_MS = 1_000L
        private const val AMBIGUITY_DELTA_MARGIN_MS = 1_000L
        private const val STANDARD_DURATION_DELTA_MS = 2_500L
        private const val MAX_EXTENDED_DURATION_DELTA_MS = 4_500L
        private const val SOFT_REMASTER_DURATION_DELTA_MS = 2_000L
        private const val ALBUM_ENDORSEMENT_DURATION_DELTA_MS = 2_000L
        private const val MAX_NETEASE_SAME_MASTER_CANDIDATES = 4
        private const val MAX_NETEASE_TRANSLATION_PROBES = 3
        private const val MAX_QQ_SAME_MASTER_CANDIDATES = 5
        private const val MAX_QQ_AMLL_FALLBACK_CANDIDATES = 1

        fun cachedTtml(source: String, ttml: String): String = when (source) {
            CustomLyricsSources.AMLL -> AmllTtmlFormatConverter.updateCachedLanguage(ttml)
            CustomLyricsSources.QQ_MUSIC ->
                AmllTtmlFormatConverter.updateCachedLanguage(TimedLyricsTtml.withCurrentLanguage(ttml))
            CustomLyricsSources.NETEASE -> TimedLyricsTtml.withCurrentLanguage(ttml)
            else -> ttml
        }

        fun validId(source: String, id: String): Boolean = when (source) {
            CustomLyricsSources.QQ_MUSIC -> QQ_MID.matches(id)
            CustomLyricsSources.NETEASE -> id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true
            else -> false
        }
    }
}
