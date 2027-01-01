package io.github.proify.lyricon.amprovider.xposed

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.apple.android.music.mediaapi.models.Song as MediaApiSong
import com.apple.android.music.model.Album as NativeAlbum
import com.apple.android.music.model.Song as NativeSong
import com.apple.android.music.playback.model.PlayerMediaItem
import com.apple.android.music.playback.model.PlayerQueueItem
import com.apple.android.music.playback.player.MediaPlayer
import com.juren233.hyperlyricsenhanced.common.RootConstants
import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.config.TitleCorrectionMode
import dev.amenhancer.module.config.TitleCorrectionMode.JAPAN
import dev.amenhancer.module.config.TitleCorrectionMode.MAINLAND_CHINA
import dev.amenhancer.module.config.TitleCorrectionMode.ORIGINAL_HYPER
import dev.amenhancer.module.hook.AppleMusicSymbols
import dev.amenhancer.module.hook.HleMetadataRuntime
import dev.amenhancer.module.hook.SymbolMatch
import dev.amenhancer.module.hook.TargetResolution
import dev.amenhancer.module.hook.TargetSymbolKey
import dev.amenhancer.module.hook.TargetSymbolResolver
import io.github.libxposed.api.XposedModule
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogAccess
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogPage
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogRequestLocalization
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogSong
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.ALBUM
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.ARTIST
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.PLAYLIST
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.SONG
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedLookup
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedRequest
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.localizedMetadataCacheKey
import io.github.proify.lyricon.amprovider.xposed.AppleMusicRuntimeMember.*
import java.lang.reflect.Method
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class TitleCorrectionResolutionTest {
    @Before
    fun prepareDatabaseDirectory() {
        val application = RuntimeEnvironment.getApplication()
        File(application.dataDir, "databases").mkdirs()
    }

    private companion object {
        val resolverSequence = AtomicInteger()
    }

    // ---------------------------------------------------------------------
    // Mode routing and Original regional evidence
    // ---------------------------------------------------------------------

    @Test
    fun modesExposeExpectedCatalogSelectionLanguageAndNamespace() {
        assertEquals(RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_NONE, ORIGINAL_HYPER.contentUiLanguageSelection)
        assertNull(ORIGINAL_HYPER.catalogStorefront)
        assertNull(ORIGINAL_HYPER.catalogLanguage)
        assertEquals("original_hyper_v1", ORIGINAL_HYPER.cacheNamespace)

        assertEquals(RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_CN, MAINLAND_CHINA.contentUiLanguageSelection)
        assertEquals("cn", MAINLAND_CHINA.catalogStorefront)
        assertEquals("zh-Hans-CN", MAINLAND_CHINA.catalogLanguage)
        assertEquals("cn_v1", MAINLAND_CHINA.cacheNamespace)

        assertEquals(RootConstants.APPLE_MUSIC_CONTENT_UI_LANGUAGE_JA_JP, JAPAN.contentUiLanguageSelection)
        assertEquals("jp", JAPAN.catalogStorefront)
        assertEquals("ja-JP", JAPAN.catalogLanguage)
        assertEquals("jp_v1", JAPAN.cacheNamespace)

        assertEquals(MAINLAND_CHINA, TitleCorrectionMode.decode("mainland_china"))
        assertEquals(JAPAN, TitleCorrectionMode.decode("japan"))
        assertEquals(ORIGINAL_HYPER, TitleCorrectionMode.decode(null))
        assertEquals(ORIGINAL_HYPER, TitleCorrectionMode.decode("unknown"))

        assertEquals("cn", AppleInternalCatalogResolver.storefrontForContentUiLanguage(MAINLAND_CHINA.contentUiLanguageSelection))
        assertEquals("jp", AppleInternalCatalogResolver.storefrontForContentUiLanguage(JAPAN.contentUiLanguageSelection))
        assertNull(AppleInternalCatalogResolver.storefrontForContentUiLanguage(ORIGINAL_HYPER.contentUiLanguageSelection))
        assertEquals(listOf("zh-Hans-CN"), AppleInternalCatalogResolver.languageTagsForContentUiLanguage(MAINLAND_CHINA.contentUiLanguageSelection))
        assertEquals(listOf("ja-JP"), AppleInternalCatalogResolver.languageTagsForContentUiLanguage(JAPAN.contentUiLanguageSelection))
    }

    private fun target(
        mode: TitleCorrectionMode,
        id: String = "42",
        type: LocalizedEntityType = SONG,
        account: AccountMetadata? = null,
        locale: Pair<String?, String?> = "us" to "en-US",
    ): CatalogRequestLocalization? = AppleMetadataResolutionEngine.entityTarget(mode, id, type, account) { locale }

    @Test
    fun continentalAndJapanModesOverrideAccountEvidenceAndShareTheCatalogTarget() {
        val weak = AccountMetadata("Song", "Artist", "Album", trackType = "songs")
        val conflict = AccountMetadata(
            "Song", "Artist", "Album", genres = listOf("Britpop"), isrc = "USABC2400001", trackType = "songs",
        )
        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(MAINLAND_CHINA, account = weak))
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(JAPAN, account = weak))
        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(MAINLAND_CHINA, account = conflict))
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(JAPAN, account = conflict))

        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(MAINLAND_CHINA, type = ALBUM, account = weak))
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(JAPAN, type = ARTIST, account = weak))
        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(MAINLAND_CHINA, id = "pl.abc123", type = PLAYLIST, account = weak))
    }

    @Test
    fun originalModeRoutesRegionalGenresAndIsrcVariants() {
        fun song(genres: List<String> = emptyList(), isrc: String? = null) = AccountMetadata(
            "Song", "Artist", "Album", genres = genres, isrc = isrc, trackType = "songs",
        )
        listOf("Cantopop", "Cantopop/HK-Pop", "Tai-pop", "C-Pop", "華語流行", "國語流行", "粵語流行").forEach { genre ->
            assertEquals("genre=" + genre, CatalogRequestLocalization("cn", "zh-Hans-CN"), target(ORIGINAL_HYPER, account = song(listOf(genre))))
        }
        listOf("TWABC2400001", "hkabc2400001", "MOABC2400001", "CN-ABC-2400001").forEach { isrc ->
            assertEquals("isrc=" + isrc, CatalogRequestLocalization("cn", "zh-Hans-CN"), target(ORIGINAL_HYPER, account = song(isrc = isrc)))
        }
        listOf("J-Pop", "アニメ", "歌謡曲").forEach { genre ->
            assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(ORIGINAL_HYPER, account = song(listOf(genre))))
        }
        listOf("K-Pop", "韓國流行", "韩语流行").forEach { genre ->
            assertEquals(CatalogRequestLocalization("kr", "ko-KR"), target(ORIGINAL_HYPER, account = song(listOf(genre))))
        }
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(ORIGINAL_HYPER, account = song(isrc = "JPABC2400001")))
        assertEquals(CatalogRequestLocalization("kr", "ko-KR"), target(ORIGINAL_HYPER, account = song(isrc = "KRABC2400001")))
        assertEquals(
            CatalogRequestLocalization("cn", "zh-Hans-CN"),
            target(ORIGINAL_HYPER, account = song(listOf("Mandopop", "Cantopop"), isrc = "TWABC2400001")),
        )
        assertEquals("ja-JP", AppleOriginalMetadataPolicy.originalLanguage(listOf("Pop, J-Pop"), null))
    }

    @Test
    fun originalModeSkipsWesternWeakAndConflictingEvidenceWithoutNetwork() {
        val weak = AccountMetadata("Song", "Artist", "Album", trackType = "songs")
        assertNull(target(ORIGINAL_HYPER, account = weak))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(genres = listOf("Pop"))))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(genres = listOf("Rock", "Electronic", "R&B/Soul"))))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(genres = listOf("Britpop"))))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(genres = listOf("French Pop"))))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(isrc = "USABC2400001")))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(genres = listOf("J-Pop", "K-Pop"))))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(genres = listOf("J-Pop"), isrc = "TWABC2400001")))
        assertNull(target(ORIGINAL_HYPER, account = weak.copy(genres = listOf("J-Pop", "Britpop"))))
    }

    @Test
    fun accountLocaleSkipRequiresBothStorefrontAndLanguageMatch() {
        assertTrue(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", "cn" to "zh-Hans-CN"))
        assertTrue(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", "cn" to "zh-CN"))
        assertTrue(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", "CN" to "zh-Hans"))
        assertTrue(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", "cn" to "zh-SG"))
        assertFalse(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", "cn" to "zh-Hant-HK"))
        assertFalse(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", "us" to "zh-Hans-CN"))
        assertFalse(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", null to "zh-Hans-CN"))
        assertFalse(AppleMetadataResolutionEngine.accountLocaleMatches("zh-Hans-CN", "cn", "cn" to null))
        assertTrue(AppleMetadataResolutionEngine.accountLocaleMatches("ja-JP", "jp", "JP" to "ja"))
        assertFalse(AppleMetadataResolutionEngine.accountLocaleMatches("ja-JP", "jp", "jp" to "en-US"))
        assertFalse(AppleMetadataResolutionEngine.accountLocaleMatches("ja-JP", "jp", "us" to "ja-JP"))
        assertFalse(AppleMetadataResolutionEngine.accountLocaleMatches("ja-JP", "jp", "jp" to null))
    }

    @Test
    fun originalModeSkipsMatchingAccountLocaleButNeverSkipsUnknownStorefrontEvidence() {
        val jp = AccountMetadata("Song", "Artist", "Album", isrc = "JPABC2400001", trackType = "songs")
        val cn = AccountMetadata("Song", "Artist", "Album", isrc = "TWABC2400001", trackType = "songs")
        val kr = AccountMetadata("Song", "Artist", "Album", genres = listOf("K-Pop"), trackType = "songs")
        assertNull(target(ORIGINAL_HYPER, account = jp, locale = "jp" to "ja-JP"))
        assertNull(target(ORIGINAL_HYPER, account = cn, locale = "cn" to "zh-Hans"))
        assertNull(target(ORIGINAL_HYPER, account = kr, locale = "kr" to "ko-KR"))
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(ORIGINAL_HYPER, account = jp, locale = "us" to "ja-JP"))
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(ORIGINAL_HYPER, account = jp, locale = null to "ja-JP"))
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(ORIGINAL_HYPER, account = jp, locale = "jp" to null))
        // Fixed CN/JP modes share the same conservative skip rule when account locale is unknown.
        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(MAINLAND_CHINA, account = cn, locale = null to "zh-Hans-CN"))
        assertEquals(CatalogRequestLocalization("jp", "ja-JP"), target(JAPAN, account = jp, locale = null to "ja-JP"))
    }

    @Test
    fun traditionalChineseVariantsCanonicalizeToTheMainlandOriginalTarget() {
        listOf("zh-Hans-CN", "zh-Hant-HK", "zh-Hant-TW", "zh-HK", "zh-MO", "zh-TW", "zh-CN").forEach { language ->
            assertEquals("zh-Hans-CN", AppleInternalCatalogResolver.canonicalOriginalLanguage(language))
            assertEquals("cn", AppleInternalCatalogResolver.storefrontForOriginalLanguage(language))
            assertEquals("zh-Hans-CN", AppleInternalCatalogResolver.supportedOriginalLanguageOrNull(language))
        }
        assertEquals("jp", AppleInternalCatalogResolver.storefrontForOriginalLanguage("ja-JP"))
        assertEquals("kr", AppleInternalCatalogResolver.storefrontForOriginalLanguage("ko-KR"))
        assertNull(AppleInternalCatalogResolver.supportedOriginalLanguageOrNull("en-US"))
        assertNull(AppleInternalCatalogResolver.canonicalCachedOriginalAlias(Alias("标题", "艺人", "zh-Hant-HK", "专辑")))
        assertEquals(
            "zh-Hans-CN",
            AppleInternalCatalogResolver.canonicalCachedOriginalAlias(Alias("标题", "艺人", "zh-CN", "专辑"))?.language,
        )
    }

    @Test
    fun entityTargetRejectsUntrustedIdsAndUsesEntitySpecificEvidence() {
        val weak = AccountMetadata("Song", "Artist", "Album", trackType = "songs")
        assertNull(target(MAINLAND_CHINA, id = "0", account = weak))
        assertNull(target(MAINLAND_CHINA, id = "000", account = weak))
        assertNull(target(MAINLAND_CHINA, id = "abc", account = weak))
        assertNull(target(MAINLAND_CHINA, id = "-42", account = weak))
        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(MAINLAND_CHINA, id = " 42 ", account = weak))
        assertNull(target(MAINLAND_CHINA, id = "pl.abc123", type = SONG, account = weak))
        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(MAINLAND_CHINA, id = "pl.abc123", type = PLAYLIST, account = weak))

        val albumFromSong = AccountMetadata(
            "Album", "Artist", genres = emptyList(), relatedSongLanguages = setOf("zh-Hans-CN"), trackType = "albums",
        )
        assertEquals(CatalogRequestLocalization("cn", "zh-Hans-CN"), target(ORIGINAL_HYPER, id = "500", type = ALBUM, account = albumFromSong))
        assertEquals(
            CatalogRequestLocalization("jp", "ja-JP"),
            target(
                ORIGINAL_HYPER, id = "500", type = ALBUM,
                account = AccountMetadata(
                    "Album", "Artist", genres = listOf("J-Pop"),
                    relatedSongLanguages = setOf("zh-Hans-CN"), trackType = "albums",
                ),
            ),
        )
        assertNull(
            target(
                ORIGINAL_HYPER, id = "500", type = ALBUM,
                account = AccountMetadata(
                    "Album", "Artist", genres = emptyList(),
                    relatedSongLanguages = setOf("ja-JP", "ko-KR"), trackType = "albums",
                ),
            ),
        )
        // Artist metadata ignores any song ISRC and derives evidence from genres only.
        assertEquals(
            CatalogRequestLocalization("kr", "ko-KR"),
            target(
                ORIGINAL_HYPER, id = "700", type = ARTIST,
                account = AccountMetadata("Artist", "Artist", genres = listOf("K-Pop"), isrc = "JPABC2400001", trackType = "artists"),
            ),
        )
        assertNull(
            target(
                ORIGINAL_HYPER, id = "pl.abc", type = PLAYLIST,
                account = AccountMetadata("List", "Owner", genres = listOf("J-Pop"), trackType = "playlists"),
            ),
        )
    }

    @Test
    fun originalPolicyNormalizesIsrcAndSeparatesConflictsFromMissingEvidence() {
        assertEquals("USABC2400001", AppleOriginalMetadataPolicy.normalizeIsrc(" us-abc 2400001 "))
        assertNull(AppleOriginalMetadataPolicy.normalizeIsrc("USABC24000001"))
        assertNull(AppleOriginalMetadataPolicy.normalizeIsrc("USABC24000A1"))
        assertNull(AppleOriginalMetadataPolicy.normalizeIsrc(null))

        assertEquals("zh-Hans-CN", AppleOriginalMetadataPolicy.originalLanguage(emptyList(), "TWABC2400001"))
        assertEquals("zh-Hans-CN", AppleOriginalMetadataPolicy.originalLanguage(emptyList(), "HKABC2400001"))
        assertEquals("zh-Hans-CN", AppleOriginalMetadataPolicy.originalLanguage(emptyList(), "MOABC2400001"))
        assertEquals("zh-Hans-CN", AppleOriginalMetadataPolicy.originalLanguage(emptyList(), "CNABC2400001"))
        assertEquals("ja-JP", AppleOriginalMetadataPolicy.originalLanguage(emptyList(), "JPABC2400001"))
        assertEquals("ko-KR", AppleOriginalMetadataPolicy.originalLanguage(emptyList(), "KRABC2400001"))
        assertNull(AppleOriginalMetadataPolicy.originalLanguage(emptyList(), "USABC2400001"))
        assertEquals("ja-JP", AppleOriginalMetadataPolicy.originalLanguage(listOf("Pop, J-Pop"), null))

        assertTrue(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(listOf("J-Pop", "K-Pop"), null))
        assertTrue(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(listOf("J-Pop"), "TWABC2400001"))
        assertTrue(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(listOf("Britpop"), null))
        assertFalse(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(listOf("Mandopop", "Cantopop"), "TWABC2400001"))
        assertFalse(AppleOriginalMetadataPolicy.hasConflictingRegionalEvidence(emptyList(), null))

        assertNull(AppleOriginalMetadataPolicy.originalLanguage(listOf("J-Pop", "K-Pop"), null))
        assertNull(AppleOriginalMetadataPolicy.originalLanguage(listOf("J-Pop"), "TWABC2400001"))
        assertEquals("zh-Hans-CN", AppleOriginalMetadataPolicy.originalLanguage(listOf("Mandopop", "Cantopop"), "TWABC2400001"))
    }

    // ---------------------------------------------------------------------
    // Exact ID hits and bounded negative caches
    // ---------------------------------------------------------------------

    @Test
    fun directCatalogAliasAcceptsCompleteExactIdHitsInLatinAndChineseTitles() {
        val metadata = AccountMetadata("English Title", "Artist", "Album", trackType = "songs")
        val latin = Alias("English Title", "Artist", "zh-Hans-CN", "Album")
        val chinese = Alias("中文标题", "艺人", "zh-Hans-CN", "专辑")
        val latinPage = CatalogPage(listOf(CatalogSong("42", latin, metadata)), complete = true)
        val chinesePage = CatalogPage(listOf(CatalogSong("43", chinese, metadata)), complete = true)
        assertEquals(CatalogResult.Hit(latin), directCatalogAlias(CatalogResult.Hit(latinPage), listOf("42"), SONG))
        assertEquals(CatalogResult.Hit(chinese), directCatalogAlias(CatalogResult.Hit(chinesePage), listOf("43"), SONG))

        val twoEntities = CatalogPage(
            listOf(CatalogSong("42", latin, metadata), CatalogSong("43", chinese, metadata)), complete = true,
        )
        assertEquals(CatalogResult.Ambiguous, directCatalogAlias(CatalogResult.Hit(twoEntities), listOf("42", "43"), SONG))
        assertEquals(CatalogResult.Missing, directCatalogAlias(CatalogResult.Hit(CatalogPage(emptyList(), true)), listOf("42"), SONG))
        assertEquals(CatalogResult.Ambiguous, directCatalogAlias(CatalogResult.Hit(CatalogPage(emptyList(), false)), listOf("42"), SONG))
        assertEquals(
            CatalogResult.Ambiguous,
            directCatalogAlias(CatalogResult.Hit(CatalogPage(listOf(CatalogSong("42", latin, metadata.copy(trackType = "albums"))), true)), listOf("42"), SONG),
        )
        assertEquals(
            CatalogResult.Ambiguous,
            directCatalogAlias(CatalogResult.Hit(CatalogPage(listOf(CatalogSong("42", latin.copy(album = ""), metadata)), true)), listOf("42"), SONG),
        )
        assertEquals(
            CatalogResult.Ambiguous,
            directCatalogAlias(CatalogResult.Hit(CatalogPage(listOf(CatalogSong("42", latin.copy(artist = " "), metadata)), true)), listOf("42"), SONG),
        )
        assertEquals(CatalogResult.Failed, directCatalogAlias(CatalogResult.Failed, listOf("42"), SONG))
        assertEquals(CatalogResult.Missing, directCatalogAlias(CatalogResult.Missing, listOf("42"), SONG))
        assertEquals(CatalogResult.Ambiguous, directCatalogAlias(CatalogResult.Ambiguous, listOf("42"), SONG))
        assertEquals(CatalogResult.Ambiguous, directCatalogAlias(CatalogResult.Unchanged, listOf("42"), SONG))

        val albumAlias = Alias("专辑名", "艺人", "zh-Hans-CN")
        val albumMetadata = AccountMetadata("专辑名", "艺人", trackType = "albums")
        val albumPage = CatalogPage(listOf(CatalogSong("500", albumAlias, albumMetadata)), true)
        assertEquals(CatalogResult.Hit(albumAlias), directCatalogAlias(CatalogResult.Hit(albumPage), listOf("500"), ALBUM))
        val incompleteAlbum = CatalogPage(listOf(CatalogSong("500", albumAlias.copy(artist = ""), albumMetadata)), true)
        assertEquals(CatalogResult.Ambiguous, directCatalogAlias(CatalogResult.Hit(incompleteAlbum), listOf("500"), ALBUM))
    }

    @Test
    fun equivalentSongAliasIsCachedAsUnchangedForTwentyFourHours() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val account = AccountMetadata("Same Title", "Same Artist", "Same Album", genres = listOf("J-Pop"), trackType = "songs")
        store.record("42", SONG, account)
        val resolver = createResolver(application, store)
        val request = resolver.createRegionalRequest(
            LocalizedLookup("42", emptyList(), SONG), JAPAN.contentUiLanguageSelection,
            CatalogRequestLocalization("jp", "ja-JP"), RequestPriority.VISIBLE,
        )!!
        val equivalent = Alias("  Same Title ", "Same Artist", "ja-JP", "Same Album")
        var callbackCalled = false
        var callbackAlias: Alias? = equivalent
        resolver.localizedInFlight[request.requestKey] = arrayListOf<(Alias?) -> Unit>().apply {
            add { alias ->
                callbackCalled = true
                callbackAlias = alias
            }
        }
        resolver.finishRegionalRequest(request, CatalogResult.Hit(equivalent), fromNetwork = true)
        assertTrue(callbackCalled)
        assertNull(callbackAlias)
        assertNull(resolver.localizedCache[request.cacheKey])
        assertEquals(CatalogResult.Unchanged, resolver.catalogMisses.get(request.requestKey, account))

        var secondAlias: Alias? = equivalent
        resolver.resolveRegionalRequests(listOf(request)) { _, alias -> secondAlias = alias }
        assertNull(secondAlias)
        assertTrue(resolver.localizedPending.isEmpty())

        // NFC-normalized text is still recognized as an equivalent match.
        val decomposed = Alias("Cafe\u0301", "Same Artist", "ja-JP", "Same Album")
        val composedAccount = account.copy(title = "Caf\u00e9")
        assertTrue(AppleMetadataResolutionEngine.isEquivalentSongAlias(decomposed, composedAccount))
        assertTrue(AppleMetadataResolutionEngine.isEquivalentSongAlias(Alias(" Same Title ", "Same Artist", "zh-Hans-CN", "Same Album"), account))
        assertFalse(AppleMetadataResolutionEngine.isEquivalentSongAlias(Alias("Other Title", "Same Artist", "ja-JP", "Same Album"), account))
        assertFalse(AppleMetadataResolutionEngine.isEquivalentSongAlias(Alias("Same Title", "Other Artist", "ja-JP", "Same Album"), account))
        assertFalse(AppleMetadataResolutionEngine.isEquivalentSongAlias(Alias("Same Title", "Same Artist", "ja-JP", "Other Album"), account))
    }

    @Test
    fun catalogMissCacheSeparatesFiveSecondFailureBackoffFromTerminalNegativeTtl() {
        var now = 0L
        val cache = CatalogMissCache { now }
        val accountA = AccountMetadata("A", "B", "C", trackType = "songs")
        val accountB = AccountMetadata("X", "Y", "Z", trackType = "songs")

        cache.put("failed", accountA, CatalogResult.Failed)
        assertEquals(CatalogResult.Failed, cache.get("failed", null))
        assertEquals(CatalogResult.Failed, cache.get("failed", accountB))
        now = 4_999L
        assertEquals(CatalogResult.Failed, cache.get("failed", accountA))
        now = 5_000L
        assertNull(cache.get("failed", accountA))

        listOf(CatalogResult.Missing, CatalogResult.Ambiguous, CatalogResult.Unchanged).forEach { terminal ->
            now = 0L
            val terminalCache = CatalogMissCache { now }
            val request = "terminal-" + terminal::class.simpleName
            terminalCache.put(request, accountA, terminal)
            assertEquals(terminal, terminalCache.get(request, accountA))
            assertNull(terminalCache.get(request, accountB))
            now = 24 * 60 * 60 * 1_000L - 1L
            assertEquals(terminal, terminalCache.get(request, accountA))
            now = 24 * 60 * 60 * 1_000L
            assertNull(terminalCache.get(request, accountA))
        }

        now = 0L
        val precedence = CatalogMissCache { now }
        precedence.put("mixed", accountA, CatalogResult.Missing)
        precedence.put("mixed", accountA, CatalogResult.Failed)
        assertEquals(CatalogResult.Failed, precedence.get("mixed", accountB))
        now = 5_000L
        assertEquals(CatalogResult.Missing, precedence.get("mixed", accountA))
        assertNull(precedence.get("mixed", accountB))
    }

    @Test
    fun regionalRequestKeysCoverLookupIdsAndEntityTypes() {
        val application = RuntimeEnvironment.getApplication()
        val resolver = createResolver(application)
        val song = resolver.createRegionalRequest(
            LocalizedLookup("42", listOf("43", "abc", "42"), SONG), 1,
            CatalogRequestLocalization("cn", "zh-Hans-CN"), RequestPriority.ACTIVE_PAGE,
        )!!
        assertEquals("1:SONG:V3:zh-hans-cn:42", song.cacheKey)
        assertEquals("1:SONG:V3:zh-hans-cn:42", song.requestKey)
        assertEquals(listOf("42"), song.lookupIds)
        assertNull(resolver.createRegionalRequest(
            LocalizedLookup("abc", emptyList(), SONG), 1,
            CatalogRequestLocalization("cn", "zh-Hans-CN"), RequestPriority.ACTIVE_PAGE,
        ))

        val album = resolver.createRegionalRequest(
            LocalizedLookup("500", listOf("501", "bad", "500"), ALBUM), 1,
            CatalogRequestLocalization("cn", "zh-Hans-CN"), RequestPriority.ACTIVE_PAGE,
        )!!
        assertEquals("1:ALBUM:zh-hans-cn:500", album.cacheKey)
        assertEquals("1:ALBUM:zh-hans-cn:500:500,501", album.requestKey)
        assertEquals(listOf("500", "501"), album.lookupIds)
    }

    @Test
    fun cacheHitPoolSkipsEquivalentAlbumsAndTerminalNegativeLookups() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val account = AccountMetadata("Title", "Artist", "Album", genres = listOf("J-Pop"), trackType = "songs")
        store.record("42", SONG, account)
        val resolver = createResolver(application, store)
        val lookup = LocalizedLookup("42", emptyList(), SONG)
        val request = resolver.createRegionalRequest(
            lookup, JAPAN.contentUiLanguageSelection, CatalogRequestLocalization("jp", "ja-JP"), RequestPriority.VISIBLE,
        )!!
        val alias = Alias("タイトル", "アーティスト", "ja-JP", "アルバム")
        resolver.localizedCache[request.cacheKey] = alias
        var resolved: Alias? = null
        resolver.resolveRegionalRequests(listOf(request)) { _, value -> resolved = value }
        assertEquals(alias, resolved)
        assertTrue(resolver.localizedPending.isEmpty())

        val equivalent = Alias("Title", "Artist", "ja-JP", "Album")
        resolver.localizedCache[request.cacheKey] = equivalent
        var equivalentResult: Alias? = equivalent
        resolver.resolveRegionalRequests(listOf(request)) { _, value -> equivalentResult = value }
        assertNull(equivalentResult)
        assertEquals(CatalogResult.Unchanged, resolver.catalogMisses.get(request.requestKey, account))

        resolver.catalogMisses.put(request.requestKey, account, CatalogResult.Failed)
        var skipped: Alias? = equivalent
        resolver.resolveRegionalRequests(listOf(request)) { _, value -> skipped = value }
        assertNull(skipped)
        assertTrue(resolver.localizedPending.isEmpty())
    }

    // ---------------------------------------------------------------------
    // Cross-language ISRC fallback and SQLite persistence
    // ---------------------------------------------------------------------

    private fun isrcAccount(
        isrc: String = "USABC2400001",
        duration: Long = 200_000L,
        explicit: Boolean? = false,
        trackType: String? = "songs",
    ) = AccountMetadata(
        title = "Original Title", artist = "Artist", album = "Album", isrc = isrc,
        durationMillis = duration, trackType = trackType, explicit = explicit,
    )

    private fun isrcCandidate(
        id: String?,
        title: String = "跨语种标题",
        artist: String = "Artist",
        album: String = "Album",
        isrc: String = "USABC2400001",
        duration: Long = 200_000L,
        explicit: Boolean? = false,
        trackType: String? = "songs",
    ) = CatalogSong(
        id,
        Alias(title, artist, "zh-Hans-CN", album),
        AccountMetadata(
            title, artist, album, isrc = isrc, durationMillis = duration,
            trackType = trackType, explicit = explicit,
        ),
    )

    @Test
    fun isrcFallbackRequiresCompleteSongEvidenceAndNormalizesTheCode() {
        val base = AccountMetadata(
            "Title", "Artist", "Album", isrc = " us-abc-2400001 ",
            durationMillis = 200_000L, trackType = "songs", explicit = false,
        )
        assertEquals("USABC2400001", AppleMetadataResolutionEngine.fallbackIsrc(base))
        assertNull(AppleMetadataResolutionEngine.fallbackIsrc(base.copy(trackType = "albums")))
        assertNull(AppleMetadataResolutionEngine.fallbackIsrc(base.copy(trackType = null)))
        assertNull(AppleMetadataResolutionEngine.fallbackIsrc(base.copy(durationMillis = null)))
        assertNull(AppleMetadataResolutionEngine.fallbackIsrc(base.copy(durationMillis = 0L)))
        assertNull(AppleMetadataResolutionEngine.fallbackIsrc(base.copy(artist = " ")))
        assertNull(AppleMetadataResolutionEngine.fallbackIsrc(base.copy(album = null)))
        assertNull(AppleMetadataResolutionEngine.fallbackIsrc(base.copy(isrc = "invalid")))
    }

    @Test
    fun matchIsrcFallbackAcceptsOneStrictRecordingAndRejectsAmbiguityOrBounds() {
        val account = isrcAccount()
        val unique = isrcCandidate("42", duration = 202_000L, isrc = " us-abc-2400001 ")
        assertEquals(CatalogResult.Hit(unique.alias), AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(unique), true))
        assertEquals(
            CatalogResult.Hit(unique.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(durationMillis = 198_000L))), true,
            ),
        )
        assertEquals(
            CatalogResult.Hit(unique.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(durationMillis = 215_000L))), true,
            ),
        )
        assertEquals(
            CatalogResult.Hit(unique.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(durationMillis = 185_000L))), true,
            ),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(durationMillis = 215_001L))), true,
            ),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(durationMillis = 184_999L))), true,
            ),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(explicit = true))), true,
            ),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(explicit = null))), true,
            ),
        )
        assertEquals(
            CatalogResult.Hit(unique.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account.copy(explicit = null), listOf(unique.copy(metadata = unique.metadata.copy(explicit = true))), true,
            ),
        )
        assertEquals(CatalogResult.Ambiguous, AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(unique), complete = false))
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(metadata = unique.metadata.copy(trackType = "albums"))), true,
            ),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(unique.copy(id = "abc")), true),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(unique.copy(id = "0")), true),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account, listOf(unique.copy(alias = unique.alias.copy(album = ""))), true,
            ),
        )

        val secondRelease = unique.copy(
            alias = unique.alias.copy(title = "另一版本", album = "另一专辑"),
            metadata = unique.metadata.copy(title = "另一版本", album = "另一专辑"),
        )
        // A release matching the account artist/album wins over an unrelated release with the same ISRC.
        assertEquals(CatalogResult.Hit(unique.alias), AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(unique, secondRelease), true))
        val otherReleaseA = isrcCandidate("43", title = "版本一", artist = "Other Artist", album = "Album One")
        val otherReleaseB = isrcCandidate("44", title = "版本二", artist = "Other Artist", album = "Album Two")
        assertEquals(CatalogResult.Ambiguous, AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(otherReleaseA, otherReleaseB), true))
        assertEquals(CatalogResult.Hit(unique.alias), AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(unique, unique.copy()), true))
        val sameArtistAlbum = unique.copy(
            alias = unique.alias.copy(title = "另一个名字"),
            metadata = unique.metadata.copy(title = "另一个名字"),
        )
        assertEquals(CatalogResult.Ambiguous, AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(unique, sameArtistAlbum), true))
    }

    @Test
    fun matchIsrcFallbackAcceptsMasteringDriftAndRejectsMovieEditLength() {
        val account = isrcAccount(duration = 420_573L)
        val release = isrcCandidate(
            "1485660820",
            title = "愛にできることはまだあるかい",
            artist = "RADWIMPS",
            album = "天気の子 complete version - EP",
            duration = 414_373L,
        )
        assertEquals(
            CatalogResult.Hit(release.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(release), true),
        )
        assertEquals(
            CatalogResult.Missing,
            AppleMetadataResolutionEngine.matchIsrcFallback(
                account,
                listOf(release.copy(metadata = release.metadata.copy(durationMillis = 405_572L))),
                true,
            ),
        )
    }

    @Test
    fun matchIsrcFallbackDisambiguatesReleaseFormsAndKeepsAccountAlbumForSameRecording() {
        val singleAccount = AccountMetadata(
            "句号", "邓紫棋", "句号 - Single", isrc = "USABC2400001",
            durationMillis = 200_000L, trackType = "songs", explicit = false,
        )
        val single = isrcCandidate(
            "70", title = "句号", artist = "邓紫棋", album = "句号 - Single",
        )
        val albumEdition = isrcCandidate(
            "71", title = "句号", artist = "邓紫棋", album = "摩天动物园",
        )
        assertEquals(
            CatalogResult.Hit(single.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(singleAccount, listOf(albumEdition, single), true),
        )

        val epAccount = singleAccount.copy(album = "Release - EP")
        val ep = isrcCandidate("72", title = "Release", artist = "Artist", album = "Release - EP")
        val deluxe = isrcCandidate("73", title = "Release", artist = "Artist", album = "Release Deluxe")
        assertEquals(
            CatalogResult.Hit(ep.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(epAccount, listOf(deluxe, ep), true),
        )

        val regularAccount = singleAccount.copy(album = "摩天动物园")
        assertEquals(
            CatalogResult.Hit(albumEdition.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(regularAccount, listOf(single, albumEdition), true),
        )

        val account = isrcAccount().copy(title = "Song", artist = "Artist", album = "Original Album")
        val releaseA = isrcCandidate("74", title = "译名", artist = "歌手", album = "Release A")
        val releaseB = isrcCandidate("75", title = "译名", artist = "歌手", album = "Release B")
        assertEquals(
            CatalogResult.Hit(Alias("译名", "歌手", "zh-Hans-CN", "Original Album")),
            AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(releaseA, releaseB), true),
        )
        val titleConflict = releaseB.copy(
            alias = releaseB.alias.copy(title = "另一译名"),
            metadata = releaseB.metadata.copy(title = "另一译名"),
        )
        val artistConflict = releaseB.copy(
            alias = releaseB.alias.copy(artist = "另一歌手"),
            metadata = releaseB.metadata.copy(artist = "另一歌手"),
        )
        assertEquals(
            CatalogResult.Ambiguous,
            AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(releaseA, titleConflict), true),
        )
        assertEquals(
            CatalogResult.Ambiguous,
            AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(releaseA, artistConflict), true),
        )
    }

    @Test
    fun matchIsrcFallbackDisambiguatesWithCachedLocalizedAlbum() {
        val account = isrcAccount("TWK971601306").copy(
            title = "Shouldn't Be (feat. a-mei)", artist = "Jay Chou", album = "Jay Chou's Bedtime Stories",
            albumCatalogId = "1721456244",
        )
        val expected = isrcCandidate(
            "1721456391", "不该 (feat. 张惠妹)", "周杰伦", "周杰伦的床边故事", isrc = "TWK971601306",
        )
        val soundtrack = isrcCandidate(
            "1721456392", "不该", "周杰伦", "幻城 (电视原声带)", isrc = "TWK971601306",
        )
        val candidates = listOf(soundtrack, expected)
        assertEquals(CatalogResult.Ambiguous, AppleMetadataResolutionEngine.matchIsrcFallback(account, candidates, true))
        assertEquals(
            CatalogResult.Hit(expected.alias),
            AppleMetadataResolutionEngine.matchIsrcFallback(account, candidates, true, "周杰伦的床边故事"),
        )
    }

    @Test
    fun accountRegionSupplementFillsMetadataAndRejectsUnsafeOriginalEvidence() {
        val local = AccountMetadata(
            title = "句号", artist = null, album = null,
            durationMillis = 0L, trackType = null,
        )
        val remote = AccountMetadata(
            title = "Remote Title", artist = "邓紫棋", album = "摩天动物园", genres = listOf("Mandopop"),
            isrc = "CNABC2400001", durationMillis = 200_000L, trackType = "songs",
            explicit = false, albumCatalogId = "500",
        )
        val merged = mergeFallbackAccountMetadata(local, remote)
        assertEquals("句号", merged.title)
        assertEquals("邓紫棋", merged.artist)
        assertEquals("摩天动物园", merged.album)
        assertEquals(listOf("Mandopop"), merged.genres)
        assertEquals("CNABC2400001", merged.isrc)
        assertEquals(200_000L, merged.durationMillis)
        assertEquals("songs", merged.trackType)
        assertEquals(false, merged.explicit)
        assertEquals("500", merged.albumCatalogId)
        assertTrue(originalFallbackMetadataSafe(merged, "zh-Hans-CN"))
        assertTrue(originalFallbackMetadataSafe(merged.copy(isrc = "SGABC2400001"), "zh-Hans-CN"))
        assertFalse(originalFallbackMetadataSafe(merged.copy(genres = listOf("Pop"), isrc = "USABC2400001"), "zh-Hans-CN"))
        assertFalse(originalFallbackMetadataSafe(merged.copy(genres = listOf("Rock"), isrc = "GBABC2400001"), "zh-Hans-CN"))
        assertFalse(originalFallbackMetadataSafe(merged.copy(isrc = "JPABC2400001"), "zh-Hans-CN"))
        assertFalse(originalFallbackMetadataSafe(merged.copy(genres = listOf("J-Pop", "K-Pop")), "zh-Hans-CN"))
        assertFalse(originalFallbackMetadataSafe(merged, "ja-JP"))
        assertFalse(originalFallbackMetadataSafe(merged.copy(genres = listOf("Pop"), isrc = null), "zh-Hans-CN"))
    }

    @Test
    fun uniqueCrossLanguageIsrcHitPersistsToMemoryAndSqlite() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val account = isrcAccount(explicit = false)
        store.record("42", SONG, account)
        val resolver = createResolver(application, store)
        val request = resolver.createRegionalRequest(
            LocalizedLookup("42", emptyList(), SONG), JAPAN.contentUiLanguageSelection,
            CatalogRequestLocalization("jp", "ja-JP"), RequestPriority.VISIBLE,
        )!!
        val candidate = isrcCandidate("42", title = "公式タイトル", artist = "アーティスト", album = "アルバム", duration = 201_500L)
        val outcome = AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(candidate), complete = true)
        assertTrue(outcome is CatalogResult.Hit)
        val alias = (outcome as CatalogResult.Hit<Alias>).value
        var callbackCalled = false
        resolver.localizedInFlight[request.requestKey] = arrayListOf<(Alias?) -> Unit>().apply {
            add { value ->
                callbackCalled = true
                assertEquals(alias, value)
            }
        }
        resolver.finishRegionalRequest(request, outcome, fromNetwork = true)
        assertTrue(callbackCalled)
        assertEquals(alias, resolver.localizedCache[request.cacheKey])
        assertNull(resolver.catalogMisses.get(request.requestKey, account))
        drainCacheExecutor(resolver.persistentLocalizedCache)
        assertEquals(
            alias,
            resolver.persistentLocalizedCache.warmRecentBlocking(JAPAN.contentUiLanguageSelection.toString() + ":")
                ?.get(request.cacheKey),
        )
    }

    @Test
    fun terminalAmbiguousResultDoesNotEnterPositiveCaches() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val account = isrcAccount()
        store.record("42", SONG, account)
        val resolver = createResolver(application, store)
        val request = resolver.createRegionalRequest(
            LocalizedLookup("42", emptyList(), SONG), JAPAN.contentUiLanguageSelection,
            CatalogRequestLocalization("jp", "ja-JP"), RequestPriority.VISIBLE,
        )!!
        val first = isrcCandidate("42")
        val second = first.copy(
            alias = first.alias.copy(title = "另一个标题"),
            metadata = first.metadata.copy(title = "另一个标题"),
        )
        val outcome = AppleMetadataResolutionEngine.matchIsrcFallback(account, listOf(first, second), true)
        assertEquals(CatalogResult.Ambiguous, outcome)
        var callbackAlias: Alias? = first.alias
        resolver.localizedInFlight[request.requestKey] = arrayListOf<(Alias?) -> Unit>().apply {
            add { callbackAlias = it }
        }
        resolver.finishRegionalRequest(request, outcome, fromNetwork = true)
        assertNull(callbackAlias)
        assertNull(resolver.localizedCache[request.cacheKey])
        assertEquals(CatalogResult.Ambiguous, resolver.catalogMisses.get(request.requestKey, account))
        assertNull(
            resolver.persistentLocalizedCache.warmRecentBlocking(JAPAN.contentUiLanguageSelection.toString() + ":")
                .orEmpty()[request.cacheKey],
        )
    }

    @Test
    fun regionalIsrcReadsTheCachedAlbumWithoutQueryingAnAlbumOrUs() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val account = isrcAccount("TWK971601306", explicit = null).copy(albumCatalogId = "1721456244")
        store.record("1721456390", SONG, account)
        val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
        val selection = ORIGINAL_HYPER.contentUiLanguageSelection
        val albumKey = localizedMetadataCacheKey(selection, ALBUM, "1721456244", "zh-Hans-CN")
        val localizedAlbum = "周杰伦的床边故事"
        resolver.persistentLocalizedCache.put(albumKey, Alias(localizedAlbum, "周杰伦", "zh-Hans-CN", localizedAlbum))
        drainCacheExecutor(resolver.persistentLocalizedCache)
        assertNull(resolver.localizedCache[albumKey])
        val expected = Alias("不该 (feat. 张惠妹)", "周杰伦", "zh-Hans-CN", localizedAlbum)
        val queries = mutableListOf<Pair<String, String>>()
        stubSongCatalog(resolver) { target, params ->
            val filter = params["filter[isrc]"]
            queries += target.storefront to (filter ?: params.getValue("ids"))
            if (filter == null) null else listOf(
                catalogSong("601", expected.copy(title = "不该", album = "幻城 (电视原声带)"), filter),
                catalogSong("602", expected, filter),
            )
        }
        val request = resolver.createRegionalRequest(
            LocalizedLookup("1721456390", emptyList(), SONG), selection,
            CatalogRequestLocalization("cn", "zh-Hans-CN"), RequestPriority.VISIBLE,
        )!!
        val resolved = mutableListOf<Alias?>()
        resolver.resolveRegionalRequests(listOf(request)) { _, alias -> resolved += alias }
        awaitMain { resolver.localizedPending.size == 1 }
        resolver.processLocalizedBatch()
        awaitMain { resolved.size == 1 }
        assertEquals(listOf("cn" to "1721456390", "cn" to "TWK971601306"), queries)
        assertEquals(listOf(expected), resolved)
        assertTrue(resolver.localizedInFlight.isEmpty())
        assertEquals(0, resolver.lockedIsrcFallbackRunning)
    }

    @Test
    fun songsBatchUsExactIdFallbackAndFinishAllMergedCallbacks() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val ambiguous = isrcAccount("TWK971601306", explicit = null)
        val missing = isrcAccount("TWK971601307", explicit = null)
        val unchanged = isrcAccount("TWK971601308", explicit = null)
        store.record("42", SONG, ambiguous)
        store.record("43", SONG, missing)
        store.record("44", SONG, unchanged)
        val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
        val selection = ORIGINAL_HYPER.contentUiLanguageSelection
        val requests = listOf("42", "43", "44", "45").map { id ->
            resolver.createRegionalRequest(
                LocalizedLookup(id, emptyList(), SONG), selection,
                CatalogRequestLocalization("cn", "zh-Hans-CN"), RequestPriority.VISIBLE,
            )!!
        }
        val localized = Alias("不该 (feat. 张惠妹)", "周杰伦", "zh-Hans-CN", "周杰伦的床边故事")
        val accountAlias = Alias(unchanged.title!!, unchanged.artist!!, "zh-Hans-CN", unchanged.album!!)
        val usQueries = mutableListOf<Pair<String, Set<String>>>()
        val primaryQueries = mutableListOf<String>()
        stubSongCatalog(resolver) { target, params ->
            val filter = params["filter[isrc]"]
            if (target.storefront == "us") {
                usQueries += target.language to params.getValue("ids").split(',').toSet()
                listOf(catalogSong("42", localized), catalogSong("44", accountAlias), catalogSong("45", localized))
            } else {
                primaryQueries += filter ?: params.getValue("ids")
                if (filter == ambiguous.isrc) listOf(
                    catalogSong("601", localized, filter),
                    catalogSong("602", localized.copy(title = "不该", album = "幻城 (电视原声带)"), filter),
                ) else null
            }
        }
        val resolved = mutableListOf<Pair<String, Alias?>>()
        resolver.resolveRegionalRequests(requests) { id, alias -> resolved += id to alias }
        awaitMain { resolver.localizedPending.size == requests.size }
        resolver.processLocalizedBatch()
        awaitMain {
            resolver.lockedIsrcFallbackRunning == 0 && resolver.localizedBatchesRunning == 0
        }
        assertEquals(listOf("42,43,44,45", ambiguous.isrc, missing.isrc, unchanged.isrc), primaryQueries)
        assertTrue(resolved.isEmpty())
        val usRequests = requests.map { request ->
            request.copy(storefront = "us", isGlobalSongFallback = true)
        }.associateBy(LocalizedRequest::requestKey)
        assertEquals(usRequests, resolver.localizedPending)

        val merged = mutableListOf<Pair<String, Alias?>>()
        resolver.resolveRegionalRequests(requests) { id, alias -> merged += id to alias }
        assertEquals(2, resolver.localizedInFlight.getValue(requests.first().requestKey).size)
        resolver.processLocalizedBatch()
        awaitMain { merged.size == requests.size }
        assertEquals(listOf("zh-Hans-CN" to setOf("42", "43", "44", "45")), usQueries)
        assertEquals(mapOf("42" to localized, "43" to null, "44" to null, "45" to localized), resolved.toMap())
        assertEquals(resolved, merged)
        assertTrue(resolver.localizedInFlight.isEmpty())
        assertTrue(resolver.localizedPending.isEmpty())
        assertEquals(0, resolver.lockedIsrcFallbackRunning)
        assertEquals(CatalogResult.Missing, resolver.catalogMisses.get(requests[1].requestKey, missing))
        assertEquals(CatalogResult.Unchanged, resolver.catalogMisses.get(requests[2].requestKey, unchanged))
        val expectedCache = mapOf(requests[0].cacheKey to localized, requests[3].cacheKey to localized)
        assertEquals(expectedCache, resolver.localizedCache)
        drainCacheExecutor(resolver.persistentLocalizedCache)
        assertEquals(expectedCache, resolver.persistentLocalizedCache.warmRecentBlocking("$selection:"))
    }

    @Test
    fun isrcFallbackHasItsOwnConcurrencySlotsAndDoesNotConsumeLocalizedBatchCapacity() {
        val application = RuntimeEnvironment.getApplication()
        val resolver = createResolver(application)
        val request = LocalizedRequest(
            cacheKey = "k", requestKey = "r", mediaId = "42", lookupIds = listOf("42"),
            entityType = SONG, storefront = "jp", language = "ja-JP", priority = RequestPriority.VISIBLE,
            selection = JAPAN.contentUiLanguageSelection,
        )
        val completions = mutableListOf<() -> Unit>()
        var started = 0
        repeat(3) { index ->
            resolver.enqueueLockedIsrcFallback(request.copy(requestKey = "r" + index)) { done ->
                started++
                completions += done
            }
        }
        assertEquals(2, resolver.lockedIsrcFallbackRunning)
        assertEquals(1, resolver.lockedIsrcFallbackPending.size)
        assertEquals(2, completions.size)
        assertEquals(2, started)
        resolver.localizedPending[request.requestKey] = request
        assertTrue(resolver.canStartLocalizedBatchLocked())
        resolver.localizedBatchesRunning = 4
        assertFalse(resolver.canStartLocalizedBatchLocked())
        resolver.localizedBatchesRunning = 0

        completions.removeAt(0)()
        assertEquals(3, started)
        assertEquals(2, resolver.lockedIsrcFallbackRunning)
        assertTrue(resolver.lockedIsrcFallbackPending.isEmpty())
        assertEquals(2, completions.size)
        completions.toList().forEach { it() }
        assertEquals(0, resolver.lockedIsrcFallbackRunning)
    }

    @Test
    fun isrcFallbackWithoutLocalIsrcUsesLockedSlotAndKeepsLookupFailureTransient() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val account = AccountMetadata(
            "Song", "Artist", "Album", genres = listOf("Mandopop"),
            durationMillis = 200_000L, trackType = "songs",
        )
        store.record("42", SONG, account)
        val resolver = createResolver(application, store, holderHookResolver(application, "us"))
        resolver.applyContentUiLanguage(JAPAN.contentUiLanguageSelection)
        val request = resolver.createRegionalRequest(
            LocalizedLookup("42", emptyList(), SONG), JAPAN.contentUiLanguageSelection,
            CatalogRequestLocalization("jp", "ja-JP"), RequestPriority.VISIBLE,
        )!!
        assertTrue(resolver.tryIsrcFallback(request))
        awaitMain { resolver.lockedIsrcFallbackRunning == 0 }
        assertEquals(CatalogResult.Failed, resolver.catalogMisses.get(request.requestKey, account))
        assertFalse(resolver.accountRegionLookupBackedOff("42"))
        assertNull(store.accountMetadata("42")?.isrc)
    }

    private fun createResolver(
        application: Application = RuntimeEnvironment.getApplication(),
        store: AppleMetadataOverrideStore? = null,
        hookResolver: AppleMusicHookResolver? = null,
        onPersistentCacheWarm: (Int) -> Unit = {},
    ): AppleInternalCatalogResolver {
        val classLoader = application.classLoader
        return AppleInternalCatalogResolver(
            context = application,
            classLoader = classLoader,
            hookResolver = hookResolver ?: AppleMusicHookResolver(appleMusicVersion(), classLoader),
            mainHandler = Handler(Looper.getMainLooper()),
            cacheNamespace = "t" + resolverSequence.incrementAndGet(),
            accountMetadata = { id -> store?.accountMetadata(id) },
            recordAccountMetadata = { id, account -> store?.record(id, SONG, account) },
            onPersistentCacheWarm = onPersistentCacheWarm,
        )
    }

    private fun stubSongCatalog(
        resolver: AppleInternalCatalogResolver,
        respond: (CatalogRequestLocalization, Map<String, String>) -> List<ResolutionFakeEntity>?,
    ) {
        val api = ResolutionFakeCatalog(respond)
        resolver.catalogAccess = CatalogAccess(
            api,
            api.javaClass.getDeclaredMethod("query", String::class.java, Map::class.java, Continuation::class.java)
                .apply { isAccessible = true },
            Continuation::class.java,
            EmptyCoroutineContext,
        )
    }

    private fun catalogSong(id: String, alias: Alias, isrc: String? = null) = ResolutionFakeEntity(
        "songs", ResolutionFakeAttributes(
            name = alias.title, artistName = alias.artist, albumName = alias.album, isrc = isrc, durationMillis = 200_000L,
        ), idValue = id,
    )

    private fun appleMusicVersion() = AppleMusicVersion("7.0.0", 1614L)

    private fun holderHookResolver(
        application: Application,
        storefront: String?,
        holderLookups: AtomicInteger? = null,
    ): AppleMusicHookResolver {
        ResolutionFakeHolder.setStorefront(storefront)
        return AppleMusicHookResolver(appleMusicVersion(), classLookup = { name ->
            if (name == HOLDER_CLASS_NAME) {
                holderLookups?.incrementAndGet()
                ResolutionFakeHolder::class.java
            } else {
                Class.forName(name, true, application.classLoader)
            }
        })
    }

    private fun createRuntime(
        application: Application,
        hookResolver: AppleMusicHookResolver,
        classLoader: ClassLoader = application.classLoader,
    ): AppleMusicProviderRuntime {
        val runtime = AppleMusicProviderRuntime(ResolutionXposedModule(), classLoader)
        runtime.attach(application, hookResolver)
        if (classLoader !== application.classLoader) {
            val field = AppleMusicProviderRuntime::class.java.getDeclaredField("classLoader")
            field.isAccessible = true
            field.set(runtime, classLoader)
        }
        return runtime
    }

    private fun unusedSymbols(): TargetSymbolResolver = object : TargetSymbolResolver {
        override fun <T : Any> resolve(symbol: TargetSymbolKey<T>): TargetResolution<T> =
            error("unexpected symbol resolution: " + symbol.id)
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitMain(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("condition not met within " + timeoutMs + "ms", condition())
    }

    private fun drainCacheExecutor(cache: AppleLocalizedMetadataCache) {
        val field = AppleLocalizedMetadataCache::class.java.getDeclaredField("executor")
        field.isAccessible = true
        val executor = field.get(cache) as java.util.concurrent.ExecutorService
        executor.submit { }.get(5, TimeUnit.SECONDS)
    }

    private fun awaitPersistentWarm(resolver: AppleInternalCatalogResolver, selection: Int) {
        drainCacheExecutor(resolver.persistentLocalizedCache)
        readPrivateField<java.util.concurrent.ExecutorService>(resolver.persistentOriginalCache, "warmExecutor")
            .submit { }.get(5, TimeUnit.SECONDS)
        awaitMain {
            resolver.warmedSelections.contains(selection) &&
                readPrivateField<Boolean>(resolver.persistentOriginalCache, "warmed")
        }
        idleMain()
    }

    private fun <T> withDefaultLocale(locale: Locale, block: () -> T): T {
        val previous = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            return block()
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> readPrivateField(target: Any, name: String): T {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target) as T
    }

    private fun writePrivateField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    @Test
    fun librarySongsAcceptOnlyVerifiedCatalogIdAndIgnoreLocalFields() {
        val application = RuntimeEnvironment.getApplication()
        val records = mutableListOf<Triple<String, LocalizedEntityType, AccountMetadata>>()
        val runtime = createRuntime(application, holderHookResolver(application, "us"))
        val mediaApi = AppleMediaApiMetadataCoordinator(runtime) { id, type, account ->
            records += Triple(id, type, account)
        }
        val attributes = ResolutionFakeAttributes(
            catalogId = "4242", name = "Library Song", shortName = "Short", artistName = "Artist",
            albumName = "Album", genres = listOf("J-Pop"), isrc = "JPABC2400001",
            durationMillis = 180_000L, contentRating = "explicit",
        )
        val entity = ResolutionFakeEntity(
            typeName = "library-songs", attributes = attributes, idValue = "9901",
            hrefValue = "/v1/catalog/us/songs/9901",
        )
        assertEquals("4242", mediaApi.associate(entity))
        assertEquals("4242", mediaApi.associate(entity))
        assertEquals("4242", mediaApi.attributesId(attributes))
        assertEquals(1, records.size)
        val (id, type, account) = records.single()
        assertEquals("4242", id)
        assertEquals(SONG, type)
        assertEquals("Library Song", account.title)
        assertEquals("Artist", account.artist)
        assertEquals("Album", account.album)
        assertEquals(listOf("J-Pop"), account.genres)
        assertEquals("JPABC2400001", account.isrc)
        assertEquals(180_000L, account.durationMillis)
        assertEquals("songs", account.trackType)
        assertEquals(true, account.explicit)

        val noCatalogAttributes = ResolutionFakeEntity(
            typeName = "library-songs",
            attributes = ResolutionFakeAttributes(catalogId = null, name = "Local", artistName = "Artist", albumName = "Album"),
            idValue = "9901", hrefValue = "/v1/catalog/us/songs/9901",
        )
        assertNull(mediaApi.associate(noCatalogAttributes))
        val zeroCatalog = ResolutionFakeEntity(
            typeName = "library-songs",
            attributes = ResolutionFakeAttributes(catalogId = "0", name = "Local", artistName = "Artist", albumName = "Album"),
            idValue = "9901",
        )
        assertNull(mediaApi.associate(zeroCatalog))
        val nonNumericCatalog = ResolutionFakeEntity(
            typeName = "library-songs",
            attributes = ResolutionFakeAttributes(catalogId = "local", name = "Local", artistName = "Artist", albumName = "Album"),
            idValue = "9901",
        )
        assertNull(mediaApi.associate(nonNumericCatalog))
        assertEquals(1, records.size)
    }

    @Test
    fun catalogEntitiesUseAttributesOrVerifiedHrefAndRecordSingleCatalogRelationships() {
        val application = RuntimeEnvironment.getApplication()
        val records = mutableListOf<Triple<String, LocalizedEntityType, AccountMetadata>>()
        val runtime = createRuntime(application, holderHookResolver(application, "us"))
        val mediaApi = AppleMediaApiMetadataCoordinator(runtime) { id, type, account ->
            records += Triple(id, type, account)
        }
        val albumRef = object {
            fun getType(): String = "albums"
            fun getId(): String = "777"
        }
        val albumContainer = object {
            fun getEntities(): Array<Any> = arrayOf(albumRef)
        }
        val artistRef = ResolutionFakeEntity("artists", null, idValue = "888")
        val artistContainer = object {
            fun getEntities(): Array<Any> = arrayOf(artistRef)
        }
        val songAttributes = ResolutionFakeAttributes(
            catalogId = null, name = "Catalog Song", artistName = "Artist", albumName = "Album",
            genres = emptyList(), genreName = "Pop",
        )
        val song = ResolutionFakeEntity(
            typeName = "songs", attributes = songAttributes, idValue = "555",
            hrefValue = "/v1/catalog/us/songs/555?l=en-US",
            relationshipsValue = mapOf("albums" to albumContainer, "artists" to artistContainer),
        )
        assertEquals("555", mediaApi.associate(song))
        assertEquals(1, records.size)
        val (id, type, account) = records.single()
        assertEquals("555", id)
        assertEquals(SONG, type)
        assertEquals("777", account.albumCatalogId)
        assertEquals("888", account.artistCatalogId)
        assertEquals(listOf("Pop"), account.genres)

        assertNull(mediaApi.associate(ResolutionFakeEntity("songs", ResolutionFakeAttributes(catalogId = null), idValue = "555", hrefValue = "/v1/catalog/us/songs/556")))
        assertNull(mediaApi.associate(ResolutionFakeEntity("songs", ResolutionFakeAttributes(catalogId = null), idValue = "555", hrefValue = "/v1/catalog/us/albums/555")))
        assertNull(mediaApi.associate(ResolutionFakeEntity("songs", ResolutionFakeAttributes(catalogId = null), idValue = "555")))
        assertNull(mediaApi.associate(ResolutionFakeEntity("albums", ResolutionFakeAttributes(catalogId = null), idValue = "555", hrefValue = "/v1/catalog/us/albums/0")))

        val twoAlbums = object {
            fun getEntities(): Array<Any> = arrayOf(albumRef, albumRef)
        }
        val twoArtists = object {
            fun getEntities(): Array<Any> = arrayOf(artistRef, ResolutionFakeEntity("artists", null, idValue = "889"))
        }
        val multi = ResolutionFakeEntity(
            typeName = "songs", attributes = ResolutionFakeAttributes(catalogId = "556"), idValue = "556",
            hrefValue = "/v1/catalog/us/songs/556", relationshipsValue = mapOf("albums" to twoAlbums, "artists" to twoArtists),
        )
        assertEquals("556", mediaApi.associate(multi))
        assertNull(records.last().third.albumCatalogId)
        assertNull(records.last().third.artistCatalogId)
        val album = ResolutionFakeEntity(
            "albums", ResolutionFakeAttributes(catalogId = "777"), relationshipsValue = mapOf("artists" to artistContainer),
        )
        assertEquals("777", mediaApi.associate(album))
        assertEquals("888", records.last().third.artistCatalogId)
    }

    @Test
    fun libraryAlbumAndNativeModelsRejectLocalPersistentIdsAsCatalogKeys() {
        val application = RuntimeEnvironment.getApplication()
        val classLoader = ResolutionMappingClassLoader(
            application.classLoader,
            mapOf("com.apple.android.music.mediaapi.models.LibraryAlbum" to ResolutionFakeLibraryAlbum::class.java),
        )
        val records = mutableListOf<Triple<String, LocalizedEntityType, AccountMetadata>>()
        val runtime = createRuntime(application, holderHookResolver(application, "us"), classLoader)
        val mediaApi = AppleMediaApiMetadataCoordinator(runtime) { id, type, account ->
            records += Triple(id, type, account)
        }
        val albumAttributes = ResolutionFakeAttributes(
            catalogId = null, name = "Local Album", artistName = "Album Artist", albumName = "Local Album",
            genres = emptyList(), genreName = "Pop",
        )
        val libraryAlbum = ResolutionFakeLibraryAlbum(
            typeName = "library-albums", attributes = albumAttributes,
            catalogIdValue = "8800", persistentIdValue = "1234",
        )
        assertEquals("8800", mediaApi.associate(libraryAlbum))
        assertEquals(1, records.size)
        val (id, type, account) = records.single()
        assertEquals("8800", id)
        assertEquals(ALBUM, type)
        assertEquals("Local Album", account.title)
        assertEquals("Album Artist", account.artist)
        assertEquals(listOf("Pop"), account.genres)
        assertEquals("albums", account.trackType)

        assertNull(mediaApi.associate(ResolutionFakeLibraryAlbum(
            typeName = "library-albums",
            attributes = ResolutionFakeAttributes(catalogId = null, name = "Local Only", artistName = "A", albumName = "B"),
            catalogIdValue = "1234", persistentIdValue = "1234",
        )))
        assertNull(mediaApi.associate(ResolutionFakeLibraryAlbum(
            typeName = "library-albums",
            attributes = ResolutionFakeAttributes(catalogId = null, name = "Zero", artistName = "A", albumName = "B"),
            catalogIdValue = "0", persistentIdValue = "1234",
        )))
        assertNull(mediaApi.associate(ResolutionFakeLibraryAlbum(
            typeName = "library-albums",
            attributes = ResolutionFakeAttributes(catalogId = null, name = "Non numeric", artistName = "A", albumName = "B"),
            catalogIdValue = "local-1234", persistentIdValue = "0",
        )))
        assertEquals(1, records.size)

        val contentRecords = mutableListOf<Triple<String, LocalizedEntityType, AccountMetadata>>()
        val contentRuntime = createRuntime(application, holderHookResolver(application, "us"))
        val contentMediaApi = AppleMediaApiMetadataCoordinator(contentRuntime) { entityId, entityType, value ->
            contentRecords += Triple(entityId, entityType, value)
        }
        val aliases = mutableMapOf<String, Alias>()
        val hooks = AppleContentItemMetadataHooks(
            contentRuntime, unusedSymbols(), contentMediaApi,
            record = { entityId, entityType, value -> contentRecords += Triple(entityId, entityType, value) },
            effectiveAlias = aliases::get,
            onRead = { _, _ -> },
        )
        val nativeAlbum = NativeAlbum(
            title = "原生专辑", artistName = "原生艺人", id = "500", persistentId = "999", genreName = "J-Pop",
        )
        hooks.associateNativeAlbum(nativeAlbum)
        assertEquals("500", contentRecords.last().first)
        assertEquals(ALBUM, contentRecords.last().second)
        assertEquals("原生专辑", contentRecords.last().third.title)
        assertEquals("原生艺人", contentRecords.last().third.artist)
        assertEquals(listOf("J-Pop"), contentRecords.last().third.genres)
        assertEquals("albums", contentRecords.last().third.trackType)
        aliases["500"] = Alias("修正专辑", "修正艺人", "ja-JP", "修正专辑")
        assertEquals("修正专辑", hooks.modelTitle(nativeAlbum, "原生专辑"))
        assertEquals("原生专辑", AppleMediaApiAttributeSnapshots.readOriginal { hooks.modelTitle(nativeAlbum, "原生专辑") })

        val beforeLocalAlbum = contentRecords.size
        val localNativeAlbum = NativeAlbum(title = "本地专辑", artistName = "A", id = "999", persistentId = "999", genreName = "Pop")
        hooks.associateNativeAlbum(localNativeAlbum)
        assertEquals(beforeLocalAlbum, contentRecords.size)
        assertEquals("本地专辑", hooks.modelTitle(localNativeAlbum, "本地专辑"))
        hooks.associateNativeAlbum(NativeAlbum(title = "无效专辑", artistName = "A", id = "0", persistentId = "0", genreName = "Pop"))
        hooks.associateNativeAlbum(NativeAlbum(title = "无效字母专辑", artistName = "A", id = "abc", persistentId = "7", genreName = "Pop"))
        assertEquals(beforeLocalAlbum, contentRecords.size)

        val nativeSong = NativeSong(
            title = "原生歌曲", artist = "原生歌手", album = "原生专辑", catalogId = "700",
            durationSeconds = 123L, queueId = 8L, collectionId = "800",
        )
        hooks.associateNativeSong(nativeSong)
        assertEquals("700", contentRecords.last().first)
        assertEquals(SONG, contentRecords.last().second)
        assertEquals("原生歌曲", contentRecords.last().third.title)
        assertEquals("原生歌手", contentRecords.last().third.artist)
        assertEquals("原生专辑", contentRecords.last().third.album)
        assertEquals(123_000L, contentRecords.last().third.durationMillis)
        assertEquals("800", contentRecords.last().third.albumCatalogId)
        assertEquals("songs", contentRecords.last().third.trackType)
        aliases["700"] = Alias("修正歌曲", "修正歌手", "ja-JP", "修正专辑")
        assertEquals("修正歌曲", hooks.modelTitle(nativeSong, "原生歌曲"))

        val knownAlbumSong = NativeSong(
            title = "专辑歌曲", artist = "原生歌手", album = "原生专辑", catalogId = "702",
            durationSeconds = 123L, queueId = 10L, collectionId = "500",
        )
        hooks.associateNativeSong(knownAlbumSong)
        assertEquals(listOf("J-Pop"), contentRecords.last().third.genres)

        val lateAlbumSong = NativeSong(
            title = "后到专辑歌曲", artist = "原生歌手", album = "后到专辑", catalogId = "703",
            durationSeconds = 123L, queueId = 11L, collectionId = "501",
        )
        hooks.associateNativeSong(lateAlbumSong)
        assertEquals(emptyList<String>(), contentRecords.last().third.genres)
        hooks.associateNativeAlbum(NativeAlbum(
            title = "后到专辑", artistName = "原生歌手", id = "501", persistentId = "998", genreName = "Mandopop",
        ))
        assertEquals("703", contentRecords.last().first)
        assertEquals(SONG, contentRecords.last().second)
        assertEquals(listOf("Mandopop"), contentRecords.last().third.genres)

        val inheritedStore = AppleMetadataOverrideStore()
        inheritedStore.record("704", SONG, AccountMetadata("继承歌曲", "歌手", "专辑", albumCatalogId = "502", trackType = "songs"))
        inheritedStore.record("502", ALBUM, AccountMetadata("专辑", "歌手", genres = listOf("K-Pop"), trackType = "albums"))
        assertEquals(listOf("K-Pop"), inheritedStore.accountMetadata("704")?.genres)

        val beforeLocalSong = contentRecords.size
        val localSong = NativeSong(title = "本地歌曲", artist = "A", album = "B", catalogId = null, durationSeconds = 1, queueId = 1)
        hooks.associateNativeSong(localSong)
        hooks.associateNativeSong(NativeSong(title = "零歌曲", artist = "A", album = "B", catalogId = "0", durationSeconds = 1, queueId = 1))
        hooks.associateNativeSong(MediaApiSong())
        assertEquals(beforeLocalSong, contentRecords.size)
        assertEquals("本地歌曲", hooks.modelTitle(localSong, "本地歌曲"))
    }

    @Test
    fun playbackNavigationMapsArtistAndAlbumRowsAndRestoresOriginalTextWhenClosed() {
        val application = RuntimeEnvironment.getApplication()
        val runtime = createRuntime(application, holderHookResolver(application, "us"))
        val records = mutableListOf<Triple<String, LocalizedEntityType, AccountMetadata>>()
        var aliasActive = true
        var activeAlias: Alias? = Alias("译名", "艺人之译", "zh-Hans-CN", "专辑之译")
        val hooks = AppleContentItemMetadataHooks(
            runtime, unusedSymbols(),
            AppleMediaApiMetadataCoordinator(runtime) { id, type, account -> records += Triple(id, type, account) },
            record = { id, type, account -> records += Triple(id, type, account) },
            effectiveAlias = { id -> if (aliasActive && id == "700") activeAlias else null },
            onRead = { _, _ -> },
        )
        val song = NativeSong(title = "原题", artist = "原艺人", album = "原专辑", catalogId = "700", durationSeconds = 100, queueId = 8)
        hooks.associateNativeSong(song)
        val currentKey: () -> PlaybackMetadataKey? = { PlaybackMetadataKey("700", 8L) }
        assertTrue(hooks.beginTitleNavigation(song, currentKey))
        val artistRow = Any()
        val albumRow = Any()
        hooks.recordNavigationRow(artistRow, true)
        hooks.recordNavigationRow(albumRow, false)
        assertEquals("艺人之译", hooks.modelTitle(artistRow, "原艺人"))
        assertEquals("专辑之译", hooks.modelTitle(albumRow, "原专辑"))
        assertEquals("译名", hooks.modelTitle(song, "原题"))

        hooks.endTitleNavigation()
        val afterCloseRow = Any()
        hooks.recordNavigationRow(afterCloseRow, true)
        assertEquals("原艺人", hooks.modelTitle(afterCloseRow, "原艺人"))
        assertFalse(hooks.beginTitleNavigation(NativeSong(catalogId = "700", queueId = 9), currentKey))
        assertFalse(hooks.beginTitleNavigation(NativeSong(catalogId = "701", queueId = 8), currentKey))
        assertFalse(hooks.beginTitleNavigation(song) { null })

        aliasActive = false
        assertEquals("原艺人", hooks.modelTitle(artistRow, "原艺人"))
        assertEquals("原专辑", hooks.modelTitle(albumRow, "原专辑"))
        assertEquals("原题", hooks.modelTitle(song, "原题"))
        aliasActive = true
        assertEquals("原艺人", AppleMediaApiAttributeSnapshots.readOriginal { hooks.modelTitle(artistRow, "原艺人") })
        assertEquals("译名", hooks.displayText("700", "原题", Alias::title))
        assertEquals("原文", hooks.displayText(null, "原文", Alias::title))
        activeAlias = activeAlias?.copy(artist = " ")
        assertEquals("原艺人", hooks.displayText("700", "原艺人", Alias::artist))
    }

    private fun publishSymbols(method: Method): TargetSymbolResolver = object : TargetSymbolResolver {
        override fun <T : Any> resolve(symbol: TargetSymbolKey<T>): TargetResolution<T> {
            if (symbol === AppleMusicSymbols.PlayerMetadataPublishMethod) {
                @Suppress("UNCHECKED_CAST")
                return TargetResolution.Found(symbol.id, method as T, SymbolMatch.VERSION_PROFILE, "test")
            }
            error("unexpected symbol resolution: " + symbol.id)
        }
    }

    private fun playbackTarget(): AppleMusicHookTarget = AppleMusicHookTarget(
        className = "ResolutionPlayback",
        runtimeMemberNames = mapOf(
            PLAYBACK_PLAYER_CURRENT_ITEM_METHOD to "getCurrentItem",
            PLAYBACK_QUEUE_ITEM_ITEM_METHOD to "getItem",
            PLAYBACK_QUEUE_ITEM_ID_METHOD to "getPlaybackQueueId",
            PLAYBACK_MEDIA_ITEM_TYPE_METHOD to "getType",
            PLAYBACK_MEDIA_ITEM_SUBSCRIPTION_STORE_ID_METHOD to "getSubscriptionStoreId",
            PLAYBACK_MEDIA_ITEM_TITLE_METHOD to "getTitle",
            PLAYBACK_MEDIA_ITEM_ARTIST_NAME_METHOD to "getArtistName",
            PLAYBACK_MEDIA_ITEM_GENRE_NAME_METHOD to "getGenreName",
            PLAYBACK_MEDIA_ITEM_DURATION_METHOD to "getDuration",
        ),
    )

    private fun media3Metadata(
        mediaId: String?,
        queueId: Long = 7L,
        persistentId: Long = 99L,
        mediaType: Int = 1,
        title: String = "原始标题",
        artist: String = "原始艺人",
        album: String = "原始专辑",
    ): ResolutionFakeMedia3Metadata {
        val metadata = ResolutionFakeMedia3Metadata(ResolutionFakeMedia3Metadata.Builder())
        metadata.a = title
        metadata.b = artist
        metadata.c = album
        metadata.J = Bundle().apply {
            putInt(AppleMedia3MetadataCoordinator.MEDIA_ITEM_TYPE, mediaType)
            if (mediaId != null) putString(Constants.APPLE_MEDIA3_METADATA_ID_KEY, mediaId)
            putLong(AppleMedia3MetadataCoordinator.PERSISTENT_ID, persistentId)
            putLong(AppleMedia3MetadataCoordinator.ITEM_QUEUE_ID, queueId)
        }
        return metadata
    }

    private fun resolutionQueue(
        catalogId: String?,
        queueId: Long,
        title: String = "原歌",
    ): PlayerQueueItem = object : PlayerQueueItem {
        override fun getPlaybackQueueId(): Long = queueId
        override fun getItem(): PlayerMediaItem = object : PlayerMediaItem {
            override fun getGenreName(): String? = "Pop"
            override fun getDuration(): Long = 180_000L
            override fun getTitle(): String = title
            override fun getSubscriptionStoreId(): String? = catalogId
            override fun getPersistentId(): Long = 123L
            override fun getArtistName(): String = "原艺人"
        }
    }

    private fun createMetadataRuntime(
        application: Application,
        holderLookups: AtomicInteger,
        storefront: String = "us",
        libraryGenreIndex: AppleLibraryGenreIndex? = null,
    ): HleMetadataRuntime {
        val profile = AppleMusicHostProfiles.all.first { it.versionCode == 1614L }
        val runtime = if (libraryGenreIndex == null) {
            HleMetadataRuntime(
                module = ResolutionXposedModule(),
                application = application,
                classLoader = application.classLoader,
                profile = profile,
                symbols = unusedSymbols(),
            )
        } else {
            HleMetadataRuntime(
                module = ResolutionXposedModule(),
                application = application,
                classLoader = application.classLoader,
                profile = profile,
                symbols = unusedSymbols(),
                libraryGenreIndex = libraryGenreIndex,
            )
        }
        writePrivateField(runtime, "hookResolver", holderHookResolver(application, storefront, holderLookups))
        return runtime
    }

    @Test
    fun libraryGenreIndexBackfillsAndRefreshesSurface() {
        val application = RuntimeEnvironment.getApplication()
        val path = application.getDatabasePath("MediaLibrary.sqlitedb").apply {
            parentFile?.mkdirs()
            delete()
        }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE item (item_pid INTEGER PRIMARY KEY, genre_id INTEGER)")
            db.execSQL("CREATE TABLE item_store (item_pid INTEGER, subscription_store_item_id INTEGER)")
            db.execSQL("CREATE TABLE genre (genre_id INTEGER PRIMARY KEY, genre TEXT)")
            db.execSQL("INSERT INTO genre (genre_id, genre) VALUES (1, 'Mandopop')")
            db.execSQL("INSERT INTO item (item_pid, genre_id) VALUES (1, 1)")
            db.execSQL("INSERT INTO item_store (item_pid, subscription_store_item_id) VALUES (1, 424242)")
        }
        var loadTask: Runnable? = null
        val index = AppleLibraryGenreIndex(path, Executor { task -> loadTask = task })
        val runtime = createMetadataRuntime(application, AtomicInteger(), libraryGenreIndex = index)
        runtime.setMode(ORIGINAL_HYPER)
        val resolution = readPrivateField<AppleInAppMetadataResolutionCoordinator>(runtime, "resolution")
        awaitPersistentWarm(resolution.catalogResolver, ORIGINAL_HYPER.contentUiLanguageSelection)
        val store = readPrivateField<AppleMetadataOverrideStore>(runtime, "metadataStore")
        store.record("424242", SONG, AccountMetadata("歌", "Artist", "Album", trackType = "songs"))
        assertTrue(store.accountMetadata("424242")?.genres.isNullOrEmpty())
        var refreshes = 0
        val subscription = PlaybackManager.observeCatalogMetadata({ it() }, { true }) { refreshes++ }
        try {
            checkNotNull(loadTask).run()
            idleMain()
            assertEquals(listOf("Mandopop"), store.accountMetadata("424242")?.genres)
            assertEquals(1, refreshes)
            assertEquals(
                "zh-Hans-CN",
                resolution.catalogResolver.originalRegionalLanguage(
                    AccountMetadata("Other", "Artist", "Album", genres = listOf("Rock"), trackType = "songs"),
                ),
            )
        } finally {
            subscription.close()
        }
    }

    @Test
    fun keyFromExtrasRequiresValidatedSongIdAndQueueIdentity() {
        val base = Bundle().apply {
            putInt(AppleMedia3MetadataCoordinator.MEDIA_ITEM_TYPE, 1)
            putString(Constants.APPLE_MEDIA3_METADATA_ID_KEY, "42")
            putLong(AppleMedia3MetadataCoordinator.PERSISTENT_ID, 99L)
            putLong(AppleMedia3MetadataCoordinator.ITEM_QUEUE_ID, 7L)
        }
        assertEquals(PlaybackMetadataKey("42", 7L), AppleMedia3MetadataCoordinator.keyFromExtras(base))
        assertEquals(
            PlaybackMetadataKey("42", 7L),
            AppleMedia3MetadataCoordinator.keyFromExtras(Bundle(base).apply {
                putString(Constants.APPLE_MEDIA3_METADATA_ID_KEY, " 42 ")
                putLong(AppleMedia3MetadataCoordinator.PERSISTENT_ID, 0L)
            }),
        )
        assertNull(AppleMedia3MetadataCoordinator.keyFromExtras(Bundle(base).apply { putInt(AppleMedia3MetadataCoordinator.MEDIA_ITEM_TYPE, 2) }))
        assertNull(AppleMedia3MetadataCoordinator.keyFromExtras(Bundle(base).apply { remove(Constants.APPLE_MEDIA3_METADATA_ID_KEY) }))
        assertNull(AppleMedia3MetadataCoordinator.keyFromExtras(Bundle(base).apply { putString(Constants.APPLE_MEDIA3_METADATA_ID_KEY, "0") }))
        assertNull(AppleMedia3MetadataCoordinator.keyFromExtras(Bundle(base).apply { putString(Constants.APPLE_MEDIA3_METADATA_ID_KEY, "42a") }))
        assertNull(AppleMedia3MetadataCoordinator.keyFromExtras(Bundle(base).apply { putString(Constants.APPLE_MEDIA3_METADATA_ID_KEY, "99") }))
        assertNull(AppleMedia3MetadataCoordinator.keyFromExtras(Bundle(base).apply { putLong(AppleMedia3MetadataCoordinator.ITEM_QUEUE_ID, 0L) }))
    }

    @Test
    fun coldStartAcceptsVerifiedExpandedAndMiniPublicationsThenAlignsToLiveKey() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val playback = ApplePlaybackMetadataCoordinator(store) { }
        playback.attach(playbackTarget())
        val runtime = createRuntime(application, AppleMusicHookResolver(appleMusicVersion(), application.classLoader))
        val receiver = ResolutionPublishReceiver()
        val publishMethod = ResolutionPublishReceiver::class.java
            .getDeclaredMethod("publish", ResolutionFakeMedia3Metadata::class.java).apply { isAccessible = true }
        val miniMethod = ResolutionPublishReceiver::class.java
            .getDeclaredMethod("publishMini", ResolutionFakeMedia3Metadata::class.java).apply { isAccessible = true }
        val aliases = mutableMapOf<String, Alias>()
        val requests = mutableListOf<String>()
        val recorded = mutableListOf<Pair<String, AccountMetadata>>()
        val coordinator = AppleMedia3MetadataCoordinator(
            runtime, publishSymbols(publishMethod), playback, aliases::get, { requests += it },
        ) { id, account -> recorded += id to account }

        val rawA = media3Metadata("42", queueId = 7L, title = "原始A", artist = "艺人A", album = "专辑A")
        val rawB = media3Metadata("43", queueId = 9L, title = "原始B", artist = "艺人B", album = "专辑B")
        assertEquals(PlaybackMetadataKey("42", 7L), coordinator.key(rawA))
        assertNull(coordinator.key(Any()))
        assertEquals("原始A", coordinator.rawText(rawA).title)
        assertNull(playback.currentKey())

        assertNull(coordinator.rewritePublication(publishMethod, receiver, rawA))
        assertNull(coordinator.rewritePublication(miniMethod, receiver, rawB))
        assertEquals(listOf("42", "43"), requests)
        assertEquals(2, recorded.size)
        assertEquals("42", recorded[0].first)
        assertEquals("原始A", recorded[0].second.title)
        assertEquals("43", recorded[1].first)

        aliases["43"] = Alias("修正B", "艺人B译", "ja-JP", "专辑B译")
        coordinator.refresh()
        idleMain()
        assertTrue(receiver.published.isEmpty())
        assertEquals(1, receiver.miniPublished.size)
        assertSame(rawB, receiver.miniPublished.single())

        val rewrittenB = coordinator.rewritePublication(miniMethod, receiver, rawB) as ResolutionFakeMedia3Metadata?
        assertEquals("修正B", rewrittenB?.a?.toString())
        assertEquals("艺人B译", rewrittenB?.b?.toString())
        assertEquals("专辑B译", rewrittenB?.c?.toString())
        assertEquals("原始B", rawB.a.toString())
        assertEquals("43", rewrittenB?.J?.getString(Constants.APPLE_MEDIA3_METADATA_ID_KEY))
        assertEquals(listOf("42", "43"), requests)
        assertEquals(3, recorded.size)
        coordinator.refresh()
        idleMain()
        assertEquals(1, receiver.miniPublished.size)

        val player = ResolutionMutablePlayer().apply { current = resolutionQueue("42", 7L) }
        playback.onPlayerCallback(player, true)
        assertEquals(PlaybackMetadataKey("42", 7L), playback.currentKey())
        aliases["42"] = Alias("修正A", "艺人A译", "zh-Hans-CN", "专辑A译")
        coordinator.refresh()
        idleMain()
        assertEquals(1, receiver.published.size)
        assertSame(rawA, receiver.published.single())
        assertEquals(1, receiver.miniPublished.size)
        coordinator.refresh("43")
        idleMain()
        assertEquals(1, receiver.miniPublished.size)

        assertNull(coordinator.rewritePublication(miniMethod, receiver, rawB))
        assertEquals(listOf("42", "43"), requests)
        assertEquals(3, recorded.size)
        assertEquals(1, receiver.miniPublished.size)

        val rewrittenA = coordinator.rewritePublication(publishMethod, receiver, rawA) as ResolutionFakeMedia3Metadata?
        assertEquals("修正A", rewrittenA?.a?.toString())
        assertEquals("艺人A译", rewrittenA?.b?.toString())
        assertEquals("专辑A译", rewrittenA?.c?.toString())
        assertEquals("原始A", rawA.a.toString())
        assertEquals(3, recorded.size)
        coordinator.refresh()
        idleMain()
        assertEquals(1, receiver.published.size)
    }

    @Test
    fun invalidPublicationKeyAndMiniRemovalForgetOnlyTheMatchingPublication() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val playback = ApplePlaybackMetadataCoordinator(store) { }
        playback.attach(playbackTarget())
        val runtime = createRuntime(application, AppleMusicHookResolver(appleMusicVersion(), application.classLoader))
        val receiver = ResolutionPublishReceiver()
        val publishMethod = ResolutionPublishReceiver::class.java
            .getDeclaredMethod("publish", ResolutionFakeMedia3Metadata::class.java).apply { isAccessible = true }
        val miniMethod = ResolutionPublishReceiver::class.java
            .getDeclaredMethod("publishMini", ResolutionFakeMedia3Metadata::class.java).apply { isAccessible = true }
        val aliases = mutableMapOf<String, Alias>()
        val coordinator = AppleMedia3MetadataCoordinator(
            runtime, publishSymbols(publishMethod), playback, aliases::get, {},
        ) { _, _ -> }

        val rawA = media3Metadata("42", queueId = 7L)
        coordinator.rewritePublication(publishMethod, receiver, rawA)
        assertNull(coordinator.rewritePublication(publishMethod, receiver, media3Metadata("42", queueId = 7L, mediaType = 2)))
        aliases["42"] = Alias("标题A", "艺A", "ja-JP", "专A")
        coordinator.refresh()
        idleMain()
        assertTrue(receiver.published.isEmpty())

        val rawB = media3Metadata("43", queueId = 9L)
        coordinator.rewritePublication(miniMethod, receiver, rawB)
        coordinator.forgetPublication(miniMethod, Any())
        aliases["43"] = Alias("标题B", "艺B", "ja-JP", "专B")
        coordinator.refresh()
        idleMain()
        assertEquals(1, receiver.miniPublished.size)
        coordinator.forgetPublication(miniMethod, receiver)
        aliases["43"] = Alias("标题B2", "艺B2", "ja-JP", "专B2")
        coordinator.refresh()
        idleMain()
        assertEquals(1, receiver.miniPublished.size)
    }

    @Test
    fun mainPlayerRebindRefreshesEveryLiveListenerAndForgetsRemovedInstances() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val playback = ApplePlaybackMetadataCoordinator(store) { }
        playback.attach(playbackTarget())
        val runtime = createRuntime(application, AppleMusicHookResolver(appleMusicVersion(), application.classLoader))
        val mainMethod = ResolutionPublishReceiver::class.java
            .getDeclaredMethod("publishMain", ResolutionFakeMedia3Metadata::class.java).apply { isAccessible = true }
        val aliases = mutableMapOf<String, Alias>()
        val coordinator = AppleMedia3MetadataCoordinator(
            runtime, publishSymbols(mainMethod), playback, aliases::get, {},
        ) { _, _ -> }
        val raw = media3Metadata("42", queueId = 7L, title = "Yukikoi", artist = "MIREI", album = "Album")
        val first = ResolutionPublishReceiver()
        val second = ResolutionPublishReceiver()

        assertNull(coordinator.rewritePublication(mainMethod, first, raw))
        assertNull(coordinator.rewritePublication(mainMethod, second, raw))
        aliases["42"] = Alias("ユキコイ", "當山 みれい", "ja-JP", "アルバム")
        coordinator.refresh()
        idleMain()
        assertSame(raw, first.mainPublished.single())
        assertSame(raw, second.mainPublished.single())

        coordinator.forgetPublication(mainMethod, first)
        aliases["42"] = Alias("ユキコイ2", "當山 みれい", "ja-JP", "アルバム2")
        coordinator.refresh()
        idleMain()
        assertEquals(1, first.mainPublished.size)
        assertEquals(2, second.mainPublished.size)

        val rebound = coordinator.rewritePublication(mainMethod, first, raw) as ResolutionFakeMedia3Metadata?
        assertEquals("ユキコイ2", rebound?.a?.toString())
        assertEquals("當山 みれい", rebound?.b?.toString())
        assertEquals("Yukikoi", raw.a.toString())

        aliases.remove("42")
        assertNull(coordinator.rewritePublication(mainMethod, first, raw))
        aliases["42"] = Alias("別名", "別艺人", "ja-JP", "別アルバム")
        coordinator.refresh()
        idleMain()
        assertEquals(2, first.mainPublished.size)
        assertEquals(3, second.mainPublished.size)

        coordinator.forgetPublication(mainMethod, second)
        aliases["42"] = Alias("別名2", "別艺人2", "ja-JP", "別アルバム2")
        coordinator.refresh()
        idleMain()
        assertEquals(3, first.mainPublished.size)
        assertEquals(3, second.mainPublished.size)
    }

    @Test
    fun publisherRewriteForwardedToMainListenerKeepsOriginalForRestore() {
        val application = RuntimeEnvironment.getApplication()
        val playback = ApplePlaybackMetadataCoordinator(AppleMetadataOverrideStore()) { }
        playback.attach(playbackTarget())
        val runtime = createRuntime(application, AppleMusicHookResolver(appleMusicVersion(), application.classLoader))
        val publishMethod = ResolutionPublishReceiver::class.java
            .getDeclaredMethod("publish", ResolutionFakeMedia3Metadata::class.java).apply { isAccessible = true }
        val mainMethod = ResolutionPublishReceiver::class.java
            .getDeclaredMethod("publishMain", ResolutionFakeMedia3Metadata::class.java).apply { isAccessible = true }
        val aliases = mutableMapOf<String, Alias>()
        val recorded = mutableListOf<AccountMetadata>()
        val coordinator = AppleMedia3MetadataCoordinator(
            runtime, publishSymbols(publishMethod), playback, aliases::get, {},
        ) { _, account -> recorded += account }
        val publisher = ResolutionPublishReceiver()
        val listener = ResolutionPublishReceiver()
        val raw = media3Metadata("42", queueId = 7L, title = "Yukikoi", artist = "MIREI", album = "Album")
        aliases["42"] = Alias("ユキコイ", "當山 みれい", "ja-JP", "アルバム")

        val publisherCopy = coordinator.rewritePublication(publishMethod, publisher, raw) as ResolutionFakeMedia3Metadata
        val listenerCopy = coordinator.rewritePublication(mainMethod, listener, publisherCopy) as ResolutionFakeMedia3Metadata
        assertEquals("ユキコイ", listenerCopy.a.toString())
        assertEquals("當山 みれい", listenerCopy.b.toString())
        assertEquals("Yukikoi", raw.a.toString())
        assertEquals(listOf("Yukikoi", "Yukikoi"), recorded.mapNotNull { it.title })

        aliases.remove("42")
        coordinator.refresh()
        idleMain()
        assertSame(raw, listener.mainPublished.single())
        assertSame(raw, coordinator.rewritePublication(mainMethod, listener, publisherCopy))
    }

    @Test
    fun originalCacheAliasPolicyRequiresCompleteUniqueNonEquivalentAndNonConflictingEvidence() {
        val weak = AccountMetadata("Raw", "Artist", "Album", trackType = "songs")
        val locale = "us" to "en-US"
        val alias = Alias("标题", "艺人", "zh-Hans-CN", "专辑")
        assertTrue(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias, weak, locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias, null, locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias.copy(album = ""), weak, locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(Alias("Raw", "Artist", "zh-Hans-CN", "Album"), weak, locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias, weak.copy(genres = listOf("J-Pop")), locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias, weak.copy(genres = listOf("J-Pop", "K-Pop")), locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias.copy(language = "en-US"), weak, locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias.copy(language = "th-TH"), weak, locale))
        assertTrue(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias.copy(language = "ja-JP"), weak, locale))
        assertTrue(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias.copy(language = "ko-KR"), weak, locale))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias, weak, "cn" to "zh-Hans-CN"))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias.copy(language = "ja-JP"), weak, "jp" to "ja-JP"))
        assertFalse(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias.copy(language = "ko-KR"), weak, "kr" to "ko-KR"))
        assertTrue(AppleMetadataResolutionEngine.originalCacheAliasUsable(alias, weak, null to "zh-Hans-CN"))
    }

    @Test
    fun artistFeedbackUsesOnlyUnambiguousCreditsAndPrefersDirectCatalogHits() {
        val changes = mutableListOf<String>()
        val store = AppleMetadataOverrideStore(onArtistChanged = { changes += it })
        val resolver = createResolver(RuntimeEnvironment.getApplication(), store)
        val artist = AccountMetadata("Solo", null, genres = listOf("Soundtrack"), trackType = "artists")
        store.record("42", ARTIST, artist)
        store.record("43", ARTIST, artist)
        fun display(id: String) = resolver.cachedLocalizedMetadata(ORIGINAL_HYPER, ARTIST, id, store.derivedArtistAlias(id))
        val song = AccountMetadata("Song", "Solo", "Album", trackType = "songs")
        val translated = Alias("歌", "艺人", "zh-Hans-CN", "专辑")
        store.record("51", SONG, song)
        store.commitSongAlias("51", translated, original = true)
        assertNull(display("42"))
        store.record("51", SONG, song.copy(artistCatalogId = "42"))
        assertEquals("艺人", display("42")?.title)
        assertNull(display("43"))
        store.record("52", ALBUM, AccountMetadata("Album", "Solo", artistCatalogId = "42"))
        store.cacheAlias("52", Alias("专辑", "艺人", "zh-Hans-CN"), original = true)
        store.record("53", SONG, song.copy(artistCatalogId = "42"))
        store.commitSongAlias("53", translated.copy(artist = "艺人 & 嘉宾"), original = true)
        assertEquals(listOf("42"), changes)
        store.commitSongAlias("53", translated.copy(artist = "另一译名"), original = true)
        assertNull(display("42"))
        assertEquals(listOf("42", "42"), changes)
        store.commitSongAlias("53", translated, original = true)
        assertEquals("艺人", display("42")?.title)
        val selection = ORIGINAL_HYPER.contentUiLanguageSelection
        resolver.localizedCache[localizedMetadataCacheKey(selection, ARTIST, "42", "zh-Hans-CN")] =
            Alias("官方名", "官方名", "zh-Hans-CN")
        assertEquals("官方名", display("42")?.title)
        resolver.localizedCache[localizedMetadataCacheKey(selection, ARTIST, "42", "ja-JP")] =
            Alias("名前", "名前", "ja-JP")
        assertNull(display("42"))
        store.record("42", ARTIST, artist.copy(genres = listOf("J-Pop")))
        assertEquals("名前", display("42")?.title)
        store.record("42", ARTIST, artist.copy(genres = listOf("K-Pop")))
        assertNull(display("42"))
        store.clearAliases()
        assertNull(store.derivedArtistAlias("42"))
    }

    @Test
    fun cachedLocalizedMetadataSyncReusesOnlyOneUsableOriginalPositiveEntry() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        val weak = AccountMetadata("Raw", "Artist", "Album", trackType = "songs")
        store.record("42", SONG, weak)
        val resolver = createResolver(application, store)
        val selection = ORIGINAL_HYPER.contentUiLanguageSelection
        val zhKey = localizedMetadataCacheKey(selection, SONG, "42", "zh-Hans-CN")
        val jaKey = localizedMetadataCacheKey(selection, SONG, "42", "ja-JP")
        val zhAlias = Alias("中文标题", "中文艺人", "zh-Hans-CN", "中文专辑")
        resolver.localizedCache[zhKey] = zhAlias
        assertEquals(zhAlias, resolver.cachedLocalizedMetadata(ORIGINAL_HYPER, SONG, "42"))
        resolver.localizedCache[zhKey] = Alias("Raw", "Artist", "zh-Hans-CN", "Album")
        assertNull(resolver.cachedLocalizedMetadata(ORIGINAL_HYPER, SONG, "42"))
        resolver.localizedCache[zhKey] = zhAlias
        resolver.localizedCache[jaKey] = Alias("日本語", "アーティスト", "ja-JP", "アルバム")
        assertNull(resolver.cachedLocalizedMetadata(ORIGINAL_HYPER, SONG, "42"))

        store.record("43", SONG, weak.copy(genres = listOf("J-Pop", "K-Pop")))
        resolver.localizedCache[localizedMetadataCacheKey(selection, SONG, "43", "zh-Hans-CN")] = zhAlias
        assertNull(resolver.cachedLocalizedMetadata(ORIGINAL_HYPER, SONG, "43"))
        store.record("44", SONG, weak)
        resolver.localizedCache[localizedMetadataCacheKey(selection, SONG, "44", "zh-Hans-CN")] = zhAlias.copy(album = "")
        assertNull(resolver.cachedLocalizedMetadata(ORIGINAL_HYPER, SONG, "44"))
        store.record("45", SONG, weak)
        resolver.localizedCache[localizedMetadataCacheKey(selection, SONG, "45", "zh-Hans-CN")] =
            Alias("中文标题", "中文艺人", "ja-JP", "中文专辑")
        assertNull(resolver.cachedLocalizedMetadata(ORIGINAL_HYPER, SONG, "45"))
        assertTrue(resolver.canUseOriginalLocalizedCache(ORIGINAL_HYPER, "42", SONG))
        assertFalse(resolver.canUseOriginalLocalizedCache(MAINLAND_CHINA, "42", SONG))
        assertFalse(resolver.canUseOriginalLocalizedCache(ORIGINAL_HYPER, "43", SONG))
        assertFalse(resolver.canUseOriginalLocalizedCache(ORIGINAL_HYPER, "42", ALBUM))
    }

    private fun plantLocalized(
        resolver: AppleInternalCatalogResolver,
        selection: Int,
        id: String,
        language: String,
        alias: Alias,
    ) {
        val key = localizedMetadataCacheKey(selection, SONG, id, language)
        resolver.persistentLocalizedCache.put(key, alias)
        drainCacheExecutor(resolver.persistentLocalizedCache)
        assertEquals(
            alias,
            resolver.persistentLocalizedCache.warmRecentBlocking(selection.toString() + ":").orEmpty()[key],
        )
    }

    @Test
    fun cachedOriginalRejectsSameLocaleOrConflict() {
        val application = RuntimeEnvironment.getApplication()
        val weak = AccountMetadata("Raw", "Artist", "Album", trackType = "songs")
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("42", SONG, weak)
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            val alias = Alias("中文标题", "中文艺人", "zh-Hans-CN", "中文专辑")
            plantLocalized(resolver, 0, "42", "zh-Hans-CN", alias)
            var result: Alias? = null
            var called = false
            resolver.resolveCachedOriginalLocalizedMetadata(ORIGINAL_HYPER, "42") {
                result = it
                called = true
            }
            awaitMain { called }
            assertEquals(alias, result)

            val storeConflict = AppleMetadataOverrideStore()
            storeConflict.record("44", SONG, weak.copy(genres = listOf("J-Pop", "K-Pop")))
            val resolverConflict = createResolver(application, storeConflict, holderHookResolver(application, "us"))
            var conflictResult: Alias? = alias
            var conflictCalled = false
            resolverConflict.resolveCachedOriginalLocalizedMetadata(ORIGINAL_HYPER, "44") {
                conflictResult = it
                conflictCalled = true
            }
            assertTrue(conflictCalled)
            assertNull(conflictResult)

            val storeMultiple = AppleMetadataOverrideStore()
            storeMultiple.record("45", SONG, weak)
            val resolverMultiple = createResolver(application, storeMultiple, holderHookResolver(application, "us"))
            plantLocalized(resolverMultiple, 0, "45", "zh-Hans-CN", alias)
            plantLocalized(resolverMultiple, 0, "45", "ja-JP", Alias("日本語", "アーティスト", "ja-JP", "アルバム"))
            var multipleResult: Alias? = alias
            var multipleCalled = false
            resolverMultiple.resolveCachedOriginalLocalizedMetadata(ORIGINAL_HYPER, "45") {
                multipleResult = it
                multipleCalled = true
            }
            awaitMain { multipleCalled }
            assertNull(multipleResult)
        }
        withDefaultLocale(Locale.forLanguageTag("zh-Hans-CN")) {
            val store = AppleMetadataOverrideStore()
            store.record("43", SONG, weak)
            val resolver = createResolver(application, store, holderHookResolver(application, "cn"))
            val alias = Alias("中文标题", "中文艺人", "zh-Hans-CN", "中文专辑")
            plantLocalized(resolver, 0, "43", "zh-Hans-CN", alias)
            var result: Alias? = alias
            var called = false
            resolver.resolveCachedOriginalLocalizedMetadata(ORIGINAL_HYPER, "43") {
                result = it
                called = true
            }
            awaitMain { called }
            assertNull(result)
        }
    }

    @Test
    fun originalCoordinatorReusesCachedAliasOffline() {
        val application = RuntimeEnvironment.getApplication()
        val weak = AccountMetadata("Raw", "Artist", "Album", trackType = "songs")
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("42", SONG, weak)
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            val alias = Alias("中文标题", "中文艺人", "zh-Hans-CN", "中文专辑")
            plantLocalized(resolver, 0, "42", "zh-Hans-CN", alias)
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, ORIGINAL_HYPER, { true }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("42"), RequestPriority.VISIBLE)
            awaitMain { resolved.contains("42") }
            assertEquals(alias, store.songAlias("42", original = true))
            assertTrue(store.hasPublishedAlias("42", original = true))
            assertTrue(resolver.localizedPending.isEmpty())
            assertTrue(resolver.localizedInFlight.isEmpty())
            assertEquals(0, AppleInternalCatalogResolver.pendingCatalogRequestCount())

            var ignored = 0
            AppleInAppMetadataResolutionCoordinator(
                resolver, store, ORIGINAL_HYPER, { true }, { ignored++ },
            ).ensureOverrides(listOf("999"), RequestPriority.VISIBLE)
            assertEquals(0, ignored)
            assertTrue(resolver.localizedPending.isEmpty())

            store.record("43", SONG, weak.copy(genres = listOf("J-Pop", "K-Pop")))
            plantLocalized(resolver, 0, "43", "zh-Hans-CN", alias)
            val conflictResolved = mutableListOf<String>()
            AppleInAppMetadataResolutionCoordinator(
                resolver, store, ORIGINAL_HYPER, { true }, { conflictResolved += it },
            ).ensureOverrides(listOf("43"), RequestPriority.VISIBLE)
            assertTrue(conflictResolved.isEmpty())
            assertNull(store.songAlias("43", original = true))
            assertTrue(resolver.localizedPending.isEmpty())
            assertEquals(0, AppleInternalCatalogResolver.pendingCatalogRequestCount())
        }
    }

    @Test
    fun switchedModeWarmsCacheWithoutPublishing() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        store.record("42", SONG, AccountMetadata("Raw", "Artist", "Album", trackType = "songs"))
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            var active = true
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, MAINLAND_CHINA, { active }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("42"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.isNotEmpty() }
            val request = resolver.localizedPending.values.single()
            active = false
            val alias = Alias("标题", "艺人", "zh-Hans-CN", "专辑")
            resolver.finishRegionalRequest(request, CatalogResult.Hit(alias), fromNetwork = true)
            assertEquals(alias, resolver.localizedCache[request.cacheKey])
            assertNull(store.songAlias("42", original = false))
            assertTrue(resolved.isEmpty())
            drainCacheExecutor(resolver.persistentLocalizedCache)
            assertEquals(
                alias,
                resolver.persistentLocalizedCache
                    .warmRecentBlocking(MAINLAND_CHINA.contentUiLanguageSelection.toString() + ":")
                    ?.get(request.cacheKey),
            )
        }
    }

    @Test
    fun finishPersistentCacheWarmPopulatesMetadataAndArtistBucketsAndNotifiesOnce() {
        val application = RuntimeEnvironment.getApplication()
        val callbacks = mutableListOf<Int>()
        val resolver = createResolver(application, onPersistentCacheWarm = { callbacks += it })
        val songKey = localizedMetadataCacheKey(1, SONG, "42", "zh-Hans-CN")
        val artistKey = AppleInternalCatalogResolver.artistCacheKey(1, "Artist", "zh-Hans-CN")
        val songAlias = Alias("标题", "艺人", "zh-Hans-CN", "专辑")
        val artistAlias = Alias("", "艺人名", "", "")
        resolver.warmingSelections.add(1)
        resolver.finishPersistentCacheWarm(1, mapOf(songKey to songAlias, artistKey to artistAlias))
        assertEquals(songAlias, resolver.localizedCache[songKey])
        assertEquals(artistAlias, resolver.localizedArtistAliasCache[artistKey])
        assertTrue(resolver.warmedSelections.contains(1))
        assertFalse(resolver.warmingSelections.contains(1))
        assertEquals(listOf(1), callbacks)
        assertEquals(artistAlias, resolver.cachedLocalizedArtist(1, listOf("Artist")))
    }

    @Test
    fun sqliteWarmCompletionRefreshesOnlyTheActiveModeSurface() {
        val application = RuntimeEnvironment.getApplication()
        val lookups = AtomicInteger()
        val runtime = createMetadataRuntime(application, lookups)
        var refreshes = 0
        val subscription = PlaybackManager.observeCatalogMetadata({ it() }, { true }) { refreshes++ }
        try {
            runtime.setMode(MAINLAND_CHINA)
            val cn = readPrivateField<AppleInAppMetadataResolutionCoordinator>(runtime, "resolution")
            awaitPersistentWarm(cn.catalogResolver, MAINLAND_CHINA.contentUiLanguageSelection)
            refreshes = 0
            val songKey = localizedMetadataCacheKey(MAINLAND_CHINA.contentUiLanguageSelection, SONG, "42", "zh-Hans-CN")
            val alias = Alias("标题", "艺人", "zh-Hans-CN", "专辑")
            cn.catalogResolver.finishPersistentCacheWarm(MAINLAND_CHINA.contentUiLanguageSelection, mapOf(songKey to alias))
            assertEquals(1, refreshes)
            assertEquals(alias, cn.catalogResolver.localizedCache[songKey])
            cn.catalogResolver.finishPersistentCacheWarm(JAPAN.contentUiLanguageSelection, emptyMap())
            assertEquals(1, refreshes)

            runtime.setMode(JAPAN)
            val jp = readPrivateField<AppleInAppMetadataResolutionCoordinator>(runtime, "resolution")
            awaitPersistentWarm(jp.catalogResolver, JAPAN.contentUiLanguageSelection)
            refreshes = 0
            jp.catalogResolver.finishPersistentCacheWarm(JAPAN.contentUiLanguageSelection, emptyMap())
            assertEquals(1, refreshes)
        } finally {
            subscription.close()
        }
    }

    @Test
    fun effectiveAliasSyncHitSkipsStorefrontLookup() {
        val application = RuntimeEnvironment.getApplication()
        withDefaultLocale(Locale.forLanguageTag("zh-Hans-CN")) {
            val lookups = AtomicInteger()
            val runtime = createMetadataRuntime(application, lookups, storefront = "cn")
            runtime.setMode(ORIGINAL_HYPER)
            val resolution = readPrivateField<AppleInAppMetadataResolutionCoordinator>(runtime, "resolution")
            val store = readPrivateField<AppleMetadataOverrideStore>(runtime, "metadataStore")
            val id = "424242"
            store.record(id, SONG, AccountMetadata("Raw Title", "Raw Artist", "Raw Album", trackType = "songs"))
            val alias = Alias("中文标题", "中文艺人", "zh-Hans-CN", "中文专辑")
            val key = localizedMetadataCacheKey(ORIGINAL_HYPER.contentUiLanguageSelection, SONG, id, "zh-Hans-CN")
            resolution.catalogResolver.localizedCache[key] = alias
            assertEquals(alias, runtime.effectiveAlias(id))
            assertEquals(0, lookups.get())
            assertEquals(alias, store.songAlias(id, original = true))
            assertFalse(store.hasPublishedAlias(id, original = true))
            assertEquals(alias, runtime.effectiveAlias(id))
            assertEquals(0, lookups.get())
            runtime.setMode(null)
            assertNull(runtime.effectiveAlias(id))
            assertNull(store.songAlias(id, original = true))
        }
    }

    @Test
    fun albumEvidenceUsesUniqueRelatedSongLanguageAndRejectsConflicts() {
        val store = AppleMetadataOverrideStore()
        store.record(
            "42", SONG,
            AccountMetadata("Song", "Artist", "Album", genres = listOf("J-Pop"), trackType = "songs", albumCatalogId = "500"),
        )
        store.record("500", ALBUM, AccountMetadata("Album", "Artist", genres = emptyList(), trackType = "albums"))
        assertEquals(setOf("ja-JP"), store.accountMetadata("500")?.relatedSongLanguages)
        assertEquals(
            CatalogRequestLocalization("jp", "ja-JP"),
            target(ORIGINAL_HYPER, id = "500", type = ALBUM, account = store.accountMetadata("500")),
        )
        store.record(
            "43", SONG,
            AccountMetadata("Song 2", "Artist", "Album", genres = listOf("K-Pop"), trackType = "songs", albumCatalogId = "500"),
        )
        assertEquals(setOf("ja-JP", "ko-KR"), store.accountMetadata("500")?.relatedSongLanguages)
        assertNull(target(ORIGINAL_HYPER, id = "500", type = ALBUM, account = store.accountMetadata("500")))

        store.record("501", ALBUM, AccountMetadata("Album 2", "Artist", genres = listOf("K-Pop"), trackType = "albums"))
        store.record(
            "44", SONG,
            AccountMetadata("Song 3", "Artist", "Album 2", genres = listOf("J-Pop"), trackType = "songs", albumCatalogId = "501"),
        )
        assertEquals(
            CatalogRequestLocalization("kr", "ko-KR"),
            target(ORIGINAL_HYPER, id = "501", type = ALBUM, account = store.accountMetadata("501")),
        )
    }

    @Test
    fun missingAlbumDerivesFromSongsAndPersists() {
        val application = RuntimeEnvironment.getApplication()
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("1487768987", ALBUM, AccountMetadata("Full Stop - Single", "G.E.M.", genres = listOf("Mandopop"), trackType = "albums"))
            store.record("1487768988", SONG, AccountMetadata("Full Stop", "G.E.M.", "Full Stop - Single", genres = listOf("Mandopop"), trackType = "songs"))
            store.linkAlbumSongs("1487768987", listOf("1487768988"))

            val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
            val songAlias = Alias("句号", "邓紫棋", "zh-Hans-CN", "句号 - Single")
            val songKey = localizedMetadataCacheKey(ORIGINAL_HYPER.contentUiLanguageSelection, SONG, "1487768988", "zh-Hans-CN")
            resolver.localizedCache[songKey] = songAlias

            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, ORIGINAL_HYPER, { true }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("1487768987"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.values.any { it.mediaId == "1487768987" } }
            val albumRequest = resolver.localizedPending.values.single { it.mediaId == "1487768987" }
            resolver.finishRegionalRequest(albumRequest, CatalogResult.Missing, fromNetwork = true)

            val expected = Alias("句号 - Single", "邓紫棋", "zh-Hans-CN", "句号 - Single")
            assertEquals(expected, store.songAlias("1487768987", original = true))
            assertTrue(resolved.contains("1487768987"))
            assertNull(resolver.catalogMisses.get(albumRequest.requestKey, store.accountMetadata("1487768987")))
            assertEquals(expected, resolver.localizedCache[albumRequest.cacheKey])
            drainCacheExecutor(resolver.persistentLocalizedCache)
            assertEquals(
                expected,
                resolver.persistentLocalizedCache.warmRecentBlocking("0:")?.get(albumRequest.cacheKey),
            )

            // Featuring song keeps the album's own account artist while still adopting the album title.
            store.record("600", ALBUM, AccountMetadata("Weathering", "RADWIMPS", genres = listOf("J-Pop"), trackType = "albums"))
            store.record("601", SONG, AccountMetadata("Grand Escape", "RADWIMPS & Toko Miura", "Weathering", genres = listOf("J-Pop"), trackType = "songs", albumCatalogId = "600"))
            store.commitSongAlias("601", Alias("グランドエスケープ", "RADWIMPS & 三浦透子", "ja-JP", "天気の子"), original = true)
            assertEquals(
                Alias("天気の子", "RADWIMPS", "ja-JP", "天気の子"),
                store.derivedAlbumAlias("600", "ja-JP", original = true),
            )
        }
    }

    @Test
    fun missingAlbumDerivesOnLateSongAndRejectsBadCases() {
        val application = RuntimeEnvironment.getApplication()
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("700", ALBUM, AccountMetadata("Full Stop - Single", "G.E.M.", genres = listOf("Mandopop"), trackType = "albums"))
            store.record("701", SONG, AccountMetadata("Full Stop", "G.E.M.", "Full Stop - Single", genres = listOf("Mandopop"), trackType = "songs", albumCatalogId = "700"))
            store.record("710", ALBUM, AccountMetadata("Transient Album", "G.E.M.", genres = listOf("Mandopop"), trackType = "albums"))
            store.record("711", SONG, AccountMetadata("Transient Song", "G.E.M.", "Transient Album", genres = listOf("Mandopop"), trackType = "songs", albumCatalogId = "710"))
            store.commitSongAlias("711", Alias("歌", "邓紫棋", "zh-Hans-CN", "暂态专辑"), original = true)

            val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, ORIGINAL_HYPER, { true }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("700", "701", "710"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.size == 3 }
            val req700 = resolver.localizedPending.values.single { it.mediaId == "700" }
            val req701 = resolver.localizedPending.values.single { it.mediaId == "701" }
            val req710 = resolver.localizedPending.values.single { it.mediaId == "710" }

            // Album 700 returns 404 before song 701 resolves; transient Failed on 710 must not derive.
            resolver.finishRegionalRequest(req700, CatalogResult.Missing, fromNetwork = true)
            resolver.finishRegionalRequest(req710, CatalogResult.Failed, fromNetwork = true)
            assertNull(store.songAlias("700", original = true))
            assertNull(store.songAlias("710", original = true))

            // Once song 701 resolves, album 700 derives and notifies immediately.
            resolver.finishRegionalRequest(req701, CatalogResult.Hit(Alias("句号", "邓紫棋", "zh-Hans-CN", "句号 - Single")), fromNetwork = true)
            assertEquals(Alias("句号 - Single", "邓紫棋", "zh-Hans-CN", "句号 - Single"), store.songAlias("700", original = true))
            assertEquals(listOf("701", "700"), resolved)

            // Conflicting album names across songs of the same album are rejected.
            store.record("720", ALBUM, AccountMetadata("Split", "Artist", genres = listOf("Mandopop"), trackType = "albums"))
            store.record("721", SONG, AccountMetadata("S1", "Artist", "Split", genres = listOf("Mandopop"), trackType = "songs", albumCatalogId = "720"))
            store.record("722", SONG, AccountMetadata("S2", "Artist", "Split", genres = listOf("Mandopop"), trackType = "songs", albumCatalogId = "720"))
            store.commitSongAlias("721", Alias("一", "艺人", "zh-Hans-CN", "版本A"), original = true)
            store.commitSongAlias("722", Alias("二", "艺人", "zh-Hans-CN", "版本B"), original = true)
            assertNull(store.derivedAlbumAlias("720", "zh-Hans-CN", original = true))
        }
    }

    @Test
    fun lateAlbumBackfillsFailedSongsInMemoryAndUpgradesPartialHitsInSqlite() {
        val application = RuntimeEnvironment.getApplication()
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("800", ALBUM, AccountMetadata("Bedtime Stories", "Jay Chou", genres = listOf("Mandopop")))
            val song = isrcAccount("TWK971601306").copy(artist = "jay chou", album = "Bedtime Stories", albumCatalogId = "800")
            store.record("801", SONG, song.copy(title = "Missing Song"))
            store.record("802", SONG, song.copy(title = "Duet", artist = "Jay Chou & a-mei"))
            store.record("803", SONG, song.copy(title = "Partial Song"))
            store.record("804", SONG, song.copy(title = "Another Song"))

            val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(resolver, store, ORIGINAL_HYPER, { true }, { resolved += it })
            coordinator.ensureOverrides(listOf("801", "802", "803", "804", "800"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.size == 5 }
            val requests = resolver.localizedPending.values.associateBy(LocalizedRequest::mediaId)
            resolver.finishRegionalRequest(requests.getValue("801"), CatalogResult.Missing, fromNetwork = true)
            resolver.finishRegionalRequest(requests.getValue("802"), CatalogResult.Missing, fromNetwork = true)
            val partialAlbum = Alias("歌曲一", "周杰伦的艺名", "zh-Hans-CN", "Bedtime Stories")
            val partialArtist = Alias("歌曲二", "jay chou", "zh-Hans-CN", "已翻译专辑名")
            resolver.finishRegionalRequest(requests.getValue("803"), CatalogResult.Hit(partialAlbum), fromNetwork = true)
            resolver.finishRegionalRequest(requests.getValue("804"), CatalogResult.Hit(partialArtist), fromNetwork = true)
            assertEquals(listOf("803", "804"), resolved)
            assertNull(store.songAlias("801", original = true))
            assertNull(store.songAlias("802", original = true))

            val album = Alias("周杰伦的床边故事", "周杰伦", "zh-Hans-CN", "周杰伦的床边故事")
            resolver.finishRegionalRequest(requests.getValue("800"), CatalogResult.Hit(album), fromNetwork = true)
            assertEquals(Alias("Missing Song", album.artist, album.language, album.title), store.songAlias("801", original = true))
            assertEquals(Alias("Duet", "Jay Chou & a-mei", album.language, album.title), store.songAlias("802", original = true))
            assertFalse(store.hasPublishedAlias("801", original = true))
            assertFalse(store.hasPublishedAlias("802", original = true))
            val upgraded = mapOf("803" to partialAlbum.copy(album = album.title), "804" to partialArtist.copy(artist = album.artist))
            drainCacheExecutor(resolver.persistentLocalizedCache)
            shadowOf(Looper.getMainLooper()).idle()
            val disk = resolver.persistentLocalizedCache.warmRecentBlocking("0:").orEmpty()
            upgraded.forEach { (id, alias) ->
                val key = requests.getValue(id).cacheKey
                assertEquals(alias, store.songAlias(id, original = true))
                assertEquals(alias, resolver.localizedCache[key])
                assertEquals(alias, disk[key])
            }
            listOf("801", "802").forEach { id ->
                val key = requests.getValue(id).cacheKey
                assertNull(resolver.localizedCache[key])
                assertNull(disk[key])
            }
            assertEquals(mapOf("800" to 1, "801" to 1, "802" to 1, "803" to 2, "804" to 2), resolved.groupingBy { it }.eachCount())
        }
    }

    @Test
    fun derivedAlbumBackfillsMissedSongsAndLeavesThemEligibleForRetry() {
        val application = RuntimeEnvironment.getApplication()
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("810", ALBUM, AccountMetadata("Bedtime Stories", "Jay Chou", genres = listOf("Mandopop")))
            val song = isrcAccount("TWK971601306").copy(artist = "Jay Chou", album = "Bedtime Stories", albumCatalogId = "810")
            store.record("811", SONG, song.copy(title = "Source Song"))
            store.record("812", SONG, song.copy(title = "Early Miss"))
            store.record("813", SONG, song.copy(title = "Late Miss"))
            val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(resolver, store, ORIGINAL_HYPER, { true }, { resolved += it })
            coordinator.ensureOverrides(listOf("810", "811", "812"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.size == 3 }
            val requests = resolver.localizedPending.values.associateBy(LocalizedRequest::mediaId)
            val firstMiss = requests.getValue("812")
            resolver.finishRegionalRequest(firstMiss, CatalogResult.Missing, fromNetwork = true)
            resolver.finishRegionalRequest(requests.getValue("810"), CatalogResult.Missing, fromNetwork = true)
            assertNull(store.songAlias("812", original = true))
            assertTrue(resolved.isEmpty())

            val source = Alias("不该", "周杰伦", "zh-Hans-CN", "周杰伦的床边故事")
            resolver.finishRegionalRequest(requests.getValue("811"), CatalogResult.Hit(source), fromNetwork = true)
            assertEquals(source.copy(title = source.album), store.songAlias("810", original = true))
            assertEquals(source.copy(title = "Early Miss"), store.songAlias("812", original = true))
            assertEquals(listOf("811", "810", "812"), resolved)

            coordinator.ensureOverrides(listOf("813"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.values.any { it.mediaId == "813" } }
            val lateMiss = resolver.localizedPending.values.single { it.mediaId == "813" }
            resolver.finishRegionalRequest(lateMiss, CatalogResult.Missing, fromNetwork = true)
            assertEquals(source.copy(title = "Late Miss"), store.songAlias("813", original = true))
            assertEquals("813", resolved.last())
            drainCacheExecutor(resolver.persistentLocalizedCache)
            val disk = resolver.persistentLocalizedCache.warmRecentBlocking("0:").orEmpty()
            assertNull(disk[firstMiss.cacheKey])
            assertNull(disk[lateMiss.cacheKey])

            resolver.localizedPending.remove(firstMiss.requestKey)
            resolver.catalogMisses.remove(firstMiss.requestKey)
            coordinator.ensureOverrides(listOf("812"), RequestPriority.VISIBLE)
            awaitMain { firstMiss.requestKey in resolver.localizedPending }
            val hit = source.copy(title = "迟到的译名")
            resolver.finishRegionalRequest(firstMiss, CatalogResult.Hit(hit), fromNetwork = true)
            assertEquals(hit, store.songAlias("812", original = true))
            assertTrue(store.hasPublishedAlias("812", original = true))
        }
    }

    @Test
    fun albumReadThroughDoesNotUpgradeASongThatChangedAlbums() {
        val application = RuntimeEnvironment.getApplication()
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("820", ALBUM, AccountMetadata("Bedtime Stories", "Jay Chou", genres = listOf("Mandopop")))
            val account = isrcAccount("TWK971601306").copy(artist = "Jay Chou", album = "Bedtime Stories", albumCatalogId = "820")
            store.record("821", SONG, account)
            val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
            val selection = ORIGINAL_HYPER.contentUiLanguageSelection
            val albumKey = localizedMetadataCacheKey(selection, ALBUM, "820", "zh-Hans-CN")
            val album = Alias("周杰伦的床边故事", "周杰伦", "zh-Hans-CN", "周杰伦的床边故事")
            resolver.persistentLocalizedCache.put(albumKey, album)
            drainCacheExecutor(resolver.persistentLocalizedCache)
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(resolver, store, ORIGINAL_HYPER, { true }, { resolved += it })
            coordinator.ensureCurrentSong("821")
            awaitMain { resolver.localizedPending.size == 1 }
            val request = resolver.localizedPending.values.single()
            val hit = Alias("不该", "Jay Chou", "zh-Hans-CN", "Bedtime Stories")
            resolver.finishRegionalRequest(request, CatalogResult.Hit(hit), fromNetwork = true)
            store.record("821", SONG, account.copy(albumCatalogId = "822"))
            drainCacheExecutor(resolver.persistentLocalizedCache)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("821"), resolved)
            assertEquals(hit, store.songAlias("821", original = true))
            assertEquals(hit, resolver.localizedCache[request.cacheKey])
            assertEquals(hit, resolver.persistentLocalizedCache.warmRecentBlocking("$selection:")?.get(request.cacheKey))
        }
    }

    @Test
    fun missingAlbumFallsBackToUsAndSkipsUnchanged() {
        val application = RuntimeEnvironment.getApplication()
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("6833405330", ALBUM, AccountMetadata("Play On - Single", "G.E.M.", genres = listOf("Mandopop"), trackType = "albums"))
            store.record("6833845001", ALBUM, AccountMetadata("Flowers in a Dream", "Wuthering Waves", genres = listOf("Chinese"), trackType = "albums"))
            val resolver = createResolver(application, store, holderHookResolver(application, "tr"))
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, ORIGINAL_HYPER, { true }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("6833405330", "6833845001"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.size == 2 }

            // Simulate primary CN 404 handing off both albums into the batched US fallback queue.
            val cnReqs = resolver.localizedPending.values.toList()
            cnReqs.forEach { req ->
                resolver.localizedPending.remove(req.requestKey)
                assertTrue(resolver.tryGlobalAlbumFallback(req))
            }
            assertEquals(2, resolver.localizedPending.size)
            assertTrue(resolver.localizedPending.values.all { it.storefront == "us" && it.language == "zh-Hans-CN" })

            val usPlayOn = resolver.localizedPending.values.single { it.mediaId == "6833405330" }
            val usFlowers = resolver.localizedPending.values.single { it.mediaId == "6833845001" }
            assertFalse(resolver.tryGlobalAlbumFallback(usPlayOn))

            // Localized US hit commits and persists under the original cache key.
            val playOnHit = CatalogResult.Hit(Alias("任天堂 - Single", "邓紫棋", "zh-Hans-CN", "任天堂 - Single"))
            resolver.finishRegionalRequest(usPlayOn, resolver.filterGlobalAlbumFallbackResult(usPlayOn, playOnHit), fromNetwork = true)
            assertEquals(Alias("任天堂 - Single", "邓紫棋", "zh-Hans-CN", "任天堂 - Single"), store.songAlias("6833405330", original = true))
            assertEquals(listOf("6833405330"), resolved)

            // Unchanged English US hit is treated as Missing so song-derivation can still rescue it.
            val unchangedHit = CatalogResult.Hit(Alias("Flowers in a Dream", "Wuthering Waves", "zh-Hans-CN", "Flowers in a Dream"))
            val filtered = resolver.filterGlobalAlbumFallbackResult(usFlowers, unchangedHit)
            assertEquals(CatalogResult.Missing, filtered)
            resolver.finishRegionalRequest(usFlowers, filtered, fromNetwork = true)
            assertNull(store.songAlias("6833845001", original = true))
            assertEquals("zh-Hans-CN", resolver.isAlbumTargetMissing(ORIGINAL_HYPER, "6833845001", store.accountMetadata("6833845001")))

            // Partial US hit (artist localized, album title still English) upgrades once a linked song resolves.
            store.record("6834242694", ALBUM, AccountMetadata("After School Hours (Original Game Soundtrack)", "Wuthering Waves, baitian & Minase", genres = listOf("Soundtrack", "Chinese"), trackType = "albums"))
            store.record("6834243028", SONG, AccountMetadata("Amber Afternoon", "Wuthering Waves & baitian", "After School Hours (Original Game Soundtrack)", genres = listOf("Soundtrack", "Chinese"), trackType = "songs", albumCatalogId = "6834242694"))
            coordinator.ensureOverrides(listOf("6834242694", "6834243028"), RequestPriority.VISIBLE)
            awaitMain { resolver.localizedPending.values.any { it.mediaId == "6834242694" } && resolver.localizedPending.values.any { it.mediaId == "6834243028" } }
            val albumReq = resolver.localizedPending.values.single { it.mediaId == "6834242694" }
            val songReq = resolver.localizedPending.values.single { it.mediaId == "6834243028" }
            val partialArtistHit = Alias("After School Hours (Original Game Soundtrack)", "鸣潮先约电台, baitian & Minase", "zh-Hans-CN", "After School Hours (Original Game Soundtrack)")
            resolver.finishRegionalRequest(albumReq, CatalogResult.Hit(partialArtistHit), fromNetwork = true)
            assertEquals(partialArtistHit, store.songAlias("6834242694", original = true))
            resolver.finishRegionalRequest(songReq, CatalogResult.Hit(Alias("琥珀色午后", "鸣潮先约电台 & baitian", "zh-Hans-CN", "放课后时光(游戏《鸣潮》原声音乐)")), fromNetwork = true)
            assertEquals(
                Alias("放课后时光(游戏《鸣潮》原声音乐)", "鸣潮先约电台, baitian & Minase", "zh-Hans-CN", "放课后时光(游戏《鸣潮》原声音乐)"),
                store.songAlias("6834242694", original = true),
            )
        }
    }

    @Test
    fun originalAliasUsabilityChecksModeTargetAndAccountLocale() {
        val application = RuntimeEnvironment.getApplication()
        val weak = AccountMetadata("Raw", "Artist", "Album", trackType = "songs")
        withDefaultLocale(Locale.US) {
            val store = AppleMetadataOverrideStore()
            store.record("42", SONG, weak)
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            val alias = Alias("中文标题", "中文艺人", "zh-Hans-CN", "中文专辑")
            assertTrue(resolver.isOriginalSongAliasUsable(ORIGINAL_HYPER, "42", alias))
            assertFalse(resolver.isOriginalSongAliasUsable(MAINLAND_CHINA, "42", alias))
            assertFalse(resolver.isOriginalSongAliasUsable(ORIGINAL_HYPER, "42", alias.copy(album = "")))
            assertFalse(resolver.isOriginalSongAliasUsable(ORIGINAL_HYPER, "42", Alias("Raw", "Artist", "zh-Hans-CN", "Album")))
            assertFalse(resolver.isOriginalSongAliasUsable(ORIGINAL_HYPER, "42", alias.copy(language = "en-US")))
            store.record("43", SONG, weak.copy(isrc = "JPABC2400001"))
            assertTrue(
                resolver.isOriginalSongAliasUsable(
                    ORIGINAL_HYPER, "43", Alias("日本語", "アーティスト", "ja-JP", "アルバム"),
                ),
            )
            assertFalse(resolver.isOriginalSongAliasUsable(ORIGINAL_HYPER, "43", alias))
            withDefaultLocale(Locale.forLanguageTag("zh-Hans-CN")) {
                val cnResolver = createResolver(application, store, holderHookResolver(application, "cn"))
                assertFalse(cnResolver.isOriginalSongAliasUsable(ORIGINAL_HYPER, "42", alias))
                assertTrue(
                    cnResolver.isOriginalSongAliasUsable(
                        ORIGINAL_HYPER, "42", alias, allowHostStorefrontLookup = false,
                    ),
                )
            }
        }
    }

    @Test
    fun activeRegionalCoordinatorPublishesMatchingAliasOnlyOnce() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        store.record("42", SONG, AccountMetadata("Raw", "Artist", "Album", trackType = "songs"))
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            val alias = Alias("标题", "艺人", "zh-Hans-CN", "专辑")
            val key = localizedMetadataCacheKey(MAINLAND_CHINA.contentUiLanguageSelection, SONG, "42", "zh-Hans-CN")
            resolver.localizedCache[key] = alias
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, MAINLAND_CHINA, { true }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("42"), RequestPriority.VISIBLE)
            assertEquals(alias, store.songAlias("42", original = false))
            assertTrue(store.hasPublishedAlias("42", original = false))
            assertEquals(listOf("42"), resolved)
            assertTrue(resolver.localizedPending.isEmpty())
            coordinator.ensureOverrides(listOf("42"), RequestPriority.VISIBLE)
            assertEquals(listOf("42"), resolved)

            store.record("43", SONG, AccountMetadata("Raw 2", "Artist", "Album", trackType = "songs"))
            val wrongLanguageKey = localizedMetadataCacheKey(
                MAINLAND_CHINA.contentUiLanguageSelection, SONG, "43", "zh-Hans-CN",
            )
            resolver.localizedCache[wrongLanguageKey] = Alias("日本語", "アーティスト", "ja-JP", "アルバム")
            val resolved43 = mutableListOf<String>()
            AppleInAppMetadataResolutionCoordinator(
                resolver, store, MAINLAND_CHINA, { true }, { resolved43 += it },
            ).ensureOverrides(listOf("43"), RequestPriority.VISIBLE)
            assertTrue(resolved43.isEmpty())
            assertNull(store.songAlias("43", original = false))
        }
    }

}

