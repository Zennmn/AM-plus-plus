package dev.amenhancer.module.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.module.BuildConfig
import dev.amenhancer.module.i18n.ModuleText
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassNavigationRailState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val GITHUB_AUTHOR_URL = "https://github.com/Zennmn"
private const val GITHUB_AUTHOR_NAME = "Zennmn"
private const val GITHUB_REPOSITORY_URL = "https://github.com/Zennmn/AM-plus-plus"
private const val GITHUB_ISSUES_URL = "https://github.com/Zennmn/AM-plus-plus/issues"
private const val GITHUB_LICENSE_URL = "https://github.com/Zennmn/AM-plus-plus/blob/main/LICENSE"
private const val GITHUB_RELEASES_URL = "https://github.com/Zennmn/AM-plus-plus/releases"
private const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/Zennmn/AM-plus-plus/releases/latest"
private const val UPDATE_CHECK_TIMEOUT_MS = 8_000
private const val UPDATE_RESPONSE_LIMIT_BYTES = 128 * 1024

internal data class ModuleReleaseInfo(
    val tag: String,
    val url: String,
    val notes: String,
)

private sealed interface UpdateCheckState {
    data object Idle : UpdateCheckState
    data object Checking : UpdateCheckState
    data object UpToDate : UpdateCheckState
    data class Available(val release: ModuleReleaseInfo) : UpdateCheckState
}

internal fun compareReleaseVersion(candidate: String, current: String): Int {
    fun split(raw: String): Pair<List<Int>, String?> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val dash = cleaned.indexOf('-')
        val core = if (dash >= 0) cleaned.substring(0, dash) else cleaned
        val prerelease = if (dash >= 0) cleaned.substring(dash + 1).ifBlank { null } else null
        val numbers = core.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        return numbers to prerelease
    }
    val (aNums, aPre) = split(candidate)
    val (bNums, bPre) = split(current)
    val count = maxOf(aNums.size, bNums.size)
    for (index in 0 until count) {
        val diff = aNums.getOrElse(index) { 0 }.compareTo(bNums.getOrElse(index) { 0 })
        if (diff != 0) return diff
    }
    return when {
        aPre == bPre -> 0
        aPre == null -> 1
        bPre == null -> -1
        else -> aPre.compareTo(bPre, ignoreCase = true)
    }
}

private val ModuleBrandIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    val coralBrush = Brush.linearGradient(
        colors = listOf(Color(0xFFF45F6B), Color(0xFFF66A72)),
        start = Offset.Zero,
        end = Offset(1254f, 1254f),
    )
    val plumBrush = Brush.linearGradient(
        colors = listOf(Color(0xFFB05B91), Color(0xFFAC5A8E)),
        start = Offset.Zero,
        end = Offset(1254f, 1254f),
    )
    fun path(data: String) = PathParser().parsePathString(data).toNodes()
    ImageVector.Builder(
        name = "ModuleBrandIcon",
        defaultWidth = 88.dp,
        defaultHeight = 88.dp,
        viewportWidth = 1254f,
        viewportHeight = 1254f,
    ).apply {
        addPath(
            path(
                "M407,326C386,339 376,357 366,380L161,844C149,871 158,899 181,915" +
                    "C207,934 240,922 254,892L424,492C428,481 432,473 439,471" +
                    "C447,469 451,476 457,487L672,903C684,926 711,932 735,920" +
                    "C759,908 771,883 759,856L504,359C494,338 475,322 454,317" +
                    "C438,313 421,317 407,326Z",
            ),
            fill = coralBrush,
        )
        addPath(
            path(
                "M509,638L431,646C422,647 417,654 417,664L420,801" +
                    "C406,794 391,790 374,790C334,790 303,819 303,857" +
                    "C303,898 334,929 373,929C417,929 451,899 451,857V739" +
                    "C451,726 457,719 469,717L512,712C526,710 534,700 532,687" +
                    "L526,651C524,642 519,638 509,638Z",
            ),
            fill = coralBrush,
        )
        addPath(
            path(
                "M635,463C618,478 610,500 614,522C616,534 620,543 626,555" +
                    "L724,740V670C724,660 728,651 734,650C741,650 746,657 752,666" +
                    "L803,750C813,764 826,772 840,769C850,768 858,759 866,749" +
                    "L927,668C934,659 938,656 942,661C944,665 943,673 943,679V885" +
                    "C943,911 965,930 991,930C1020,930 1043,908 1043,880V525" +
                    "C1043,495 1020,473 990,473C972,473 958,480 946,494" +
                    "L833,636L713,472C694,447 658,445 635,463Z",
            ),
            fill = plumBrush,
        )
        addPath(
            path("M808.5,307A14.5,14.5 0,0 1,823,321.5V425.5A14.5,14.5 0,0 1,808.5,440A14.5,14.5 0,0 1,794,425.5V321.5A14.5,14.5 0,0 1,808.5,307Z"),
            fill = coralBrush,
        )
        addPath(
            path("M761,358H864A15,15 0,0 1,879,373A15,15 0,0 1,864,388H761A15,15 0,0 1,746,373A15,15 0,0 1,761,358Z"),
            fill = coralBrush,
        )
        addPath(
            path("M977.5,307A14.5,14.5 0,0 1,992,321.5V425.5A14.5,14.5 0,0 1,977.5,440A14.5,14.5 0,0 1,963,425.5V321.5A14.5,14.5 0,0 1,977.5,307Z"),
            fill = coralBrush,
        )
        addPath(
            path("M930,358H1032A15,15 0,0 1,1047,373A15,15 0,0 1,1032,388H930A15,15 0,0 1,915,373A15,15 0,0 1,930,358Z"),
            fill = coralBrush,
        )
    }.build()
}

