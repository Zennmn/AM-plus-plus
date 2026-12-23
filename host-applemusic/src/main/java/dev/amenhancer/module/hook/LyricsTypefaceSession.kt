package dev.amenhancer.module.hook

import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.amenhancer.module.config.TargetConfigClient
import dev.amenhancer.module.font.FontFilePolicy
import dev.amenhancer.module.font.FontLoadRetryPolicy
import dev.amenhancer.module.model.LyricsFontManifest
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Loads the independent player's imported font once and refreshes subscribed lyric surfaces. */
internal class LyricsTypefaceSession : LyricsTypefaceResourceBinding {
    private val lock = Any()
    private val loadController = LyricsTypefaceLoadController<Typeface>()
    private val styleTypefaceCache = HashMap<Int, Typeface>()
    private val failedTypefaceStyles = HashSet<Int>()
    private val weightedTypefaceCache = HashMap<Int, Typeface>()
    private val typefaceObservers = LinkedHashMap<Any, () -> Unit>()

    private var config: TargetConfigClient? = null
    @Volatile
    private var active = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val backgroundExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ampp-lyrics-font-load").apply { isDaemon = true }
        }
    }

    override fun registerResources(config: TargetConfigClient) {
        synchronized(lock) { this.config = config }
    }

    private fun prepare() = synchronized(lock) {
        val activeConfig = config ?: return@synchronized
        val manifest = activeConfig.settings().fontManifest
        if (loadController.phase() == LyricsTypefaceLoadController.Phase.IDLE && manifest.enabled) {
            loadController.start()
            startBackgroundLoad(activeConfig, manifest)
        }
    }

    fun install(): TargetCapabilityInstall {
        active = true
        return when (loadController.phase()) {
            LyricsTypefaceLoadController.Phase.READY -> TargetCapabilityInstall.Active("歌词字体已加载并可应用")
            LyricsTypefaceLoadController.Phase.FAILED ->
                TargetCapabilityInstall.Degraded("保留原字体：${loadController.failureMessage()}")
            else -> TargetCapabilityInstall.Degraded("等待独立播放器加载歌词字体")
        }
    }

    /** Read-only access for a replacement lyric surface; never starts I/O. */
    fun typeface(weight: Int): Typeface? = synchronized(lock) {
        val importedBase = loadController.readyValue() ?: return@synchronized null
        weightedTypeface(importedBase, weight)
    }

    /** Delivers the verified font on main, starting the lazy load when needed. */
    fun observeTypeface(listener: () -> Unit): AutoCloseable {
        val token = Any()
        val ready = synchronized(lock) {
            typefaceObservers[token] = listener
            loadController.readyValue()
        }
        if (ready != null) {
            dispatchTypeface(token)
        } else if (synchronized(lock) { config != null }) {
            prepare()
        }
        return AutoCloseable {
            synchronized(lock) { typefaceObservers.remove(token) }
        }
    }

    private fun startBackgroundLoad(config: TargetConfigClient, manifest: LyricsFontManifest) {
        backgroundExecutor.execute {
            var attempt = 0
            while (true) {
                val outcome = runCatching { loadOnce(config, manifest) }
                    .getOrElse { error ->
                        LyricsFontLoadOutcome.Transient("Unexpected font load failure: $error")
                    }
                when (outcome) {
                    is LyricsFontLoadOutcome.Ready -> {
                        loadController.succeed(outcome.importedBase)
                        ModernXposedRuntime.log(
                            "Lyrics font ${manifest.displayName} loaded in attempt ${attempt + 1}",
                        )
                        mainHandler.post { notifyTypefaceObservers() }
                        reportReadiness()
                        return@execute
                    }
                    is LyricsFontLoadOutcome.Permanent -> {
                        finishFailed(outcome.message)
                        return@execute
                    }
                    is LyricsFontLoadOutcome.Transient -> {
                        if (!FontLoadRetryPolicy.shouldRetry(attempt, transient = true)) {
                            finishFailed(outcome.message)
                            return@execute
                        }
                        Thread.sleep(FontLoadRetryPolicy.backoffMillis(attempt))
                        attempt += 1
                    }
                }
            }
        }
    }

    private fun finishFailed(message: String) {
        loadController.fail(message)
        // Fail-open: the original font stays in place; the diagnostic is logged.
        ModernXposedRuntime.log("Lyrics font left at the original typeface: $message")
        reportReadiness()
    }

    private fun reportReadiness() {
        mainHandler.post {
            if (!active) return@post
            val state = when (loadController.phase()) {
                LyricsTypefaceLoadController.Phase.READY -> dev.amenhancer.module.model.FeatureState.ACTIVE
                LyricsTypefaceLoadController.Phase.FAILED -> dev.amenhancer.module.model.FeatureState.FAILED
                else -> dev.amenhancer.module.model.FeatureState.DEGRADED
            }
            val message = when (state) {
                dev.amenhancer.module.model.FeatureState.ACTIVE -> "歌词字体已加载并可应用"
                dev.amenhancer.module.model.FeatureState.FAILED -> "保留原字体：${loadController.failureMessage()}"
                else -> "等待独立播放器加载歌词字体"
            }
            config?.reportHealth(dev.amenhancer.module.model.FeatureHealth(
                dev.amenhancer.module.ModuleConstants.FEATURE_LYRICS_TYPEFACE, state, message,
            ))
        }
    }

    private fun loadOnce(
        config: TargetConfigClient,
        manifest: LyricsFontManifest,
    ): LyricsFontLoadOutcome {
        val descriptor = config.openFileDescriptor(manifest.fileId)
            ?: return LyricsFontLoadOutcome.Transient("Embedded font file could not be opened")
        return try {
            when (val result = verify(descriptor, manifest)) {
                is VerifyResult.Permanent -> return LyricsFontLoadOutcome.Permanent(result.message)
                is VerifyResult.Unreadable -> return LyricsFontLoadOutcome.Transient(result.message)
                VerifyResult.Ok -> Unit
            }
            try {
                Os.lseek(descriptor.fileDescriptor, 0L, OsConstants.SEEK_SET)
            } catch (_: Throwable) {
                return LyricsFontLoadOutcome.Transient("Embedded font file could not be rewound")
            }
            val importedBase = try {
                Typeface.Builder(descriptor.fileDescriptor).build()
            } catch (_: Throwable) {
                return LyricsFontLoadOutcome.Permanent(
                    "Android Typeface.Builder could not parse the embedded font",
                )
            }
            if (importedBase == null) {
                return LyricsFontLoadOutcome.Permanent(
                    "Android Typeface.Builder returned no typeface",
                )
            }
            LyricsFontLoadOutcome.Ready(importedBase)
        } finally {
            runCatching { descriptor.close() }
        }
    }

    private sealed interface LyricsFontLoadOutcome {
        data class Ready(val importedBase: Typeface) : LyricsFontLoadOutcome
        data class Permanent(val message: String) : LyricsFontLoadOutcome
        data class Transient(val message: String) : LyricsFontLoadOutcome
    }

    private sealed interface VerifyResult {
        data object Ok : VerifyResult
        data class Permanent(val message: String) : VerifyResult
        data class Unreadable(val message: String) : VerifyResult
    }

    private fun verify(
        descriptor: ParcelFileDescriptor,
        manifest: LyricsFontManifest,
    ): VerifyResult {
        val duplicate = try {
            ParcelFileDescriptor.dup(descriptor.fileDescriptor)
        } catch (_: Throwable) {
            return VerifyResult.Unreadable(
                "Embedded font file could not be duplicated for verification",
            )
        }
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(duplicate).use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val header = ByteArray(4)
                var headerSize = 0
                var size = 0L
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (headerSize < header.size) {
                        val copied = minOf(count, header.size - headerSize)
                        buffer.copyInto(header, headerSize, 0, copied)
                        headerSize += copied
                    }
                    size += count
                    digest.update(buffer, 0, count)
                }
                when {
                    !FontFilePolicy.hasSupportedSfntMagic(header) ->
                        VerifyResult.Permanent("Embedded font has an unsupported SFNT signature")
                    size != manifest.sizeBytes ->
                        VerifyResult.Permanent("Embedded font size did not match its manifest")
                    hex(digest.digest()) != manifest.sha256.lowercase() ->
                        VerifyResult.Permanent("Embedded font hash did not match its manifest")
                    else -> VerifyResult.Ok
                }
            }
        } catch (_: Throwable) {
            VerifyResult.Unreadable("Embedded font could not be read for verification")
        }
    }

    private fun styleTypefaceLocked(importedBase: Typeface, style: Int): Typeface? {
        styleTypefaceCache[style]?.let { return it }
        if (failedTypefaceStyles.contains(style)) return null
        val created = runCatching { Typeface.create(importedBase, style) }.getOrNull()
        if (created == null) failedTypefaceStyles += style
        else styleTypefaceCache[style] = created
        return created
    }

    /** Weight variants share the same verified imported base and cache. */
    private fun weightedTypeface(importedBase: Typeface, requestedWeight: Int): Typeface {
        val weight = requestedWeight.coerceIn(1, 1000)
        weightedTypefaceCache[weight]?.let { return it }
        val created = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Typeface.create(importedBase, weight, false)
            } else {
                styleTypefaceLocked(importedBase, if (weight >= 600) Typeface.BOLD else Typeface.NORMAL)
            }
        }.getOrNull() ?: importedBase
        weightedTypefaceCache[weight] = created
        return created
    }

    private fun notifyTypefaceObservers() {
        val entries = synchronized(lock) {
            typefaceObservers.entries.toList().also { typefaceObservers.clear() }
        }
        entries.forEach { (_, observer) ->
            runCatching { observer() }
                .onFailure { ModernXposedRuntime.log("Lyrics font observer failed", it) }
        }
    }

    private fun dispatchTypeface(token: Any) {
        mainHandler.post {
            val observer = synchronized(lock) { typefaceObservers.remove(token) } ?: return@post
            runCatching { observer() }
                .onFailure { ModernXposedRuntime.log("Lyrics font observer failed", it) }
        }
    }

    private fun hex(bytes: ByteArray): String = bytes
        .joinToString(separator = "") { byte -> "%02x".format(byte) }

}
