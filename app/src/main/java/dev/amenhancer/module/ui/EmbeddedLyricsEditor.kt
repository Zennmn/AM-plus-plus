package dev.amenhancer.module.ui

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.i18n.ModuleText
import dev.amenhancer.module.lyrics.CustomLyricsMultiIdDraft
import dev.amenhancer.module.lyrics.CustomLyricsOnlineImportResult
import dev.amenhancer.module.model.CustomLyricsSources
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonDefaults
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.menu.OverlayIconDropdownMenu
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun EmbeddedSettingsHost.showLyricsEditor(
    activity: Activity,
    group: CustomLyricsUiGroup?,
    song: CurrentSongDetails?,
) {
    val host = this
    val entry = group?.primary
    val initialAppleMusicIds = group?.appleMusicIds?.let(CustomLyricsIdParser::format)
        ?: song?.appleMusicId?.toString().orEmpty()
    val initialDisplayName = entry?.displayName ?: song?.title.orEmpty()
    val initialTtml = entry?.let { controller.readLyrics(it.appleMusicId) }.orEmpty()
    val initialSource = entry?.source ?: CustomLyricsSources.MANUAL

    var editorOpen = true
    var onlineImportRevision = 0L
    var ttmlImportRevision = 0L
    var editorPendingTtmlImport: ((String?) -> Unit)? = null
    var appleMusicIds by mutableStateOf(initialAppleMusicIds)
    var displayName by mutableStateOf(initialDisplayName)
    var ttml by mutableStateOf(initialTtml)
    var source by mutableStateOf(initialSource)
    val platformsEnabled = controller.currentSettings().let { it.customLyricsEnabled && it.fallbackLyricsEnabled }
    var online: CustomLyricsOnlineImportResult.Imported? = null

    fun detachMatch() {
        if (source in CustomLyricsSources.FALLBACKS) source = CustomLyricsSources.MANUAL
        online = null
    }
    var currentSong by mutableStateOf(host.controller.currentSongDetails())
    var idError by mutableStateOf<String?>(null)
    var ttmlError by mutableStateOf<String?>(null)
    var feedback by mutableStateOf<String?>(null)
    var saveSubmitted by mutableStateOf(false)

    fun clearPendingTtmlImport() {
        if (editorPendingTtmlImport != null &&
            pendingTtmlImport === editorPendingTtmlImport
        ) {
            pendingTtmlImport = null
        }
        editorPendingTtmlImport = null
    }

    fun closeEditor() {
        if (!editorOpen) return
        editorOpen = false
        onlineImportRevision += 1
        ttmlImportRevision += 1
        clearPendingTtmlImport()
    }

    fun saveLyrics(dismiss: () -> Unit) {
        if (!editorOpen || saveSubmitted) return
        val ids = CustomLyricsIdParser.parse(appleMusicIds)
        val lyrics = ttml
        if (ids == null) {
            idError = localizedText(ModuleText.MUSIC_IDS_INVALID)
            return
        }
        if (lyrics.isBlank()) {
            ttmlError = localizedText(ModuleText.TTML_REQUIRED)
            return
        }
        val draft = CustomLyricsMultiIdDraft(
            appleMusicIds = ids,
            displayName = displayName,
            ttml = lyrics,
            source = source,
            enabled = entry?.enabled ?: true,
            platformId = online?.platformId,
            textMatch = online?.textMatch,
        )
        saveSubmitted = true
        closeEditor()
        host.runAsync(activity) { host.controller.saveLyrics(draft, group?.appleMusicIds.orEmpty()) }
        dismiss()
    }

    host.showEmbeddedMiuixDialog(
        activity = activity,
        title = if (group == null) {
            localizedText(ModuleText.NEW_LYRICS)
        } else {
            localizedText(ModuleText.EDIT_LYRICS)
        },
        scrollContent = true,
        onDismiss = ::closeEditor,
        footer = { dismiss ->
            feedback?.let { EmbeddedDialogText(it) }
            EmbeddedDialogActions(
                dismissText = localizedText(ModuleText.CANCEL),
                onDismiss = {
                    closeEditor()
                    dismiss()
                },
                confirmText = localizedText(ModuleText.SAVE),
                confirmEnabled = !saveSubmitted,
                onConfirm = { saveLyrics(dismiss) },
            )
        },
    ) { _ ->
        DisposableEffect(Unit) {
            onDispose { closeEditor() }
        }

        val parsedIds = remember(appleMusicIds) {
            CustomLyricsIdParser.parse(appleMusicIds)
        }

        fun captureCurrentSong() {
            if (!editorOpen) return
            val latest = host.controller.currentSongDetails()
            if (latest == null) {
                feedback = localizedText(ModuleText.PLAY_SONG_FIRST)
                return
            }
            currentSong = latest
            onlineImportRevision += 1
            ttmlImportRevision += 1
            if (latest.appleMusicId.toString() != appleMusicIds) detachMatch()
            appleMusicIds = latest.appleMusicId.toString()
            idError = null
            val capturedName = listOfNotNull(
                latest.title?.takeIf(String::isNotBlank),
                latest.artist?.takeIf(String::isNotBlank),
            ).joinToString(" - ")
            if (capturedName.isNotBlank()) displayName = capturedName
            feedback = localizedText(ModuleText.SONG_DETAILS_CAPTURED)
        }

        fun importOnline(sourceToImport: EmbeddedOnlineSource) {
            if (!editorOpen) return
            val revision = ++onlineImportRevision
            ttmlImportRevision += 1
            clearPendingTtmlImport()
            val appleMusicId = appleMusicIds.toLongOrNull()
            if (appleMusicId == null || appleMusicId <= 0L) {
                idError = localizedText(ModuleText.MUSIC_ID_INVALID)
                feedback = null
                return
            }

            val failureFallback = localizedText(ModuleText.ONLINE_IMPORT_FAILED)
            idError = null
            feedback = localizedText(ModuleText.FETCHING_LYRICS)
            host.worker.execute {
                val result = runCatching {
                    host.controller.fetchOnlineLyrics(sourceToImport, appleMusicId)
                }.getOrElse {
                    CustomLyricsOnlineImportResult.Failed(
                        it.message.orEmpty().ifBlank { failureFallback },
                    )
                }
                host.mainHandler.post {
                    if (!editorOpen ||
                        revision != onlineImportRevision ||
                        activity.isFinishing ||
                        activity.isDestroyed ||
                        host.currentActivity() !== activity
                    ) {
                        return@post
                    }
                    when (result) {
                        is CustomLyricsOnlineImportResult.Imported -> {
                            ttml = result.ttml
                            ttmlError = null
                            source = result.source
                            online = result
                            val reformatNote = if (result.reformatted) {
                                localizedText(ModuleText.CONVERTED_TO_AM_FORMAT)
                            } else {
                                ""
                            }
                            feedback = localizedText(
                                ModuleText.ONLINE_LYRICS_IMPORTED,
                                host.embeddedLyricsSourceName(result.source),
                                reformatNote,
                            )
                        }
                        is CustomLyricsOnlineImportResult.Failed -> {
                            feedback = result.message
                        }
                    }
                }
            }
        }

        fun importTtml() {
            if (!editorOpen) return
            onlineImportRevision += 1
            feedback = null
            val revision = ++ttmlImportRevision
            val importCallback: (String?) -> Unit = { imported ->
                if (editorOpen &&
                    revision == ttmlImportRevision &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    host.currentActivity() === activity
                ) {
                    if (imported == null) {
                        feedback = localizedText(ModuleText.SELECTED_TTML_INVALID)
                    } else {
                        ttml = imported
                        ttmlError = null
                        source = CustomLyricsSources.MANUAL
                        online = null
                        feedback = localizedText(ModuleText.TTML_IMPORTED)
                    }
                }
            }
            editorPendingTtmlImport = importCallback
            pendingTtmlImport = importCallback
            host.launchSafPicker(
                activity,
                EmbeddedSafOperation.EditorTtml,
                "application/xml",
                arrayOf("application/ttml+xml", "application/xml", "text/xml", "text/plain"),
            )
        }

        val songSummary = currentSong?.let { details ->
            val label = listOfNotNull(
                details.title?.takeIf(String::isNotBlank),
                details.artist?.takeIf(String::isNotBlank),
            ).joinToString(" · ").ifBlank { "#${details.appleMusicId}" }
            localizedText(ModuleText.CURRENT_SONG_TITLE, label)
        } ?: localizedText(ModuleText.NO_CURRENT_SONG)
        val idHint = idError ?: parsedIds?.takeIf { it.size > 1 }?.let { ids ->
            localizedText(ModuleText.LYRICS_ID_COUNT, ids.size).trimStart(' ', '·')
        }
        val onlineImportText = localizedText(ModuleText.IMPORT_ONLINE)

        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = songSummary,
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            GlassDialogButton(
                onClick = ::captureCurrentSong,
                enabled = !saveSubmitted,
                minHeight = 48.dp,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) { Text(localizedText(ModuleText.GET_ID), style = MiuixTheme.textStyles.body2) }
        }
        GlassTextField(
            value = appleMusicIds,
            onValueChange = {
                detachMatch()
                appleMusicIds = it
                idError = null
                feedback = null
                onlineImportRevision += 1
                ttmlImportRevision += 1
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            insideMargin = DpSize(14.dp, 12.dp),
            label = "Apple Music ID",
            singleLine = true,
        )
        idHint?.let { message ->
            Text(
                text = message,
                color = if (idError == null) {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                } else {
                    MiuixTheme.colorScheme.error
                },
                style = MiuixTheme.textStyles.body2,
            )
        }
        GlassTextField(
            value = displayName,
            onValueChange = {
                displayName = it
                feedback = null
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            insideMargin = DpSize(14.dp, 12.dp),
            label = localizedText(ModuleText.DISPLAY_NAME),
            singleLine = true,
        )
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassDialogButton(
                onClick = ::importTtml,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                enabled = !saveSubmitted,
                minHeight = 48.dp,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) { Text(localizedText(ModuleText.IMPORT_TTML), style = MiuixTheme.textStyles.body2) }
            val importButtonColors = GlassDialogButtonDefaults.buttonColors()
            val importContentColor = if (!saveSubmitted) {
                importButtonColors.contentColor
            } else {
                importButtonColors.disabledContentColor
            }
            OverlayIconDropdownMenu(
                entry = DropdownEntry(
                    items = buildList {
                        add(DropdownItem(
                            text = localizedText(ModuleText.IMPORT_FROM_AMLL),
                            onClick = { importOnline(EmbeddedOnlineSource.AMLL) },
                        ))
                        add(DropdownItem(
                            text = localizedText(ModuleText.IMPORT_FROM_LUNABEAT),
                            onClick = { importOnline(EmbeddedOnlineSource.LUNABEAT) },
                        ))
                        add(DropdownItem(
                            text = localizedText(ModuleText.IMPORT_FROM_AM_LYRICS),
                            onClick = { importOnline(EmbeddedOnlineSource.AM_LYRICS) },
                        ))
                        if (platformsEnabled && parsedIds?.singleOrNull() == currentSong?.appleMusicId && currentSong != null) {
                            add(DropdownItem(text = localizedText(ModuleText.IMPORT_FROM_QQ),
                                onClick = { importOnline(EmbeddedOnlineSource.QQ_MUSIC) }))
                            add(DropdownItem(text = localizedText(ModuleText.IMPORT_FROM_NETEASE),
                                onClick = { importOnline(EmbeddedOnlineSource.NETEASE) }))
                        }
                    },
                ),
                modifier = Modifier.weight(1f).fillMaxHeight(),
                enabled = !saveSubmitted,
                renderInRootScaffold = true,
                backgroundColor = if (!saveSubmitted) importButtonColors.color else importButtonColors.disabledColor,
                cornerRadius = GlassDialogButtonDefaults.CornerRadius,
                minHeight = 48.dp,
                minWidth = 48.dp,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().fillMaxHeight()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = onlineImportText,
                        style = MiuixTheme.textStyles.body2,
                        color = importContentColor,
                    )
                    DropdownArrowEndAction(importContentColor)
                }
            }
        }
        GlassTextField(
            value = ttml,
            onValueChange = {
                detachMatch()
                ttml = it
                ttmlError = null
                feedback = null
                onlineImportRevision += 1
                ttmlImportRevision += 1
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 148.dp),
            insideMargin = DpSize(14.dp, 12.dp),
            label = localizedText(ModuleText.TTML_CONTENT),
            useLabelAsPlaceholder = true,
            textStyle = MiuixTheme.textStyles.body2,
            minLines = 4,
            maxLines = Int.MAX_VALUE,
        )
        Text(
            text = ttmlError ?: localizedText(
                ModuleText.CURRENT_SOURCE,
                host.embeddedLyricsSourceName(source),
            ),
            color = if (ttmlError == null) {
                MiuixTheme.colorScheme.onSurfaceVariantSummary
            } else {
                MiuixTheme.colorScheme.error
            },
            style = MiuixTheme.textStyles.body2,
        )
    }
}

internal fun EmbeddedSettingsHost.embeddedLyricsSourceName(source: String): String = when (source) {
    CustomLyricsSources.AUTO_CACHE -> localizedText(ModuleText.AUTO_CACHE)
    CustomLyricsSources.AMLL -> localizedText(ModuleText.LYRICS_SOURCE_AMLL)
    CustomLyricsSources.AM_LYRICS -> localizedText(ModuleText.AM_LYRICS_REPOSITORY)
    CustomLyricsSources.LUNABEAT -> localizedText(ModuleText.LYRICS_SOURCE_LUNABEAT)
    CustomLyricsSources.QQ_MUSIC -> localizedText(ModuleText.LYRICS_SOURCE_QQ)
    CustomLyricsSources.NETEASE -> localizedText(ModuleText.LYRICS_SOURCE_NETEASE)
    else -> localizedText(ModuleText.MANUAL_TTML)
}
