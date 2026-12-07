package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.hook.TabletTranslationAction.*
import kotlin.math.roundToInt

/**
 * Adds the module's entry to the Apple Music lyrics menu and uses the displayed
 * document's annotation tracks while Fantastic owns the lyrics panel.
 */
internal class AppleMusicLyricsMenuTarget(
    private val profile: AppleMusicHostProfile,
    private val loader: ClassLoader,
    private val onOpen: (Activity) -> Unit,
    private val presentation: LyricsComponentPresentation?,
    private val showCustomEntry: () -> Boolean = { true },
    private val songId: () -> Long? = { null },
) {
    private val rowTag = Any()
    private val iconIds = HashMap<String, Int>()
    private val rowResources = profile.document.optJSONObject("lyricsMenu")
        ?.optJSONObject("resources")
    private val layoutName: String = rowResources?.optString("rowLayout").orEmpty()
    private val endIconName: String = rowResources?.optString("endIcon").orEmpty()
    private val separatorName: String = rowResources?.optString("separator").orEmpty()

    @Volatile
    private var popup: PopupWindow? = null

    @Volatile
    private var installedResult: TargetCapabilityInstall? = null

    @Volatile
    private var enabled = false
    private var menuMembers: FragmentProfileMembers? = null

    @Synchronized
    fun install(registration: HookRegistrationScope): TargetCapabilityInstall {
        installedResult?.let { return it }

        val names = profile.document.optJSONObject("lyricsMenu")
        if (names == null) {
            return TargetCapabilityInstall.Unsupported(
                "The native lyrics menu contract is not available for ${profile.id}",
            ).also { installedResult = it }
        }
        if (layoutName.isBlank()) {
            return TargetCapabilityInstall.Degraded(
                "The native lyrics menu row layout is missing for ${profile.id}",
            ).also { installedResult = it }
        }
        val members = try {
            FragmentProfileMembers(
                loader = loader,
                names = names,
                section = "lyricsMenu",
                required = FragmentMemberRequirements(
                    methods = setOf("evaluate", "chromeVisibility", "resume", "getActivity"),
                    fields = setOf(
                        "listenerFragment",
                        "fragmentBinding",
                        "fragmentPopup",
                        "menuAnchor",
                    ),
                    constructors = setOf("menuReadyCallback"),
                ),
            )
        } catch (error: Throwable) {
            return TargetCapabilityInstall.Degraded(
                "Lyrics menu contract failed for ${profile.id}: ${error.message ?: error.javaClass.simpleName}",
            ).also { installedResult = it }
        }

        val result = runCatching {
            check(
                ModernXposedRuntime.hookMethod(
                    members.constructor("menuReadyCallback"),
                    object : ModernMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!enabled || param.throwable != null) return
                            val listener = param.args.firstOrNull() ?: return
                            if (!members.field("listenerFragment").declaringClass.isInstance(listener)) return
                            runCatching { appendRow(listener, members, param.thisObject as? Runnable) }.onFailure { error ->
                                ModernXposedRuntime.log("Lyrics menu row append failed", error)
                            }
                        }
                    },
                    registration,
                ),
            ) { "Native lyrics menu preparation hook was rejected" }

            check(
                ModernXposedRuntime.hookMethod(
                    members.method("evaluate"),
                    object : ModernMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!enabled || param.throwable != null) return
                            val fragment = param.thisObject ?: return
                            if (presentation?.annotations(fragment) != null) return
                            runCatching { ensureVisible(fragment, members) }.onFailure { error ->
                                ModernXposedRuntime.log("Lyrics menu anchor evaluation failed", error)
                            }
                        }
                    },
                    registration,
                ),
            ) { "Native lyrics menu visibility hook was rejected" }

            check(
                ModernXposedRuntime.hookMethod(
                    members.method("chromeVisibility"),
                    object : ModernMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!enabled || param.throwable != null) return
                            val fragment = param.thisObject ?: return
                            val visibility = param.args.firstOrNull() as? Int ?: return
                            if (visibility != View.VISIBLE) return
                            runCatching { ensureVisible(fragment, members) }.onFailure { error ->
                                ModernXposedRuntime.log("Lyrics menu chrome visibility failed", error)
                            }
                        }
                    },
                    registration,
                ),
            ) { "Native lyrics menu chrome visibility hook was rejected" }

            check(
                ModernXposedRuntime.hookMethod(
                    members.method("resume"),
                    object : ModernMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!enabled || param.throwable != null) return
                            val fragment = param.thisObject ?: return
                            runCatching { ensureVisible(fragment, members) }.onFailure { error ->
                                ModernXposedRuntime.log("Lyrics menu resume visibility failed", error)
                            }
                        }
                    },
                    registration,
                ),
            ) { "Native lyrics menu resume hook was rejected" }

            menuMembers = members
            enabled = true
            TargetCapabilityInstall.Active(
                "Native lyrics menu entry installed; ${profile.id}",
            )
        }.getOrElse { error ->
            enabled = false
            TargetCapabilityInstall.Degraded(
                "Lyrics menu registration failed for ${profile.id}: " +
                    (error.message ?: error.javaClass.simpleName),
            )
        }

        registration.onClose {
            popup?.let { active ->
                if (active.isShowing) runCatching { active.dismiss() }
            }
            popup = null
            enabled = false
            menuMembers = null
        }
        installedResult = result
        return result
    }

    fun glassMenu(fragment: Any, anchor: View, canBindNativeRow: Boolean): TabletTranslationMenu? {
        val state = presentation ?: return null
        val members = menuMembers ?: return null
        val binding = members.field("fragmentBinding").get(fragment) ?: return null
        if (members.field("menuAnchor").get(binding) !== anchor) return null
        if ((members.field("fragmentPopup").get(fragment) as? PopupWindow)?.isShowing == true) return null
        val component = state.annotations(fragment) != null
        if (!component && (!canBindNativeRow || !TranslationsPopupOffsetHook.canSuppress ||
                !anchor.hasOnClickListeners() ||
                !Runnable::class.java.isAssignableFrom(members.constructor("menuReadyCallback").declaringClass))) return null

        val translationSelected = state.translationSelected(fragment) == true
        val translation = state.translationAvailable(fragment)
        val pronunciation = state.pronunciationAvailable(fragment)
        val pronunciationSelected = state.pronunciationSelected(fragment) == true
        val rows = buildList {
            if (pronunciation) {
                val primary = if (component) state.pronunciationAsPrimary(fragment) else state.nativePronunciationAsPrimary()
                annotationLabel(anchor.context, if (primary) "original" else "pronunciation", pronunciationSelected)?.let {
                    val icon = iconId(anchor.context, if (pronunciationSelected) "ic_hide_pronunciation" else "ic_pronunciation")
                    add(TabletTranslationMenu.Row(PRONUNCIATION, it, icon))
                }
            }
            if (translation) annotationLabel(anchor.context, "translation", translationSelected)?.let {
                val icon = iconId(anchor.context, if (translationSelected) "ic_hide_translation" else "ic_translation")
                add(TabletTranslationMenu.Row(TRANSLATION, it, icon))
            }
            if (showCustomEntry()) {
                val icon = endIconName.takeIf { it.isNotBlank() }?.let { iconId(anchor.context, it) } ?: 0
                add(TabletTranslationMenu.Row(LYRICS_MENU, ModuleText.LYRICS_MENU.text(), icon))
            }
        }
        val active = LyricsComponentPresentation.annotationsActive(translation, translationSelected,
            pronunciation, pronunciationSelected)
        return rows.takeIf { it.isNotEmpty() }?.let { TabletTranslationMenu(songId(), active, it) }
    }

    fun performGlassAction(
        fragment: Any, anchor: View, expectedSong: Long?, action: TabletTranslationAction,
        bindNativeRow: ((View) -> Unit)?,
    ) {
        val state = presentation ?: return
        val members = menuMembers ?: return
        val menu = glassMenu(fragment, anchor, bindNativeRow != null) ?: return
        if (menu.songId != expectedSong || !anchor.isShown) return
        val row = menu.rows.firstOrNull { it.action == action } ?: return
        when {
            action == LYRICS_MENU -> open(fragment, members, stillCurrent = { songId() == expectedSong && anchor.isShown })
            state.annotations(fragment) != null -> when (action) {
                PRONUNCIATION -> state.togglePronunciation(fragment)
                TRANSLATION -> state.toggleTranslation(fragment)
                LYRICS_MENU -> Unit
            }
            bindNativeRow != null -> clickNativeRow(fragment, anchor, members, row.label, bindNativeRow)
        }
    }

    private fun clickNativeRow(
        fragment: Any, anchor: View, members: FragmentProfileMembers, label: String, bind: (View) -> Unit,
    ) {
        val popupField = members.field("fragmentPopup")
        val previous = popupField.get(fragment)
        try {
            TranslationsPopupOffsetHook.prepareWithoutShowing(anchor, { anchor.performClick() }) { prepared ->
                val container = prepared.contentView as? LinearLayout ?: return@prepareWithoutShowing
                for (index in 0 until container.childCount) {
                    val row = container.getChildAt(index) as? TextView ?: continue
                    bind(row)
                    if (row.text.toString() == label && row.performClick()) break
                }
            }
        } finally {
            val prepared = popupField.get(fragment) as? PopupWindow
            if (prepared != null && prepared !== previous) {
                prepared.dismiss()
                if (popup === prepared) popup = null
                if (popupField.get(fragment) === prepared) popupField.set(fragment, null)
            }
        }
    }

    private fun appendRow(listener: Any, members: FragmentProfileMembers, menuReady: Runnable?) {
        val fragment = members.field("listenerFragment").get(listener) ?: return
        val nativePopup = members.field("fragmentPopup").get(fragment) as? PopupWindow ?: return
        if (menuReady != null) {
            val binding = members.field("fragmentBinding").get(fragment) ?: return
            val anchor = members.field("menuAnchor").get(binding) as? View ?: return
            if (TranslationsPopupOffsetHook.capturePreparation(anchor, nativePopup, menuReady)) return
        }
        // Native rows are complete here, before either the first show or the
        // tablet offset hook measures them. Never grow an already visible popup.
        if (nativePopup.isShowing) return
        if (nativePopup.width != ViewGroup.LayoutParams.WRAP_CONTENT ||
            nativePopup.height != ViewGroup.LayoutParams.WRAP_CONTENT
        ) return
        popup = nativePopup

        val container = nativePopup.contentView as? LinearLayout ?: return
        if (container.orientation != LinearLayout.VERTICAL) return
        if (container.findViewWithTag<View>(rowTag) != null) return

        val annotations = presentation?.annotations(fragment)
        if (presentation != null && annotations != null) {
            replaceAnnotationRows(container, nativePopup, fragment, presentation, annotations)
        }
        if (!showCustomEntry()) return

        val row = inflateRow(container.context) ?: return
        row.text = ModuleText.LYRICS_MENU.text()
        applyEndIcon(row)
        row.minimumHeight = maxOf(
            row.minimumHeight,
            (MIN_TOUCH_DP * row.resources.displayMetrics.density).roundToInt(),
        )
        row.isFocusable = true
        row.tag = rowTag
        row.setOnClickListener { open(fragment, members) {
            runCatching { nativePopup.dismiss() }.onFailure { error ->
                ModernXposedRuntime.log("Lyrics menu popup dismissal failed", error)
            }
            if (popup === nativePopup) popup = null
        } }

        // Like the native rows, take the vertical container's default MATCH_PARENT width.
        // Giving only this row a WRAP_CONTENT width makes LinearLayout size the popup to it.
        if (container.childCount > 0) applySeparator(row)
        container.addView(row)
    }

    private fun open(
        fragment: Any, members: FragmentProfileMembers, stillCurrent: () -> Boolean = { true },
        dismiss: () -> Unit = {},
    ) {
        val activity = runCatching {
            members.method("getActivity").invoke(fragment) as? Activity
        }.onFailure { ModernXposedRuntime.log("Lyrics menu activity lookup failed", it) }.getOrNull()
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        dismiss()
        activity.window.decorView.post {
            if (enabled && !activity.isFinishing && !activity.isDestroyed && stillCurrent()) {
                runCatching { onOpen(activity) }.onFailure {
                    ModernXposedRuntime.log("Lyrics menu open callback failed", it)
                }
            }
        }
    }

    private fun ensureVisible(fragment: Any, members: FragmentProfileMembers) {
        val annotations = presentation?.annotations(fragment)
        if (!showCustomEntry() && annotations?.translation != true && annotations?.pronunciation != true) return
        val binding = members.field("fragmentBinding").get(fragment) ?: return
        val anchor = members.field("menuAnchor").get(binding) as? View ?: return
        anchor.visibility = View.VISIBLE
    }

    private fun replaceAnnotationRows(
        container: LinearLayout,
        popup: PopupWindow,
        fragment: Any,
        presentation: LyricsComponentPresentation,
        annotations: LyricsComponentPresentation.Annotations,
    ) {
        // The native popup builder adds only its two SongInfoPtr-derived rows at this seam.
        val rows = ArrayList<TextView>(2)
        if (annotations.pronunciation) {
            val row = annotationRow(
                container.context,
                iconTrack = "pronunciation",
                selected = presentation.pronunciationSelected(fragment) == true,
                labelTrack = if (presentation.pronunciationAsPrimary(fragment)) "original" else "pronunciation",
            ) {
                presentation.togglePronunciation(fragment)
                popup.dismiss()
            } ?: return
            rows.add(row)
        }
        if (annotations.translation) {
            val row = annotationRow(
                container.context, "translation", presentation.translationSelected(fragment) == true,
            ) {
                presentation.toggleTranslation(fragment)
                popup.dismiss()
            } ?: return
            rows.add(row)
        }
        container.removeAllViews()
        rows.forEachIndexed { index, row ->
            if (index > 0) applySeparator(row)
            container.addView(row)
        }
    }

    private fun annotationRow(
        context: Context,
        iconTrack: String,
        selected: Boolean,
        labelTrack: String = iconTrack,
        toggle: () -> Unit,
    ): TextView? {
        val row = inflateRow(context) ?: return null
        val label = annotationLabel(context, labelTrack, selected) ?: return null
        row.setText(label)
        val iconName = if (selected) "ic_hide_" + iconTrack else "ic_" + iconTrack
        val icon = context.resources.getIdentifier(iconName, "drawable", profile.packageName)
        if (icon != 0) row.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
        row.minimumHeight = maxOf(
            row.minimumHeight,
            (MIN_TOUCH_DP * row.resources.displayMetrics.density).roundToInt(),
        )
        row.isFocusable = true
        row.setOnClickListener { toggle() }
        return row
    }

    private fun iconId(context: Context, name: String): Int =
        iconIds.getOrPut(name) { context.resources.getIdentifier(name, "drawable", profile.packageName) }

    private fun annotationLabel(context: Context, track: String, selected: Boolean): String? {
        val action = if (selected) "hide" else "show"
        val label = context.resources.getIdentifier("lyrics_" + action + "_" + track, "string", profile.packageName)
        return label.takeIf { it != 0 }?.let(context::getString)
    }

    private fun inflateRow(context: Context): TextView? {
        val layoutId = context.resources.getIdentifier(layoutName, "layout", profile.packageName)
        if (layoutId == 0) {
            ModernXposedRuntime.log("Lyrics menu row layout is missing: $layoutName")
            return null
        }
        return runCatching {
            LayoutInflater.from(context).inflate(layoutId, null, false) as? TextView
        }.onFailure { error ->
            ModernXposedRuntime.log("Lyrics menu row inflation failed", error)
        }.getOrNull()
    }

    private fun applyEndIcon(row: TextView) {
        if (endIconName.isBlank()) return
        val iconId = row.resources.getIdentifier(endIconName, "drawable", profile.packageName)
        if (iconId == 0) {
            ModernXposedRuntime.log("Lyrics menu end icon is missing: $endIconName")
            return
        }
        val icon = runCatching { row.context.getDrawable(iconId) }
            .onFailure { error -> ModernXposedRuntime.log("Lyrics menu end icon failed", error) }
            .getOrNull() ?: return
        row.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, icon, null)
    }

    private fun applySeparator(row: TextView) {
        if (separatorName.isBlank()) return
        val id = row.resources.getIdentifier(separatorName, "drawable", profile.packageName)
        if (id == 0) {
            ModernXposedRuntime.log("Lyrics menu separator is missing: $separatorName")
            return
        }
        runCatching {
            val divider = row.context.getDrawable(id) ?: return
            val layers = row.foreground?.let { arrayOf(it, divider) } ?: arrayOf(divider)
            // A plain MATCH_PARENT child takes the full AT_MOST width during
            // native popup measurement. Decoration must not be a layout child.
            row.foreground = LayerDrawable(layers).apply {
                setLayerGravity(layers.lastIndex, Gravity.TOP or Gravity.FILL_HORIZONTAL)
                setLayerHeight(layers.lastIndex, divider.intrinsicHeight.coerceAtLeast(1))
            }
        }.onFailure { error ->
            ModernXposedRuntime.log("Lyrics menu separator drawing failed", error)
        }
    }

    private companion object {
        const val MIN_TOUCH_DP = 48
    }
}
