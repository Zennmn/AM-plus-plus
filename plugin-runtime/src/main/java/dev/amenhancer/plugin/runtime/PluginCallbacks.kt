package dev.amenhancer.plugin.runtime

import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginChain
import dev.amenhancer.plugin.api.PluginInterceptor
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method

/** Invocation-local copy: failed callbacks cannot commit their parameter/outcome changes. */
internal object PluginCallbacks {
    fun invoke(method: Executable, receiver: Any?, args: Array<Any?>, result: Any?, error: Throwable?,
        callback: (PluginCall) -> Unit, commit: (PluginCall) -> Unit, failed: (Throwable) -> Unit) {
        val call = PluginCall(method, receiver, args, result, error)
        try {
            callback(call)
            validate(method, call)
        } catch (failure: Throwable) { failed(failure); return }
        commit(call)
    }
    private fun validate(method: Executable, call: PluginCall) {
        validateArguments(method, call.arguments)
        if (call.isOutcomeChanged && call.throwable == null && method is Method) {
            require(method.returnType == Void.TYPE || compatible(method.returnType, call.result)) { "Invalid result" }
        }
    }
    private fun validateArguments(method: Executable, args: Array<Any?>) {
        require(args.size == method.parameterCount) { "Invalid argument count" }
        method.parameterTypes.forEachIndexed { i, type -> require(compatible(type, args[i])) { "Invalid argument $i" } }
    }

    class Chain(
        private val target: Executable,
        private val receiver: Any?,
        private val arguments: Array<Any?>,
        private var next: ((Array<Any?>?) -> Any?)?,
    ) : PluginChain {
        private val thread = Thread.currentThread()
        private var proceeded = false
        private var result: Any? = null
        private var downstream: Throwable? = null

        private fun checkOpen() {
            check(thread === Thread.currentThread() && next != null) { "Inactive plugin chain" }
        }

        override fun getExecutable(): Executable { checkOpen(); return target }
        override fun getThisObject(): Any? { checkOpen(); return receiver }
        override fun getArg(index: Int): Any? { checkOpen(); return arguments[index] }
        override fun getArgs(): Array<Any?> { checkOpen(); return arguments.copyOf() }
        override fun proceed(): Any? = forward(null)
        override fun proceed(args: Array<Any?>): Any? = forward(args.copyOf())

        private fun forward(args: Array<Any?>?): Any? {
            checkOpen()
            check(!proceeded) { "proceed already called" }
            if (args != null) validateArguments(target, args)
            proceeded = true
            try {
                result = next!!(args)
                return result
            } catch (error: Throwable) {
                downstream = error
                throw error
            }
        }

        fun invoke(callback: PluginInterceptor, failed: (Throwable) -> Unit): Any? {
            try {
                val value = callback.intercept(this)
                if (target is Constructor<*>) {
                    require(proceeded) { "Constructors must proceed" }
                    downstream?.let { throw it }
                }
                if (target !is Method || target.returnType == Void.TYPE) return null
                require(compatible(target.returnType, value)) { "Invalid result" }
                return value
            } catch (failure: Throwable) {
                if (failure === downstream) throw failure
                // A plugin failure cannot replay a completed call or hide a downstream exception.
                val resume = next!!
                next = null
                failed(failure)
                if (!proceeded) return resume(null)
                downstream?.let { throw it }
                return result
            } finally {
                next = null
            }
        }
    }

    private fun compatible(type: Class<*>, value: Any?): Boolean {
        if (value == null) return !type.isPrimitive
        val boxed = when (type) {
            Boolean::class.javaPrimitiveType -> java.lang.Boolean::class.java
            Byte::class.javaPrimitiveType -> java.lang.Byte::class.java
            Short::class.javaPrimitiveType -> java.lang.Short::class.java
            Int::class.javaPrimitiveType -> java.lang.Integer::class.java
            Long::class.javaPrimitiveType -> java.lang.Long::class.java
            Float::class.javaPrimitiveType -> java.lang.Float::class.java
            Double::class.javaPrimitiveType -> java.lang.Double::class.java
            Char::class.javaPrimitiveType -> java.lang.Character::class.java
            else -> type
        }
        return boxed.isInstance(value)
    }
}
