package dev.amenhancer.module.hook

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mid-playback lyric delivery contract. The target no longer re-enters the
 * Fragment install path through an o2 item-update coordinator or a ready-late
 * ledger: every source (configured mappings, automatic fallback, cache
 * refresh and LLM translation) submits its replacement through the exact-profile
 * LyricsResultSubmissionBridge, which owns the host result/index contract.
 * The bridge selects the document before direct delivery or native submission.
 * The Fragment install hook observes the owner, guards deferred or empty
 * native loads and acknowledges installation.
 * Installer hooks do not write arguments. The shared parser hook may repair
 * input TTML; hooks and their parser observer perform no IO or native parsing.
 */
class CustomLyricsItemUpdateStructuralRegressionTest {
    private fun projectFile(relativePath: String): String = sequenceOf(
        File(relativePath),
        File("../$relativePath"),
    ).firstOrNull(File::isFile)?.readRefactorComponent()
        ?: error("$relativePath was not found from the unit-test working directory")

    @Test
    fun `target submits replacements through the result bridge and drops the o2 coordinator path`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )

        assertTrue(target.contains("AppleMusicSymbols.LyricsInstallMethod"))
        assertTrue(target.contains("LyricsResultSubmissionBridge.create("))
        assertTrue(
            target.indexOf("AppleMusicSymbols.LyricsInstallMethod") <
                target.indexOf("LyricsResultSubmissionBridge.create("),
        )
        val bridge = projectFile("host-applemusic/src/main/java/dev/amenhancer/module/hook/LyricsResultSubmissionBridge.kt")
        assertTrue(bridge.contains("registration.onClose(bridge::close)"))
        assertTrue(bridge.contains("registration.onClose { close() }"))
        assertTrue(target.contains("installMethodResolution = if (standalone) null"))
        assertTrue(target.contains("availabilityResolution = if (standalone) null"))
        assertFalse(target.contains("AppleMusicSymbols.LyricsItemUpdateMethod"))
        assertFalse(target.contains("LyricsItemUpdateCoordinator("))
        assertFalse(target.contains("CustomLyricsReadyReapply("))
        assertFalse(target.contains("itemUpdateContext"))
        assertFalse(target.contains("readyReapply"))
    }

    @Test
    fun `install hook observes the owner and completed delivery without mutating installer arguments`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )
        val installHook = target.substringAfter("val hooked = hook(installMethod")
            .substringBefore("val availabilityResolution")

        assertTrue(installHook.contains("resultBridge.attach("))
        assertTrue(installHook.contains("param.thisObject"))
        assertTrue(installHook.contains("val pointer = param.args.getOrNull(0)"))
        assertTrue(installHook.contains("resultBridge.deferNativeInstall(fragment, pointer)"))
        assertTrue(installHook.contains("resultBridge.suppressEmptyInstall(fragment)"))
        assertTrue(installHook.contains("param.throwable != null || param.extras[SUPPRESSED_EMPTY_INSTALL] == true"))
        assertTrue(installHook.contains("resultBridge.onInstalled(fragment, pointer)"))
        assertFalse(Regex("""param\.args\[0\]\s*=(?!=)""").containsMatchIn(installHook))
        assertTrue(installHook.contains("param.extras[SUPPRESSED_EMPTY_INSTALL] = true"))
        assertFalse(installHook.contains("mLyricsResult"))
        assertFalse(installHook.contains("loadLyrics"))
        assertFalse(installHook.contains("onResume"))
        assertFalse(installHook.contains("openRemoteFile"))
        assertFalse(installHook.contains("readTtml"))
        assertFalse(installHook.contains("parseTtml"))
        assertFalse(installHook.contains("HttpLyricTransport"))
        assertFalse(target.contains("installMethod.invoke"))
        val installPath = target.substringAfter("private fun installOnce(")
        assertFalse(Regex("""param\.args\[0\]\s*=(?!=)""").containsMatchIn(installPath))
        assertFalse(target.contains("ampp-installed-lyrics"))
    }

    @Test
    fun `every replacement source publishes through the bridge on the main thread`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )

        assertTrue(target.contains("CustomLyricsReplacementSession("))
        assertTrue(target.contains("AutoLyricsReplacementSession("))
        assertTrue(target.contains("LlmLyricsReplacementSession("))
        assertTrue(target.contains("Handler(Looper.getMainLooper())"))
        assertTrue(target.contains("mainHandler.post {"))
        assertTrue(target.contains("resultBridge.onReplacementPublished(appleMusicId)"))
        assertTrue(
            target.indexOf("CustomLyricsReplacementSession(") <
                target.indexOf("LyricsResultSubmissionBridge.create("),
        )
    }

    @Test
    fun `selection resolves the current document before direct delivery or native submission`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )
        val bridge = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/LyricsResultSubmissionBridge.kt",
        )

        assertTrue(target.contains("val selectDocument: (Long, Any?) -> LyricsDocumentSelection"))
        assertTrue(target.contains("selectDocument = selectDocument,"))
        assertTrue(target.contains("forNativeSubmission = parser::forSubmission,"))
        assertTrue(target.contains("session.replacementFor(id)"))
        assertTrue(target.contains("automaticLyricsLookupSources(settings, native != null, metadata)"))
        assertTrue(target.contains("activeAutoSession.configureSources(id, sources)"))
        assertTrue(target.contains("automatic = activeAutoSession.replacementFor(id)"))
        assertTrue(target.contains("playback?.select(id, native, nativeRaw, manual, manualRaw)"))
        assertTrue(target.contains("val base = explicit?.payload ?: manual ?: automatic ?: native.takeUnless { waitingForSource }"))
        assertTrue(target.contains("LyricsDocumentSelection(enhanced ?: base, waitingForSource, source)"))
        assertTrue(
            target.indexOf("val selectDocument:") <
                target.indexOf("LyricsResultSubmissionBridge.create("),
        )
        val publication = bridge.substringAfter("private fun selectAndPublish(")
        val selection = publication.indexOf("selectDocument(appleMusicId, original)")
        val requestGuard = publication.indexOf("if (!currentRequest() || instance !== vmSnapshot() || synchronized(lock) { generation != stamp }) return")
        val sourceGuard = publication.indexOf("if (selection.waitingForSource) return")
        val direct = publication.indexOf("deliverDirect(fragment, appleMusicId, selection.source, document?.let(directDocumentOf))")
        val native = publication.indexOf("forNativeSubmission(document, appleMusicId, nativeId)")
        assertTrue(selection >= 0 && selection < requestGuard && requestGuard < sourceGuard)
        assertTrue(sourceGuard < direct && direct < native)
    }

    @Test
    fun `native display uses the automatic wait budget while LLM waits for source selection`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )
        val selector = target.substringAfter("val selectDocument:").substringBefore("resultBridge =")
            .replace(Regex("\\s+"), " ")
        assertTrue(selector.contains(
            "waitingForAutomatic = automaticPending && (native == null || " +
                "activeAutoSession.shouldHoldNative(id) { delayMs, isCurrent -> " +
                "resultBridge.onReplacementPublished(id, delayMs, isCurrent) })",
        ))
        val waiting = selector.substringAfter("val waitingForSource =").substringBefore("val nativeSelected").trim()
        assertEquals(
            "explicit == null && manual == null && automatic == null && " +
                "(waitingForAutomatic || selectionPending && preferred != CustomLyricsSources.AM_NATIVE)",
            waiting,
        )
        assertTrue(
            selector.contains(
                "val enhanced = if (selectionPending || (automaticPending && nativeSelected)) { " +
                    "llmSession?.pauseForSourceChange(id, raw) } else if (sourceSelected && base != null) {",
            ),
        )
        assertTrue(selector.substringAfter("} else if (sourceSelected && base != null) {")
            .contains("llmSession?.replacementFor(id, raw"))
    }

    @Test
    fun `identity changes and lifecycle close flow through the bridge`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )

        assertTrue(target.contains("resultBridge.onSongChanged(appleMusicId)"))
        assertTrue(target.contains("currentSong.addListener"))
        assertTrue(target.contains("current?.details?.appleMusicId"))
        assertTrue(target.contains("registration.onClose(identitySubscription::close)"))
    }

    @Test
    fun `host hooks perform no io native parse or direct result writes`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )
        val parseHookStart = "check(ModernXposedRuntime.hookMethod(method, object : ModernMethodHook()"
        val parseHookEnd = "}, parserRegistration))"
        assertTrue(target.contains(parseHookStart))
        assertTrue(target.contains(parseHookEnd))
        val parseHook = target.substringAfter(parseHookStart).substringBefore(parseHookEnd)
        val observerStart = "parserObserver = { ttml, pointer ->"
        val nativeObserver = target.substringAfter("fun installLyricsData()")
            .substringAfter(observerStart).substringBefore("val parserResult = installParserRepair()")
        val customInstaller = target.substringAfter("private fun installOnce(")
        val observerEnd = "registration.onClose { parserObserver = previousObserver }"
        assertTrue(nativeObserver.contains("timingObservations.record("))
        assertTrue(customInstaller.contains(observerStart))
        assertTrue(customInstaller.contains(observerEnd))
        val customObserver = customInstaller.substringAfter(observerStart).substringBefore(observerEnd)
        val availabilityHookStart = "hook(availabilityMethod, object : ModernMethodHook()"
        val availabilityHookEnd = "session.start()"
        val availabilityHook = target.substringAfter(availabilityHookStart).substringBefore(availabilityHookEnd)

        for (hookPath in listOf(parseHook, nativeObserver, customObserver, availabilityHook)) {
            assertFalse(hookPath.contains("openRemoteFile"))
            assertFalse(hookPath.contains("readTtml"))
            assertFalse(hookPath.contains("parseTtml"))
            assertFalse(hookPath.contains("HttpLyricTransport"))
            assertFalse(hookPath.contains("mLyricsResult"))
            assertFalse(hookPath.contains("loadLyrics"))
            assertFalse(hookPath.contains("onResume"))
        }
        assertTrue(availabilityHook.contains("shouldExposeCustomLyrics("))
    }

    @Test
    fun `automatic fallback is prewarmed from observed native metadata and manual ready wins`() {
        val target = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/AppleMusicCustomLyricsTarget.kt",
        )

        assertTrue(target.contains("metadataOfAppleMusicId(id)"))
        assertTrue(target.contains("automaticLyricsLookupSources(config.settings(), true, metadata)"))
        assertTrue(
            target.contains(
                "!session.isMapped(appleMusicId) && playback?.preferredSource(appleMusicId) == null",
            ),
        )
        val selector = target.substringAfter("val selectDocument:").substringBefore("resultBridge =")
        assertTrue(selector.contains("val preferred = playback?.preferredSource(id)"))
        assertTrue(selector.contains("if (explicit == null && manual == null && automaticEnabled && preferred == null"))
    }

    @Test
    fun `o2 symbol stays profiled for the standalone coordinator contract`() {
        val symbols = projectFile(
            "host-applemusic/src/main/java/dev/amenhancer/module/hook/TargetSymbols.kt",
        )

        assertTrue(symbols.contains("LyricsItemUpdateMethod"))
        assertTrue(symbols.contains("TargetSymbolId.LYRICS_ITEM_UPDATE_METHOD"))
        assertEquals(
            // One pin per host profile that still routes o2: 6.5.0-1580,
            // 6.5.1-1583, 6.5.2-1586 and 6.5.3-1599. The 7.0.0-beta profiles
            // route b2 instead.
            4,
            dev.amenhancer.host.applemusic.AppleMusicHostProfiles.all.count {
                it.document.getJSONObject("indexed").getJSONObject("methods")
                    .optString("LYRICS_ITEM_UPDATE_METHOD") == "o2"
            },
        )
    }
}