@Composable
internal fun EmbeddedSettingsHost.EmbeddedAboutPage(
    activity: Activity,
    railState: GlassNavigationRailState?,
    scrollState: ScrollState,
    onBack: () -> Unit,
) {
    val wide = railState != null
    val title = localizedText(ModuleText.ABOUT)
    val density = LocalDensity.current
    val heroRangePx = remember(density) { with(density) { 180.dp.toPx() } }
    val scrollProgress by remember(scrollState, heroRangePx) {
        derivedStateOf { (scrollState.value / heroRangePx).coerceIn(0f, 1f) }
    }
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val scope = rememberCoroutineScope()
    var updateState by remember { mutableStateOf<UpdateCheckState>(UpdateCheckState.Idle) }

    fun checkUpdates() {
        when (val current = updateState) {
            UpdateCheckState.Checking -> return
            is UpdateCheckState.Available -> {
                showUpdateAvailableDialog(activity, current.release)
                return
            }
            else -> Unit
        }
        updateState = UpdateCheckState.Checking
        scope.launch {
            val latest = withContext(Dispatchers.IO) { fetchLatestRelease() }
            if (latest == null) {
                updateState = UpdateCheckState.Idle
                Toast.makeText(activity, localizedText(ModuleText.ABOUT_UPDATE_CHECK_FAILED), Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (compareReleaseVersion(latest.tag, BuildConfig.VERSION_NAME) > 0) {
                updateState = UpdateCheckState.Available(latest)
                showUpdateAvailableDialog(activity, latest)
            } else {
                updateState = UpdateCheckState.UpToDate
                Toast.makeText(activity, localizedText(ModuleText.ABOUT_UP_TO_DATE_TOAST), Toast.LENGTH_SHORT).show()
            }
        }
    }

    EmbeddedSettingsScaffold(
        title = title,
        railState = railState,
        navigation = {
            EmbeddedSettingsIconAction(MiuixIcons.Symbol.Close1, localizedText(ModuleText.CLOSE_SETTINGS), onClick = onBack)
        },
        scrollState = scrollState,
        inlineLargeTitle = true,
        inlineTitleThreshold = 132.dp,
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().drawBehind {
                val glowAlpha = (1f - scrollProgress).coerceIn(0f, 1f)
                if (glowAlpha <= 0f) return@drawBehind
                val topPaddingPx = padding.calculateTopPadding().toPx()
                val coral = Color(0xFFF45F6B).copy(alpha = (if (dark) 0.16f else 0.10f) * glowAlpha)
                val plum = Color(0xFFB05B91).copy(alpha = (if (dark) 0.14f else 0.08f) * glowAlpha)
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(coral, Color.Transparent),
                        center = Offset(size.width * 0.36f, topPaddingPx + 110.dp.toPx()),
                        radius = size.width * 0.72f,
                    ),
                )
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(plum, Color.Transparent),
                        center = Offset(size.width * 0.68f, topPaddingPx + 140.dp.toPx()),
                        radius = size.width * 0.68f,
                    ),
                )
            },
        ) {
            Column(
                modifier = Modifier.fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(
                        start = 12.dp,
                        top = padding.calculateTopPadding(),
                        end = 12.dp,
                        bottom = (if (wide) 24.dp else 96.dp) + padding.calculateBottomPadding(),
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(if (wide) 36.dp else 44.dp))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(88.dp)
                        .graphicsLayer {
                            val p = ((scrollProgress - 0.35f) / 0.35f).coerceIn(0f, 1f)
                            alpha = 1f - p
                            scaleX = 1f - p * 0.05f
                            scaleY = 1f - p * 0.05f
                        }
                        .squircleSurface(Color(0xFFFDEEEE), cornerRadius = 24.dp),
                ) {
                    Image(
                        imageVector = ModuleBrandIcon,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Text(
                    text = "AM++",
                    modifier = Modifier.padding(top = 14.dp, bottom = 4.dp).graphicsLayer {
                        val p = ((scrollProgress - 0.20f) / 0.35f).coerceIn(0f, 1f)
                        alpha = 1f - p
                        scaleX = 1f - p * 0.05f
                        scaleY = 1f - p * 0.05f
                    },
                    color = MiuixTheme.colorScheme.onBackground,
                    fontWeight = FontWeight.Bold,
                    fontSize = 34.sp,
                )
                Text(
                    text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    modifier = Modifier.fillMaxWidth().graphicsLayer {
                        val p = ((scrollProgress - 0.05f) / 0.35f).coerceIn(0f, 1f)
                        alpha = 1f - p
                        scaleX = 1f - p * 0.05f
                        scaleY = 1f - p * 0.05f
                    },
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(40.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    EmbeddedSettingsGroup {
                        AboutLinkItem(
                            title = localizedText(ModuleText.ABOUT_VIEW_SOURCE),
                            value = "GitHub",
                            onClick = { openExternalUrl(activity, GITHUB_REPOSITORY_URL) },
                        )
                        AboutLinkItem(
                            title = localizedText(ModuleText.ABOUT_AUTHOR),
                            value = GITHUB_AUTHOR_NAME,
                            onClick = { openExternalUrl(activity, GITHUB_AUTHOR_URL) },
                        )
                        AboutLinkItem(
                            title = localizedText(ModuleText.ABOUT_REPORT_ISSUE),
                            value = "Issues",
                            onClick = { openExternalUrl(activity, GITHUB_ISSUES_URL) },
                        )
                    }
                    EmbeddedSettingsGroup {
                        val (updateValue, highlightUpdate) = when (val state = updateState) {
                            UpdateCheckState.Idle -> "v${BuildConfig.VERSION_NAME}" to false
                            UpdateCheckState.Checking -> localizedText(ModuleText.ABOUT_CHECKING_UPDATES) to false
                            UpdateCheckState.UpToDate -> localizedText(ModuleText.ABOUT_UP_TO_DATE) to false
                            is UpdateCheckState.Available -> state.release.tag to true
                        }
                        AboutLinkItem(
                            title = localizedText(ModuleText.ABOUT_CHECK_UPDATES),
                            value = updateValue,
                            enabled = updateState != UpdateCheckState.Checking,
                            valueColor = if (highlightUpdate) MiuixTheme.colorScheme.primary
                                else MiuixTheme.colorScheme.onSurfaceVariantActions,
                            onClick = ::checkUpdates,
                        )
                        AboutLinkItem(
                            title = localizedText(ModuleText.ABOUT_LICENSE),
                            value = "AGPL-3.0",
                            onClick = { openExternalUrl(activity, GITHUB_LICENSE_URL) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AboutLinkItem(
    title: String,
    value: String,
    enabled: Boolean = true,
    valueColor: Color = MiuixTheme.colorScheme.onSurfaceVariantActions,
    onClick: () -> Unit,
) {
    ArrowPreference(
        title = title,
        enabled = enabled,
        endActions = {
            Text(
                text = value,
                fontSize = MiuixTheme.textStyles.body2.fontSize,
                color = valueColor,
            )
        },
        onClick = onClick,
    )
}

private fun EmbeddedSettingsHost.showUpdateAvailableDialog(activity: Activity, release: ModuleReleaseInfo) {
    val notes = release.notes.trim().ifEmpty { localizedText(ModuleText.ABOUT_UPDATE_NO_NOTES) }
    showEmbeddedMiuixDialog(
        activity = activity,
        title = localizedText(ModuleText.ABOUT_UPDATE_AVAILABLE_TITLE, release.tag),
        maxWidth = 440.dp,
        footer = { dismiss ->
            EmbeddedDialogActions(
                dismissText = localizedText(ModuleText.CANCEL),
                onDismiss = dismiss,
                confirmText = localizedText(ModuleText.ABOUT_UPDATE_DOWNLOAD),
                onConfirm = {
                    dismiss()
                    openExternalUrl(activity, release.url)
                },
            )
        },
    ) {
        Text(
            text = notes,
            modifier = Modifier.fillMaxWidth(),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

private fun fetchLatestRelease(): ModuleReleaseInfo? {
    val connection = (URI(GITHUB_LATEST_RELEASE_API).toURL().openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = UPDATE_CHECK_TIMEOUT_MS
        readTimeout = UPDATE_CHECK_TIMEOUT_MS
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("User-Agent", "AM-plus-plus/${BuildConfig.VERSION_NAME}")
    }
    return try {
        if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
        val bytes = connection.inputStream.use { stream ->
            val buffer = ByteArray(4096)
            val out = java.io.ByteArrayOutputStream()
            while (out.size() < UPDATE_RESPONSE_LIMIT_BYTES) {
                val read = stream.read(buffer, 0, minOf(buffer.size, UPDATE_RESPONSE_LIMIT_BYTES - out.size()))
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        val tag = json.optString("tag_name").trim().ifEmpty { return null }
        val url = json.optString("html_url").trim().ifEmpty { GITHUB_RELEASES_URL }
        val body = json.optString("body").trim()
        ModuleReleaseInfo(tag = tag, url = url, notes = body)
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } finally {
        connection.disconnect()
    }
}

private fun EmbeddedSettingsHost.openExternalUrl(activity: Activity, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        activity.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        copyUrlToClipboard(activity, url)
    } catch (_: SecurityException) {
        copyUrlToClipboard(activity, url)
    }
}

private fun EmbeddedSettingsHost.copyUrlToClipboard(activity: Activity, url: String) {
    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("AM++", url))
    Toast.makeText(activity, localizedText(ModuleText.GITHUB_REPO_OPEN_FAILED_COPIED), Toast.LENGTH_SHORT).show()
}
