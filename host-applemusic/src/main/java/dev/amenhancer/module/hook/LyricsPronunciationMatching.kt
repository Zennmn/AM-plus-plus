package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfile

/** Requests all lyric scripts needed by the independent player. */
internal object LyricsPronunciationMatching {
    private var installed = false

    @Synchronized
    fun install(profile: AppleMusicHostProfile, loader: ClassLoader) {
        if (!profile.productionEnabled || installed) return
        val names = profile.document.optJSONObject("lyricPronunciation") ?: return
        val registration = HookRegistrationScope()
        runCatching {
            val members = FragmentProfileMembers(loader, names, "lyricPronunciation",
                FragmentMemberRequirements(methods = setOf("requestLyrics")))
            check(ModernXposedRuntime.hookMethod(members.method("requestLyrics"), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // The second language array feeds l[script]; the first feeds l[lyrics].
                    @Suppress("UNCHECKED_CAST")
                    val scripts = param.args.getOrNull(3) as? Array<String> ?: return
                    if (scripts.none { "en-Latn".equals(it, ignoreCase = true) }) {
                        param.args[3] = scripts + "en-Latn"
                    }
                }
            }, registration))
        }.onSuccess {
            registration.activate()
            installed = true
            ModernXposedRuntime.log("Lyric pronunciation hooks installed (${profile.id})")
        }.onFailure { error ->
            registration.close()
            ModernXposedRuntime.log("Lyric pronunciation hooks unavailable (${profile.id})", error)
        }
    }
}