private const val HOLDER_CLASS_NAME = "com.apple.android.music.mediaapi.repository.MediaApiRepositoryHolder"

private class ResolutionXposedModule : XposedModule()

private class ResolutionMappingClassLoader(
    parent: ClassLoader,
    private val overrides: Map<String, Class<*>>,
) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> =
        overrides[name] ?: throw ClassNotFoundException(name)
}

class ResolutionFakeApi {
    @JvmField var t: String? = null
}

private class ResolutionFakeCatalog(
    private val respond: (CatalogRequestLocalization, Map<String, String>) -> List<ResolutionFakeEntity>?,
) {
    @JvmField val t = "tr"

    @Suppress("UNUSED_PARAMETER")
    fun query(path: String, params: Map<String, String>, continuation: Continuation<Any>): ResolutionFakeCatalogResponse {
        check(path == "songs")
        val token = params.getValue(AppleInternalCatalogResolver.CATALOG_REQUEST_TOKEN_PARAM)
        val target = requireNotNull(AppleInternalCatalogResolver.catalogRequestLocalization(token))
        check(params["l"] == target.language)
        val rows = respond(target, params)
        target.httpStatus = if (rows == null) 404 else 200
        return ResolutionFakeCatalogResponse(rows.orEmpty())
    }
}

private class ResolutionFakeCatalogResponse(private val rows: List<ResolutionFakeEntity>) {
    fun getData() = rows
    fun getNext(): String? = null
}

