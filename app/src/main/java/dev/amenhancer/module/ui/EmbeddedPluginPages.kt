package dev.amenhancer.module.ui

import dev.amenhancer.module.hook.FeatureInstallation
import dev.amenhancer.module.i18n.ModuleText

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.amenhancer.plugin.api.PluginSettingsSession
import dev.amenhancer.plugin.runtime.PluginManifest
import dev.amenhancer.plugin.runtime.PluginRunState
import dev.amenhancer.plugin.runtime.PluginStatus
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun EmbeddedSettingsHost.pluginStatusLabel(runState: PluginRunState): String = when (runState) {
    PluginRunState.ACTIVE -> localizedText(ModuleText.PLUGIN_ACTIVE)
    PluginRunState.DISABLED -> localizedText(ModuleText.PLUGIN_DISABLED)
    PluginRunState.LOADING -> localizedText(ModuleText.PLUGIN_LOADING)
    PluginRunState.BLOCKED -> localizedText(ModuleText.PLUGIN_BLOCKED)
    PluginRunState.UNSUPPORTED -> localizedText(ModuleText.PLUGIN_UNSUPPORTED)
    PluginRunState.FAILED -> localizedText(ModuleText.PLUGIN_FAILED)
}

internal fun replacementTitle(id: String): ModuleText = FeatureInstallation.replaceable.getValue(id)

private fun EmbeddedSettingsHost.featureNames(ids: Set<String>) =
    ids.joinToString(" / ") { localizedText(replacementTitle(it)) }

