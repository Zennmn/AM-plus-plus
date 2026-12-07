package dev.amenhancer.module.hook.tabletmedia

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import dev.amenhancer.host.applemusic.AppleMusicHostProfiles
import dev.amenhancer.module.hook.LyricsComponentPresentation
import dev.amenhancer.module.hook.TranslationsPopupOffsetHook
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class TabletComponentStartupTest {
    private fun resourceIds(components: TabletPlayerComponents, names: List<String>, drawables: Map<String, Int> = emptyMap()): Map<String, Int> {
        val ids = names.associateWith { View.generateViewId() } + drawables
        @Suppress("UNCHECKED_CAST")
        (components.javaClass.getDeclaredField("ids").apply { isAccessible = true }.get(components) as MutableMap<String, Int>)
            .putAll(ids)
        return ids
    }
    private class PercentParams(width: Int, height: Int) : FrameLayout.LayoutParams(width, height) {
        @JvmField var matchConstraintPercentHeight = .345f
    }
    private class ViewportParams : FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT) {
        @JvmField var topToTop = -1
        @JvmField var topToBottom = 19
        @JvmField var bottomToTop = -1
        @JvmField var bottomToBottom = 0
    }
    private class LyricFragment(val vm: TranslationViewModel = TranslationViewModel())
    private class TranslationViewModel(
        val available: LiveFlag = LiveFlag(),
        val selected: LiveFlag = LiveFlag(),
        val pronunciationAvailable: LiveFlag = LiveFlag(),
        val pronunciationSelected: LiveFlag = LiveFlag(),
    )
    private class LiveFlag(var value: Boolean? = null)

    private fun nativeTranslationState(): (Any) -> Boolean {
        val baseline = checkNotNull(AppleMusicHostProfiles.find("com.apple.android.music", "7.0.0", 1614))
        fun method(owner: Class<*>, name: String) = JSONObject()
            .put("owner", owner.name).put("name", name).put("parameters", JSONArray())
            .put("returns", owner.getDeclaredMethod(name).returnType.name).put("static", false)
        val fields = JSONObject().put("viewModel", JSONObject().put("owner", LyricFragment::class.java.name)
            .put("name", "vm").put("type", TranslationViewModel::class.java.name))
        val methods = JSONObject()
            .put("liveValue", method(LiveFlag::class.java, "getValue"))
            .put("translationAvailable", method(TranslationViewModel::class.java, "getAvailable"))
            .put("translationPreference", method(TranslationViewModel::class.java, "getSelected"))
            .put("pronunciationAvailable", method(TranslationViewModel::class.java, "getPronunciationAvailable"))
            .put("pronunciationPreference", method(TranslationViewModel::class.java, "getPronunciationSelected"))
        val profile = AppleMusicHostProfile(JSONObject(baseline.document.toString()).put("lyricsComponentPresentation",
            JSONObject().put("fields", fields).put("methods", methods)))
        return checkNotNull(LyricsComponentPresentation.nativeTranslationState(profile, javaClass.classLoader!!))
    }

    @Test fun eitherAvailableAndSelectedAnnotationLightsTheButton() {
        val fragment = LyricFragment()
        val readNative = nativeTranslationState()
        for (hasTranslation in listOf(false, true)) {
            for (hasPronunciation in listOf(false, true)) {
                for (translation in listOf(false, true, null)) {
                    for (pronunciation in listOf(false, true, null)) {
                        val vm = fragment.vm
                        vm.available.value = hasTranslation
                        vm.selected.value = translation
                        vm.pronunciationAvailable.value = hasPronunciation
                        vm.pronunciationSelected.value = pronunciation
                        val expected = (hasTranslation && translation == true) || (hasPronunciation && pronunciation == true)
                        assertEquals(expected, readNative(fragment))
                        assertEquals(expected, LyricsComponentPresentation.annotationsActive(
                            hasTranslation, translation, hasPronunciation, pronunciation))
                    }
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun translationMenuAnchorUsesItsOwnStateAndRestoresHostGeometryAndStyle() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val song = FrameLayout(activity)
        val right = FrameLayout(activity)
        activity.setContentView(root)
        fun dp(value: Int) = (value * root.resources.displayMetrics.density).roundToInt()
        root.addView(song, FrameLayout.LayoutParams(dp(400), dp(400)))
        root.addView(right, FrameLayout.LayoutParams(dp(400), dp(400), Gravity.RIGHT))
        val fragment = LyricFragment()
        val translationState = nativeTranslationState()
        val components = TabletPlayerComponents(root, song, right, { true }, { true }, {},
            translationActive = { translationState(fragment) })
        val ids = resourceIds(components, listOf("player_controls", "play_pause", "previous_rewind", "next_fast_forward",
            "player_lyrics", "player_queue", "seek_bar_controls", "vocal_ctrl", "vocal_ctrl_drag_limits",
            "recycler_view_gradients", "lyrics_main_content", "translations_button"),
            mapOf("ic_navbar_translate_24x24" to android.R.color.black))
        val group = FrameLayout(activity).apply { id = ids.getValue("player_controls") }
        song.addView(group, FrameLayout.LayoutParams(dp(360), dp(200)))
        listOf("play_pause", "previous_rewind", "next_fast_forward", "player_lyrics", "player_queue").forEach { name ->
            group.addView(ImageView(activity).apply { id = ids.getValue(name) }, FrameLayout.LayoutParams(dp(44), dp(44)))
        }
        group.addView(View(activity).apply { id = ids.getValue("seek_bar_controls") }, FrameLayout.LayoutParams(dp(280), dp(40)))
        val viewport = ViewportParams().apply { topMargin = dp(3); bottomMargin = dp(5) }
        val lyricGestures = mutableListOf<Int>()
        val gradients = FrameLayout(activity).apply {
            id = ids.getValue("recycler_view_gradients")
        }
        val lyricList = androidx.recyclerview.widget.RecyclerView(activity).apply {
            id = ids.getValue("lyrics_main_content")
            clipToPadding = false
            setPaddingRelative(dp(4), dp(2), dp(12), dp(3))
            setOnTouchListener { _, event ->
                lyricGestures.add(event.actionMasked)
                true
            }
        }
        gradients.addView(lyricList, FrameLayout.LayoutParams(-1, -1))
        right.addView(gradients, viewport)
        val vocalBackground = ColorDrawable(Color.CYAN)
        var vocalClicks = 0
        val vocal = View(activity).apply {
            id = ids.getValue("vocal_ctrl")
            background = vocalBackground
            setPadding(dp(10), dp(10), dp(32), dp(27))
            setOnClickListener { vocalClicks++ }
        }
        val vocalParams = FrameLayout.LayoutParams(dp(78), dp(73))
        right.addView(vocal, vocalParams)
        val limits = View(activity).apply { id = ids.getValue("vocal_ctrl_drag_limits") }
        right.addView(limits, FrameLayout.LayoutParams(dp(78), dp(73)))
        val nativeImage = ColorDrawable(Color.YELLOW)
        val nativeBackground = ColorDrawable(Color.BLUE)
        val nativeTint = ColorStateList.valueOf(Color.GREEN)
        var menuClicks = 0
        val button = ImageView(activity).apply {
            id = ids.getValue("translations_button")
            background = nativeBackground
            setImageDrawable(nativeImage)
            imageTintList = nativeTint
            setPaddingRelative(dp(8), dp(10), dp(6), dp(2))
            translationX = dp(3).toFloat()
            translationY = dp(5).toFloat()
            setOnClickListener { menuClicks++ }
            visibility = View.GONE
        }
        val buttonParams = FrameLayout.LayoutParams(dp(72), dp(48))
        right.addView(button, 1, buttonParams) // As in the host, the singing control draws after this button.

        fun update(passes: Int = 2) {
            repeat(passes) {
                root.measure(View.MeasureSpec.makeMeasureSpec(dp(800), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(dp(400), View.MeasureSpec.EXACTLY))
                root.layout(0, 0, dp(800), dp(400))
                components.update(1f, false, lyricsAvailable = true)
            }
        }
        fun position(view: View) = IntArray(2).also(view::getLocationInWindow)
        fun assertPalette(circleColor: Int, iconColor: Int) {
            val style = button.background as LayerDrawable
            val bmp = Bitmap.createBitmap(dp(48), dp(48), Bitmap.Config.ARGB_8888)
            style.setBounds(0, 0, bmp.width, bmp.height)
            style.draw(Canvas(bmp))
            assertEquals(Color.TRANSPARENT, bmp.getPixel(dp(5), dp(5)))
            assertEquals(Color.TRANSPARENT, bmp.getPixel(dp(2), dp(24)))
            assertEquals(circleColor, bmp.getPixel(dp(6), dp(24)))
            assertEquals(iconColor, bmp.getPixel(dp(24), dp(24)))
            assertEquals(dp(42), style.getDrawable(0).bounds.width())
            assertEquals(dp(26), style.getDrawable(1).bounds.width())
        }
        fun assertRestored(tint: ColorStateList) {
            assertSame(buttonParams, button.layoutParams)
            assertEquals(dp(72), buttonParams.width)
            assertEquals(dp(48), buttonParams.height)
            assertEquals(dp(3).toFloat(), button.translationX, 0f)
            assertEquals(dp(5).toFloat(), button.translationY, 0f)
            assertEquals(0f, button.translationZ, 0f)
            assertSame(nativeImage, button.drawable)
            assertSame(nativeBackground, button.background)
            assertEquals(tint, button.imageTintList)
            assertTrue(button.isPaddingRelative)
            assertEquals(listOf(dp(8), dp(10), dp(6), dp(2)),
                listOf(button.paddingStart, button.paddingTop, button.paddingEnd, button.paddingBottom))
        }

        try {
            update()
            val vocalPosition = position(vocal).toList()
            val limitsPosition = position(limits).toList()
            assertEquals(0, viewport.topMargin)
            assertEquals(position(gradients)[0] + gradients.width - vocalPosition[0] + dp(8),
                components.lyricRightClearance)
            val reservedPadding = lyricList.paddingRight
            assertEquals(components.lyricRightClearance - (15.5f * root.resources.displayMetrics.density).roundToInt(),
                reservedPadding)
            assertEquals(dp(4), lyricList.paddingLeft)
            assertFalse(lyricList.clipToPadding)
            button.visibility = View.VISIBLE
            button.isSelected = true // Native selected can mean only pronunciation is active.
            fragment.vm.selected.value = true // A remembered preference doesn't imply a track is available.
            fragment.vm.available.value = false
            update(passes = 1)
            assertEquals(vocalPosition, position(vocal).toList())
            assertEquals(limitsPosition, position(limits).toList())
            assertSame(vocalBackground, vocal.background)
            assertSame(vocalParams, vocal.layoutParams)
            assertTrue(vocal.performClick()); assertEquals(1, vocalClicks)
            assertEquals(dp(48), button.width)
            assertEquals(dp(48), button.height)
            val stackedPosition = position(button)
            val circleInset = (button.height - dp(42)) / 2
            val vocalContentWidth = vocal.width - vocal.paddingLeft - vocal.paddingRight
            assertEquals(vocalPosition[0] + vocal.width - vocal.paddingRight - vocalContentWidth / 2,
                stackedPosition[0] + button.width / 2)
            val visualGap = stackedPosition[1] + circleInset - (vocalPosition[1] + vocal.height - vocal.paddingBottom)
            assertTrue("Gap between circles: $visualGap px", visualGap in dp(12)..dp(14))
            assertEquals(0, viewport.topMargin)
            assertEquals(reservedPadding, lyricList.paddingRight)
            assertPalette(0x66000000, Color.WHITE)
            val origin = position(root)
            fun gesture(x: Int, y: Int, vararg actions: Int) {
                val time = SystemClock.uptimeMillis()
                for ((index, action) in actions.withIndex()) {
                    val event = MotionEvent.obtain(time, time, action, (x - origin[0]).toFloat(),
                        (y + index * dp(2) - origin[1]).toFloat(), 0)
                    try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                shadowOf(Looper.getMainLooper()).idle()
            }
            fun tap(x: Int, y: Int) = gesture(x, y, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
            // The translated touch target wins over the singing control's transparent padding.
            tap(stackedPosition[0] + button.width / 2, stackedPosition[1] + circleInset + dp(4))
            tap(stackedPosition[0] + button.width / 2, stackedPosition[1] + button.height / 2)
            update()
            tap(stackedPosition[0] + button.width / 2, stackedPosition[1] + button.height - dp(3))
            assertEquals(3, menuClicks)
            assertTrue(lyricGestures.isEmpty())
            val scroll = intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)
            gesture(position(right)[0] + dp(80), position(right)[1] + dp(2), *scroll)
            assertEquals(scroll.toList(), lyricGestures)
            assertEquals(1, vocalClicks)
            tap(vocalPosition[0] + vocal.paddingLeft + vocalContentWidth / 2, vocalPosition[1] + vocal.paddingTop + dp(10))
            assertEquals(2, vocalClicks)
            assertEquals(3, menuClicks)

            fragment.vm.available.value = true
            button.isSelected = false
            val updatedTint = ColorStateList.valueOf(Color.MAGENTA)
            button.imageTintList = updatedTint
            update()
            assertPalette(Color.WHITE, 0xff202020.toInt())
            fragment.vm.selected.value = false
            fragment.vm.pronunciationAvailable.value = true
            fragment.vm.pronunciationSelected.value = true
            update()
            assertPalette(Color.WHITE, 0xff202020.toInt())

            vocal.visibility = View.GONE
            vocal.layout(0, 0, 0, 0) // Exercise the same empty bounds as a GONE view before its first layout.
            update()
            assertEquals(stackedPosition[0], position(button)[0])
            assertEquals(stackedPosition[1], position(button)[1])
            assertEquals(0, viewport.topMargin)
            assertEquals(reservedPadding, lyricList.paddingRight)

            vocal.visibility = View.VISIBLE
            update()
            button.visibility = View.GONE
            components.update(.5f, true, lyricsAvailable = true)
            assertEquals(0, viewport.topMargin)
            assertRestored(updatedTint)

            vocal.visibility = View.GONE
            button.visibility = View.VISIBLE
            fragment.vm.selected.value = false
            fragment.vm.pronunciationSelected.value = false
            update()
            assertEquals(stackedPosition[0], position(button)[0])
            assertEquals(stackedPosition[1], position(button)[1])
            assertEquals(0, viewport.topMargin)
            assertPalette(0x66000000, Color.WHITE)
            assertTrue(button.performClick()); assertEquals(4, menuClicks)

            // Re-opening after collapse must place the anchor before left-column fast paths return.
            components.update(0f, false, lyricsAvailable = true)
            assertRestored(updatedTint)
            components.update(.25f, false, lyricsAvailable = true)
            assertEquals(stackedPosition[0], position(button)[0])
            assertEquals(stackedPosition[1], position(button)[1])
            assertPalette(0x66000000, Color.WHITE)

            components.close()
            assertRestored(updatedTint)
            assertEquals(dp(3), viewport.topMargin)
            assertEquals(dp(5), viewport.bottomMargin)
            assertEquals(19, viewport.topToBottom)
            assertTrue(lyricList.isPaddingRelative)
            assertEquals(dp(4), lyricList.paddingStart)
            assertEquals(dp(12), lyricList.paddingEnd)
        } finally { components.close(); activity.finish() }
    }

    @Test fun nativeLyricsRightPaddingUsesThePhysicalRightInRtlAndRestoresRelativePadding() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.applicationInfo.flags = activity.applicationInfo.flags or
            android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
        val list = androidx.recyclerview.widget.RecyclerView(activity).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPaddingRelative(18, 4, 9, 6)
        }
        val rows = TabletNativeControlRows()
        try {
            rows.lyricRightPadding(list, 12)
            assertEquals(18, list.paddingRight)
            rows.lyricRightPadding(list, 52)
            assertEquals(listOf(9, 4, 52, 6), listOf(list.paddingLeft, list.paddingTop, list.paddingRight, list.paddingBottom))
            rows.lyricRightPadding(list, 40)
            assertEquals(40, list.paddingRight)
            rows.close()
            assertTrue(list.isPaddingRelative)
            assertEquals(listOf(18, 4, 9, 6), listOf(list.paddingStart, list.paddingTop, list.paddingEnd, list.paddingBottom))
        } finally { rows.close(); activity.finish() }
    }

    @Test fun translationPopupKeepsDownwardPlacementUnlessAboveOffersMoreRoom() {
        val frame = Rect(0, 32, 1000, 600)
        assertEquals(6, TranslationsPopupOffsetHook.popupYOffset(frame, 52, 48, 180, false, 6))
        assertEquals(6, TranslationsPopupOffsetHook.popupYOffset(frame, 334, 48, 212, false, 6))
        assertEquals(-222, TranslationsPopupOffsetHook.popupYOffset(frame, 522, 48, 180, false, 6))
        assertEquals(-174, TranslationsPopupOffsetHook.popupYOffset(frame, 522, 48, 180, true, 6))
        assertEquals(0, TranslationsPopupOffsetHook.popupYOffset(frame, 292, 48, 400, false, 0))
        assertEquals(-448, TranslationsPopupOffsetHook.popupYOffset(frame, 294, 48, 400, false, 0))
    }

    @Test fun translationPopupRightAlignsTheCircleInEitherGravityAndClampsToWindow() {
        val frame = Rect(20, 32, 980, 600)
        assertEquals(-155, TranslationsPopupOffsetHook.popupXOffset(frame, 800, 48, 42, 200, false))
        assertEquals(-3, TranslationsPopupOffsetHook.popupXOffset(frame, 800, 48, 42, 200, true))
        assertEquals(-50, TranslationsPopupOffsetHook.popupXOffset(frame, 70, 48, 42, 200, false))
        assertEquals(-180, TranslationsPopupOffsetHook.popupXOffset(frame, 960, 48, 42, 200, false))
        assertEquals(102, TranslationsPopupOffsetHook.popupXOffset(frame, 70, 48, 42, 200, true))
    }
    @Test fun packagedIconsInitializeAndCollapsedPlayerReleasesItsOverlay() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val song = FrameLayout(activity); val right = FrameLayout(activity)
        root.addView(song); root.addView(right)
        val components = TabletPlayerComponents(root, song, right, { true }, { true }, {})
        try {
            assertEquals(3, root.childCount)
            components.update(0f, false, lyricsAvailable = components.lyricsAvailable())
            assertEquals(android.view.View.INVISIBLE, root.getChildAt(2).visibility)
        } finally { components.close(); activity.finish() }
        assertEquals(2, root.childCount)
        assertSame(song, root.getChildAt(0)); assertSame(right, root.getChildAt(1))
    }
    @Test fun queueCrossfadeNeverRestoresTheOutgoingOrIncomingNativeFooter() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val song = FrameLayout(activity); val right = FrameLayout(activity)
        root.addView(song); root.addView(right)
        val components = TabletPlayerComponents(root, song, right, { true }, { true }, {})
        val names = listOf("player_controls", "play_pause", "player_lyrics", "player_queue", "media_route_button",
            "badge_platter", "shuffle_repeat_badge", "shareplay_badge", "router_name_textview")
        val ids = resourceIds(components, names)
        fun pane(): Pair<FrameLayout, List<View>> {
            val group = FrameLayout(activity).apply { id = ids.getValue("player_controls") }
            group.addView(View(activity).apply { id = ids.getValue("play_pause") })
            val actions = names.drop(2).map { name ->
                (if (name == "shareplay_badge") FrameLayout(activity) else View(activity)).apply {
                id = ids.getValue(name); alpha = .8f; isClickable = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                group.addView(this, FrameLayout.LayoutParams(44, 44))
            } }
            song.addView(group)
            return group to actions
        }
        try {
            val outgoing = pane()
            components.prepare(outgoing.first)
            val incoming = pane()
            // The native onViewCreated hook prepares the queue before its first draw.
            components.prepare(incoming.first)
            val actions = outgoing.second + incoming.second
            actions.forEach { assertEquals(0f, it.alpha, 0f); assertFalse(it.isClickable) }
            components.javaClass.getDeclaredField("placed").apply { isAccessible = true }.setBoolean(components, true)
            // A late native media update can write alpha again during the crossfade.
            actions.forEach { it.alpha = .8f; it.visibility = View.VISIBLE; it.isPressed = true }
            components.update(.5f, true, lyricsAvailable = components.lyricsAvailable())
            actions.forEach {
                assertEquals(0f, it.alpha, 0f); assertFalse(it.isClickable)
                assertEquals(View.INVISIBLE, it.visibility); assertFalse(it.isPressed)
                assertEquals(if (it is android.view.ViewGroup) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    else View.IMPORTANT_FOR_ACCESSIBILITY_NO, it.importantForAccessibility)
            }
            components.close()
            actions.forEach {
                assertEquals(.8f, it.alpha, 0f); assertTrue(it.isClickable)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, it.importantForAccessibility)
            }
        } finally { components.close(); activity.finish() }
    }
    @Test fun hiddenFooterStopsTouchFeedbackAndRestoresNativeVisibility() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity); val song = FrameLayout(activity); val right = FrameLayout(activity)
        activity.setContentView(root)
        root.addView(song, FrameLayout.LayoutParams(400, 400)); root.addView(right)
        val components = TabletPlayerComponents(root, song, right, { true }, { true }, {})
        val ids = resourceIds(components, listOf("player_controls", "play_pause", "player_lyrics",
            "player_queue", "media_route_button", "badge_platter"))
        val group = FrameLayout(activity).apply {
            id = ids.getValue("player_controls")
            setOnClickListener { } // Native controls consume presses in otherwise empty space.
        }
        song.addView(group, FrameLayout.LayoutParams(400, 240).apply { topMargin = 120 })
        group.addView(ImageView(activity).apply { id = ids.getValue("play_pause") }, FrameLayout.LayoutParams(44, 44))
        val nativeLyrics = ImageView(activity).apply {
            id = ids.getValue("player_lyrics"); visibility = View.INVISIBLE
        }
        val nativeQueue = ImageView(activity).apply { id = ids.getValue("player_queue") }
        val badge = View(activity).apply { id = ids.getValue("badge_platter"); visibility = View.GONE }
        listOf(nativeLyrics, nativeQueue, badge).forEach { group.addView(it, FrameLayout.LayoutParams(44, 44)) }
        var nativeTouches = 0
        var nativeClicks = 0
        val ripple = RippleDrawable(ColorStateList.valueOf(Color.WHITE), null, null)
        val output = ImageView(activity).apply {
            id = ids.getValue("media_route_button"); alpha = .8f; background = ripple
            setOnClickListener { nativeClicks++ }
            setOnTouchListener { _, _ -> nativeTouches++; false }
        }
        val outputParams = FrameLayout.LayoutParams(44, 44).apply { leftMargin = 178; topMargin = 180 }
        group.addView(output, outputParams)
        fun measure() {
            root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 400, 400)
        }
        try {
            measure()
            val originalBounds = listOf(output.left, output.top, output.right, output.bottom)
            components.prepare()
            measure()
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, downTime + 10, action,
                    (song.left + group.left + output.left + 22).toFloat(),
                    (song.top + group.top + output.top + 22).toFloat(), 0)
                try { root.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            assertEquals(0, nativeTouches); assertEquals(0, nativeClicks)
            assertSame(outputParams, output.layoutParams)
            assertEquals(originalBounds, listOf(output.left, output.top, output.right, output.bottom))
            assertEquals(View.GONE, badge.visibility)
            assertTrue(nativeLyrics.isEnabled); assertEquals(true, components.lyricsAvailable())

            group.isPressed = true // A non-clickable child also inherits its parent's press state.
            assertTrue(output.isPressed)
            components.prepare()
            assertFalse(output.isPressed)
            assertFalse(ripple.state.contains(android.R.attr.state_pressed))
            group.isPressed = false

            // A native update can re-show the route while hiding a different action.
            output.visibility = View.VISIBLE; output.alpha = .6f; output.isPressed = true
            nativeQueue.visibility = View.GONE
            components.prepare()
            assertEquals(View.INVISIBLE, output.visibility); assertFalse(output.isPressed)
            assertEquals(View.GONE, nativeQueue.visibility)
            nativeLyrics.isEnabled = false
            components.prepare()
            assertFalse(nativeLyrics.isEnabled); assertEquals(false, components.lyricsAvailable())

            components.close()
            assertEquals(View.VISIBLE, output.visibility); assertEquals(.6f, output.alpha, 0f)
            assertEquals(View.INVISIBLE, nativeLyrics.visibility)
            assertEquals(View.GONE, nativeQueue.visibility); assertEquals(View.GONE, badge.visibility)
            assertSame(ripple, output.background); assertTrue(output.isClickable)
            assertTrue(output.performClick()); assertEquals(1, nativeClicks)
        } finally { components.close(); activity.finish() }
    }
    @Test fun preparationKeepsNativeFontsAndControlDimensionsAndOnlyChangesQueuePercentage() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity); val song = FrameLayout(activity); val right = FrameLayout(activity)
        root.addView(song); root.addView(right)
        val components = TabletPlayerComponents(root, song, right, { true }, { true }, {})
        val names = listOf("controls", "player_controls", "play_pause", "previous_rewind", "next_fast_forward",
            "player_lyrics", "player_queue", "media_route_button", "current_time_progress", "total_time_progress",
            "audio_badge_text", "title", "subtitle")
        val ids = resourceIds(components, names)
        val wrapper = FrameLayout(activity).apply { id = ids.getValue("controls") }
        val percent = PercentParams(504, 0)
        song.addView(wrapper, percent)
        val group = FrameLayout(activity).apply { id = ids.getValue("player_controls") }
        wrapper.addView(group)
        val nativeImages = names.subList(2, 8).map { name -> ImageView(activity).apply {
            id = ids.getValue(name); setPadding(11, 11, 11, 11); scaleType = ImageView.ScaleType.FIT_CENTER
            group.addView(this, FrameLayout.LayoutParams(66, 66).apply { topMargin = 3; bottomMargin = 14 })
        } }
        val texts = names.drop(8).map { name -> TextView(activity).apply {
            id = ids.getValue(name); textSize = 22f; minimumHeight = 0
            group.addView(this, FrameLayout.LayoutParams(200, 66).apply { topMargin = 12; bottomMargin = 12 })
        } }
        val sizes = texts.map { it.textSize }; val params = (nativeImages + texts).map { it.layoutParams }
        try {
            assertTrue(components.prepare(wrapper))
            assertEquals(.25f, percent.matchConstraintPercentHeight, 0f)
            assertFalse(components.prepare(wrapper))
            (nativeImages + texts).forEachIndexed { i, view ->
                assertSame(params[i], view.layoutParams); assertEquals(66, view.layoutParams.height)
                val p = view.layoutParams as FrameLayout.LayoutParams
                assertEquals(if (view is TextView) 12 else 3, p.topMargin)
                assertEquals(if (view is TextView) 12 else 14, p.bottomMargin)
            }
            nativeImages.forEach {
                assertEquals(11, it.paddingTop); assertEquals(11, it.paddingBottom)
                assertEquals(ImageView.ScaleType.FIT_CENTER, it.scaleType)
            }
            texts.forEachIndexed { i, view -> assertEquals(sizes[i], view.textSize, 0f); assertEquals(0, view.minimumHeight) }
            components.close()
            assertEquals(.345f, percent.matchConstraintPercentHeight, 0f)
        } finally { components.close(); activity.finish() }
    }
    @Test fun volumeFollowsProgressBoundsWithoutOutputWhileTheRightButtonsKeepTheirPositions() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = kotlin.math.round(value * density).toInt()
        val root = FrameLayout(activity); val song = FrameLayout(activity); val right = FrameLayout(activity)
        activity.setContentView(root)
        root.addView(song, FrameLayout.LayoutParams(dp(504), dp(800)).apply { leftMargin = dp(48) })
        root.addView(right, FrameLayout.LayoutParams(dp(568), dp(800)).apply { leftMargin = dp(616) })
        var lyricClicks = 0
        var songVisible = true
        var lyricsExpanded = true
        val components = TabletPlayerComponents(root, song, right, { songVisible }, { lyricsExpanded }, { lyricClicks++ })
        val names = listOf("player_controls", "play_pause", "previous_rewind", "next_fast_forward",
            "player_lyrics", "player_queue", "media_route_button", "seek_bar_controls", "progress")
        val ids = resourceIds(components, names)
        val group = FrameLayout(activity).apply { id = ids.getValue("player_controls") }
        song.addView(group, FrameLayout.LayoutParams(dp(504), dp(220), Gravity.BOTTOM))
        names.subList(1, 4).forEach { name -> group.addView(ImageView(activity).apply { id = ids.getValue(name) },
            FrameLayout.LayoutParams(dp(66), dp(66)).apply { topMargin = dp(50) }) }
        val nativeFooter = ImageView(activity).apply { id = ids.getValue("player_lyrics") }
        listOf(nativeFooter, ImageView(activity).apply { id = ids.getValue("player_queue") },
            ImageView(activity).apply { id = ids.getValue("media_route_button") }).forEach { view ->
            group.addView(view, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.BOTTOM).apply { bottomMargin = dp(14) })
        }
        val progress = FrameLayout(activity).apply { id = ids.getValue("seek_bar_controls") }
        group.addView(progress, FrameLayout.LayoutParams(dp(504), dp(41)))
        val track = View(activity).apply { id = ids.getValue("progress"); setPadding(dp(8), 0, dp(10), 0) }
        progress.addView(track, FrameLayout.LayoutParams(dp(472), dp(12)).apply { leftMargin = dp(16) })
        try {
            root.measure(View.MeasureSpec.makeMeasureSpec(dp(1200), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dp(800), View.MeasureSpec.EXACTLY))
            root.layout(0, 0, dp(1200), dp(800))
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            val overlay = root.getChildAt(2) as FrameLayout
            assertEquals(3, overlay.childCount)
            val lyrics = overlay.getChildAt(0); val queue = overlay.getChildAt(1)
            val volume = overlay.getChildAt(2)
            val nativeOutput = group.findViewById<View>(ids.getValue("media_route_button"))
            assertEquals(0f, nativeOutput.alpha, 0f); assertFalse(nativeOutput.isClickable)
            assertEquals(View.VISIBLE, volume.visibility)
            assertEquals(group.top + nativeFooter.top + nativeFooter.height / 2 - dp(4) - dp(2), volume.top + volume.height / 2)
            assertEquals(song.left + track.left + track.paddingLeft, volume.left)
            assertEquals(song.left + track.right - track.paddingRight, volume.right)
            assertEquals(dp(28), root.height - volume.bottom)
            assertEquals(true, components.lyricsAvailable())
            lyrics.performClick(); assertEquals(1, lyricClicks)
            nativeFooter.isEnabled = false
            // Reject a late native disable even before the next frame updates the proxy.
            lyrics.performClick(); assertEquals(1, lyricClicks)
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            assertEquals(false, components.lyricsAvailable()); assertFalse(lyrics.isEnabled)
            assertTrue(queue.isEnabled); assertFalse(nativeFooter.isEnabled)
            // Collapsing the right pane must not prevent detection of the next native enable.
            right.visibility = View.INVISIBLE
            nativeFooter.isEnabled = true
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            assertEquals(true, components.lyricsAvailable()); assertTrue(lyrics.isEnabled)
            lyrics.performClick(); assertEquals(2, lyricClicks)
            right.visibility = View.VISIBLE
            song.translationX = 0f
            listOf(180, 160, 220).forEach { height ->
                group.layoutParams = (group.layoutParams as FrameLayout.LayoutParams).apply { this.height = dp(height) }
                root.measure(View.MeasureSpec.makeMeasureSpec(dp(1200), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(dp(800), View.MeasureSpec.EXACTLY))
                root.layout(0, 0, dp(1200), dp(800))
                components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
                assertEquals(View.VISIBLE, volume.visibility)
                assertEquals(song.left + track.left + track.paddingLeft, volume.left)
                assertEquals(song.left + track.right - track.paddingRight, volume.right)
                assertTrue(volume.top >= group.top + dp(50) + dp(66) + dp(4))
                assertTrue(volume.bottom <= root.height)
                assertTrue(volume.height >= dp(24))
                assertEquals(dp(if (height == 160) 40 else 44), volume.height)
                val shortRightTop = group.top + group.height - dp(12) - dp(44)
                assertEquals(shortRightTop, lyrics.top); assertEquals(shortRightTop, queue.top)
                names.subList(1, 4).forEach { name -> assertEquals(dp(66), group.findViewById<View>(ids.getValue(name)).height) }
            }
            val rightTop = group.top + group.height - dp(12) - dp(44)
            assertEquals(rightTop, lyrics.top); assertEquals(rightTop, queue.top)
            assertEquals(dp(44), lyrics.height); assertEquals(dp(44), queue.height)
            assertEquals(root.width - dp(44) - dp(44), queue.left)
            assertEquals(queue.left - dp(8) - dp(44), lyrics.left)
            assertEquals(dp(60), nativeFooter.height)
            song.translationX = dp(300).toFloat()
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            assertEquals(song.left + dp(300) + track.left + track.paddingLeft, volume.left)
            assertEquals(song.left + dp(300) + track.right - track.paddingRight, volume.right)
            assertEquals(rightTop, lyrics.top); assertEquals(rightTop, queue.top)
            assertEquals(dp(28), root.height - volume.bottom)
            songVisible = false; lyricsExpanded = false; right.visibility = View.INVISIBLE
            // Native queue crossfade keeps the centered host and its already placed footer.
            components.update(1f, true, lyricsAvailable = components.lyricsAvailable())
            assertEquals(0f, nativeOutput.alpha, 0f); assertFalse(nativeOutput.isClickable)
            assertEquals(song.left + dp(300) + track.left + track.paddingLeft, volume.left)
            assertEquals(View.INVISIBLE, right.visibility)
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            assertTrue(queue.isSelected); assertFalse(lyrics.isSelected)
            assertTrue(queue.isEnabled); assertTrue(lyrics.isEnabled)
            assertEquals(song.left + dp(300) + track.right - track.paddingRight, volume.right)
            assertEquals(rightTop, lyrics.top); assertEquals(rightTop, queue.top)
            assertEquals(View.INVISIBLE, right.visibility)
            song.translationX = 0f
            val motion = TabletLyricsPaneMotion(root, song, right, {})
            try {
                for (slide in listOf(.25f, .5f, .94f, .95f, 1f, .95f, .5f, .25f)) {
                    motion.apply(true, "QUEUE", slide, slide)
                    components.update(slide, false, lyricsAvailable = components.lyricsAvailable())
                    assertEquals(song.left + dp(300) + track.left + track.paddingLeft, volume.left)
                    assertEquals(song.left + dp(300) + track.right - track.paddingRight, volume.right)
                    assertEquals(rightTop, lyrics.top); assertEquals(rightTop, queue.top)
                    assertEquals(View.INVISIBLE, right.visibility)
                }
            } finally { motion.close() }
        } finally { components.close(); activity.finish() }
    }
    @Test fun lyricsAvailabilityFollowsTheVisibleRetainedNativeControlGroup() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity); val song = FrameLayout(activity); val right = FrameLayout(activity)
        activity.setContentView(root)
        root.addView(song); root.addView(right)
        val components = TabletPlayerComponents(root, song, right, { true }, { true }, {})
        val ids = resourceIds(components, listOf("player_controls", "play_pause", "player_lyrics"))
        fun pane(enabled: Boolean, alpha: Float): Pair<FrameLayout, ImageView> {
            val group = FrameLayout(activity).apply { id = ids.getValue("player_controls"); this.alpha = alpha }
            val lyrics = ImageView(activity).apply { id = ids.getValue("player_lyrics"); isEnabled = enabled }
            group.addView(ImageView(activity).apply { id = ids.getValue("play_pause") })
            group.addView(lyrics); song.addView(group, FrameLayout.LayoutParams(500, 220))
            return group to lyrics
        }
        try {
            assertNull(components.lyricsAvailable())
            val outgoing = pane(true, .8f); val incoming = pane(false, .2f)
            root.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 1200, 800)
            components.prepare()
            assertEquals(0f, outgoing.second.alpha, 0f); assertFalse(outgoing.second.isClickable)
            assertTrue(outgoing.second.isEnabled); assertFalse(incoming.second.isEnabled)
            assertEquals(true, components.lyricsAvailable())
            outgoing.first.alpha = .2f; incoming.first.alpha = .8f
            assertEquals(false, components.lyricsAvailable())
            incoming.second.isEnabled = true
            assertEquals(true, components.lyricsAvailable())
        } finally { components.close(); activity.finish() }
    }
    @Test fun currentItemAvailabilityOverridesOldLyricsAndAnEnabledRetainedButton() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity); val song = FrameLayout(activity); val right = FrameLayout(activity)
        activity.setContentView(root)
        root.addView(song, FrameLayout.LayoutParams(504, 800).apply { leftMargin = 48 })
        root.addView(right, FrameLayout.LayoutParams(568, 800).apply { leftMargin = 616 })
        val oldLyrics = TextView(activity).apply { text = "Lyrics from the previous song" }
        right.addView(oldLyrics)
        var currentAvailable: Boolean? = true
        var clicks = 0
        val components = TabletPlayerComponents(root, song, right, { true }, { currentAvailable == true },
            { clicks++ }, currentLyricsAvailability = { currentAvailable })
        val names = listOf("player_controls", "play_pause", "previous_rewind", "next_fast_forward",
            "player_lyrics", "player_queue", "media_route_button", "seek_bar_controls")
        val ids = resourceIds(components, names)
        val group = FrameLayout(activity).apply { id = ids.getValue("player_controls") }
        song.addView(group, FrameLayout.LayoutParams(504, 220, Gravity.BOTTOM))
        names.subList(1, 4).forEach { name -> group.addView(ImageView(activity).apply { id = ids.getValue(name) },
            FrameLayout.LayoutParams(66, 66).apply { topMargin = 50 }) }
        names.subList(4, 7).forEach { name -> group.addView(ImageView(activity).apply { id = ids.getValue(name) },
            FrameLayout.LayoutParams(60, 60, Gravity.BOTTOM).apply { bottomMargin = 14 }) }
        group.addView(FrameLayout(activity).apply { id = ids.getValue("seek_bar_controls") },
            FrameLayout.LayoutParams(504, 41))
        try {
            root.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 1200, 800)
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            val proxy = (root.getChildAt(2) as FrameLayout).getChildAt(0)
            val native = group.findViewById<View>(ids.getValue("player_lyrics"))
            assertTrue(proxy.isEnabled)
            proxy.performClick(); assertEquals(1, clicks)
            currentAvailable = false
            assertTrue(native.isEnabled)
            assertEquals("Lyrics from the previous song", oldLyrics.text.toString())
            assertEquals(false, components.lyricsAvailable())
            proxy.performClick(); assertEquals(1, clicks)
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            assertFalse(proxy.isEnabled); assertFalse(proxy.isSelected)
            right.visibility = View.INVISIBLE
            currentAvailable = true
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            assertTrue(proxy.isEnabled); assertTrue(proxy.isSelected)
            proxy.performClick(); assertEquals(2, clicks)
            currentAvailable = null
            components.update(1f, false, lyricsAvailable = components.lyricsAvailable())
            assertEquals(false, components.lyricsAvailable()); assertFalse(proxy.isEnabled)
            proxy.performClick(); assertEquals(2, clicks)
        } finally { components.close(); activity.finish() }
    }
}
