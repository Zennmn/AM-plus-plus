package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the right-only landscape resource overlay extracted from the modified
 * Apple Music 6.5.0 APK. The device test verifies geometry; this source test
 * makes the intended mutation boundary explicit without needing target APK
 * classes on the JVM classpath.
 */
class RightLyricsPaneStructuralRegressionTest {
    private val source: String by lazy {
        sequenceOf(
            File("src/main/java/dev/amenhancer/module/hook/AppleMusicDualPaneTarget.kt"),
            File("host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicDualPaneTarget.kt"),
        File("../host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicDualPaneTarget.kt"),
        ).firstOrNull(File::isFile)?.readRefactorComponent()
            ?: error("AppleMusicDualPaneTarget.kt was not found from the unit-test working directory")
    }
    private val compactSource: String by lazy { source.replace(Regex("\\s+"), " ") }
    private val paneSource: String by lazy {
        source.substringAfter("internal object RightLyricsPaneLayout")
            .substringBefore("internal data class AlphaGradientEdgeFieldProfile")
    }

    @Test
    fun `mirrors the modified right lyrics sheet resource at its inflation boundary`() {
        assertTrue(source.contains("\"fragment_player_lyrics_sheet\""))
        assertTrue(source.contains("RightLyricsPaneLayout::apply"))
        assertTrue(source.contains("\"current_player_item\""))
        assertTrue(source.contains("\"recycler_view_gradients\""))
        assertTrue(source.contains("\"controls\""))
        assertTrue(source.contains("\"controls_tap_target\""))
        assertTrue(source.contains("rootParams.topMargin = 0"))
        assertTrue(source.contains("anchorTopToParent"))
        assertTrue(source.contains("configureVerticalGradientEdges"))
        assertTrue(source.contains("TOP_EDGE_FRACTION = 0.15f"))
        assertTrue(source.contains("TOP_CLEAR_WITHIN_FADE_FRACTION = 0.25f"))
        assertTrue(source.contains("gradients.height * TOP_EDGE_FRACTION"))
        assertTrue(source.contains("val topFadeColors = intArrayOf("))
        assertTrue(source.contains("val topFadePositions = floatArrayOf("))
        assertTrue(source.contains("BOTTOM_EDGE_FRACTION = 0.15f"))
        assertTrue(source.contains("val bottomFadeColors = intArrayOf("))
        assertTrue(source.contains("val bottomFadePositions = floatArrayOf("))
        assertTrue(source.contains("1f - TOP_CLEAR_WITHIN_FADE_FRACTION"))
        assertTrue(source.contains("dualPaneField(gradients.javaClass, \"b\")"))
        assertTrue(source.contains("dualPaneField(gradients.javaClass, \"f\")"))
        assertTrue(source.contains("bottomFadeColorsField.set(gradients, bottomFadeColors)"))
        assertTrue(source.contains("bottomFadePositionsField.set(gradients, bottomFadePositions)"))
        assertTrue(source.contains("topFadeColorsField.set(gradients, topFadeColors)"))
        assertTrue(source.contains("topFadePositionsField.set(gradients, topFadePositions)"))
        assertTrue(source.contains("setVerticalFadeSizes.invoke(gradients, topEdgeSize, bottomEdgeSize)"))
        assertTrue(source.contains("AlphaGradientEdgeFieldProfiles.resolve(gradients.javaClass)"))
        assertTrue(source.contains("setGradientEdge(gradients, fieldName, enabled = true)"))
        assertTrue(source.contains("setGradientEdge(gradients, fieldName, enabled = false)"))
        assertTrue(compactSource.contains("getDeclaredMethod( \"d\", Int::class.javaPrimitiveType"))
        assertFalse(source.contains("clearGradientEdges"))
    }

    @Test
    fun `limits the resource overlay to the official tablet landscape predicate`() {
        assertTrue(source.contains("TabletModeQualifier.isEligible(root.context)"))
        assertTrue(source.contains("right lyrics pane landscape resource installed"))
    }

