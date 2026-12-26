package dev.amenhancer.module.hook

import dev.amenhancer.host.applemusic.AppleMusicHostProfile
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver
import io.github.proify.lyricon.amprovider.xposed.AppleMusicHookPoint
import io.github.proify.lyricon.amprovider.xposed.AppleMusicHookResolver
import io.github.proify.lyricon.amprovider.xposed.AppleMusicRuntimeMember
import io.github.proify.lyricon.amprovider.xposed.AppleMusicVersion
import io.github.proify.lyricon.amprovider.xposed.NativeCatalogAccessContract
import java.util.Locale

/**
 * Resolves the Apple Music catalog storefront without requiring HLE title correction to be enabled:
 * 1. Observed account localization recorded by HLE catalog traffic.
 * 2. Lazy one-shot reflection of the existing profile's MediaApi storefront field.
 * 3. Device locale country (2-letter ISO code) or "us".
 */
internal class AppleMusicStorefrontProvider(
    private val observedStorefront: () -> String? = AppleInternalCatalogResolver::observedAccountStorefront,
    private val hostStorefrontReader: () -> String? = { null },
    private val deviceCountry: () -> String? = { Locale.getDefault().country },
    private val logger: (String) -> Unit = { message ->
        try {
            ModernXposedRuntime.log(message)
        } catch (_: Throwable) {
        }
    },
) {
    constructor(
        profile: AppleMusicHostProfile,
        classLoader: ClassLoader,
    ) : this(
        observedStorefront = AppleInternalCatalogResolver::observedAccountStorefront,
        hostStorefrontReader = createHostStorefrontReader(profile, classLoader),
    )

    private val lock = Any()
    @Volatile private var cachedHostStorefront: String? = null
    @Volatile private var hostLookupFailed = false

    fun storefront(): String {
        normalize(observedStorefront())?.let { return it }
        readHostStorefront()?.let { return it }
        return normalize(deviceCountry()) ?: DEFAULT_STOREFRONT
    }

    private fun readHostStorefront(): String? {
        cachedHostStorefront?.let { return it }
        if (hostLookupFailed) return null
        return synchronized(lock) {
            cachedHostStorefront?.let { return@synchronized it }
            if (hostLookupFailed) return@synchronized null
            val raw = try {
                hostStorefrontReader()
            } catch (error: Throwable) {
                hostLookupFailed = true
                logger("[AutoMix] Host storefront lookup failed: ${error.javaClass.simpleName}")
                return@synchronized null
            }
            normalize(raw)?.also { cachedHostStorefront = it }
        }
    }

    companion object {
        const val DEFAULT_STOREFRONT = "us"

        internal fun normalize(raw: String?): String? {
            val code = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return code.takeIf { it.length == 2 && it[0] in 'a'..'z' && it[1] in 'a'..'z' }
        }

        private fun createHostStorefrontReader(
            profile: AppleMusicHostProfile,
            classLoader: ClassLoader,
        ): () -> String? {
            val resolver by lazy {
                AppleMusicHookResolver(
                    version = AppleMusicVersion(profile.versionName, profile.versionCode),
                    classLoader = classLoader,
                )
            }
            return {
                val holder = resolver.resolveClass(AppleMusicHookPoint.MEDIA_API_REPOSITORY_HOLDER_CLASS)
                val getterName = holder.target.runtimeMemberName(
                    AppleMusicRuntimeMember.MEDIA_API_HOLDER_GET_MEDIA_API_METHOD,
                )
                val fieldName = holder.target.runtimeMemberName(
                    AppleMusicRuntimeMember.MEDIA_API_STOREFRONT_FIELD,
                )
                val mediaApi = NativeCatalogAccessContract.mediaApi(holder.clazz, getterName)
                NativeCatalogAccessContract.accountStorefront(mediaApi, fieldName)
            }
        }
    }
}
