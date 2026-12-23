package dev.amenhancer.module.hook

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import org.json.JSONObject

/** Exact native settings contract from the current production profile. */
internal data class FragmentSettingsContract(
    val fragmentClass: String,
    val mainActivity: String,
    val viewModelClass: String,
    val viewModelMethod: String,
    val preferenceItemsMethod: String,
    val dataCategoryMethod: String,
    val composeMethod: String,
    val categoryClass: String,
    val actionClass: String,
    val artworkClass: String,
    val callbackClass: String,
    val unitClass: String,
    val unitField: String,
    val categoryItemsField: String,
    val actionCallbackField: String,
    val members: JSONObject,
) {
    private fun profiledMethod(loader: ClassLoader, role: String): Method {
        require(members.getInt("contractVersion") == 1) { "Unsupported native settings member contract" }
        return FragmentProfileMembers(loader, members, "settings.members",
            FragmentMemberRequirements(methods = setOf("preferenceItems", "compose"))).method(role)
    }

    fun preferenceItemsMethod(loader: ClassLoader): Method =
        profiledMethod(loader, "preferenceItems").apply {
            require(declaringClass == loader.loadClass(viewModelClass) &&
                name == preferenceItemsMethod && !Modifier.isStatic(modifiers) && returnType == List::class.java)
        }

    fun composeMethod(loader: ClassLoader): Method =
        profiledMethod(loader, "compose").apply {
            require(declaringClass == loader.loadClass(fragmentClass) && name == composeMethod &&
                !Modifier.isStatic(modifiers) && returnType == Void.TYPE)
            isAccessible = true
        }

    fun dataCategoryMethod(loader: ClassLoader): Method =
        loader.loadClass(viewModelClass).getDeclaredMethod(dataCategoryMethod, loader.loadClass(callbackClass)).apply {
            require(!Modifier.isStatic(modifiers) && returnType == loader.loadClass(categoryClass))
            isAccessible = true
        }

    /** Require the central profile to attest the exact native row builder, not merely a method name. */
    fun verifyDataCategoryProfile(loader: ClassLoader, profile: JSONObject, method: Method) {
        val contract = profile.getJSONObject("indexed").getJSONObject("methodContracts")
            .getJSONObject("settings-data-category-build")
        require(method.declaringClass == loader.loadClass(contract.getString("owner")))
        require(method.name == contract.getString("name"))
        require(method.returnType == loader.loadClass(contract.getString("returns")))
        require(Modifier.isStatic(method.modifiers) == contract.getBoolean("static"))
        val parameters = contract.getJSONArray("parameters")
        require(parameters.length() == 1 && method.parameterTypes.contentEquals(
            arrayOf(loader.loadClass(parameters.getString(0))),
        ))
    }

    companion object {
        fun from(names: JSONObject): FragmentSettingsContract {
            fun name(key: String) = names.getString(key).also {
                require(it.isNotBlank()) { "Missing native settings contract: $key" }
            }
            return FragmentSettingsContract(
                fragmentClass = name("fragmentClass"),
                mainActivity = name("mainActivity"),
                viewModelClass = name("viewModelClass"),
                viewModelMethod = name("viewModelMethod"),
                preferenceItemsMethod = name("preferenceItemsMethod"),
                dataCategoryMethod = name("dataCategoryMethod"),
                composeMethod = name("composeMethod"),
                categoryClass = name("categoryClass"),
                actionClass = name("actionClass"),
                artworkClass = name("artworkClass"),
                callbackClass = name("callbackClass"),
                unitClass = name("unitClass"),
                unitField = name("unitField"),
                categoryItemsField = name("categoryItemsField"),
                actionCallbackField = name("actionCallbackField"),
                members = names.getJSONObject("members"),
            )
        }
    }
}

