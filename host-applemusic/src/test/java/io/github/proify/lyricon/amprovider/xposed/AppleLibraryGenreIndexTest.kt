package io.github.proify.lyricon.amprovider.xposed

import android.database.sqlite.SQLiteDatabase
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.ALBUM
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedEntityType.SONG
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AppleLibraryGenreIndexTest {
    @Test
    fun readsSubscriptionCatalogGenresReadOnlyAndClosesDatabase() {
        val application = RuntimeEnvironment.getApplication()
        val path = application.getDatabasePath("MediaLibrary.sqlitedb").apply {
            parentFile?.mkdirs()
            delete()
        }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE item (item_pid INTEGER PRIMARY KEY, genre_id INTEGER)")
            db.execSQL("CREATE TABLE item_store (item_pid INTEGER, subscription_store_item_id INTEGER)")
            db.execSQL("CREATE TABLE genre (genre_id INTEGER PRIMARY KEY, genre TEXT)")
            db.execSQL("INSERT INTO genre (genre_id, genre) VALUES (1,'Mandopop'),(2,'Rock'),(3,'   '),(4,'J-Pop')")
            db.execSQL("INSERT INTO item (item_pid, genre_id) VALUES (1,1),(2,2),(3,3),(4,4),(5,4)")
            db.execSQL(
                "INSERT INTO item_store (item_pid, subscription_store_item_id) " +
                    "VALUES (1,1001),(2,1002),(3,1003),(4,0),(5,-8),(6,1006)"
            )
        }
        var loaded = false
        val index = AppleLibraryGenreIndex(path, Executor { it.run() })
        index.loadAsync { loaded = true }
        assertTrue(loaded)
        assertEquals("Mandopop", index.genre("1001"))
        assertEquals("Rock", index.genre("1002"))
        assertNull(index.genre("1003"))
        assertNull(index.genre("1004"))
        assertNull(index.genre("1005"))
        assertNull(index.genre("1006"))
        assertNull(index.genre("unknown"))
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM item_store", null).use { cursor ->
                cursor.moveToFirst()
                assertEquals(6, cursor.getInt(0))
            }
        }
    }

    @Test
    fun missingOrChangedDatabaseDegradesToEmptyTable() {
        val application = RuntimeEnvironment.getApplication()
        val missing = application.getDatabasePath("MediaLibrary-missing.sqlitedb").apply { delete() }
        var loaded = false
        val missingIndex = AppleLibraryGenreIndex(missing, Executor { it.run() })
        missingIndex.loadAsync { loaded = true }
        assertTrue(loaded)
        assertNull(missingIndex.genre("1001"))

        val changed = application.getDatabasePath("MediaLibrary.sqlitedb").apply {
            parentFile?.mkdirs()
            delete()
        }
        SQLiteDatabase.openOrCreateDatabase(changed, null).use { db ->
            db.execSQL("CREATE TABLE unrelated (id INTEGER)")
        }
        var changedLoaded = false
        val changedIndex = AppleLibraryGenreIndex(changed, Executor { it.run() })
        changedIndex.loadAsync { changedLoaded = true }
        assertTrue(changedLoaded)
        assertNull(changedIndex.genre("1001"))
    }

    @Test
    fun storeUsesLibraryGenreOnlyWhenSongHasNoOwnOrAlbumGenreAndBackfills() {
        val genreById = mutableMapOf<String, String>()
        val observed = mutableListOf<Pair<String, List<String>>>()
        val store = AppleMetadataOverrideStore(
            onAccountObserved = { id, account -> observed += id to account.genres },
            libraryGenre = { genreById[it] },
        )
        store.record("2001", SONG, AccountMetadata("Song", "Artist", "Album", trackType = "songs"))
        assertTrue(store.accountMetadata("2001")?.genres.isNullOrEmpty())
        genreById["2001"] = "Mandopop"
        observed.clear()
        assertTrue(store.backfillLibraryGenres())
        assertEquals(listOf("Mandopop"), store.accountMetadata("2001")?.genres)
        assertEquals(listOf("2001" to listOf("Mandopop")), observed)
        assertFalse(store.backfillLibraryGenres())

        genreById["2002"] = "Mandopop"
        store.record(
            "2002", SONG,
            AccountMetadata("Song 2", "Artist", "Album 2", genres = listOf("LibraryPop"), trackType = "songs"),
        )
        assertEquals(listOf("LibraryPop"), store.accountMetadata("2002")?.genres)

        store.record("500", ALBUM, AccountMetadata("Album 3", "Artist", genres = listOf("J-Pop"), trackType = "albums"))
        genreById["2003"] = "Mandopop"
        store.record(
            "2003", SONG,
            AccountMetadata("Song 3", "Artist", "Album 3", trackType = "songs", albumCatalogId = "500"),
        )
        assertEquals(listOf("J-Pop"), store.accountMetadata("2003")?.genres)
        observed.clear()
        assertFalse(store.backfillLibraryGenres())
        assertEquals(listOf("J-Pop"), store.accountMetadata("2003")?.genres)
        assertTrue(observed.isEmpty())

        genreById["2004"] = "Rock"
        store.record("2004", SONG, AccountMetadata("Song 4", "Artist", "Album 4", trackType = "songs"))
        assertEquals(listOf("Rock"), store.accountMetadata("2004")?.genres)
        assertTrue(observed.any { it.first == "2004" && it.second == listOf("Rock") })
    }
}
