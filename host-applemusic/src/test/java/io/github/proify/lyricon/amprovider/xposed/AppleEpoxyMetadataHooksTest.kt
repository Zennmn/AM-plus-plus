package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleEpoxyMetadataHooksTest {
    private val alias = Alias("Corrected title", "Artist", "ja-JP", "Album")

    @Test fun asyncResultPublishedDuringBuildSchedulesOneVisibleRebuild() {
        val queue = queue()
        val controller = Any()
        val recycler = Any()
        val requests = mutableListOf<Collection<String>>()
        var effective: Alias? = null
        var rebuilds = 0
        lateinit var hooks: AppleEpoxyMetadataHooks
        hooks = AppleEpoxyMetadataHooks(queue, { effective }, { if (it.isNotEmpty()) requests += it },
            { _, view -> view === recycler }, { owner ->
                rebuilds++
                build(hooks, owner, mapOf("10" to effective))
            })
        hooks.attach(controller, recycler)

        hooks.beginBuild()
        assertTrue(hooks.record("10", null))
        effective = alias
        hooks.refresh("10")
        hooks.completeBuild(controller)
        hooks.endBuild()

        queue.drainNowForTests()

        assertEquals(1, rebuilds)
        assertTrue(requests.isEmpty())
        assertEquals(0, queue.pendingSizeForTests())
    }

    @Test fun rebuildsCoalescePerControllerAndSkipHiddenOrDetachedLists() {
        val queue = queue()
        val controller = Any()
        val recycler = Any()
        val aliases = mapOf("10" to alias, "11" to alias)
        var visible = false
        var rebuilds = 0
        lateinit var hooks: AppleEpoxyMetadataHooks
        hooks = AppleEpoxyMetadataHooks(queue, aliases::get, {},
            { _, view -> view === recycler && visible }, { owner ->
                rebuilds++
                build(hooks, owner, aliases)
            })
        hooks.attach(controller, recycler)
        build(hooks, controller, aliases)

        hooks.refresh("10")
        hooks.refresh("11")
        queue.drainNowForTests()
        assertEquals(0, rebuilds)

        visible = true
        hooks.refresh("10")
        hooks.refresh("11")
        queue.drainNowForTests()
        assertEquals(1, rebuilds)

        hooks.detach(controller, recycler)
        hooks.refresh("10")
        queue.drainNowForTests()
        assertEquals(1, rebuilds)
    }

    @Test fun visibleAttachmentRebuildsWhenAliasArrivedBeforeRecyclerAttachment() {
        val queue = queue()
        val controller = Any()
        val recycler = Any()
        var effective: Alias? = null
        var rebuilds = 0
        lateinit var hooks: AppleEpoxyMetadataHooks
        hooks = AppleEpoxyMetadataHooks(queue, { effective }, {},
            { _, view -> view === recycler }, { owner ->
                rebuilds++
                build(hooks, owner, mapOf("10" to effective))
            })

        build(hooks, controller, mapOf("10" to null))
        effective = alias
        hooks.refresh("10")
        queue.drainNowForTests()
        assertEquals(0, rebuilds)

        hooks.attach(controller, recycler)
        queue.drainNowForTests()
        assertEquals(1, rebuilds)

        hooks.attach(controller, recycler)
        queue.drainNowForTests()
        assertEquals(1, rebuilds)
    }

    @Test fun configurationChangeRebuildsAndRestoresOriginalTextOnce() {
        val queue = queue()
        val controller = Any()
        val recycler = Any()
        var effective: Alias? = alias
        var rebuilds = 0
        lateinit var hooks: AppleEpoxyMetadataHooks
        hooks = AppleEpoxyMetadataHooks(queue, { effective }, {},
            { _, view -> view === recycler }, { owner ->
                rebuilds++
                build(hooks, owner, mapOf("10" to effective))
            })

        hooks.attach(controller, recycler)
        build(hooks, controller, mapOf("10" to alias))
        effective = null
        hooks.refreshAll()
        queue.drainNowForTests()
        assertEquals(1, rebuilds)
        queue.drainNowForTests()

        hooks.attach(controller, recycler)
        queue.drainNowForTests()
        assertEquals(1, rebuilds)
    }

    @Test fun cachedControllerRebuildClearsModelCacheForRefreshAndRestore() {
        var effective: Alias? = null
        val controller: EpoxyControllerFixture = CachedEpoxyControllerFixture {
            effective?.title ?: "Original title"
        }
        val cached = controller as CachedEpoxyControllerFixture
        val rebuild = AppleEpoxyMetadataHooks.rebuildAction {
            error("delayed fallback must not run for a cached controller")
        }

        rebuild(controller)
        assertEquals("Original title", cached.displayed)
        assertEquals(1, cached.forcedBuilds)

        effective = alias
        rebuild(controller)
        assertEquals(alias.title, cached.displayed)
        assertEquals(2, cached.forcedBuilds)

        effective = null
        rebuild(controller)
        assertEquals("Original title", cached.displayed)
        assertEquals(3, cached.forcedBuilds)
        assertEquals(0, cached.delayedBuilds)
    }

    @Test fun ordinaryControllerRebuildUsesDelayedScheduler() {
        val controller = EpoxyControllerFixture()
        val rebuild = AppleEpoxyMetadataHooks.rebuildAction {
            (it as EpoxyControllerFixture).requestDelayedModelBuild(0)
        }

        rebuild(controller)
        assertEquals(1, controller.delayedBuilds)
        assertEquals("Original title", controller.displayed)
    }

    @Test fun cachedControllerNonForcedBuildPreservesTrackedIdsAndPendingRefresh() {
        val queue = queue()
        val recycler = Any()
        var effective: Alias? = null
        var forcedRebuilds = 0
        lateinit var hooks: AppleEpoxyMetadataHooks
        val controller = CachedEpoxyControllerFixture { effective?.title ?: "Original title" }
        hooks = AppleEpoxyMetadataHooks(
            queue,
            { effective },
            {},
            { _, view -> view === recycler },
            { owner ->
                forcedRebuilds++
                build(hooks, owner, mapOf("10" to effective))
            },
        )
        hooks.attach(controller, recycler)

        // Initial build populates modelCache and tracks ID 10.
        build(hooks, controller, mapOf("10" to null))
        // A routine non-forced build hits modelCache and performs zero item reads.
        build(hooks, controller, emptyMap())

        effective = alias
        hooks.refresh("10")
        // Another routine cached build before the queued forced rebuild runs must not clear pendingRefresh.
        build(hooks, controller, emptyMap())

        queue.drainNowForTests()
        assertEquals(1, forcedRebuilds)

        // Subsequent attach does not schedule a duplicate rebuild once the forced build completed.
        hooks.attach(controller, recycler)
        queue.drainNowForTests()
        assertEquals(1, forcedRebuilds)
    }

    private fun build(hooks: AppleEpoxyMetadataHooks, controller: Any, reads: Map<String, Alias?>) {
        hooks.beginBuild()
        reads.forEach { (id, value) -> assertTrue(hooks.record(id, value)) }
        hooks.completeBuild(controller)
        hooks.endBuild()
    }

    private fun queue() = AppleInAppMetadataRefreshQueue(
        postToMain = { it() },
        frameScheduler = MetadataFrameScheduler { },
        nowNanos = { 0L },
    )
}

open class EpoxyControllerFixture(
    private val readTitle: () -> String = { "Original title" },
) {
    protected var cache: String? = null
    var displayed: String? = null
        private set
    var delayedBuilds = 0
        private set

    fun requestDelayedModelBuild(@Suppress("UNUSED_PARAMETER") delayMs: Int) {
        delayedBuilds++
        rebuildModel()
    }

    protected fun rebuildModel() {
        displayed = cache ?: readTitle().also { cache = it }
    }
}

class CachedEpoxyControllerFixture(readTitle: () -> String) : EpoxyControllerFixture(readTitle) {
    var forcedBuilds = 0
        private set

    fun requestForcedModelBuild() {
        forcedBuilds++
        cache = null
        rebuildModel()
    }
}
