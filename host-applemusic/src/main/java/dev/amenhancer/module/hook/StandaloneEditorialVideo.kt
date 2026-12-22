package dev.amenhancer.module.hook

import android.content.Context
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import org.json.JSONObject
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Field
import java.net.URI
import java.util.WeakHashMap

/** Editorial Video is optional for standalone playback and uses the host's own catalog data. */
internal class StandaloneEditorialVideo(loader: ClassLoader, profile: JSONObject) {
    private val members = FragmentProfileMembers(loader, profile, "standalonePlayer.editorialVideo", inventory)
    private val network by lazy { members.constructor("network").newInstance() }
    private val attach = members.method("attach")
    private val detach = members.method("detach")
    private val selectUrl = members.method("selectUrl")
    private val songVideos = members.method("songVideos")
    private val mediaVideos = members.method("mediaVideos")
    private val videoUrl = members.method("videoUrl")
    private val previewColor = members.method("previewColor")
    private val previewImage = members.method("previewImage")
    private val registry = members.method("registry")
    private val listenerRegistry = members.field("listenerRegistry")
    private val nativeAttachments = WeakHashMap<TextureView, Array<Any?>>()
    private var detaching: TextureView? = null

    private class Flavor(val key: String, val ratio: Float, val argument: Any)

    private fun flavor(name: String, ratio: Float): Flavor {
        val type = checkNotNull(selectUrl.parameterTypes.last().componentType)
        val value = checkNotNull(type.enumConstants).single { (it as Enum<*>).name == name }
        val argument = ReflectArray.newInstance(type, 1).also { ReflectArray.set(it, 0, value) }
        return Flavor(members.method("flavorTitle").invoke(value) as String, ratio, argument)
    }

    private val tall = flavor("DETAIL_TALL", .75f)
    private val square = flavor("DETAIL_SQUARE", 1f)

    fun install(scope: HookRegistrationScope, ownsRegistry: (Any) -> Boolean): Boolean {
        if (!ModernXposedRuntime.hookMethod(detach, object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val view = param.args[0] as? TextureView ?: return
                if (view !== detaching && param.throwable == null) nativeAttachments.remove(view)
            }
        }, scope)) return false
        return ModernXposedRuntime.hookMethod(attach, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val view = param.args[1] as? TextureView ?: return
                val candidate = param.args[2] ?: return
                runCatching {
                    nativeAttachments[view] = param.args.copyOf().also { it[1] = null }
                    if (ownsRegistry(candidate)) param.result = null
                }.onFailure { ModernXposedRuntime.log("Standalone Editorial Video ownership lookup failed", it) }
            }
        }, scope)
    }

    fun allowed(context: Context): Boolean = runCatching {
        editorialVideoAllowed(
            members.method("motionEnabled").invoke(null) == true,
            members.method("reduceMotion").invoke(null) == true,
        ) { members.method("canLoadContent").invoke(network, context) == true }
    }.onFailure { ModernXposedRuntime.log("Editorial Video policy lookup failed", it) }.getOrDefault(false)

    fun fromMedia(media: Any): PlaybackEditorialArtwork? = runCatching {
        val videos = mediaVideos.invoke(media) as? Map<*, *> ?: return null
        read(videos) { _, video -> videoUrl.invoke(video) as? String }
    }.onFailure { ModernXposedRuntime.log("Media editorial video lookup failed", it) }.getOrNull()

    fun fromSong(item: Any): PlaybackEditorialArtwork? = runCatching {
        if (!songVideos.declaringClass.isInstance(item)) return null
        val videos = songVideos.invoke(item) as? Map<*, *> ?: return null
        read(videos) { flavor, _ -> selectUrl.invoke(null, item, flavor.ratio, flavor.argument) as? String }
    }.onFailure { ModernXposedRuntime.log("Song editorial video lookup failed", it) }.getOrNull()

    private fun read(videos: Map<*, *>, url: (Flavor, Any) -> String?): PlaybackEditorialArtwork? {
        val tallVideo = videos[tall.key]?.takeIf(videoUrl.declaringClass::isInstance)
        val squareVideo = videos[square.key]?.takeIf(videoUrl.declaringClass::isInstance)
        val tallUrl = tallVideo?.let { editorialVideoUrl(url(tall, it)) }
        val squareUrl = squareVideo?.let { editorialVideoUrl(url(square, it)) }
        val preview = when {
            tallUrl != null -> tallVideo
            squareUrl != null -> squareVideo
            else -> return null
        }
        val bgColor = runCatching { editorialVideoColor(previewColor.invoke(preview) as? String) }.getOrNull()
        val tallPreviewUrl = if (tallUrl != null) runCatching {
            editorialPreviewUrl(previewImage.invoke(tallVideo) as? String)
        }.getOrNull() else null
        return PlaybackEditorialArtwork(tallUrl, squareUrl, bgColor, tallPreviewUrl)
    }

    fun registry(coverModel: Any?): Any? = coverModel?.let { registry.invoke(it) }

    /** The native cover can already have a listener when the standalone sheet takes over. */
    fun detachNativeCover(view: View, owner: Any) {
        forEachOwnedCover(view, owner, listenerRegistry) { texture ->
            detaching = texture
            try { detach.invoke(null, texture) } finally { detaching = null }
        }
    }

    fun restoreNativeCover(view: View, owner: Any) {
        when (view) {
            is TextureView -> {
                val args = nativeAttachments[view] ?: return
                if (args[2] === owner && view.isAttachedToWindow && view.surfaceTextureListener == null) {
                    attach.invoke(null, *args.copyOf().also { it[1] = view })
                }
            }
            is ViewGroup -> for (index in 0 until view.childCount) restoreNativeCover(view.getChildAt(index), owner)
        }
    }

    companion object {
        val inventory = FragmentMemberRequirements(
            methods = setOf("attach", "detach", "selectUrl", "songVideos", "mediaVideos", "videoUrl", "previewColor", "previewImage",
                "flavorTitle", "registry", "motionEnabled", "reduceMotion", "canLoadContent"),
            fields = setOf("listenerRegistry"),
            constructors = setOf("network"),
        )
    }
}

