package io.github.proify.lyricon.amprovider.xposed

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppleMusicHookResolutionCacheTest {
    private val version = AppleMusicVersion("7.0.0", 1614L)
    private val point = AppleMusicHookPoint.LISTEN_NOW_MODEL

    @Test
    fun `complete profile lookup is reused across repeated bindings`() {
        val calls = AtomicInteger()
        val resolver = AppleMusicHookResolver(version, classLookup = {
            calls.incrementAndGet()
            String::class.java
        })
        val first = resolver.resolveClasses(point)
        assertTrue(first.isNotEmpty())
        val initialCalls = calls.get()
        repeat(1000) { assertSame(first, resolver.resolveClasses(point)) }
        assertEquals(initialCalls, calls.get())
    }

    @Test
    fun `unavailable classes can resolve on a later attempt`() {
        var available = false
        val resolver = AppleMusicHookResolver(version, classLookup = { name ->
            if (!available) throw ClassNotFoundException(name)
            String::class.java
        })
        assertTrue(resolver.resolveClasses(point).isEmpty())
        available = true
        assertTrue(resolver.resolveClasses(point).isNotEmpty())
    }

    @Test
    fun `different host resolver does not reuse another class loader result`() {
        val first = AppleMusicHookResolver(version, classLookup = { String::class.java })
        val second = AppleMusicHookResolver(version, classLookup = { Int::class.javaObjectType })
        assertEquals(String::class.java, first.resolveClasses(point).single().clazz)
        assertEquals(Int::class.javaObjectType, second.resolveClasses(point).single().clazz)
    }

    @Test
    fun `concurrent callers share a completed resolution`() {
        val calls = AtomicInteger()
        val resolver = AppleMusicHookResolver(version, classLookup = {
            calls.incrementAndGet()
            String::class.java
        })
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val results = (1..8).map {
                pool.submit(Callable { start.await(); resolver.resolveClasses(point) })
            }
            start.countDown()
            val first = results.first().get(5, TimeUnit.SECONDS)
            results.forEach { assertSame(first, it.get(5, TimeUnit.SECONDS)) }
            val afterResolution = calls.get()
            assertSame(first, resolver.resolveClasses(point))
            assertEquals(afterResolution, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
