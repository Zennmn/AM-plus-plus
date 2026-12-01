package dev.amenhancer.module.hook

/** Registers the writers-credits lyric rows on the blur feature's own resource path. */
internal object LyricCreditsRowResourceHook {
    fun install() {
        CreditsRowIdentity.layoutNames.forEach { layoutName ->
            LayoutInflationRegistry.register(layoutName) { root ->
                if (AppleMusicHostFactory.usesLegacyLyrics(root.context)) CreditsRowIdentity.mark(root)
            }
        }
        LayoutInflationRegistry.register("lyrics_line_instrumental") { root ->
            if (AppleMusicHostFactory.usesLegacyLyrics(root.context)) InstrumentalRowIdentity.mark(root)
        }
    }
}
