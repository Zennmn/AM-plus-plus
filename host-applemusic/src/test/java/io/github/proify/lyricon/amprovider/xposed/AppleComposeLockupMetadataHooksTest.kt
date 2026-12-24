package io.github.proify.lyricon.amprovider.xposed

import io.github.libxposed.api.XposedModule
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AppleComposeLockupMetadataHooksTest {
    private val alias = Alias("Corrected title", "Artist", "ja-JP", "Album")

    @Test
    fun mainThreadReadOutsideLockupSubscribesAndRefreshesSharedState() {
        resetFactory()
        val queue = queue()
        val requests = mutableListOf<Collection<String>>()
        var effective: Alias? = null
        val hooks = AppleComposeLockupMetadataHooks(runtime(), descriptor(), { effective }, { requests += it }, queue)

        assertTrue(hooks.observe("song", null))
        assertEquals(1, ArtistComposeStateFactoryFixture.created.get())
        val state = ArtistComposeStateFactoryFixture.lastCreated!!
        assertEquals(1, state.reads)
        queue.drainNowForTests()
        assertEquals(listOf(listOf("song")), requests)
        assertEquals(0, queue.pendingSizeForTests())

        effective = alias
        hooks.refresh("song")
        queue.drainNowForTests()
        assertSame(alias, state.value)
        assertEquals(1, state.writes)

        effective = null
        hooks.refreshAll()
        queue.drainNowForTests()
        assertNull(state.value)
        assertEquals(2, state.writes)

        assertTrue(hooks.observe("song", null))
        assertEquals(1, ArtistComposeStateFactoryFixture.created.get())
        assertEquals(2, state.reads)
    }

    @Test
    fun epoxyOrRecyclerReadingDoesNotCreateComposeRowState() {
        resetFactory()
        val queue = queue()
        val hooks = AppleComposeLockupMetadataHooks(runtime(), descriptor(), { alias }, {}, queue)

        assertFalse(hooks.observe("bound", null, allowOutsideLockup = false))
        assertFalse(hooks.observe("bound", alias, allowOutsideLockup = false))
        assertEquals(0, ArtistComposeStateFactoryFixture.created.get())
        assertEquals(0, queue.pendingSizeForTests())
    }

    @Test
    fun backgroundDisplayReadDoesNotCreateComposeRowState() {
        resetFactory()
        val queue = queue()
        val hooks = AppleComposeLockupMetadataHooks(runtime(), descriptor(), { alias }, {}, queue)
        var observed = true
        val thread = Thread { observed = hooks.observe("background", alias) }
        thread.start()
        thread.join()

        assertFalse(observed)
        assertEquals(0, ArtistComposeStateFactoryFixture.created.get())
    }

    private fun runtime() = AppleMusicProviderRuntime(
        ArtistComposeXposedModuleFixture(),
        checkNotNull(ArtistComposeStateFactoryFixture::class.java.classLoader),
    )

    private fun resetFactory() {
        ArtistComposeStateFactoryFixture.created.set(0)
        ArtistComposeStateFactoryFixture.lastCreated = null
    }

    private fun descriptor(): JSONObject = JSONObject().put("methods", JSONObject().apply {
        put("createState", method(
            ArtistComposeStateFactoryFixture::class.java,
            "createState",
            listOf(Any::class.java),
            ArtistComposeStateFixture::class.java,
            static = true,
        ))
        put("readState", method(
            ArtistComposeStateFixture::class.java,
            "readState",
            emptyList(),
            Any::class.java,
            static = false,
        ))
        put("writeState", method(
            ArtistComposeStateFixture::class.java,
            "writeState",
            listOf(Any::class.java),
            Void.TYPE,
            static = false,
        ))
        put("lockup", method(
            ArtistComposeLockupFixture::class.java,
            "lockup",
            lockupParameters(),
            Void.TYPE,
            static = false,
        ))
        put("lockupOverride", method(
            ArtistComposeLockupOverrideFixture::class.java,
            "lockupOverride",
            lockupParameters(),
            Void.TYPE,
            static = false,
        ))
    })

    private fun lockupParameters(): List<Class<*>> = listOf(
        Any::class.java,
        Int::class.javaPrimitiveType!!,
        List::class.java,
        Any::class.java,
    )

    private fun method(
        owner: Class<*>,
        name: String,
        parameters: List<Class<*>>,
        returns: Class<*>,
        static: Boolean,
    ): JSONObject = JSONObject()
        .put("owner", owner.name)
        .put("name", name)
        .put("parameters", JSONArray(parameters.map { it.name }))
        .put("returns", returns.name)
        .put("static", static)

    private fun queue() = AppleInAppMetadataRefreshQueue(
        postToMain = { it() },
        frameScheduler = MetadataFrameScheduler { },
        nowNanos = { 0L },
    )
}

class ArtistComposeStateFixture(initial: Any?) {
    var value: Any? = initial
        private set
    var reads = 0
        private set
    var writes = 0
        private set

    fun readState(): Any? {
        reads++
        return value
    }

    fun writeState(value: Any?) {
        writes++
        this.value = value
    }
}

class ArtistComposeStateFactoryFixture {
    companion object {
        val created = AtomicInteger()
        @Volatile var lastCreated: ArtistComposeStateFixture? = null

        @JvmStatic
        fun createState(initial: Any?): ArtistComposeStateFixture {
            created.incrementAndGet()
            return ArtistComposeStateFixture(initial).also { lastCreated = it }
        }
    }
}

open class ArtistComposeLockupFixture {
    @Suppress("UNUSED_PARAMETER")
    fun lockup(first: Any, second: Int, items: List<*>, fourth: Any?) {}
}

class ArtistComposeLockupOverrideFixture : ArtistComposeLockupFixture() {
    @Suppress("UNUSED_PARAMETER")
    fun lockupOverride(first: Any, second: Int, items: List<*>, fourth: Any?) {}
}

private class ArtistComposeXposedModuleFixture : XposedModule()
