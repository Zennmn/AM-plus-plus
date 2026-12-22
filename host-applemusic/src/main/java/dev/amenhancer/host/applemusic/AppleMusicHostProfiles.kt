package dev.amenhancer.host.applemusic

import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.ZipFile
import java.util.concurrent.ConcurrentHashMap

/** Exact build knowledge shared by bootstrap, adapters and the offline verifier. */
object AppleMusicHostProfiles {
    @Volatile private var apkPaths: List<String> = emptyList()
    fun initializeModulePaths(paths: List<String>) { apkPaths = paths.distinct() }

    private val filenames: List<String> by lazy {
        val index = read("index.json")
        check(index.getInt("schemaVersion") == 1)
        index.getJSONArray("profiles").strings().also { require(it.distinct().size == it.size) }
    }
    private val loaded = ConcurrentHashMap<String, AppleMusicHostProfile>()
    private fun load(name: String): AppleMusicHostProfile = loaded.computeIfAbsent(name) {
        AppleMusicHostProfile(read(name)).also { profile ->
            require(name == "${profile.versionName}-${profile.versionCode}.json")
        }
    }
    val all: List<AppleMusicHostProfile> by lazy {
        filenames.map(::load).also { profiles ->
            check(profiles.map { Triple(it.packageName, it.versionName, it.versionCode) }.distinct().size == profiles.size)
        }
    }

    /** Installation package names may change; descriptors follow the exact version tuple. */
    fun find(packageName: String, versionName: String, versionCode: Long): AppleMusicHostProfile? {
        if (packageName.isBlank()) return null
        val name = "$versionName-$versionCode.json"
        if (name !in filenames) return null
        return load(name)
    }

    fun isProductionBuild(packageName: String, versionName: String, versionCode: Long): Boolean =
        find(packageName, versionName, versionCode)?.productionEnabled == true

    internal fun autoMixMembers(profile: AppleMusicHostProfile): JSONObject? =
        if (profile.productionEnabled && profile.document.optInt("autoMix") == 1) {
            val contract = read("auto-mix-v1.json")
            val fetch = contract.getJSONObject("analysisFetch")
            val roles = fetch.getJSONObject(fetch.getJSONObject("builds").getString(profile.versionCode.toString()))
            for (group in listOf("methods", "fields")) {
                val destination = contract.getJSONObject(group)
                val source = roles.getJSONObject(group)
                source.keys().forEach { role -> destination.put(role, source.getJSONObject(role)) }
            }
            if (!profile.supportsPlayer) {
                val paneMethods = profile.document.getJSONObject("fragmentDualPane").getJSONObject("methods")
                val progressMethods = contract.getJSONObject("progressUi").getJSONObject("paneMethods")
                progressMethods.keys().forEach { role ->
                    contract.getJSONObject("methods").put(role, paneMethods.getJSONObject(progressMethods.getString(role)))
                }
            }
            contract
        } else null

    fun supportsGlass(versionCode: Long, versionName: String): Boolean =
        find("com.apple.android.music", versionName, versionCode)?.let { it.productionEnabled && it.capability("glass") } == true

    /** Scroll collapse needs its own verified seams; ordinary glass support does not imply it. */
    fun supportsGlassScrollCollapse(versionCode: Long, versionName: String): Boolean =
        find("com.apple.android.music", versionName, versionCode)?.let {
            it.productionEnabled && it.capability("glass") && it.capability("glassScrollCollapse")
        } == true

    fun supportsCellular(packageName: String, versionName: String, versionCode: Long): Boolean =
        find(packageName, versionName, versionCode)?.let { it.productionEnabled && it.capability("cellular") } == true

    fun catalogQueryRename(owner: String, preferredName: String): String? =
        all.firstNotNullOfOrNull { it.document.optJSONObject("catalogQueryRenames")?.optJSONObject(owner)
            ?.optString(preferredName)?.takeIf(String::isNotBlank) }

    internal fun openTabletMediaAsset(name: String): java.io.InputStream {
        val path = "tablet-media/$name"
        AppleMusicHostProfiles::class.java.classLoader?.getResourceAsStream(path)?.let { return it }
        apkPaths.forEach { apk ->
            val bytes = ZipFile(apk).use { zip -> zip.getEntry(path)?.let { entry ->
                zip.getInputStream(entry).use { it.readBytes() }
            } }
            if (bytes != null) return bytes.inputStream()
        }
        error("Packaged tablet media asset is unavailable: $name")
    }

    private fun read(name: String): JSONObject {
        require(Regex("[A-Za-z0-9._-]+\\.json").matches(name))
        val path = "host-profiles/$name"
        val resource = AppleMusicHostProfiles::class.java.classLoader?.getResourceAsStream(path)
        if (resource != null) return resource.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        apkPaths.forEach { apk ->
            val bytes = runCatching { ZipFile(apk).use { zip -> zip.getEntry(path)?.let { entry ->
                zip.getInputStream(entry).use { it.readBytes() }
            } } }.getOrNull()
            if (bytes != null) return JSONObject(bytes.toString(Charsets.UTF_8))
        }
        error("Packaged Apple Music profile is unavailable: $path")
    }
}

class AppleMusicHostProfile internal constructor(val document: JSONObject) {
    init { require(document.getInt("schemaVersion") == 1) }
    val id: String = document.getString("id")
    val packageName: String = document.getString("packageName")
    val versionName: String = document.getString("versionName")
    val versionCode: Long = document.getLong("versionCode")
    val productionEnabled: Boolean = document.getBoolean("productionEnabled")
    val family: String = document.getString("family")
    val supportsPlayer: Boolean get() = productionEnabled && versionCode >= 1614 && family == "fragment-content" &&
        capability("standalonePlayer") && document.has("standalonePlayer")
    val usesLegacyLyrics: Boolean get() = !supportsPlayer &&
        (family == "legacy-activity" || !document.has("lyricsComponent"))
    val supportsLyricsComponent: Boolean get() = productionEnabled && !supportsPlayer && !usesLegacyLyrics
    fun capability(key: String): Boolean = document.getJSONObject("capabilities").optBoolean(key, false)
}

fun JSONObject.stringMap(): Map<String, String> = keys().asSequence().associateWith(::getString)
fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