    @Test
    fun `keeps vertical gradient masks through variant-aware field profiles`() {
        assertTrue(source.contains("AlphaGradientEdgeFieldProfiles.resolve(gradients.javaClass)"))
        assertTrue(source.contains("profile.vertical.forEach"))
        assertTrue(source.contains("profile.horizontal.forEach"))
        assertTrue(source.contains("field.setBoolean(gradients, enabled)"))
        assertFalse(source.contains("disableGradientEdges(gradients)"))
        assertTrue(source.contains("setVerticalFadeSizes.invoke(gradients, topEdgeSize, bottomEdgeSize)"))
    }

    @Test
    fun `keeps the tablet highlight anchor fixed at thirty percent`() {
        assertTrue(source.contains("installHighlightAnchorResizeSync(fragment)"))
        assertTrue(source.contains("container.addOnLayoutChangeListener(listener)"))
        assertTrue(source.contains("refreshHighlightAnchor(container, fragmentReference)"))
        assertTrue(compactSource.contains(
            "installHighlightAnchorResizeSync(fragment) TabletLyricTypography.attach(fragment, recyclerGetter)",
        ))
        assertTrue(source.contains("lyricsMetricsMethod = lyricsMetricsResolution.valueOrNull()"))
        assertTrue(source.contains("lyricsMetricsMethod?.invoke(currentFragment)"))
        assertTrue(source.contains("WeakReference(fragment)"))
        assertTrue(source.contains("LyricsLayoutFieldProfiles.resolve(fragment.javaClass)"))
        assertTrue(source.contains("profile.synchronizedMetrics.first()"))
        assertTrue(compactSource.contains(
            "currentOffset = highlightOffset.getInt(metrics), containerHeight = container.height",
        ))
        assertFalse(source.contains("LyricsViewModelSetCurrentHighlightedLine"))
        assertFalse(source.contains("measuredHighlightedRowCenterOffset"))
        assertFalse(source.contains("artworkCenterInContainerPx"))
        assertFalse(source.contains("container.postDelayed("))
        assertTrue(source.contains("RightLyricsPaneLayout.reapplyVerticalGradientEdges(gradients)"))
    }

    @Test
    fun `keeps controls gone through the hide helper without an invisible candidate`() {
        assertTrue(paneSource.contains("hide(root, resources, CONTROLS)"))
        assertTrue(paneSource.contains("private fun hide(root: View, resources: android.content.res.Resources, name: String)"))
        assertTrue(paneSource.contains("visibility = View.GONE"))
        assertFalse(paneSource.contains("INVISIBLE"))
        assertFalse(paneSource.contains("visibility: Int"))
    }

    @Test
    fun `offsets the translations popup through the framework showAsDropDown hook`() {
        assertTrue(paneSource.contains("TRANSLATIONS_POPUP_MENU = \"translations_popup_menu\""))
        assertTrue(source.contains("TranslationsPopupOffsetHook.install()"))
        assertTrue(paneSource.contains("PopupWindow::class.java.getDeclaredMethod("))
        assertTrue(paneSource.contains("\"showAsDropDown\""))
        assertTrue(paneSource.contains("View::class.java"))
        assertTrue(paneSource.contains("Int::class.javaPrimitiveType"))
        assertTrue(
            Regex(
                """getDeclaredMethod\(\s*"showAsDropDown",\s*View::class.java,\s*Int::class.javaPrimitiveType,\s*Int::class.javaPrimitiveType,\s*Int::class.javaPrimitiveType""",
            ).containsMatchIn(paneSource),
        )
        assertTrue(paneSource.contains("ModernXposedRuntime.hookMethod(showAsDropDown"))
        assertTrue(paneSource.contains("override fun beforeHookedMethod"))
        assertTrue(paneSource.contains("shiftTranslationsPopupOffset(param)"))
        assertTrue(paneSource.contains("contentView.id != popupMenuId"))
        assertTrue(paneSource.contains("contentView.measure("))
        assertTrue(paneSource.contains("View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)"))
        assertTrue(paneSource.contains("measureResult.isFailure"))
        assertTrue(paneSource.contains("popup.overlapAnchor"))
        assertTrue(paneSource.contains("contentView.measuredWidth"))
        assertTrue(paneSource.contains("Gravity.getAbsoluteGravity"))
        assertTrue(paneSource.contains("param.args[1] = popupXOffset"))
        assertTrue(paneSource.contains("if (overlapAnchor) 0 else anchorHeight"))
        assertTrue(paneSource.contains("param.args[2]"))
        assertFalse(paneSource.contains("PLAYER_CONTROLS_HEIGHT_PERCENT"))
        assertFalse(paneSource.contains("sheetHeight"))
        assertFalse(paneSource.contains("TypedValue"))
    }