class ResolutionFakeHolder {
    companion object {
        private val api = ResolutionFakeApi()
        fun getMediaApi(): ResolutionFakeApi = api
        fun setStorefront(value: String?) {
            api.t = value
        }
    }
}

private class ResolutionFakePlayParams(private val catalogId: String?) {
    fun getCatalogId(): String? = catalogId
}

private class ResolutionFakeAttributes(
    private val catalogId: String? = null,
    private val name: String = "标题",
    private val shortName: String = "短标题",
    private val artistName: String = "艺人",
    private val albumName: String = "专辑",
    private val genres: List<String> = emptyList(),
    private val genreName: String? = null,
    private val isrc: String? = null,
    private val durationMillis: Long? = null,
    private val contentRating: String? = null,
) {
    fun getPlayParams(): Any = ResolutionFakePlayParams(catalogId)
    fun getName(): String = name
    fun getShortName(): String = shortName
    fun getArtistName(): String = artistName
    fun getAlbumName(): String = albumName
    fun getGenreNames(): List<String> = genres
    fun getGenreName(): String? = genreName
    fun getIsrc(): String? = isrc
    fun getDurationInMillis(): Long? = durationMillis
    fun getContentRating(): String? = contentRating
}

private open class ResolutionFakeEntity(
    private val typeName: String?,
    private val attributes: Any?,
    private val idValue: Any? = null,
    private val hrefValue: String? = null,
    private val catalogIdValue: String? = null,
    private val persistentIdValue: String? = null,
    private val relationshipsValue: Map<*, *>? = null,
) {
    fun getType(): String? = typeName
    fun getAttributes(): Any? = attributes
    fun getId(): Any? = idValue
    fun getHref(): String? = hrefValue
    fun catalogId(): String? = catalogIdValue
    fun getPersistentId(): String? = persistentIdValue
    fun getRelationships(): Map<*, *>? = relationshipsValue
}

