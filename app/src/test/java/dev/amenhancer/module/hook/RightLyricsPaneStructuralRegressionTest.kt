package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class RightLyricsPaneStructuralRegressionTest {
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
        assertTrue(glass.contains("motion.animateTo(expanded)"))
        assertTrue(glass.contains("onSampleMaterial = contrast?.sampleMaterial"))
        assertTrue(glass.contains("motion.isRunning || press.isInteracting"))
        assertTrue(glass.contains("val circleSize = with(density) { bounds.circle.width.toDp() }"))
        assertTrue(glass.contains("TabletLyricVisualPolicy.TRANSLATION_ICON_DP).dp.roundToPx()"))
        assertTrue(glass.contains("translationButtonTint(active.value, frame.contentProgress)"))
        assertTrue(glass.contains("lerp(Color(0xFF202020), foreground, motion.frame.contentProgress)"))
        assertTrue(glass.contains("alpha = frame.sourceOpacity * (1f - frame.contentProgress)"))
        assertTrue(glass.contains("renderEffect = layerBlur(frame.sourceBlur)"))
        assertTrue(glass.contains(".morphMenuContent(materialOrigin) { motion.frame }"))
        assertTrue(glass.contains("renderEffect = layerBlur(pose.contentBlur)"))
        assertFalse(glass.contains("drawCircle("))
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
    fun `opens at most one lyrics window`() {
        val appSource = sequenceOf(File("src/main/java/dev/amenhancer/module"),
            File("app/src/main/java/dev/amenhancer/module")).first(File::isDirectory)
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
}
