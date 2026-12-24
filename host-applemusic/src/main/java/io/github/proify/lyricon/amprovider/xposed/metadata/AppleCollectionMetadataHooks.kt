package io.github.proify.lyricon.amprovider.xposed

import dev.amenhancer.module.hook.FragmentMemberRequirements
import dev.amenhancer.module.hook.FragmentProfileMembers
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalStack
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import org.json.JSONObject

/**
 * Collection view models copy display names into row, header and footer models before Compose
 * composes them. Re-run those host transforms in memory when catalog metadata changes.
 */
internal class AppleCollectionMetadataHooks(
    private val refreshQueue: AppleInAppMetadataRefreshQueue,
    private val effectiveAlias: (String) -> Alias?,
    private val request: (Collection<String>) -> Unit,
    private val publishHeader: (Any) -> Unit,
    private val publishFooter: (Any) -> Unit,
    private val refreshTracks: (Any) -> Unit,
    private val currentData: (Any) -> Any?,
) {
    private val lock = Any()
    private val transforms = ThreadLocalStack<Transform>()
    private val byId = mutableMapOf<String, MutableSet<State>>()
    private val states = WeakIdentityMap<Any, State>(::unindex)
    private val emissions = linkedSetOf<State>()
    private var revision = 0L
    private var configuration = 0L

    fun begin(viewModel: Any) {
        transforms.push(synchronized(lock) { Transform(viewModel, revision, configuration) })
    }

    fun record(id: String, alias: Alias?): Boolean {
        val transform = transforms.current ?: return false
        if (id !in transform.reads) transform.reads[id] = alias
        return true
    }

    fun end() {
        val transform = transforms.pop() ?: return
        val (state, currentRevision, currentConfiguration) = synchronized(lock) {
            val state = states[transform.viewModel]
                ?: if (transform.reads.isEmpty()) return else stateLocked(transform.viewModel)
            val added = transform.reads.keys - state.ids
            if (added.isNotEmpty()) {
                state.ids = state.ids + added
                added.forEach { id -> byId.getOrPut(id, ::linkedSetOf).add(state) }
            }
            Triple(state, revision, configuration)
        }
        val stale = currentConfiguration != transform.configuration ||
            currentRevision != transform.revision &&
            transform.reads.any { (id, alias) -> effectiveAlias(id) != alias }
        if (stale) {
            val active = synchronized(lock) {
                if (states[transform.viewModel] === state) {
                    state.pendingRefresh = true
                    true
                } else false
            }
            if (active) enqueue(state)
        }
        val missing = transform.reads.filterValues { it == null }.keys
        if (missing.isNotEmpty()) refreshQueue.enqueue(AppleMetadataRefreshIntent(
            kind = AppleMetadataRefreshKind.PAGE_RESOLUTION,
            mediaIds = missing,
            action = { page -> request(page.mediaIds.filter { effectiveAlias(it) == null }) },
        ))
    }

    fun refresh(id: String) {
        val targets = synchronized(lock) {
            states.keys()
            revision++
            byId[id]?.toList().orEmpty().onEach { it.pendingRefresh = true }
        }
        targets.forEach(::enqueue)
    }

    fun refreshAll() {
        val targets = synchronized(lock) {
            states.keys()
            revision++
            configuration++
            val unique = linkedSetOf<State>()
            byId.values.forEach(unique::addAll)
            val targets = unique.filter { it.ids.isNotEmpty() }
            targets.forEach {
                it.pendingRefresh = true
                it.pendingEmissions = 0
                it.emission = null
            }
            emissions.clear()
            targets
        }
        targets.forEach(::enqueue)
    }

    /**
     * The host predicate compares only MediaEntity and track-array identity. Let one new emission
     * through for the view model whose refresh requested it, then restore the host predicate.
     */
    fun allowDistinct(entity: Any?): Boolean? {
        if (entity == null) return null
        val state = synchronized(lock) {
            val found = emissions.firstOrNull {
                it.emission?.get() === entity && it.owner.get() != null
            }
            if (found == null) {
                emissions.removeAll { it.owner.get() == null || it.emission?.get() == null }
            } else {
                found.pendingEmissions -= 1
                if (found.pendingEmissions == 0) {
                    found.emission = null
                    emissions.remove(found)
                }
            }
            found
        }
        return if (state == null) null else false
    }

    fun clear(viewModel: Any) {
        val state = synchronized(lock) {
            states[viewModel]?.also {
                states.remove(viewModel)
                unindex(it)
            }
        } ?: return
        refreshQueue.cancelTarget(state)
    }

    private fun enqueue(state: State) {
        refreshQueue.enqueueAction(AppleMetadataRefreshKind.COLLECTION_MODEL_REFRESH, target = state) {
            val viewModel = state.owner.get() ?: return@enqueueAction
            val shouldRefresh = synchronized(lock) {
                if (!state.pendingRefresh) false else {
                    state.pendingRefresh = false
                    true
                }
            }
            if (!shouldRefresh) return@enqueueAction
            publishHeader(viewModel)
            publishFooter(viewModel)
            val data = currentData(viewModel) ?: return@enqueueAction
            synchronized(lock) {
                state.pendingEmissions = 1
                state.emission = WeakReference(data)
                emissions.add(state)
            }
            refreshTracks(viewModel)
        }
    }

    private fun stateLocked(viewModel: Any): State =
        states[viewModel] ?: State(viewModel).also { states[viewModel] = it }

    private fun unindex(state: State) = synchronized(lock) {
        state.ids.forEach { id ->
            val entries = byId[id] ?: return@forEach
            entries.remove(state)
            if (entries.isEmpty()) byId.remove(id)
        }
        state.ids = emptySet()
        state.pendingRefresh = false
        state.pendingEmissions = 0
        state.emission = null
        emissions.remove(state)
    }

    private class Transform(val viewModel: Any, val revision: Long, val configuration: Long) {
        val reads = mutableMapOf<String, Alias?>()
    }

    private class State(viewModel: Any) {
        val owner = WeakReference(viewModel)
        var ids: Set<String> = emptySet()
        var pendingRefresh = false
        var pendingEmissions = 0
        var emission: WeakReference<Any>? = null
    }

    companion object {
        fun install(
            runtime: AppleMusicProviderRuntime,
            profile: JSONObject,
            refreshQueue: AppleInAppMetadataRefreshQueue,
            effectiveAlias: (String) -> Alias?,
            request: (Collection<String>) -> Unit,
        ): AppleCollectionMetadataHooks {
            val members = FragmentProfileMembers(runtime.classLoader, profile, "metadataPresentation.collection",
                FragmentMemberRequirements(methods = setOf(
                    "refreshState", "publishHeader", "publishFooter", "getData", "distinct", "trackTransform", "onCleared",
                )))
            val refreshState = members.method("refreshState")
            val publishHeader = members.method("publishHeader")
            val publishFooter = members.method("publishFooter")
            val data = members.method("getData")
            val distinct = members.method("distinct")
            val transform = members.method("trackTransform")
            val cleared = members.method("onCleared")
            val base = refreshState.declaringClass
            val pair = members.type("kotlin.Pair")
            check(publishHeader.declaringClass == base && publishFooter.declaringClass == base &&
                data.declaringClass == base && distinct.declaringClass == base &&
                Modifier.isStatic(distinct.modifiers) &&
                distinct.parameterTypes.contentEquals(arrayOf(pair, pair)) &&
                distinct.returnType == Boolean::class.javaPrimitiveType &&
                cleared.declaringClass.isAssignableFrom(base))
            val transformOwner = transform.declaringClass
            val viewModelField = transformOwner.declaredFields.singleOrNull { base.isAssignableFrom(it.type) }
                ?.apply { isAccessible = true }
                ?: error("metadataPresentation.collection.methods.trackTransform: missing view model field")
            val pairFirst = pair.getMethod("getFirst").apply { isAccessible = true }
            val hooks = AppleCollectionMetadataHooks(
                refreshQueue,
                effectiveAlias,
                request,
                { viewModel -> publishHeader.invoke(viewModel) },
                { viewModel -> publishFooter.invoke(viewModel) },
                { viewModel -> refreshState.invoke(viewModel) },
                { viewModel -> data.invoke(viewModel) },
            )
            listOf(publishHeader, publishFooter).forEach { method ->
                runtime.hookRegistrar.installScopedHook(method,
                    enter = { chain -> hooks.begin(checkNotNull(chain.thisObject)); true },
                    after = { _, _ -> }, exit = hooks::end)
            }
            runtime.hookRegistrar.installScopedHook(transform,
                enter = { chain -> hooks.begin(checkNotNull(viewModelField.get(chain.thisObject))); true },
                after = { _, _ -> }, exit = hooks::end)
            runtime.hookRegistrar.installResultOverrideHook(distinct) { chain, original ->
                val current = chain.args.getOrNull(1)
                hooks.allowDistinct(current?.let(pairFirst::invoke)) ?: original
            }
            runtime.hookRegistrar.installHook(cleared, before = { chain ->
                hooks.clear(checkNotNull(chain.thisObject))
            })
            return hooks
        }
    }
}
