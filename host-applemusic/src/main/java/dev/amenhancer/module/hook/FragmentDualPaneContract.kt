package dev.amenhancer.module.hook

import android.content.Context
import android.view.View
import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import java.lang.reflect.Modifier

/** One verified profile owns all the native seams used by the tablet coordinator and session. */
internal class FragmentDualPaneContract(val profile: AppleMusicHostProfile, private val members: FragmentProfileMembers,
    val songLayout: FragmentTabletSongLayoutContract?) {
    private val names = profile.document.getJSONObject("fragmentDualPane")
    val hostBottomDividerResource = names.getJSONObject("resources").getString("hostBottomDivider")
    private fun type(role: String) = members.type(names.getJSONObject("classes").getString(role))
    val controller = type("controller")
    val lyrics = type("lyrics")
    val state = type("state")
    private val manager = type("manager")
    private val transaction = type("transaction")
    val states: Map<String, Any> = checkNotNull(state.enumConstants).associateBy { (it as Enum<*>).name }
    val transactionConstructor = members.constructor("transaction")

    val initialize = members.method("initialize")
    val createView = members.method("createView")
    val selectPane = members.method("selectPane")
    val resume = members.method("resume")
    val destroyView = members.method("destroyView")
    val paneViewCreated = members.method("paneViewCreated")
    val context = members.method("context")
    val parent = members.method("parent")
    val fragmentId = members.method("fragmentId")
    val childManager = members.method("childManager")
    val fragmentAccessor = members.method("fragmentAccessor")
    val tagAccessor = members.method("tagAccessor")
    val stateSaved = members.method("stateSaved")
    val findFragment = members.method("findFragment")
    val replace = members.method("replace")
    val show = members.method("show")
    val remove = members.method("remove")
    val onCommit = members.method("onCommit")
    val commit = members.method("commit")
    val refresh = members.method("refresh")
    val lyricsVisibility = members.method("lyricsVisibility")
    val setPane = members.method("setPane")
    val coverFrame = members.method("coverFrame")
    val resetCover = members.method("resetCover")
    private val nativeCover = members.method("nativeCover")
    private val nativeCoverStatic = Modifier.isStatic(nativeCover.modifiers)
    val expandedSheetTop = members.method("expandedSheetTop")
    val executeBinding = members.method("executeBinding")
    val bindingRoot = members.field("bindingRoot")
    val callbackOwner = members.field("callbackOwner")
    val pane = members.field("pane")
    val entering = members.field("entering")
    val transitioning = members.field("transitioning")
    val paneLiveData = members.field("paneLiveData")
    val callback = members.field("callback")
    val behavior = members.field("behavior")
    val behaviorState = members.field("behaviorState")
    private val currentItem = members.field("currentItem")
    private val supportsLyrics = members.method("supportsLyrics")
    private val online = members.method("online")
    private val offlineLyrics = members.method("offlineLyrics")

    init {
        check(profile.family == "fragment-content")
        check(hostBottomDividerResource.isNotBlank()) { "fragmentDualPane.resources.hostBottomDivider missing" }
        check(state.isEnum && states.keys.containsAll(listOf("SONG", "LYRICS", "QUEUE")))
        check(transactionConstructor.declaringClass == transaction && transactionConstructor.parameterTypes.contentEquals(arrayOf(manager)))
        check(callback.type == coverFrame.declaringClass && callbackOwner.type == controller)
        check(behavior.type == behaviorState.declaringClass && pane.type == state)
        check(nativeCover.returnType == View::class.java && nativeCover.declaringClass == controller)
        check(if (nativeCoverStatic) nativeCover.parameterTypes.contentEquals(arrayOf(controller))
            else nativeCover.parameterCount == 0)
        check(executeBinding.declaringClass == bindingRoot.declaringClass && bindingRoot.type == View::class.java)
        check(executeBinding.parameterTypes.isEmpty() && executeBinding.returnType == Void.TYPE)
    }

    fun nativeCover(controller: Any): View? = (if (nativeCoverStatic) nativeCover.invoke(null, controller)
        else nativeCover.invoke(controller)) as? View

    fun playbackItem(controller: Any): Any? = currentItem.get(controller)

    fun lyricsAvailability(controller: Any, context: Context, directLyricsReady: (Any) -> Boolean) = FragmentTabletLyricsAvailability(
        { playbackItem(controller)?.takeIf(offlineLyrics.declaringClass::isInstance) },
        { supportsLyrics.invoke(null, it) == true },
        { online.invoke(null, context) == true },
        { offlineLyrics.invoke(it) == true },
        directLyricsReady,
    )
}

