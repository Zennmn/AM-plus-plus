package dev.amenhancer.module.hook

import android.app.Activity
import android.os.Handler
import dev.amenhancer.module.CurrentSongDetails
import io.github.zennmn.lyrickt.TtmlLyricsParser
import kotlinx.coroutines.runBlocking
import org.robolectric.Robolectric
import android.os.Looper
import dev.amenhancer.module.model.CustomLyricsSources
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class LyricsResultSubmissionBridgeTest {
    private enum class PronunciationLayout { LYRICS, TRANSLITERATION, PRONUNCIATION }

    private fun awaitMain(ready: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!ready() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(ready())
    }

    @Test
    fun `device overrides global before source and local ec3 compensation`() {
        assertEquals(150L, componentOffsetMs(true, true, -250L, true, 400L, 300, 0))
        assertEquals(450L, componentOffsetMs(true, true, -250L, true, 400L, 300, null))
        assertEquals(200L, componentOffsetMs(true, false, -250L, true, 400L, 300, -200))
        assertEquals(300L, componentOffsetMs(true, false, -250L, false, 400L, 300, null))
        assertEquals(0L, componentOffsetMs(false, true, -250L, true, 400L, 300, -200))
        assertEquals(4294967294L, componentOffsetMs(true, true, Int.MAX_VALUE.toLong(), false, 0L, Int.MAX_VALUE))
    }

    @Test
    fun userOffsetSurvivesCodecChangesAndBothOffsetsClearOutsideTheSong() {
        assertEquals(150L, componentOffsetMs(true, true, -250L, true, 400L))
        assertEquals(-250L, componentOffsetMs(true, true, -250L, false, 400L))
        assertEquals(400L, componentOffsetMs(true, false, -250L, true, 400L))
        assertEquals(0L, componentOffsetMs(false, true, -250L, true, 400L))
    }

    @Test fun standaloneSelectsBeforeNativeAndIgnoresUnrelatedAndSupersededWrites() {
        var manual = true
        val original = Pointer(SONG_ID)
        val observations = TtmlTimingObservationRegistry()
        observations.record(original, TtmlTimingPolicy.metadataOf(WORD_TTML), SONG_ID, WORD_TTML)
        val main = shadowOf(Looper.getMainLooper())
        LookupFixture { _, native ->
            if (manual) LyricsDocumentSelection(replacement, false, CustomLyricsSources.MANUAL)
            else LyricsDocumentSelection(native, false)
        }.use { fixture ->
            val activity = Robolectric.buildActivity(Activity::class.java).create().get()
            assertTrue(fixture.directReplacement.song.lines.isNotEmpty())
            val song = TargetCurrentSong(Any(), CurrentSongDetails(SONG_ID))
            fixture.cache.publish(song.item, song.details)
            val model = fixture.fragment.model
            StandaloneLyricsReceiver(activity, fixture.bridge, null, observations, { false }, {}).use { receiver ->
                fun load(queue: Long, write: () -> Unit) {
                    model.write = write
                    fixture.bridge.load(receiver, model, song, SONG_ID, queue, "en")
                }
                fun state() = receiver.state(SONG_ID, null)
                fun available(): PlaybackLyrics.Available {
                    val deadline = System.nanoTime() + 3_000_000_000L
                    while (!receiver.hasDocument && System.nanoTime() < deadline) {
                        main.idle()
                        Thread.sleep(5)
                    }
                    return state() as PlaybackLyrics.Available
                }
                load(1) {}
                val selected = available()
                assertSame(fixture.directReplacement.song, selected.song)
                assertEquals(null, model.result.getValue())
                fixture.submit(null) // Unrelated panel using the same shared VM.
                main.idle()
                assertSame(selected.song, available().song)
                load(2) { fixture.submit(null) }
                main.idle()
                assertSame(selected.song, available().song)
                manual = false
                load(3) { fixture.submit(original) }
                load(4) {}
                main.idle()
                assertSame(PlaybackLyrics.Pending, state())
                assertTrue(fixture.bridge.awaitingNative(SONG_ID))
                assertFalse(fixture.bridge.awaitingNative(SONG_ID + 1))
                load(5) { fixture.submit(original) }
                main.idle()
                assertFalse(fixture.bridge.awaitingNative(SONG_ID))
                assertTrue(available().song.lines.isNotEmpty())
                load(6) { fixture.submit(null) }
                main.idle()
                assertSame(PlaybackLyrics.Missing, state())
                assertFalse(fixture.bridge.awaitingNative(SONG_ID))
                assertTrue(fixture.fragment.installs.isEmpty())
                val unmodifiedNative = model.result.getValue()
                val retiredWrite = fixture.standaloneLoad()
                load(7) { fixture.captureStandaloneLoad() }
                receiver.reset()
                retiredWrite { fixture.submit(original) }
                assertSame(unmodifiedNative, model.result.getValue())
                fixture.submit(original)
                assertSame(original, model.result.getValue()?.first)
            }
        }
    }

    @Test fun firstFrameStripsCreditsForAutomaticAndExplicitPlatformSources() {
        val details = CurrentSongDetails(SONG_ID, "Day", "Singer")
        val xml = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
            <body><div><p begin="0" end="1">Day - Singer</p><p begin="1" end="2">作词：甲</p>
            <p begin="2" end="3">作曲：乙</p><p begin="17.638" end="18"><span begin="17.638" end="18">Day</span></p>
            <p begin="20" end="21">吉他：丙</p><p begin="21" end="22">Mixed by D</p></div></body></tt>"""
        val original = Pointer(SONG_ID)
        val observations = TtmlTimingObservationRegistry()
        observations.record(original, TtmlTimingPolicy.metadataOf(xml), SONG_ID, xml)
        val document = OpaqueTtmlParser.Document(xml, runBlocking { TtmlLyricsParser.parse(xml) })
        LookupFixture { _, native -> LyricsDocumentSelection(native, false) }.use { fixture ->
            fixture.cache.publish(Any(), details)
            val activity = Robolectric.buildActivity(Activity::class.java).create().get()
            var updates = 0
            StandaloneLyricsReceiver(activity, fixture.bridge, null, observations, { false }, { updates++ }).use { receiver ->
                fun show(source: String, automatic: Boolean): PlaybackLyrics.Available {
                    val native = source == CustomLyricsSources.AM_NATIVE
                    val selection = LyricsDocumentSelection(if (native) original else fixture.replacement,
                        false, source, automatic)
                    receiver.accept(SONG_ID, selection, document.takeUnless { native }, original, true)
                    awaitMain { receiver.hasDocument }
                    return receiver.state(SONG_ID, null) as PlaybackLyrics.Available
                }
                for (source in listOf(CustomLyricsSources.AM_NATIVE, CustomLyricsSources.AMLL)) {
                    val shown = show(source, automatic = true).song
                    assertEquals("Day", shown.lines.single().main.text)
                    assertEquals(17638L, shown.lines.single().begin)
                    assertEquals(6, show(source, automatic = false).song.lines.size)
                    assertEquals(1, show(source, automatic = true).song.lines.size)
                }
                assertSame(document.song, show(CustomLyricsSources.MANUAL, automatic = false).song)
                for (source in listOf(CustomLyricsSources.NETEASE, CustomLyricsSources.QQ_MUSIC)) {
                    receiver.reset()
                    val first = show(source, automatic = false).song
                    assertEquals("Day", first.lines.single().main.text)
                    assertEquals(17638L, first.lines.single().begin)
                    assertSame(first, show(source, automatic = true).song)
                    assertSame(first, show(source, automatic = false).song)
                }
                assertEquals(6, document.song.lines.size)
                val displayed = (receiver.state(SONG_ID, null) as PlaybackLyrics.Available).song
                val refreshedXml = xml.removeRange(xml.indexOf("<p begin=\"0\""), xml.indexOf("<p begin=\"17.638\""))
                val refreshed = OpaqueTtmlParser.Document(refreshedXml, runBlocking { TtmlLyricsParser.parse(refreshedXml) })
                val before = updates
                val selection = LyricsDocumentSelection(fixture.replacement, false, CustomLyricsSources.QQ_MUSIC)
                receiver.accept(SONG_ID, selection, refreshed, original, true)
                assertTrue(receiver.hasDocument)
                awaitMain { updates > before }
                assertSame(displayed, (receiver.state(SONG_ID, null) as PlaybackLyrics.Available).song)
                val changedXml = refreshedXml.replace(">Day</span>", ">New</span>")
                val changed = OpaqueTtmlParser.Document(changedXml, runBlocking { TtmlLyricsParser.parse(changedXml) })
                receiver.accept(SONG_ID, selection, changed, original, true)
                assertTrue(receiver.hasDocument)
                awaitMain { (receiver.state(SONG_ID, null) as PlaybackLyrics.Available).song.lines.single().main.text == "New" }
            }
        }
    }

    @Test fun automaticUpgradeKeepsThePreviousSongVisibleUntilTheReplacementIsReady() {
        fun document(body: String): OpaqueTtmlParser.Document {
            val text = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>
                <p begin="1" end="3">$body</p></div></body></tt>"""
            return OpaqueTtmlParser.Document(text, runBlocking { TtmlLyricsParser.parse(text) })
        }
        LookupFixture { _, native -> LyricsDocumentSelection(native, false) }.use { fixture ->
            val activity = Robolectric.buildActivity(Activity::class.java).create().get()
            StandaloneLyricsReceiver(activity, fixture.bridge, null, TtmlTimingObservationRegistry(),
                { false }, {}).use { receiver ->
                val cached = LyricsDocumentSelection(fixture.replacement, false, CustomLyricsSources.QQ_MUSIC, true)
                val next = cached.copy(source = CustomLyricsSources.AM_LYRICS)
                val first = document("First")
                val second = document("Second")
                fun visible() = (receiver.state(SONG_ID, null) as PlaybackLyrics.Available).song
                receiver.accept(SONG_ID, cached, first, null, true)
                awaitMain { receiver.hasDocument }
                val original = visible()
                receiver.accept(SONG_ID, next, second, null, true)
                assertSame(original, visible())
                awaitMain { visible().lines.single().main.text == "Second" }
                receiver.accept(SONG_ID + 1, cached, first, null, true)
                assertFalse(receiver.hasDocument)
            }
        }
    }

    @Test fun sameSourceKeepsTheVisibleLyricsUntilNewAnnotationsAreReady() {
        val xml = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>
            <p begin="1" end="3">Morning</p></div></body></tt>"""
        val updated = xml.replace("Morning", """Morning<span xmlns:ttm="http://www.w3.org/ns/ttml#metadata" ttm:role="x-translation">清晨</span>""")
        fun document(text: String) = OpaqueTtmlParser.Document(text, runBlocking { TtmlLyricsParser.parse(text) })
        LookupFixture { _, native -> LyricsDocumentSelection(native, false) }.use { fixture ->
            val activity = Robolectric.buildActivity(Activity::class.java).create().get()
            StandaloneLyricsReceiver(activity, fixture.bridge, null, TtmlTimingObservationRegistry(),
                { false }, {}).use { receiver ->
                val selection = LyricsDocumentSelection(fixture.replacement, false, CustomLyricsSources.MANUAL)
                val original = document(xml)
                val enhanced = document(updated)
                receiver.accept(SONG_ID, selection, original, null, true)
                awaitMain { receiver.hasDocument }
                receiver.accept(SONG_ID, selection, enhanced, null, true)
                assertTrue(receiver.hasDocument)
                assertSame(original.song, (receiver.state(SONG_ID, null) as PlaybackLyrics.Available).song)
                awaitMain { receiver.availableAnnotations(false).translation }
                assertEquals("清晨", (receiver.state(SONG_ID, null) as PlaybackLyrics.Available).song.lines.single().main.translation)
            }
        }
    }

    @Test fun standaloneKeepsPrimaryPronunciationWhenHidingOriginalAndDiscardsTheOldPreferenceRead() {
        val initial = LyricSelection(translation = true, pronunciation = true, layout = PronunciationLayout.PRONUNCIATION)
        val persisted = AtomicReference(initial)
        val delayRead = AtomicBoolean(false)
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        LookupFixture { _, native ->
            LyricsDocumentSelection(native, false)
        }.use { fixture ->
            val activity = Robolectric.buildActivity(Activity::class.java).create().get()
            val document = fixture.directReplacement.let { base ->
                val line = base.song.lines.single()
                base.copy(song = base.song.copy(lines = listOf(line.copy(main = line.main.copy(pronunciation = "hello")))))
            }
            StandaloneLyricsReceiver(activity, fixture.bridge, null, TtmlTimingObservationRegistry(), { false }, {}, {
                val prefs = persisted.get()
                val read = readLyricSelection(PronunciationLayout.LYRICS) { key, default ->
                    when (key) {
                        "lyricDisplayKey" -> prefs.layout?.ordinal ?: default
                        "translationKey" -> prefs.translation
                        "pronunciationKey" -> prefs.pronunciation
                        else -> error(key)
                    }
                }
                if (delayRead.getAndSet(false)) {
                    readStarted.countDown()
                    check(releaseRead.await(3, TimeUnit.SECONDS))
                }
                read
            }).use { receiver ->
                fun show(songId: Long): PlaybackLyrics.Available {
                    receiver.accept(songId, LyricsDocumentSelection(fixture.replacement, false, CustomLyricsSources.MANUAL),
                        document, null, true)
                    awaitMain { receiver.hasDocument }
                    return receiver.state(songId, null) as PlaybackLyrics.Available
                }
                val loaded = receiver.refreshSelection()
                awaitMain { loaded.isCompleted }
                assertTrue(show(SONG_ID).pronunciation)
                delayRead.set(true)
                val old = receiver.refreshSelection()
                try {
                    assertTrue(readStarted.await(3, TimeUnit.SECONDS))
                    receiver.toggleAnnotation(TabletTranslationAction.PRONUNCIATION) { persisted.set(initial.copy(pronunciation = it)) }
                    val immediate = receiver.state(SONG_ID, null) as PlaybackLyrics.Available
                    assertFalse(immediate.pronunciation)
                    assertTrue(immediate.pronunciationAsPrimary)
                    receiver.reset()
                } finally {
                    releaseRead.countDown()
                }
                awaitMain { old.isCompleted }
                val next = show(SONG_ID + 1)
                assertEquals(initial.copy(pronunciation = false), persisted.get())
                assertFalse(next.pronunciation)
                assertTrue(next.pronunciationAsPrimary)
                // The settings list writes only the layout ordinal, without a native Fragment observer.
                for (layout in listOf(PronunciationLayout.LYRICS, PronunciationLayout.TRANSLITERATION)) {
                    persisted.set(persisted.get().copy(layout = layout))
                    val refresh = receiver.refreshSelection()
                    awaitMain { refresh.isCompleted }
                    val refreshed = receiver.state(SONG_ID + 1, null) as PlaybackLyrics.Available
                    assertEquals(layout != PronunciationLayout.LYRICS, refreshed.pronunciationAsPrimary)
                    assertFalse(refreshed.pronunciation)
                    assertEquals(persisted.get(), receiver.selection)
                }
            }
        }
    }

    @Test fun restoredFragmentDoesNotInstallStandaloneWritesToItsSharedModel() {
        LookupFixture(attachNativeObserver = true) { _, native ->
            LyricsDocumentSelection(native, false)
        }.use { fixture ->
            val activity = Robolectric.buildActivity(Activity::class.java).create().get()
            val song = TargetCurrentSong(Any(), CurrentSongDetails(SONG_ID))
            fixture.cache.publish(song.item, song.details)
            val model = fixture.fragment.model
            val native = Pointer(SONG_ID)
            StandaloneLyricsReceiver(activity, fixture.bridge, null, TtmlTimingObservationRegistry(), { false }, {}).use { receiver ->
                model.write = { fixture.submit(null) }
                fixture.bridge.load(receiver, model, song, SONG_ID, 1, "en")
                shadowOf(Looper.getMainLooper()).idle()
                assertSame(PlaybackLyrics.Missing, receiver.state(SONG_ID, null))
                assertTrue(fixture.fragment.installs.isEmpty())
                fixture.submit(native)
                assertSame(native, fixture.fragment.installs.single())
                assertSame(PlaybackLyrics.Missing, receiver.state(SONG_ID, null))
            }
        }
    }

    private inner class LookupFixture(
        attachNativeObserver: Boolean = false,
        select: LookupFixture.(Long, Any?) -> LyricsDocumentSelection,
    ) : AutoCloseable {
        val fragment = Fragment()
        val replacement = Pointer(SONG_ID)
        val cache = CurrentSongIdentityCache()
        val directReplacement = OpaqueTtmlParser.Document(WORD_TTML,
            runBlocking { TtmlLyricsParser.parse(WORD_TTML, "en") })
        val bridge: LyricsResultSubmissionBridge = construct(
            contract(),
            cache,
            { id: Long, native: Any? -> select(this, id, native) },
            { value: Any? -> value is Pointer },
            { value: Any -> directReplacement.takeIf { value === replacement } },
            { _: String -> },
            Handler(Looper.getMainLooper()),
        )
        private val resultSetMethod = Result::class.java.getDeclaredMethod("setValue", Pair::class.java)
        private val resultHook = LyricsResultSubmissionBridge::class.java.getDeclaredField("standaloneWriteHook")
            .apply { isAccessible = true }.get(bridge) as ModernMethodHook

        init {
            if (attachNativeObserver) fragment.model.result.observe = { (pointer) -> fragment.installs += pointer }
        }

        @Suppress("UNCHECKED_CAST")
        private val loading = LyricsResultSubmissionBridge::class.java.getDeclaredField("loading")
            .apply { isAccessible = true }.get(bridge) as ThreadLocal<Any>
        private var retiredLoad: Any? = null
        fun captureStandaloneLoad() { retiredLoad = checkNotNull(loading.get()) }
        fun standaloneLoad(): (() -> Unit) -> Unit = { write ->
            loading.set(checkNotNull(retiredLoad))
            try { write() } finally { loading.remove() }
        }

        fun submit(pointer: Pointer?) {
            val result = fragment.model.result
            val param = construct<ModernMethodHook.MethodHookParam>(resultSetMethod, result, arrayOf<Any?>(pointer to null))
            resultHook.beforeHookedMethod(param)
            try {
                val early = param.javaClass.getDeclaredField("returnEarly").apply { isAccessible = true }
                if (!early.getBoolean(param)) resultSetMethod.invoke(result, param.args.single())
            } finally {
                resultHook.afterHookedMethod(param)
            }
        }
        override fun close() = bridge.close()
    }

    // Bind the members used to process and replay results without installing runtime hooks.
    private fun contract(): LyricsResultSubmissionContract {
        val methods = JSONObject()
        fun method(role: String, owner: Class<*>, name: String, vararg parameters: Class<*>) {
            val member = owner.getDeclaredMethod(name, *parameters)
            methods.put(role, JSONObject()
                .put("owner", owner.name)
                .put("name", name)
                .put("parameters", JSONArray(parameters.map { it.name }))
                .put("returns", member.returnType.name)
                .put("static", false))
        }
        method("loadLyrics", Model::class.java, "loadLyrics", Any::class.java)
        method("resultSet", Result::class.java, "setValue", Pair::class.java)
        method("pointerGet", Pointer::class.java, "get")
        method("pointerAdamId", Pointer::class.java, "getAdamId")

        fun field(owner: Class<*>, name: String) = JSONObject()
            .put("owner", owner.name)
            .put("name", name)
            .put("type", owner.getDeclaredField(name).type.name)
        val fields = JSONObject()
            .put("lyricsResult", field(Model::class.java, "result"))
        val loader = checkNotNull(javaClass.classLoader)
        val members = FragmentProfileMembers(
            loader, JSONObject().put("methods", methods).put("fields", fields), "test", FragmentMemberRequirements(),
        )
        return construct(Model::class.java, members, "test", loader)
    }

    private inline fun <reified T> construct(vararg args: Any?): T =
        T::class.java.declaredConstructors.single { !it.isSynthetic }
            .apply { isAccessible = true }.newInstance(*args) as T

    private class Fragment {
        val model = Model()
        val installs = mutableListOf<Pointer?>()
    }

    private class Model {
        val result = Result()
        var write: () -> Unit = {}
        fun loadLyrics(item: Any) = write()
    }

    private class Result {
        private var stored: Pair<Pointer?, Exception?>? = null
        var observe: (Pair<Pointer?, Exception?>) -> Unit = {}
        fun getValue() = stored
        fun setValue(value: Pair<Pointer?, Exception?>) {
            stored = value
            observe(value)
        }
    }

    private class Pointer(val adamId: Long) {
        fun get() = this
    }

    private companion object {
        const val SONG_ID = 42L
        const val WORD_TTML = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="urn" itunes:timing="Word">
            <body><div><p begin="1" end="2"><span begin="1" end="2">hello</span></p></div></body></tt>"""
    }
}
