package dev.amenhancer.module.ui

import dev.amenhancer.module.model.ModuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedSafResultRouterTest {
    @Test
    fun `plugin import routes only its result and cancel clears pending`() {
        val router = EmbeddedSafResultRouter()
        val request = router.begin(EmbeddedSafOperation.PluginZip)
        assertEquals(EmbeddedSafRoute.Ignored, router.route(4401, EmbeddedSafResult.RESULT_OK, "content://host/file"))
        assertEquals(request, router.pending()?.requestCode)
        assertEquals(EmbeddedSafRoute.Selected(EmbeddedSafOperation.PluginZip, "content://plugin/zip"),
            router.route(request, EmbeddedSafResult.RESULT_OK, "content://plugin/zip"))
        assertNull(router.pending())
        val canceled = router.begin(EmbeddedSafOperation.PluginZip)
        assertEquals(EmbeddedSafRoute.Canceled(EmbeddedSafOperation.PluginZip), router.route(canceled, 0, null))
        assertNull(router.pending())
    }
    @Test
    fun `successful result is routed to the matching pending operation`() {
        val router = EmbeddedSafResultRouter()
        val requestCode = router.begin(EmbeddedSafOperation.Font)

        assertEquals(
            EmbeddedSafRoute.Selected(
                operation = EmbeddedSafOperation.Font,
                uri = "content://fonts/am.ttf",
            ),
            router.route(requestCode, EmbeddedSafResult.RESULT_OK, "content://fonts/am.ttf"),
        )
        assertNull(router.pending())
    }

    @Test
    fun `foreign request code is ignored without consuming the pending operation`() {
        val router = EmbeddedSafResultRouter()
        val ownRequestCode = router.begin(EmbeddedSafOperation.Font)

        assertEquals(
            EmbeddedSafRoute.Ignored,
            router.route(4401, EmbeddedSafResult.RESULT_OK, "content://host/result"),
        )
        assertEquals(ownRequestCode, router.pending()?.requestCode)
    }

    @Test
    fun `canceled own result is observed and clears the pending operation`() {
        val router = EmbeddedSafResultRouter()
        val requestCode = router.begin(EmbeddedSafOperation.Ttml)

        assertEquals(
            EmbeddedSafRoute.Canceled(EmbeddedSafOperation.Ttml),
            router.route(requestCode, EmbeddedSafResult.RESULT_CANCELED, null),
        )
        assertNull(router.pending())
    }

    @Test
    fun `embedded request codes do not overlap host legacy request codes`() {
        val hostCodes = setOf(4401, 4402, 4403, 4404)

        assertTrue(EmbeddedSafResultRouter.OWN_REQUEST_CODES.none(hostCodes::contains))
    }
}

class EmbeddedSettingsControllerContractTest {
    @Test
    fun `controller facade exposes and saves ordinary module settings`() {
        var stored = ModuleSettings()
        val controller = object : EmbeddedSettingsController {
            override fun currentSettings(): ModuleSettings = stored

            override fun saveOrdinarySettings(settings: ModuleSettings): Boolean {
                stored = settings
                return true
            }
        }
        val updated = stored.copy(
            dualPaneHideStatusBarEnabled = true,
            lyricBlurRadiusOffsetPx = 4,
            customLyricsEnabled = true,
        )

        assertEquals(ModuleSettings(), controller.currentSettings())
        assertTrue(controller.saveOrdinarySettings(updated))
        assertEquals(updated, controller.currentSettings())
    }

}
