package io.github.proify.lyricon.amprovider.xposed

import dev.amenhancer.module.hook.HostSubscription
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/** AM++ refresh seam replacing HLE's lyric playback manager dependency. */
internal object PlaybackManager {
    private val catalogListeners = CopyOnWriteArraySet<(String?) -> Unit>()

    fun onCatalogConfigurationChanged() { catalogListeners.forEach { it(null) } }

    fun observeCatalogMetadata(
        post: (() -> Unit) -> Unit,
        matches: (String) -> Boolean,
        refresh: () -> Unit,
    ): HostSubscription {
        val subscribed = AtomicBoolean(true)
        val listener: (String?) -> Unit = { id ->
            post { if (subscribed.get() && (id == null || matches(id))) refresh() }
        }
        catalogListeners += listener
        return HostSubscription {
            subscribed.set(false)
            catalogListeners -= listener
        }
    }

    fun onCatalogMetadataResolved(mediaId: String) {
        catalogListeners.forEach { it(mediaId) }
    }
}
