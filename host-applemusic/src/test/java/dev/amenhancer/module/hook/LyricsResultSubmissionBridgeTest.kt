package dev.amenhancer.module.hook

import android.os.Handler
import android.os.Looper
import dev.amenhancer.module.model.CustomLyricsSources
import java.util.ArrayDeque
import java.util.concurrent.Executor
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
    @Test
    fun `removing the pending lookup plan replays the official result`() =
        assertOfficialReplay(removeProviders = true)

    @Test
    fun `cancelling a pending lookup replays the official result after the fresh lookup misses`() =
        assertOfficialReplay(removeProviders = false)

    private fun assertOfficialReplay(removeProviders: Boolean) {
        for (allowNativeSubmission in listOf(false, true)) {
            val fragment = Fragment()
            val original = Pointer(SONG_ID)
            val tasks = ArrayDeque<Runnable>()
            var sources = listOf(CustomLyricsSources.AMLL)
            var fetches = 0
            var settlements = 0
            lateinit var bridge: LyricsResultSubmissionBridge
            val session = AutoLyricsReplacementSession(
                fetchCandidate = { _, _ -> fetches++; null },
                cache = object : AutoLyricsCache {
                    override fun readCandidate(appleMusicId: Long, source: String): AutoLyricsCandidate? = null
                    override fun generation() = 0L
                    override fun writeCandidateIfCurrent(
                        appleMusicId: Long,
                        candidate: AutoLyricsCandidate,
                        generation: Long,
                    ) = false
                },
                parseTtml = { error("No replacement was found") },
                isAlive = { it is Pointer },
                verifyPtr = { it is Pointer },
                readAdamId = { (it as Pointer).adamId },
                bindAdamId = { _, _ -> false },
                onLookupSettled = { id ->
                    settlements++
                    bridge.onReplacementPublished(id)
                },
                executor = Executor(tasks::addLast),
                logger = {},
            )
            session.onSongChanged(SONG_ID)
            val logs = mutableListOf<String>()
            val fragmentId: (Any?) -> Long? = { if (it === fragment) SONG_ID else null }
            bridge = construct(
                contract(),
                CurrentSongIdentityCache(),
                fragmentId,
                fragmentId,
                { _: Any -> SONG_ID },
                { id: Long, pointer: Any? ->
                    session.configureSources(id, sources)
                    if (sources.isNotEmpty()) session.replacementFor(id)
                    val waiting = session.hasPendingLookup(id)
                    LyricsDocumentSelection(pointer.takeUnless { waiting }, waiting)
                },
                allowNativeSubmission,
                { document: Any?, _: Long, _: Long -> document.takeIf { allowNativeSubmission } },
                { _: Any? -> false },
                { _: Any, _: Long -> fragment.nativeHeld = !allowNativeSubmission },
                { _: Any, _: Long, _: OpaqueTtmlParser.Document? -> false },
                { _: Any, _: Long -> false },
                {},
                session::hasPendingLookup,
                { value: Any? -> value is Pointer },
                { value: Any -> value === original },
                { _: Any -> null },
                { _: Any -> null },
                { message: String -> logs.add(message); Unit },
                Handler(Looper.getMainLooper()),
            )
            fragment.model.result.observe = { (pointer) ->
                if (!bridge.deferNativeInstall(fragment, pointer)) {
                    fragment.installs += pointer
                    if (allowNativeSubmission) bridge.onInstalled(fragment, pointer)
                    else bridge.onInstalled(fragment, pointer) { _, _ -> fragment.nativeHeld = false }
                }
            }
            bridge.attach(fragment, publish = false)
            fragment.model.result.setValue(original to null)
            assertTrue(session.hasPendingLookup(SONG_ID))
            assertEquals(!allowNativeSubmission, fragment.nativeHeld)
            assertTrue(fragment.installs.isEmpty())

            if (removeProviders) {
                sources = emptyList()
                session.configureSources(SONG_ID, sources)
            } else session.cancelPending(SONG_ID)
            assertFalse(session.hasPendingLookup(SONG_ID))

            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            if (!removeProviders) {
                assertTrue(session.hasPendingLookup(SONG_ID))
                assertTrue(fragment.installs.isEmpty())
            }
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            main.idle()

            assertEquals(if (removeProviders) 0 else 1, fetches)
            assertEquals(if (removeProviders) 1 else 2, settlements)
            assertSame("allowNativeSubmission=$allowNativeSubmission, logs=$logs", original, fragment.installs.singleOrNull())
            assertSame(original, fragment.model.indexed)
            assertFalse(fragment.nativeHeld)

            bridge.onReplacementPublished(SONG_ID)
            main.idle()
            assertEquals(1, fragment.installs.size)
            bridge.close()
        }
    }

    // Bind only the members the result replay uses, without installing runtime hooks.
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
    }
}