internal fun forEachOwnedCover(view: View, owner: Any, registry: Field, detach: (TextureView) -> Unit) {
    when (view) {
        is TextureView -> {
            val listener = view.surfaceTextureListener ?: return
            if (registry.declaringClass.isInstance(listener) && ownsEditorialRegistry(owner, registry.get(listener))) {
                detach(view)
            }
        }
        is ViewGroup -> for (index in 0 until view.childCount) {
            forEachOwnedCover(view.getChildAt(index), owner, registry, detach)
        }
    }
}

internal fun ownsEditorialRegistry(owned: Any?, candidate: Any?): Boolean = owned != null && owned === candidate

internal fun editorialVideoAllowed(enabled: Boolean, reduced: Boolean, canLoadContent: () -> Boolean): Boolean =
    enabled && !reduced && canLoadContent()

internal fun editorialVideoUrl(value: String?): String? {
    val url = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    return url.takeIf { (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && uri.host != null }
}

internal fun editorialPreviewUrl(value: String?): String? {
    val preview = value?.trim() ?: return null
    val path = preview.substringBefore('?')
    // Keep the host's concrete dimensions. Fill templates with the tall flavor's aspect ratio.
    val sized = path.replace("{w}", "1080").replace("{h}", "1440").replace("{c}", "bb").replace("{f}", "jpg")
    return editorialVideoUrl(sized + preview.substring(path.length))
}

internal fun editorialVideoColor(value: String?): Int? {
    val hex = value?.removePrefix("#") ?: return null
    val color = hex.toUIntOrNull(16)?.toInt() ?: return null
    return when (hex.length) {
        6 -> color or (0xff shl 24)
        8 -> color
        else -> null
    }
}

internal fun mergeEditorialArtwork(
    direct: PlaybackEditorialArtwork?, late: PlaybackEditorialArtwork?,
): PlaybackEditorialArtwork? {
    if (late == null) return direct
    if (direct == null) return late
    val preview = if (direct.tallUrl != null || late.tallUrl == null) direct else late
    val tallPreviewUrl = preview.tallPreviewUrl ?: late.tallPreviewUrl.takeIf { late.tallUrl == preview.tallUrl }
    return PlaybackEditorialArtwork(direct.tallUrl ?: late.tallUrl, direct.squareUrl ?: late.squareUrl,
        preview.bgColor, tallPreviewUrl,
        late.tallUrl?.takeIf { direct.tallUrl != null && it != direct.tallUrl },
        late.squareUrl?.takeIf { direct.squareUrl != null && it != direct.squareUrl })
}
