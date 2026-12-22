package dev.amenhancer.module.hook

import android.app.Activity
import android.os.Handler
import dev.amenhancer.module.CurrentSongDetails
import io.github.zennmn.lyrickt.TtmlLyricsParser
import kotlinx.coroutines.runBlocking
import org.robolectric.Robolectric
import android.os.Looper
import dev.amenhancer.module.model.CustomLyricsSources
import io.github.zennmn.lyrickt.LyricSong
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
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

    @Test
    fun `removing the pending lookup plan replays the official result`() =
        assertOfficialReplay(removeProviders = true)

    @Test
    fun `cancelling a pending lookup replays the official result after the fresh lookup misses`() =
        assertOfficialReplay(removeProviders = false)

    @Test
    fun `official lyrics install during lookup and a hit upgrades the display`() {
        for (allowNativeSubmission in listOf(false, true)) {
            val original = Pointer(SONG_ID)
            LookupFixture(allowNativeSubmission, hit = true) { id, native ->
                val automatic = lookupFor(id)
                LyricsDocumentSelection(automatic ?: native, native == null && session.hasPendingLookup(id),
                    if (automatic == null) CustomLyricsSources.AM_NATIVE else CustomLyricsSources.AMLL)
            }.use { fixture ->
                fixture.submit(original)
                assertTrue(fixture.session.hasPendingLookup(SONG_ID))
                assertEquals(listOf(original), fixture.fragment.installs)
                assertFalse(fixture.fragment.nativeHeld)

                fixture.finishLookup()

                assertEquals(1, fixture.settlements)
                if (allowNativeSubmission) {
                    assertEquals(listOf(original, fixture.replacement), fixture.fragment.installs)
                    assertSame(fixture.replacement, fixture.fragment.model.indexed)
                    assertTrue(fixture.direct.isEmpty())
                } else {
                    assertEquals(listOf(original), fixture.fragment.installs)
                    assertSame(fixture.directReplacement, fixture.direct.single())
                    assertEquals(CustomLyricsSources.AMLL, fixture.directSource)
                }
            }
        }
    }

    @Test
    fun `automatic miss reselects the official document without reinstalling it`() {
        for (allowNativeSubmission in listOf(false, true)) {
            val original = Pointer(SONG_ID)
            val selections = mutableListOf<Pair<Any?, Boolean>>()
            LookupFixture(allowNativeSubmission) { id, native ->
                val automatic = lookupFor(id)
                val pending = session.hasPendingLookup(id)
                selections += native to pending
                LyricsDocumentSelection(automatic ?: native, native == null && pending)
            }.use { fixture ->
                fixture.submit(original)
                assertEquals(listOf(original to true), selections)
                assertEquals(listOf(original), fixture.fragment.installs)

                fixture.finishLookup()

                // The real selector can resume LLM on this second pass with the same original.
                assertEquals(listOf(original to true, original to false), selections)
                assertTrue(fixture.session.hasLookupMiss(SONG_ID))
                assertEquals(listOf(original), fixture.fragment.installs)
                assertSame(original, fixture.fragment.model.result.getValue()?.first)
                assertTrue(fixture.direct.isEmpty())
            }
        }
    }

    @Test
    fun `automatic lookup still holds an empty native result`() {
        LookupFixture(allowNativeSubmission = true, hit = true) { id, native ->
            val automatic = lookupFor(id)
            LyricsDocumentSelection(automatic ?: native, native == null && session.hasPendingLookup(id))
        }.use { fixture ->
            fixture.submit(null)
            assertTrue(fixture.session.hasPendingLookup(SONG_ID))
            assertTrue(fixture.fragment.installs.isEmpty())

            fixture.finishLookup()

            assertSame(fixture.replacement, fixture.fragment.installs.single())
        }
    }

    @Test fun standaloneSelectsBeforeNativeAndIgnoresUnrelatedAndSupersededWrites() {
        var manual = true
        val original = Pointer(SONG_ID)
        val observations = TtmlTimingObservationRegistry()
        observations.record(original, TtmlTimingPolicy.metadataOf(WORD_TTML), SONG_ID, WORD_TTML)
        val main = shadowOf(Looper.getMainLooper())
        LookupFixture(allowNativeSubmission = false, attach = false) { _, native ->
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
                load(5) { fixture.submit(original) }
                main.idle()
                assertTrue(available().song.lines.isNotEmpty())
                load(6) { fixture.submit(null) }
                main.idle()
                assertSame(PlaybackLyrics.Missing, state())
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

    @Test fun standaloneKeepsPrimaryPronunciationWhenHidingOriginalAndDiscardsTheOldPreferenceRead() {
        val initial = LyricSelection(translation = true, pronunciation = true, layout = PronunciationLayout.PRONUNCIATION)
        val persisted = AtomicReference(initial)
        val delayRead = AtomicBoolean(false)
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        fun awaitMain(ready: () -> Boolean) {
            val deadline = System.nanoTime() + 3_000_000_000L
            while (!ready() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue(ready())
        }
        LookupFixture(allowNativeSubmission = false, attach = false) { _, native ->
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
        LookupFixture(allowNativeSubmission = false, standalone = true) { _, native ->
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

    private fun assertOfficialReplay(removeProviders: Boolean) {
        for (allowNativeSubmission in listOf(false, true)) {
            val original = Pointer(SONG_ID)
            LookupFixture(allowNativeSubmission) { id, native ->
                lookupFor(id)
                val waiting = session.hasPendingLookup(id)
                LyricsDocumentSelection(native.takeUnless { waiting }, waiting)
            }.use { fixture ->
                fixture.submit(original)
                assertTrue(fixture.session.hasPendingLookup(SONG_ID))
                assertEquals(!allowNativeSubmission, fixture.fragment.nativeHeld)
                assertTrue(fixture.fragment.installs.isEmpty())

                if (removeProviders) {
                    fixture.sources = emptyList()
                    fixture.session.configureSources(SONG_ID, fixture.sources)
                } else fixture.session.cancelPending(SONG_ID)
                assertFalse(fixture.session.hasPendingLookup(SONG_ID))

                val main = shadowOf(Looper.getMainLooper())
                main.idle()
                if (!removeProviders) {
                    assertTrue(fixture.session.hasPendingLookup(SONG_ID))
                    assertTrue(fixture.fragment.installs.isEmpty())
                }
                fixture.finishLookup()

                assertEquals(if (removeProviders) 0 else 1, fixture.fetches)
                assertEquals(if (removeProviders) 1 else 2, fixture.settlements)
                assertSame(
                    "allowNativeSubmission=$allowNativeSubmission, logs=${fixture.logs}",
                    original, fixture.fragment.installs.singleOrNull(),
                )
                assertSame(original, fixture.fragment.model.indexed)
                assertFalse(fixture.fragment.nativeHeld)

                fixture.bridge.onReplacementPublished(SONG_ID)
                main.idle()
                assertEquals(1, fixture.fragment.installs.size)
            }
        }
    }

    private inner class LookupFixture(
        allowNativeSubmission: Boolean,
        hit: Boolean = false,
        attach: Boolean = true,
        standalone: Boolean = !attach,
        select: LookupFixture.(Long, Any?) -> LyricsDocumentSelection,
    ) : AutoCloseable {
        val fragment = Fragment()
        val replacement = Pointer(SONG_ID)
        val cache = CurrentSongIdentityCache()
        val directReplacement = OpaqueTtmlParser.Document(WORD_TTML,
            if (attach) LyricSong(timing = "Word") else runBlocking { TtmlLyricsParser.parse(WORD_TTML, "en") })
        val direct = mutableListOf<OpaqueTtmlParser.Document>()
        var directSource: String? = null
        val logs = mutableListOf<String>()
        var sources = listOf(CustomLyricsSources.AMLL)
        var fetches = 0
            private set
        var settlements = 0
            private set
        private val tasks = ArrayDeque<Runnable>()
        val session = AutoLyricsReplacementSession(
            fetchCandidate = { _, sources, _, _ ->
                fetches++
                if (hit) AutoLyricsCandidate(sources.first(), WORD_TTML) else null
            },
            cache = object : AutoLyricsCache {
                override fun readCandidate(appleMusicId: Long, source: String): AutoLyricsCandidate? = null
                override fun generation() = 0L
                override fun writeCandidateIfCurrent(
                    appleMusicId: Long,
                    candidate: AutoLyricsCandidate,
                    generation: Long,
                ) = false
            },
            parseTtml = { replacement },
            isAlive = { it is Pointer },
            verifyPtr = { it is Pointer },
            readAdamId = { (it as Pointer).adamId },
            bindAdamId = { _, _ -> false },
            onLookupSettled = ::onLookupSettled,
            executor = Executor(tasks::addLast),
            logger = {},
        )
        private val fragmentId: (Any?) -> Long? = { if (it === fragment) SONG_ID else null }
        val bridge: LyricsResultSubmissionBridge = construct(
            contract(),
            cache,
            fragmentId,
            fragmentId,
            { _: Any -> SONG_ID },
            { id: Long, native: Any? -> select(this, id, native) },
            allowNativeSubmission,
            { document: Any?, _: Long, _: Long -> document.takeIf { allowNativeSubmission } },
            { _: Any? -> false },
            { _: Any, _: Long -> fragment.nativeHeld = !allowNativeSubmission },
            { _: Any, _: Long, source: String, document: OpaqueTtmlParser.Document? ->
                directSource = source
                if (document == null) false else direct.add(document)
            },
            { _: Any, _: Long -> direct.isNotEmpty() },
            {},
            session::hasPendingLookup,
            { value: Any? -> value is Pointer },
            { value: Any -> value is Pointer },
            { _: Any -> null },
            { value: Any -> directReplacement.takeIf { !allowNativeSubmission && value === replacement } },
            { message: String -> logs.add(message); Unit },
            Handler(Looper.getMainLooper()),
        )
        private val resultSetMethod = Result::class.java.getDeclaredMethod("setValue", Pair::class.java)
        private val resultHook = LyricsResultSubmissionBridge::class.java.getDeclaredField(
            if (standalone) "standaloneWriteHook" else "setValueHook",
        )
            .apply { isAccessible = true }.get(bridge) as ModernMethodHook

        @Suppress("UNCHECKED_CAST")
        private val loading = LyricsResultSubmissionBridge::class.java.getDeclaredField("loading")
            .apply { isAccessible = true }.get(bridge) as ThreadLocal<Any>
        private var retiredLoad: Any? = null
        fun captureStandaloneLoad() { retiredLoad = checkNotNull(loading.get()) }
        fun standaloneLoad(): (() -> Unit) -> Unit = { write ->
            loading.set(checkNotNull(retiredLoad))
            try { write() } finally { loading.remove() }
        }

        init {
            session.onSongChanged(SONG_ID)
            if (attach) fragment.model.result.observe = { (pointer) ->
                if (standalone) fragment.installs += pointer
                else if (!bridge.deferNativeInstall(fragment, pointer)) {
                    fragment.installs += pointer
                    if (allowNativeSubmission) bridge.onInstalled(fragment, pointer)
                    else bridge.onInstalled(fragment, pointer) { _, _ -> fragment.nativeHeld = false }
                }
            }
            if (attach && !standalone) bridge.attach(fragment, publish = false)
        }

        fun lookupFor(id: Long): Any? {
            session.configureSources(id, sources)
            return if (sources.isEmpty()) null else session.replacementFor(id)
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

        fun finishLookup() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            shadowOf(Looper.getMainLooper()).idle()
        }

        private fun onLookupSettled(id: Long) {
            settlements++
            bridge.onReplacementPublished(id)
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
        method("resultValue", Result::class.java, "getValue")
        method("buildIndex", Model::class.java, "buildIndex", Pointer::class.java)
        method("pointerGet", Pointer::class.java, "get")
        method("pointerAdamId", Pointer::class.java, "getAdamId")

        fun field(owner: Class<*>, name: String) = JSONObject()
            .put("owner", owner.name)
            .put("name", name)
            .put("type", owner.getDeclaredField(name).type.name)
        val fields = JSONObject()
            .put("fragmentViewModel", field(Fragment::class.java, "model"))
            .put("lyricsResult", field(Model::class.java, "result"))
        val loader = checkNotNull(javaClass.classLoader)
        val members = FragmentProfileMembers(
            loader, JSONObject().put("methods", methods).put("fields", fields), "test", FragmentMemberRequirements(),
        )
        return construct(Model::class.java, members, "test", loader, null)
    }

    private inline fun <reified T> construct(vararg args: Any?): T =
        T::class.java.declaredConstructors.single { !it.isSynthetic }
            .apply { isAccessible = true }.newInstance(*args) as T

    private class Fragment {
        val model = Model()
        val installs = mutableListOf<Pointer?>()
        var nativeHeld = false
    }

    private class Model {
        val result = Result()
        var write: () -> Unit = {}
        fun loadLyrics(item: Any) = write()
        var indexed: Pointer? = null
        fun buildIndex(pointer: Pointer?) {
            indexed = pointer
        }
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
