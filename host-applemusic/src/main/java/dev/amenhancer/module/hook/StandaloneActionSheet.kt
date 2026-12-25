package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import dev.amenhancer.module.hook.ModernMethodHook.MethodHookParam
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** The native sheet builds its model and executors as a Fragment with a view lifecycle. */
internal class StandaloneActionSheet(
    loader: ClassLoader, names: JSONObject, private val main: Handler, paneType: Class<*>,
) : AutoCloseable {
    private val members = FragmentProfileMembers(loader, names, "standalonePlayer.actionSheet", inventory)
    private val scope = HookRegistrationScope()
    private val requestInCall = ThreadLocal<Request>()
    private var attaching: Any? = null
    private val show = members.method("show")
    private val dialog = show.declaringClass
    private val sheetType = members.field("executor").declaringClass
    private val getTheme = dialog.getMethod("getTheme")
    private val dismiss = dialog.getMethod("dismissAllowingStateLoss")
    private val isAdded = dialog.getMethod("isAdded")
    private val subscribe = members.method("subscribe")
    private val consumer = subscribe.parameterTypes[0]
    private val accept = consumer.getMethod("accept", Any::class.java)
    private val refreshResult = members.method("refreshResult")
    private val refreshPair = refreshResult.declaringClass to members.type(names.getString("refreshError"))
    private val containerPair = members.type(names.getString("containerResult")) to
        members.type(names.getString("containerError"))
    private val started = checkNotNull(members.method("maxLifecycle").parameterTypes[1].enumConstants)
        .single { (it as Enum<*>).name == "STARTED" }
    private val itemType = members.method("item").returnType
    private val getCollectionId = itemType.getMethod("getCollectionId")
    private val getContentType = itemType.getMethod("getContentType")
    private val getTitle = itemType.getMethod("getTitle")
    private val albumLabel = names.getJSONObject("resources").getString("albumLabel")
    private val buildMenu = members.method("buildMenu")
    private val menuOwnerType = buildMenu.parameterTypes[5]
    private val menuPane = menuOwnerType.methods.single { it.parameterCount == 0 && it.returnType == paneType }
    private val songPane = checkNotNull(paneType.enumConstants).single { (it as Enum<*>).name == "SONG" }
    private val sleepTimer = checkNotNull(members.field("icon").declaringClass.enumConstants)
        .single { (it as Enum<*>).name == "SLEEP_TIMER" }

    private fun call(role: String, receiver: Any, vararg args: Any?) = members.method(role).invoke(receiver, *args)
    private fun read(role: String, receiver: Any) = members.field(role).get(receiver)

    fun install() {
        try {
            for (method in listOf(members.method("refresh"), refreshResult, members.method("present"))) {
                ModernXposedRuntime.deoptimize(method)
            }
            hook(subscribe, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val request = requestInCall.get() ?: return
                    val success = checkNotNull(param.args[0])
                    val error = checkNotNull(param.args[1])
                    val pair = success.javaClass to error.javaClass
                    if (pair != refreshPair && pair != containerPair) return
                    param.args[0] = wrapConsumer(request, success)
                    param.args[1] = wrapConsumer(request, error)
                    param.extras["request"] = request
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val request = param.extras["request"] as Request? ?: return
                    if (param.throwable == null) request.subscriptions += checkNotNull(param.result)
                }
            })
            hook(show, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val request = requestInCall.get() ?: return
                    val fragment = param.thisObject ?: return
                    if (fragment.javaClass != sheetType || param.args[1] != "actionsheet" ||
                        read("owner", fragment) !== request.owner.get()) return
                    param.result = null
                    request.skipFocusClear = true
                    request.present(fragment, checkNotNull(param.args[0]))
                }
            })
            // The host clears Activity focus immediately after the intercepted show call.
            hook(Activity::class.java.getMethod("getCurrentFocus"), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val request = requestInCall.get() ?: return
                    if (request.skipFocusClear && param.thisObject === request.activity.get()) {
                        request.skipFocusClear = false
                        param.result = null
                    }
                }
            })
            hook(members.method("createView"), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val fragment = attaching ?: return
                    if (param.thisObject !== fragment) return
                    val inflater = param.args[0] as LayoutInflater
                    param.args[0] = inflater.cloneInContext(ContextThemeWrapper(inflater.context, getTheme.invoke(fragment) as Int))
                }
            })
            hook(buildMenu, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val fragment = attaching ?: return
                    val owner = read("owner", fragment) ?: return
                    if (param.args[5] !== owner) return
                    val source = param.result ?: return
                    runCatching { supplySleepTimer(source, owner, param.args) }
                        .onFailure { ModernXposedRuntime.log("Standalone ActionSheet sleep timer unavailable", it) }
                }
            })
            scope.activate()
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    private fun hook(method: Method, hook: ModernMethodHook) {
        check(ModernXposedRuntime.hookMethod(method, hook, scope, recordBuiltin = false))
    }

    private fun <T> withRequest(request: Request, block: () -> T): T {
        val previous = requestInCall.get()
        requestInCall.set(request)
        return try {
            block()
        } finally {
            request.skipFocusClear = false
            if (previous == null) requestInCall.remove() else requestInCall.set(previous)
        }
    }

    private fun wrapConsumer(request: Request, delegate: Any): Any =
        Proxy.newProxyInstance(consumer.classLoader, arrayOf(consumer)) { _, method, args ->
            try {
                if (method == accept) withRequest(request) { method.invoke(delegate, *args.orEmpty()) }
                else method.invoke(delegate, *args.orEmpty())
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }

    @Suppress("UNCHECKED_CAST")
    private fun supplySleepTimer(source: Any, owner: Any, args: Array<Any?>) {
        if (menuPane.invoke(owner) != null) return
        val actions = read("actions", source) as MutableList<Any>
        insertSleepTimer(actions, sleepTimer) {
            // The native song pane normally supplies this context before opening More.
            val songOwner = Proxy.newProxyInstance(menuOwnerType.classLoader, arrayOf(menuOwnerType)) { _, method, arguments ->
                if (method == menuPane) songPane else try {
                    method.invoke(owner, *arguments.orEmpty())
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
            }
            val songArgs = args.copyOf().apply { this[5] = songOwner }
            val songSource = checkNotNull(buildMenu.invoke(null, *songArgs))
            read("actions", songSource) as List<Any>
        }
    }

    private fun attach(fragment: Any, manager: Any) {
        // DialogFragment.onCreate normally infers a dialog from the absence of a container.
        val initialState = Bundle().apply {
            putBundle("savedInstanceState", Bundle().apply { putBoolean("android:showsDialog", false) })
        }
        call("initialState", fragment, members.constructor("savedState").newInstance(initialState))
        val transaction = members.constructor("transaction").newInstance(manager)
        members.field("reorderingAllowed").setBoolean(transaction, true)
        call("add", transaction, 0, fragment, "ampp_standalone_actionsheet", 1)
        // Native onResume adjusts a Dialog Window on tablets. STARTED keeps observers active.
        call("maxLifecycle", transaction, fragment, started)
        attaching = fragment
        try {
            call("commitNow", transaction)
        } finally {
            attaching = null
        }
    }

    private fun extract(fragment: Any, context: Context, items: MutableMap<Int, Any>): List<PlaybackMoreAction> {
        val model = checkNotNull(read("viewModel", fragment))
        val source = checkNotNull(call("dataSource", model))
        val actions = read("actions", source) as List<*>
        val count = call("count", source) as Int
        val headerCount = count - actions.size
        check(headerCount in 0..1)

        fun resource(name: String, type: String) = context.resources.getIdentifier(name, type, context.packageName)

        return buildList {
            if (headerCount == 1) {
                val header = checkNotNull(call("item", source, 0))
                val album = getCollectionId.invoke(header) as String?
                if (!album.isNullOrBlank() && album != "0" && (getContentType.invoke(header) as Int) in albumHeaderTypes) {
                    val label = resource(albumLabel, "string")
                    items[0] = header
                    add(PlaybackMoreAction(0, if (label != 0) context.getString(label) else null,
                        0, enabled = true, collapsesPlayer = true, isAlbum = true))
                }
            }
            actions.forEachIndexed { index, entry ->
                val action = entry as Enum<*>
                val position = index + headerCount
                val item = checkNotNull(call("item", source, position))
                items[position] = item
                add(PlaybackMoreAction(position, getTitle.invoke(item) as String,
                    members.field("icon").getInt(action), call("enabled", item) as Boolean,
                    action.name in navigationActions))
            }
        }
    }

    inner class Request(activity: Activity, owner: Any, onReady: (List<PlaybackMoreAction>?) -> Unit) : AutoCloseable {
        val activity = WeakReference(activity)
        val owner = WeakReference(owner)
        val subscriptions = mutableListOf<Any>()
        var skipFocusClear = false
        private var deliver: ((List<PlaybackMoreAction>?) -> Unit)? = onReady
        private var fragment: Any? = null
        private val items = mutableMapOf<Int, Any>()

        fun start(openNative: () -> Unit) = withRequest(this, openNative)

        fun present(sheet: Any, manager: Any) {
            if (deliver == null) return
            main.post {
                val ready = deliver ?: return@post
                deliver = null
                val host = activity.get()
                if (host == null || host.isFinishing || host.isDestroyed || call("stateSaved", manager) == true) {
                    ready(null)
                    return@post
                }
                fragment = sheet
                val rows = runCatching {
                    attach(sheet, manager)
                    extract(sheet, host, items)
                }.onFailure {
                    ModernXposedRuntime.log("Standalone ActionSheet could not prepare native menu", it)
                }.getOrNull()
                ready(rows)
            }
        }

        fun select(position: Int, anchor: View) {
            val sheet = checkNotNull(fragment)
            val executor = checkNotNull(read("executor", sheet))
            call("click", executor, position, anchor, items.getValue(position))
        }

        override fun close() {
            deliver = null
            items.clear()
            val sheet = fragment
            fragment = null
            try {
                subscriptions.forEach { call("cancelSubscription", it) }
            } finally {
                subscriptions.clear()
                if (sheet != null) {
                    // The Fragment's DESTROYED observer clears the executor's composite disposable.
                    try {
                        read("timerSubscription", sheet)?.let { call("cancelTimerSubscription", it) }
                    } finally {
                        if (isAdded.invoke(sheet) == true) dismiss.invoke(sheet)
                    }
                }
            }
        }
    }

    override fun close() = scope.close()

    private companion object {
        val albumHeaderTypes = setOf(1, 2, 14, 36)
        val navigationActions = setOf("SHOW_ARTIST", "VIEW_SONG_CREDITS", "CREATE_STATION", "OPEN_IN_CLASSICAL_ROOM")
        val inventory = FragmentMemberRequirements(
            methods = setOf("refresh", "refreshResult", "subscribe", "present", "show", "stateSaved", "initialState", "createView", "add", "maxLifecycle",
                "commitNow", "buildMenu", "dataSource", "count", "item", "click", "enabled", "cancelSubscription", "cancelTimerSubscription"),
            fields = setOf("owner", "viewModel", "executor", "actions", "icon", "reorderingAllowed", "timerSubscription"),
            constructors = setOf("transaction", "savedState"),
        )
    }
}

internal fun <T> insertSleepTimer(actions: MutableList<T>, timer: T, songActions: () -> List<T>) {
    if (timer in actions) return
    val native = songActions()
    val index = native.indexOf(timer)
    if (index < 0) return
    val next = native.drop(index + 1).firstOrNull(actions::contains)
    actions.add(next?.let(actions::indexOf) ?: actions.size, timer)
}