@Composable
internal fun EmbeddedSettingsHost.EmbeddedPluginManagementPage(
    activity: Activity,
    revision: Int,
    active: Boolean,
    onOpenSettings: (id: String, title: String) -> Unit,
) {
    val manager = plugins
    val state = remember(manager) { EmbeddedPluginManagementState() }
    if (manager == null) {
        EmbeddedSettingsNotice(localizedText(ModuleText.PLUGIN_RUNTIME_UNAVAILABLE))
        return
    }

    fun canShowDialog(): Boolean =
        state.active && !activity.isFinishing && !activity.isDestroyed && currentActivity() === activity

    fun action(pluginId: String, block: () -> Unit) {
        if (!state.active || state.busyPluginId != null) return
        state.busyPluginId = pluginId
        manager.execute {
            val result = runCatching(block)
            mainHandler.post {
                state.busyPluginId = null
                state.enabledOverrides = state.enabledOverrides - pluginId
                if (!state.active) return@post
                state.refreshKey++
                val current = currentActivity()
                if (current === activity && !activity.isFinishing && !activity.isDestroyed) {
                    val failure = result.exceptionOrNull()
                    val message = if (failure == null) {
                        localizedText(ModuleText.SAVED_RESTART)
                    } else {
                        failure.message.orEmpty().ifBlank {
                            localizedText(ModuleText.OPERATION_FAILED)
                        }
                    }
                    Toast.makeText(current, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun versionLabel(manifest: PluginManifest): String =
        "${manifest.author} · ${manifest.versionName}" + localizedText(ModuleText.PLUGIN_RUNNING_VERSION, manifest.versionCode)

    fun showConflicts(status: PluginStatus) {
        if (!canShowDialog()) return
        val details = status.conflicts.joinToString("\n\n") {
            localizedText(
                ModuleText.PLUGIN_CONFLICT_DETAILS,
                localizedText(if (it.blocking) ModuleText.CONFLICT_BLOCKING else ModuleText.CONFLICT_WARNING),
                it.reason,
                it.target,
                it.owners.joinToString(" / "),
            )
        }
        showEmbeddedMiuixDialog(activity, localizedText(ModuleText.CONFLICT_DETAILS)) { dismiss ->
            EmbeddedDialogText(details)
            EmbeddedDialogActions(
                dismissText = localizedText(ModuleText.CLOSE),
                onDismiss = dismiss,
            )
        }
    }

    fun showDeleteConfirmation(status: PluginStatus) {
        if (!canShowDialog()) return
        val manifest = status.installed.manifest
        showEmbeddedMiuixDialog(
            activity = activity,
            title = localizedText(ModuleText.DELETE_NAMED_ITEM, manifest.name),
        ) { dismiss ->
            EmbeddedDialogText(localizedText(ModuleText.PLUGIN_DELETE_NOTICE))
            EmbeddedDialogActions(
                dismissText = localizedText(ModuleText.CANCEL),
                onDismiss = dismiss,
                confirmText = localizedText(ModuleText.DELETE),
                destructive = true,
                onConfirm = {
                    dismiss()
                    action(manifest.id) { manager.store.delete(manifest.id) }
                },
            )
        }
    }

    DisposableEffect(manager, activity, revision, state.refreshKey, active) {
        if (!active) return@DisposableEffect onDispose {}
        state.active = true
        state.startupError = manager.startupError
        val live = AtomicBoolean(true)
        val refreshing = AtomicBoolean()
        if (state.statuses == null) state.loading = true

        val poll = object : Runnable {
            override fun run() {
                if (!live.get() || !refreshing.compareAndSet(false, true)) return
                val next = this
                manager.execute {
                    val statuses = runCatching { manager.statuses() }
                    mainHandler.post {
                        if (!live.get()) {
                            refreshing.set(false)
                            return@post
                        }
                        refreshing.set(false)
                        if (currentActivity() !== activity || activity.isFinishing || activity.isDestroyed) {
                            return@post
                        }
                        state.loading = false
                        state.startupError = manager.startupError
                        statuses.onSuccess {
                            state.statuses = it
                            state.readError = null
                        }.onFailure { error ->
                            state.readError = localizedText(ModuleText.PLUGINS_READ_FAILED, error.message)
                        }
                        mainHandler.postDelayed(next, 1_500L)
                    }
                }
            }
        }
        mainHandler.post(poll)
        onDispose {
            live.set(false)
            state.active = false
            mainHandler.removeCallbacks(poll)
        }
    }

    EmbeddedSettingsGroup {
        Text(
            text = localizedText(ModuleText.PLUGIN_IMPORT_HINT) + "\n" +
                localizedText(ModuleText.PLUGIN_RESTART_NOTICE),
            modifier = Modifier.fillMaxWidth().padding(EmbeddedPreferencePadding),
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurfaceContainer,
        )
    }
    state.startupError?.let {
        EmbeddedSettingsNotice(localizedText(ModuleText.LOAD_ERROR, it))
    }
    state.readError?.let { EmbeddedSettingsNotice(it) }
    if (state.statuses == null && state.loading) {
        EmbeddedSettingsNotice(localizedText(ModuleText.PROCESSING))
    }
    state.statuses?.let { statuses ->
        if (statuses.isEmpty()) {
            EmbeddedSettingsNotice(localizedText(ModuleText.NO_PLUGINS))
        }
        statuses.forEach { status ->
            val manifest = status.installed.manifest
            val session = status.session
            val identity = session?.manifest ?: manifest
            val controlsEnabled = state.busyPluginId == null
            val runtimeLabel = pluginStatusLabel(status.state)
            val defaultMessage = when (status.state) {
                PluginRunState.DISABLED -> ModuleText.PLUGIN_DISABLED
                PluginRunState.LOADING -> ModuleText.PLUGIN_LOADING_MESSAGE
                PluginRunState.ACTIVE -> ModuleText.PLUGIN_RUNNING_MESSAGE
                else -> null
            }
            val diagnostic = status.message.trim().takeIf { message ->
                message.isNotEmpty() && message != runtimeLabel &&
                    (defaultMessage == null ||
                        (message != localizedText(defaultMessage) && message != defaultMessage.text()))
            }
            val statusColor = when (status.state) {
                PluginRunState.FAILED, PluginRunState.BLOCKED, PluginRunState.UNSUPPORTED ->
                    MiuixTheme.colorScheme.error
                else -> MiuixTheme.colorScheme.onSurfaceContainer
            }
            EmbeddedSettingsGroup {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(EmbeddedPreferencePadding),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = identity.name,
                        modifier = Modifier.semantics { heading() },
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurfaceContainer,
                    )
                    if (identity.versionCode > 0) Text(
                        text = versionLabel(identity),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = manifest.id,
                        style = MiuixTheme.textStyles.body2,
                        fontFamily = FontFamily.Monospace,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = if (session != null) localizedText(ModuleText.PLUGIN_SESSION_STATE, runtimeLabel) else runtimeLabel,
                        modifier = Modifier.padding(top = 4.dp),
                        style = MiuixTheme.textStyles.body2,
                        color = statusColor,
                    )
                    diagnostic?.let { message ->
                        Text(
                            text = message,
                            style = MiuixTheme.textStyles.body2,
                            color = statusColor,
                        )
                    }
                    val details = buildList {
                        if (status.currentReplacements.isNotEmpty()) {
                            val key = if (status.state == PluginRunState.ACTIVE) ModuleText.PLUGIN_REPLACING else ModuleText.PLUGIN_SKIPPED
                            add(localizedText(key, featureNames(status.currentReplacements)))
                            if (status.state != PluginRunState.ACTIVE && status.state != PluginRunState.LOADING && !status.deleted) {
                                add(localizedText(ModuleText.PLUGIN_RESTORE))
                            }
                        }
                        if (status.deleted) {
                            add(localizedText(ModuleText.PLUGIN_REMOVAL_PENDING))
                        } else {
                            if (session != null && session.directory != status.installed.directory) {
                                val installed = if (manifest.versionCode > 0) "${manifest.name} · ${versionLabel(manifest)}" else manifest.name
                                add(localizedText(ModuleText.PLUGIN_INSTALLED_VERSION, installed))
                            }
                            if (manifest.replaces.isNotEmpty()) {
                                add(localizedText(ModuleText.PLUGIN_REPLACES, featureNames(manifest.replaces)))
                            }
                        }
                        if (status.pendingRestart && status.nextReplacements.isNotEmpty()) {
                            add(localizedText(ModuleText.PLUGIN_NEXT_REPLACEMENTS, featureNames(status.nextReplacements)))
                        }
                        status.nextConflicts.filterNot { it in status.conflicts }.forEach {
                            add(localizedText(ModuleText.PLUGIN_NEXT_CONFLICT, localizedText(replacementTitle(it.target)), it.owners.joinToString()))
                        }
                        if (status.unsupported != null && status.unsupported != diagnostic) {
                            add(localizedText(ModuleText.PLUGIN_NEXT_UNSUPPORTED, status.unsupported))
                        }
                    }
                    if (details.isNotEmpty()) Text(
                        text = details.joinToString("\n"),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                if (!status.deleted) EmbeddedSettingSwitch(
                    title = localizedText(ModuleText.ENABLE_NEXT_START),
                    summary = if (status.pendingRestart) {
                        localizedText(ModuleText.RESTART_PENDING)
                    } else {
                        null
                    },
                    checked = state.enabledOverrides[manifest.id] ?: status.installed.enabled,
                    enabled = controlsEnabled && (status.installed.enabled || status.unsupported == null),
                    onCheckedChange = { enabled ->
                        fun save() {
                            if (!canShowDialog() || state.busyPluginId != null) return
                            state.enabledOverrides = state.enabledOverrides + (manifest.id to enabled)
                            action(manifest.id) { manager.store.setEnabled(manifest.id, enabled) }
                        }
                        if (enabled && manifest.replaces.isNotEmpty() && canShowDialog()) {
                            showEmbeddedMiuixDialog(activity, localizedText(ModuleText.PLUGIN_ENABLE_REPLACEMENT, manifest.name)) { dismiss ->
                                EmbeddedDialogText(localizedText(ModuleText.PLUGIN_REPLACES, featureNames(manifest.replaces)))
                                EmbeddedDialogActions(
                                    dismissText = localizedText(ModuleText.CANCEL),
                                    onDismiss = dismiss,
                                    confirmText = localizedText(ModuleText.ENABLE_NEXT_START),
                                    onConfirm = { dismiss(); save() },
                                )
                            }
                        } else save()
                    },
                )
                if (status.conflicts.isNotEmpty()) {
                    EmbeddedSettingLink(
                        title = localizedText(ModuleText.CONFLICT_DETAILS),
                        summary = localizedText(ModuleText.ITEM_COUNT, status.conflicts.size),
                        onClick = { showConflicts(status) },
                    )
                }
                if (session != null && status.state == PluginRunState.ACTIVE) {
                    EmbeddedSettingLink(
                        title = localizedText(ModuleText.PLUGIN_SETTINGS),
                        enabled = controlsEnabled,
                        onClick = { onOpenSettings(identity.id, identity.name) },
                    )
                }
                if (!status.deleted) EmbeddedSettingLink(
                    title = localizedText(ModuleText.DELETE),
                    enabled = controlsEnabled,
                    onClick = { showDeleteConfirmation(status) },
                )
            }
        }
    }
}

internal fun EmbeddedSettingsHost.importPluginZip(uri: Uri) {
    val manager = plugins ?: return
    val activity = currentActivity() ?: return
    val settingsDialog = dialogReference?.takeIf { it.get()?.isShowing == true } ?: return
    fun ownsImport() = currentActivity() === activity && settingsDialog === dialogReference &&
        settingsDialog.get()?.isShowing == true && !activity.isFinishing && !activity.isDestroyed
    manager.execute {
        val result = runCatching {
            val input = application.contentResolver.openInputStream(uri)
                ?: error(localizedText(ModuleText.FILE_UNREADABLE))
            manager.store.prepare(input, Build.VERSION.SDK_INT)
        }
        mainHandler.post result@{
            if (!ownsImport()) {
                result.getOrNull()?.let { prepared -> manager.execute { runCatching { prepared.close() } } }
                return@result
            }
            result.onFailure {
                Toast.makeText(activity, localizedText(ModuleText.IMPORT_FAILED, it.message), Toast.LENGTH_LONG).show()
            }
            val prepared = result.getOrNull() ?: return@result
            // Read the installed version off the UI thread before showing replacement details.
            manager.execute {
                val oldResult = runCatching {
                    manager.store.installed().firstOrNull { it.manifest.id == prepared.manifest.id }
                }
                mainHandler.post confirm@{
                    val owned = ownsImport()
                    if (!owned || oldResult.isFailure) {
                        if (owned && oldResult.isFailure) {
                            Toast.makeText(
                                activity,
                                localizedText(
                                    ModuleText.INSTALLED_PLUGIN_READ_FAILED,
                                    oldResult.exceptionOrNull()?.message,
                                ),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        manager.execute { runCatching { prepared.close() } }
                        return@confirm
                    }

                    val old = oldResult.getOrNull()
                    val committed = AtomicBoolean()
                    val released = AtomicBoolean()
                    fun releasePrepared() {
                        if (released.compareAndSet(false, true)) {
                            manager.execute { runCatching { prepared.close() } }
                        }
                    }
                    val title = localizedText(if (old == null) ModuleText.IMPORT_PLUGIN else ModuleText.REPLACE_PLUGIN)
                    val notices = buildList {
                        if (prepared.nativeAbis.isNotEmpty()) {
                            val abis = prepared.nativeAbis.joinToString()
                            add(localizedText(ModuleText.PLUGIN_NATIVE_NOTICE, abis))
                            if (prepared.nativeAbi == null) add(localizedText(ModuleText.PLUGIN_NATIVE_UNSUPPORTED, abis))
                        }
                        if (prepared.manifest.replaces.isNotEmpty()) {
                            add(localizedText(ModuleText.PLUGIN_REPLACES, featureNames(prepared.manifest.replaces)))
                        }
                    }
                    val details = localizedText(
                        ModuleText.PLUGIN_AUTHOR_DETAILS,
                        prepared.manifest.name,
                        prepared.manifest.author,
                    ) + (old?.let { "${it.manifest.versionName} → " } ?: "") +
                        prepared.manifest.versionName + "\n" + notices.joinToString("") { "$it\n" } +
                        prepared.manifest.description + "\n" +
                        if (old == null) {
                            localizedText(ModuleText.PLUGIN_IMPORTED_DISABLED)
                        } else {
                            localizedText(ModuleText.PLUGIN_REPLACEMENT_NOTICE)
                        }
                    try {
                        showEmbeddedMiuixDialog(
                            activity = activity,
                            title = title,
                            onDismiss = { if (!committed.get()) releasePrepared() },
                        ) { dismiss ->
                            EmbeddedDialogText(details)
                            EmbeddedDialogActions(
                                dismissText = localizedText(ModuleText.CANCEL),
                                onDismiss = dismiss,
                                confirmText = localizedText(if (old == null) ModuleText.IMPORT else ModuleText.REPLACE),
                                onConfirm = {
                                    if (committed.compareAndSet(false, true)) {
                                        dismiss()
                                        manager.execute {
                                            val saved = runCatching { manager.store.commit(prepared) }
                                            runCatching { prepared.close() }
                                            mainHandler.post {
                                                if (!ownsImport()) return@post
                                                val failure = saved.exceptionOrNull()
                                                val message = if (failure == null) {
                                                    localizedText(if (old == null) ModuleText.PLUGIN_IMPORTED else ModuleText.SAVED_RESTART)
                                                } else {
                                                    failure.message.orEmpty().ifBlank {
                                                        localizedText(ModuleText.OPERATION_FAILED)
                                                    }
                                                }
                                                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                                                if (failure == null) pageRefresh?.invoke()
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    } catch (_: Throwable) {
                        releasePrepared()
                    }
                }
            }
        }
    }
}

internal class EmbeddedPluginSettingsPage(
    val contentKey: String,
    title: String,
) : NavKey {
    var title by mutableStateOf(title)
    var largeTitle by mutableStateOf<String?>(null)
    var supportsReportedScroll by mutableStateOf(false)
    var reportedScrollFraction by mutableFloatStateOf(0f)
    var isClosed = false
        private set
    lateinit var view: View
        private set
    private var session: PluginSettingsSession? = null

    fun attachSession(session: PluginSettingsSession) {
        check(!isClosed && this.session == null)
        this.session = session
        view = session.view.also { check(it.parent == null) { "Plugin settings View is already attached" } }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        PluginSettingsScrollBridge.release(this)
        val previous = session
        session = null
        runCatching { previous?.close() }
    }
}

/** Compatibility with plugins that already report scroll fractions instead of View nested scroll. */
internal object PluginSettingsScrollBridge {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var currentPage: WeakReference<EmbeddedPluginSettingsPage>? = null

    internal fun bind(page: EmbeddedPluginSettingsPage) {
        if (!page.isClosed) currentPage = WeakReference(page)
    }

    internal fun release(page: EmbeddedPluginSettingsPage) {
        if (currentPage?.get() === page) currentPage = null
    }

    private fun update(block: (EmbeddedPluginSettingsPage) -> Unit) {
        val page = currentPage?.get() ?: return
        val apply = {
            if (currentPage?.get() === page && !page.isClosed) block(page)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else mainHandler.post { apply() }
    }

    @JvmStatic fun updateTitle(value: String) = update { if (value.isNotBlank()) it.title = value }
    @JvmStatic fun updateLargeTitle(value: String) = update { it.largeTitle = value.takeIf(String::isNotBlank) }
    @JvmStatic fun updateSupportsScroll(value: Boolean) = update { it.supportsReportedScroll = value }
    @JvmStatic fun report(fraction: Float) {
        if (fraction.isFinite()) update { it.reportedScrollFraction = fraction.coerceIn(0f, 1f) }
    }
}

internal fun EmbeddedSettingsHost.createPluginSettingsPage(
    activity: Activity,
    id: String,
    title: String,
    contentKey: String,
): EmbeddedPluginSettingsPage? {
    val page = EmbeddedPluginSettingsPage(contentKey, title)
    // Plugins can publish their title/scroll capabilities from inside createSettings().
    PluginSettingsScrollBridge.bind(page)
    return try {
        val session = plugins?.openSettings(id, embeddedThemedContext(activity))
        if (session == null) {
            page.close()
            Toast.makeText(activity, localizedText(ModuleText.PLUGIN_NO_SETTINGS), Toast.LENGTH_SHORT).show()
            null
        } else {
            page.attachSession(session)
            page
        }
    } catch (error: Throwable) {
        page.close()
        Toast.makeText(
            activity,
            localizedText(ModuleText.SETTINGS_OPEN_FAILED, error.message ?: id),
            Toast.LENGTH_LONG,
        ).show()
        null
    }
}

@Stable
private class EmbeddedPluginManagementState {
    var active by mutableStateOf(false)
    var loading by mutableStateOf(true)
    var statuses by mutableStateOf<List<PluginStatus>?>(null)
    var startupError by mutableStateOf<String?>(null)
    var readError by mutableStateOf<String?>(null)
    var busyPluginId by mutableStateOf<String?>(null)
    var enabledOverrides by mutableStateOf<Map<String, Boolean>>(emptyMap())
    var refreshKey by mutableStateOf(0)
}
