package dev.amenhancer.module.hook

import C9.F
import com.apple.android.music.model.Song as ModelSong
import dev.amenhancer.module.ModuleConstants
import org.junit.Assert.*
import org.junit.Test
import z9.C

class TitleCorrectionSymbolsTest {
    private val converterName = "C9.F"

    @Test
    fun `1614 profile resolves the pinned song converter without scanning dex`() {
        val source = TitleCorrectionFakeClassSource(
            classes = mapOf(converterName to F::class.java),
        )
        val resolver = IndexedTargetSymbolResolver(
            build = TargetBuild(ModuleConstants.TARGET_PACKAGE, "7.0.0", 1614L),
            source = source,
        )

        val resolution = resolver.resolve(AppleMusicSymbols.MediaEntityToSongConverterMethod)

        assertTrue(resolution is TargetResolution.Found)
        val found = resolution as TargetResolution.Found
        assertEquals(SymbolMatch.VERSION_PROFILE, found.match)
        assertEquals("b", found.value.name)
        assertEquals("apple-music-7.0.0-1614", found.profileId)
        assertEquals(0, source.classNameReads)
    }

    @Test
    fun `unknown build resolves the unique converter signature structurally`() {
        val source = TitleCorrectionFakeClassSource(
            names = listOf(converterName),
            classes = mapOf(converterName to F::class.java),
        )
        val resolver = IndexedTargetSymbolResolver(TargetBuild.UNKNOWN, source)

        val resolution = resolver.resolve(AppleMusicSymbols.MediaEntityToSongConverterMethod)

        assertTrue(resolution is TargetResolution.Found)
        assertEquals(SymbolMatch.STRUCTURAL_FALLBACK, (resolution as TargetResolution.Found).match)
        assertEquals("b", (resolution as TargetResolution.Found).value.name)
    }

    @Test
    fun `a stale converter pin degrades instead of scanning blindly`() {
        val resolver = IndexedTargetSymbolResolver(
            build = TargetBuild(ModuleConstants.TARGET_PACKAGE, "7.0.0", 1614L),
            source = TitleCorrectionFakeClassSource(
                names = listOf("C9.F"),
                classes = mapOf("C9.F" to ModelSong::class.java),
            ),
        )

        val resolution = resolver.resolve(AppleMusicSymbols.MediaEntityToSongConverterMethod)

        assertTrue(resolution is TargetResolution.Missing)
    }

    @Test
    fun `two same shaped converters resolve ambiguous instead of silently choosing`() {
        val second = "z9.C"
        val source = TitleCorrectionFakeClassSource(
            names = listOf(converterName, second),
            classes = mapOf(
                converterName to F::class.java,
                second to C::class.java,
            ),
        )
        val resolver = IndexedTargetSymbolResolver(TargetBuild.UNKNOWN, source)

        val resolution = resolver.resolve(AppleMusicSymbols.MediaEntityToSongConverterMethod)

        assertTrue(resolution is TargetResolution.Ambiguous)
        assertEquals(2, (resolution as TargetResolution.Ambiguous).candidates.size)
    }

    @Test fun nativeSongConverterUsesItsExactBuildDescriptorWithoutDexScan() {
        val source = TitleCorrectionFakeClassSource(classes = mapOf("C6.a" to C6.a::class.java))
        val resolver = IndexedTargetSymbolResolver(TargetBuild(ModuleConstants.TARGET_PACKAGE, "7.0.0", 1614L), source)
        val resolution = resolver.resolve(AppleMusicSymbols.NativeLibrarySongConverterMethod)
        assertTrue(resolution is TargetResolution.Found)
        val found = resolution as TargetResolution.Found
        assertEquals("n", found.value.name)
        assertEquals(SymbolMatch.VERSION_PROFILE, found.match)
        assertEquals(0, source.classNameReads)
        assertEquals(ProfilePolicy.EXACT_REQUIRED, AppleMusicSymbols.NativeLibrarySongConverterMethod.profilePolicy)
    }

    @Test fun nativeSongConverterRejectsAnUnverifiedOwnerAndStaleMethod() {
        val onlyDecoy = TitleCorrectionFakeClassSource(listOf("C6.a"), mapOf("C6.a" to ModelSong::class.java))
        val verified = IndexedTargetSymbolResolver(TargetBuild(ModuleConstants.TARGET_PACKAGE, "7.0.0", 1614L), onlyDecoy)
        assertTrue(verified.resolve(AppleMusicSymbols.NativeLibrarySongConverterMethod) is TargetResolution.Missing)
        assertEquals(0, onlyDecoy.classNameReads)
        val unsigned = TitleCorrectionFakeClassSource(listOf("C6.a"), mapOf("C6.a" to C6.a::class.java))
        val unknown = IndexedTargetSymbolResolver(TargetBuild.UNKNOWN, unsigned)
        assertTrue(unknown.resolve(AppleMusicSymbols.NativeLibrarySongConverterMethod) is TargetResolution.Missing)
        assertEquals(0, unsigned.classNameReads)
    }
}

private class TitleCorrectionFakeClassSource(
    private val names: List<String> = emptyList(),
    private val classes: Map<String, Class<*>>,
) : TargetClassSource {
    private val loaded = mutableMapOf<String, Class<*>?>()

    var classNameReads: Int = 0
        private set

    override fun classNames(): List<String> {
        classNameReads++
        return names
    }

    override fun loadClass(name: String): Class<*>? {
        if (loaded.containsKey(name)) return loaded[name]
        return classes[name].also { loaded[name] = it }
    }
}
