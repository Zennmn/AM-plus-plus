package io.github.proify.lyricon.amprovider.xposed

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import dev.amenhancer.module.config.TitleCorrectionMode
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogPage
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.CatalogSong
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.ARTIST
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.SONG
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.localizedMetadataCacheKey
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class OriginalRegionalFallbackTest {
    @Before
    fun prepareDatabaseDirectory() {
        val application = RuntimeEnvironment.getApplication()
        File(application.dataDir, "databases").mkdirs()
    }

    @Test
    fun gateAndObservationRespectStrongAndConflict() {
        assertTrue(AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(listOf("Rock"), null))
        assertTrue(AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(emptyList(), null))
        assertFalse(AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(listOf("Rock"), "USABC2400001"))
        assertFalse(AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(listOf("J-Pop"), null))
        assertFalse(AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(listOf("J-Pop", "K-Pop"), null))
        assertFalse(AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(listOf("Britpop"), null))
        assertFalse(AppleOriginalMetadataPolicy.isOriginalRegionalFallbackEligible(listOf("Rock"), "JPABC2400001"))

        assertEquals("ja-JP", OriginalRegionalEvidence.observation(listOf("J-Pop"), null))
        assertEquals("ko-KR", OriginalRegionalEvidence.observation(emptyList(), "KRABC2400001"))
        assertEquals("zh-Hans-CN", OriginalRegionalEvidence.observation(listOf("Mandopop"), null))
        assertNull(OriginalRegionalEvidence.observation(listOf("Rock"), "USABC2400001"))
        assertNull(OriginalRegionalEvidence.observation(listOf("Soundtrack"), "QZTB82437075"))
        assertEquals(ORIGINAL_REGION_CONFLICT, OriginalRegionalEvidence.observation(listOf("K-Pop"), "JPABC2400001"))
        assertEquals(ORIGINAL_REGION_CONFLICT, OriginalRegionalEvidence.observation(listOf("Britpop"), null))
        assertNull(OriginalRegionalEvidence.observation(listOf("Rock"), null))
    }

    @Test
    fun collabArtistsNeverWriteSoloArtistEvidence() {
        val solo = OriginalRegionalEvidence.keys(
            AccountMetadata("Song", "Solo Artist", "Album A", trackType = "songs"),
        )
        assertNotNull(solo.album)
        assertEquals("artist:solo artist", solo.artist)
        listOf("Solo feat. Guest", "Solo & Guest", "Solo, Guest", "Solo / Guest", "Various Artists").forEach { credit ->
            val keys = OriginalRegionalEvidence.keys(
                AccountMetadata("Song", credit, "Album A", trackType = "songs"),
            )
            assertNull(credit, keys.artist)
            assertNotNull(credit, keys.album)
        }

        val application = RuntimeEnvironment.getApplication()
        val resolver = createResolver(application)
        resolver.rememberOriginalRegionalEvidence(
            AccountMetadata(
                "Song", "Solo feat. Guest", "Album A",
                genres = listOf("J-Pop"), trackType = "songs",
            ),
        )
        assertNull(
            resolver.originalRegionalLanguage(
                AccountMetadata("Other", "Solo", "Album B", genres = listOf("Rock"), trackType = "songs"),
            ),
        )
    }

    @Test
    fun layerTwoPrefersAlbumAndDropsConflictedScopes() {
        val application = RuntimeEnvironment.getApplication()
        val priorityResolver = createResolver(application)
        priorityResolver.rememberOriginalRegionalEvidence(
            AccountMetadata("A1", "Solo", "Album A", genres = listOf("J-Pop"), trackType = "songs"),
        )
        priorityResolver.rememberOriginalRegionalEvidence(
            AccountMetadata("A2", "Solo", "Album B", genres = listOf("K-Pop"), trackType = "songs"),
        )
        val albumSong = AccountMetadata("B1", "Solo", "Album A", genres = listOf("Rock"), trackType = "songs")
        val unknownAlbumSong = AccountMetadata("B2", "Solo", "Album C", genres = listOf("Rock"), trackType = "songs")
        assertEquals("ja-JP", priorityResolver.originalRegionalLanguage(albumSong))
        assertNull(priorityResolver.originalRegionalLanguage(unknownAlbumSong))

        val artistResolver = createResolver(application)
        artistResolver.rememberOriginalRegionalEvidence(
            AccountMetadata("A2", "Solo", "Album B", genres = listOf("K-Pop"), trackType = "songs"),
        )
        assertEquals("ko-KR", artistResolver.originalRegionalLanguage(unknownAlbumSong))

        val albumConflict = createResolver(application)
        albumConflict.rememberOriginalRegionalEvidence(
            AccountMetadata("A1", "Solo", "Album A", genres = listOf("J-Pop"), trackType = "songs"),
        )
        albumConflict.rememberOriginalRegionalEvidence(
            AccountMetadata("A3", "Solo", "Album A", genres = listOf("K-Pop"), trackType = "songs"),
        )
        assertNull(albumConflict.originalRegionalLanguage(albumSong))

        artistResolver.rememberOriginalRegionalEvidence(
            AccountMetadata("A4", "Solo", "Album B", genres = listOf("Rock"), isrc = "USABC2400001", trackType = "songs"),
        )
        assertEquals("ko-KR", artistResolver.originalRegionalLanguage(unknownAlbumSong))
        assertEquals("ko-KR", artistResolver.originalRegionalLanguage(unknownAlbumSong.copy(album = "Album B")))
    }

    @Test
    fun upgradeRelearnsLegacyConflictsOnceAndKeepsArtistNamesAndNegatives() {
        val application = RuntimeEnvironment.getApplication()
        val namespace = "upgrade" + resolverSequence.incrementAndGet()
        val name = "hyperlyricsenhanced_apple_original_metadata_${namespace}.db"
        application.openOrCreateDatabase(name, 0, null).use { db ->
            db.execSQL("CREATE TABLE original_metadata(cache_key TEXT PRIMARY KEY, title TEXT, artist TEXT, album TEXT, language TEXT, updated_at INTEGER)")
            db.execSQL("INSERT INTO original_metadata VALUES ('V2:ARTIST:42','中文艺人','中文艺人','','zh-Hans-CN',1)")
            db.execSQL("CREATE TABLE original_region_evidence(evidence_key TEXT PRIMARY KEY, evidence TEXT, updated_at INTEGER)")
            db.execSQL("INSERT INTO original_region_evidence VALUES ('artist:solo','conflict',1),('artist:other','ja-JP',1)")
            db.execSQL("CREATE TABLE original_account_lookup_negative(catalog_id TEXT PRIMARY KEY, updated_at INTEGER)")
            db.execSQL("INSERT INTO original_account_lookup_negative VALUES ('401',1)")
            db.version = 1
        }
        val store = AppleMetadataOverrideStore()
        store.record("42", ARTIST, AccountMetadata("Solo", null, genres = listOf("Soundtrack")))
        val first = createResolver(application, store, namespace = namespace)
        warmOriginalCache(first)
        val cache = first.persistentOriginalCache
        assertNull(cache.cachedRegionalEvidence("artist:solo"))
        assertEquals("ja-JP", cache.cachedRegionalEvidence("artist:other"))
        assertEquals("中文艺人", first.cachedLocalizedMetadata(TitleCorrectionMode.ORIGINAL_HYPER, ARTIST, "42")?.title)
        var negative = false
        cache.checkAccountLookupNegative("401") { negative = it }
        awaitMain { negative }
        cache.rememberRegionalEvidence(mapOf("artist:solo" to "zh-Hans-CN"))
        cache.rememberRegionalEvidence(mapOf("artist:solo" to "ko-KR"))
        drainOriginalCache(cache)
        val restarted = createResolver(application, store, namespace = namespace)
        warmOriginalCache(restarted)
        assertEquals(ORIGINAL_REGION_CONFLICT, restarted.persistentOriginalCache.cachedRegionalEvidence("artist:solo"))
    }

    @Test
    fun coordinatorReusesLayerTwoCacheWithoutNetwork() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        store.record(
            "101", SONG,
            AccountMetadata("Strong", "Solo", "Album", genres = listOf("J-Pop"), trackType = "songs"),
        )
        store.record(
            "102", SONG,
            AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
        )
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            val key = localizedMetadataCacheKey(
                TitleCorrectionMode.ORIGINAL_HYPER.contentUiLanguageSelection, SONG, "102", "ja-JP",
            )
            val alias = Alias("日本語曲", "ソロ", "ja-JP", "アルバム")
            resolver.localizedCache[key] = alias
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("102"), RequestPriority.VISIBLE)
            awaitMain { store.hasPublishedAlias("102", original = true) }

            assertEquals(alias, store.songAlias("102", original = true))
            assertTrue(store.hasPublishedAlias("102", original = true))
            assertEquals(listOf("102"), resolved)
            assertTrue(resolver.localizedPending.isEmpty())
            assertEquals(0, AppleInternalCatalogResolver.pendingCatalogRequestCount())
        }
    }

    @Test
    fun layerTwoPersistsAcrossRestartOffline() {
        val application = RuntimeEnvironment.getApplication()
        val namespace = "evidence" + resolverSequence.incrementAndGet()
        val store = AppleMetadataOverrideStore()
        store.record(
            "201", SONG,
            AccountMetadata("Strong", "Solo", "Album", genres = listOf("J-Pop"), trackType = "songs"),
        )
        store.record(
            "202", SONG,
            AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
        )
        val alias = Alias("日本語曲", "ソロ", "ja-JP", "アルバム")
        val key = localizedMetadataCacheKey(
            TitleCorrectionMode.ORIGINAL_HYPER.contentUiLanguageSelection, SONG, "202", "ja-JP",
        )
        withDefaultLocale(Locale.US) {
            val first = createResolver(application, store, holderHookResolver(application, "us"), namespace)
            AppleInAppMetadataResolutionCoordinator(
                first, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            )
            first.persistentLocalizedCache.put(key, alias)
            drainLocalizedCache(first.persistentLocalizedCache)
            drainOriginalCache(first.persistentOriginalCache)

            val restartedStore = AppleMetadataOverrideStore()
            restartedStore.record(
                "202", SONG,
                AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
            )
            val restarted = createResolver(
                application, restartedStore, holderHookResolver(application, "us"), namespace,
            )
            warmOriginalCache(restarted)
            assertEquals(
                "ja-JP",
                restarted.originalRegionalLanguage(
                    AccountMetadata("Another", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
                ),
            )
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                restarted, restartedStore, TitleCorrectionMode.ORIGINAL_HYPER, { true }, { resolved += it },
            )
            coordinator.ensureOverrides(listOf("202"), RequestPriority.VISIBLE)
            awaitMain { restartedStore.hasPublishedAlias("202", original = true) }
            assertEquals(alias, restartedStore.songAlias("202", original = true))
            assertEquals(listOf("202"), resolved)
            assertTrue(restarted.localizedPending.isEmpty())
            assertEquals(0, AppleInternalCatalogResolver.pendingCatalogRequestCount())
        }
    }

    @Test
    fun visibleListsBatchQueryAccountWhileBackgroundAndPrefetchDoNot() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        store.record(
            "301", SONG,
            AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
        )
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            warmOriginalCache(resolver)
            val queries = mutableListOf<List<String>>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            ) { ids, _, callback ->
                val batch = ids.toList()
                queries += batch
                callback(batch, CatalogResult.Failed)
            }

            coordinator.ensureOverrides(listOf("301"), RequestPriority.BACKGROUND)
            drainLocalizedCache(resolver.persistentLocalizedCache)
            idleMain()
            assertTrue(queries.isEmpty())

            coordinator.ensureOverrides(listOf("301"), RequestPriority.VISIBLE, allowAccountRegionLookup = false)
            drainLocalizedCache(resolver.persistentLocalizedCache)
            idleMain()
            assertTrue(queries.isEmpty())

            coordinator.ensureOverrides(listOf("301"), RequestPriority.VISIBLE)
            awaitMain { queries.size == 1 }
            assertEquals(listOf(listOf("301")), queries)
        }
    }

    @Test
    fun currentLookupIsSingleFlightAndSkipsIneligibleSongs() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        store.record(
            "302", SONG,
            AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
        )
        store.record(
            "303", SONG,
            AccountMetadata(
                "NonEastAsian", "Other", "Other Album",
                genres = listOf("Rock"), isrc = "USABC2400001", trackType = "songs",
            ),
        )
        store.record(
            "304", SONG,
            AccountMetadata("Strong", "Other 2", "Album 2", genres = listOf("J-Pop"), trackType = "songs"),
        )
        store.record(
            "305", SONG,
            AccountMetadata("Conflict", "Other 3", "Album 3", genres = listOf("J-Pop", "K-Pop"), trackType = "songs"),
        )
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            warmOriginalCache(resolver)
            val queries = mutableListOf<List<String>>()
            var pendingIds: List<String> = emptyList()
            var pendingCallback: ((List<String>, CatalogResult<CatalogPage>) -> Unit)? = null
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            ) { ids, _, callback ->
                val batch = ids.toList()
                queries += batch
                pendingIds = batch
                pendingCallback = callback
            }

            coordinator.ensureCurrentSong("302")
            awaitMain { queries.size == 1 }
            coordinator.ensureCurrentSong("302")
            assertEquals(listOf(listOf("302")), queries)
            pendingCallback?.invoke(pendingIds, CatalogResult.Failed)
            idleMain()

            coordinator.ensureCurrentSong("303")
            coordinator.ensureCurrentSong("304")
            coordinator.ensureCurrentSong("305")
            coordinator.ensureOverrides(listOf("303", "304", "305"), RequestPriority.VISIBLE)
            drainLocalizedCache(resolver.persistentLocalizedCache)
            idleMain()
            assertEquals(listOf(listOf("302")), queries)
        }
    }

    @Test
    fun nonEastAsianPersistsOnlyTheSongNegative() {
        val application = RuntimeEnvironment.getApplication()
        val namespace = "negative" + resolverSequence.incrementAndGet()
        val store = AppleMetadataOverrideStore()
        store.record(
            "401", SONG,
            AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
        )
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"), namespace)
            warmOriginalCache(resolver)
            val queries = mutableListOf<List<String>>()
            val page = CatalogPage(
                entities = listOf(
                    CatalogSong(
                        "401",
                        Alias("Weak", "Solo", "en-US", "Album"),
                        AccountMetadata(
                            title = "Weak", artist = "Solo", album = "Album",
                            genres = listOf("Rock"), isrc = "USABC2400001", trackType = "songs",
                        ),
                    ),
                ),
                complete = true,
            )
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            ) { ids, _, callback ->
                val batch = ids.toList()
                queries += batch
                callback(batch, CatalogResult.Hit(page))
            }
            coordinator.ensureCurrentSong("401")
            awaitMain { queries.size == 1 }
            assertNull(
                resolver.originalRegionalLanguage(
                    AccountMetadata("Other", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
                ),
            )
            drainOriginalCache(resolver.persistentOriginalCache)

            coordinator.ensureCurrentSong("401")
            drainLocalizedCache(resolver.persistentLocalizedCache)
            idleMain()
            assertEquals(listOf(listOf("401")), queries)

            val restartedStore = AppleMetadataOverrideStore()
            restartedStore.record(
                "401", SONG,
                AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
            )
            val restarted = createResolver(
                application, restartedStore, holderHookResolver(application, "us"), namespace,
            )
            warmOriginalCache(restarted)
            val restartedQueries = mutableListOf<List<String>>()
            val restartedCoordinator = AppleInAppMetadataResolutionCoordinator(
                restarted, restartedStore, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            ) { ids, _, callback ->
                val batch = ids.toList()
                restartedQueries += batch
                callback(batch, CatalogResult.Failed)
            }
            restartedCoordinator.ensureCurrentSong("401")
            drainLocalizedCache(restarted.persistentLocalizedCache)
            idleMain()
            assertTrue(restartedQueries.isEmpty())
            assertNull(
                restarted.originalRegionalLanguage(
                    AccountMetadata("Other", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
                ),
            )
        }
    }

    @Test
    fun transientFailureKeepsNoPersistentNegative() {
        val application = RuntimeEnvironment.getApplication()
        val namespace = "transient" + resolverSequence.incrementAndGet()
        val store = AppleMetadataOverrideStore()
        store.record(
            "501", SONG,
            AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
        )
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"), namespace)
            warmOriginalCache(resolver)
            var queries = 0
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            ) { ids, _, callback ->
                queries += 1
                callback(ids.toList(), CatalogResult.Failed)
            }
            coordinator.ensureCurrentSong("501")
            awaitMain { queries == 1 }
            coordinator.ensureCurrentSong("501")
            drainLocalizedCache(resolver.persistentLocalizedCache)
            idleMain()
            assertEquals(1, queries)
            drainOriginalCache(resolver.persistentOriginalCache)

            val restartedStore = AppleMetadataOverrideStore()
            restartedStore.record(
                "501", SONG,
                AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
            )
            val restarted = createResolver(
                application, restartedStore, holderHookResolver(application, "us"), namespace,
            )
            warmOriginalCache(restarted)
            var restartedQueries = 0
            val restartedCoordinator = AppleInAppMetadataResolutionCoordinator(
                restarted, restartedStore, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            ) { ids, _, callback ->
                restartedQueries += 1
                callback(ids.toList(), CatalogResult.Failed)
            }
            restartedCoordinator.ensureCurrentSong("501")
            drainLocalizedCache(restarted.persistentLocalizedCache)
            idleMain()
            assertEquals(1, restartedQueries)
        }
    }

    @Test
    fun strongResultBackfillsAndPublishes() {
        val application = RuntimeEnvironment.getApplication()
        val store = AppleMetadataOverrideStore()
        store.record(
            "601", SONG,
            AccountMetadata("Weak", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
        )
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"))
            warmOriginalCache(resolver)
            val key = localizedMetadataCacheKey(
                TitleCorrectionMode.ORIGINAL_HYPER.contentUiLanguageSelection, SONG, "601", "ja-JP",
            )
            val alias = Alias("日本語曲", "ソロ", "ja-JP", "アルバム")
            resolver.localizedCache[key] = alias
            val resolved = mutableListOf<String>()
            val page = CatalogPage(
                entities = listOf(
                    CatalogSong(
                        "601",
                        Alias("曲", "Solo", "ja-JP", "Album"),
                        AccountMetadata(
                            title = "曲", artist = "Solo", album = "Album",
                            genres = listOf("J-Pop"), isrc = "JPABC2400001", trackType = "songs",
                        ),
                    ),
                ),
                complete = true,
            )
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, { resolved += it },
            ) { ids, _, callback ->
                callback(ids.toList(), CatalogResult.Hit(page))
            }
            coordinator.ensureCurrentSong("601")
            awaitMain { store.hasPublishedAlias("601", original = true) }

            assertEquals(alias, store.songAlias("601", original = true))
            assertEquals(listOf("601"), resolved)
            val account = store.accountMetadata("601")
            assertEquals("JPABC2400001", account?.isrc)
            assertTrue(account?.genres.orEmpty().contains("J-Pop"))
            assertEquals(
                "ja-JP",
                resolver.originalRegionalLanguage(
                    AccountMetadata("Other", "Solo", "Album", genres = listOf("Rock"), trackType = "songs"),
                ),
            )
            assertTrue(resolver.localizedPending.isEmpty())
            assertEquals(0, AppleInternalCatalogResolver.pendingCatalogRequestCount())
        }
    }

    @Test
    fun visibleBatchCoalescesStrongAndNonEastAsianAndPersistsNegative() {
        val application = RuntimeEnvironment.getApplication()
        val namespace = "batchnegative" + resolverSequence.incrementAndGet()
        val store = AppleMetadataOverrideStore()
        store.record(
            "701", SONG,
            AccountMetadata("East", "Solo 1", "Album 1", genres = listOf("Rock"), trackType = "songs"),
        )
        store.record(
            "702", SONG,
            AccountMetadata("West", "Solo 2", "Album 2", genres = listOf("Rock"), trackType = "songs"),
        )
        store.record(
            "703", SONG,
            AccountMetadata("Missing", "Solo 3", "Album 3", genres = listOf("Rock"), trackType = "songs"),
        )
        withDefaultLocale(Locale.US) {
            val resolver = createResolver(application, store, holderHookResolver(application, "us"), namespace)
            warmOriginalCache(resolver)
            val alias = Alias("中文歌曲", "中文歌手", "zh-Hans-CN", "中文专辑")
            val key = localizedMetadataCacheKey(
                TitleCorrectionMode.ORIGINAL_HYPER.contentUiLanguageSelection, SONG, "701", "zh-Hans-CN",
            )
            resolver.localizedCache[key] = alias
            val page = CatalogPage(
                entities = listOf(
                    CatalogSong(
                        "701",
                        Alias("East", "Solo 1", "zh-Hans-CN", "Album 1"),
                        AccountMetadata(
                            title = "East", artist = "Solo 1", album = "Album 1",
                            genres = listOf("Mandopop"), isrc = "CNABC2400001",
                            durationMillis = 200_000L, trackType = "songs",
                        ),
                    ),
                    CatalogSong(
                        "702",
                        Alias("West", "Solo 2", "en-US", "Album 2"),
                        AccountMetadata(
                            title = "West", artist = "Solo 2", album = "Album 2",
                            genres = listOf("Rock"), isrc = "USABC2400001",
                            durationMillis = 200_000L, trackType = "songs",
                        ),
                    ),
                ),
                complete = true,
            )
            val queries = mutableListOf<List<String>>()
            val resolved = mutableListOf<String>()
            val coordinator = AppleInAppMetadataResolutionCoordinator(
                resolver, store, TitleCorrectionMode.ORIGINAL_HYPER, { true }, { resolved += it },
            ) { ids, _, callback ->
                val batch = ids.toList()
                queries += batch
                callback(batch, CatalogResult.Hit(page))
            }
            coordinator.ensureOverrides(listOf("701", "702", "703"), RequestPriority.VISIBLE)
            awaitMain { queries.size == 1 && resolved.contains("701") }

            assertEquals(1, queries.size)
            assertEquals(setOf("701", "702", "703"), queries.single().toSet())
            assertEquals(alias, store.songAlias("701", original = true))
            assertEquals("CNABC2400001", store.accountMetadata("701")?.isrc)
            assertTrue(store.accountMetadata("701")?.genres.orEmpty().contains("Mandopop"))
            assertNull(resolver.persistentOriginalCache.cachedRegionalEvidence("album:album 2\u001Esolo 2"))
            assertNull(resolver.persistentOriginalCache.cachedRegionalEvidence("artist:solo 2"))
            var negative701 = true
            var negative702 = false
            var negative703 = false
            resolver.checkAccountRegionLookupNegative("701") { negative701 = it }
            resolver.checkAccountRegionLookupNegative("702") { negative702 = it }
            resolver.checkAccountRegionLookupNegative("703") { negative703 = it }
            awaitMain { !negative701 && negative702 && negative703 }
            assertFalse(negative701)
            assertTrue(negative702)
            assertTrue(negative703)
            drainOriginalCache(resolver.persistentOriginalCache)

            val restartedStore = AppleMetadataOverrideStore()
            restartedStore.record(
                "702", SONG,
                AccountMetadata("West", "Solo 2", "Album 2", genres = listOf("Rock"), trackType = "songs"),
            )
            restartedStore.record(
                "703", SONG,
                AccountMetadata("Missing", "Solo 3", "Album 3", genres = listOf("Rock"), trackType = "songs"),
            )
            val restarted = createResolver(
                application, restartedStore, holderHookResolver(application, "us"), namespace,
            )
            warmOriginalCache(restarted)
            AppleInAppMetadataResolutionCoordinator(
                restarted, restartedStore, TitleCorrectionMode.ORIGINAL_HYPER, { true }, {},
            ).ensureOverrides(listOf("702", "703"), RequestPriority.VISIBLE)
            drainLocalizedCache(restarted.persistentLocalizedCache)
            idleMain()
            if (restarted.accountRegionPending.isNotEmpty()) restarted.processAccountRegionBatch()
            idleMain()
            assertTrue(restarted.accountRegionPending.isEmpty())
            assertEquals(0, restarted.accountRegionBatchesRunning)
            assertNull(restarted.catalogAccess)
            assertFalse(restarted.accountRegionLookupBackedOff("702"))
            assertFalse(restarted.accountRegionLookupBackedOff("703"))
        }
    }

    @Test
    fun resolverAccountRegionBatchCapsFiftyAndSkipsPersistentNegatives() {
        val application = RuntimeEnvironment.getApplication()
        val resolver = createResolver(application)
        val ids = (1..60).map { (9000 + it).toString() }
        resolver.persistentOriginalCache.rememberAccountLookupNegatives(ids)
        val batches = mutableListOf<List<String>>()
        val results = mutableListOf<CatalogResult<CatalogPage>>()
        resolver.queryAccountRegionSongs(ids, RequestPriority.VISIBLE) { resultIds, result ->
            batches += resultIds
            results += result
        }
        resolver.processAccountRegionBatch()
        if (resolver.accountRegionPending.isNotEmpty()) resolver.processAccountRegionBatch()
        idleMain()

        assertEquals(listOf(50, 10), batches.map(List<String>::size))
        assertEquals(ids.toSet(), batches.flatten().toSet())
        assertTrue(results.all { it == CatalogResult.Missing })
        assertTrue(resolver.accountRegionPending.isEmpty())
        assertEquals(0, resolver.accountRegionBatchesRunning)
        assertNull(resolver.catalogAccess)
    }

    private fun createResolver(
        application: Application,
        store: AppleMetadataOverrideStore? = null,
        hookResolver: AppleMusicHookResolver? = null,
        namespace: String = "t" + resolverSequence.incrementAndGet(),
    ): AppleInternalCatalogResolver = AppleInternalCatalogResolver(
        context = application,
        classLoader = application.classLoader,
        hookResolver = hookResolver ?: AppleMusicHookResolver(appleMusicVersion(), application.classLoader),
        mainHandler = Handler(Looper.getMainLooper()),
        cacheNamespace = namespace,
        accountMetadata = { id -> store?.accountMetadata(id) },
        recordAccountMetadata = { id, account -> store?.record(id, SONG, account) },
    )

    private fun appleMusicVersion() = AppleMusicVersion("7.0.0", 1614L)

    private fun holderHookResolver(
        application: Application,
        storefront: String?,
    ): AppleMusicHookResolver {
        ResolutionFakeHolder.setStorefront(storefront)
        return AppleMusicHookResolver(appleMusicVersion(), classLookup = { name ->
            if (name == HOLDER_CLASS_NAME) ResolutionFakeHolder::class.java
            else Class.forName(name, true, application.classLoader)
        })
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

    private fun warmOriginalCache(resolver: AppleInternalCatalogResolver) {
        var done = false
        resolver.persistentOriginalCache.warmRecentAsync { done = true }
        awaitMain { done }
    }

    private fun drainLocalizedCache(cache: AppleLocalizedMetadataCache) {
        val field = AppleLocalizedMetadataCache::class.java.getDeclaredField("executor")
        field.isAccessible = true
        val executor = field.get(cache) as ExecutorService
        executor.submit { }.get(5, TimeUnit.SECONDS)
    }

    private fun drainOriginalCache(cache: AppleOriginalMetadataCache) {
        val field = AppleOriginalMetadataCache::class.java.getDeclaredField("interactiveExecutor")
        field.isAccessible = true
        val executor = field.get(cache) as ExecutorService
        executor.submit { }.get(5, TimeUnit.SECONDS)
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

    private companion object {
        val resolverSequence = AtomicInteger()
        const val HOLDER_CLASS_NAME = "com.apple.android.music.mediaapi.repository.MediaApiRepositoryHolder"
    }
}
