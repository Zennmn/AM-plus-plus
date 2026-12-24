package dev.amenhancer.module.hook

import android.app.Activity
import android.view.View
import dev.amenhancer.module.hook.PlaybackTitleDestination.*
import java.lang.reflect.Method
import org.json.JSONObject

/** Null delegates to the native builder, including the Movie and Show branches. */
internal fun titleNavigationDestinations(
    contentType: Int,
    artistId: String?,
    albumId: String?,
    playlist: Boolean,
    playlistId: String?,
): List<PlaybackTitleDestination>? {
    if (contentType == 30 || contentType == 27) return null
    // Native music videos return early when there is no collection, source ID or artist ID.
    if (contentType == 2 && albumId == null && playlistId == null && artistId == null) return emptyList()
    return buildList {
        if (artistId != null && artistId != "0") add(Artist)
        if (albumId != null && albumId != "0") add(Album)
        if (playlist) add(Playlist)
    }
}

internal fun titleNavigationAfterCollapse(stillCurrent: () -> Boolean, route: Runnable) = Runnable {
    if (stillCurrent()) route.run()
}

internal class StandaloneTitleNavigation(loader: ClassLoader, names: JSONObject, private val itemQueueId: Method) {
    private val members = FragmentProfileMembers(loader, names, "standalonePlayer.titleNavigation",
        FragmentMemberRequirements(methods = setOf("open"), fields = setOf("pendingAction")))
    private val open = members.method("open")
    private val pendingAction = members.field("pendingAction")
    private val itemType = open.parameterTypes[0]
    private val containerType = open.parameterTypes[1]
    private val direct = names.optJSONObject("direct")?.let { contract ->
        runCatching { Direct(loader, contract, itemType, containerType, open.declaringClass) }
            .onFailure { ModernXposedRuntime.log("Standalone title menu route unavailable", it) }
            .getOrNull()
    }

    fun canOpen(queueId: Long, actions: Any?, item: Any?, container: Any?) =
        open.declaringClass.isInstance(actions) && itemType.isInstance(item) &&
            containerType.isInstance(container) && itemQueueId.invoke(item) == queueId

    fun open(queueId: Long, actions: Any, item: Any?, container: Any?, artistId: String?, activity: Activity, anchor: View) {
        if (canOpen(queueId, actions, item, container)) open.invoke(actions, item, container, artistId, activity, anchor)
    }

    /** Transfer the native action before its collapsed callback can consume the field. */
    fun takePending(actions: Any): Runnable? {
        val pending = pendingAction.get(actions) as Runnable? ?: return null
        pendingAction.set(actions, null)
        return pending
    }

    fun menu(
        actions: Any, item: Any, container: Any, artistId: String?, anchor: View, onSelect: (Runnable) -> Unit,
    ): List<PlaybackTitleAction>? {
        val route = direct ?: return null
        return runCatching { route.menu(actions, item, container, artistId, anchor, onSelect) }
            .onFailure { ModernXposedRuntime.log("Standalone title menu candidates unavailable", it) }
            .getOrNull()
    }

    private class Direct(
        loader: ClassLoader, contract: JSONObject, playbackItem: Class<*>, itemView: Class<*>, actions: Class<*>,
    ) {
        private val members = FragmentProfileMembers(loader, contract, "standalonePlayer.titleNavigation.direct",
            FragmentMemberRequirements(methods = setOf("route"), constructors = setOf("artist", "album", "playlist")))
        private val route = members.method("route").apply {
            check(declaringClass.isAssignableFrom(actions) && parameterTypes.size == 4 &&
                parameterTypes[0] == itemView && parameterTypes[1] == View::class.java &&
                parameterTypes[2] == Int::class.javaPrimitiveType && !parameterTypes[3].isPrimitive &&
                returnType == Void.TYPE)
        }
        private val base = members.type("com.apple.android.music.model.BaseContentItem")
        private val artist = members.constructor("artist")
        private val album = members.constructor("album")
        private val playlist = members.constructor("playlist")
        private val getType = itemView.getMethod("getContentType")
        private val getId = itemView.getMethod("getId")
        private val getTitle = itemView.getMethod("getTitle")
        private val getArtwork = itemView.getMethod("getArtworkToken")
        private val getPersistentId = itemView.getMethod("getPersistentId")
        private val getCollectionId = itemView.getMethod("getCollectionId")
        private val inLibrary = itemView.getMethod("isInLibrary")
        private val getArtistName = playbackItem.getMethod("getArtistName")
        private val getAlbumName = playbackItem.getMethod("getCollectionName")
        private val setId = base.getMethod("setId", String::class.java)
        private val setArtistId = base.getMethod("setArtistId", String::class.java)
        private val setTitle = base.getMethod("setTitle", String::class.java)
        private val setArtwork = base.getMethod("setArtworkToken", String::class.java)
        private val setPersistentId = base.getMethod("setPersistentId", Long::class.javaPrimitiveType)
        private val setInLibrary = base.getMethod("setInLibrary", Boolean::class.javaPrimitiveType)

        init {
            check(itemView.isAssignableFrom(playbackItem) && itemView.isAssignableFrom(base) &&
                listOf(artist, album, playlist).all {
                    base.isAssignableFrom(it.declaringClass) && it.parameterCount == 0
                })
        }

        fun menu(
            actions: Any, item: Any, container: Any, artistId: String?, anchor: View, onSelect: (Runnable) -> Unit,
        ): List<PlaybackTitleAction>? {
            val contentType = getType.invoke(item) as Int
            val fromPlaylist = getType.invoke(container) == 4
            val albumId = getCollectionId.invoke(item) as String?
            val playlistId = if (fromPlaylist) getId.invoke(container) as String? else null
            val destinations = titleNavigationDestinations(contentType, artistId, albumId, fromPlaylist, playlistId)
                ?: return null
            // The native single-item runnable also preserves any earlier action in the pending field.
            if (destinations.size == 1) return null
            return destinations.mapIndexed { position, destination ->
                val (model, subtitle) = when (destination) {
                    Artist -> artist.newInstance().let { model ->
                        setArtistId.invoke(model, artistId)
                        setId.invoke(model, artistId)
                        model to (getArtistName.invoke(item) as String?)
                    }
                    Album -> album.newInstance().let { model ->
                        setId.invoke(model, albumId)
                        setInLibrary.invoke(model, inLibrary.invoke(item))
                        model to (getAlbumName.invoke(item) as String?)
                    }
                    Playlist -> playlist.newInstance().let { model ->
                        val persistentId = getPersistentId.invoke(container) as Long
                        setId.invoke(model, playlistId)
                        setInLibrary.invoke(model, persistentId != 0L)
                        setPersistentId.invoke(model, persistentId)
                        setArtwork.invoke(model, getArtwork.invoke(container))
                        model to (getTitle.invoke(container) as String?)
                    }
                }
                setTitle.invoke(model, subtitle)
                PlaybackTitleAction(destination, subtitle) {
                    onSelect(Runnable { route.invoke(actions, model, anchor, position, null) })
                }
            }
        }
    }
}
