/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.amprovider.xposed

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 契约校验结果。
 */
internal sealed interface ContractResult {
    data object Passed : ContractResult

    data class Rejected(val reason: String) : ContractResult
}

/**
 * 契约校验上下文，传递当前待校验的 Hook 点、目标描述、已加载的类/方法及环境。
 */
internal data class HookContractContext(
    val hookPoint: AppleMusicHookPoint,
    val target: AppleMusicHookTarget,
    val clazz: Class<*>?,
    val method: Method?,
    val classLoader: ClassLoader? = clazz?.classLoader,
    val classLookup: ((String) -> Class<*>)? = null,
    val dexKitResolver: AppleMusicDexKitResolver? = null,
)

/**
 * Apple Music Hook 语义契约检查器。
 *
 * 即使类名或方法签名匹配，目标也必须通过语义契约校验，以区分混淆后签名相同但行为不同的目标。
 */
internal fun interface AppleMusicHookContract {
    fun validate(context: HookContractContext): ContractResult
}

/**
 * 组合契约：必须全部满足。
 */
internal class AllOfContract(
    private val contracts: List<AppleMusicHookContract>,
) : AppleMusicHookContract {
    constructor(vararg contracts: AppleMusicHookContract) : this(contracts.toList())

    override fun validate(context: HookContractContext): ContractResult {
        contracts.forEach { contract ->
            val result = contract.validate(context)
            if (result is ContractResult.Rejected) return result
        }
        return ContractResult.Passed
    }
}

/**
 * 契约：类必须包含至少一个指定类型的字段（包括父类）。
 */
internal class RequireFieldOfType(
    private val fieldTypeClassName: String,
    private val includeStatic: Boolean = false,
    private val fieldName: String? = null,
) : AppleMusicHookContract {
    override fun validate(context: HookContractContext): ContractResult {
        val clazz = context.clazz ?: context.method?.declaringClass
            ?: return ContractResult.Rejected("Class unavailable for field check")
        val expectedType = runCatching { context.classLookup?.invoke(fieldTypeClassName) }.getOrNull()
            ?: runCatching { context.classLoader?.loadClass(fieldTypeClassName) }.getOrNull()

        val fields = generateSequence(clazz) { it.superclass }
            .flatMap { current -> current.declaredFields.asSequence() }
            .filter { field -> includeStatic || !Modifier.isStatic(field.modifiers) }
            .filter { field -> fieldName == null || field.name == fieldName }
            .filter { field ->
                field.type.name == fieldTypeClassName ||
                    (expectedType != null && expectedType.isAssignableFrom(field.type))
            }
            .toList()

        return if (fields.isNotEmpty()) {
            ContractResult.Passed
        } else {
            ContractResult.Rejected(
                "Class ${clazz.name} does not contain field of type $fieldTypeClassName" +
                    (if (fieldName != null) " (name=$fieldName)" else "")
            )
        }
    }
}

/** R8 can merge several instances into one class. Unpinned profiles require a unique field. */
/**
 * 契约：方法不得为 synthetic 或 bridge。
 */
internal class RequireNonBridgeMethod : AppleMusicHookContract {
    override fun validate(context: HookContractContext): ContractResult {
        val method = context.method
            ?: return ContractResult.Rejected("Method unavailable for bridge check")
        return if (!method.isBridge && !method.isSynthetic) {
            ContractResult.Passed
        } else {
            ContractResult.Rejected(
                "Method ${method.name} in ${method.declaringClass.name} is bridge/synthetic"
            )
        }
    }
}

/**
 * 契约：方法参数类型校验。
 */
internal class RequireParameterType(
    private val index: Int,
    private vararg val expectedTypeClassNames: String,
) : AppleMusicHookContract {
    override fun validate(context: HookContractContext): ContractResult {
        val method = context.method
            ?: return ContractResult.Rejected("Method unavailable for parameter check")
        val paramTypes = method.parameterTypes
        if (index !in paramTypes.indices) {
            return ContractResult.Rejected(
                "Method ${method.name} parameter index $index out of bounds (${paramTypes.size})"
            )
        }
        val actual = paramTypes[index]
        val expected = expectedTypeClassNames.mapNotNull { className ->
            runCatching { context.classLookup?.invoke(className) }.getOrNull()
                ?: runCatching { context.classLoader?.loadClass(className) }.getOrNull()
        }
        val matches = actual.name in expectedTypeClassNames ||
            expected.any { type -> type.isAssignableFrom(actual) }
        return if (matches) {
            ContractResult.Passed
        } else {
            ContractResult.Rejected(
                "Method ${method.name} param[$index] is ${actual.name}, expected " +
                    expectedTypeClassNames.joinToString(" or ")
            )
        }
    }
}

/**
 * 契约：方法返回类型校验。
 */
internal class RequireReturnType(
    private val expectedTypeClassName: String,
) : AppleMusicHookContract {
    override fun validate(context: HookContractContext): ContractResult {
        val method = context.method
            ?: return ContractResult.Rejected("Method unavailable for return type check")
        val returnType = method.returnType
        val expected = runCatching { context.classLookup?.invoke(expectedTypeClassName) }.getOrNull()
            ?: runCatching { context.classLoader?.loadClass(expectedTypeClassName) }.getOrNull()
        val matches = returnType.name == expectedTypeClassName ||
            (expected != null && expected.isAssignableFrom(returnType))
        return if (matches) {
            ContractResult.Passed
        } else {
            ContractResult.Rejected(
                "Method ${method.name} return type is ${returnType.name}, expected $expectedTypeClassName"
            )
        }
    }
}

/**
 * Apple Music 各 Hook 点预置语义契约注册表。
 */
internal object AppleMusicHookContracts {
    private val DEFAULT_CONTRACTS: Map<AppleMusicHookPoint, AppleMusicHookContract> = mapOf(
        AppleMusicHookPoint.LYRICS_SOURCE_MENU_CLICK_LISTENER to AllOfContract(
            RequireNonBridgeMethod(),
            RequireFieldOfType(
                fieldTypeClassName =
                    "com.apple.android.music.player.fragment.PlayerLyricsViewFragment",
            ),
        ),
        AppleMusicHookPoint.LISTEN_NOW_MODEL_BUILDER to AllOfContract(
            RequireNonBridgeMethod(),
            AppleMusicHookContract { context ->
                val method = context.method
                    ?: return@AppleMusicHookContract ContractResult.Rejected("Method unavailable")
                if (!Modifier.isStatic(method.modifiers)) {
                    return@AppleMusicHookContract ContractResult.Rejected("Model builder must be static")
                }
                if (method.parameterCount < 4) {
                    return@AppleMusicHookContract ContractResult.Rejected(
                        "Model builder parameter count ${method.parameterCount} < 4"
                    )
                }
                ContractResult.Passed
            },
        ),
        AppleMusicHookPoint.LISTEN_NOW_ARTWORK_RESOLVER to AllOfContract(
            RequireNonBridgeMethod(),
            RequireParameterType(0, "com.apple.android.music.model.CollectionItemView"),
            RequireReturnType("void"),
        ),
    )

    fun forHookPoint(hookPoint: AppleMusicHookPoint): AppleMusicHookContract? =
        DEFAULT_CONTRACTS[hookPoint]

    fun validate(context: HookContractContext): ContractResult {
        val targetContract = context.target.contract
        if (targetContract != null) {
            val result = targetContract.validate(context)
            if (result is ContractResult.Rejected) return result
        }
        val defaultContract = forHookPoint(context.hookPoint)
        if (defaultContract != null) {
            return defaultContract.validate(context)
        }
        return ContractResult.Passed
    }
}