    @Test
    fun `keeps the translation surface above the sampled player with scoped input ownership`() {
        val appHook = sequenceOf(File("src/main/java/dev/amenhancer/module/hook"),
            File("app/src/main/java/dev/amenhancer/module/hook")).first(File::isDirectory)
        val surface = File(appHook, "TabletTranslationGlassSession.kt").readText()
        assertTrue(surface.contains("player.parent as? ViewGroup"))
        assertTrue(surface.contains("parent.addView(view, parent.indexOfChild(player) + 1"))
        assertTrue(surface.contains("ViewBackdrop(player, onFailure"))
        assertTrue(surface.contains("geometry.captureBounds(parent.resources.displayMetrics.density, captureEnvelope)"))
        assertTrue(surface.contains("LiquidTranslationBounds.place(touch, viewport, density,"))
        assertTrue(surface.contains("checkNotNull(backdrop).setCaptureStrip(strip)"))
        assertTrue(surface.contains("onEnvelopeChanged = ::setEnvelopeCapture"))
        assertTrue(surface.indexOf("source.ready") < surface.indexOf("alpha?.set(0f)"))
        assertTrue(surface.contains("clickable?.set(false)"))
        assertTrue(surface.contains("alpha?.close()"))
        assertTrue(surface.contains("geometry.touch.contains(point) || (expanded && geometry.menu.contains(point))"))
        assertTrue(surface.contains("onMovingTouchChanged = { movingTouchBounds = it }"))
        assertTrue(surface.contains("movingTouchBounds?.invoke()?.contains(point) == true"))
        assertTrue(surface.contains("if (!expanded && !inside) return false"))
        assertFalse(Regex("""anchor\.visibility\s*=(?!=)""").containsMatchIn(surface))
    }

    @Test
    fun `forwards a native annotation through the suppressed popup and its bound row`() {
        val hostHook = sequenceOf(File("../host-applemusic/src/main/java/dev/amenhancer/module/hook"),
            File("host-applemusic/src/main/java/dev/amenhancer/module/hook")).first(File::isDirectory)
        val menu = File(hostHook, "AppleMusicLyricsMenuTarget.kt").readText()
        val popup = File(hostHook, "DualPaneResourceBindings.kt").readText()
        assertTrue(menu.contains("prepareWithoutShowing(anchor, { anchor.performClick() })"))
        assertTrue(menu.indexOf("bind(row)") < menu.indexOf("row.performClick()"))
        assertTrue(menu.contains("popupField.set(fragment, null)"))
        assertTrue(menu.contains("state.toggleTranslation(fragment)"))
        assertTrue(menu.contains("state.togglePronunciation(fragment)"))
        assertTrue(popup.contains("if (anchor === preparing?.anchor)"))
        assertTrue(popup.contains("param.result = null"))
        assertTrue(popup.contains("active.installDismiss?.run()"))
        assertTrue(popup.contains("active.dismiss?.onDismiss()"))
    }

