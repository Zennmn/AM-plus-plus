package io.github.proify.lyricon.amprovider.xposed

import android.text.SpannableStringBuilder
import android.view.View
import android.widget.TextView
import androidx.core.view.OneShotPreDrawListener
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.AppleMusicRuntimeMember.*
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference

/** Prefetch submitted entries and update only the visible bindings for the resolved queue item. */
internal class AppleQueueMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val recycler: AppleRecyclerMetadataHooks,
    private val media3: AppleMedia3MetadataCoordinator,
    private val record: (String, AccountMetadata) -> Unit,
    private val effectiveAlias: (String) -> AppleInternalCatalogResolver.Alias?,
    private val request: (Collection<String>, RequestPriority) -> Unit,
) {
    private val byId = mutableMapOf<String, MutableSet<Binding>>()
    private val bound = WeakIdentityMap<Any, Binding>(::removeFromIndex)
    private lateinit var target: AppleMusicHookTarget

    fun installHooks() {
        val submit = runtime.hookResolver.resolveMethod(AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_SUBMIT)
        val bind = runtime.hookResolver.resolveMethod(AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_BIND)
        target = submit.target
        check(submit.method.declaringClass == bind.method.declaringClass)
        val resources = runtime.application.resources
        val packageName = runtime.application.packageName
        val titleViewId = resources.getIdentifier("title", "id", packageName)
        val artistViewId = resources.getIdentifier("subtitle", "id", packageName)
        check(titleViewId != 0 && artistViewId != 0) { "Missing native queue title/subtitle resources" }
        runtime.hookRegistrar.installHook(submit.method, before = { chain ->
            val items = chain.args[0] as List<*>
            val ids = items.asSequence().take(PREFETCH_LIMIT).mapNotNull { entry ->
                val metadata = entry?.let(::entryMetadata) ?: return@mapNotNull null
                val key = media3.key(metadata) ?: return@mapNotNull null
                record(key.mediaId, media3.rawText(metadata))
                key.mediaId
            }.toSet()
            if (ids.isNotEmpty()) request(ids, RequestPriority.BACKGROUND)
        })
        runtime.hookRegistrar.installHook(bind.method, before = { chain ->
            bound[chain.args[0]!!]?.let { previous ->
                previous.title?.restore()
                previous.artist?.restore()
                remove(previous)
            }
        }, after = { chain, _ ->
            val adapter = checkNotNull(chain.thisObject)
            val holder = chain.args[0]!!
            val position = chain.args[1] as Int
            val metadata = metadataAt(adapter, position) ?: return@installHook
            val key = media3.key(metadata) ?: return@installHook
            val root = recycler.root(holder)
            val binding = Binding(holder, root, adapter, position, key)
            bound[holder] = binding
            byId.getOrPut(key.mediaId, ::linkedSetOf).add(binding)
            if (effectiveAlias(key.mediaId) == null) {
                record(key.mediaId, media3.rawText(metadata))
                request(listOf(key.mediaId), RequestPriority.VISIBLE)
            } else {
                // DataBinding can finish later in the frame than the adapter callback.
                OneShotPreDrawListener.add(root) {
                    if (!isCurrent(binding)) return@add
                    val alias = effectiveAlias(key.mediaId) ?: return@add
                    val raw = media3.rawText(metadata)
                    binding.title = replaceText(root.findViewById(titleViewId), raw.title, alias.title)
                    binding.artist = replaceText(root.findViewById(artistViewId), raw.artist, alias.artist)
                }
            }
        })
    }

    fun refresh(mediaId: String) {
        byId[mediaId]?.toList()?.forEach { binding ->
            val root = binding.root.get()
            if (root == null || binding.holder.get() == null) {
                remove(binding)
                return@forEach
            }
            root.post {
                if (isCurrent(binding)) binding.adapter.get()?.let { recycler.notify(it, binding.position) }
            }
        }
    }

    fun refreshAll() {
        byId.values.forEach { bindings -> bindings.forEach { binding ->
            binding.title?.restore()
            binding.artist?.restore()
        } }
        byId.keys.toList().forEach(::refresh)
    }

    private fun isCurrent(binding: Binding): Boolean {
        val holder = binding.holder.get() ?: return false
        val root = binding.root.get() ?: return false
        val adapter = binding.adapter.get() ?: return false
        return bound[holder] === binding && recycler.isBound(holder, root, adapter, binding.position) &&
            metadataAt(adapter, binding.position)?.let(media3::key) == binding.key
    }

    private fun metadataAt(adapter: Any, position: Int): Any? = runCatching {
        AppleReflection.call(adapter, target.runtimeMemberName(QUEUE_ADAPTER_DISPLAYED_ENTRY_METHOD), position)
            ?.let(::entryMetadata)
    }.getOrNull()

    private fun entryMetadata(entry: Any): Any? {
        val item = AppleReflection.fieldIfPresent(entry, target.runtimeMemberName(QUEUE_ENTRY_ITEM_FIELD)) ?: return null
        return AppleReflection.fieldIfPresent(item, target.runtimeMemberName(QUEUE_ITEM_METADATA_FIELD))
    }

    private fun remove(binding: Binding) {
        binding.holder.get()?.let(bound::remove)
        removeFromIndex(binding)
    }

    private fun removeFromIndex(binding: Binding) {
        byId[binding.key.mediaId]?.let { refs ->
            refs.remove(binding)
            if (refs.isEmpty()) byId.remove(binding.key.mediaId)
        }
    }

    private fun replaceText(view: TextView?, raw: String?, replacement: String): TextChange? {
        if (view == null || raw.isNullOrEmpty() || raw == replacement) return null
        val original = view.text
        val start = original.indexOf(raw)
        if (start < 0) return null
        view.text = SpannableStringBuilder(original).replace(start, start + raw.length, replacement)
        return TextChange(WeakReference(view), original, view.text)
    }

    private class Binding(holder: Any, root: View, adapter: Any, val position: Int, val key: PlaybackMetadataKey) {
        val holder = WeakReference(holder)
        val root = WeakReference(root)
        val adapter = WeakReference(adapter)
        var title: TextChange? = null
        var artist: TextChange? = null
    }

    private data class TextChange(val view: WeakReference<TextView>, val original: CharSequence, val applied: CharSequence) {
        fun restore() {
            val target = view.get() ?: return
            if (target.text === applied) target.text = original
        }
    }

    private companion object { const val PREFETCH_LIMIT = 128 }
}
