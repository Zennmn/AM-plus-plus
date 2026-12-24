package io.github.proify.lyricon.amprovider.xposed

import android.os.Bundle
import dev.amenhancer.module.hook.AppleMusicSymbols
import dev.amenhancer.module.hook.FragmentMemberRequirements
import dev.amenhancer.module.hook.FragmentProfileMembers
import dev.amenhancer.module.hook.TargetSymbolResolver
import dev.amenhancer.module.hook.valueOrNull
import io.github.proify.lyricon.amprovider.xposed.AppleMusicRuntimeMember.*
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Shared read and copy contract for the host's immutable Media3 metadata. */
internal class AppleMedia3MetadataCoordinator(
    private val runtime: AppleMusicProviderRuntime,
    private val symbols: TargetSymbolResolver,
    private val playback: ApplePlaybackMetadataCoordinator,
    private val effectiveAlias: (String) -> AppleInternalCatalogResolver.Alias?,
    private val request: (String) -> Unit,
    private val record: (String, AccountMetadata) -> Unit = { _, _ -> },
) {
    private val publishResult by lazy { symbols.resolve(AppleMusicSymbols.PlayerMetadataPublishMethod) }
    private val publish by lazy { checkNotNull(publishResult.valueOrNull()) { publishResult.summary }.apply { isAccessible = true } }
    private val metadataType by lazy { publish.parameterTypes.single() }
    private val target by lazy { runtime.hookResolver.profile!!.targets(AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_SUBMIT).single() }
    private val title by lazy { textField(MEDIA3_METADATA_TITLE_FIELD) }
    private val artist by lazy { textField(MEDIA3_METADATA_ARTIST_FIELD) }
    private val album by lazy { textField(MEDIA3_METADATA_ALBUM_FIELD) }
    private val extras by lazy {
        metadataType.getDeclaredField(target.runtimeMemberName(MEDIA3_METADATA_BUNDLE_FIELD)).apply {
            check(type == Bundle::class.java)
            isAccessible = true
        }
    }
    private val constructor by lazy {
        metadataType.declaredConstructors.single {
            it.parameterCount == 1 && it.parameterTypes[0].declaringClass == metadataType
        }.apply { isAccessible = true }
    }
    private val copyBuilder by lazy {
        metadataType.declaredMethods.single {
            !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == constructor.parameterTypes[0]
        }.apply { isAccessible = true }
    }
    private val builderFields by lazy {
        listOf(title, artist, album).map { source ->
            copyBuilder.returnType.getDeclaredField(source.name).apply {
                check(type == source.type && !Modifier.isFinal(modifiers))
                isAccessible = true
            }
        }
    }

    private val publications = ConcurrentHashMap<Method, List<Publication>>()
    private val rewrittenSources = WeakIdentityMap<Any, Any>()
    private val publicationSequence = AtomicLong()

    fun installOriginalReads() {
        // The inverse of the existing PlaybackItem converter builds Media3 from the queue item.
        // LibraryMediaItem forwards these reads to the same getters used by list presentation.
        val result = symbols.resolve(AppleMusicSymbols.MetadataToPlaybackItemMethod)
        val converter = checkNotNull(result.valueOrNull()) { result.summary }
        val parameters = arrayOf(
            runtime.classLoader.loadClass("com.apple.android.music.playback.controller.MediaPlayerController"),
            runtime.classLoader.loadClass("com.apple.android.music.playback.model.PlayerQueueItem"),
        )
        val assemble = converter.declaringClass.declaredMethods.single {
            Modifier.isStatic(it.modifiers) && it.returnType == metadataType && it.parameterTypes.contentEquals(parameters)
        }
        runtime.hookRegistrar.installScopedHook(assemble, enter = { AppleMediaApiAttributeSnapshots.enterOriginal(); true },
            after = { _, _ -> }, exit = AppleMediaApiAttributeSnapshots::exitOriginal)
    }

    fun installHooks() {
        // Identity observes the original argument before the display-only rewrite.
        installPublication(publish)
    }

    fun installMiniPlayerHooks(presentation: JSONObject) {
        val members = FragmentProfileMembers(runtime.classLoader, presentation, "metadataPresentation",
            FragmentMemberRequirements(methods = setOf(
                "miniPlayerMetadata", "removeBrowserListener", "mainPlayerMetadata", "removeGlobalPlayerListener",
            )))
        val callback = members.method("miniPlayerMetadata")
        val remove = members.method("removeBrowserListener")
        check(remove.returnType == Void.TYPE && !Modifier.isStatic(remove.modifiers) &&
            remove.parameterTypes.single().isAssignableFrom(callback.declaringClass))
        runtime.hookRegistrar.installHook(remove, after = { chain, _ -> forgetPublication(callback, chain.args[0]) })
        val mainCallback = members.method("mainPlayerMetadata")
        val removeGlobal = members.method("removeGlobalPlayerListener")
        check(mainCallback.returnType == Void.TYPE && !Modifier.isStatic(mainCallback.modifiers) &&
            mainCallback.parameterTypes.single() == metadataType)
        check(removeGlobal.returnType == Void.TYPE && Modifier.isStatic(removeGlobal.modifiers) &&
            removeGlobal.parameterTypes.single().isAssignableFrom(mainCallback.declaringClass))
        runtime.hookRegistrar.installHook(removeGlobal, after = { chain, _ ->
            forgetPublication(mainCallback, chain.args[0])
        })
        installPublication(callback)
        installPublication(mainCallback)
    }

    private fun installPublication(method: Method) {
        // Resolve the copy contract before attaching either publisher.
        check(method.returnType == Void.TYPE && !Modifier.isStatic(method.modifiers) &&
            method.parameterTypes.single() == metadataType)
        extras
        builderFields
        runtime.hookRegistrar.installArgumentRewriteHook(method, priority = io.github.libxposed.api.XposedInterface.PRIORITY_DEFAULT - 1) { chain ->
            rewritePublication(method, checkNotNull(chain.thisObject), chain.args[0])?.let { arrayOf(it) }
        }
        runtime.hookRegistrar.onInstallationClose { publications.remove(method) }
    }

    internal fun rewritePublication(method: Method, receiver: Any, raw: Any?): Any? {
        val source = raw?.let { rewrittenSources[it] ?: it }
        val key = source?.let(::key)
        if (key == null) {
            forgetPublication(method, receiver)
            return source?.takeIf { it !== raw }
        }
        val sourceRaw = checkNotNull(source)
        val current = playback.currentKey()
        if (current != null && key != current) return sourceRaw.takeIf { it !== raw }
        val previous = publications[method].orEmpty().firstOrNull { it.receiver.get() === receiver }
        val publication = if (previous != null && previous.raw === sourceRaw && previous.receiver.get() === receiver) previous
            else Publication(key, receiver, sourceRaw, publicationSequence.incrementAndGet()).also { next ->
                publications.compute(method) { _, existing ->
                    existing.orEmpty()
                        .filter { it.receiver.get().let { live -> live != null && live !== receiver } }
                        .plus(next)
                }
            }
        if (current == null) record(key.mediaId, rawText(publication.raw))
        val alias = effectiveAlias(key.mediaId)
        publication.publishedAlias = alias
        if (alias == null) request(key.mediaId)
        return alias?.let { copy(publication.raw, it) } ?: sourceRaw.takeIf { it !== raw }
    }

    internal fun forgetPublication(method: Method, receiver: Any?) {
        publications.computeIfPresent(method) { _, existing ->
            existing.filter { it.receiver.get().let { live -> live != null && live !== receiver } }
                .takeIf { it.isNotEmpty() }
        }
    }

    fun refresh(mediaId: String? = null) {
        publications.keys.forEach(::prunePublications)
        val pending = publications.flatMap { (method, stored) ->
            stored.mapNotNull { publication ->
                (method to publication).takeIf { mediaId == null || publication.key.mediaId == mediaId }
            }
        }
        if (pending.isEmpty()) return
        runtime.mainHandler.post {
            val current = playback.currentKey()
            val activeKey = current ?: pending.maxByOrNull { it.second.sequence }?.second?.key ?: return@post
            pending.forEach { (method, publication) ->
                val key = publication.key
                if (publications[method]?.contains(publication) != true || publication.key != activeKey) return@forEach
                val receiver = publication.receiver.get() ?: return@forEach
                val alias = effectiveAlias(key.mediaId)
                if (publication.publishedAlias == alias) return@forEach
                runCatching { method.invoke(receiver, publication.raw) }
                    .onFailure { ProviderLogger.error("Apple Music 播放元数据发布失败: $method", it) }
            }
        }
    }

    private fun prunePublications(method: Method) {
        publications.computeIfPresent(method) { _, stored ->
            stored.filter { it.receiver.get() != null }.takeIf { it.isNotEmpty() }
        }
    }

    fun key(metadata: Any): PlaybackMetadataKey? {
        if (!metadataType.isInstance(metadata)) return null
        return (extras.get(metadata) as? Bundle)?.let(::keyFromExtras)
    }

    fun rawText(metadata: Any): AccountMetadata = AccountMetadata(
        title.get(metadata)?.toString(), artist.get(metadata)?.toString(), album.get(metadata)?.toString(), trackType = "songs",
    )

    private fun textField(member: AppleMusicRuntimeMember) = metadataType.getDeclaredField(target.runtimeMemberName(member))
        .apply { check(type == CharSequence::class.java); isAccessible = true }

    private fun copy(raw: Any, alias: AppleInternalCatalogResolver.Alias): Any {
        val builder = copyBuilder.invoke(raw)
        val (title, artist, album) = builderFields
        title.set(builder, alias.title)
        artist.set(builder, alias.artist)
        album.set(builder, alias.album)
        return constructor.newInstance(builder).also { rewrittenSources[it] = raw }
    }

    private class Publication(val key: PlaybackMetadataKey, receiver: Any, val raw: Any, val sequence: Long) {
        val receiver = WeakReference(receiver)
        @Volatile var publishedAlias: AppleInternalCatalogResolver.Alias? = null
    }

    companion object {
        const val ITEM_QUEUE_ID = "com.apple.android.music.playback.metadata.ITEM_QUEUE_ID"
        internal const val MEDIA_ITEM_TYPE = "com.apple.android.music.playback.metadata.MEDIA_ITEM_TYPE"
        internal const val PERSISTENT_ID = "com.apple.android.music.playback.metadata.PERSISTENT_ID"

        internal fun keyFromExtras(extras: Bundle): PlaybackMetadataKey? {
            if (extras.getInt(MEDIA_ITEM_TYPE) != PLAYBACK_SONG_TYPE) return null
            val id = catalogNumericId(extras.getString(Constants.APPLE_MEDIA3_METADATA_ID_KEY)) ?: return null
            // The host substitutes the persistent ID into MEDIA_ID for unlinked library tracks.
            if (id == extras.getLong(PERSISTENT_ID).toString()) return null
            val queueId = extras.getLong(ITEM_QUEUE_ID)
            return PlaybackMetadataKey(id, queueId).takeIf { queueId != 0L }
        }
    }
}
