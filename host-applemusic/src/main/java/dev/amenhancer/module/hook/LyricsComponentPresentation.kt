package dev.amenhancer.module.hook

import android.view.View
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.config.TargetConfigClient
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Keeps the native player chrome in sync while a direct TTML document is displayed. */
internal class LyricsComponentPresentation private constructor(
    private val members: FragmentProfileMembers,
    private val menu: FragmentProfileMembers,
) {
    data class Annotations(val translation: Boolean, val pronunciation: Boolean)

    private data class Presentation(
        var annotations: Annotations,
        var nativeTranslation: Boolean?,
        var nativePronunciation: Boolean?,
        var nativeAnchorVisibility: Int,
        var nativeEmptyVisibility: Int,
    )

    private val displayed = WeakHashMap<Any, Presentation>()
    private val viewModel = members.field("viewModel")
    private val emptyLabel = members.field("emptyLabel")
    private val loadingFragment = members.field("loadingFragment")
    private val finishLoading = members.method("finishLoading")
    private val binding = menu.field("fragmentBinding")
    private val menuAnchor = menu.field("menuAnchor")
    private val liveValue = members.method("liveValue")
    private val setLiveValue = members.method("setLiveValue")
    private val translationAvailable = members.method("translationAvailable")
    private val pronunciationAvailable = members.method("pronunciationAvailable")
    private val translationPreference = members.method("translationPreference")
    private val pronunciationPreference = members.method("pronunciationPreference")
    private val setTranslationPreference = members.method("setTranslationPreference")
    private val setPronunciationPreference = members.method("setPronunciationPreference")

    fun annotations(fragment: Any): Annotations? = displayed[fragment]?.annotations

    fun translationSelected(fragment: Any): Boolean? = selected(fragment, translationPreference)
    fun pronunciationSelected(fragment: Any): Boolean? = selected(fragment, pronunciationPreference)

    fun toggleTranslation(fragment: Any) {
        if (annotations(fragment)?.translation != true) return
        setTranslationPreference.invoke(null, translationSelected(fragment) != true)
    }

    fun togglePronunciation(fragment: Any) {
        if (annotations(fragment)?.pronunciation != true) return
        setPronunciationPreference.invoke(null, pronunciationSelected(fragment) != true)
    }

    fun apply(fragment: Any, translation: Boolean, pronunciation: Boolean) {
        val vm = viewModel.get(fragment) ?: return
        val views = binding.get(fragment) ?: return
        val anchor = menuAnchor.get(views) as View
        val empty = emptyLabel.get(views) as View
        val annotations = Annotations(translation, pronunciation)
        val state = displayed.getOrPut(fragment) {
            Presentation(
                annotations,
                value(translationAvailable.invoke(vm)),
                value(pronunciationAvailable.invoke(vm)),
                anchor.visibility,
                empty.visibility,
            )
        }
        state.annotations = annotations
        updateAnnotations(vm, anchor, state)
        empty.visibility = View.GONE
        // The direct document bypasses the native installer's loading completion.
        finishLoading.invoke(fragment)
    }

    fun restore(fragment: Any) {
        val state = displayed.remove(fragment) ?: return
        val vm = viewModel.get(fragment) ?: return
        publish(translationAvailable.invoke(vm), state.nativeTranslation)
        publish(pronunciationAvailable.invoke(vm), state.nativePronunciation)
        val views = binding.get(fragment) ?: return
        (menuAnchor.get(views) as View).visibility = state.nativeAnchorVisibility
        (emptyLabel.get(views) as View).visibility = state.nativeEmptyVisibility
    }

    private fun selected(fragment: Any, preference: Method): Boolean? =
        viewModel.get(fragment)?.let { value(preference.invoke(it)) }

    private fun value(result: Any?): Boolean? = result?.let { liveValue.invoke(it) as? Boolean }

    private fun publish(result: Any?, next: Boolean?) {
        if (result != null && value(result) != next) setLiveValue.invoke(result, next)
    }

    private fun updateAnnotations(vm: Any, anchor: View, state: Presentation) {
        val (translation, pronunciation) = state.annotations
        publish(translationAvailable.invoke(vm), translation)
        publish(pronunciationAvailable.invoke(vm), pronunciation)
        anchor.visibility = when {
            translation || pronunciation -> View.VISIBLE
            TargetConfigClient.currentSettings().customLyricsEnabled -> state.nativeAnchorVisibility
            else -> View.GONE
        }
    }

    private fun nativeAnnotationsChanged(fragment: Any, state: Presentation) {
        val vm = viewModel.get(fragment) ?: return
        val views = binding.get(fragment) ?: return
        val anchor = menuAnchor.get(views) as View
        state.nativeTranslation = value(translationAvailable.invoke(vm))
        state.nativePronunciation = value(pronunciationAvailable.invoke(vm))
        state.nativeAnchorVisibility = anchor.visibility
        updateAnnotations(vm, anchor, state)
    }

    private fun nativeEmptyChanged(fragment: Any, state: Presentation) {
        val views = binding.get(fragment) ?: return
        val empty = emptyLabel.get(views) as View
        state.nativeEmptyVisibility = empty.visibility
        empty.visibility = View.GONE
    }

    private fun register(scope: HookRegistrationScope) {
        fun observe(method: Method, update: (Any, Presentation) -> Unit) {
            check(ModernXposedRuntime.hookMethod(method, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val fragment = param.thisObject ?: return
                    val state = displayed[fragment] ?: return
                    runCatching { update(fragment, state) }.onFailure { error ->
                        ModernXposedRuntime.log("Fantastic lyric presentation update failed", error)
                    }
                }
            }, scope)) { "Native lyric presentation hook was rejected: " + method.name }
        }

        observe(menu.method("evaluate"), ::nativeAnnotationsChanged)
        observe(members.method("setEmpty"), ::nativeEmptyChanged)
        check(ModernXposedRuntime.hookMethod(members.method("showLoading"), object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val fragment = param.thisObject?.let(loadingFragment::get) ?: return
                if (displayed.containsKey(fragment)) param.result = null
            }
        }, scope)) { "Native lyric loading hook was rejected" }
    }

    companion object {
        private const val SECTION = "lyricsComponentPresentation"

        fun create(
            profile: AppleMusicHostProfile,
            loader: ClassLoader,
            scope: HookRegistrationScope,
        ): LyricsComponentPresentation? {
            val names = profile.document.optJSONObject(SECTION) ?: return null
            return runCatching {
                val members = FragmentProfileMembers(
                    loader, names, SECTION, FragmentMemberRequirements(
                        methods = setOf(
                            "liveValue", "setLiveValue", "translationAvailable", "pronunciationAvailable",
                            "translationPreference", "pronunciationPreference", "setTranslationPreference",
                            "setPronunciationPreference", "setEmpty", "finishLoading", "showLoading",
                        ),
                        fields = setOf("viewModel", "emptyLabel", "loadingFragment"),
                    ),
                )
                val menu = FragmentProfileMembers(
                    loader, profile.document.getJSONObject("lyricsMenu"), "lyricsMenu",
                    FragmentMemberRequirements(
                        methods = setOf("evaluate"), fields = setOf("fragmentBinding", "menuAnchor"),
                    ),
                )
                LyricsComponentPresentation(members, menu).also { it.register(scope) }
            }.onFailure { ModernXposedRuntime.log("Fantastic lyric presentation contract failed", it) }
                .getOrNull()
        }
    }
}
