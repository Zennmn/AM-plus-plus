package dev.amenhancer.module.hook

import android.annotation.SuppressLint
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import dev.amenhancer.host.applemusic.AppleMusicHostProfile

/** Removes children saved in the retired right-hand container before Fragment view restoration. */
internal object RetiredFragmentPane {
    internal const val RIGHT_HOST_ID = 0x00a71606
    private const val RIGHT_TAG_SUFFIX = ":am++:1606:right"

    fun <T : Any> removeChildren(candidates: List<T?>, idOf: (T) -> Int, commit: (List<T>) -> Unit) {
        val retired = candidates.filterNotNull().filter { idOf(it) == RIGHT_HOST_ID }
        if (retired.isNotEmpty()) commit(retired)
    }

    @SuppressLint("ResourceType") // Matches the former runtime container ID in Fragment saved state.
    fun install(loader: ClassLoader, profile: AppleMusicHostProfile) {
        val names = profile.document.optJSONObject("retiredFragmentPane") ?: return
        val members = FragmentProfileMembers(loader, names, "retiredFragmentPane", FragmentMemberRequirements(
            methods = setOf("createView", "childManager", "findFragment", "fragmentId", "tagAccessor", "remove"),
            constructors = setOf("transaction"),
        ))
        val actions = FragmentProfileMembers(loader,
            profile.document.getJSONObject("standalonePlayer").getJSONObject("actionSheet"),
            "retiredFragmentPane.transaction", FragmentMemberRequirements(methods = setOf("commitNow")))
        val tag = members.method("tagAccessor")
        val tags = checkNotNull(tag.declaringClass.enumConstants).filter {
            (it as Enum<*>).name in setOf("LYRICS", "QUEUE")
        }.associate { (it as Enum<*>).name to (tag.invoke(it) as String) }
        val retiredTags = tags.values + (tags.getValue("LYRICS") + RIGHT_TAG_SUFFIX)

        check(ModernXposedRuntime.hookMethod(members.method("createView"), object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null || param.args.getOrNull(2) == null) return
                val root = param.result as? ViewGroup ?: return
                runCatching {
                    val manager = members.method("childManager").invoke(param.thisObject)
                    fun removeRetired() {
                        val candidates = retiredTags.map { members.method("findFragment").invoke(manager, it) }
                        removeChildren(candidates, { members.method("fragmentId").invoke(it) as Int }) { retired ->
                            val transaction = members.constructor("transaction").newInstance(manager)
                            retired.forEach { members.method("remove").invoke(transaction, it) }
                            actions.method("commitNow").invoke(transaction)
                        }
                    }
                    try {
                        removeRetired()
                    } catch (_: Exception) {
                        // If the manager is busy, let its pending restore find a container.
                        // Remove the placeholder with the retired children on the next main turn.
                        val placeholder = FrameLayout(root.context).apply {
                            id = RIGHT_HOST_ID
                            visibility = View.GONE
                        }
                        root.addView(placeholder, 0, 0)
                        root.post {
                            runCatching { removeRetired() }.onSuccess { root.removeView(placeholder) }
                                .onFailure { ModernXposedRuntime.log("Could not remove retired player pane", it) }
                        }
                    }
                }.onFailure { ModernXposedRuntime.log("Could not restore retired player pane", it) }
            }
        }))
    }
}