/** No module Kotlin function or Unit object crosses the host's class-loader boundary. */
internal class FragmentSettingsModels private constructor(
    private val loader: ClassLoader,
    private val categoryConstructor: Constructor<*>,
    private val actionConstructor: Constructor<*>,
    private val callbackClass: Class<*>,
    private val unit: Any,
    private val categoryItems: Field,
    private val actionCallback: Field,
) {
    fun createCategory(onOpen: () -> Unit): Any {
        val callback = Proxy.newProxyInstance(loader, arrayOf(callbackClass), EntryCallback(unit, onOpen))
        // This is the same optimized constructor and default mask as native navigation rows.
        val action = actionConstructor.newInstance("AM++", null, false, null, null, callback, 0x17a)
        return categoryConstructor.newInstance(null, listOf(action), null, 0x3b)
    }

    fun prependUnique(original: Any?, category: Any): Any? {
        val items = original as? List<*> ?: return original
        // The host returns an empty list while preferencesStateFlow is null.
        // Keep that not-ready result native; add the entry when settings are populated.
        if (items.isEmpty()) return original
        // Never mutate Apple's list.
        return ArrayList<Any?>(items.size + 1).apply {
            add(category)
            items.filterNot(::isModuleCategory).forEach(::add)
        }
    }

    internal fun isModuleCategory(value: Any?): Boolean {
        if (!categoryItems.declaringClass.isInstance(value)) return false
        val rows = categoryItems.get(value) as? List<*> ?: return false
        return rows.size == 1 && rows.single()?.let { row ->
            if (!actionCallback.declaringClass.isInstance(row)) return@let false
            val callback = actionCallback.get(row) ?: return@let false
            Proxy.isProxyClass(callback.javaClass) && Proxy.getInvocationHandler(callback) is EntryCallback
        } == true
    }

    private class EntryCallback(private val unit: Any, private val onOpen: () -> Unit) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when {
            method.name == "invoke" && method.parameterCount == 0 -> {
                // A UI failure must not escape into the host Compose click dispatcher.
                runCatching(onOpen)
                unit
            }
            method.name == "equals" && method.parameterCount == 1 -> proxy === args?.getOrNull(0)
            method.name == "hashCode" && method.parameterCount == 0 -> System.identityHashCode(proxy)
            method.name == "toString" && method.parameterCount == 0 -> "ampp_embedded_settings_preference"
            else -> throw UnsupportedOperationException(method.toGenericString())
        }
    }

    companion object {
        fun resolve(loader: ClassLoader, names: FragmentSettingsContract): FragmentSettingsModels {
            val category = loader.loadClass(names.categoryClass)
            val action = loader.loadClass(names.actionClass)
            val callback = loader.loadClass(names.callbackClass)
            require(callback.isInterface)
            require(callback.getMethod("invoke").returnType == Any::class.java)
            val unitClass = loader.loadClass(names.unitClass)
            val unitField = unitClass.getDeclaredField(names.unitField).apply { isAccessible = true }
            require(Modifier.isStatic(unitField.modifiers) && unitField.type == unitClass)
            val categoryItems = category.getDeclaredField(names.categoryItemsField).apply { isAccessible = true }
            val actionCallback = action.getDeclaredField(names.actionCallbackField).apply { isAccessible = true }
            require(categoryItems.type == List::class.java && actionCallback.type == callback)
            return FragmentSettingsModels(
                loader,
                category.getDeclaredConstructor(String::class.java, List::class.java, CharSequence::class.java, Integer.TYPE),
                action.getDeclaredConstructor(
                    String::class.java, String::class.java, java.lang.Boolean.TYPE, String::class.java,
                    loader.loadClass(names.artworkClass), callback, Integer.TYPE,
                ),
                callback, checkNotNull(unitField.get(null)), categoryItems, actionCallback,
            )
        }
    }
}

/** A view generation owns one stable row. Destroying it revokes all of its retained callbacks. */
internal class FragmentSettingsSessions(
    private val models: FragmentSettingsModels,
    private val onOpen: (Any) -> Unit,
) {
    private class Session(fragment: Any, viewModel: Any) {
        val fragment = WeakReference(fragment)
        val viewModel = WeakReference(viewModel)
        var active = true
        var category: Any? = null
    }
    private val fragments = WeakHashMap<Any, Session>()
    private val viewModels = WeakHashMap<Any, Session>()

    @Synchronized
    fun bind(fragment: Any, viewModel: Any): Boolean {
        val old = fragments[fragment]
        if (old?.active == true && old.viewModel.get() === viewModel) return true
        unbind(fragment)
        viewModels[viewModel]?.let { previous ->
            previous.active = false
            previous.fragment.get()?.let { if (fragments[it] === previous) fragments.remove(it) }
        }
        val session = Session(fragment, viewModel)
        session.category = models.createCategory {
            val current = synchronized(this) {
                session.fragment.get()?.takeIf { session.active && fragments[it] === session }
            }
            if (current != null) onOpen(current)
        }
        fragments[fragment] = session
        viewModels[viewModel] = session
        return true
    }

    @Synchronized
    fun unbind(fragment: Any) {
        val session = fragments.remove(fragment) ?: return
        session.active = false
        session.viewModel.get()?.let { if (viewModels[it] === session) viewModels.remove(it) }
    }

    @Synchronized
    fun transform(viewModel: Any, original: Any?): Any? {
        val session = viewModels[viewModel] ?: return original
        if (!session.active || session.fragment.get() == null) return original
        return models.prependUnique(original, checkNotNull(session.category))
    }

    @Synchronized
    fun clear() {
        fragments.values.forEach { it.active = false }
        fragments.clear()
        viewModels.clear()
    }
}
