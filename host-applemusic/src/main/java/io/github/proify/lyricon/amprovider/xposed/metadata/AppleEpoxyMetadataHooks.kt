package io.github.proify.lyricon.amprovider.xposed

import android.graphics.Rect
import android.view.View
import dev.amenhancer.module.hook.FragmentMemberRequirements
import dev.amenhancer.module.hook.FragmentProfileMembers
import io.github.libxposed.api.XposedInterface
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalStack
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import org.json.JSONObject

/** Epoxy can copy display text before a holder binds. Rebuild through its own model scheduler. */
internal class AppleEpoxyMetadataHooks(
    private val refreshQueue: AppleInAppMetadataRefreshQueue,
    private val effectiveAlias: (String) -> Alias?,
    private val request: (Collection<String>) -> Unit,
    private val isVisible: (Any, Any) -> Boolean,
    private val rebuild: (Any) -> Unit,
    private val isCachedController: (Any) -> Boolean = { forcedRebuildMethod(it) != null },
) {
    private val lock = Any()
    private val builds = ThreadLocalStack<Build>()
    private val byId = mutableMapOf<String, MutableSet<Controller>>()
    private val controllers = WeakIdentityMap<Any, Controller>(::unindex)
    private var revision = 0L
    private var configuration = 0L
    private var rebuildEpoch = 0L

    fun beginBuild() { builds.push(synchronized(lock) { Build(revision, configuration, rebuildEpoch) }) }

    fun record(id: String, alias: Alias?): Boolean {
        val reads = builds.current?.reads ?: return false
        if (id !in reads) reads[id] = alias
        return true
    }

    fun completeBuild(controller: Any) {
        val build = checkNotNull(builds.current)
        val cachedController = isCachedController(controller)
        val (state, currentRevision, currentConfiguration, clearedRebuild) = synchronized(lock) {
            val state = controllers[controller] ?: if (build.reads.isEmpty()) return else state(controller)
            val cleared = !cachedController || (state.clearedAtEpoch > 0L && build.rebuildEpoch >= state.clearedAtEpoch)
            if (cleared) {
                state.clearedAtEpoch = 0L
                unindex(state)
                state.ids = build.reads.keys.toSet()
                state.ids.forEach { byId.getOrPut(it, ::linkedSetOf).add(state) }
            } else if (build.reads.isNotEmpty()) {
                val added = build.reads.keys - state.ids
                if (added.isNotEmpty()) {
                    state.ids = state.ids + added
                    added.forEach { byId.getOrPut(it, ::linkedSetOf).add(state) }
                }
            }
            BuildCompletion(state, revision, configuration, cleared)
        }
        val stale = currentConfiguration != build.configuration || currentRevision != build.revision &&
            build.reads.any { (id, alias) -> effectiveAlias(id) != alias }
        val shouldRefresh = synchronized(lock) {
            state.pendingRefresh = when {
                revision != currentRevision || configuration != currentConfiguration -> true
                clearedRebuild -> stale
                else -> state.pendingRefresh || stale
            }
            state.pendingRefresh && (clearedRebuild || state.clearedAtEpoch == 0L)
        }
        if (shouldRefresh) enqueue(state)
        val missing = build.reads.filterValues { it == null }.keys
        if (missing.isNotEmpty()) refreshQueue.enqueue(AppleMetadataRefreshIntent(
            kind = AppleMetadataRefreshKind.PAGE_RESOLUTION,
            mediaIds = missing,
            action = { request(it.mediaIds.filter { id -> effectiveAlias(id) == null }) },
        ))
    }

    fun endBuild() { builds.pop() }

    fun attach(controller: Any, recycler: Any) {
        val (state, pendingRefresh) = synchronized(lock) {
            val state = state(controller)
            state.views.removeAll { it.get().let { view -> view == null || view === recycler } }
            state.views.add(WeakReference(recycler))
            state to state.pendingRefresh
        }
        if (pendingRefresh) enqueue(state)
    }

    fun detach(controller: Any, recycler: Any) = synchronized(lock) {
        controllers[controller]?.views?.removeAll { it.get().let { view -> view == null || view === recycler } }
    }

    fun refresh(id: String) {
        val targets = synchronized(lock) {
            revision++
            byId[id]?.toList().orEmpty().onEach { it.pendingRefresh = true }
        }
        targets.forEach(::enqueue)
    }

    fun refreshAll() {
        val targets = synchronized(lock) {
            revision++
            configuration++
            controllers.keys().mapNotNull(controllers::get).filter { it.ids.isNotEmpty() }.onEach {
                it.pendingRefresh = true
            }
        }
        targets.forEach(::enqueue)
    }

    private fun enqueue(state: Controller) {
        refreshQueue.enqueueAction(AppleMetadataRefreshKind.EPOXY_MODEL_BUILD, target = state) {
            val controller = state.owner.get() ?: return@enqueueAction
            val views = synchronized(lock) { state.views.mapNotNull(WeakReference<Any>::get) }
            val shouldRebuild = views.any { isVisible(controller, it) } && synchronized(lock) {
                if (!state.pendingRefresh) false
                else {
                    if (isCachedController(controller)) state.clearedAtEpoch = ++rebuildEpoch
                    true
                }
            }
            if (shouldRebuild) rebuild(controller)
        }
    }

    private fun state(controller: Any): Controller =
        controllers[controller] ?: Controller(controller).also { controllers[controller] = it }

    private fun unindex(state: Controller) {
        state.ids.forEach { id ->
            val states = byId[id] ?: return@forEach
            states.remove(state)
            if (states.isEmpty()) byId.remove(id)
        }
        state.ids = emptySet()
    }

    private class Build(val revision: Long, val configuration: Long, val rebuildEpoch: Long) {
        val reads = mutableMapOf<String, Alias?>()
    }

    private data class BuildCompletion(
        val state: Controller,
        val revision: Long,
        val configuration: Long,
        val clearedRebuild: Boolean,
    )

    private class Controller(controller: Any) {
        val owner = WeakReference(controller)
        val views = mutableListOf<WeakReference<Any>>()
        var ids: Set<String> = emptySet()
        var pendingRefresh = false
        var clearedAtEpoch = 0L
    }

    companion object {
        fun install(
            runtime: AppleMusicProviderRuntime,
            profile: JSONObject,
            refreshQueue: AppleInAppMetadataRefreshQueue,
            effectiveAlias: (String) -> Alias?,
            request: (Collection<String>) -> Unit,
        ): AppleEpoxyMetadataHooks {
            val members = FragmentProfileMembers(runtime.classLoader, profile, "metadataPresentation.epoxy",
                FragmentMemberRequirements(methods = setOf("buildModelsDispatch")))
            val dispatch = members.method("buildModelsDispatch")
            check(Runnable::class.java.isAssignableFrom(dispatch.declaringClass) && dispatch.name == "run")
            val owner = dispatch.declaringClass.declaredFields.single { !Modifier.isStatic(it.modifiers) }
                .apply { isAccessible = true }
            val controller = owner.type
            val recycler = runtime.classLoader.loadClass("androidx.recyclerview.widget.RecyclerView")
            val attach = controller.getDeclaredMethod("onAttachedToRecyclerViewInternal", recycler)
            val detach = controller.getDeclaredMethod("onDetachedFromRecyclerViewInternal", recycler)
            val adapter = controller.getDeclaredMethod("getAdapter")
            val recyclerAdapter = recycler.getMethod("getAdapter")
            val delayedBuild = controller.getDeclaredMethod("requestDelayedModelBuild", Int::class.javaPrimitiveType)
            // Typed controllers forbid the virtual call outside setData. The base scheduler uses current data.
            val schedule = runtime.module.getInvoker(delayedBuild).setType(XposedInterface.Invoker.Type.ORIGIN)
            val visibleBounds = Rect()
            val hooks = AppleEpoxyMetadataHooks(refreshQueue, effectiveAlias, request, { item, view ->
                val root = view as View
                root.isAttachedToWindow && root.isShown && root.windowVisibility == View.VISIBLE &&
                    root.getGlobalVisibleRect(visibleBounds) && recyclerAdapter.invoke(root) === adapter.invoke(item)
            }, rebuildAction { schedule.invokeSpecial(it, 0) })
            runtime.hookRegistrar.installScopedHook(dispatch, enter = { hooks.beginBuild(); true },
                after = { chain, _ -> hooks.completeBuild(checkNotNull(owner.get(chain.thisObject))) }, exit = hooks::endBuild)
            runtime.hookRegistrar.installHook(attach, after = { chain, _ ->
                hooks.attach(checkNotNull(chain.thisObject), checkNotNull(chain.args[0]))
            })
            runtime.hookRegistrar.installHook(detach, after = { chain, _ ->
                hooks.detach(checkNotNull(chain.thisObject), checkNotNull(chain.args[0]))
            })
            return hooks
        }

        internal fun forcedRebuildMethod(target: Any) = target.javaClass.methods.firstOrNull {
            it.name == "requestForcedModelBuild" && it.parameterCount == 0 &&
                it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers)
        }

        private fun cancelPendingBuildMethod(target: Any) = target.javaClass.methods.firstOrNull {
            it.name == "cancelPendingModelBuild" && it.parameterCount == 0 &&
                it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers)
        }

        internal fun rebuildAction(fallback: (Any) -> Unit): (Any) -> Unit = { target ->
            val forced = forcedRebuildMethod(target)
            if (forced == null) fallback(target) else {
                cancelPendingBuildMethod(target)?.invoke(target)
                forced.invoke(target)
            }
        }
    }
}
