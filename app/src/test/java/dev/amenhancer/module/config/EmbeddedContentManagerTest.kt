package dev.amenhancer.module.config

import dev.amenhancer.module.font.FontFilePolicy
import dev.amenhancer.module.font.FontImportResult
import dev.amenhancer.module.hook.AutoLyricsCandidate
import dev.amenhancer.module.hook.EmbeddedLyricsPlaybackRuntime
import dev.amenhancer.module.model.LyricsTextMatch
import dev.amenhancer.module.lyrics.FileLlmLyricsCache
import dev.amenhancer.module.lyrics.source.LyricHttpTransport
import dev.amenhancer.module.lyrics.source.PlatformLyricsClient
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.lyrics.LyricsPlaybackSources
import dev.amenhancer.module.lyrics.CustomLyricsBackupEncodeResult
import dev.amenhancer.module.lyrics.CustomLyricsBatchSaveResult
import dev.amenhancer.module.lyrics.CustomLyricsMultiIdDraft
import dev.amenhancer.module.lyrics.CustomLyricsOnlineImportResult
import dev.amenhancer.module.lyrics.CustomLyricsRestoreResult
import dev.amenhancer.module.lyrics.CustomLyricsRestorePolicy
import dev.amenhancer.module.lyrics.CustomLyricsSaveResult
import dev.amenhancer.module.model.CustomLyricsEntry
import dev.amenhancer.module.model.CustomLyricsSources
import dev.amenhancer.module.model.LyricsFontManifest
import dev.amenhancer.module.model.ModuleSettings
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedContentManagerTest {
    @Test
    fun offsetWritesOnlyNotifyObserversAndFollowTheMountedSource() {
        val manager = EmbeddedContentManager(EmbeddedConfigurationSession(MemoryStorage()), sequenceFileIds("lyrics_song"))
        val inline = java.util.concurrent.Executor { it.run() }
        var enabled = true
        val runtime = EmbeddedLyricsPlaybackRuntime(manager, { ModuleSettings(customLyricsEnabled = enabled) }, inline,
            { _, _ -> error("unexpected fetch") }, { _, _ -> emptyMap() }, FileLlmLyricsCache(java.io.File("unused")), inline)
        val owner = Any()
        val native = CustomLyricsSources.AM_NATIVE
        val amll = CustomLyricsSources.AMLL
        var wakes = 0
        var events = 0
        runtime.onSongChanged(42L)
        runtime.bind({ _, _ -> error("unexpected preparation") }, { true }, { wakes++ })
        runtime.onSelected(42L, native, Any(), null)
        assertFalse(runtime.snapshot(42L).canAdjustTiming)
        runtime.onDisplayed(owner, 42L, native, timed = true)
        runtime.observe { events++ }
        assertTrue(manager.sourceCache.setOffsetMs(42L, native, 350))
        assertTrue(events > 0)
        assertTrue(runtime.setOffset(42L, native, -5000))
        runtime.onSelected(42L, amll, Any(), null)
        assertEquals(native, runtime.snapshot(42L).activeSource)
        assertEquals(-5000, runtime.snapshot(42L).offsetMs)
        runtime.onDisplayed(owner, 42L, amll, timed = false)
        assertFalse(runtime.snapshot(42L).canAdjustTiming)
        assertFalse(runtime.setOffset(42L, amll, 20))
        runtime.onDisplayed(owner, 42L, amll, timed = true)
        assertEquals(0, runtime.snapshot(42L).offsetMs)
        enabled = false
        val beforeOffset = events
        runtime.onOffsetsChanged()
        assertEquals(beforeOffset + 1, events)
        runtime.onEffectiveOffset(owner, -300L)
        runtime.onEffectiveOffset(Any(), 100L)
        assertEquals(-300L, runtime.snapshot(42L).effectiveOffsetMs)
        assertFalse(runtime.snapshot(42L).canAdjustTiming)
        assertFalse(runtime.setOffset(42L, amll, 20))
        enabled = true
        runtime.onDisplayCleared(owner)
        assertFalse(runtime.snapshot(42L).canAdjustTiming)
        assertEquals(0, wakes)
        assertTrue(manager.sourceCache.setPreferredSource(42L, amll))
        assertEquals(1, wakes)

        val beforeMount = events
        runtime.onDisplayed(owner, 43L, native, timed = true)
        assertEquals(beforeMount, events)
        assertFalse(runtime.snapshot(42L).canAdjustTiming)
        assertFalse(runtime.setOffset(42L, native, 100))
        runtime.onSongChanged(43L)
        assertTrue(events > beforeMount)
        assertTrue(runtime.snapshot(43L).canAdjustTiming)
        assertEquals(native, runtime.snapshot(43L).activeSource)
        assertTrue(runtime.setOffset(43L, native, 100))
        assertEquals(100, runtime.snapshot(43L).offsetMs)
        runtime.close()
    }


    @Test
    fun textMatchSurvivesReloadRefreshAndOffsetChanges() {
        val storage = MemoryStorage()
        val fileIds = sequenceFileIds("lyrics_song")
        fun manager() = EmbeddedContentManager(EmbeddedConfigurationSession(storage), fileIds)
        val source = CustomLyricsSources.AMLL
        val query = LyricsTextMatch("Title - Subtitle", "A & B")
        val old = AutoLyricsCandidate(source, wordTtml("old"), "Display", query)
        val cache = manager().sourceCache
        assertTrue(cache.writeCandidate(42, old))
        assertTrue(cache.setOffsetMs(42, source, 350))
        val reopened = manager()
        assertEquals(old, reopened.sourceCache.readCandidate(42, source))
        val sources = updateSources { null }.copy(amllTextFetcher = {
            { match -> if (match == query) wordTtml("new") else null }
        })
        reopened.updateLyrics(sources)
        val updated = reopened.sourceCache.readCandidate(42, source)!!
        assertTrue(updated.ttml.contains("new"))
        assertEquals(query, updated.textMatch)
        assertEquals(350, reopened.sourceCache.offsetMs(42, source))
    }

    @Test
    fun `cache update refreshes the source and preserves manual lyrics`() {
        val storage = MemoryStorage()
        val manager = EmbeddedContentManager(EmbeddedConfigurationSession(storage), sequenceFileIds("lyrics_song"))
        val source = CustomLyricsSources.AMLL
        val old = wordTtml("old")
        val new = wordTtml("new")
        manager.addLyrics(42, "Cached", old, source)
        manager.addLyrics(43, "Other", ttml("other"))
        val other = manager.listLyrics().single()
        val result = manager.updateLyrics(updateSources { new })
        assertTrue(result is dev.amenhancer.module.lyrics.CustomLyricsUpdateResult.Updated)
        assertEquals(1, result.summary.checked)
        assertEquals(1, result.summary.updated)
        assertEquals(listOf(other), manager.listLyrics())
        assertEquals(ttml("other"), manager.readLyrics(43))
        assertEquals("Cached", manager.sourceCache.entryFor(42, source)?.displayName)
        assertTrue(manager.sourceCache.readCandidate(42, source)?.ttml?.contains("new") == true)
    }

    @Test
    fun `cache refresh preserves a concurrent edit clear disable or cancellation`() {
        val source = CustomLyricsSources.AMLL
        for (action in listOf("edit", "clear", "disable", "cancel")) {
            val storage = MemoryStorage()
            val manager = EmbeddedContentManager(EmbeddedConfigurationSession(storage), sequenceFileIds("lyrics_song"))
            manager.addLyrics(42, "Cached", wordTtml("old"), source)
            var cancelled = false
            val result = manager.updateLyrics(updateSources {
                when (action) {
                    "edit" -> manager.addLyrics(42, "Edited", wordTtml("edited"), source)
                    "clear" -> assertTrue(manager.sourceCache.clear())
                    "disable" -> manager.sourceCache.setSourceEnabled(42, source, false)
                    "cancel" -> cancelled = true
                }
                wordTtml("remote")
            }, { cancelled })
            assertTrue(action, result !is dev.amenhancer.module.lyrics.CustomLyricsUpdateResult.Updated)
            when (action) {
                "edit" -> assertEquals(wordTtml("edited"), manager.sourceCache.readCandidate(42, source)?.ttml)
                "clear" -> assertEquals(null, manager.sourceCache.readCandidate(42, source))
                "disable" -> {
                    assertEquals(false, manager.sourceCache.entryFor(42, source)?.enabled)
                    assertEquals(wordTtml("old"), manager.sourceCache.readCandidate(42, source)?.ttml)
                }
                "cancel" -> assertEquals(wordTtml("old"), manager.sourceCache.readCandidate(42, source)?.ttml)
            }
        }
    }

    private fun updateSources(fetch: (Long) -> String?) = dev.amenhancer.module.lyrics.CustomLyricsUpdateSources(
        fetch, { null }, { null }, { null }, { null },
    )

    private fun wordTtml(text: String) =
        "<tt xmlns:itunes=\"urn\" itunes:timing=\"Word\"><body><p><span begin=\"0s\" end=\"1s\">$text</span></p></body></tt>"

    @Test
    fun `font replacement publishes the new manifest before retiring the old file`() {
        val storage = MemoryStorage()
        val session = EmbeddedConfigurationSession(storage)
        val oldBytes = validFontBytes(1)
        storage.files["font_old"] = oldBytes
        assertTrue(
            session.saveFontManifest(
                LyricsFontManifest(
                    enabled = true,
                    fileId = "font_old",
                    displayName = "Old",
                    sizeBytes = oldBytes.size.toLong(),
                    sha256 = FontFilePolicy.sha256(oldBytes),
                ),
            ),
        )
        storage.events.clear()

        val manager = EmbeddedContentManager(
            session = session,
            fileIdFactory = sequenceFileIds("font_new"),
        )
        val replacement = validFontBytes(2)

        val result = manager.importFont("New", replacement)

        assertTrue(result is FontImportResult.Imported)
        val manifest = (result as FontImportResult.Imported).manifest
        assertNotEquals("font_old", manifest.fileId)
        assertEquals("font_new_1", manifest.fileId)
        assertArrayEquals(replacement, storage.files[manifest.fileId])
        assertFalse(storage.files.containsKey("font_old"))
        assertEquals(
            listOf("write:font_new_1", "publish-font", "delete:font_old"),
            storage.events,
        )
    }

    @Test
    fun `font replacement rolls back the new file when the manifest cannot be published`() {
        val storage = MemoryStorage()
        val session = EmbeddedConfigurationSession(storage)
        val oldBytes = validFontBytes(3)
        storage.files["font_old"] = oldBytes
        session.saveFontManifest(
            LyricsFontManifest(
                enabled = true,
                fileId = "font_old",
                displayName = "Old",
                sizeBytes = oldBytes.size.toLong(),
                sha256 = FontFilePolicy.sha256(oldBytes),
            ),
        )
        storage.events.clear()
        storage.failFontPublish = true

        val result = EmbeddedContentManager(
            session = session,
            fileIdFactory = sequenceFileIds("font_new"),
        ).importFont("New", validFontBytes(4))

        assertTrue(result is FontImportResult.Failed)
        assertFalse(storage.files.containsKey("font_new_1"))
        assertArrayEquals(oldBytes, storage.files["font_old"])
        assertEquals("font_old", session.settings().fontManifest.fileId)
        assertEquals(
            listOf("write:font_new_1", "publish-font", "delete:font_new_1"),
            storage.events,
        )
    }

    @Test
    fun `lyrics can be created read updated enabled and deleted through the facade`() {
        val storage = MemoryStorage()
        val manager = EmbeddedContentManager(
            session = EmbeddedConfigurationSession(storage),
            fileIdFactory = sequenceFileIds("lyrics_file"),
        )

        val first = manager.addLyrics(101L, "First", ttml("first"))
        val second = manager.addLyrics(202L, "Second", ttml("second"))

        assertEquals(listOf(101L, 202L), manager.listLyrics().map(CustomLyricsEntry::appleMusicId))
        assertEquals(ttml("first"), manager.readLyrics(101L))
        assertTrue(first is CustomLyricsSaveResult.Saved)
        assertTrue(second is CustomLyricsSaveResult.Saved)

        val oldFirstFileId = (first as CustomLyricsSaveResult.Saved).entry.fileId
        val updated = manager.updateLyrics(101L, "First updated", ttml("updated"), enabled = false)

        assertTrue(updated is CustomLyricsSaveResult.Saved)
        val updatedEntry = (updated as CustomLyricsSaveResult.Saved).entry
        assertNotEquals(oldFirstFileId, updatedEntry.fileId)
        assertFalse(storage.files.containsKey(oldFirstFileId))
        assertEquals(ttml("updated"), manager.readLyrics(101L))
        assertFalse(manager.listLyrics().single { it.appleMusicId == 101L }.enabled)

        val enabled = manager.setLyricsEnabled(101L, true)
        assertTrue(enabled is EmbeddedLyricsMutationResult.Updated)
        assertTrue(manager.listLyrics().single { it.appleMusicId == 101L }.enabled)

        val deleted = manager.deleteLyrics(202L)
        assertTrue(deleted is EmbeddedLyricsMutationResult.Updated)
        assertEquals(listOf(101L), manager.listLyrics().map(CustomLyricsEntry::appleMusicId))
        assertEquals(null, manager.readLyrics(202L))
    }

    @Test
    fun `multi id lyric save enable and delete are one host transaction`() {
        val storage = MemoryStorage()
        val manager = EmbeddedContentManager(
            session = EmbeddedConfigurationSession(storage),
            fileIdFactory = sequenceFileIds("lyrics_multi"),
        )

        val saved = manager.saveLyrics(
            CustomLyricsMultiIdDraft(
                appleMusicIds = listOf(601L, 602L),
                displayName = "Grouped",
                ttml = ttml("grouped"),
                source = CustomLyricsSources.MANUAL,
            ),
        )

        assertTrue(saved is CustomLyricsBatchSaveResult.Saved)
        assertEquals(listOf(601L, 602L), manager.listLyrics().map(CustomLyricsEntry::appleMusicId))
        assertEquals(ttml("grouped"), manager.readLyrics(601L))
        assertEquals(ttml("grouped"), manager.readLyrics(602L))

        val disabled = manager.setLyricsEnabled(listOf(601L, 602L), false)
        assertTrue(disabled is EmbeddedLyricsMutationResult.Updated)
        assertTrue(manager.listLyrics().all { !it.enabled })

        val deleted = manager.deleteLyrics(listOf(601L, 602L))
        assertTrue(deleted is EmbeddedLyricsMutationResult.Updated)
        assertTrue(manager.listLyrics().isEmpty())
        assertTrue(storage.files.keys.none { it.startsWith("lyrics_multi_") })
    }

    @Test
    fun `online import result stays in its source cache and out of the manual list`() {
        val manager = EmbeddedContentManager(
            session = EmbeddedConfigurationSession(MemoryStorage()),
            fileIdFactory = sequenceFileIds("lyrics_online"),
        )

        val result = manager.importOnlineLyrics(
            appleMusicId = 303L,
            displayName = "Online",
            imported = CustomLyricsOnlineImportResult.Imported(
                ttml = ttml("online"),
                source = CustomLyricsSources.AMLL,
            ),
        )

        assertTrue(result is CustomLyricsSaveResult.Saved)
        val entry = (result as CustomLyricsSaveResult.Saved).entry
        assertEquals(CustomLyricsSources.AMLL, entry.source)
        assertTrue(manager.listLyrics().isEmpty())
        assertEquals(null, manager.readLyrics(303L))
        assertEquals(ttml("online"), manager.sourceCache.readCandidate(303L, CustomLyricsSources.AMLL)?.ttml)
    }

    @Test
    fun `backup and restore round trip lyric files with fresh file ids`() {
        val sourceStorage = MemoryStorage()
        val source = EmbeddedContentManager(
            session = EmbeddedConfigurationSession(sourceStorage),
            fileIdFactory = sequenceFileIds("lyrics_source"),
        )
        source.addLyrics(401L, "One", ttml("one"))
        source.addLyrics(402L, "Two", ttml("two"))

        val backup = ByteArrayOutputStream()
        val backupResult = source.backupLyrics(backup)

        assertEquals(CustomLyricsBackupEncodeResult.Encoded(2), backupResult)

        val restoredStorage = MemoryStorage()
        val restored = EmbeddedContentManager(
            session = EmbeddedConfigurationSession(restoredStorage),
            fileIdFactory = sequenceFileIds("lyrics_restored"),
        )
        val restoreResult = restored.restoreLyrics(ByteArrayInputStream(backup.toByteArray()))

        assertTrue(restoreResult is CustomLyricsRestoreResult.Restored)
        assertEquals(listOf(401L, 402L), restored.listLyrics().map(CustomLyricsEntry::appleMusicId))
        assertEquals(ttml("one"), restored.readLyrics(401L))
        assertEquals(ttml("two"), restored.readLyrics(402L))
        assertTrue(restored.listLyrics().all { it.fileId.startsWith("lyrics_restored_") })
        assertTrue(source.listLyrics().none { it.fileId in restoredStorage.files.keys })
        assertTrue(restoredStorage.events.indexOf("publish-index") > restoredStorage.events.indexOf("write:lyrics_restored_1"))
    }

    @Test
    fun `keep existing restore preserves a conflicting current lyric`() {
        val backupSource = EmbeddedContentManager(
            EmbeddedConfigurationSession(MemoryStorage()),
            fileIdFactory = sequenceFileIds("backup"),
        )
        backupSource.addLyrics(501L, "Backup", ttml("backup"))
        val backup = ByteArrayOutputStream()
        backupSource.backupLyrics(backup)

        val target = EmbeddedContentManager(
            EmbeddedConfigurationSession(MemoryStorage()),
            fileIdFactory = sequenceFileIds("target"),
        )
        target.addLyrics(501L, "Current", ttml("current"))

        val result = target.restoreLyrics(
            ByteArrayInputStream(backup.toByteArray()),
            CustomLyricsRestorePolicy.KEEP_EXISTING,
        )

        assertTrue(result is CustomLyricsRestoreResult.Restored)
        assertEquals(ttml("current"), target.readLyrics(501L))
        assertEquals("Current", target.listLyrics().single().displayName)
    }

    @Test fun platformBindingsSurviveCacheClearAndCanBeRemovedIndependently() {
        val storage = MemoryStorage()
        fun store() = EmbeddedContentManager(EmbeddedConfigurationSession(storage), sequenceFileIds("recording")).sourceCache
        val qq = CustomLyricsSources.QQ_MUSIC
        val ncm = CustomLyricsSources.NETEASE
        val song = PlatformSong("123", "Title", "Artist", "Album", 90_000)
        val other = song.copy(id = "001234567890ab")
        val source = store()
        assertTrue(source.setPreferredSource(42, qq, qq, other))
        assertTrue(source.setPreferredSource(42, ncm, ncm, song))
        assertTrue(source.writeCandidate(42, AutoLyricsCandidate(ncm, ttml("abc"), platformId = "123")))
        val reopened = store()
        assertEquals("123", reopened.readCandidate(42, ncm)?.platformId)
        assertEquals(ncm, reopened.preferredSource(42))
        assertEquals(song, reopened.matchedSong(42, ncm))
        assertTrue(reopened.clear())
        assertTrue(reopened.entries().isEmpty())
        assertTrue(reopened.setPreferredSource(42, null, qq, null))
        assertEquals(null, store().matchedSong(42, qq))
        assertEquals(song, store().matchedSong(42, ncm))
        assertEquals(null, store().matchedSong(43, ncm))
    }

    @Test fun manualRecordingSelectionOnlyCommitsPlayableCurrentResults() {
        val storage = MemoryStorage()
        val manager = EmbeddedContentManager(EmbeddedConfigurationSession(storage), sequenceFileIds("match"))
        val inline = java.util.concurrent.Executor { it.run() }
        var enabled = true
        var answer = """{"code":200,"lrc":{"lyric":"[00:01]Test"}}"""
        var requests = 0
        val http = object : LyricHttpTransport {
            override fun get(url: String): String {
                requests++
                return answer
            }
        }
        val ncm = CustomLyricsSources.NETEASE
        val runtime = EmbeddedLyricsPlaybackRuntime(manager, {
            ModuleSettings(customLyricsEnabled = true, fallbackLyricsEnabled = enabled)
        }, inline, { _, _ -> error("wrong path") }, { _, _ -> emptyMap() },
            FileLlmLyricsCache(java.io.File("unused")), inline, PlatformLyricsClient(http, { enabled }))
        val song = PlatformSong("7", "Title", "Singer", "Album", 180_000)
        runtime.onSongChanged(42)
        runtime.bind({ _, _ -> Any() }, { true }, {})
        runtime.matchSong(42, ncm, song)
        assertEquals(null, runtime.preferredSource(42))
        assertEquals(LyricsPlaybackSources.AUTOMATIC, runtime.snapshot(42).preferredSource)
        assertEquals(song, runtime.matchedSong(42, ncm))
        assertEquals(song.id, manager.sourceCache.readCandidate(42, ncm)?.platformId)
        storage.failMatch = true
        runtime.matchSong(42, ncm, song.copy(id = "8"))
        assertEquals(song, runtime.matchedSong(42, ncm))
        assertEquals(song.id, manager.sourceCache.readCandidate(42, ncm)?.platformId)
        storage.failMatch = false
        answer = """{"code":200,"uncollected":true}"""
        runtime.matchSong(42, ncm, song.copy(id = "8"))
        assertEquals(song, runtime.matchedSong(42, ncm))
        runtime.selectSource(42, ncm)
        assertEquals(ncm, runtime.preferredSource(42))
        enabled = false
        runtime.onSettingsChanged()
        assertEquals(null, runtime.preferredSource(42))
        assertEquals(LyricsPlaybackSources.AUTOMATIC, runtime.snapshot(42).preferredSource)
        runtime.selectSource(42, ncm)
        assertEquals(3, requests)
        enabled = true
        runtime.onSettingsChanged()
        assertEquals(ncm, runtime.preferredSource(42))
        runtime.matchSong(42, ncm, null)
        assertEquals(null, runtime.preferredSource(42))
        assertEquals(null, runtime.matchedSong(42, ncm))
        assertEquals(null, manager.sourceCache.readCandidate(42, ncm))
        runtime.close()
    }

    private fun validFontBytes(marker: Int): ByteArray = byteArrayOf(0, 1, 0, 0, marker.toByte())

    private fun ttml(text: String): String =
        "<tt><body><p><span>$text</span></p></body></tt>"

    private fun sequenceFileIds(prefix: String): (String) -> String {
        var sequence = 0
        return {
            sequence += 1
            "${prefix}_$sequence"
        }
    }

    private class MemoryStorage : EmbeddedConfigurationStorage {
        val storedValues = linkedMapOf<String, Any>()
        val files = linkedMapOf<String, ByteArray>()
        val events = mutableListOf<String>()
        var failFontPublish = false
        var failMatch = false

        override fun values(): Map<String, *> = storedValues.toMap()

        override fun openFile(name: String): InputStream? =
            files[name]?.copyOf()?.let(::ByteArrayInputStream)

        override fun writeValues(values: Map<String, Any>, synchronous: Boolean): Boolean {
            val isFontPublish = values.containsKey("lyrics_font_file_id")
            val isIndexPublish = values.containsKey("custom_lyrics_index_file_id")
            events += when {
                isFontPublish -> "publish-font"
                isIndexPublish -> "publish-index"
                else -> "values"
            }
            if (isFontPublish && failFontPublish) return false
            if (failMatch && "lyrics_platform_matches" in values) return false
            storedValues.putAll(values)
            return true
        }

        override fun removeValues(keys: Set<String>, synchronous: Boolean): Boolean {
            keys.forEach(storedValues::remove)
            return true
        }

        override fun writeFile(name: String, bytes: ByteArray): Boolean {
            events += "write:$name"
            files[name] = bytes.copyOf()
            return true
        }

        override fun deleteFile(name: String): Boolean {
            events += "delete:$name"
            return files.remove(name) != null
        }
    }
}