private class ResolutionFakeLibraryAlbum(
    typeName: String?,
    attributes: Any?,
    catalogIdValue: String?,
    persistentIdValue: String?,
) : ResolutionFakeEntity(
    typeName = typeName,
    attributes = attributes,
    catalogIdValue = catalogIdValue,
    persistentIdValue = persistentIdValue,
)

private class ResolutionFakeMedia3Metadata {
    class Builder {
        @JvmField var a: CharSequence = ""
        @JvmField var b: CharSequence = ""
        @JvmField var c: CharSequence = ""
        @JvmField var J: Bundle = Bundle()
    }

    @JvmField var a: CharSequence = ""
    @JvmField var b: CharSequence = ""
    @JvmField var c: CharSequence = ""
    @JvmField var J: Bundle = Bundle()

    constructor(builder: Builder) {
        a = builder.a
        b = builder.b
        c = builder.c
        J = builder.J
    }

    constructor(other: ResolutionFakeMedia3Metadata) {
        a = other.a
        b = other.b
        c = other.c
        J = other.J
    }

    fun toBuilder(): Builder = Builder().also {
        it.a = a
        it.b = b
        it.c = c
        it.J = J
    }
}

private class ResolutionPublishReceiver {
    val published = mutableListOf<ResolutionFakeMedia3Metadata>()
    val miniPublished = mutableListOf<ResolutionFakeMedia3Metadata>()
    val mainPublished = mutableListOf<ResolutionFakeMedia3Metadata>()

    fun publish(metadata: ResolutionFakeMedia3Metadata) {
        published += metadata
    }

    fun publishMini(metadata: ResolutionFakeMedia3Metadata) {
        miniPublished += metadata
    }

    fun publishMain(metadata: ResolutionFakeMedia3Metadata) {
        mainPublished += metadata
    }
}

private class ResolutionMutablePlayer : MediaPlayer {
    var current: PlayerQueueItem? = null
    override fun getCurrentItem(): PlayerQueueItem? = current
}


