package io.github.proify.lyricon.amprovider.xposed

import android.os.Looper
import dev.amenhancer.module.hook.FragmentMemberRequirements
import dev.amenhancer.module.hook.FragmentProfileMembers
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Alias
import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalReentryGuard
import java.lang.reflect.Modifier
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** A native Compose state read subscribes the active RecomposeScope to its catalog ID. */
internal class AppleComposeLockupMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    names: JSONObject,
    private val effectiveAlias: (String) -> Alias?,
    private val request: (Collection<String>) -> Unit,
    private val refreshQueue: AppleInAppMetadataRefreshQueue,
) {
    private val members = FragmentProfileMembers(runtime.classLoader, names, "metadataPresentation",
        FragmentMemberRequirements(methods = setOf("createState", "readState", "writeState", "lockup", "lockupOverride")))
    private val create = members.method("createState")
    private val read = members.method("readState")
    private val write = members.method("writeState")
    private val lockup = members.method("lockup")
    private val lockupOverride = members.method("lockupOverride")
    private val rendering = ThreadLocalReentryGuard()
    private val collected = ReferenceQueue<Any>()
    private val states = ConcurrentHashMap<String, RowState>()

    fun installHooks() {
        check(Modifier.isStatic(create.modifiers) && create.parameterTypes.contentEquals(arrayOf(Any::class.java)) &&
            read.declaringClass.isAssignableFrom(create.returnType) && read.parameterCount == 0 && read.returnType == Any::class.java &&
            write.declaringClass == read.declaringClass && write.parameterTypes.contentEquals(arrayOf(Any::class.java)) &&
            write.returnType == Void.TYPE && !Modifier.isStatic(read.modifiers) && !Modifier.isStatic(write.modifiers))
        check(!Modifier.isStatic(lockup.modifiers) && lockup.parameterTypes.getOrNull(2) == List::class.java && lockup.returnType == Void.TYPE)
        check(lockupOverride.declaringClass.superclass == lockup.declaringClass && lockupOverride.name == lockup.name &&
            lockupOverride.parameterTypes.contentEquals(lockup.parameterTypes) && lockupOverride.returnType == Void.TYPE &&
            !Modifier.isStatic(lockupOverride.modifiers))
        listOf(lockup, lockupOverride).forEach { row ->
            runtime.hookRegistrar.installScopedHook(row, enter = { rendering.enter(); true },
                after = { _, _ -> }, exit = rendering::exit)
        }
    }

    fun observe(mediaId: String, alias: Alias?, allowOutsideLockup: Boolean = true): Boolean {
        if (Looper.myLooper() != runtime.mainHandler.looper) return false
        if (!rendering.isActive && !allowOutsideLockup) return false
        val state = states[mediaId]?.get() ?: checkNotNull(create.invoke(null, alias)).also {
            while (true) {
                val stale = collected.poll() as? RowState ?: break
                states.remove(stale.mediaId, stale)
            }
            states[mediaId] = RowState(mediaId, it, collected)
        }
        read.invoke(state)
        if (alias == null) {
            refreshQueue.enqueueAction(AppleMetadataRefreshKind.VISIBLE_RESOLUTION, mediaId = mediaId, target = state) {
                request(listOf(mediaId))
            }
        }
        return true
    }

    fun refresh(mediaId: String) {
        val entry = states[mediaId] ?: return
        val state = entry.get()
        if (state == null) {
            states.remove(mediaId, entry)
            return
        }
        refreshQueue.enqueueAction(AppleMetadataRefreshKind.COMPOSE_ROW_STATE, mediaId = mediaId, target = state) {
            if (states[mediaId]?.get() === state) write.invoke(state, effectiveAlias(mediaId))
        }
    }

    fun refreshAll() { states.keys.forEach(::refresh) }

    private class RowState(val mediaId: String, state: Any, collected: ReferenceQueue<Any>) :
        WeakReference<Any>(state, collected)
}
