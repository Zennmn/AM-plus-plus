package w9

import kotlin.coroutines.Continuation

/** Bytecode-derived 1614 query shape, including an unrelated old preferred-name method. */
@Suppress("UNUSED_PARAMETER")
class Q {
    fun F(path: String, parameters: Map<String, String>, continuation: Continuation<Any>): Any =
        "catalog-1614:$path:${parameters["l"]}"

    fun B(continuation: Continuation<Any>): Any = "other-request"
    companion object {
        @JvmStatic
        fun q0(parameters: Map<String, String>): LinkedHashMap<String, String> = LinkedHashMap(parameters)
    }
}
