package dev.amenhancer.module.hook.tabletmedia

import android.os.Looper
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import java.lang.reflect.Modifier

/** Resolve once per profile. Only the current main player supplies the browser and the mode block. */
internal class TabletPlaybackModes(
    private val loader: ClassLoader,
    profile: AppleMusicHostProfile,
    private val player: () -> Any?,
) {
    data class State(val shuffle: Boolean? = null, val repeat: Int? = null,
        val canShuffle: Boolean = false, val canRepeat: Boolean = false)
    private val indexed = profile.document.getJSONObject("indexed")
    private fun type(name: String): Class<*> = when (name) {
        "void" -> Void.TYPE; "boolean" -> java.lang.Boolean.TYPE; "int" -> Integer.TYPE
        else -> loader.loadClass(name)
    }
    private fun method(key: String) = indexed.getJSONObject("methodContracts").getJSONObject("tablet-playback-$key").let { c ->
        val p = c.getJSONArray("parameters")
        type(c.getString("owner")).getDeclaredMethod(c.getString("name"),
            *Array(p.length()) { type(p.getString(it)) }).apply {
            check(returnType == type(c.getString("returns")) && Modifier.isStatic(modifiers) == c.getBoolean("static"))
            isAccessible = true
        }
    }
    private fun field(key: String) = indexed.getJSONObject("fieldContracts").getJSONObject("tablet-playback-$key").let { c ->
        type(c.getString("owner")).getDeclaredField(c.getString("name")).apply {
            check(type == type(c.getString("type"))); isAccessible = true
        }
    }
    private val browser = method("media-browser")
    private val shuffle = method("get-shuffle")
    private val repeat = method("get-repeat")
    private val setShuffle = method("set-shuffle")
    private val setRepeat = method("set-repeat")
    private val available = method("command-available")
    private val looper = method("application-looper")
    private val connected = method("backend-connected")
    private val backend = field("controller-backend")
    private val model = field("main-state")
    private val blocked = field("mode-blocked")

    fun connectedBrowser(): Any? {
        val target = browser.invoke(player() ?: return null) ?: return null
        if (looper.invoke(target) !== Looper.myLooper()) return null
        val connection = backend.get(target) ?: return null
        return target.takeIf { connected.invoke(connection) == true }
    }

    fun backend(target: Any): Any = checkNotNull(backend.get(target))
    fun command(target: Any, id: Int) = available.invoke(target, id) == true

    fun state(): State = runCatching { connectedBrowser()?.let(::state) ?: State() }.getOrDefault(State())

    fun state(target: Any): State {
        val state = player()?.let(model::get)
        val canChange = state != null && !blocked.getBoolean(state)
        val repeatValue = (repeat.invoke(target) as Int).takeIf { it in 0..2 }
        return State(shuffle.invoke(target) as Boolean, repeatValue,
            canChange && command(target, 14),
            canChange && repeatValue != null && command(target, 15))
    }

    fun toggleShuffle() {
        val target = connectedBrowser() ?: return
        val state = state(target)
        if (state.canShuffle) setShuffle.invoke(target, !checkNotNull(state.shuffle))
    }
    fun cycleRepeat() {
        val target = connectedBrowser() ?: return
        val state = state(target)
        if (state.canRepeat) setRepeat.invoke(target, when (state.repeat) { 0 -> 2; 2 -> 1; else -> 0 })
    }
}