    @Test
    fun `draws one translation surface and releases the expansion envelope after collapse`() {
        val fileName = "glass/src/main/kotlin/dev/amenhancer/glass/LiquidTranslationMenu.kt"
        val glass = sequenceOf(File(fileName), File("../" + fileName)).first(File::isFile).readText()
        assertTrue(Regex("""Modifier\.regularGlass\(""").findAll(glass).count() == 1)
        assertTrue(glass.contains("minLayerSize = if (useEnvelope) materialSize else IntSize.Zero"))
        assertTrue(glass.contains("lockCaptureScaleToMinLayerSize = true"))
        assertTrue(glass.contains("val materialBounds = bounds.materialBounds(useEnvelope)"))
        assertTrue(glass.contains("IntOffset(materialBounds.left, materialBounds.top)"))
        assertTrue(glass.contains("key(useEnvelope)"))
        assertTrue(glass.contains("lobeUnion = lobes"))
        assertTrue(glass.contains("GlassLobeUnion(lobe, source, frame.smoothing"))
        assertTrue(glass.contains("motion.retarget(expanded)"))
        assertTrue(glass.contains("onSampleMaterial = contrast?.sampleMaterial"))
        assertTrue(glass.contains("motion.isRunning || press.isInteracting"))
        assertTrue(glass.contains("val circleSize = with(density) { bounds.circle.width.toDp() }"))
        assertTrue(glass.contains("TabletLyricVisualPolicy.TRANSLATION_ICON_DP).dp.roundToPx()"))
        assertTrue(glass.contains("translationButtonTint(active.value, frame.contentProgress)"))
        assertTrue(glass.contains("lerp(Color(0xFF202020), foreground, motion.frame.contentProgress)"))
        assertTrue(glass.contains("alpha = frame.sourceOpacity * (1f - frame.contentProgress)"))
        assertTrue(glass.contains("renderEffect = layerBlur(frame.sourceBlur)"))
        assertTrue(glass.contains("renderEffect = layerBlur(frame.contentBlur)"))
        assertFalse(glass.contains("drawCircle("))
    }

    @Test
    fun `keeps the full lyric viewport and shares physical right clearance`() {
        val hostPath = "host-applemusic/src/main/java/dev/amenhancer/module/hook"
        val host = sequenceOf(File(hostPath), File("../" + hostPath)).first(File::isDirectory)
        val components = File(host, "tabletmedia/TabletPlayerComponents.kt").readText()
        val component = File(host, "AppleMusicLyricsComponentTarget.kt").readText()
        assertTrue(components.contains("rows.lyricViewport(gradients, 0, 0)"))
        assertTrue(components.contains("rows.lyricRightPadding(find(gradients, \"lyrics_main_content\")"))
        assertTrue(component.contains("pane.lyricRightClearance - hostContainer.paddingRight"))
        val viewportPath = "host-api/src/main/java/dev/amenhancer/module/hook/LyricViewport.kt"
        val viewport = sequenceOf(File(viewportPath), File("../" + viewportPath)).first(File::isFile).readText()
        assertTrue(component.contains("tabletTypography(metrics, resources.displayMetrics)"))
        assertTrue(viewport.contains("viewport.rightClearance / density"))
    }

    @Test
    fun `uses one analytic field for menu coverage refraction and shadow`() {
        val path = "backdrop/src/androidMain/kotlin/com/kyant/backdrop/regular"
        val regular = sequenceOf(File(path), File("../" + path)).first(File::isDirectory)
        val completion = File(regular, "NativeGlassCompletion.kt").readText()
        val sdf = File(regular, "GlassSdf.kt").readText()
        val filter = File(regular, "NavigationGlassFilter.kt").readText()
        assertTrue(completion.contains("if (lobeUnion) GlassLobeUnionShader else GlassSdfShader"))
        assertTrue(completion.contains("nativeAtlasFiltered(address, rawField)"))
        assertTrue(completion.contains("glassField(shifted, 0.0)"))
        assertTrue(sdf.contains("if (lobeBlend.x < 0.5) return a"))
        assertTrue(sdf.contains("if (abs(difference) >= lobeBlend.y) return nearest"))
        assertTrue(filter.contains("shader.configureUnion(union, samplingScale, guard)"))
        assertTrue(filter.contains("union.tint.alpha / 1.25f"))
        assertTrue(filter.contains("NavigationGlassMaterial.resolve(liveExtent, isDark, menuTint, diffusion, clear)"))
        assertTrue(completion.indexOf("coverage * nativeTint.a") in 0 until completion.indexOf("if (highlight > 0.0)"))
    }

