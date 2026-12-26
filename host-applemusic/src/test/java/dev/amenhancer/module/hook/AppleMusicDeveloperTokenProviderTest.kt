package dev.amenhancer.module.hook

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleMusicDeveloperTokenProviderTest {
    @Test
    fun `extracts developer token from js bundle and skips AMPWebPlay player tokens`() {
        val now = 1_700_000_000_000L
        val playerJwt = fakeJwt(issuer = "AMPWebPlay", expSeconds = (now / 1000L) + 3600L)
        val devJwt = fakeJwt(issuer = "TEAM123456", expSeconds = (now / 1000L) + 86_400L)
        val requestedUrls = mutableListOf<String>()

        val provider = AppleMusicDeveloperTokenProvider(
            httpGet = { url, _ ->
                requestedUrls += url
                when (url) {
                    "https://music.apple.com/" ->
                        """<html><meta content="$playerJwt"><script type="module" src="/assets/index~deadbeef.js"></script></html>"""
                    "https://music.apple.com/assets/index~deadbeef.js" ->
                        """const a="$playerJwt";const b="$devJwt";"""
                    else -> null
                }
            },
            clockMs = { now },
            logger = {},
        )

        assertEquals(devJwt, provider.token())
        assertEquals(
            listOf("https://music.apple.com/", "https://music.apple.com/assets/index~deadbeef.js"),
            requestedUrls,
        )
    }

    @Test
    fun `refreshes token when approaching expiry skew and persists across restarts`() {
        val clock = AtomicLong(1_700_000_000_000L)
        val token1 = fakeJwt(issuer = "TEAM1", expSeconds = (clock.get() / 1000L) + 2 * 3600L)
        val token2 = fakeJwt(issuer = "TEAM2", expSeconds = (clock.get() / 1000L) + 24 * 3600L)
        val fetchCount = AtomicInteger(0)
        val tempFile = Files.createTempFile("amplusplus-dev-token", ".json").toFile().apply { deleteOnExit() }
        tempFile.delete()
        val (readStore, writeStore) = AppleMusicDeveloperTokenProvider.fileStore(tempFile)

        fun newProvider() = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ ->
                val n = fetchCount.incrementAndGet()
                val token = if (n == 1) token1 else token2
                """<script>const t="$token";</script>"""
            },
            readStored = readStore,
            writeStored = writeStore,
            clockMs = clock::get,
            logger = {},
        )

        val first = newProvider()
        assertEquals(token1, first.token())
        assertEquals(1, fetchCount.get())

        // Cold restart restores persisted token without hitting HTTP.
        val restarted = newProvider()
        assertEquals(token1, restarted.token())
        assertEquals(1, fetchCount.get())

        // Advance into the 1-hour expiry skew window -> triggers refresh.
        clock.addAndGet(90L * 60L * 1000L)
        assertEquals(token2, restarted.token())
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun `invalidate clears only matching token and forces fresh fetch`() {
        val now = 1_700_000_000_000L
        val token1 = fakeJwt(issuer = "TEAM1", expSeconds = (now / 1000L) + 86_400L)
        val token2 = fakeJwt(issuer = "TEAM2", expSeconds = (now / 1000L) + 86_400L)
        val fetchCount = AtomicInteger(0)
        var persisted: StoredDeveloperToken? = null

        val provider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ ->
                val token = if (fetchCount.incrementAndGet() == 1) token1 else token2
                """var k="$token";"""
            },
            readStored = { persisted },
            writeStored = { persisted = it },
            clockMs = { now },
            logger = {},
        )

        assertEquals(token1, provider.token())
        provider.invalidate(token1)
        assertNull(persisted)
        assertEquals(token2, provider.token())
        assertEquals(2, fetchCount.get())

        // Stale invalidation from a lagging caller must not evict token2.
        provider.invalidate(token1)
        assertEquals(token2, provider.token())
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun `concurrent callers share a single download without stampede`() {
        val now = 1_700_000_000_000L
        val devJwt = fakeJwt(issuer = "TEAM1", expSeconds = (now / 1000L) + 86_400L)
        val fetchCount = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        val provider = AppleMusicDeveloperTokenProvider(
            httpGet = { _, _ ->
                fetchCount.incrementAndGet()
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                """var t="$devJwt";"""
            },
            clockMs = { now },
            logger = {},
        )

        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = List(4) { pool.submit<String?> { provider.token() } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            release.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(List(4) { devJwt }, results)
            assertEquals(1, fetchCount.get())
        } finally {
            pool.shutdownNow()
        }
    }

    companion object {
        fun fakeJwt(issuer: String, expSeconds: Long): String {
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val header = encoder.encodeToString("""{"alg":"ES256","kid":"ABCDEF1234"}""".toByteArray(StandardCharsets.UTF_8))
            val payload = encoder.encodeToString(
                """{"iss":"$issuer","iat":${expSeconds - 3600},"exp":$expSeconds,"pad":"0123456789abcdefghijklmnopqrstuvwxyz"}"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            val sig = encoder.encodeToString("signature-bytes-0123456789abcdef0123456789".toByteArray(StandardCharsets.UTF_8))
            return "$header.$payload.$sig"
        }
    }
}