/** Private binding and RecyclerView fields are version-owned too, including listener cleanup. */
internal class FragmentLyricsRuntimeContract(profile: AppleMusicHostProfile, private val members: FragmentProfileMembers) {
    private val names = profile.document.getJSONObject("fragmentLyricsRuntime")
    val binding = members.type(names.getString("bindingClass"))
    val auxiliary = names.optJSONArray("auxiliaryFields")?.let { a ->
        List(a.length()) { members.field(a.getString(it)) }
    }.orEmpty()
    val listener by lazy { members.type(names.getString("listenerClass")) }
    val registerListener by lazy { members.method("registerListener") }
    val listenerList by lazy { members.field("listenerList") }
    val attachMethod by lazy { names.getString("attachMethod") }
    val detachMethod by lazy { names.getString("detachMethod") }
    val refresh = members.method("refresh")
    val metrics = members.method("metrics")
    val chrome = members.method("chrome")
    val controls = members.method("controls")
    val createView = members.method("createView")
    val resume = members.method("resume")
    val destroyView = members.method("destroyView")
    val getView = members.method("getView")
    val fragmentId = members.method("fragmentId")
    val bindingField = members.field("binding")
    /** Declared only for builds whose new adapters retain an obsolete installation guard. */
    val installedPointer = names.getJSONObject("fields").takeIf { it.has("installedPointer") }
        ?.let { members.field("installedPointer") }
    val container = members.field("container")
    val recycler = members.field("recycler")
    val gradients = members.field("gradients")
    val synchronizedMetrics = listOf(members.field("syncFirst"), members.field("syncSecond"))
    val metricOffset by lazy { members.field("metricOffset") }
    val metricStart by lazy { members.field("metricStart") }
    val metricEnd = members.field("metricEnd")

    init {
        check(bindingField.type == binding)
        installedPointer?.let { field ->
            val pointerClass = profile.document.getJSONObject("indexed").getJSONObject("classes").getString("SONG_INFO_PTR")
            check(field.declaringClass == createView.declaringClass && field.type == members.type(pointerClass) &&
                !Modifier.isFinal(field.modifiers)) { "Invalid lyrics view installation pointer: $field" }
        }
        listOf(container, recycler, gradients).forEach { check(it.declaringClass == binding) }
        auxiliary.forEach { check(it.declaringClass == binding) }
        synchronizedMetrics.forEach { check(it.type == metricEnd.declaringClass) }
        check(metricEnd.type == Int::class.javaPrimitiveType)
        if (profile.usesLegacyLyrics) {
            check(listener.isInterface && registerListener.parameterTypes.contentEquals(arrayOf(listener)))
            listOf(metricOffset, metricStart).forEach { check(it.type == Int::class.javaPrimitiveType && it.declaringClass == metricEnd.declaringClass) }
            check(registerListener.declaringClass.isAssignableFrom(recycler.type) && listenerList.declaringClass.isAssignableFrom(recycler.type))
            listOf("listenerAttach" to attachMethod, "listenerDetach" to detachMethod).forEach { (role, name) ->
                val method = members.method(role)
                check(method.declaringClass == listener && method.name == name &&
                    method.parameterTypes.contentEquals(arrayOf(View::class.java)) && method.returnType == Void.TYPE)
            }
        }
    }
}