    @Test
    fun `dispatches a glass menu selection during collapse and opens at most one lyrics window`() {
        val appSource = sequenceOf(File("src/main/java/dev/amenhancer/module"),
            File("app/src/main/java/dev/amenhancer/module")).first(File::isDirectory)
        val surface = File(appSource, "hook/TabletTranslationGlassSession.kt").readText()
        val action = surface.substringAfter("onSelect = { index ->").substringBefore("private fun routeTouch")
        assertTrue(action.contains("if (active && expanded)"))
        assertTrue(action.indexOf("collapse()") in 0 until action.indexOf("action?.invoke(state.rows[index].action)"))
        assertFalse(surface.contains("pendingMenu"))
        assertFalse(surface.contains("onCollapsed"))

        val window = File(appSource, "ui/EmbeddedLyricsMenu.kt").readText()
        assertTrue(window.contains("if (!activeLyricsMenuHosts.add(hostView)) return"))
        assertTrue(window.contains("activeLyricsMenuHosts.remove(hostView)"))
        assertTrue(window.contains("val menuVisible = mutableStateOf(true)"))
        assertTrue(window.contains("if (!presented) closeWindow()"))
        assertTrue(window.contains("onDismissFinished = { if (closing) closeWindow() }"))
        assertTrue(window.contains("initialSong = initialSong"))
        assertTrue(window.contains("latest.appleMusicId != currentAppleMusicId"))
        assertTrue(window.contains("if (active && latest != observedSong)"))
        assertFalse(window.contains("menuVisible.value = true"))
    }

    @Test
    fun `matches only a popup anchored inside the landscape lyrics sheet`() {
        assertTrue(paneSource.contains("findLyricsSheetRoot(anchor, resources)"))
        assertTrue(paneSource.contains("CONTROLS"))
        assertTrue(paneSource.contains("RECYCLER_VIEW_GRADIENTS"))
        assertTrue(paneSource.contains("candidate.findViewById<View>(controlsId) != null"))
        assertTrue(paneSource.contains("candidate.findViewById<View>(gradientsId) != null"))
        assertTrue(paneSource.contains("candidate = candidate.parent as? View"))
        assertTrue(paneSource.contains("TabletModeQualifier.isEligible(anchor.context)"))
    }

    @Test
    fun `never translates the translations button to reposition the popup`() {
        assertFalse(paneSource.contains("setOnTouchListener"))
        assertFalse(paneSource.contains("MotionEvent"))
        assertFalse(paneSource.contains("ACTION_UP"))
        assertFalse(paneSource.contains("translationY"))
        assertFalse(paneSource.contains("installTranslationsButtonOffset"))
        assertFalse(paneSource.contains("popupOffset"))
        assertFalse(source.contains("import android.view.MotionEvent"))
    }

    @Test
    fun `registers the popup hook once and never disables dual pane on failure`() {
        assertTrue(paneSource.contains("compareAndSet(false, true)"))
        assertTrue(paneSource.contains("runCatching"))
        assertTrue(paneSource.contains("translations popup offset hook registration failed"))
        assertTrue(paneSource.contains("hide(root, resources, CONTROLS)"))
    }

    @Test
    fun `fails open when the popup or anchor has no measured height`() {
        assertTrue(paneSource.contains("popupHeight <= 0"))
        assertTrue(paneSource.contains("anchor.height <= 0"))
        assertTrue(paneSource.contains("translations popup offset skipped"))
        assertFalse(paneSource.contains("0.345f"))
    }
}
