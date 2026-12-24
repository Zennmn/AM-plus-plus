package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleCollectionMetadataHooksTest {
    private val alias = Alias("修正歌名", "修正艺人", "ja-JP", "修正专辑")

    @Test fun singleRefresh() {
        val h = Harness()
        h.drain()
        h.requests.clear()
        val rows = h.viewModel.rowUpdates

        h.aliases[SONG] = alias
        h.hooks.refresh(SONG)
        h.drain()

        assertEquals(alias.title, h.viewModel.rows[SONG])
        assertEquals(rows + 1, h.viewModel.rowUpdates)
        assertNull(h.hooks.allowDistinct(h.viewModel.data))
        h.drain()
        assertEquals(rows + 1, h.viewModel.rowUpdates)
    }

    @Test fun batchRefresh() {
        val h = Harness(listOf("song-a", "song-b"))
        h.drain()
        h.requests.clear()
        val rows = h.viewModel.rowUpdates

        h.aliases["song-a"] = alias
        h.aliases["song-b"] = alias
        h.hooks.refresh("song-a")
        h.hooks.refresh("song-b")
        assertEquals(1, h.queue.pendingSizeForTests())
        h.drain()

        assertEquals(rows + 1, h.viewModel.rowUpdates)
        assertEquals(alias.title, h.viewModel.rows["song-a"])
        assertEquals(alias.title, h.viewModel.rows["song-b"])
    }

    @Test fun headerAndRows() {
        val h = Harness()
        h.drain()
        h.requests.clear()
        val header = h.viewModel.headerUpdates
        val footer = h.viewModel.footerUpdates
        val rows = h.viewModel.rowUpdates

        h.aliases[ALBUM] = alias
        h.aliases[SONG] = alias
        h.hooks.refresh(SONG)
        h.drain()

        assertEquals(alias.album, h.viewModel.header)
        assertEquals(alias.album, h.viewModel.footer)
        assertEquals(alias.title, h.viewModel.rows[SONG])
        assertEquals(header + 1, h.viewModel.headerUpdates)
        assertEquals(footer + 1, h.viewModel.footerUpdates)
        assertEquals(rows + 1, h.viewModel.rowUpdates)
    }

    @Test fun modeSwitchAndOff() {
        val h = Harness()
        h.drain()
        h.aliases[ALBUM] = alias
        h.aliases[SONG] = alias
        h.hooks.refreshAll()
        h.drain()
        assertEquals(alias.title, h.viewModel.rows[SONG])
        assertEquals(alias.album, h.viewModel.header)

        val next = Alias("切替歌名", "切替艺人", "zh-TW", "切替专辑")
        h.aliases[ALBUM] = next
        h.aliases[SONG] = next
        h.hooks.refreshAll()
        h.drain()
        assertEquals(next.title, h.viewModel.rows[SONG])
        assertEquals(next.album, h.viewModel.header)

        val rows = h.viewModel.rowUpdates
        val header = h.viewModel.headerUpdates
        h.aliases[ALBUM] = null
        h.aliases[SONG] = null
        h.hooks.refreshAll()
        h.drain()
        assertEquals("Original row", h.viewModel.rows[SONG])
        assertEquals("Original album", h.viewModel.header)
        assertEquals(rows + 1, h.viewModel.rowUpdates)
        assertEquals(header + 1, h.viewModel.headerUpdates)
        h.drain()
        assertEquals(rows + 1, h.viewModel.rowUpdates)
        assertEquals(header + 1, h.viewModel.headerUpdates)
    }

    @Test fun clearStopsRefresh() {
        val h = Harness()
        h.drain()
        h.aliases[SONG] = alias
        h.hooks.refresh(SONG)
        h.hooks.clear(h.viewModel)
        h.drain()
        assertEquals("Original row", h.viewModel.rows[SONG])
        val rows = h.viewModel.rowUpdates

        h.hooks.refresh(SONG)
        h.hooks.refreshAll()
        h.drain()
        assertEquals(rows, h.viewModel.rowUpdates)
        assertEquals(0, h.queue.pendingSizeForTests())
    }

    @Test fun transformScope() {
        val h = Harness()
        assertFalse(h.hooks.record("outside", alias))
        h.hooks.begin(h.viewModel)
        assertTrue(h.hooks.record(SONG, alias))
        h.hooks.end()
        h.drain()
        assertEquals(setOf(ALBUM, SONG), h.requests.single().toSet())
        assertFalse(h.hooks.record("outside", alias))
    }

    @Test fun staleMidTransformTriggersRefresh() {
        val h = Harness(songs = listOf("1", "2"))
        h.drain()
        // Simulate a new ViewModel whose first track transform reads "1" as null, then "1"
        // resolves on the main thread before end() indexes it into byId.
        val late = Fixture(listOf("1", "2"))
        h.hooks.begin(late)
        h.hooks.record("1", null)
        h.aliases["1"] = alias
        h.hooks.refresh("1")
        h.hooks.record("2", null)
        h.hooks.end()
        h.drain()
        assertEquals(alias.title, late.rows["1"])
        assertEquals(1, late.rowUpdates)
    }

    private class Fixture(val songs: List<String>) {
        val data = Any()
        val rows = linkedMapOf<String, String>().apply { songs.forEach { put(it, "Original row") } }
        var header = "Original album"
        var footer = "Original album"
        var headerUpdates = 0
        var footerUpdates = 0
        var rowUpdates = 0
    }

    private inner class Harness(
        songs: List<String> = listOf(SONG),
    ) {
        val viewModel = Fixture(songs)
        val aliases = mutableMapOf<String, Alias?>()
        val requests = mutableListOf<Collection<String>>()
        val queue = AppleInAppMetadataRefreshQueue(
            postToMain = { it() },
            frameScheduler = MetadataFrameScheduler { },
            nowNanos = { 0L },
        )
        val hooks: AppleCollectionMetadataHooks

        init {
            hooks = AppleCollectionMetadataHooks(
                queue,
                { aliases[it] },
                { requests += it },
                publishHeader = { publishHeader(it as Fixture) },
                publishFooter = { publishFooter(it as Fixture) },
                refreshTracks = { viewModel ->
                    val fixture = viewModel as Fixture
                    if (hooks.allowDistinct(fixture.data) == false) convertRows(fixture)
                },
                currentData = { (it as Fixture).data },
            )
            publishHeader(viewModel)
            publishFooter(viewModel)
            convertRows(viewModel)
        }

        fun publishHeader(fixture: Fixture) {
            hooks.begin(fixture)
            hooks.record(ALBUM, aliases[ALBUM])
            fixture.headerUpdates += 1
            fixture.header = aliases[ALBUM]?.album ?: "Original album"
            hooks.end()
        }

        fun publishFooter(fixture: Fixture) {
            hooks.begin(fixture)
            hooks.record(ALBUM, aliases[ALBUM])
            fixture.footerUpdates += 1
            fixture.footer = aliases[ALBUM]?.album ?: "Original album"
            hooks.end()
        }

        fun convertRows(fixture: Fixture) {
            hooks.begin(fixture)
            fixture.songs.forEach { id ->
                hooks.record(id, aliases[id])
                fixture.rows[id] = aliases[id]?.title ?: "Original row"
            }
            fixture.rowUpdates += 1
            hooks.end()
        }

        fun drain() { queue.drainNowForTests() }
    }

    private companion object {
        const val ALBUM = "album"
        const val SONG = "song"
    }
}
