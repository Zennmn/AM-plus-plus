package dev.amenhancer.module.hook

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test

class AppleMusicStorefrontProviderTest {
    @Test
    fun `observed account storefront takes priority without touching host reflection`() {
        val hostCalls = AtomicInteger(0)
        val provider = AppleMusicStorefrontProvider(
            observedStorefront = { " HK " },
            hostStorefrontReader = {
                hostCalls.incrementAndGet()
                "cn"
            },
            deviceCountry = { "JP" },
            logger = {},
        )

        assertEquals("hk", provider.storefront())
        assertEquals(0, hostCalls.get())
    }

    @Test
    fun `lazy host reflection reads once and caches normalized storefront`() {
        val hostCalls = AtomicInteger(0)
        val provider = AppleMusicStorefrontProvider(
            observedStorefront = { null },
            hostStorefrontReader = {
                hostCalls.incrementAndGet()
                " CN "
            },
            deviceCountry = { "US" },
            logger = {},
        )

        assertEquals("cn", provider.storefront())
        assertEquals("cn", provider.storefront())
        assertEquals("cn", provider.storefront())
        assertEquals(1, hostCalls.get())
    }

    @Test
    fun `falls back to device country and then us when earlier tiers fail or are invalid`() {
        val hostCalls = AtomicInteger(0)
        val withDeviceCountry = AppleMusicStorefrontProvider(
            observedStorefront = { "invalid-region" },
            hostStorefrontReader = {
                hostCalls.incrementAndGet()
                throw IllegalStateException("holder unavailable")
            },
            deviceCountry = { "JP" },
            logger = {},
        )

        assertEquals("jp", withDeviceCountry.storefront())
        assertEquals("jp", withDeviceCountry.storefront())
        assertEquals(1, hostCalls.get())

        val defaultFallback = AppleMusicStorefrontProvider(
            observedStorefront = { null },
            hostStorefrontReader = { "12" },
            deviceCountry = { "" },
            logger = {},
        )
        assertEquals("us", defaultFallback.storefront())
    }
}
