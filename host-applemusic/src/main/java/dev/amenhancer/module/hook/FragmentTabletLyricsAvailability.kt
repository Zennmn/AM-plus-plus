package dev.amenhancer.module.hook

import android.widget.ImageView
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import java.util.WeakHashMap

/** Current-item availability for the dedicated tablet pane. */
internal class FragmentTabletLyricsAvailability(
    private val currentItem: () -> Any?,
    private val supportsLyrics: (Any) -> Boolean,
    private val online: () -> Boolean,
    private val offlineLyrics: (Any) -> Boolean,
    private val directLyricsReady: (Any) -> Boolean = { false },
) {
    fun available(): Boolean? = runCatching {
        val item = currentItem() ?: return@runCatching null
        (supportsLyrics(item) && (online() || offlineLyrics(item))) || directLyricsReady(item)
    }.getOrNull()
}

/** The native pane also checks Apple Music connectivity when deciding whether to remain open. */
internal fun installDirectLyricsEntry(
    profile: AppleMusicHostProfile,
    loader: ClassLoader,
    symbols: TargetSymbolResolver,
    registration: HookRegistrationScope,
    directLyricsReady: (Any) -> Boolean,
    onRefreshAvailable: (() -> Unit) -> Unit,
): TargetCapabilityInstall {
    val section = profile.document.optJSONObject("lyricsDirectEntry")
        ?: return TargetCapabilityInstall.Unsupported("No verified direct lyrics entry")
    return runCatching {
        val members = FragmentProfileMembers(
            loader, section, "lyricsDirectEntry",
            FragmentMemberRequirements(
                methods = setOf("paneAvailable", "activity", "bindControls", "notifyPlaybackItem"),
                fields = setOf("controlItem", "controlLyricsButton", "controlLyricsClick"),
            ),
        )
        val availability = members.method("paneAvailable")
        val activity = members.method("activity")
        val bindControls = members.method("bindControls")
        val notifyPlaybackItem = members.method("notifyPlaybackItem")
        val controlItem = members.field("controlItem")
        val controlLyricsButton = members.field("controlLyricsButton")
        val controlLyricsClick = members.field("controlLyricsClick")
        val songLyricsClickClass = members.type(section.getString("songLyricsClickClass"))
        val songLyricsClickAction = if (section.has("songLyricsClickActionId")) {
            members.field("songLyricsClickAction").also {
                check(it.declaringClass == songLyricsClickClass && it.type == Int::class.javaPrimitiveType)
            }
        } else null
        val songLyricsClickActionId = section.optInt("songLyricsClickActionId")
        fun isSongLyricsClick(listener: Any?): Boolean = songLyricsClickClass.isInstance(listener) &&
            (songLyricsClickAction == null || songLyricsClickAction.getInt(listener) == songLyricsClickActionId)
        val songBindings = WeakHashMap<Any, Boolean>()
        val resolvedItem = symbols.resolve(AppleMusicSymbols.LyricsCurrentItemField)
        check(resolvedItem is TargetResolution.Found && resolvedItem.match == SymbolMatch.VERSION_PROFILE &&
            resolvedItem.profileId == profile.id) { resolvedItem.summary }
        val itemField = resolvedItem.value.apply { isAccessible = true }
        check(itemField.declaringClass.isAssignableFrom(availability.declaringClass) &&
            activity.declaringClass.isAssignableFrom(availability.declaringClass))
        check(notifyPlaybackItem.declaringClass === bindControls.declaringClass &&
            notifyPlaybackItem.parameterTypes.single() == controlItem.type &&
            controlLyricsClick.type.isAssignableFrom(songLyricsClickClass))
        check(ModernXposedRuntime.hookMethod(bindControls, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val binding = param.thisObject ?: return
                if (!isSongLyricsClick(controlLyricsClick.get(binding))) {
                    songBindings.remove(binding)
                    return
                }
                val ready = controlItem.get(binding)?.let(directLyricsReady) == true
                songBindings[binding] = ready
                if (ready) (controlLyricsButton.get(binding) as ImageView).isEnabled = true
            }
        }, registration)) { "Direct lyrics player button hook unavailable" }
        check(ModernXposedRuntime.hookMethod(availability, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null || param.result != false) return
                val fragment = param.thisObject ?: return
                if (activity.invoke(fragment) == null) return
                val item = itemField.get(fragment) ?: return
                if (directLyricsReady(item)) param.result = true
            }
        }, registration)) { "Direct lyrics pane availability hook unavailable" }
        onRefreshAvailable {
            runCatching {
                for ((binding, ready) in songBindings.toList()) {
                    if (!isSongLyricsClick(controlLyricsClick.get(binding))) continue
                    val item = controlItem.get(binding) ?: continue
                    if (directLyricsReady(item) != ready) notifyPlaybackItem.invoke(binding, item)
                }
            }.onFailure {
                ModernXposedRuntime.log("Direct lyrics player button refresh failed", it)
            }
        }
        registration.onClose(songBindings::clear)
        TargetCapabilityInstall.Active("Direct lyrics pane availability installed")
    }.getOrElse { error ->
        TargetCapabilityInstall.Degraded("Direct lyrics pane availability unavailable: ${error.message}")
    }
}
