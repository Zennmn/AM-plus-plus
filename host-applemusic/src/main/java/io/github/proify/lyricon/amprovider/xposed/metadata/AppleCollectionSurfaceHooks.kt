/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.amprovider.xposed

import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.juren233.hyperlyricsenhanced.BuildConfig
import io.github.proify.lyricon.amprovider.xposed.internal.ThreadLocalStack
import io.github.proify.lyricon.amprovider.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.util.Collections
import java.util.LinkedHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

internal interface AppleCollectionSurfaceHost {
    fun mediaApiEntityAttributes(entity: Any): Any?

    fun mediaApiEntityCatalogId(entity: Any, knownAttributes: Any? = null): String?

    fun mediaApiAttribute(
        attributes: Any,
        attribute: AppleMediaApiTextAttribute,
    ): String?

    fun registerLibraryEntity(
        mediaId: String,
        entity: Any,
        kind: InAppLibraryEntityKind,
        knownAttributes: Any? = null,
        requestResolution: Boolean = false,
        retainEntityRef: Boolean = true,
    )

    fun markMetadataVisible(mediaIds: Collection<String>)

    fun enrichLibraryEntitiesForResolution(mediaIds: Collection<String>)

    fun effectiveAlias(mediaId: String): AppleInternalCatalogResolver.Alias?

    fun applyAliasToMetadataRefs(
        mediaId: String,
        alias: AppleInternalCatalogResolver.Alias,
        notifyModelChange: Boolean,
    )

    fun shouldRequestOverride(mediaId: String): Boolean

    fun scheduleMetadataResolution(
        mediaIds: Collection<String>,
        priority: AppleInternalCatalogResolver.RequestPriority,
        originalResolutionMode: InAppOriginalResolutionMode,
    )

    fun dataBindingAliasValues(
        mediaId: String,
        alias: AppleInternalCatalogResolver.Alias,
        binding: Any?,
    ): DataBindingAliasValues

    fun sharedAssociatedArtistId(mediaId: String): String?

    fun onMetadataPageAttached(owner: Any, recycler: RecyclerView)

    fun onMetadataPageDetached(owner: Any)

    fun handleArtistFinalBinding(model: Any, finalHolder: Any?, position: Int?)

    fun nextMetadataTraceSequence(): Long

    fun logMetadataIdentity(event: String, details: String)
}

internal class AppleCollectionSurfaceHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val metadataStore: AppleMetadataOverrideStore,
    private val librarySurfaceHooks: AppleLibrarySurfaceHooks,
    private val dataBindingHooks: AppleDataBindingMetadataHooks,
    private val host: AppleCollectionSurfaceHost,
    private val refreshQueue: AppleInAppMetadataRefreshQueue? = null,
) {
    private companion object {
        const val MAX_PLAYLIST_ROW_MEDIA_IDS = 512
    }

    private val collectionPageBoundResolutionStates =
        Collections.synchronizedMap(
            WeakHashMap<Any, CollectionPageBoundResolutionState>()
        )
    private val playlistRowRootMediaIds = WeakIdentityMap<View, String>()
    private val playlistRowTextViews = WeakIdentityMap<View, List<WeakReference<TextView>>>()
    private val playlistRegisteredAttributes = WeakIdentityMap<Any, WeakReference<Any>>()
    private val playlistRowRefs =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, WeakIdentityMap<View, InAppPlaylistRowRef>>(
                MAX_PLAYLIST_ROW_MEDIA_IDS,
                0.75f,
                true,
            ) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<
                        String,
                        WeakIdentityMap<View, InAppPlaylistRowRef>,
                        >?,
                ): Boolean = size > MAX_PLAYLIST_ROW_MEDIA_IDS
            }
        )
    private val albumPageBuildData =
        Collections.synchronizedMap(WeakHashMap<Any, AlbumPageBuildData>())
    private val activeAlbumHeaderBuildCaptures = ThreadLocalStack<AlbumHeaderBuildCapture>()
    private val albumHeaderModelIds = WeakIdentityMap<Any, String>()
    private val albumHeaderFinalBoundResolutionIds = WeakIdentityMap<Any, String>()
    private val pageControllerClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val pageLifecycleHookedMethods = ConcurrentHashMap.newKeySet<Executable>()

    private val playlistExplicitTitleFormatter by lazy {
        runtime.hookResolver.resolveClasses(AppleMusicHookPoint.APPLE_TEXT_STYLE_UTILS)
            .firstOrNull()?.let { resolved ->
                resolved.clazz to resolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.APPLE_TEXT_STYLE_EXPLICIT_TITLE_METHOD
                )
            }
    }

    private fun dispatchSurfaceWork(
        kind: AppleMetadataRefreshKind,
        mediaId: String? = null,
        target: Any? = null,
        priority: AppleInternalCatalogResolver.RequestPriority =
            AppleInternalCatalogResolver.RequestPriority.BACKGROUND,
        originalResolutionMode: InAppOriginalResolutionMode =
            InAppOriginalResolutionMode.AFTER_LOCALIZED,
        work: () -> Unit,
    ) {
        val queue = refreshQueue
        if (queue == null) {
            runtime.mainHandler.post(work)
        } else {
            queue.enqueueAction(
                kind = kind,
                mediaId = mediaId,
                priority = priority,
                originalResolutionMode = originalResolutionMode,
                target = target,
                action = work,
            )
        }
    }

    fun installHooks() {
        val resolvedClasses = runCatching {
            runtime.hookResolver.resolveClasses(AppleMusicHookPoint.COLLECTION_SURFACE_CLASSES)
        }.getOrElse {
            runtime.hookRegistrar.reportInstallationFailure(it)
            ProviderLogger.error("Apple Music 详情页运行时类解析失败", it)
            return
        }
        val classesByRole = resolvedClasses.associateBy { resolved ->
            resolved.target.runtimeMemberName(AppleMusicRuntimeMember.COLLECTION_RUNTIME_ROLE)
        }
        val recyclerResolved = checkNotNull(classesByRole["recycler"])
        val mediaEntityResolved = checkNotNull(classesByRole["media_entity"])
        val albumResolved = checkNotNull(classesByRole["album_entity"])
        val albumControllerResolved = checkNotNull(classesByRole["album_controller"])
        val directHeaderResolved = checkNotNull(classesByRole["album_header_model"])
        val playlistControllerResolved = checkNotNull(classesByRole["playlist_controller"])
        val albumRowResolved = checkNotNull(classesByRole["album_row_model"])
        val playlistRowResolved = checkNotNull(classesByRole["playlist_row_model"])

        installFinalBindingHook(
            mediaEntityClass = mediaEntityResolved.clazz,
            albumRowClass = albumRowResolved.clazz,
            playlistRowClass = playlistRowResolved.clazz,
            playlistRowTarget = playlistRowResolved.target,
            mediaEntityTarget = mediaEntityResolved.target,
        )
        installAlbumHooks(
            recyclerClass = recyclerResolved.clazz,
            mediaEntityClass = mediaEntityResolved.clazz,
            albumClass = albumResolved.clazz,
            controllerClass = albumControllerResolved.clazz,
            controllerTarget = albumControllerResolved.target,
            directHeaderClass = directHeaderResolved.clazz,
        )
        installPlaylistHooks(
            recyclerClass = recyclerResolved.clazz,
            mediaEntityClass = mediaEntityResolved.clazz,
            controllerClass = playlistControllerResolved.clazz,
            controllerTarget = playlistControllerResolved.target,
        )
    }

    fun hasAlbumBuildData(controller: Any): Boolean = albumPageBuildData[controller] != null

    fun isPlaylistController(controller: Any): Boolean {
        val playlistClass = runtime.hookResolver
            .resolveClasses(AppleMusicHookPoint.COLLECTION_SURFACE_CLASSES)
            .firstOrNull { resolved ->
                resolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.COLLECTION_RUNTIME_ROLE
                ) == "playlist_controller"
            }
            ?.clazz
            ?: return false
        return playlistClass.isInstance(controller)
    }

    fun albumTrackMediaIds(controller: Any): Collection<String> =
        albumPageBuildData[controller]?.trackMediaIds.orEmpty()

    fun controllerAppliedAlias(
        controller: Any,
        mediaId: String,
        alias: AppleInternalCatalogResolver.Alias,
    ): AppliedMetadataAlias {
        val appliedAlias = AppliedMetadataAlias(mediaId, alias)
        val albumData = albumPageBuildData[controller] ?: return appliedAlias
        if (mediaId !in albumData.trackMediaIds) return appliedAlias
        val albumMediaId = albumData.mediaId ?: return appliedAlias
        val albumArtist = host.effectiveAlias(albumMediaId)
            ?.artist
            ?.takeIf(String::isNotBlank)
            ?: metadataStore.accountMetadata(albumMediaId)?.artist
        return albumPageControllerAppliedAlias(
            appliedAlias = appliedAlias,
            songArtistId = host.sharedAssociatedArtistId(mediaId),
            albumArtistId = host.sharedAssociatedArtistId(albumMediaId),
            albumArtist = albumArtist,
        )
    }

    fun requestControllerBuild(
        controller: Any,
        strategy: InAppLibraryControllerBuildStrategy,
    ): Boolean {
        return when (strategy) {
            InAppLibraryControllerBuildStrategy.ALBUM_SET_DATA -> {
                val buildData = albumPageBuildData[controller] ?: return false
                val target = collectionTarget("album_controller") ?: return false
                AppleReflection.call(
                    controller,
                    target.runtimeMemberName(
                        AppleMusicRuntimeMember.COLLECTION_CONTROLLER_SET_DATA_METHOD
                    ),
                    buildData.album,
                    buildData.selectedItemIds,
                )
                true
            }

            InAppLibraryControllerBuildStrategy.PLAYLIST_FORCE_MODEL_BUILD -> {
                val target = collectionTarget("playlist_controller") ?: return false
                AppleReflection.call(
                    controller,
                    target.runtimeMemberName(
                        AppleMusicRuntimeMember.COLLECTION_CONTROLLER_FORCE_BUILD_METHOD
                    ),
                )
                true
            }

            else -> false
        }
    }

    fun refreshPlaylistRowRefs(
        mediaId: String,
        alias: AppleInternalCatalogResolver.Alias,
    ): Int {
        val refs = playlistRowRefs[mediaId] ?: return 0
        var completeTargets = 0
        refs.keys().forEach { root ->
            val ref = refs[root] ?: return@forEach
            if (applyAliasToPlaylistRow(mediaId, ref, alias)) completeTargets += 1
        }
        return completeTargets
    }

    fun clearController(controller: Any) {
        collectionPageBoundResolutionStates.remove(controller)
        albumPageBuildData.remove(controller)
    }

    private fun installAlbumHooks(
        recyclerClass: Class<*>,
        mediaEntityClass: Class<*>,
        albumClass: Class<*>,
        controllerClass: Class<*>,
        controllerTarget: AppleMusicHookTarget,
        directHeaderClass: Class<*>,
    ) = runtime.hookRegistrar.stageInstallation("hle.AppleCollectionSurfaceHooks.installAlbumHooks") {
        runCatching {
            val buildMethod = controllerClass.declaredMethods.singleOrNull { method ->
                val parameterTypes = method.parameterTypes
                !method.isBridge &&
                    parameterTypes.size == 2 &&
                    albumClass.isAssignableFrom(parameterTypes[0]) &&
                    Set::class.java.isAssignableFrom(parameterTypes[1])
            }?.apply { isAccessible = true }
                ?: error("AlbumPageController data build method not found")
            val trackBuildMethod = controllerClass.declaredMethods.singleOrNull { method ->
                val parameterTypes = method.parameterTypes
                parameterTypes.size == 2 &&
                    albumClass.isAssignableFrom(parameterTypes[0]) &&
                    parameterTypes[1].isArray &&
                    parameterTypes[1].componentType?.let(mediaEntityClass::isAssignableFrom) == true
            }?.apply { isAccessible = true }
                ?: error("AlbumPageController track build method not found")
            val headerBuildMethod = AppleReflection.findMethod(
                controllerClass,
                controllerTarget.runtimeMemberName(
                    AppleMusicRuntimeMember.COLLECTION_ALBUM_HEADER_BUILD_METHOD
                ),
                parameterTypes = listOf(albumClass),
            )
            val directHeaderConstructor = directHeaderClass.declaredConstructors
                .singleOrNull { it.parameterCount == 0 }
                ?.apply { isAccessible = true }
                ?: error("Direct album header constructor not found")

            runtime.hookRegistrar.installHook(
                buildMethod,
                before = { chain ->
                    val controller = chain.thisObject ?: return@installHook
                    val album = chain.args.getOrNull(0) ?: return@installHook
                    val attributes = host.mediaApiEntityAttributes(album)
                    val mediaId = attributes?.let {
                        host.mediaApiEntityCatalogId(album, it)
                    } ?: host.mediaApiEntityCatalogId(album)
                    albumPageBuildData[controller] = AlbumPageBuildData(
                        album = album,
                        selectedItemIds = chain.args.getOrNull(1),
                        mediaId = mediaId,
                    )
                    if (mediaId != null) {
                        host.registerLibraryEntity(
                            mediaId = mediaId,
                            entity = album,
                            kind = InAppLibraryEntityKind.ALBUM,
                            knownAttributes = attributes,
                        )
                        librarySurfaceHooks.registerController(mediaId, controller)
                    }
                },
                after = { chain, _ ->
                    val controller = chain.thisObject ?: return@installHook
                    val buildData = albumPageBuildData[controller] ?: return@installHook
                    librarySurfaceHooks.recordControllerBuildAliases(
                        controller = controller,
                        mediaIds = listOfNotNull(buildData.mediaId) + buildData.trackMediaIds,
                        replace = true,
                    )
                },
            )
            runtime.hookRegistrar.installScopedHook(
                executable = headerBuildMethod,
                enter = { chain ->
                    val album = chain.args.firstOrNull() ?: return@installScopedHook false
                    val mediaId = librarySurfaceHooks.entityMediaId(album)
                        ?: host.mediaApiEntityCatalogId(album)
                        ?: return@installScopedHook false
                    activeAlbumHeaderBuildCaptures.push(AlbumHeaderBuildCapture(mediaId))
                    true
                },
                after = { _, result ->
                    val mediaId = activeAlbumHeaderBuildCaptures.current?.mediaId
                        ?: return@installScopedHook
                    result?.let { albumHeaderModelIds[it] = mediaId }
                },
                exit = { activeAlbumHeaderBuildCaptures.pop() },
            )
            runtime.hookRegistrar.installHook(directHeaderConstructor, after = { chain, _ ->
                val mediaId = activeAlbumHeaderBuildCaptures.current?.mediaId
                    ?: return@installHook
                chain.thisObject?.let { albumHeaderModelIds[it] = mediaId }
            })
            runtime.hookRegistrar.installHook(trackBuildMethod, before = { chain ->
                val controller = chain.thisObject ?: return@installHook
                val tracks = chain.args.getOrNull(1) as? Array<*> ?: return@installHook
                val trackMediaIds = registerSongEntities(controller, tracks.asList())
                schedulePageMetadataResolution(
                    controller = controller,
                    mediaIds = trackMediaIds,
                    pageType = "album",
                )
                synchronized(albumPageBuildData) {
                    albumPageBuildData[controller]?.let { buildData ->
                        albumPageBuildData[controller] = buildData.copy(
                            trackMediaIds = trackMediaIds
                        )
                    }
                }
            })
            installControllerLifecycle(controllerClass, controllerTarget, recyclerClass)
            ProviderLogger.info(
                "Apple Music 专辑页实时元数据 Hook 已安装: " +
                    "build=${buildMethod.name}, header=${headerBuildMethod.name}, " +
                    "directHeader=${directHeaderClass.name}, tracks=${trackBuildMethod.name}"
            )
        }.onFailure {
            runtime.hookRegistrar.reportInstallationFailure(it)
            ProviderLogger.error("Apple Music 专辑页实时元数据 Hook 安装失败", it)
        }
    }

    private fun installPlaylistHooks(
        recyclerClass: Class<*>,
        mediaEntityClass: Class<*>,
        controllerClass: Class<*>,
        controllerTarget: AppleMusicHookTarget,
    ) = runtime.hookRegistrar.stageInstallation("hle.AppleCollectionSurfaceHooks.installPlaylistHooks") {
        runCatching {
            val buildItemMethod = AppleReflection.findMethod(
                controllerClass,
                controllerTarget.runtimeMemberName(
                    AppleMusicRuntimeMember.COLLECTION_PLAYLIST_BUILD_ITEM_METHOD
                ),
                parameterTypes = listOf(Int::class.javaPrimitiveType!!, mediaEntityClass),
            )
            runtime.hookRegistrar.installHook(
                buildItemMethod,
                before = { chain ->
                    val controller = chain.thisObject ?: return@installHook
                    val entity = chain.args.getOrNull(1) ?: return@installHook
                    val mediaIds = registerSongEntities(controller, listOf(entity), playlist = true)
                    schedulePageMetadataResolution(
                        controller = controller,
                        mediaIds = mediaIds,
                        pageType = "playlist",
                    )
                },
                after = { chain, _ ->
                    val controller = chain.thisObject ?: return@installHook
                    val entity = chain.args.getOrNull(1) ?: return@installHook
                    val mediaId = librarySurfaceHooks.entityMediaId(entity)
                        ?: host.mediaApiEntityCatalogId(entity)
                        ?: return@installHook
                    librarySurfaceHooks.recordControllerBuildAliases(
                        controller = controller,
                        mediaIds = listOf(mediaId),
                        replace = false,
                    )
                },
            )
            installControllerLifecycle(controllerClass, controllerTarget, recyclerClass)
            ProviderLogger.info(
                "Apple Music 歌单页实时元数据 Hook 已安装: " +
                    "buildItem=${buildItemMethod.name}"
            )
        }.onFailure {
            runtime.hookRegistrar.reportInstallationFailure(it)
            ProviderLogger.error("Apple Music 歌单页实时元数据 Hook 安装失败", it)
        }
    }

    private fun installFinalBindingHook(
        mediaEntityClass: Class<*>,
        albumRowClass: Class<*>,
        playlistRowClass: Class<*>,
        playlistRowTarget: AppleMusicHookTarget,
        mediaEntityTarget: AppleMusicHookTarget,
    ) = runtime.hookRegistrar.stageInstallation("hle.AppleCollectionSurfaceHooks.installFinalBindingHook") {
        runCatching {
            val resolvedBind = runtime.hookResolver.resolveMethod(AppleMusicHookPoint.EPOXY_FINAL_BIND)
            val bindMethod = resolvedBind.method
            val modelHolderMethod = resolvedBind.target.runtimeMemberName(
                AppleMusicRuntimeMember.EPOXY_FINAL_HOLDER_MODEL_HOLDER_METHOD
            )
            val titleFieldName = playlistRowTarget.runtimeMemberNameOrNull(
                AppleMusicRuntimeMember.COLLECTION_PLAYLIST_TITLE_FIELD
            )
            val subtitleFieldName = playlistRowTarget.runtimeMemberNameOrNull(
                AppleMusicRuntimeMember.COLLECTION_PLAYLIST_SUBTITLE_FIELD
            )
            val rowFields = ConcurrentHashMap<Class<*>, Triple<Field?, Field?, Field?>>()
            runtime.hookRegistrar.installHook(bindMethod, after = { chain, _ ->
                val model = chain.args.firstOrNull() ?: return@installHook
                val position = chain.args.getOrNull(3) as? Int
                val albumHeaderMediaId = albumHeaderModelIds[model]
                when {
                    albumHeaderMediaId != null -> {
                        val binding = bindingFromFinalHolder(chain.thisObject, modelHolderMethod)
                        if (binding != null) {
                            dataBindingHooks.beginModelBind(binding)
                            dataBindingHooks.capture(binding)
                            dataBindingHooks.register(
                                mediaId = albumHeaderMediaId,
                                binding = binding,
                                originalResolutionMode = InAppOriginalResolutionMode.ORIGINAL_FIRST,
                            )
                        }
                        onAlbumHeaderFinalBound(
                            model = model,
                            mediaId = albumHeaderMediaId,
                            position = position,
                            binding = binding,
                        )
                    }

                    albumRowClass.isInstance(model) || playlistRowClass.isInstance(model) -> {
                        val playlist = playlistRowClass.isInstance(model)
                        val (entityField, titleField, subtitleField) = rowFields.computeIfAbsent(model.javaClass) { type ->
                            val fields = collectionPageModelFields(type).toList()
                            Triple(
                                fields.firstOrNull { mediaEntityClass.isAssignableFrom(it.type) }?.apply { isAccessible = true },
                                if (playlist) fields.firstOrNull { it.name == titleFieldName }?.apply { isAccessible = true } else null,
                                if (playlist) fields.firstOrNull { it.name == subtitleFieldName }?.apply { isAccessible = true } else null,
                            )
                        }
                        val root = if (playlist) dataBindingHooks.itemViewFromHolder(chain.thisObject) else null
                        val entity = runCatching { entityField?.get(model) }.getOrNull()
                        val knownId = entity?.let(librarySurfaceHooks::entityMediaId)
                        val attributes = if (playlist && entity != null) host.mediaApiEntityAttributes(entity) else null
                        val mediaId = knownId ?: entity?.let { host.mediaApiEntityCatalogId(it, attributes) }
                        if (entity == null || mediaId == null) {
                            root?.let(::clearPlaylistRowBinding)
                            return@installHook
                        }
                        if (attributes == null || knownId != mediaId || playlistRegisteredAttributes[entity]?.get() !== attributes) {
                            registerCollectionSong(mediaId, entity, attributes)
                        }
                        dataBindingHooks.recordCurrentRecyclerMediaId(mediaId)
                        if (root != null) {
                            registerPlaylistRowBinding(
                                root = root,
                                mediaId = mediaId,
                                entity = entity,
                                attributes = attributes,
                                modelTitle = reflectiveStringField(model, titleField),
                                modelSubtitle = reflectiveStringField(model, subtitleField),
                                mediaEntityTarget = mediaEntityTarget,
                            )
                        }
                        onCollectionPageRowBound(
                            mediaId = mediaId,
                            entity = entity,
                            pageType = if (playlist) "playlist" else "album",
                        )
                    }

                    else -> {
                        val entity = librarySurfaceHooks.presentationRowEntity(model)
                        if (entity == null) {
                            host.handleArtistFinalBinding(model, chain.thisObject, position)
                        } else {
                            val mediaId = host.mediaApiEntityCatalogId(entity) ?: return@installHook
                            host.registerLibraryEntity(mediaId, entity, InAppLibraryEntityKind.SONG)
                            dataBindingHooks.recordCurrentRecyclerMediaId(mediaId)
                            val binding = bindingFromFinalHolder(chain.thisObject, modelHolderMethod)
                            if (binding != null) {
                                dataBindingHooks.beginModelBind(binding)
                                dataBindingHooks.capture(binding, dataBindingHooks.itemViewFromHolder(chain.thisObject))
                                dataBindingHooks.register(mediaId, binding, InAppOriginalResolutionMode.ORIGINAL_FIRST)
                            }
                            onCollectionPageRowBound(mediaId, entity, "song")
                        }
                    }
                }
            })
            ProviderLogger.info(
                "Apple Music 详情页最终绑定元数据 Hook 已安装: " +
                    "holder=${resolvedBind.target.className}, method=${bindMethod.name}, " +
                    "fallback=${resolvedBind.compatibilityFallback}, collectionModels=3"
            )
        }.onFailure {
            runtime.hookRegistrar.reportInstallationFailure(it)
            ProviderLogger.error("Apple Music 详情页最终绑定 Hook 安装失败", it)
        }
    }

    private fun installControllerLifecycle(
        controllerClass: Class<*>,
        controllerTarget: AppleMusicHookTarget,
        recyclerClass: Class<*>,
    ) {
        if (pageControllerClasses.add(controllerClass)) {
            runtime.hookRegistrar.onInstallationClose { pageControllerClasses.remove(controllerClass) }
        }
        val attachedMethod = AppleReflection.findMethod(
            controllerClass,
            controllerTarget.runtimeMemberName(
                AppleMusicRuntimeMember.COLLECTION_CONTROLLER_ATTACH_METHOD
            ),
            parameterTypes = listOf(recyclerClass),
        )
        val detachedMethod = AppleReflection.findMethod(
            controllerClass,
            controllerTarget.runtimeMemberName(
                AppleMusicRuntimeMember.COLLECTION_CONTROLLER_DETACH_METHOD
            ),
            parameterTypes = listOf(recyclerClass),
        )
        if (pageLifecycleHookedMethods.add(attachedMethod)) {
            runtime.hookRegistrar.onInstallationClose { pageLifecycleHookedMethods.remove(attachedMethod) }
            runtime.hookRegistrar.installHook(attachedMethod, after = { chain, _ ->
                val owner = chain.thisObject ?: return@installHook
                if (pageControllerClasses.none { it.isInstance(owner) }) return@installHook
                val recycler = chain.args.firstOrNull() as? RecyclerView ?: return@installHook
                host.onMetadataPageAttached(owner, recycler)
            })
        }
        if (pageLifecycleHookedMethods.add(detachedMethod)) {
            runtime.hookRegistrar.onInstallationClose { pageLifecycleHookedMethods.remove(detachedMethod) }
            runtime.hookRegistrar.installHook(detachedMethod, before = { chain ->
                val owner = chain.thisObject ?: return@installHook
                if (pageControllerClasses.any { it.isInstance(owner) }) {
                    clearController(owner)
                    host.onMetadataPageDetached(owner)
                }
            })
        }
    }

    private fun registerSongEntities(
        controller: Any,
        entities: Collection<Any?>,
        playlist: Boolean = false,
    ): Set<String> = buildSet {
        entities.forEach { entity ->
            entity ?: return@forEach
            val mediaId = librarySurfaceHooks.entityMediaId(entity)
                ?: host.mediaApiEntityCatalogId(entity)
                ?: return@forEach
            val attributes = if (playlist) host.mediaApiEntityAttributes(entity) else null
            registerCollectionSong(mediaId, entity, attributes)
            librarySurfaceHooks.registerController(mediaId, controller)
            add(mediaId)
        }
    }

    private fun registerCollectionSong(mediaId: String, entity: Any, playlistAttributes: Any?) {
        host.registerLibraryEntity(mediaId, entity, InAppLibraryEntityKind.SONG, knownAttributes = playlistAttributes)
        if (playlistAttributes != null) playlistRegisteredAttributes[entity] = WeakReference(playlistAttributes)
    }

    private fun bindingFromFinalHolder(holder: Any?, modelHolderMethod: String): Any? {
        val modelHolder = holder?.let {
            runCatching { AppleReflection.call(it, modelHolderMethod) }.getOrNull()
        }
        return dataBindingHooks.bindingFromHolder(modelHolder)
            ?: dataBindingHooks.bindingFromHolder(holder)
    }

    private fun clearPlaylistRowBinding(root: View) {
        playlistRowRootMediaIds[root]?.let { playlistRowRefs[it]?.remove(root) }
        playlistRowRootMediaIds.remove(root)
    }

    private fun registerPlaylistRowBinding(
        root: View,
        mediaId: String,
        entity: Any,
        attributes: Any?,
        modelTitle: String?,
        modelSubtitle: String?,
        mediaEntityTarget: AppleMusicHookTarget,
    ) {
        val title = modelTitle ?: attributes?.let {
            host.mediaApiAttribute(it, AppleMediaApiTextAttribute.NAME)
        }
        val accountArtist = metadataStore.accountMetadata(mediaId)?.artist
            ?: attributes?.let {
                host.mediaApiAttribute(it, AppleMediaApiTextAttribute.ARTIST_NAME)
            }
        val textViews = descendantTextViews(root)
        val titleView = findRenderedTextView(textViews, title)
        val subtitleView = findRenderedTextView(textViews, modelSubtitle, titleView)
            ?: findContainingTextView(textViews, accountArtist, titleView)

        val previousId = playlistRowRootMediaIds[root]
        if (previousId != mediaId) {
            previousId?.let { playlistRowRefs[it]?.remove(root) }
            playlistRowRootMediaIds[root] = mediaId
        }
        val refs = playlistRowRefs.getOrPut(mediaId) { WeakIdentityMap() }
        val rowRef = refs[root]?.takeIf { ref ->
            ref.entity.get() === entity && ref.title?.get() === titleView && ref.subtitle?.get() === subtitleView &&
                ref.originalSubtitle == modelSubtitle && ref.originalArtist == accountArtist
        } ?: InAppPlaylistRowRef(
            root = WeakReference(root),
            title = titleView?.let(::WeakReference),
            subtitle = subtitleView?.let(::WeakReference),
            entity = WeakReference(entity),
            originalSubtitle = modelSubtitle,
            originalArtist = accountArtist,
        ).also { refs[root] = it }
        host.effectiveAlias(mediaId)?.let { applyAliasToPlaylistRow(mediaId, rowRef, it) }
        if (BuildConfig.DEBUG) {
            host.logMetadataIdentity(
                event = "playlist_row_direct_bound",
                details = "contentId=$mediaId, titleView=${titleView != null}, " +
                    "subtitleView=${subtitleView != null}, model=$title/$modelSubtitle, " +
                    "accountArtist=$accountArtist, explicitMethod=" +
                    mediaEntityTarget.runtimeMemberName(
                        AppleMusicRuntimeMember.COLLECTION_ENTITY_EXPLICIT_METHOD
                    ),
            )
        }
    }

    private fun applyAliasToPlaylistRow(
        mediaId: String,
        ref: InAppPlaylistRowRef,
        alias: AppleInternalCatalogResolver.Alias,
    ): Boolean {
        val root = ref.root.get() ?: return false
        if (playlistRowRootMediaIds[root] != mediaId) return false
        val titleApplied = if (alias.title.isBlank()) {
            true
        } else {
            ref.title?.get()?.let { titleView ->
                applyPlaylistRowTitle(titleView, alias.title, ref.entity.get())
                true
            } ?: false
        }
        val subtitleApplied = if (alias.artist.isBlank()) {
            true
        } else {
            ref.subtitle?.get()?.let { subtitleView ->
                val subtitle = artistProfileSubtitleWithArtist(
                    originalSubtitle = ref.originalSubtitle,
                    originalArtist = ref.originalArtist,
                    replacementArtist = alias.artist,
                )
                if (!TextUtils.equals(subtitleView.text, subtitle.orEmpty())) subtitleView.text = subtitle
                true
            } ?: false
        }
        if (BuildConfig.DEBUG && (titleApplied || subtitleApplied)) {
            host.logMetadataIdentity(
                event = "playlist_row_direct_applied",
                details = "contentId=$mediaId, titleApplied=$titleApplied, " +
                    "subtitleApplied=$subtitleApplied, alias=${alias.title}/${alias.artist}",
            )
        }
        return titleApplied && subtitleApplied
    }

    private fun applyPlaylistRowTitle(titleView: TextView, title: String, entity: Any?) {
        playlistExplicitTitleFormatter?.let { (formatter, formatterMethod) ->
            val explicitMethod = collectionTarget("media_entity")?.runtimeMemberName(
                AppleMusicRuntimeMember.COLLECTION_ENTITY_EXPLICIT_METHOD
            )
            val explicit = entity != null && explicitMethod != null &&
                runCatching { AppleReflection.call(entity, explicitMethod) as? Boolean }.getOrNull() == true
            if (runCatching {
                AppleReflection.callStatic(formatter, formatterMethod, titleView, title, explicit)
            }.isSuccess) return
        }
        if (!TextUtils.equals(titleView.text, title)) titleView.text = title
    }

    /**
     * A controller sees all of its currently loaded models before Recycler binds each row.
     * Coalesce those IDs and let the existing coordinator batch Catalog work off the UI path.
     */
    private fun schedulePageMetadataResolution(
        controller: Any,
        mediaIds: Collection<String>,
        pageType: String,
    ) {
        val shouldPost = synchronized(collectionPageBoundResolutionStates) {
            collectionPageBoundResolutionStates.getOrPut(controller) {
                CollectionPageBoundResolutionState()
            }.pagePreload.enqueue(mediaIds)
        }
        if (!shouldPost) return

        val pageWork = pageWork@{
            val pageMediaIds = synchronized(collectionPageBoundResolutionStates) {
                collectionPageBoundResolutionStates[controller]?.pagePreload?.drain().orEmpty()
            }
            if (pageMediaIds.isEmpty()) return@pageWork
            host.markMetadataVisible(pageMediaIds)
            host.enrichLibraryEntitiesForResolution(pageMediaIds)
            pageMediaIds.forEach { mediaId ->
                host.effectiveAlias(mediaId)?.let { alias ->
                    host.applyAliasToMetadataRefs(
                        mediaId = mediaId,
                        alias = alias,
                        notifyModelChange = true,
                    )
                }
            }
            host.scheduleMetadataResolution(
                mediaIds = pageMediaIds,
                priority = AppleInternalCatalogResolver.RequestPriority.ACTIVE_PAGE,
                originalResolutionMode =
                    AppleMetadataResolutionEngine.collectionPageOriginalResolutionMode(pageType),
            )
        }
        dispatchSurfaceWork(
            kind = AppleMetadataRefreshKind.COLLECTION_PAGE_RESOLUTION,
            target = controller,
            priority = AppleInternalCatalogResolver.RequestPriority.ACTIVE_PAGE,
            originalResolutionMode =
                AppleMetadataResolutionEngine.collectionPageOriginalResolutionMode(pageType),
            work = pageWork,
        )
    }

    private fun onCollectionPageRowBound(mediaId: String, entity: Any, pageType: String) {
        val controllers = librarySurfaceHooks.liveControllers(mediaId)
        var shouldResolve = controllers.isEmpty()
        controllers.forEach { controller ->
            val newlyBound = synchronized(collectionPageBoundResolutionStates) {
                collectionPageBoundResolutionStates.getOrPut(controller) {
                    CollectionPageBoundResolutionState()
                }.requestedMediaIds.add(mediaId)
            }
            shouldResolve = shouldResolve || newlyBound
        }
        if (!shouldResolve) return

        val rowWork = {
            host.markMetadataVisible(listOf(mediaId))
            host.enrichLibraryEntitiesForResolution(listOf(mediaId))
            val alias = host.effectiveAlias(mediaId)
            if (alias != null) {
                host.applyAliasToMetadataRefs(mediaId, alias, notifyModelChange = true)
            }
            host.scheduleMetadataResolution(
                mediaIds = listOf(mediaId),
                priority = AppleInternalCatalogResolver.RequestPriority.VISIBLE,
                originalResolutionMode =
                    AppleMetadataResolutionEngine.collectionPageOriginalResolutionMode(pageType),
            )
            if (BuildConfig.DEBUG) {
                val attributes = host.mediaApiEntityAttributes(entity)
                val entityName = attributes?.let {
                    host.mediaApiAttribute(it, AppleMediaApiTextAttribute.NAME)
                }
                val entityArtist = attributes?.let {
                    host.mediaApiAttribute(it, AppleMediaApiTextAttribute.ARTIST_NAME)
                }
                ProviderLogger.info(
                    "Apple Music 元数据链路: event=collection_page_row_bound, " +
                        "contentId=$mediaId, pageType=$pageType, controllers=${controllers.size}, " +
                        "entity=$entityName/$entityArtist, " +
                        "effective=${alias?.title}/${alias?.artist}/${alias?.album}, " +
                        "request=${host.shouldRequestOverride(mediaId)}"
                )
            }
        }
        dispatchSurfaceWork(
            kind = AppleMetadataRefreshKind.VISIBLE_RESOLUTION,
            mediaId = mediaId,
            target = entity,
            priority = AppleInternalCatalogResolver.RequestPriority.VISIBLE,
            originalResolutionMode =
                AppleMetadataResolutionEngine.collectionPageOriginalResolutionMode(pageType),
            work = rowWork,
        )
    }

    private fun onAlbumHeaderFinalBound(
        model: Any,
        mediaId: String,
        position: Int?,
        binding: Any?,
    ) {
        val shouldResolve = albumHeaderFinalBoundResolutionIds[model] != mediaId
        albumHeaderFinalBoundResolutionIds[model] = mediaId
        val headerWork = {
            host.markMetadataVisible(listOf(mediaId))
            host.enrichLibraryEntitiesForResolution(listOf(mediaId))
            val alias = host.effectiveAlias(mediaId)
            val shouldRequest = shouldResolve && host.shouldRequestOverride(mediaId)
            var aliasAlreadyRendered = false
            if (alias != null) {
                val appliedAlias = AppliedMetadataAlias(mediaId, alias)
                val root = binding?.let(dataBindingHooks::root)
                val values = host.dataBindingAliasValues(mediaId, alias, binding)
                aliasAlreadyRendered = binding != null &&
                    dataBindingHooks.mediaId(binding) == mediaId &&
                    root != null &&
                    dataBindingAliasAlreadyRendered(
                        expectedTitle = values.title,
                        expectedSubtitle = values.subtitle,
                        renderedTexts = dataBindingHooks.renderedTexts(root),
                    )
                if (aliasAlreadyRendered) {
                    binding?.let { dataBindingHooks.rememberAppliedAlias(it, appliedAlias) }
                } else {
                    dataBindingHooks.refreshDataBindings(mediaId, alias)
                }
            }
            if (shouldRequest) {
                host.scheduleMetadataResolution(
                    mediaIds = listOf(mediaId),
                    priority = AppleInternalCatalogResolver.RequestPriority.VISIBLE,
                    originalResolutionMode = InAppOriginalResolutionMode.ORIGINAL_FIRST,
                )
            }
            if (BuildConfig.DEBUG) {
                val root = binding?.let(dataBindingHooks::root)
                ProviderLogger.info(
                    "Apple Music 元数据链路: seq=${host.nextMetadataTraceSequence()}, " +
                        "event=album_header_final_bound, contentId=$mediaId, position=$position, " +
                        "model=${model.javaClass.name}@${System.identityHashCode(model)}, " +
                        "binding=${binding?.javaClass?.name}@" +
                        "${binding?.let(System::identityHashCode)}, " +
                        "rootVisible=${root?.let(dataBindingHooks::isRootVisible) == true}, " +
                        "effective=${alias?.title}/${alias?.artist}/${alias?.album}, " +
                        "alreadyRendered=$aliasAlreadyRendered, request=$shouldRequest, " +
                        "texts=${root?.let(dataBindingHooks::renderedTexts)}"
                )
            }
        }
        dispatchSurfaceWork(
            kind = AppleMetadataRefreshKind.VISIBLE_RESOLUTION,
            mediaId = mediaId,
            target = model,
            priority = AppleInternalCatalogResolver.RequestPriority.VISIBLE,
            originalResolutionMode = InAppOriginalResolutionMode.ORIGINAL_FIRST,
            work = headerWork,
        )
    }

    private fun collectionTarget(role: String): AppleMusicHookTarget? =
        runtime.hookResolver.resolveClasses(AppleMusicHookPoint.COLLECTION_SURFACE_CLASSES)
            .firstOrNull { resolved ->
                resolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.COLLECTION_RUNTIME_ROLE
                ) == role
            }
            ?.target

    private fun reflectiveStringField(instance: Any, field: Field?): String? =
        runCatching { field?.get(instance)?.toString() }
            .getOrNull()
            ?.trim()
            ?.takeIf(String::isNotEmpty)

    private fun descendantTextViews(root: View): List<WeakReference<TextView>> {
        // The holder owns these views. Remember its structure and match the current bind's text.
        playlistRowTextViews[root]?.takeIf { cached ->
            cached.isNotEmpty() && cached.all { ref ->
                var view: View? = ref.get()
                while (view != null && view !== root) view = view.parent as? View
                view === root
            }
        }?.let { return it }
        val textViews = mutableListOf<WeakReference<TextView>>()
        val pending = ArrayDeque<View>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty() && visited < 64) {
            val view = pending.removeFirst()
            visited += 1
            if (view is TextView) textViews += WeakReference(view)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    view.getChildAt(index)?.let(pending::addLast)
                }
            }
        }
        playlistRowTextViews[root] = textViews
        return textViews
    }

    private fun findRenderedTextView(
        textViews: Collection<WeakReference<TextView>>,
        expected: String?,
        excluded: TextView? = null,
    ): TextView? {
        val normalized = expected?.trim().orEmpty()
        if (normalized.isEmpty()) return null
        return textViews.firstNotNullOfOrNull { ref ->
            ref.get()?.takeIf { view ->
                view !== excluded && (TextUtils.equals(view.text, normalized) || view.text?.toString()?.trim() == normalized)
            }
        }
    }

    private fun findContainingTextView(
        textViews: Collection<WeakReference<TextView>>,
        expectedPart: String?,
        excluded: TextView? = null,
    ): TextView? {
        val normalized = expectedPart?.trim().orEmpty()
        if (normalized.isEmpty()) return null
        return textViews.firstNotNullOfOrNull { ref ->
            ref.get()?.takeIf { view -> view !== excluded && view.text?.contains(normalized, ignoreCase = true) == true }
        }
    }
}

