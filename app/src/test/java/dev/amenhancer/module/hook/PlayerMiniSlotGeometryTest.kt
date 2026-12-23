package dev.amenhancer.module.hook

import androidx.compose.ui.geometry.Rect
import dev.amenhancer.glass.GlassGeometry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerMiniSlotGeometryTest {
    private fun source(relativePath: String): String = sequenceOf(
        File("src/main/java/$relativePath"),
        File("../app/src/main/java/$relativePath"),
        File("app/src/main/java/$relativePath"),
    ).firstOrNull(File::isFile)?.readText() ?: error("$relativePath was not found")

    private fun normalized(text: String): String = text.replace(Regex("\\s+"), " ")

    @Test
    fun `phone slot spans the expanded capsule above the navigation with safe area and gap`() {
        val bounds = phonePlayerMiniSlotBounds(
            rootWidth = 1080,
            rootHeight = 2400,
            density = 3f,
            bottomInset = 72,
            bottomGapDp = 12,
            geometry = GlassGeometry.Phone,
            collapse = 0f,
            dropPx = 0f,
            startMargin = 48,
            endMargin = 48,
        )
        assertNotNull(bounds)
        assertEquals(PlayerMiniSlotFrame(48, 1971, 1032, 2100), bounds)
    }

    @Test
    fun `collapsed phone slot lands on the bottom bar row without overlapping navigation`() {
        val expanded = phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 12, GlassGeometry.Phone,
            0f, 0f, 48, 48)!!
        val collapsed = phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 12, GlassGeometry.Phone,
            1f, 0f, 48, 48)!!
        val half = phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 12, GlassGeometry.Phone,
            0.5f, 0f, 48, 48)!!
        // The expanded stack is 56+43+8dp plus gap/inset; collapsed is the 43dp row plus gap/inset.
        assertEquals(2163, collapsed.top)
        assertEquals(2292, collapsed.bottom)
        assertEquals(2292, 2400 - 12 * 3 - 72)
        assertEquals(129, collapsed.bottom - collapsed.top)
        assertTrue(collapsed.top > expanded.top)
        assertTrue(half.top in expanded.top until collapsed.top)
    }

    @Test
    fun `phone slot follows inset gap and sink changes every snapshot`() {
        val base = phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 12, GlassGeometry.Phone,
            0f, 0f, 48, 48)!!
        val largerInset = phonePlayerMiniSlotBounds(1080, 2400, 3f, 96, 12, GlassGeometry.Phone,
            0f, 0f, 48, 48)!!
        val largerGap = phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 20, GlassGeometry.Phone,
            0f, 0f, 48, 48)!!
        val sunk = phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 12, GlassGeometry.Phone,
            0f, 6f, 48, 48)!!
        assertEquals(base.top - 24, largerInset.top)
        assertEquals(base.top - 24, largerGap.top)
        assertEquals(largerInset.top, largerGap.top)
        assertEquals(base.top + 6, sunk.top)
        assertEquals(base.bottom - base.top, sunk.bottom - sunk.top)
    }

    @Test
    fun `return projects the parked native Mini and its artwork into the folded phone slot`() {
        val folded = checkNotNull(phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 12, GlassGeometry.Phone,
            1f, 0f, 280, 128))
        val slot = Rect(folded.left.toFloat(), folded.top.toFloat(), folded.right.toFloat(), folded.bottom.toFloat())
        val panel = Rect(0f, 166f, 1080f, 295f)
        val content = Rect(280f, 168f, 952f, 293f)
        val artwork = Rect(289f, 177f, 396f, 284f)
        val offset = nativeMiniReturnOffset(false, 1947, 0, slot, panel)
        assertEquals(slot.deflate(2f).top, content.translate(0f, offset).top, 0f)
        assertEquals(artwork.top - panel.top, artwork.translate(0f, offset).top - slot.top, 0f)
        assertEquals(0f, nativeMiniReturnOffset(true, 1947, 1947, slot, panel), 0f)
        assertEquals(1947f, nativeMiniReturnOffset(false, 1947, 0, null, null), 0f)
    }

    @Test
    fun `phone slot rejects empty or out of bounds geometry`() {
        assertNull(phonePlayerMiniSlotBounds(0, 2400, 3f, 72, 12, GlassGeometry.Phone,
            0f, 0f, 48, 48))
        assertNull(phonePlayerMiniSlotBounds(1080, 2400, Float.NaN, 72, 12, GlassGeometry.Phone,
            0f, 0f, 48, 48))
        assertNull(phonePlayerMiniSlotBounds(1080, 100, 3f, 72, 12, GlassGeometry.Phone,
            0f, 0f, 48, 48))
        assertNull(phonePlayerMiniSlotBounds(1080, 2400, 3f, 72, 12, GlassGeometry.Phone,
            0f, 0f, 600, 500))
    }

    @Test
    fun `tablet slot uses the anchor width and the configured bottom safe area and gap`() {
        val bounds = tabletPlayerMiniSlotBounds(
            rootWidth = 1600,
            rootHeight = 2560,
            anchorLeft = 240,
            anchorWidth = 800,
            anchorHeight = 168,
            bottomInset = 48,
            bottomGapPx = 36,
        )
        assertEquals(PlayerMiniSlotFrame(240, 2308, 1040, 2476), bounds)
        val insets = tabletPlayerMiniSlotBounds(1600, 2560, 240, 800, 168, 72, 36)!!
        val gap = tabletPlayerMiniSlotBounds(1600, 2560, 240, 800, 168, 48, 60)!!
        assertEquals(checkNotNull(bounds).top - 24, insets.top)
        assertEquals(insets, gap)
    }

    @Test
    fun `tablet slot rejects empty anchors and slots outside the content root`() {
        assertNull(tabletPlayerMiniSlotBounds(1600, 2560, -1, 800, 168, 48, 36))
        assertNull(tabletPlayerMiniSlotBounds(1600, 2560, 900, 800, 168, 48, 36))
        assertNull(tabletPlayerMiniSlotBounds(1600, 2560, 240, 0, 168, 48, 36))
        assertNull(tabletPlayerMiniSlotBounds(1600, 200, 240, 800, 168, 48, 36))
    }

    @Test
    fun tabletMiniKeepsSamplingWhenTopNavigationDisappears() {
        assertTrue(tabletNeedsCapture(true, 0f, 0f, true))
        assertTrue(tabletNeedsCapture(true, 1f, 0f, false))
        assertFalse(tabletNeedsCapture(true, 0f, 0f, false))
        assertFalse(tabletNeedsCapture(false, 1f, 1f, true))
    }

    @Test
    fun tabletTopNavigationFollowsTheStandaloneFadeAndStopsRequestingHiddenCapture() {
        assertEquals(.4f, tabletNavigationFade(.4f, null), 0f)
        assertEquals(1f, tabletNavigationFade(0f, .35f), 0f)
        assertEquals(.5f, tabletNavigationFade(1f, .475f), .000001f)
        val hidden = tabletNavigationFade(1f, .6f)
        assertEquals(0f, hidden, 0f)
        assertTrue(tabletNeedsCapture(true, hidden, 0f, true))
        assertFalse(tabletNeedsCapture(true, hidden, 0f, false))
        assertTrue(tabletNeedsCapture(true, tabletNavigationFade(0f, .475f), 0f, false))
    }

    @Test
    fun phoneHandbackInvalidatesThePeekBeforeRestoringSheetAndMiniInTheSameFrame() {
        val phone = normalized(source("dev/amenhancer/module/hook/FragmentPhoneGlassSession.kt"))
        assertTrue(phone.contains("if (ownershipChanged && !owned) lastPeek = -1"))
        val prepare = phone.substringAfter("override fun prepareChrome").substringBefore("override fun prepareCapture")
        assertTrue(prepare.indexOf("updateGeometry()") in 0 until prepare.indexOf("reconcileCollapsedPlayer()"))
        assertTrue(prepare.contains("dimen(ChromeResource.SHADOW_HEIGHT) + miniDropPx()"))
        assertTrue(phone.contains("onSettled = { if (reconcilePeek) { lastPeek = -1"))
        assertTrue(phone.contains("miniRoot = root miniContent = content if (reconcilePeek) { lastPeek = -1"))
    }

    @Test
    fun standaloneChromeLeavesNativePeekToFallbackAndRoutesRenderFailures() {
        val phone = normalized(source("dev/amenhancer/module/hook/FragmentPhoneGlassSession.kt"))
        val phoneFragment = normalized(source("dev/amenhancer/module/hook/FragmentPhoneGlassSession.kt"))
        val tablet = normalized(source("dev/amenhancer/module/hook/FragmentTabletGlassSession.kt"))
        assertTrue(phone.contains("if (!standalone) { val peek = peekHeight()"))
        assertTrue(phone.contains("if (!standalone) nativePeek.latest?.let"))
        assertTrue(phoneFragment.contains("!standalone && playerBehavior?.let(hostBinding::reconcileCollapsedSheet)"))
        assertTrue(tablet.contains("!standalone && native.setMiniBottomGap"))
        assertTrue(tablet.contains("onRenderFailure = { error -> this@FragmentTabletGlassSession.fail(error) }"))
        assertTrue(phone.contains("traceName = \"AM++/nav\").also { navGlass = it it.onRenderFailure = ::scheduleFailure"))
        assertTrue(phone.contains("traceName = \"AM++/mini\").also { miniGlass = it it.onRenderFailure = ::scheduleFailure"))
    }
}
