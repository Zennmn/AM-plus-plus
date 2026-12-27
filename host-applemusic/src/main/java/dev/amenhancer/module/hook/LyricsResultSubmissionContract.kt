package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfiles

/** Exact members used to receive the independent player's lyric results. */
internal class LyricsResultSubmissionContract private constructor(
    val vmClass: Class<*>,
    private val members: FragmentProfileMembers,
    val profileId: String,
    val loader: ClassLoader,
) {
    fun standalone(): StandaloneLyricsContract {
        val profile = AppleMusicHostProfiles.all.single { it.id == profileId && it.productionEnabled }
        return StandaloneLyricsContract(loader, vmClass, profile.document.getJSONObject("standalonePlayer").getJSONObject("lyrics"))
    }

    val lyricsResultField get() = members.field("lyricsResult")
    val setValueMethod get() = members.method("resultSet")
    val postValueMethod get() = members.method("resultPost")
    val loadLyricsMethod get() = members.method("loadLyrics")
    val pointerGetMethod get() = members.method("pointerGet")
    val pointerAdamIdMethod get() = members.method("pointerAdamId")
    /** View model teardown; a closed view model must never receive a publish. */
    val clearedMethod get() = members.method("clear")

    companion object {
        private const val SECTION = "lyricResultSubmission"
        fun create(
            symbols: TargetSymbolResolver,
            logger: (String) -> Unit,
        ): LyricsResultSubmissionContract? {
            val resolved = symbols.resolve(AppleMusicSymbols.LyricsViewModel)
            if (resolved !is TargetResolution.Found) {
                logger("lyric result submission unavailable: ${resolved.summary}")
                return null
            }
            if (resolved.match != SymbolMatch.VERSION_PROFILE) {
                logger(
                    "lyric result submission requires an exact version profile; " +
                        "${resolved.summary}",
                )
                return null
            }
            val profileId = resolved.profileId ?: return null
            val profile = AppleMusicHostProfiles.all.singleOrNull {
                it.id == profileId && it.productionEnabled
            } ?: run {
                logger("lyric result submission profile $profileId is not a production profile")
                return null
            }
            val section = profile.document.optJSONObject(SECTION) ?: return null
            if (section.optInt("contractVersion") != 1) {
                logger("$SECTION.contractVersion must be 1")
                return null
            }
            val vmClass = resolved.value
            val loader = vmClass.classLoader ?: ClassLoader.getSystemClassLoader()
            return runCatching {
                val required = FragmentMemberRequirements(
                    methods = setOf("resultSet", "resultPost", "loadLyrics", "pointerGet", "pointerAdamId", "clear"),
                    fields = setOf("lyricsResult"),
                )
                val members = FragmentProfileMembers(loader, section, SECTION, required)
                LyricsResultSubmissionContract(
                    vmClass = vmClass,
                    members = members,
                    profileId = profileId,
                    loader = loader,
                )
            }.onFailure { error ->
                logger("lyric result submission contract unavailable: ${error.message}")
            }.getOrNull()
        }
    }
}


/** Resolve the host's own Activity store, default factory and creation extras across class loaders. */
internal class StandaloneLyricsContract(loader: ClassLoader, private val vm: Class<*>, names: org.json.JSONObject) {
    private val key = names.getString("defaultKey")
    private val members = FragmentProfileMembers(loader, names, "standalonePlayer.lyrics", FragmentMemberRequirements(
        methods = setOf("activity", "store", "factory", "extras", "kClass", "model", "language", "modelLanguage",
            "setLanguage", "createLoad", "resumeLoad"), constructors = setOf("provider"),
    ))
    val createLoad = members.method("createLoad")
    val resumeLoad = members.method("resumeLoad")
    private val lookup = members.activityModel(vm)

    init {
        check(key == "androidx.lifecycle.ViewModelProvider.DefaultKey:" + vm.name)
    }

    fun activityOf(player: Any) = members.method("activity").invoke(player) as? android.app.Activity
    fun language() = members.method("language").invoke(null) as String
    fun model(activity: android.app.Activity): Any = lookup(activity)

    fun updateLanguage(instance: Any, language: String) {
        if (members.method("modelLanguage").invoke(instance) != language)
            members.method("setLanguage").invoke(instance, language)
    }
}

internal fun FragmentProfileMembers.activityModel(vm: Class<*>): (android.app.Activity) -> Any {
    val key = "androidx.lifecycle.ViewModelProvider.DefaultKey:" + vm.name
    val model = method("model")
    val kClass = method("kClass")
    check(model.parameterTypes.toSet() == setOf(String::class.java, kClass.returnType))
    val reflection = if (java.lang.reflect.Modifier.isStatic(kClass.modifiers)) null
        else field("reflectionFactory").get(null)
    val kotlinClass = kClass.invoke(reflection, vm)
    return { activity ->
        val provider = constructor("provider").newInstance(method("store").invoke(activity),
            method("factory").invoke(activity), method("extras").invoke(activity))
        val result = if (model.parameterTypes.first() == String::class.java) model.invoke(provider, key, kotlinClass)
            else model.invoke(provider, kotlinClass, key)
        checkNotNull(vm.cast(result))
    }
}
