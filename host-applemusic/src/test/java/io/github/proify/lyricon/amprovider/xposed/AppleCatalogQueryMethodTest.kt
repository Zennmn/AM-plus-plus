package io.github.proify.lyricon.amprovider.xposed

import kotlin.coroutines.Continuation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

@Suppress("UNUSED_PARAMETER")
class AppleCatalogQueryMethodTest {
    open class Author {
        fun B(path: String, parameters: Map<String, String>, continuation: Continuation<Any>): Any = "B"
        fun x(path: String, parameters: Map<String, String>, continuation: Continuation<Any>): Any = "x"
    }

    class Inherited : Author()

    class Unknown {
        fun x(path: String, parameters: Map<String, String>, continuation: Continuation<Any>): Any = "x"
    }

    class WrongParameters {
        fun B(path: String, parameters: Map<String, String>, continuation: Any): Any = "B"
    }

    class WrongReturn {
        fun B(path: String, parameters: Map<String, String>, continuation: Continuation<Any>): String = "B"
    }

    class WrongStatic {
        companion object {
            @JvmStatic
            fun B(path: String, parameters: Map<String, String>, continuation: Continuation<Any>): Any = "B"
        }
    }

    class Ambiguous {
        fun B(path: String, parameters: Map<String, String>, continuation: Continuation<Any>): Any = "map"
        fun B(path: String, parameters: HashMap<String, String>, continuation: Continuation<Any>): Any = "hash"
    }

    @Test
    fun `preferred mapping wins and superclass lookup is retained`() {
        assertEquals("B", AppleCatalogQueryMethod.resolve(Author::class.java, "B").name)
        assertEquals(
            Author::class.java,
            AppleCatalogQueryMethod.resolve(Inherited::class.java, "B").declaringClass,
        )
    }

    @Test
    fun `1614 exact query invokes F with its request locale and never guesses the old name`() {
        val method = AppleCatalogQueryMethod.resolve(w9.Q::class.java, "F")
        assertEquals("F", method.name)
        assertEquals(
            "catalog-1614:songs:ja-JP",
            method.invoke(w9.Q(), "songs", mapOf("l" to "ja-JP"), object : Continuation<Any> {
                override val context = kotlin.coroutines.EmptyCoroutineContext
                override fun resumeWith(result: Result<Any>) = Unit
            }),
        )
        assertEquals("F", AppleCatalogQueryMethod.resolve(w9.Q::class.java, "B").name)
    }

    @Test
    fun `unknown classes names invalid signatures and ambiguity fail closed`() {
        listOf(Unknown::class.java, WrongParameters::class.java, WrongReturn::class.java,
            WrongStatic::class.java, Ambiguous::class.java).forEach { clazz ->
            assertThrows(NoSuchMethodException::class.java) {
                AppleCatalogQueryMethod.resolve(clazz, "B")
            }
        }
    }
}
