package dev.amenhancer.module.hook

import java.lang.reflect.Field
import java.lang.reflect.Method

/** Reads a live Apple Music SongInfo pointer through its JavaCPP wrapper. */
internal class TtmlNativeParser private constructor(
    private val ptrClass: Class<*>,
    private val nativeClass: Class<*>,
    private val aliveCheck: (Any) -> Boolean,
) {
    private val ptrGet: Method = ptrClass.getMethod("get")
    private val sectionsMethod: Method = nativeClass.getMethod("getSections")
    private val sectionsSizeMethod: Method = sectionsMethod.returnType.getMethod("size")
    private val adamIdGet: Method = nativeClass.getMethod("getAdamId")

    /** True while the JavaCPP wrapper still owns a native address. */
    fun isAlive(ptr: Any?): Boolean = runCatching {
        ptr != null && ptrClass.isInstance(ptr) && aliveCheck(ptr)
    }.getOrDefault(false)

    /** True when the pointer is alive and holds at least one section. */
    fun isValid(ptr: Any?): Boolean = runCatching {
        if (!isAlive(ptr)) return@runCatching false
        val native = ptrGet.invoke(ptr) ?: return@runCatching false
        if (!nativeClass.isInstance(native)) return@runCatching false
        val sections = sectionsMethod.invoke(native) ?: return@runCatching false
        val size = sectionsSizeMethod.invoke(sections) as? Number ?: return@runCatching false
        size.toLong() > 0L
    }.getOrDefault(false)

    /** The SongInfo's Adam ID, or `null` when unavailable or deallocated. */
    fun adamIdOf(ptr: Any): Long? = runCatching {
        if (!isAlive(ptr)) return@runCatching null
        val native = ptrGet.invoke(ptr) ?: return@runCatching null
        (adamIdGet.invoke(native) as? Number)?.toLong()
    }.getOrNull()

    companion object {
        private const val JAVACPP_POINTER_NAME = "org.bytedeco.javacpp.Pointer"

        /**
         * Builds the wrapper, resolving the JavaCPP liveness surface up
     * front. Returns `null` when the method or liveness surface is unavailable
     * so the caller can report a targeted degraded state instead of risking a
     * released native pointer.
         */
        fun create(
            ptrClass: Class<*>,
            nativeClass: Class<*>,
        ): TtmlNativeParser? = runCatching {
            val pointerBase = generateSequence(ptrClass as Class<*>) { type -> type.superclass }
                .firstOrNull { type -> type.name == JAVACPP_POINTER_NAME }
            val addressField: Field? = pointerBase
                ?.getDeclaredField("address")
                ?.apply { isAccessible = true }
            val isNullMethod: Method? = pointerBase?.let { type ->
                runCatching { type.getMethod("isNull", type) }.getOrNull()
            }
            val aliveCheck: (Any) -> Boolean = when {
                addressField != null -> { ptr -> addressField.getLong(ptr) != 0L }
                isNullMethod != null -> { ptr ->
                    !((isNullMethod.invoke(null, ptr) as? Boolean) ?: false)
                }
                else -> return@runCatching null
            }
            TtmlNativeParser(
                ptrClass = ptrClass,
                nativeClass = nativeClass,
                aliveCheck = aliveCheck,
            )
        }.getOrNull()
    }
}
