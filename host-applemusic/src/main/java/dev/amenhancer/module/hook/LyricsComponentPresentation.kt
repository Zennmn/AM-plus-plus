package dev.amenhancer.module.hook

import io.github.zennmn.lyrickt.LyricSong

import android.view.View
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Presents the displayed component document's annotations in Apple Music's menu. */
internal class LyricsComponentPresentation private constructor(
    private val members: FragmentProfileMembers,
    private val menu: FragmentProfileMembers,
) {
    data class Annotations(val translation: Boolean, val pronunciation: Boolean) {
        fun withPronunciationPolicy(hideChinese: Boolean, chinese: Boolean): Annotations =
            if (hideChinese && chinese) copy(pronunciation = false) else this

        fun pronunciationAsPrimary(option: Enum<*>?): Boolean = pronunciation && when (option?.name) {
            "TRANSLITERATION", "PRONUNCIATION" -> true
            else -> false
        }
    }

    private data class Presentation(
        val direct: Boolean,
        var annotations: Annotations,
        var nativeTranslation: Boolean?,
        var nativePronunciation: Boolean?,
        var nativeAnchorVisibility: Int,
        var nativeEmptyVisibility: Int,
        var pronunciationLayout: Enum<*>?,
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
    private var pronunciationLayoutGetter: Method? = null

    fun annotations(fragment: Any): Annotations? = displayed[fragment]?.annotations

    fun pronunciationAsPrimary(fragment: Any): Boolean =
        displayed[fragment]?.let { it.annotations.pronunciationAsPrimary(it.pronunciationLayout) } == true

    fun syncPronunciationLayout(fragment: Any) {
        displayed[fragment]?.let { it.pronunciationLayout = readPronunciationLayout() }
    }

    fun translationSelected(fragment: Any): Boolean? = selected(fragment, translationPreference)
    fun pronunciationSelected(fragment: Any): Boolean? = selected(fragment, pronunciationPreference)

    fun translationAvailable(fragment: Any): Boolean =
        (annotations(fragment)?.translation ?: selected(fragment, translationAvailable)) == true

    fun pronunciationAvailable(fragment: Any): Boolean =
        (annotations(fragment)?.pronunciation ?: selected(fragment, pronunciationAvailable)) == true

    fun nativePronunciationAsPrimary(): Boolean =
        readPronunciationLayout()?.name?.let { it != "LYRICS" } == true

    fun translationActive(fragment: Any): Boolean =
        annotationsActive(translationAvailable(fragment), translationSelected(fragment),
            pronunciationAvailable(fragment), pronunciationSelected(fragment))

    fun toggleTranslation(fragment: Any) {
        if (annotations(fragment)?.translation != true) return
        setAnnotationPreference(members, TabletTranslationAction.TRANSLATION, translationSelected(fragment) != true)
    }

    fun togglePronunciation(fragment: Any) {
        if (annotations(fragment)?.pronunciation != true) return
        setAnnotationPreference(members, TabletTranslationAction.PRONUNCIATION, pronunciationSelected(fragment) != true)
    }

    fun apply(fragment: Any, annotations: Annotations, direct: Boolean) {
        val previous = displayed[fragment]
        if (previous != null && previous.direct != direct) restore(fragment)
        val vm = viewModel.get(fragment) ?: return
        val views = binding.get(fragment) ?: return
        val anchor = menuAnchor.get(views) as View
        val empty = emptyLabel.get(views) as View
        val state = displayed.getOrPut(fragment) {
            Presentation(
                direct,
                annotations,
                value(translationAvailable.invoke(vm)),
                value(pronunciationAvailable.invoke(vm)),
                anchor.visibility,
                empty.visibility,
                readPronunciationLayout(),
            )
        }
        state.annotations = annotations
        refresh(fragment)
    }

    fun refresh(fragment: Any) {
        val state = displayed[fragment] ?: return
        val vm = viewModel.get(fragment) ?: return
        val views = binding.get(fragment) ?: return
        updateAnnotations(vm, menuAnchor.get(views) as View, state)
        if (state.direct) {
            (emptyLabel.get(views) as View).visibility = View.GONE
            // A direct document can bypass the native installer's loading completion.
            finishLoading.invoke(fragment)
        }
    }

    fun restore(fragment: Any) {
        val state = displayed.remove(fragment) ?: return
        val vm = viewModel.get(fragment) ?: return
        if (state.direct) {
            publish(translationAvailable.invoke(vm), state.nativeTranslation)
            publish(pronunciationAvailable.invoke(vm), state.nativePronunciation)
        }
        val views = binding.get(fragment) ?: return
        (menuAnchor.get(views) as View).visibility = state.nativeAnchorVisibility
        if (state.direct) (emptyLabel.get(views) as View).visibility = state.nativeEmptyVisibility
    }

    private fun selected(fragment: Any, preference: Method): Boolean? =
        viewModel.get(fragment)?.let { value(preference.invoke(it)) }

    private fun value(result: Any?): Boolean? = result?.let { liveValue.invoke(it) as? Boolean }

    private fun readPronunciationLayout(): Enum<*>? = pronunciationLayoutGetter?.invoke(null) as? Enum<*>

    private fun publish(result: Any?, next: Boolean?) {
        if (result != null && value(result) != next) setLiveValue.invoke(result, next)
    }

    private fun updateAnnotations(vm: Any, anchor: View, state: Presentation) {
        val (translation, pronunciation) = state.annotations
        if (state.direct) {
            publish(translationAvailable.invoke(vm), translation)
            publish(pronunciationAvailable.invoke(vm), pronunciation)
        }
        // The component always offers global and output timing, even without annotations.
        anchor.visibility = View.VISIBLE
    }

    private fun nativeAnnotationsChanged(fragment: Any, state: Presentation) {
        val vm = viewModel.get(fragment) ?: return
        val views = binding.get(fragment) ?: return
        val anchor = menuAnchor.get(views) as View
        if (state.direct) {
            state.nativeTranslation = value(translationAvailable.invoke(vm))
            state.nativePronunciation = value(pronunciationAvailable.invoke(vm))
        }
        state.nativeAnchorVisibility = anchor.visibility
        updateAnnotations(vm, anchor, state)
    }

    private fun nativeEmptyChanged(fragment: Any, state: Presentation) {
        if (!state.direct) return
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
                if (displayed[fragment]?.direct == true) param.result = null
            }
        }, scope)) { "Native lyric loading hook was rejected" }
    }

    private fun registerPronunciationLayout(
        loader: ClassLoader,
        names: JSONObject,
        scope: HookRegistrationScope,
        onLayoutChanged: (Any) -> Unit,
    ) {
        val members = FragmentProfileMembers(
            loader, names, "$SECTION.pronunciationLayout",
            FragmentMemberRequirements(
                methods = setOf("getOption", "optionChanged"),
                fields = setOf("observerFragment"),
            ),
        )
        val getOption = members.method("getOption")
        val observerFragment = members.field("observerFragment")
        check(ModernXposedRuntime.hookMethod(members.method("optionChanged"), object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val fragment = observerFragment.get(param.thisObject) ?: return
                val state = displayed[fragment] ?: return
                val previous = state.annotations.pronunciationAsPrimary(state.pronunciationLayout)
                state.pronunciationLayout = param.args[0] as? Enum<*>
                if (previous != pronunciationAsPrimary(fragment)) onLayoutChanged(fragment)
            }
        }, scope)) { "Native lyric pronunciation layout hook was rejected" }
        pronunciationLayoutGetter = getOption
    }

    companion object {
        private const val SECTION = "lyricsComponentPresentation"
        private val preferenceSetters = mapOf(
            TabletTranslationAction.TRANSLATION to "setTranslationPreference",
            TabletTranslationAction.PRONUNCIATION to "setPronunciationPreference",
        )

        fun preferenceMembers(profile: AppleMusicHostProfile, loader: ClassLoader): FragmentProfileMembers {
            val declared = profile.document.getJSONObject(SECTION).getJSONObject("methods")
            val roles = preferenceSetters.values.toSet()
            val setters = JSONObject().apply { roles.forEach { put(it, declared.getJSONObject(it)) } }
            return FragmentProfileMembers(loader, JSONObject().put("methods", setters), SECTION,
                FragmentMemberRequirements(methods = roles))
        }

        fun setAnnotationPreference(members: FragmentProfileMembers, action: TabletTranslationAction, selected: Boolean) {
            members.method(preferenceSetters.getValue(action)).invoke(null, selected)
        }

        fun annotationsActive(
            translationAvailable: Boolean,
            translationSelected: Boolean?,
            pronunciationAvailable: Boolean,
            pronunciationSelected: Boolean?,
        ): Boolean = (translationAvailable && translationSelected == true) ||
            (pronunciationAvailable && pronunciationSelected == true)

        fun nativeTranslationState(profile: AppleMusicHostProfile, loader: ClassLoader): ((Any) -> Boolean)? {
            val names = profile.document.optJSONObject(SECTION) ?: return null
            return runCatching {
                val members = FragmentProfileMembers(loader, names, SECTION, FragmentMemberRequirements(
                    fields = setOf("viewModel"),
                    methods = setOf("liveValue", "translationAvailable", "translationPreference",
                        "pronunciationAvailable", "pronunciationPreference"),
                ))
                val viewModel = members.field("viewModel")
                val translationAvailable = members.method("translationAvailable")
                val translationPreference = members.method("translationPreference")
                val pronunciationAvailable = members.method("pronunciationAvailable")
                val pronunciationPreference = members.method("pronunciationPreference")
                val value = members.method("liveValue")
                val active: (Any) -> Boolean = { fragment ->
                    val vm = viewModel.get(fragment)
                    fun flag(method: Method) = method.invoke(vm)?.let { value.invoke(it) } == true
                    vm != null && annotationsActive(flag(translationAvailable), flag(translationPreference),
                        flag(pronunciationAvailable), flag(pronunciationPreference))
                }
                active
            }.onFailure { ModernXposedRuntime.log("Tablet translation state unavailable", it) }.getOrNull()
        }

        fun create(
            profile: AppleMusicHostProfile,
            loader: ClassLoader,
            scope: HookRegistrationScope,
            onLayoutChanged: (Any) -> Unit,
        ): LyricsComponentPresentation? {
            val names = profile.document.optJSONObject(SECTION) ?: return null
            return runCatching {
                val members = FragmentProfileMembers(
                    loader, names, SECTION, FragmentMemberRequirements(
                        methods = setOf(
                            "liveValue", "setLiveValue", "translationAvailable", "pronunciationAvailable",
                            "translationPreference", "pronunciationPreference", "setEmpty", "finishLoading", "showLoading",
                        ) + preferenceSetters.values,
                        fields = setOf("viewModel", "emptyLabel", "loadingFragment"),
                    ),
                )
                val menu = FragmentProfileMembers(
                    loader, profile.document.getJSONObject("lyricsMenu"), "lyricsMenu",
                    FragmentMemberRequirements(
                        methods = setOf("evaluate"), fields = setOf("fragmentBinding", "menuAnchor"),
                    ),
                )
                val layout = names.optJSONObject("pronunciationLayout").takeIf {
                    names.optInt("contractVersion") == 2
                }
                LyricsComponentPresentation(members, menu).also { presentation ->
                    presentation.register(scope)
                    if (layout != null) {
                        runCatching { presentation.registerPronunciationLayout(loader, layout, scope, onLayoutChanged) }
                            .onFailure { ModernXposedRuntime.log("Fantastic lyric pronunciation layout unavailable", it) }
                    }
                }
            }.onFailure { ModernXposedRuntime.log("Fantastic lyric presentation contract failed", it) }
                .getOrNull()
        }
    }
}

internal fun LyricSong.annotations(): LyricsComponentPresentation.Annotations {
    var translation = false
    var pronunciation = false
    for (line in lines) {
        translation = translation || line.main.translation.isNotBlank() || line.background.translation.isNotBlank()
        pronunciation = pronunciation || line.main.pronunciation.isNotBlank() ||
            line.background.pronunciation.isNotBlank() ||
            line.main.tokens.any { it.pronunciation.isNotBlank() } ||
            line.background.tokens.any { it.pronunciation.isNotBlank() }
        if (translation && pronunciation) break
    }
    return LyricsComponentPresentation.Annotations(translation, pronunciation)
}
