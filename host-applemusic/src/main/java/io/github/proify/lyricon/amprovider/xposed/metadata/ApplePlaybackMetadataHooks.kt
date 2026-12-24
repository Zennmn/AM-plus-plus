package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleMusicRuntimeMember.*

internal data class PlaybackMetadataCallbacks(
    val metadata: ResolvedAppleMusicHookMethod,
    val index: ResolvedAppleMusicHookMethod,
    val state: ResolvedAppleMusicHookMethod,
)

/** Resolve the three local-player callbacks before registering any of them. */
internal fun resolvePlaybackMetadataCallbacks(resolver: AppleMusicHookResolver): PlaybackMetadataCallbacks {
    val metadata = resolver.resolveMethod(AppleMusicHookPoint.LOCAL_MEDIA_PLAYER_METADATA_UPDATED)
    val index = resolver.resolveMethod(AppleMusicHookPoint.LOCAL_MEDIA_PLAYER_INDEX_CHANGED)
    val state = resolver.resolveMethod(AppleMusicHookPoint.LOCAL_MEDIA_PLAYER_CONTROLLER_STATE)
    for (member in listOf(PLAYBACK_PLAYER_CURRENT_ITEM_METHOD, PLAYBACK_QUEUE_ITEM_ITEM_METHOD,
        PLAYBACK_QUEUE_ITEM_ID_METHOD, PLAYBACK_MEDIA_ITEM_SUBSCRIPTION_STORE_ID_METHOD, PLAYBACK_MEDIA_ITEM_TYPE_METHOD,
        PLAYBACK_MEDIA_ITEM_TITLE_METHOD, PLAYBACK_MEDIA_ITEM_ARTIST_NAME_METHOD, PLAYBACK_MEDIA_ITEM_GENRE_NAME_METHOD,
        PLAYBACK_MEDIA_ITEM_DURATION_METHOD)) state.target.runtimeMemberName(member)
    return PlaybackMetadataCallbacks(metadata, index, state)
}

internal class ApplePlaybackMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val metadataCoordinator: ApplePlaybackMetadataCoordinator,
) {
    fun installHooks() {
        val callbacks = resolvePlaybackMetadataCallbacks(runtime.hookResolver)
        metadataCoordinator.attach(callbacks.state.target)
        runtime.hookRegistrar.installHook(callbacks.metadata.method, after = { chain, _ ->
            chain.args.firstOrNull()?.let { metadataCoordinator.onPlayerCallback(it, false, chain.args.getOrNull(1)) }
        })
        runtime.hookRegistrar.installHook(callbacks.index.method, after = { chain, _ ->
            chain.args.firstOrNull()?.let { metadataCoordinator.onPlayerCallback(it, true) }
        })
        runtime.hookRegistrar.installHook(callbacks.state.method, after = { chain, _ ->
            chain.args.firstOrNull()?.let { metadataCoordinator.onPlayerCallback(it, false) }
        })
    }
}