private fun collectionPageModelFields(type: Class<*>): Sequence<Field> =
    generateSequence(type) { it.superclass }.flatMap { it.declaredFields.asSequence() }

internal fun collectionPageRowEntity(model: Any, mediaEntityClass: Class<*>): Any? =
    collectionPageModelFields(model.javaClass)
        .firstOrNull { field -> mediaEntityClass.isAssignableFrom(field.type) }
        ?.let { field ->
            runCatching {
                field.isAccessible = true
                field.get(model)
            }.getOrNull()
        }

internal fun shouldUsePlaylistDirectRowRefresh(
    strategy: InAppLibraryControllerBuildStrategy,
    hasDirectPlaylistRow: Boolean,
): Boolean =
    strategy == InAppLibraryControllerBuildStrategy.PLAYLIST_FORCE_MODEL_BUILD &&
        hasDirectPlaylistRow

internal fun albumPageControllerAppliedAlias(
    appliedAlias: AppliedMetadataAlias,
    songArtistId: String?,
    albumArtistId: String?,
    albumArtist: String?,
): AppliedMetadataAlias {
    if (songArtistId == null || songArtistId != albumArtistId) return appliedAlias
    val targetArtist = albumArtist?.trim().orEmpty()
    if (targetArtist.isEmpty()) return appliedAlias
    val songArtistKey = AppleInternalCatalogResolver.normalizedArtistNameKey(
        appliedAlias.artist
    )
    val albumArtistKey = AppleInternalCatalogResolver.normalizedArtistNameKey(targetArtist)
    if (songArtistKey == albumArtistKey) return appliedAlias
    return appliedAlias.copy(artist = targetArtist)
}

internal fun metadataPageFinalBindingKind(
    albumHeader: Boolean,
    albumRow: Boolean,
    playlistRow: Boolean,
    artistTopSong: Boolean,
    artistHeader: Boolean,
): MetadataPageFinalBindingKind? = when {
    albumHeader -> MetadataPageFinalBindingKind.ALBUM_HEADER
    albumRow -> MetadataPageFinalBindingKind.ALBUM_ROW
    playlistRow -> MetadataPageFinalBindingKind.PLAYLIST_ROW
    artistTopSong -> MetadataPageFinalBindingKind.ARTIST_TOP_SONG
    artistHeader -> MetadataPageFinalBindingKind.ARTIST_HEADER
    else -> null
}
