package io.github.proify.lyricon.amprovider.xposed

import android.view.View
import dev.amenhancer.module.hook.FragmentMemberRequirements
import dev.amenhancer.module.hook.FragmentProfileMembers
import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalStack
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import org.json.JSONObject

/** The host's RecyclerView types can be obfuscated independently of the bundled library. */
internal class AppleRecyclerMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val names: JSONObject,
    private val effectiveAlias: (String) -> AppleInternalCatalogResolver.Alias?,
    private val request: (Collection<String>) -> Unit,
    private val refreshQueue: AppleInAppMetadataRefreshQueue,
) {
    private val recyclerClass = runtime.classLoader.loadClass("androidx.recyclerview.widget.RecyclerView")
    private val getAdapter = recyclerClass.getMethod("getAdapter")
    private val members = FragmentProfileMembers(runtime.classLoader, names, "metadataPresentation.recycler",
        FragmentMemberRequirements(methods = setOf("notifyItemChanged", "bindingAdapterPosition")))
    private val notify = members.method("notifyItemChanged")
    private val holderPosition = members.method("bindingAdapterPosition")
    private val holderClass = holderPosition.declaringClass
    private val itemView = holderClass.declaredFields.single {
        !Modifier.isStatic(it.modifiers) && it.type == View::class.java
    }.apply { isAccessible = true }
    private val bindIds = ThreadLocalStack<MutableSet<String>>()
    private val byId = LinkedHashMap<String, MutableSet<Binding>>()
    private val bindings = WeakIdentityMap<Any, Binding>(::removeFromIndex)

    init {
        check(notify.declaringClass == getAdapter.returnType && !Modifier.isStatic(notify.modifiers) &&
            notify.returnType == Void.TYPE && notify.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType)))
    }

    fun installHooks() {
        val signature = arrayOf(holderClass, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        val bind = recyclerClass.declaredClasses.asSequence().flatMap { it.declaredMethods.asSequence() }.single {
            !Modifier.isStatic(it.modifiers) && it.returnType == Boolean::class.javaPrimitiveType &&
                it.parameterTypes.contentEquals(signature)
        }
        val owner = bind.declaringClass.declaredFields.single { it.type == recyclerClass && !Modifier.isStatic(it.modifiers) }
            .apply { isAccessible = true }
        runtime.hookRegistrar.installScopedHook(bind, enter = {
            bindIds.push(linkedSetOf())
            true
        }, after = { chain, result ->
            if (result != true) return@installScopedHook
            val holder = chain.args[0]!!
            bindings[holder]?.let(::remove)
            val ids = checkNotNull(bindIds.current)
            if (ids.isEmpty()) return@installScopedHook
            val recycler = owner.get(chain.thisObject)
            val adapter = getAdapter.invoke(recycler) ?: return@installScopedHook
            val root = root(holder)
            val binding = Binding(holder, root, adapter, chain.args[1] as Int, ids)
            bindings[holder] = binding
            ids.forEach { id -> byId.getOrPut(id, ::linkedSetOf).add(binding) }
            val missing = ids.filter { effectiveAlias(it) == null }
            if (missing.isNotEmpty()) refreshQueue.enqueueAction(AppleMetadataRefreshKind.VISIBLE_RESOLUTION, target = root) {
                if (isCurrent(binding)) request(missing)
            }
        }, exit = { bindIds.pop() })
    }

    fun record(mediaId: String): Boolean {
        val ids = bindIds.current ?: return false
        ids.add(mediaId)
        return true
    }

    fun root(holder: Any): View = itemView.get(holder) as View

    fun isBound(holder: Any, root: View, adapter: Any, position: Int): Boolean {
        val recycler = root.parent?.takeIf(recyclerClass::isInstance) ?: return false
        return root.isAttachedToWindow && root.isShown && getAdapter.invoke(recycler) === adapter &&
            holderPosition.invoke(holder) == position
    }

    fun notify(adapter: Any, position: Int) { notify.invoke(adapter, position) }

    fun refresh(mediaId: String) {
        byId[mediaId]?.toList()?.forEach { binding ->
            val holder = binding.holder.get()
            val root = binding.root.get()
            if (holder == null || root == null) {
                remove(binding)
                return@forEach
            }
            refreshQueue.enqueueAction(AppleMetadataRefreshKind.GENERIC_RECYCLER_NOTIFY, target = root) {
                if (isCurrent(binding)) binding.adapter.get()?.let { notify(it, binding.position) }
            }
        }
    }

    fun refreshAll() { byId.keys.toList().forEach(::refresh) }

    private fun isCurrent(binding: Binding): Boolean {
        val holder = binding.holder.get() ?: return false
        val root = binding.root.get() ?: return false
        val adapter = binding.adapter.get() ?: return false
        return bindings[holder] === binding && isBound(holder, root, adapter, binding.position)
    }

    private fun remove(binding: Binding) {
        binding.holder.get()?.let(bindings::remove)
        removeFromIndex(binding)
    }

    private fun removeFromIndex(binding: Binding) {
        binding.ids.forEach { id ->
            val refs = byId[id] ?: return@forEach
            refs.remove(binding)
            if (refs.isEmpty()) byId.remove(id)
        }
    }

    private class Binding(holder: Any, root: View, adapter: Any, val position: Int, val ids: Set<String>) {
        val holder = WeakReference(holder)
        val root = WeakReference(root)
        val adapter = WeakReference(adapter)
    }
}
